package com.example.cloud.lab.mq.web;

import com.example.cloud.lab.mq.config.MqProperties;
import com.example.cloud.lab.mq.service.BacklogLab;
import com.example.cloud.lab.mq.service.ConsumerGroupLab;
import com.example.cloud.lab.mq.service.DelayQueueLab;
import com.example.cloud.lab.mq.service.IdempotentLab;
import com.example.cloud.lab.mq.service.RetryDeadLetterLab;
import com.example.cloud.lab.mq.service.StreamBasicsLab;
import com.example.cloud.platform.common.api.ApiResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.core.Cursor;
import org.springframework.data.redis.core.ScanOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 消息队列实验台的 HTTP 入口。
 *
 * <pre>
 * 为什么所有接口都挂在 /mq 下面：
 *   网关（platform-gateway）配的是 /mq/** → lb://lab-mq，前缀原样透传，
 *   所以页面里写相对路径 /mq/xxx 就能打到本服务，JS 里不用写死 127.0.0.1:8185。
 *   好处是本地直连、走网关、以后加负载均衡，前端一行都不用改。
 *
 * 为什么每个返回都套 ApiResult 并且 withService("lab-mq")：
 *   1) 页面只需要判断 code == 200，不用为每个接口写一套错误处理；
 *   2) service 字段把「这个响应是谁给的」写在报文里 —— 走网关时如果路由到了别的服务，
 *      一眼就能看出来（这是我们真实踩过的排查路径）；
 *   3) 异常统一在 controller 里 catch 成 ApiResult.fail，页面永远不会拿到 Spring 的
 *      默认错误页（那个 HTML 会让 fetch 的 res.json() 直接抛错，前端只能看到「网络错误」）。
 *
 * 一个刻意的设计：/mq/state 不抛异常。
 *   首页的模块状态卡片每 3 秒轮询一次这个接口，靠它判断「服务在不在」。
 *   如果 Redis 挂了就让这个接口 500，那页面连「服务活着但 Redis 不通」都分不出来 ——
 *   而这种区分恰恰是排查时最有用的信息。所以这里把 Redis 的错误信息放进 data 里返回 200。
 * </pre>
 */
@RestController
@RequestMapping("/mq")
public class MqController {

    private static final Logger log = LoggerFactory.getLogger(MqController.class);

    /** 服务名，写进每个响应的 service 字段 */
    private static final String SERVICE = "lab-mq";

    private final StreamBasicsLab streamBasicsLab;
    private final ConsumerGroupLab consumerGroupLab;
    private final BacklogLab backlogLab;
    private final RetryDeadLetterLab retryDeadLetterLab;
    private final IdempotentLab idempotentLab;
    private final DelayQueueLab delayQueueLab;
    private final StringRedisTemplate redis;
    private final MqProperties props;

    /**
     * 端口从配置读，不写死也不从 System.getProperty 拿。
     *
     * <p>原因：本服务支持 --server.port=xxxx 启动参数覆盖端口，
     * 写死 8185 会让「用别的端口起起来调试」时页面显示错端口；
     * 而 System.getProperty("server.port") 在 Spring Boot 里根本拿不到 ——
     * 它是 Environment 里的配置项，不是 JVM 系统属性。</p>
     */
    @Value("${server.port:8185}")
    private int serverPort;

    /** 服务名也从配置读，端口被覆盖时 name 一般不变，但仍以配置为准 */
    @Value("${spring.application.name:lab-mq}")
    private String applicationName;

    public MqController(StreamBasicsLab streamBasicsLab,
                        ConsumerGroupLab consumerGroupLab,
                        BacklogLab backlogLab,
                        RetryDeadLetterLab retryDeadLetterLab,
                        IdempotentLab idempotentLab,
                        DelayQueueLab delayQueueLab,
                        StringRedisTemplate redis,
                        MqProperties props) {
        this.streamBasicsLab = streamBasicsLab;
        this.consumerGroupLab = consumerGroupLab;
        this.backlogLab = backlogLab;
        this.retryDeadLetterLab = retryDeadLetterLab;
        this.idempotentLab = idempotentLab;
        this.delayQueueLab = delayQueueLab;
        this.redis = redis;
        this.props = props;
    }

    // ==================================================================
    // 状态
    // ==================================================================

    /**
     * 服务与 Redis 的整体状态（页面每 3 秒轮询一次）。
     *
     * <p>这个接口是唯一一个「绝不返回 500」的接口，原因见类注释。
     * Redis 不通时 redisConnected=false，并且把错误原文放进 redisError，
     * 页面就能显示「服务在线 / Redis 离线」而不是笼统的「接口挂了」。</p>
     */
    @GetMapping("/state")
    public ApiResult<Map<String, Object>> state() {
        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("service", SERVICE);
        data.put("applicationName", applicationName);
        data.put("port", Integer.valueOf(serverPort));
        data.put("streamPrefix", props.getStreamPrefix());
        data.put("stream", props.key(props.getStream()));
        data.put("group", props.getGroup());
        data.put("consumer", props.getConsumer());
        data.put("blockTimeoutMs", Long.valueOf(props.getBlockTimeoutMs()));
        data.put("maxRetry", Integer.valueOf(props.getMaxRetry()));
        data.put("delayPollMs", Long.valueOf(props.getDelayPollMs()));
        data.put("now", Long.valueOf(System.currentTimeMillis()));

        // Redis 连通性：用 PING 而不是「随便 get 一个 key」。
        // PING 是最轻的命令（O(1) 且不碰数据），把它放在每 3 秒一次的轮询里才不会拖慢 Redis
        boolean connected = false;
        String error = null;
        try {
            String pong = redis.execute(new org.springframework.data.redis.core.RedisCallback<String>() {
                @Override
                public String doInRedis(RedisConnection connection) {
                    return connection.ping();
                }
            });
            connected = pong != null;
        } catch (Throwable e) {
            // 注意 catch 的是 Throwable 而不是 Exception：
            // 连接池耗尽时 Lettuce 可能抛 Error 子类，漏掉就会让整个 /state 500
            error = e.getClass().getSimpleName() + ": " + e.getMessage();
            connected = false;
        }
        data.put("redisConnected", Boolean.valueOf(connected));
        if (error != null) {
            data.put("redisError", error);
        }

        // PENDING 汇总：走 XPENDING 的聚合模式（只回一行），代价极低，
        // 适合放在 3 秒轮询里。Redis 不通时给全 0，不能让这里抛异常
        Map<String, Object> pendingSummary = new LinkedHashMap<String, Object>();
        if (connected) {
            try {
                long total = consumerGroupLab.pendingTotal(props.getStream(), props.getGroup());
                pendingSummary.put("total", Long.valueOf(total));
                pendingSummary.put("stream", props.key(props.getStream()));
                pendingSummary.put("group", props.getGroup());
            } catch (RuntimeException e) {
                // 组还没建时 XPENDING 会报 NOGROUP —— 这是「实验还没开始」，不是故障
                pendingSummary.put("total", Long.valueOf(0L));
                pendingSummary.put("note", "消费组还不存在或尚未初始化：" + e.getMessage());
            }
        } else {
            pendingSummary.put("total", Long.valueOf(0L));
            pendingSummary.put("note", "Redis 不可用，PENDING 无法读取");
        }
        data.put("pendingSummary", pendingSummary);

        // 延迟队列的运行状态也放进来，首页不用再多打一次接口
        Map<String, Object> delay = new LinkedHashMap<String, Object>();
        if (connected) {
            try {
                Map<String, Object> ds = delayQueueLab.state();
                delay.put("queueSize", ds.get("queueSize"));
                delay.put("nextDueInMs", ds.get("nextDueInMs"));
                delay.put("pollerAlive", ds.get("pollerAlive"));
            } catch (RuntimeException e) {
                delay.put("note", "延迟队列状态读取失败：" + e.getMessage());
            }
        }
        data.put("delay", delay);

        return ApiResult.ok(data).withService(SERVICE);
    }

    // ==================================================================
    // 实验 1：Stream 基础
    // ==================================================================

    /**
     * 生产消息（XADD）。
     *
     * <p>body 里 count/payload 都是可选的：页面第一次点的时候可能什么都没填，
     * 这时候用默认值（1 条、默认负载）比返回 400 更友好，
     * 学习模块的目标是「点了就有效果」，不是「严格校验」。</p>
     */
    @PostMapping("/stream/produce")
    public ApiResult<Map<String, Object>> produce(@RequestBody(required = false) Map<String, Object> body) {
        int count = intOf(body, "count", 1);
        String payload = strOf(body, "payload", "hello-stream");
        String stream = strOf(body, "stream", null);
        try {
            return ApiResult.ok(streamBasicsLab.produce(stream, count, payload)).withService(SERVICE);
        } catch (RuntimeException e) {
            log.warn("生产消息失败", e);
            return ApiResult.<Map<String, Object>>fail("生产消息失败：" + e.getMessage()).withService(SERVICE);
        }
    }

    /** 列出最近的 N 条消息（XREVRANGE，新→旧） */
    @GetMapping("/stream/list")
    public ApiResult<Map<String, Object>> list(@RequestParam(value = "limit", defaultValue = "20") int limit,
                                               @RequestParam(value = "stream", required = false) String stream) {
        try {
            return ApiResult.ok(streamBasicsLab.list(stream, limit)).withService(SERVICE);
        } catch (RuntimeException e) {
            log.warn("读取消息列表失败", e);
            return ApiResult.<Map<String, Object>>fail("读取消息列表失败：" + e.getMessage()).withService(SERVICE);
        }
    }

    /** Stream 概况（XLEN + XINFO STREAM + XINFO GROUPS） */
    @GetMapping("/stream/info")
    public ApiResult<Map<String, Object>> streamInfo(@RequestParam(value = "stream", required = false) String stream) {
        try {
            return ApiResult.ok(streamBasicsLab.info(stream)).withService(SERVICE);
        } catch (RuntimeException e) {
            log.warn("读取 stream 信息失败", e);
            return ApiResult.<Map<String, Object>>fail("读取 stream 信息失败：" + e.getMessage()).withService(SERVICE);
        }
    }

    // ==================================================================
    // 实验 2：消费组
    // ==================================================================

    /**
     * 初始化消费组（XGROUP CREATE ... MKSTREAM）。
     *
     * <p>这个接口是幂等的：重复调用返回 created=false，但 code 仍然是 200。
     * 页面把 created 显示成「新建/复用」就够了，不应该把它当错误。</p>
     */
    @PostMapping("/group/init")
    public ApiResult<Map<String, Object>> groupInit(@RequestBody(required = false) Map<String, Object> body) {
        String stream = strOf(body, "stream", null);
        String group = strOf(body, "group", null);
        try {
            return ApiResult.ok(consumerGroupLab.ensureGroup(stream, group)).withService(SERVICE);
        } catch (RuntimeException e) {
            log.warn("初始化消费组失败", e);
            return ApiResult.<Map<String, Object>>fail("初始化消费组失败：" + e.getMessage()).withService(SERVICE);
        }
    }

    /** 消费（XREADGROUP ... &gt;），**不自动 ACK**，所以读到的消息会留在 PENDING */
    @PostMapping("/group/consume")
    public ApiResult<Map<String, Object>> groupConsume(@RequestBody(required = false) Map<String, Object> body) {
        String stream = strOf(body, "stream", null);
        String group = strOf(body, "group", null);
        String consumer = strOf(body, "consumer", null);
        int count = intOf(body, "count", 1);
        try {
            return ApiResult.ok(consumerGroupLab.consume(stream, group, consumer, count)).withService(SERVICE);
        } catch (RuntimeException e) {
            log.warn("消费失败", e);
            return ApiResult.<Map<String, Object>>fail("消费失败：" + e.getMessage()).withService(SERVICE);
        }
    }

    /** 确认（XACK）。注意 XACK 不会删除消息本体，只把它从 PENDING 里划掉 */
    @SuppressWarnings("unchecked")
    @PostMapping("/group/ack")
    public ApiResult<Map<String, Object>> groupAck(@RequestBody(required = false) Map<String, Object> body) {
        String stream = strOf(body, "stream", null);
        String group = strOf(body, "group", null);
        List<String> ids = new ArrayList<String>();
        if (body != null) {
            Object raw = body.get("ids");
            if (raw instanceof List) {
                for (Object o : (List<Object>) raw) {
                    if (o != null) {
                        ids.add(String.valueOf(o));
                    }
                }
            } else if (raw != null) {
                // 兼容「页面直接传一个字符串」的情况：body 是 JSON 时前端最容易漏掉数组括号
                ids.add(String.valueOf(raw));
            }
        }
        try {
            return ApiResult.ok(consumerGroupLab.ack(stream, group, ids)).withService(SERVICE);
        } catch (RuntimeException e) {
            log.warn("ACK 失败", e);
            return ApiResult.<Map<String, Object>>fail("ACK 失败：" + e.getMessage()).withService(SERVICE);
        }
    }

    /** 查 PENDING（XPENDING 明细 + 汇总） */
    @GetMapping("/group/pending")
    public ApiResult<Map<String, Object>> groupPending(@RequestParam(value = "stream", required = false) String stream,
                                                       @RequestParam(value = "group", required = false) String group) {
        try {
            return ApiResult.ok(consumerGroupLab.pending(stream, group)).withService(SERVICE);
        } catch (RuntimeException e) {
            log.warn("读取 PENDING 失败", e);
            return ApiResult.<Map<String, Object>>fail("读取 PENDING 失败：" + e.getMessage()).withService(SERVICE);
        }
    }

    // ==================================================================
    // 实验 3：积压与阻塞
    // ==================================================================

    /**
     * 批量生产 + 一次阻塞读。
     *
     * <p>两个动作合并成一个接口，是因为要证明的现象必须成对出现：
     * 「先灌 N 条 → 再 BLOCK 读」才有话可说（有积压时立刻返回）。
     * 拆成两个接口的话，页面得自己保证顺序，反而容易点错顺序得出错误结论。</p>
     *
     * <p>注意这里的 HTTP 线程会被真实占住 timeoutMs 那么久 ——
     * 这正是实验要让你痛一下的地方（见 BacklogLab 类注释）。</p>
     */
    @PostMapping("/lab/backlog")
    public ApiResult<Map<String, Object>> labBacklog(@RequestBody(required = false) Map<String, Object> body) {
        int count = intOf(body, "count", 10);
        int timeoutMs = intOf(body, "timeoutMs", 0);
        String stream = strOf(body, "stream", null);
        String group = strOf(body, "group", null);
        String consumer = strOf(body, "consumer", null);
        try {
            Map<String, Object> produced = backlogLab.produceMany(stream, count);
            Map<String, Object> read = backlogLab.blockingRead(stream, group, consumer, timeoutMs);

            // 把生产结果和读取结果摊平到同一层：
            // 页面上是一张「一次实验」的结论卡，嵌套三层会让前端取值写得很啰嗦
            Map<String, Object> out = new LinkedHashMap<String, Object>();
            out.put("stream", produced.get("stream"));
            out.put("produced", produced.get("produced"));
            out.put("xlen", produced.get("xlen"));
            out.put("produceCostMs", produced.get("costMs"));
            out.put("timeoutMs", read.get("timeoutMs"));
            out.put("blockedMs", read.get("blockedMs"));
            out.put("gotMessage", read.get("gotMessage"));
            out.put("messages", read.get("messages"));
            out.put("pendingTotal", read.get("pendingTotal"));
            out.put("verdict", read.get("verdict"));
            return ApiResult.ok(out).withService(SERVICE);
        } catch (RuntimeException e) {
            log.warn("积压/阻塞实验失败", e);
            return ApiResult.<Map<String, Object>>fail("积压/阻塞实验失败：" + e.getMessage()).withService(SERVICE);
        }
    }

    // ==================================================================
    // 实验 4：重试与死信
    // ==================================================================

    /** 跑一次完整的「失败 → XCLAIM 重试 → 进死信」流程 */
    @PostMapping("/lab/retry")
    public ApiResult<Map<String, Object>> labRetry(@RequestBody(required = false) Map<String, Object> body) {
        int maxRetry = intOf(body, "maxRetry", 0);
        String stream = strOf(body, "stream", null);
        String dlq = strOf(body, "deadLetterStream", null);
        try {
            return ApiResult.ok(retryDeadLetterLab.run(stream, dlq, maxRetry)).withService(SERVICE);
        } catch (RuntimeException e) {
            log.warn("重试/死信实验失败", e);
            return ApiResult.<Map<String, Object>>fail("重试/死信实验失败：" + e.getMessage()).withService(SERVICE);
        }
    }

    // ==================================================================
    // 实验 5：幂等消费
    // ==================================================================

    /** 同一条业务消息重复投递 N 次，验证只有第一次真正执行 */
    @PostMapping("/lab/idempotent")
    public ApiResult<Map<String, Object>> labIdempotent(@RequestBody(required = false) Map<String, Object> body) {
        String bizId = strOf(body, "bizId", null);
        int deliveries = intOf(body, "deliveries", 5);
        try {
            return ApiResult.ok(idempotentLab.run(bizId, deliveries)).withService(SERVICE);
        } catch (RuntimeException e) {
            log.warn("幂等实验失败", e);
            return ApiResult.<Map<String, Object>>fail("幂等实验失败：" + e.getMessage()).withService(SERVICE);
        }
    }

    // ==================================================================
    // 实验 6：延迟队列
    // ==================================================================

    /** 提交延迟任务（ZADD score=执行时刻） */
    @PostMapping("/lab/delay/submit")
    public ApiResult<Map<String, Object>> delaySubmit(@RequestBody(required = false) Map<String, Object> body) {
        String taskId = strOf(body, "taskId", null);
        long delayMs = longOf(body, "delayMs", 5000L);
        try {
            return ApiResult.ok(delayQueueLab.submit(taskId, delayMs)).withService(SERVICE);
        } catch (RuntimeException e) {
            log.warn("提交延迟任务失败", e);
            return ApiResult.<Map<String, Object>>fail("提交延迟任务失败：" + e.getMessage()).withService(SERVICE);
        }
    }

    /** 手动触发一次扫描（后台线程每 delayPollMs 也会自己扫） */
    @PostMapping("/lab/delay/poll")
    public ApiResult<Map<String, Object>> delayPoll() {
        try {
            return ApiResult.ok(delayQueueLab.poll()).withService(SERVICE);
        } catch (RuntimeException e) {
            log.warn("延迟队列扫描失败", e);
            return ApiResult.<Map<String, Object>>fail("延迟队列扫描失败：" + e.getMessage()).withService(SERVICE);
        }
    }

    /** 延迟队列状态（队列长度 / 最早到期 / 最近触发） */
    @GetMapping("/lab/delay/state")
    public ApiResult<Map<String, Object>> delayState() {
        try {
            return ApiResult.ok(delayQueueLab.state()).withService(SERVICE);
        } catch (RuntimeException e) {
            log.warn("读取延迟队列状态失败", e);
            return ApiResult.<Map<String, Object>>fail("读取延迟队列状态失败：" + e.getMessage()).withService(SERVICE);
        }
    }

    // ==================================================================
    // 管理
    // ==================================================================

    /**
     * 清空本模块产生的所有 key。
     *
     * <p>为什么用 SCAN 而不是 KEYS：
     * KEYS 会一次性遍历整个 db 并**阻塞 Redis 单线程**，本机 Redis 虽然只有几十个 key 无所谓，
     * 但这个模块的代码是给人当模板抄的 —— 抄走 KEYS 到生产环境就是一次全站卡顿。
     * SCAN 是游标式的，每次只取一小批，不会长时间占住服务端。</p>
     *
     * <p>为什么只删带前缀的 key：
     * db0 是和 lab-redis 等模块共用的，按 "integrated:mq:" 前缀扫，
     * 保证不会顺手把别人的缓存删了 —— 这类「reset 把别人数据清了」的事故代价极高。</p>
     *
     * <p>注意 stream 的消费组信息不占独立 key（它挂在 stream 这个 key 上），
     * 所以删掉 stream 就等于把组一起删了，不需要额外 XGROUP DESTROY。</p>
     */
    @PostMapping("/admin/reset")
    public ApiResult<Map<String, Object>> reset() {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        String pattern = props.getStreamPrefix() + "*";
        List<String> deleted = new ArrayList<String>();
        String error = null;

        try {
            // RedisTemplate.scan 返回的是 Cursor，必须 close（否则连接不还回池子）
            Cursor<String> cursor = redis.scan(ScanOptions.scanOptions().match(pattern).count(200).build());
            try {
                List<String> batch = new ArrayList<String>();
                while (cursor.hasNext()) {
                    batch.add(cursor.next());
                    // 分批删：一次 DEL 太多 key 同样会让 Redis 卡住（DEL 是同步释放内存的）
                    if (batch.size() >= 200) {
                        redis.delete(batch);
                        deleted.addAll(batch);
                        batch.clear();
                    }
                }
                if (!batch.isEmpty()) {
                    redis.delete(batch);
                    deleted.addAll(batch);
                }
            } finally {
                cursor.close();
            }
        } catch (RuntimeException e) {
            error = e.getMessage();
            log.warn("清理 Redis key 失败", e);
        }

        // 内存态的计数器（延迟队列的已触发列表）不在 Redis 里，要单独清
        try {
            delayQueueLab.cleanup();
        } catch (RuntimeException e) {
            log.warn("清理延迟队列内存状态失败", e);
        }

        out.put("pattern", pattern);
        out.put("deletedCount", Integer.valueOf(deleted.size()));
        out.put("deleted", deleted);
        out.put("now", Long.valueOf(System.currentTimeMillis()));
        out.put("explain", "只删 integrated:mq: 前缀下的 key，不碰同库其它模块的缓存");
        if (error != null) {
            out.put("error", error);
        }
        return ApiResult.ok(out).withService(SERVICE);
    }

    // ==================================================================
    // 入参解析小工具
    // ==================================================================

    /**
     * 从 JSON body 里安全地取 int。
     *
     * <p>为什么不用 @RequestParam 直接绑定成 int：
     * 前端用 fetch 传 JSON 时，字段可能是字符串 "5"（输入框拿到的永远是字符串），
     * 直接绑 int 会 400，而且报错信息是 Spring 的类型转换异常，页面上完全看不懂。
     * 这里统一走 Object → String → parse，前端传 5 或 "5" 都能用。</p>
     */
    private int intOf(Map<String, Object> body, String key, int defaultValue) {
        if (body == null) {
            return defaultValue;
        }
        Object v = body.get(key);
        if (v == null) {
            return defaultValue;
        }
        if (v instanceof Number) {
            return ((Number) v).intValue();
        }
        String s = String.valueOf(v).trim();
        if (s.length() == 0) {
            return defaultValue;
        }
        try {
            return Integer.parseInt(s);
        } catch (NumberFormatException e) {
            // 传了非法值就用默认值，不打断整个实验：学习模块宁可「跑了但用了默认值」，
            // 也不要弹一个「类型转换失败」让人以为服务坏了
            return defaultValue;
        }
    }

    /** 从 JSON body 里安全地取 long（毫秒级参数用） */
    private long longOf(Map<String, Object> body, String key, long defaultValue) {
        if (body == null) {
            return defaultValue;
        }
        Object v = body.get(key);
        if (v == null) {
            return defaultValue;
        }
        if (v instanceof Number) {
            return ((Number) v).longValue();
        }
        String s = String.valueOf(v).trim();
        if (s.length() == 0) {
            return defaultValue;
        }
        try {
            return Long.parseLong(s);
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }

    /**
     * 从 JSON body 里安全地取字符串。
     *
     * <p>返回 null 表示「没传」，而不是空串 —— 因为下游 service 里
     * {@code (s == null || s.trim().isEmpty())} 统一按「用默认值」处理。
     * 如果把「没传」和「传了空串」区分成两种语义，每个 service 都要多写一套分支，
     * 而它们对用户来说其实是同一件事。</p>
     */
    private String strOf(Map<String, Object> body, String key, String defaultValue) {
        if (body == null) {
            return defaultValue;
        }
        Object v = body.get(key);
        if (v == null) {
            return defaultValue;
        }
        String s = String.valueOf(v).trim();
        return s.length() == 0 ? defaultValue : s;
    }
}
