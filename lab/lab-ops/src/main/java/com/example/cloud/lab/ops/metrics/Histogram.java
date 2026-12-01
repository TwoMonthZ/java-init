package com.example.cloud.lab.ops.metrics;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Histogram（直方图）：把耗时按<b>固定桶</b>计数，导出成
 * {@code xxx_bucket{le="200"}} 这样的累积计数。
 *
 * <p><b>这和 Timer 的分位数有什么区别，为什么不直接用 Timer</b>：
 * <ul>
 *   <li>Timer 的 P99 是<b>本进程</b>算出来的。一个服务部署 10 个副本，你拿到 10 个
 *       各自的 P99，<b>没法合并</b>成全局 P99（P99 不是可加量）。</li>
 *   <li>Histogram 导出的是桶计数，桶计数<b>可以跨实例相加</b>：
 *       把 10 个副本的 {@code le="200"} 加起来，服务端再用
 *       {@code histogram_quantile(0.99, sum by (le) (rate(x_bucket[5m])))} 算全局分位数。</li>
 * </ul>
 * 这就是「分位数要在服务端聚合」的真正含义：<b>可聚合的是桶，不是分位数</b>。
 * 所以 Prometheus 官方明确不推荐客户端算分位数（客户端算的 Summary 无法聚合）。</p>
 *
 * <p>桶是<b>累积</b>的：{@code le="500"} 的计数包含 {@code le="200"} 的计数。
 * 这是 Prometheus 的约定（{@code le} = less than or equal），
 * 展示时要还原成每档增量才能看出分布形状。</p>
 *
 * <p>桶边界<b>必须固定且事先定义</b>：一旦上线就不能改（改了历史数据的含义就变了）。
 * 本实验按 HTTP 接口的经验值给：10/50/100/200/500/1000/2000/5000/+Inf 毫秒。</p>
 */
public class Histogram {

    /** 默认桶边界（毫秒）。最后隐含一个 +Inf 桶，等于总观测次数。 */
    public static final long[] DEFAULT_BUCKETS_MS = {10L, 50L, 100L, 200L, 500L, 1000L, 2000L, 5000L};

    private final String name;
    private final Map<String, String> labels;
    private final String key;
    private final long[] bounds;
    /** 每个桶的计数。长度 = bounds.length + 1（最后一个放 +Inf） */
    private final AtomicLong[] buckets;
    private final AtomicLong count = new AtomicLong(0L);
    private final AtomicLong sumMs = new AtomicLong(0L);

    public Histogram(String name, Map<String, String> labels) {
        this(name, labels, DEFAULT_BUCKETS_MS);
    }

    public Histogram(String name, Map<String, String> labels, long[] bounds) {
        this.name = name;
        this.labels = Collections.unmodifiableMap(new LinkedHashMap<String, String>(labels));
        this.key = MetricsRegistry.key(name, this.labels);
        this.bounds = bounds.clone();
        this.buckets = new AtomicLong[this.bounds.length + 1];
        for (int i = 0; i < buckets.length; i++) {
            buckets[i] = new AtomicLong(0L);
        }
    }

    /**
     * 观测一个耗时（毫秒）。
     *
     * <p>注意：这里存的是<b>每档增量</b>（观测值落在哪一档就只加那一档），
     * 导出时才累加成 {@code le} 形式。存增量是为了让 {@code _count} 与
     * {@code +Inf} 桶天然一致，也便于页面画分布。</p>
     */
    public void observe(long ms) {
        if (ms < 0L) {
            ms = 0L;
        }
        int idx = bounds.length; // 默认落进 +Inf
        for (int i = 0; i < bounds.length; i++) {
            if (ms <= bounds[i]) {
                idx = i;
                break;
            }
        }
        buckets[idx].incrementAndGet();
        count.incrementAndGet();
        sumMs.addAndGet(ms);
    }

    /**
     * 导出累积计数：{@code [le=10, le=50, ..., le=5000, +Inf]}，长度 = bounds.length + 1。
     * 这就是 Prometheus 里 {@code _bucket} 系列的值。
     */
    public long[] cumulativeCounts() {
        long[] out = new long[buckets.length];
        long acc = 0L;
        for (int i = 0; i < buckets.length; i++) {
            acc += buckets[i].get();
            out[i] = acc;
        }
        return out;
    }

    /** 每档增量（非累积），页面画柱状图用这个更直观 */
    public long[] rawCounts() {
        long[] out = new long[buckets.length];
        for (int i = 0; i < buckets.length; i++) {
            out[i] = buckets[i].get();
        }
        return out;
    }

    public long count() {
        return count.get();
    }

    public double sumMs() {
        return sumMs.get();
    }

    public double meanMs() {
        long c = count.get();
        return c == 0L ? 0.0d : sumMs.get() / (double) c;
    }

    public long[] getBounds() {
        return bounds.clone();
    }

    /** 桶边界的文本形式，用于 PROMETHEUS 的 le 标签 */
    public String boundLabel(int i) {
        return i < bounds.length ? String.valueOf(bounds[i]) : "+Inf";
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
}
