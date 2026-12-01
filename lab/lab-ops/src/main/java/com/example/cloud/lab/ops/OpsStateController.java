package com.example.cloud.lab.ops;

import com.example.cloud.lab.ops.config.OpsProperties;
import com.example.cloud.lab.ops.deploy.DeployDocService;
import com.example.cloud.lab.ops.health.HealthAggregator;
import com.example.cloud.lab.ops.health.HealthController;
import com.example.cloud.lab.ops.logging.StructuredLogger;
import com.example.cloud.lab.ops.metrics.MetricsRegistry;
import com.example.cloud.lab.ops.tracing.SpanCollector;
import com.example.cloud.platform.common.api.ApiResult;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.text.SimpleDateFormat;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 总览接口 {@code GET /ops/state}：<b>页面每 3 秒轮询的那一个「心跳」</b>。
 *
 * <h3>为什么单独做一个 state 接口，而不是让页面去调 6 个接口拼</h3>
 * <p>页面每秒都在刷新，如果每个视图都拉全量数据，光轮询就能把 CPU 打满——
 * <b>监控系统把被监控系统压垮，是真实发生过的经典事故</b>（Prometheus 抓得太勤、
 * 表达式太贵、dashboard 自动刷新 5 秒一个查询……）。
 * 所以这里的原则是：<b>轮询只拉极轻的聚合数字，重接口只在用户主动点击时拉</b>。
 * {@code /ops/state} 里每个字段都是 O(1) 的计数器读取，
 * 唯一稍贵的健康检查还做了 10 秒缓存（见 {@link HealthController#readyStatusCached()}）。</p>
 *
 * <h3>{@code uptimeMs} 为什么不用 {@code System.currentTimeMillis() - startMs} 每次算</h3>
 * <p>用 {@link java.lang.management.RuntimeMXBean#getUptime()} 更准：
 * 它来自 JVM 内部的单调时钟，<b>不受系统时间被 NTP 校正的影响</b>。
 * 用 {@code currentTimeMillis} 做差值，一旦时钟回拨就会出现「负的运行时长」，
 * 页面上显示 -3000ms 这种事真的会被人截图发到群里。</p>
 */
@RestController
@RequestMapping("/ops")
public class OpsStateController {

    private final OpsProperties props;
    private final MetricsRegistry metrics;
    private final SpanCollector spans;
    private final StructuredLogger structuredLogger;
    private final HealthAggregator healthAggregator;
    private final HealthController healthController;
    private final DeployDocService deployDocService;

    @Value("${server.port:8189}")
    private int port;

    public OpsStateController(OpsProperties props,
                              MetricsRegistry metrics,
                              SpanCollector spans,
                              StructuredLogger structuredLogger,
                              HealthAggregator healthAggregator,
                              HealthController healthController,
                              DeployDocService deployDocService) {
        this.props = props;
        this.metrics = metrics;
        this.spans = spans;
        this.structuredLogger = structuredLogger;
        this.healthAggregator = healthAggregator;
        this.healthController = healthController;
        this.deployDocService = deployDocService;
    }

    @GetMapping("/state")
    public ApiResult<Map<String, Object>> state() {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("service", props.getServiceName());
        out.put("port", port);
        out.put("uptimeMs", healthAggregator.uptimeMs());
        out.put("metricsCount", metrics.size());
        out.put("spansCollected", spans.total());
        out.put("logLines", structuredLogger.total());
        // 三个环形缓冲的容量也带上：页面可以画「已用 / 容量」进度条，
        // 让人直观看到「超过容量就丢最老的」这件事是真的在发生
        out.put("capacity", capacityMap());
        // 用 refreshAndGetReady() 而不是 readyStatusCached()：
        // 它内部有 10 秒缓存——页面每 3 秒轮询一次，如果每次都真去 PING Redis，
        // 光监控流量就能把 1500ms 的探针超时打爆（这也是「监控压垮被监控系统」的缩小版）。
        out.put("readyStatus", healthController.refreshAndGetReady());
        out.put("deploy", deployDocService.status());
        out.put("now", new SimpleDateFormat("yyyy-MM-dd HH:mm:ss").format(new Date()));
        out.put("nowMs", System.currentTimeMillis());
        return ApiResult.ok(out).withService(props.getServiceName());
    }

    private Map<String, Object> capacityMap() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("metricsRingSize", props.getMetricsRingSize());
        m.put("spanRingSize", spans.capacity());
        m.put("logRingSize", structuredLogger.capacity());
        m.put("prometheusScrapes", metrics.scrapeCount());
        return m;
    }
}
