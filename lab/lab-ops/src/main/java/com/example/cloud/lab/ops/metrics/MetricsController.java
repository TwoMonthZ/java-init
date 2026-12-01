package com.example.cloud.lab.ops.metrics;

import com.example.cloud.lab.ops.config.OpsProperties;
import com.example.cloud.platform.common.api.ApiResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 指标实验的 HTTP 入口（{@code /ops/metrics/**}）。
 *
 * <p><b>为什么要有两个格式：JSON 和 Prometheus 文本</b></p>
 * <ul>
 *   <li><b>JSON</b> 给人看、给本实验台的页面画图用。它是「当前快照」，
 *       页面上刷新一下就是最新的。</li>
 *   <li><b>Prometheus 文本</b>（exposition format）给机器抓。它是<b>拉模式（pull）</b>：
 *       Prometheus 每 15 秒来 GET 一次这个 URL，把整段文本存进自己的时序库（TSDB），
 *       之后所有查询、告警、看板都基于它的历史数据，而不是本服务。</li>
 * </ul>
 * <p>想清楚这一层，你就明白为什么<b>指标不能「推」给 Prometheus</b>（那是 Pushgateway
 * 的场景，只用于批处理任务），也明白为什么重启服务后曲线会出现断点——
 * 进程内的 Counter 从 0 重新开始了，而 Prometheus 那边 record 的是新序列。
 * 这也解释了 {@code rate()} 为什么能正确处理重启（它识别出 counter 变小了就当作重置）。</p>
 *
 * <p><b>text/plain 而不是 application/json 很关键</b>：Prometheus 只认文本格式，
 * 如果这里返回 JSON 或者加了统一响应包装，抓取端会直接报
 * {@code expected float at line 1} 之类的解析错误。真实项目里 Actuator 的
 * {@code /actuator/prometheus} 也是裸文本，不走任何统一响应包装。</p>
 */
@RestController
@RequestMapping("/ops/metrics")
public class MetricsController {

    private final MetricsRegistry registry;
    private final OpsProperties props;

    public MetricsController(MetricsRegistry registry, OpsProperties props) {
        this.registry = registry;
        this.props = props;
    }

    /** 全部指标的 JSON 快照（页面用） */
    @GetMapping
    public ApiResult<Map<String, Object>> all() {
        Map<String, Object> data = registry.snapshot();
        Map<String, Object> meta = new LinkedHashMap<String, Object>();
        meta.put("service", props.getServiceName());
        meta.put("extractedFrom", "MetricsRegistry.snapshot()");
        meta.put("scrapes", registry.scrapeCount());
        meta.put("formats", new String[]{"json", "prometheus-text"});
        data.put("meta", meta);
        return ApiResult.ok(data).withService(props.getServiceName());
    }

    /**
     * Prometheus exposition format 文本。
     *
     * <p>{@code produces = "text/plain;version=0.0.4;charset=utf-8"} 是 Prometheus 抓取端
     * 期望的 Content-Type。虽然它其实不校验，但写对了可以被其他工具（如 vmagent）正确识别。</p>
     */
    @GetMapping(value = "/prometheus", produces = "text/plain;version=0.0.4;charset=utf-8")
    public String prometheus() {
        return registry.prometheusText();
    }

    /**
     * 某个 Timer 的分位数详情。
     *
     * @param name 可以是完整的 key（{@code name{labels}}），也可以只是指标名。
     *             只给指标名时返回该名字下<b>所有</b>时间序列——这正是「同一个指标多个标签维度」
     *             的常见查询方式。
     */
    @GetMapping("/timer")
    public ApiResult<Map<String, Object>> timer(@RequestParam(required = false) String name) {
        Map<String, Object> data = new LinkedHashMap<String, Object>();
        List<Map<String, Object>> matched = new ArrayList<Map<String, Object>>();
        Map<String, Object> snap = registry.snapshot();

        @SuppressWarnings("unchecked")
        List<Map<String, Object>> timers = (List<Map<String, Object>>) snap.get("timers");
        if (name == null || name.isEmpty()) {
            matched.addAll(timers);
            data.put("query", "*");
        } else {
            data.put("query", name);
            for (Map<String, Object> t : timers) {
                String key = String.valueOf(t.get("key"));
                String nm = String.valueOf(t.get("name"));
                // 支持 "指标名" 和 "指标名{标签}" 两种查法
                if (name.equals(key) || name.equals(nm)) {
                    matched.add(t);
                }
            }
        }
        data.put("count", matched.size());
        data.put("timers", matched);
        data.put("explain", "P50/P90/P99 由客户端（本进程）在最近 N 个样本上算出，"
                + "跨实例无法合并；要跨副本聚合请看 /ops/metrics/prometheus 里的 _bucket。");
        return ApiResult.ok(data).withService(props.getServiceName());
    }
}
