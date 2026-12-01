package com.example.cloud.lab.ops.metrics;

import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Timer（计时器）：记录「一段代码 / 一次请求耗时多少纳秒」，并在<b>服务端</b>算分位数。
 *
 * <p><b>本类存在的意义</b>：Spring Boot Actuator + Micrometer 里写
 * {@code Timer.builder("x").publishPercentiles(0.5,0.9,0.99).register(registry)} 就完事了，
 * 但那一行背后就是本类在做的事情——维护一个滑动窗口，每次记录耗时都重算分位数。
 * 手写一遍才知道「分位数是采样出来的，不是精确的」。</p>
 *
 * <p><b>为什么用环形数组而不是一直 add 到 List</b>：Timer 是被每个请求命中的热路径。
 * 用 {@code ArrayList} 会无限增长（内存泄漏）或需要每次截断（O(n) 拷贝）。
 * 环形数组写入是 O(1)、内存恒定；代价是「分位数只代表最近 N 个样本」。</p>
 *
 * <p><b>为什么不用「总耗时 / 次数」算平均</b>：平均值会骗人。100 个请求里 99 个 10ms、
 * 1 个 5000ms，平均 60ms 看着很健康，但那 1 个用户已经骂人了。P99 才是用户实际感受。
 * 这就是为什么所有 APM 都强调 P95/P99 而不是平均。</p>
 *
 * <p>并发说明：写用 {@link AtomicLong} 存 count/total/max，样本数组用 synchronized 保护。
 * 真 Micrometer 用 LongAdder + 无锁环形缓冲；这里是教学实现，synchronized 的争用
 * 在 QPS 几千以下是可忽略的。</p>
 */
public class Timer {

    private final String name;
    private final Map<String, String> labels;
    private final String key;

    /** 环形数组，长度来自 integrated.ops.metrics-ring-size */
    private final long[] samples;
    /** 下一个写入位置（环形） */
    private int cursor;
    /** 已写入的样本数，最多等于 samples.length */
    private int filled;

    private final AtomicLong count = new AtomicLong(0L);
    private final AtomicLong totalNanos = new AtomicLong(0L);
    private final AtomicLong maxNanos = new AtomicLong(0L);

    public Timer(String name, Map<String, String> labels, int ringSize) {
        this.name = name;
        this.labels = Collections.unmodifiableMap(new LinkedHashMap<String, String>(labels));
        this.key = MetricsRegistry.key(name, this.labels);
        this.samples = new long[Math.max(16, ringSize)];
    }

    /** 记录一次耗时（纳秒）。用 {@code System.nanoTime()} 的差值，不能用 currentTimeMillis（会被 NTP 校时回拨出负数）。 */
    public void record(long nanos) {
        if (nanos < 0L) {
            nanos = 0L;
        }
        count.incrementAndGet();
        totalNanos.addAndGet(nanos);
        // CAS 更新最大值：这里刻意不用 synchronized，因为它不在 samples 的临界区里
        long prev;
        do {
            prev = maxNanos.get();
            if (nanos <= prev) {
                break;
            }
        } while (!maxNanos.compareAndSet(prev, nanos));
        synchronized (samples) {
            samples[cursor] = nanos;
            cursor = (cursor + 1) % samples.length;
            if (filled < samples.length) {
                filled++;
            }
        }
    }

    /** 样本数（不是调用次数；窗口满了以后就固定等于窗口长度） */
    public int sampleCount() {
        synchronized (samples) {
            return filled;
        }
    }

    public long count() {
        return count.get();
    }

    public double totalMillis() {
        return totalNanos.get() / 1_000_000.0d;
    }

    public double meanMillis() {
        long c = count.get();
        return c == 0L ? 0.0d : totalNanos.get() / 1_000_000.0d / c;
    }

    public double maxMillis() {
        return maxNanos.get() / 1_000_000.0d;
    }

    /**
     * 计算分位数，返回<b>毫秒</b>。
     *
     * @param p 0.5 = P50，0.9 = P90，0.99 = P99
     *
     * <p>算法：把窗口内样本拷贝出来排序，取 {@code index = ceil(p * n) - 1}。
     * 这是「nearest-rank」法（Prometheus 的 histogram_quantile 用的是桶插值，两者结果会差一点，
     * 但量级一致）。排序是 O(n log n)，只在读取时发生，不影响热路径。</p>
     */
    public double percentile(double p) {
        long[] copy;
        int n;
        synchronized (samples) {
            if (filled == 0) {
                return 0.0d;
            }
            n = filled;
            copy = new long[n];
            // 环形数组可能还没绕满，也可能已经绕满——两种情况下有效元素都是 [0, filled)
            System.arraycopy(samples, 0, copy, 0, n);
        }
        Arrays.sort(copy);
        int idx = (int) Math.ceil(p * n) - 1;
        if (idx < 0) {
            idx = 0;
        }
        if (idx >= n) {
            idx = n - 1;
        }
        return copy[idx] / 1_000_000.0d;
    }

    public double p50() {
        return percentile(0.50d);
    }

    public double p90() {
        return percentile(0.90d);
    }

    public double p99() {
        return percentile(0.99d);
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
