package com.example.cloud.lab.ops.metrics;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Counter（计数器）：<b>只增不减</b>的单调累加值。
 *
 * <p>语义上它回答的问题是「一共发生了多少次」。典型用法：
 * {@code http_requests_total}、{@code order_created_total}、
 * {@code jvm_gc_collection_seconds_count}。名字习惯以 {@code _total} 结尾。</p>
 *
 * <p><b>为什么必须是只增的</b>：Prometheus 判断「计数器被重置」靠的是值变小这个信号
 * （进程重启后计数归零）。如果业务代码允许 {@code inc(-1)}，服务端就分不清
 * 「有 5 个请求」和「进程重启过」，{@code rate()} 会算出负数或尖刺。
 * 所以这里刻意不提供 {@code dec()} / {@code set()} 方法——API 即约束。</p>
 *
 * <p>并发安全：全部用 {@link AtomicLong}，因为埋点代码一定被多线程同时执行
 * （Tomcat 工作线程池）。</p>
 */
public class Counter {

    private final String name;
    private final Map<String, String> labels;
    /** 已拼好的 exposition 前缀：{@code name{k="v"}}，避免每次导出都重新拼字符串 */
    private final String key;
    private final AtomicLong value = new AtomicLong(0L);

    public Counter(String name, Map<String, String> labels) {
        this.name = name;
        this.labels = Collections.unmodifiableMap(new LinkedHashMap<String, String>(labels));
        this.key = MetricsRegistry.key(name, this.labels);
    }

    /** 加一。最常用的一种。 */
    public void inc() {
        value.incrementAndGet();
    }

    /**
     * 加一个正数（比如批量处理 100 条，一次加 100，而不是循环 100 次 inc）。
     *
     * <p>传 0 或负数直接忽略：负数会让计数器不再单调，见类注释。</p>
     */
    public void inc(long delta) {
        if (delta <= 0L) {
            return;
        }
        value.addAndGet(delta);
    }

    /** 当前累计值 */
    public long count() {
        return value.get();
    }

    public String getName() {
        return name;
    }

    public Map<String, String> getLabels() {
        return labels;
    }

    public String getKey() {
        return key;
    }

    /** 给 JSON 序列化用的别名，避免和 {@link #count()} 的语义混淆 */
    public long getValue() {
        return value.get();
    }
}
