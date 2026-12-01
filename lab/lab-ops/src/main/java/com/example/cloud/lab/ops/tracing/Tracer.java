package com.example.cloud.lab.ops.tracing;

import com.example.cloud.lab.ops.metrics.MetricsRegistry;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.function.Supplier;

/**
 * 手写的最小 Tracer：<b>创建子 span、记录耗时、把完成的 span 交给收集器</b>。
 *
 * <p><b>它在模仿谁</b>：{@code io.opentelemetry.api.trace.Tracer} / Brave 的 {@code Tracer}。
 * 「用一行代码把一段逻辑包成 span」这个 API 形状（{@code span(name, () -> ...)}）
 * 是所有 APM 的标配，因为它把「记开始时间 → 执行业务 → 记结束时间 → 上报」这套模板代码
 * 从每个业务方法里清出去了。SkyWalking 的 {@code @Trace} 注解、Spring Cloud Sleuth 的
 * {@code @NewSpan} 干的都是同一件事，只是用 AOP 藏得更深。</p>
 *
 * <h3>本类最重要的部分：{@link #wrap(Runnable)} 跨线程传递</h3>
 * <p><b>ThreadLocal 不会自动跨线程</b>。{@code @Async}、{@code CompletableFuture.supplyAsync}、
 * {@code Executors.newFixedThreadPool(...)} 提交的任务跑在<b>另一条线程</b>上，
 * 那条线程的 ThreadLocal 是空的（或者残留着上一个任务的值）。
 * 症状非常典型：<b>主线程日志里有 traceId，异步线程日志里是 "-"</b>，
 * 于是一条链路在异步边界处断成两截，你只能靠时间戳猜它们是不是同一个请求。</p>
 *
 * <p>解决办法只有「捕获-恢复」这一步：<b>提交任务的那一刻</b>（此时还在父线程里、
 * ThreadLocal 还在）把上下文抓下来，在子线程执行前塞进去、执行后清掉。
 * 这正是 Spring 的 {@code TaskDecorator}、阿里的 {@code TransmittableThreadLocal}、
 * Sleuth 的 {@code LazyTraceExecutor} 做的事情——名字不同，套路完全一样：
 * <pre>
 * Runnable task = () -&gt; {
 *     Trace  saved  = TraceContext.current();   // ① 父线程里捕获
 *     Trace  parent = capturedTrace;            // ② 闭包带过去
 *     TraceContext.set(parent);                 // ③ 子线程里恢复
 *     try { task.run(); } finally { TraceContext.clear(); }  // ④ 子线程里清理
 * };
 * </pre>
 * 注意 ④ 同样必须 clear：线程池的线程会被复用，不清理就轮到下一个任务读到别人的 traceId。</p>
 *
 * <p><b>常见误区</b>：以为把 ThreadLocal 换成 {@code InheritableThreadLocal} 就好了。
 * 它只在 {@code new Thread()} 那一刻从父线程复制一次值。线程池里的线程是<b>早就创建好的</b>，
 * 创建时父线程根本不是现在处理请求的那条——复制过去的 traceId 是错的（或者为空）。
 * 所以 {@code InheritableThreadLocal} 在线程池面前完全无效，这是面试高频题。</p>
 */
@Component
public class Tracer {

    private final SpanCollector collector;
    private final MetricsRegistry registry;

    public Tracer(SpanCollector collector, MetricsRegistry registry) {
        this.collector = collector;
        this.registry = registry;
        registry.describe("trace_span_duration_ms", "单个 span 的耗时（毫秒）");
        registry.describe("trace_spans_total", "完成的 span 总数");
    }

    /**
     * 把一段逻辑包成一个子 span 并执行，返回结果。
     *
     * <p>父 span 从当前线程的 {@link TraceContext} 取；取不到说明这个线程没有上下文
     * （典型场景：定时任务、MQ 消费线程），此时<b>就地起一条新链路</b>，
     * 而不是抛异常——可观测性组件绝不能因为「没有上下文」把业务搞挂。</p>
     *
     * <p>注意 finally 里一定要把父 span 恢复回去：子 span 执行完，当前线程应该重新
     * 指向父 span，否则同一线程上后续的兄弟 span 会错误地挂到刚结束的子 span 下面。</p>
     */
    public <T> T span(String name, Supplier<T> body) {
        Trace parent = TraceContext.current();
        Trace self;
        boolean root = false;
        if (parent == null) {
            // 没有上下文：现场造一条链路，保证这个 span 也能被观测到
            self = new Trace(TraceContext.randomTraceId(), TraceContext.randomSpanId(), null, name);
            root = true;
        } else {
            self = parent.child(name);
        }
        long startNanos = System.nanoTime();
        TraceContext.set(self);
        try {
            T result = body.get();
            self.tag("status", "ok");
            return result;
        } catch (RuntimeException e) {
            self.tag("status", "error");
            self.tag("error.type", e.getClass().getSimpleName());
            self.tag("error.msg", truncate(e.getMessage(), 200));
            // 记录错误指标：这才是真正有用的告警信号（比「QPS 掉了」直观得多）
            registry.counter("trace_span_errors_total",
                    MetricsRegistry.labels("span", name, "type", e.getClass().getSimpleName())).inc();
            throw e;
        } finally {
            long costNanos = System.nanoTime() - startNanos;
            self.tag("duration.ms", String.valueOf(costNanos / 1_000_000L));
            collector.add(self.toMap(), costNanos / 1_000_000L);
            registry.counter("trace_spans_total", MetricsRegistry.labels("span", name)).inc();
            registry.timer("trace_span_duration_ms", MetricsRegistry.labels("span", name))
                    .record(costNanos);
            // 恢复父 span；root 场景直接清空
            if (root) {
                TraceContext.clear();
            } else {
                TraceContext.set(parent);
            }
        }
    }

    /** 无返回值的版本，省掉调用方写 {@code () -> { ...; return null; }} */
    public void span(String name, Runnable body) {
        span(name, () -> {
            body.run();
            return null;
        });
    }

    /**
     * <b>本实验的核心</b>：包装一个 Runnable，让它在<b>别的线程</b>里执行时仍带着父线程的 traceId。
     *
     * <p>必须在<b>父线程里</b>调用本方法（提交任务的那一刻），不能在子线程里调用——
     * 子线程里 {@code TraceContext.current()} 已经是空的了，捕获不到任何东西。
     * 这是「提交时捕获、执行时恢复」模型，也是 {@code TransmittableThreadLocal} 必须
     * 配合 {@code TtlRunnable.get()} 在提交侧包装的原因。</p>
     */
    public Runnable wrap(final Runnable task) {
        // ① 在父线程里把上下文抓下来（此刻 ThreadLocal 还有值）
        final Trace captured = TraceContext.current();
        return new Runnable() {
            @Override
            public void run() {
                // ② 进入子线程：记住子线程原有的值（线程池场景下可能是上一个任务的残留）
                Trace previous = TraceContext.current();
                TraceContext.set(captured);
                try {
                    task.run();
                } finally {
                    // ③ 恢复现场：还原子线程原来的状态，不能把上下文漏给下一个任务
                    if (previous == null) {
                        TraceContext.clear();
                    } else {
                        TraceContext.set(previous);
                    }
                }
            }
        };
    }

    /** Callable 版本：{@code CompletableFuture.supplyAsync(tracer.wrapCallable(...))} 用 */
    public <T> Callable<T> wrapCallable(final Callable<T> task) {
        final Trace captured = TraceContext.current();
        return new Callable<T>() {
            @Override
            public T call() throws Exception {
                Trace previous = TraceContext.current();
                TraceContext.set(captured);
                try {
                    return task.call();
                } finally {
                    if (previous == null) {
                        TraceContext.clear();
                    } else {
                        TraceContext.set(previous);
                    }
                }
            }
        };
    }

    /**
     * 造一条 depth 级嵌套调用链（A→B→C），每层 sleep 一点点让耗时可见。
     *
     * <p>返回扁平列表，每项带 {@code parentSpanId} 与 {@code depth}，
     * 前端靠这两个字段画缩进树。<b>真实 APM 的调用树不需要 depth 字段</b>——
     * 它由 parentSpanId 自己建树；这里加 depth 只是为了让页面渲染简单一点，
     * 属于"教学字段"，生产代码不该有。</p>
     *
     * @param depth 层级，1~8（必须夹逼：不限制的话一个请求就能把内存刷爆）
     */
    public List<Map<String, Object>> demoChain(int depth) {
        int d = depth < 1 ? 1 : (depth > 8 ? 8 : depth);
        final List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        walk("A", d, 1, out);
        return out;
    }

    /** 递归生成嵌套 span：名字按 A→B→C→D… 递增，每层 12~20ms */
    private void walk(String nodeName, int totalDepth, int level, final List<Map<String, Object>> out) {
        if (level > totalDepth) {
            return;
        }
        final String childName = String.valueOf((char) ('A' + level));
        final int nextLevel = level + 1;
        // span 名刻意只用 ASCII：这个名字会进指标标签，非 ASCII 在 Prometheus 文本里
        // 虽然合法但很难 grep，运维习惯是「名字英文、展示中文」。
        //
        // 坑：耗时只能在 span 结束之后才知道，所以这里先拿一个 map 引用塞进 out（父子顺序因此是
        // A→B→C），等 span(...) 返回后再把真实 durationMs 回填进去。直接在 body 里 toMap()
        // 打印耗时永远是 0——那一刻 span 还没结束。
        final Map<String, Object> self = new LinkedHashMap<String, Object>();
        final long startNanos = System.nanoTime();
        span("demo.node." + nodeName, () -> {
            sleepQuietly(8L + (level * 4L));
            Trace t = TraceContext.current();
            self.putAll(t.toMap());
            self.put("depth", level);
            out.add(self);
            if (nextLevel <= totalDepth) {
                walk(childName, totalDepth, nextLevel, out);
            }
            return null;
        });
        self.put("durationMs", (System.nanoTime() - startNanos) / 1_000_000L);
    }

    /**
     * 演示「不传递上下文」的后果：直接丢给一个裸线程池，ThreadLocal 必然是空的。
     */
    public Map<String, Object> runWithoutPropagation(final java.util.concurrent.ExecutorService pool) throws Exception {
        final Map<String, Object> box = new LinkedHashMap<String, Object>();
        pool.submit(new Runnable() {
            @Override
            public void run() {
                box.put("traceId", TraceContext.currentTraceId());
                box.put("spanId", TraceContext.currentSpanId());
                box.put("threadName", Thread.currentThread().getName());
            }
        }).get();
        return box;
    }

    /**
     * 演示「传递了上下文」：同一个线程池，但任务被 {@link #wrap(Runnable)} 包装过。
     */
    public Map<String, Object> runWithPropagation(final java.util.concurrent.ExecutorService pool) throws Exception {
        final Map<String, Object> box = new LinkedHashMap<String, Object>();
        pool.submit(wrap(new Runnable() {
            @Override
            public void run() {
                box.put("traceId", TraceContext.currentTraceId());
                box.put("spanId", TraceContext.currentSpanId());
                box.put("threadName", Thread.currentThread().getName());
            }
        })).get();
        return box;
    }

    private static void sleepQuietly(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            // 恢复中断标记：吞掉 InterruptedException 不恢复标志，会让上层无法感知停止信号
            Thread.currentThread().interrupt();
        }
    }

    private static String truncate(String s, int max) {
        if (s == null) {
            return "";
        }
        return s.length() <= max ? s : s.substring(0, max) + "…";
    }
}
