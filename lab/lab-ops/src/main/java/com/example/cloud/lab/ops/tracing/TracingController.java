package com.example.cloud.lab.ops.tracing;

import com.example.cloud.lab.ops.config.OpsProperties;
import com.example.cloud.lab.ops.metrics.MetricsRegistry;
import com.example.cloud.platform.common.api.ApiResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 链路追踪实验的 HTTP 入口（{@code /ops/trace/**}）。
 *
 * <p>四个接口对应学习路径上的四个问题：</p>
 * <ol>
 *   <li>{@code GET /ops/trace/current} —— 「我现在这个请求的 traceId 是什么？」
 *       有了它，任何一次报障都能让用户把 traceId 截图发过来。</li>
 *   <li>{@code POST /ops/trace/demo?depth=3} —— 「一条调用链长什么样？」
 *       造 A→B→C 的嵌套 span，看 parentSpanId 怎么串成树。</li>
 *   <li>{@code POST /ops/trace/async} —— 「跨线程为什么会丢 traceId？」
 *       同一线程池、同样的任务，只差一个 wrap()，结果一个断链一个连上。</li>
 *   <li>{@code GET /ops/trace/recent} —— 「线上怎么捞最近的慢调用？」
 *       从环形缓冲里取，真实系统里这一步是去 ES 查询。</li>
 * </ol>
 *
 * <p><b>为什么控制器自己也用 {@code tracer.span()} 包一层</b>：
 * 这样页面上看到的不只是 demo 造出来的链，而是包含
 * {@code TraceFilter → Controller → Service} 三段真实 span 的完整链路——
 * 你才知道 SkyWalking 里那些「框架层 span」是怎么来的（它们就是被 AOP/插件埋进去的）。</p>
 */
@RestController
@RequestMapping("/ops/trace")
public class TracingController {

    private final Tracer tracer;
    private final SpanCollector collector;
    private final OpsProperties props;
    private final MetricsRegistry registry;

    /**
     * 演示用线程池。核心 2 线程、带名字前缀。
     * <p>用 {@code daemon} 线程：演示服务的线程不该阻止 JVM 退出，
     * 否则 {@code kill -15} 之后进程还得等这些线程——这就是「优雅停机卡住」的常见原因之一。</p>
     */
    private final ExecutorService demoPool;

    public TracingController(Tracer tracer, SpanCollector collector, OpsProperties props,
                             MetricsRegistry registry) {
        this.tracer = tracer;
        this.collector = collector;
        this.props = props;
        this.registry = registry;
        final AtomicInteger seq = new AtomicInteger(0);
        this.demoPool = Executors.newFixedThreadPool(2, new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "trace-demo-pool-" + seq.incrementAndGet());
                t.setDaemon(true);
                return t;
            }
        });
    }

    /** 当前请求的 trace 上下文 */
    @GetMapping("/current")
    public ApiResult<Map<String, Object>> current() {
        Trace t = TraceContext.current();
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        if (t == null) {
            // 理论上不会发生（TraceFilter 一定跑过），但接口不能因此 500
            m.put("traceId", null);
            m.put("spanId", null);
            m.put("parentSpanId", null);
            m.put("tags", new LinkedHashMap<String, String>());
            m.put("note", "当前线程没有 trace 上下文（是否被非 HTTP 线程调用了？）");
            return ApiResult.ok(m);
        }
        m.put("traceId", t.traceId);
        m.put("spanId", t.spanId);
        m.put("parentSpanId", t.parentSpanId);
        m.put("name", t.name);
        m.put("startMs", t.startMs);
        m.put("tags", t.tags);
        m.put("traceparent", TraceContext.traceparent(t.traceId, t.spanId, true));
        m.put("thread", Thread.currentThread().getName());
        return ApiResult.ok(m).withService(props.getServiceName());
    }

    /** 造一条 depth 级嵌套调用链，返回 span 列表（带 depth 便于前端画缩进树） */
    @PostMapping("/demo")
    public ApiResult<Map<String, Object>> demo(@RequestParam(defaultValue = "3") int depth) {
        final int d = depth;
        Map<String, Object> data = tracer.span("trace.demo.controller", () -> {
            List<Map<String, Object>> spans = tracer.demoChain(d);
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("depth", d < 1 ? 1 : (d > 8 ? 8 : d));
            m.put("spanCount", spans.size());
            m.put("spans", spans);
            // 根 traceId 从第一个 span 里取（walk 是深度优先，第一个就是最外层）
            m.put("traceId", spans.isEmpty() ? TraceContext.currentTraceId()
                    : String.valueOf(spans.get(0).get("traceId")));
            m.put("note", "每层 span 的 parentSpanId 指向上一层 spanId，这就是 span 树的全部信息来源");
            return m;
        });
        return ApiResult.ok(data).withService(props.getServiceName());
    }

    /**
     * 跨线程上下文传递对照实验。
     *
     * <p>注意<b>两个任务用的是同一个线程池</b>，变量只有「有没有 wrap」。
     * 如果不加 wrap 的那次恰好和主线程同线程，结果会看起来「没丢」——
     * 但线程池有 2 条线程，且 Tomcat 线程名是 {@code http-nio-8189-exec-N}，
     * 与 {@code trace-demo-pool-N} 必然不同，所以对照是稳定的。</p>
     */
    @PostMapping("/async")
    public ApiResult<Map<String, Object>> async() {
        Map<String, Object> data = new LinkedHashMap<String, Object>();
        String parentTraceId = TraceContext.currentTraceId();
        String parentSpanId = TraceContext.currentSpanId();
        try {
            Map<String, Object> without = tracer.runWithoutPropagation(demoPool);
            Map<String, Object> with = tracer.runWithPropagation(demoPool);
            data.put("parent", traceParentMap(parentTraceId, parentSpanId));
            data.put("withoutPropagation", without);
            data.put("withPropagation", with);
            boolean lost = !parentTraceId.equals(without.get("traceId"));
            data.put("note", lost
                    ? "对照组已复现断链：子线程的 ThreadLocal 是空的，traceId 变成了 \"-\"。"
                    + "加 wrap() 之后子线程读到了父线程的 traceId，链路接上了。"
                    : "本次对照组恰好没断（子线程残留了同名值或复用），多按几次必现——这正是 ThreadLocal 的隐蔽之处："
                    + "它不会稳定报错，只会偶发串号。");
            data.put("lesson", "ThreadLocal 不跨线程。@Async / 线程池 / CompletableFuture 都会丢上下文，"
                    + "必须「提交时捕获、执行时恢复、执行后清理」。");
        } catch (Exception e) {
            // 演示接口不该把异常吞成 500 白屏，要把原因带回给页面
            data.put("error", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        return ApiResult.ok(data).withService(props.getServiceName());
    }

    /** 最近的 span */
    @GetMapping("/recent")
    public ApiResult<Map<String, Object>> recent(@RequestParam(defaultValue = "20") int limit) {
        int lim = limit < 1 ? 20 : (limit > 200 ? 200 : limit);
        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("capacity", collector.capacity());
        data.put("size", collector.size());
        data.put("total", collector.total());
        data.put("limit", lim);
        data.put("spans", collector.recent(lim));
        data.put("stats", collector.stats());
        data.put("metricsSpanCount", registry.size());
        return ApiResult.ok(data).withService(props.getServiceName());
    }

    /** 按 traceId 捞整条链路——真实排查的第一步就是「拿到 traceId 去搜」 */
    @GetMapping("/by-trace")
    public ApiResult<Map<String, Object>> byTrace(@RequestParam String traceId) {
        Map<String, Object> data = new LinkedHashMap<String, Object>();
        List<Map<String, Object>> spans = collector.byTraceId(traceId, 0);
        data.put("traceId", traceId);
        data.put("count", spans.size());
        data.put("spans", spans);
        return ApiResult.ok(data).withService(props.getServiceName());
    }

    private static Map<String, Object> traceParentMap(String traceId, String spanId) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("traceId", traceId);
        m.put("spanId", spanId);
        m.put("threadName", Thread.currentThread().getName());
        return m;
    }

    /** 供 /ops/state 用 */
    public List<Map<String, Object>> snapshotSpans(int limit) {
        return new ArrayList<Map<String, Object>>(collector.recent(limit));
    }
}
