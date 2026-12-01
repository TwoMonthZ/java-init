package com.example.cloud.lab.ops.health;

import com.example.cloud.lab.ops.config.OpsProperties;
import com.example.cloud.lab.ops.metrics.MetricsRegistry;
import com.example.cloud.platform.common.api.ApiResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletResponse;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 健康检查实验的 HTTP 入口（{@code /ops/health/**}）。
 *
 * <p><b>三个接口对应三种探针</b>（区别见 {@link HealthAggregator} 类注释）：
 * <ul>
 *   <li>{@code GET /ops/health} —— 全量详情，给人看。真实 Actuator 的
 *       {@code /actuator/health} 默认只返回 {@code {"status":"UP"}}，
 *       详情要开 {@code show-details}——因为「Redis 连接串是什么」这种细节不该对公网暴露。</li>
 *   <li>{@code GET /ops/health/live} —— 给 <b>livenessProbe</b>。永远 200 + UP。</li>
 *   <li>{@code GET /ops/health/ready} —— 给 <b>readinessProbe</b>。依赖挂了返回 503。</li>
 * </ul></p>
 *
 * <p><b>坑：HTTP 状态码比 body 更重要</b>。K8s 的探针<b>只看 HTTP 状态码</b>，
 * 不看 body 里的 JSON。所以 readiness 失败时必须返回 503（而不是 200 + status:DOWN）——
 * 后者会让 K8s 认为实例健康，继续往里转流量，故障就"健康检查通过了"。
 * 这是接入探针时最常见的错误，本实现刻意用 {@code response.setStatus(503)}
 * 把这个点显式写出来。</p>
 */
@RestController
@RequestMapping("/ops/health")
public class HealthController {

    private final HealthAggregator aggregator;
    private final MetricsRegistry registry;
    private final OpsProperties props;
    private final DiskHealthIndicator disk;

    public HealthController(HealthAggregator aggregator, MetricsRegistry registry,
                            OpsProperties props, DiskHealthIndicator disk) {
        this.aggregator = aggregator;
        this.registry = registry;
        this.props = props;
        this.disk = disk;
        // 把健康状态写进指标：这样「UP 了几次 / DOWN 了几次」能被 Prometheus 抓走并出告警。
        // 这是「探针」和「监控」的衔接点——探针只让 K8s 干活，指标才能让你半夜收到电话。
        registry.describe("health_status", "健康检查状态（1=UP, 0=DOWN），标签 scope=live|ready");
        registry.describe("health_check_duration_ms", "各探针耗时（毫秒）");
    }

    /** 全量健康详情（页面用） */
    @GetMapping
    public ApiResult<Map<String, Object>> full() {
        Map<String, Object> data = aggregator.full();
        Map<String, Object> meta = new LinkedHashMap<String, Object>();
        meta.put("service", props.getServiceName());
        meta.put("probes", aggregator.names());
        meta.put("diskThresholds", disk.thresholds());
        meta.put("probeTimeoutMs", 1500);
        meta.put("explain", "liveness / readiness / startup 三种探针的区别见 HealthAggregator 类注释；"
                + "依赖挂了只影响 readiness，绝不能让 liveness 失败。");
        data.put("meta", meta);
        return ApiResult.ok(data).withService(props.getServiceName());
    }

    /**
     * livenessProbe 用。<b>永远 200 + UP</b>，除非进程死了/线程池卡死导致请求根本没人处理。
     */
    @GetMapping("/live")
    public ApiResult<Map<String, Object>> live() {
        Map<String, Object> data = aggregator.liveness();
        // 成功也记指标：能看出「探针真的在被调用」，而不是配错了对象
        record("live", "UP", 0L);
        return ApiResult.ok(data).withService(props.getServiceName());
    }

    /**
     * readinessProbe 用。<b>任一依赖 DOWN → HTTP 503</b>，K8s 于是把本实例从
     * Service 的 Endpoints 摘掉，流量转给健康实例。注意它<b>不会重启</b>容器。
     */
    @GetMapping("/ready")
    public ApiResult<Map<String, Object>> ready(HttpServletResponse response) {
        long start = System.currentTimeMillis();
        Map<String, Object> data = aggregator.readiness();
        String status = String.valueOf(data.get("status"));
        long cost = System.currentTimeMillis() - start;
        record("ready", status, cost);
        // ★ 关键：状态码必须跟着状态走，见类注释「坑」
        if (!"UP".equals(status)) {
            response.setStatus(HttpServletResponse.SC_SERVICE_UNAVAILABLE); // 503
        }
        return ApiResult.ok(data).withService(props.getServiceName());
    }

    /** 把探针结果写进指标。scope 标签只有 live/ready 两个值，基数极低。 */
    private void record(String scope, String status, long costMs) {
        registry.gauge("health_status", MetricsRegistry.labels("scope", scope))
                .set("UP".equals(status) ? 1L : 0L);
        if (costMs > 0) {
            registry.timer("health_check_duration_ms", MetricsRegistry.labels("scope", scope))
                    .record(costMs * 1_000_000L);
        }
    }

    /** 供 /ops/state 用：只给名字和状态，不跑全量探针（避免拖慢 state 接口） */
    public List<String> probeNames() {
        return aggregator.names();
    }

    public String readyStatusCached() {
        // /ops/state 每秒被页面轮询，不能每次都真去 PING Redis。
        // 这里返回最后一次已知状态（由 /ready 或 /health 更新），未探测过则 UNKNOWN。
        Map<String, Object> last = LAST_READY;
        return last == null ? "UNKNOWN" : String.valueOf(last.get("status"));
    }

    /** 最后一次 readiness 快照，供 /ops/state 复用，避免每 3 秒打一次 Redis */
    private static volatile Map<String, Object> LAST_READY;

    /** 由 /ops/state 调用：拿缓存，或者没有就探一次 */
    public String refreshAndGetReady() {
        long now = System.currentTimeMillis();
        Map<String, Object> last = LAST_READY;
        if (last != null && last.get("_ts") != null
                && now - ((Long) last.get("_ts")) < 10_000L) {
            return String.valueOf(last.get("status"));
        }
        Map<String, Object> fresh = aggregator.readiness();
        fresh.put("_ts", now);
        LAST_READY = fresh;
        return String.valueOf(fresh.get("status"));
    }
}
