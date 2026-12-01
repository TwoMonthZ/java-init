package com.example.cloud.lab.ops.metrics;

import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Gauge（仪表盘）：<b>可上可下</b>的瞬时快照。
 *
 * <p>它回答的问题是「现在是多少」：当前在线连接数、队列积压长度、堆内存已用字节、
 * 线程池活跃线程数。Gauge 的语义和 Counter 正好相反——它的值没有累积含义，
 * 所以 {@code rate()} 对 Gauge 没有意义，只能看「此刻」或做平均。</p>
 *
 * <p><b>为什么 Gauge 需要 set 而不是 inc</b>：因为它的数据源是「某个时刻的观测值」
 * （比如 {@code MemoryMXBean.getHeapMemoryUsage().getUsed()}），每次采集都是覆盖式的。
 * 如果这里也做成累加，就会得到一条只会往上走的直线，等于丢掉了「下降了」这个信息。</p>
 *
 * <p>本实验只存 long，够覆盖 99% 的场景（字节、条数、连接数）。
 * 真实 Micrometer 里 Gauge 通常绑定一个 {@code Supplier<Number>}，
 * 也就是「拉模式」——Prometheus 抓取时才去问一次，避免业务方忘记 set 导致值永远停在旧值。</p>
 */
public class Gauge {

    private final String name;
    private final Map<String, String> labels;
    private final String key;
    private final AtomicLong value = new AtomicLong(0L);

    public Gauge(String name, Map<String, String> labels) {
        this.name = name;
        this.labels = Collections.unmodifiableMap(new LinkedHashMap<String, String>(labels));
        this.key = MetricsRegistry.key(name, this.labels);
    }

    public void set(long v) {
        value.set(v);
    }

    public long get() {
        return value.get();
    }

    /** 自增 1（Gauge 也允许 inc，等价于 set(get()+1)，但并发下不是原子的，仅用于单写场景） */
    public void inc() {
        value.incrementAndGet();
    }

    public void dec() {
        value.decrementAndGet();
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

    /** JSON 序列化别名 */
    public long getValue() {
        return value.get();
    }
}
