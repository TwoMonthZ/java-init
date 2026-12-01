package com.example.cloud.lab.distributed.web;

import com.example.cloud.lab.distributed.config.DistProperties;
import com.example.cloud.lab.distributed.service.DiscoveryLab;
import com.example.cloud.lab.distributed.service.DistributedIdLab;
import com.example.cloud.lab.distributed.service.EventualConsistencyLab;
import com.example.cloud.lab.distributed.service.IdempotencyLab;
import com.example.cloud.lab.distributed.service.LeaseLab;
import com.example.cloud.lab.distributed.service.RetryLab;
import com.example.cloud.platform.common.api.ApiResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 分布式基本功实验台的统一入口。
 *
 * <pre>
 * 为什么所有实验都挂在同一个 /dist 前缀下：
 *   网关里的路由规则是 Path=/dist/** -> lb://lab-distributed，前缀不剥离，
 *   所以这里的 @RequestMapping 必须和网关路径严格对齐，否则页面上的相对路径
 *   fetch('/dist/...') 会 404。这是网关 + 子服务联调里最常见的坑。
 *
 * 为什么每个接口都返回 ApiResult 而不是裸 Map：
 *   前端只有一套解析逻辑（code/msg/data），错误和成功走同一条通道；
 *   而且 withService 能让页面知道这个响应是谁给的——多实例时看日志很有用。
 *
 * 为什么所有 body 都用 Map&lt;String,Object&gt; 而不是定义 DTO：
 *   实验参数会随手增减，用 Map 能少写一堆样板类；这是一个教学模块，
 *   可读性 &gt; 类型严格。真实业务代码请老实写 DTO。
 * </pre>
 */
@RestController
@RequestMapping("/dist")
public class DistController {

    private static final Logger log = LoggerFactory.getLogger(DistController.class);

    private static final String SERVICE_NAME = "lab-distributed";

    private final IdempotencyLab idempotencyLab;
    private final LeaseLab leaseLab;
    private final EventualConsistencyLab eventualLab;
    private final RetryLab retryLab;
    private final DiscoveryLab discoveryLab;
    private final DistributedIdLab idLab;
    private final DistProperties props;
    private final StringRedisTemplate redis;

    @Value("${server.port:8186}")
    private int port;

    @Value("${spring.application.name:lab-distributed}")
    private String appName;

    public DistController(IdempotencyLab idempotencyLab,
                          LeaseLab leaseLab,
                          EventualConsistencyLab eventualLab,
                          RetryLab retryLab,
                          DiscoveryLab discoveryLab,
                          DistributedIdLab idLab,
                          DistProperties props,
                          StringRedisTemplate redis) {
        this.idempotencyLab = idempotencyLab;
        this.leaseLab = leaseLab;
        this.eventualLab = eventualLab;
        this.retryLab = retryLab;
        this.discoveryLab = discoveryLab;
        this.idLab = idLab;
        this.props = props;
        this.redis = redis;
    }

    // ------------------------------------------------------------------
    // 状态
    // ------------------------------------------------------------------

    /**
     * 页面每 3 秒拉一次的总览。
     *
     * <p>为什么状态接口必须<b>永不抛异常</b>：它是页面的心跳。如果 Redis 挂了导致这个接口 500，
     * 页面顶栏会一直显示"离线"，而实际上只有实验 1/3/6-redis 受影响——
     * 用一个会失败的健康检查去报告失败，是最典型的可观测性自坑。</p>
     */
    @GetMapping("/state")
    public ApiResult<Map<String, Object>> state() {
        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("service", appName);
        data.put("port", port);

        boolean redisOk = idempotencyLab.redisReachable();
        data.put("redisConnected", redisOk);

        Map<String, Object> disco = discoveryLab.services();
        Object services = disco.get("services");
        int nacosCount = 0;
        if (services instanceof List) {
            nacosCount = ((List<?>) services).size();
        }
        data.put("nacosServices", nacosCount);
        data.put("nacosAvailable", disco.get("available"));
        data.put("nacosNote", disco.get("note"));

        Map<String, Object> selfInfo = discoveryLab.self();
        List<?> selfInstances = (List<?>) selfInfo.get("instances");
        Map<String, Object> selfInstance = new LinkedHashMap<String, Object>();
        selfInstance.put("serviceId", appName);
        selfInstance.put("port", port);
        selfInstance.put("registered", selfInfo.get("registered"));
        selfInstance.put("instanceCount", selfInfo.get("instanceCount"));
        if (selfInstances != null && !selfInstances.isEmpty()) {
            Object first = selfInstances.get(0);
            if (first instanceof Map) {
                Map<?, ?> m = (Map<?, ?>) first;
                selfInstance.put("instanceId", m.get("instanceId"));
                selfInstance.put("host", m.get("host"));
                selfInstance.put("uri", m.get("uri"));
            }
        }
        data.put("selfInstance", selfInstance);

        data.put("workerId", props.getSnowflakeWorkerId());
        data.put("now", System.currentTimeMillis());
        data.put("dedupTtlSeconds", props.getDedupTtlSeconds());
        data.put("leaseTtlMs", props.getLeaseTtlMs());
        return ApiResult.ok(data).withService(SERVICE_NAME);
    }

    // ------------------------------------------------------------------
    // 实验 1：幂等
    // ------------------------------------------------------------------

    @PostMapping("/lab/idempotent")
    public ApiResult<Map<String, Object>> idempotent(@RequestBody(required = false) Map<String, Object> body) {
        String requestId = str(body, "requestId", "");
        int attempts = (int) num(body, "attempts", 5L);
        boolean failBusiness = bool(body, "failBusiness", false);
        try {
            Map<String, Object> data = idempotencyLab.run(requestId, attempts, failBusiness);
            return ApiResult.ok(data).withService(SERVICE_NAME);
        } catch (RuntimeException e) {
            log.error("幂等实验失败", e);
            return ApiResult.<Map<String, Object>>fail(500, "幂等实验失败：" + e.getMessage())
                    .withService(SERVICE_NAME);
        }
    }

    // ------------------------------------------------------------------
    // 实验 2：租约
    // ------------------------------------------------------------------

    @PostMapping("/lab/lease")
    public ApiResult<Map<String, Object>> lease(@RequestBody(required = false) Map<String, Object> body) {
        String resource = str(body, "resource", "cron-settle");
        int owners = (int) num(body, "owners", 3L);
        long ttlMs = num(body, "ttlMs", 0L);
        try {
            Map<String, Object> data = leaseLab.run(resource, owners, ttlMs);
            return ApiResult.ok(data).withService(SERVICE_NAME);
        } catch (RuntimeException e) {
            log.error("租约实验失败", e);
            return ApiResult.<Map<String, Object>>fail(500, "租约实验失败：" + e.getMessage())
                    .withService(SERVICE_NAME);
        }
    }

    // ------------------------------------------------------------------
    // 实验 3：最终一致
    // ------------------------------------------------------------------

    @PostMapping("/lab/eventual")
    public ApiResult<Map<String, Object>> eventual(@RequestBody(required = false) Map<String, Object> body) {
        String txId = str(body, "txId", "");
        boolean failSecondStep = bool(body, "failSecondStep", false);
        try {
            Map<String, Object> data = eventualLab.run(txId, failSecondStep);
            data.put("queue", eventualLab.compensationQueue(10));
            return ApiResult.ok(data).withService(SERVICE_NAME);
        } catch (RuntimeException e) {
            log.error("最终一致实验失败", e);
            return ApiResult.<Map<String, Object>>fail(500, "最终一致实验失败：" + e.getMessage())
                    .withService(SERVICE_NAME);
        }
    }

    /** 补偿队列快照：页面上"最终一致"视图里的那个列表用它。 */
    @GetMapping("/lab/eventual/queue")
    public ApiResult<Map<String, Object>> eventualQueue(@RequestParam(value = "limit", defaultValue = "20") int limit) {
        Map<String, Object> data = eventualLab.compensationQueue(limit);
        data.put("pending", eventualLab.pendingTransactions(limit));
        return ApiResult.ok(data).withService(SERVICE_NAME);
    }

    // ------------------------------------------------------------------
    // 实验 4：重试与熔断
    // ------------------------------------------------------------------

    @PostMapping("/lab/retry")
    public ApiResult<Map<String, Object>> retry(@RequestBody(required = false) Map<String, Object> body) {
        int totalCalls = (int) num(body, "totalCalls", 200L);
        double failRate = dbl(body, "failRate", 0.3);
        try {
            Map<String, Object> data = retryLab.run(totalCalls, failRate);
            return ApiResult.ok(data).withService(SERVICE_NAME);
        } catch (RuntimeException e) {
            log.error("重试实验失败", e);
            return ApiResult.<Map<String, Object>>fail(500, "重试实验失败：" + e.getMessage())
                    .withService(SERVICE_NAME);
        }
    }

    @PostMapping("/lab/circuit")
    public ApiResult<Map<String, Object>> circuit(@RequestBody(required = false) Map<String, Object> body) {
        String mode = str(body, "mode", "flaky");
        try {
            Map<String, Object> data = retryLab.circuit(mode);
            return ApiResult.ok(data).withService(SERVICE_NAME);
        } catch (RuntimeException e) {
            log.error("熔断实验失败", e);
            return ApiResult.<Map<String, Object>>fail(500, "熔断实验失败：" + e.getMessage())
                    .withService(SERVICE_NAME);
        }
    }

    // ------------------------------------------------------------------
    // 实验 5：服务发现
    // ------------------------------------------------------------------

    @GetMapping("/lab/discovery/services")
    public ApiResult<Map<String, Object>> discoveryServices() {
        return ApiResult.ok(discoveryLab.services()).withService(SERVICE_NAME);
    }

    @GetMapping("/lab/discovery/instances")
    public ApiResult<Map<String, Object>> discoveryInstances(
            @RequestParam(value = "serviceId", required = false) String serviceId) {
        return ApiResult.ok(discoveryLab.instances(serviceId)).withService(SERVICE_NAME);
    }

    /**
     * 负载均衡选择。
     * 用 POST 是因为它"有副作用"的语义更强（虽然实际只读），
     * 更实际的原因是：某些浏览器/代理会缓存 GET 响应，而这里希望每次点都真的选一次。
     */
    @PostMapping("/lab/discovery/pick")
    public ApiResult<Map<String, Object>> discoveryPick(
            @RequestParam(value = "serviceId", required = false) String serviceId,
            @RequestBody(required = false) Map<String, Object> body) {
        String sid = serviceId;
        if (sid == null || sid.trim().isEmpty()) {
            sid = str(body, "serviceId", "");
        }
        return ApiResult.ok(discoveryLab.pick(sid)).withService(SERVICE_NAME);
    }

    // ------------------------------------------------------------------
    // 实验 6：分布式 ID
    // ------------------------------------------------------------------

    @PostMapping("/lab/id")
    public ApiResult<Map<String, Object>> id(@RequestBody(required = false) Map<String, Object> body) {
        String type = str(body, "type", "snowflake");
        int count = (int) num(body, "count", 10000L);
        try {
            Map<String, Object> data = idLab.run(type, count);
            return ApiResult.ok(data).withService(SERVICE_NAME);
        } catch (RuntimeException e) {
            log.error("分布式 ID 实验失败", e);
            return ApiResult.<Map<String, Object>>fail(500, "分布式 ID 实验失败：" + e.getMessage())
                    .withService(SERVICE_NAME);
        }
    }

    /** 机器号信息：页面上提示"改 workerId 要重启"用它。 */
    @GetMapping("/lab/id/worker")
    public ApiResult<Map<String, Object>> idWorker() {
        return ApiResult.ok(idLab.workerInfo()).withService(SERVICE_NAME);
    }

    // ------------------------------------------------------------------
    // 运维
    // ------------------------------------------------------------------

    /**
     * 清掉本模块在 Redis 里留下的所有 key。
     *
     * <p>为什么用 KEYS 而不是 SCAN：教学模块的 key 数量是几十个量级，KEYS 完全够用；
     * 真实生产里 KEYS 会阻塞 Redis 单线程，必须用 SCAN 分批。这里刻意保留 KEYS 并写下这句话，
     * 是因为"抄了教学代码上线"是真实存在的故障来源。</p>
     */
    @PostMapping("/admin/reset")
    public ApiResult<Map<String, Object>> reset() {
        Map<String, Object> data = new LinkedHashMap<String, Object>();
        long deleted = 0L;
        List<String> errors = new ArrayList<String>();

        try {
            Set<String> keys = new LinkedHashSet<String>();
            Set<String> idem = redis.keys("dist:idem:*");
            Set<String> lease = redis.keys("dist:lease:*");
            Set<String> tx = redis.keys("dist:tx:*");
            Set<String> id = redis.keys("dist:id:*");
            if (idem != null) {
                keys.addAll(idem);
            }
            if (lease != null) {
                keys.addAll(lease);
            }
            if (tx != null) {
                keys.addAll(tx);
            }
            if (id != null) {
                keys.addAll(id);
            }
            if (!keys.isEmpty()) {
                Long n = redis.delete(keys);
                deleted = n == null ? 0L : n.longValue();
            }
            data.put("deletedKeys", deleted);
            data.put("prefixes", asList("dist:idem:*", "dist:lease:*", "dist:tx:*", "dist:id:*"));
        } catch (RuntimeException e) {
            log.warn("清理 Redis key 失败：{}", e.getMessage());
            errors.add("Redis：" + e.getMessage());
            data.put("deletedKeys", 0L);
            data.put("prefixes", asList("dist:idem:*", "dist:lease:*", "dist:tx:*", "dist:id:*"));
        }

        data.put("errors", errors);
        data.put("note", "只清 dist:* 前缀，不会碰平台缓存 integrated:cache:* —— "
                + "一个实验模块最忌讳的就是「清库」时把别人的数据一起清了");
        return ApiResult.ok(data).withService(SERVICE_NAME);
    }

    // ------------------------------------------------------------------
    // 参数读取小工具
    // ------------------------------------------------------------------

    private static String str(Map<String, Object> body, String key, String def) {
        if (body == null) {
            return def;
        }
        Object v = body.get(key);
        if (v == null) {
            return def;
        }
        String s = String.valueOf(v).trim();
        return s.isEmpty() ? def : s;
    }

    private static long num(Map<String, Object> body, String key, long def) {
        if (body == null) {
            return def;
        }
        Object v = body.get(key);
        if (v == null) {
            return def;
        }
        if (v instanceof Number) {
            return ((Number) v).longValue();
        }
        try {
            return Long.parseLong(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static double dbl(Map<String, Object> body, String key, double def) {
        if (body == null) {
            return def;
        }
        Object v = body.get(key);
        if (v == null) {
            return def;
        }
        if (v instanceof Number) {
            return ((Number) v).doubleValue();
        }
        try {
            return Double.parseDouble(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            return def;
        }
    }

    private static boolean bool(Map<String, Object> body, String key, boolean def) {
        if (body == null) {
            return def;
        }
        Object v = body.get(key);
        if (v == null) {
            return def;
        }
        if (v instanceof Boolean) {
            return ((Boolean) v).booleanValue();
        }
        return Boolean.parseBoolean(String.valueOf(v).trim());
    }

    private static List<String> asList(String... items) {
        List<String> list = new ArrayList<String>();
        for (String s : items) {
            list.add(s);
        }
        return list;
    }
}
