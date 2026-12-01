package com.example.cloud.lab.mq.service;

import com.example.cloud.lab.mq.config.MqProperties;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 实验 3：消息积压与阻塞读。
 *
 * <pre>
 * 这个实验要证明的现象：
 *   往 stream 里灌 N 条消息，然后发一次 XREADGROUP ... BLOCK timeout，
 *   如果 stream 里还有积压，它会「立刻」返回；
 *   如果积压被消费光了，它会「等满 timeout」才返回空。
 *   页面上把 blockedMs 和 timeoutMs 摆在一起，一眼就能看出这两条路径的差别。
 *
 * 为什么阻塞读不能放在 Tomcat 请求线程里长时间等待：
 *   Tomcat 的线程池默认 200 个线程，每个 HTTP 请求占一个。
 *   XREAD BLOCK 在等不到消息时，那个线程就一直挂在那里不动（既不干活也不释放）。
 *   如果前端每 3 秒轮询一次、每次 BLOCK 30 秒，200 个线程几秒钟就被占满，
 *   之后所有请求 —— 包括健康检查 —— 全部排队超时，表现就是「服务假死」。
 *   本实验把超时压在 5 秒（MqProperties.blockTimeoutMs），并且页面只允许手动点一次，
 *   就是在规避这个问题。
 *
 * 生产上的正确做法（两个方向，都不是「在 Controller 里 BLOCK」）：
 *   1) 独立线程池：用固定大小的调度线程去 BLOCK，读完把消息丢进内存队列/交给业务线程池，
 *      HTTP 线程只负责「读到了多少」这种瞬时状态；
 *   2) StreamMessageListenerContainer（Spring Data Redis 自带）：
 *      它内置了轮询线程和 ack 策略，天然把阻塞放在非请求线程里，
 *      还支持批量读、并发消费者、超时自动重新认领 —— 这才是「正经消费端」的写法。
 *
 * 还有一个容易忽略的点：Lettuce 遇到带 BLOCK 的命令会自动切到「专用连接」
 * （dedicated connection），而不是复用共享连接。
 * 原因是阻塞命令会占住 connection 的响应通道，共享连接上其它命令会被一起卡住。
 * 这也是为什么「连接池 max-active=16」时，最多只能同时有 16 个阻塞读。
 * </pre>
 */
@Service
public class BacklogLab {

    private final StringRedisTemplate redis;
    private final MqProperties props;

    public BacklogLab(StringRedisTemplate redis, MqProperties props) {
        this.redis = redis;
        this.props = props;
    }

    /**
     * 批量生产（XADD）。
     *
     * <p>为什么单独写一个「批量生产」而不是复用实验 1 的 produce：
     * 实验 1 关心的是「消息 ID 长什么样」，一次生产几条就够看；
     * 这里关心的是「积压」，需要一眼看出 XLEN 涨到几百，
     * 所以字段更精简（只放 seq 和 ts），条数上限也放得更宽。</p>
     *
     * @param stream 逻辑 stream 名
     * @param n      条数
     */
    public Map<String, Object> produceMany(String stream, int n) {
        String key = props.key(stream);
        int count = n <= 0 ? 10 : n;
        // 上限 1000：再多的话，PENDING 表会大到让 XPENDING 很慢，
        // 学习模块没必要为「证明积压」去压垮共享的 Redis
        if (count > 1000) {
            count = 1000;
        }
        long start = System.currentTimeMillis();
        for (int i = 0; i < count; i++) {
            Map<String, String> content = new LinkedHashMap<String, String>();
            content.put("payload", "backlog-" + (i + 1));
            content.put("ts", String.valueOf(start + i));
            // 一条一条 XADD 而不是用 pipeline：
            // pipeline 虽然快，但出错时拿不到「具体哪一条失败」，
            // 学习模块宁可慢一点也要每条都有返回值
            redis.opsForStream().add(key, content);
        }
        long cost = System.currentTimeMillis() - start;

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("stream", key);
        out.put("produced", Integer.valueOf(count));
        out.put("xlen", redis.opsForStream().size(key));
        out.put("costMs", Long.valueOf(cost));
        return out;
    }

    /**
     * 阻塞读一次（XREADGROUP ... BLOCK timeout COUNT 1），并测出实际阻塞时长。
     *
     * <p>为什么要只读 1 条：读多条时，只要有一条命中就立刻返回，
     * 阻塞时长就没法反映「等新消息等了多久」。COUNT 1 让「等到 / 等不到」这件事最纯粹。</p>
     *
     * <p>计时为什么用 nanoTime 而不是 currentTimeMillis：
     * 阻塞时长只有几百毫秒到几秒，currentTimeMillis 的精度受系统时钟调整影响，
     * 万一跑的过程中 NTP 校时，算出来会是负数或跳变值。</p>
     *
     * @param stream    逻辑 stream 名
     * @param group     消费组名
     * @param consumer  消费者名
     * @param timeoutMs 阻塞超时（毫秒），0 或负数时用配置里的默认值
     */
    public Map<String, Object> blockingRead(String stream, String group, String consumer, int timeoutMs) {
        String key = props.key(stream);
        String g = (group == null || group.trim().isEmpty()) ? props.getGroup() : group.trim();
        String c = (consumer == null || consumer.trim().isEmpty()) ? props.getConsumer() : consumer.trim();
        long timeout = timeoutMs <= 0 ? props.getBlockTimeoutMs() : timeoutMs;
        // 上限 15 秒：再长就把 Tomcat 线程吊死了（见类注释）。
        // 真正需要更长的等待，应该换成「异步读取 + 前端轮询状态」的模式
        if (timeout > 15000L) {
            timeout = 15000L;
        }

        // 组不存在时 XREADGROUP 直接报 NOGROUP，先幂等建一次
        ensureGroup(key, g);

        long t0 = System.nanoTime();
        List<MapRecord<String, Object, Object>> records = null;
        String error = null;
        try {
            records = redis.opsForStream().read(
                    Consumer.from(g, c),
                    // block(Duration) 是这里唯一的关键：不带 block 就没有阻塞语义，
                    // 立刻返回空列表，测出来的 blockedMs 永远是 0
                    StreamReadOptions.empty().block(Duration.ofMillis(timeout)).count(1L),
                    StreamOffset.create(key, ReadOffset.lastConsumed()));
        } catch (RuntimeException e) {
            // 阻塞读超时在部分驱动上会抛异常而不是返回空列表（版本差异），
            // 这里统一吞掉并按「没读到」处理，否则页面上「等满 timeout」这条正常路径会变成红叉
            error = e.getMessage();
        }
        long blockedMs = (System.nanoTime() - t0) / 1000000L;

        List<Map<String, Object>> messages = new ArrayList<Map<String, Object>>();
        if (records != null) {
            for (MapRecord<String, Object, Object> record : records) {
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                m.put("id", record.getId() == null ? "" : record.getId().getValue());
                m.put("consumer", c);
                Map<String, String> fields = new LinkedHashMap<String, String>();
                Map<Object, Object> raw = record.getValue();
                if (raw != null) {
                    for (Map.Entry<Object, Object> e : raw.entrySet()) {
                        fields.put(String.valueOf(e.getKey()),
                                e.getValue() == null ? "" : String.valueOf(e.getValue()));
                    }
                }
                m.put("fields", fields);
                messages.add(m);
            }
        }

        boolean got = !messages.isEmpty();
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("stream", key);
        out.put("group", g);
        out.put("consumer", c);
        out.put("timeoutMs", Long.valueOf(timeout));
        out.put("blockedMs", Long.valueOf(blockedMs));
        out.put("gotMessage", Boolean.valueOf(got));
        out.put("messages", messages);
        // 这句话直接回答「为什么这次阻塞了这么久」，页面把它显示在结论条里
        out.put("verdict", got
                ? "有积压，立刻返回（阻塞 " + blockedMs + "ms），说明消息一到就读走了"
                : "没有积压，等满 " + timeout + "ms 才返回空（实测 " + blockedMs + "ms）—— 这就是 BLOCK 的代价，HTTP 线程被占住了这么久");
        out.put("pendingTotal", Long.valueOf(pendingTotal(key, g)));
        if (error != null) {
            out.put("driverNote", error);
        }
        return out;
    }

    /**
     * 幂等建组（这个实验里只做内部兜底，不走页面）。
     *
     * <p>参数直接收完整 key，因为调用方（本类）已经拼过前缀了，
     * 再走 props.key() 会拼出 "integrated:mq:integrated:mq:xxx" 这种双前缀 key ——
     * 这是「清理不干净」类问题最常见的成因。</p>
     */
    private void ensureGroup(String fullKey, String group) {
        try {
            redis.opsForStream().createGroup(fullKey, ReadOffset.from("0"), group);
        } catch (RuntimeException e) {
            // BUSYGROUP 属正常路径，其它错误也不该让阻塞读直接失败，
            // 因为组可能刚好在别的请求里被建好了
            String msg = e.getMessage();
            if (msg == null || !msg.toUpperCase().contains("BUSYGROUP")) {
                // 真错误（比如 key 类型不对）留给后面的 XREADGROUP 去暴露，
                // 这样错误信息更贴近真正的原因
                return;
            }
        }
    }

    /** 当前未确认条数（页面用来判断「刚读的那些还挂着」） */
    private long pendingTotal(String fullKey, String group) {
        try {
            return redis.opsForStream().pending(fullKey, group).getTotalPendingMessages();
        } catch (RuntimeException e) {
            return 0L;
        }
    }
}
