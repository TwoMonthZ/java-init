package com.example.cloud.lab.ops.tracing;

import com.example.cloud.lab.ops.config.OpsProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * span 的<b>内存环形缓冲</b>：保留最近 N 条已完成的 span，供 {@code /ops/trace/recent} 查看。
 *
 * <p><b>真实的 APM（SkyWalking / Zipkin / Jaeger）这一层是「上报器」</b>：
 * 它把 span 批量发到 Collector（gRPC/HTTP/Kafka），再由 Collector 写 Elasticsearch。
 * 本实验用内存环形数组替代，是为了让你看清分工——<b>「采集」和「存储展示」是两件独立的事</b>。
 * 换成真实上报，只需要把 {@link #add} 里的数组写入改成异步入队，其余代码一行不用改。</p>
 *
 * <p><b>为什么必须是环形缓冲而不是 List</b>：
 * <ul>
 *   <li>这是个<b>只增不减</b>的写入场景，用 List 就是内存泄漏，迟早 OOM。
 *       学习环境跑一天、每请求 3 个 span，几天就是百万对象。</li>
 *   <li>环形数组内存恒定（O(N) 且 N 固定），写入 O(1)，不需要清理线程。</li>
 *   <li>代价是「只保留最近 N 条」——真实 APM 用采样率（比如 1% 或每秒最多 100 条）
 *       解决同样的问题，本质是同一个权衡：<b>可观测性数据必须是有界的，否则它会拖死被观测的系统</b>。</li>
 * </ul></p>
 *
 * <p>并发：写多读少，且读的是「最近一份快照」，所以用 synchronized 包住小段临界区即可。
 * 真实实现会用 {@code ArrayBlockingQueue} + 消费者线程，把写路径彻底无锁化。</p>
 */
@Component
public class SpanCollector {

    private final int capacity;
    private final Map<String, Object>[] ring;
    private final long[] costs;
    private int cursor;
    private int filled;
    /** 累计写入条数（不等于缓冲里的条数，缓冲绕回去后会覆盖） */
    private long totalAdded;

    @SuppressWarnings("unchecked")
    public SpanCollector(OpsProperties props) {
        this.capacity = Math.max(16, props.getSpanRingSize());
        this.ring = new Map[this.capacity];
        this.costs = new long[this.capacity];
    }

    /**
     * 收一条 span。
     *
     * @param span  扁平化的 span（来自 {@link Trace#toMap()}）
     * @param costMs 这一跳的耗时
     */
    public synchronized void add(Map<String, Object> span, long costMs) {
        if (span == null) {
            return;
        }
        // 补上耗时字段，页面直接读它画「每层耗时」
        span.put("durationMs", costMs);
        span.put("seq", totalAdded + 1);
        ring[cursor] = span;
        costs[cursor] = costMs;
        cursor = (cursor + 1) % capacity;
        if (filled < capacity) {
            filled++;
        }
        totalAdded++;
    }

    /**
     * 最近的 span，<b>新的在前</b>。
     *
     * @param limit 最多返回多少条；{@code <=0} 表示「缓冲里全部」
     */
    public synchronized List<Map<String, Object>> recent(int limit) {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        int max = (limit <= 0 || limit > filled) ? filled : limit;
        for (int i = 1; i <= max; i++) {
            // 从 cursor-1 往回走，环形数组要 +capacity 再取模避免负数
            int idx = ((cursor - i) % capacity + capacity) % capacity;
            Map<String, Object> m = ring[idx];
            if (m != null) {
                out.add(m);
            }
        }
        return out;
    }

    /** 按 traceId 过滤：这才是「捞一条链路」的真实用法（日志/APM 里都是这个入口） */
    public synchronized List<Map<String, Object>> byTraceId(String traceId, int limit) {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        if (traceId == null || traceId.isEmpty()) {
            return out;
        }
        int max = (limit <= 0 || limit > filled) ? filled : limit;
        for (int i = 1; i <= max; i++) {
            int idx = ((cursor - i) % capacity + capacity) % capacity;
            Map<String, Object> m = ring[idx];
            if (m != null && traceId.equals(m.get("traceId"))) {
                out.add(m);
            }
        }
        return out;
    }

    /** 缓冲里当前条数 */
    public synchronized int size() {
        return filled;
    }

    /** 累计采集条数（含已被覆盖的） */
    public synchronized long total() {
        return totalAdded;
    }

    /** 平均耗时，只统计有效样本 */
    public synchronized double avgCostMs() {
        if (filled == 0) {
            return 0.0d;
        }
        long sum = 0L;
        for (int i = 0; i < filled; i++) {
            sum += costs[i];
        }
        return sum / (double) filled;
    }

    public int capacity() {
        return capacity;
    }

    /** 给 /ops/state 用的摘要 */
    public synchronized Map<String, Object> stats() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("capacity", capacity);
        m.put("size", filled);
        m.put("total", totalAdded);
        m.put("avgCostMs", Math.round(avgCostMs() * 1000.0d) / 1000.0d);
        return m;
    }

    /** 清空（调试用，真实系统不会让人随手清库） */
    public synchronized void reset() {
        for (int i = 0; i < capacity; i++) {
            ring[i] = null;
            costs[i] = 0L;
        }
        cursor = 0;
        filled = 0;
        totalAdded = 0L;
    }

    /** 只读快照，主要给测试用 */
    public synchronized List<Map<String, Object>> all() {
        return Collections.unmodifiableList(recent(0));
    }
}
