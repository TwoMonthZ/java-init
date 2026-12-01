package com.example.cloud.lab.redis.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.RedisCallback;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Pipeline 实验：把 N 次网络往返压成 1 次。
 *
 * <p>Redis 的单条命令很快（本机 0.1ms 级），但<b>每次往返都要一次网络</b>。
 * 1000 次 GET 如果一条条发，耗时 ≈ 1000 × RTT；用 pipeline 打包发过去，
 * 耗时 ≈ 1 × RTT + 服务端处理 1000 条的时间。差的是数量级。</p>
 *
 * <p>本实验同时对照三种批量方式，这是面试常问、也是生产上最容易用错的地方：</p>
 * <ol>
 *   <li><b>逐条</b>：{@code for + get()}。最简单，最慢。</li>
 *   <li><b>pipeline</b>：{@code executePipelined(...)}。客户端把命令攒在发送缓冲里一次发出，
 *       服务端逐条执行、结果一次回来。<b>不保证原子性</b>——中间可能插入别的客户端的命令。</li>
 *   <li><b>MGET</b>：服务端原生多 key 命令。比 pipeline 更省（一条命令），
 *       但<b>在 Cluster 下要求所有 key 同 slot</b>，否则 CROSSSLOT。</li>
 * </ol>
 *
 * <p><b>pipeline 的两个坑</b>：①攒太多会撑爆客户端发送缓冲 / 服务端输出缓冲
 * （{@code client-output-buffer-limit normal} 默认 0 即不限，但内存会涨），
 * 生产上要<b>分批</b>（比如每 500 条 flush 一次）；②pipeline 里的命令如果有一条错，
 * 其余仍会执行，错误只在结果数组的对应位置体现——<b>不能当事务用</b>。</p>
 */
@Service
public class PipelineLab {

    private static final Logger log = LoggerFactory.getLogger(PipelineLab.class);

    private static final String PREFIX = "lab:pipe:item:";

    private final StringRedisTemplate redis;

    public PipelineLab(StringRedisTemplate redis) {
        this.redis = redis;
    }

    /**
     * 三种方式写 N 个 key，返回各自耗时。
     *
     * @param count    写多少个 key
     * @param batchSize pipeline 每批 flush 的条数（0 或负数表示不分批）
     */
    public Map<String, Object> write(int count, int batchSize) {
        int n = Math.max(1, Math.min(count, 20000));
        int batch = batchSize <= 0 ? n : Math.max(1, batchSize);
        cleanup();

        // ---------- 1. 逐条 ----------
        long t0 = System.currentTimeMillis();
        for (int i = 0; i < n; i++) {
            redis.opsForValue().set(PREFIX + i, "v" + i);
        }
        long oneByOne = System.currentTimeMillis() - t0;

        // ---------- 2. pipeline（分批） ----------
        cleanup();
        long t1 = System.currentTimeMillis();
        for (int start = 0; start < n; start += batch) {
            final int from = start;
            final int to = Math.min(n, start + batch);
            redis.executePipelined((RedisCallback<Object>) connection -> {
                for (int i = from; i < to; i++) {
                    connection.set((PREFIX + i).getBytes(StandardCharsets.UTF_8),
                            ("v" + i).getBytes(StandardCharsets.UTF_8));
                }
                // 返回 null 是 pipeline 的约定：结果由框架按命令顺序收集
                return null;
            });
        }
        long pipelined = System.currentTimeMillis() - t1;

        // ---------- 3. MGET（读侧对比，写侧没有等价命令） ----------
        long t2 = System.currentTimeMillis();
        List<String> keys = new ArrayList<String>(n);
        for (int i = 0; i < n; i++) {
            keys.add(PREFIX + i);
        }
        // 分批 mget，避免一次传太多 key 撑爆请求包
        int mgetBatch = 500;
        int nonNull = 0;
        for (int start = 0; start < keys.size(); start += mgetBatch) {
            List<String> slice = keys.subList(start, Math.min(keys.size(), start + mgetBatch));
            List<String> values = redis.opsForValue().multiGet(slice);
            if (values != null) {
                for (String v : values) {
                    if (v != null) {
                        nonNull++;
                    }
                }
            }
        }
        long mget = System.currentTimeMillis() - t2;

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("count", Integer.valueOf(n));
        out.put("pipelineBatchSize", Integer.valueOf(batch));
        out.put("oneByOneMs", Long.valueOf(oneByOne));
        out.put("pipelineMs", Long.valueOf(pipelined));
        out.put("mgetReadMs", Long.valueOf(mget));
        out.put("mgetHits", Integer.valueOf(nonNull));
        out.put("speedup", oneByOne > 0
                ? Double.valueOf(Math.round(pipelined * 100.0 / Math.max(1, oneByOne)) / 100.0)
                : Double.valueOf(0));
        out.put("speedupText", "pipeline 耗时是逐条的 " + (oneByOne > 0
                ? (Math.round(pipelined * 100.0 / Math.max(1, oneByOne)) + "%")
                : "-") + "（越小越快）");
        out.put("why", "逐条 = N 次网络往返；pipeline = N/batchSize 次往返。"
                + "网络 RTT 越大（跨机房、跨可用区），差距越明显。本机 RTT 极小，"
                + "所以看到的差距已经是「最不利」的情况了。");
        out.put("caution", "pipeline 不保证原子性，不能当事务用；"
                + "批量太大要用 batchSize 分批，否则会撑爆客户端/服务端缓冲。");

        cleanup();
        return out;
    }

    /**
     * 演示 pipeline 与事务的区别：pipeline 里一条命令失败，其余照常执行。
     *
     * <p><b>这里有一个真实的坑值得记住</b>：Spring Data Redis 的
     * {@code executePipelined} 在<b>任意一条命令失败</b>时会抛
     * {@code RedisPipelineException}（"Pipeline contained one or more invalid commands"）。
     * 但它抛异常<b>不代表整批回滚</b>——Redis 服务端已经把前面成功的命令执行掉了，
     * 客户端只是"没法把结果集完整交给你"。</p>
     *
     * <p>所以正确的处理方式是：<b>catch 住这个异常，然后自己去查证哪些写生效了</b>。
     * 本方法就是这么做的，并把"抛异常了但前后两条 SET 都在"这个事实直接展示出来。</p>
     */
    public Map<String, Object> errorIsolation() {
        cleanup();
        final String good1 = PREFIX + "ok1";
        final String bad = PREFIX + "notanumber";   // 下面会拿它做 INCR，必然报错
        final String good2 = PREFIX + "ok2";

        redis.opsForValue().set(bad, "abc");

        String thrown = null;
        List<Object> results = new ArrayList<Object>();
        try {
            List<Object> raw = redis.executePipelined((RedisCallback<Object>) connection -> {
                byte[] g1 = good1.getBytes(StandardCharsets.UTF_8);
                byte[] b = bad.getBytes(StandardCharsets.UTF_8);
                byte[] g2 = good2.getBytes(StandardCharsets.UTF_8);
                connection.set(g1, "1".getBytes(StandardCharsets.UTF_8));
                // 对非数字执行 INCR：服务端返回错误
                connection.incr(b);
                connection.set(g2, "2".getBytes(StandardCharsets.UTF_8));
                return null;
            });
            if (raw != null) {
                results.addAll(raw);
            }
        } catch (RuntimeException e) {
            // 关键：异常被吞掉在这里。整批并没有回滚。
            thrown = e.getClass().getSimpleName() + ": " + e.getMessage();
            log.info("[PIPELINE] executePipelined 抛异常（但整批未回滚）：{}", e.toString());
        }

        boolean g1 = redis.hasKey(good1);
        boolean g2 = redis.hasKey(good2);

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        List<String> shown = new ArrayList<String>();
        for (Object r : results) {
            shown.add(r == null ? "null" : String.valueOf(r));
        }
        out.put("pipelineResults", shown);
        out.put("exceptionThrown", thrown);
        out.put("good1Written", Boolean.valueOf(g1));
        out.put("good2Written", Boolean.valueOf(g2));
        out.put("conclusion", "中间那条 INCR 报错，Spring Data Redis 抛了 RedisPipelineException，"
                + "但前后两条 SET "
                + (g1 && g2 ? "都写成功了" : "没有全部成功（本机行为异常，请查看日志）")
                + " —— pipeline 只是「打包发送」，不是「要么全成功要么全失败」。"
                + "需要原子性请用 MULTI/EXEC 或 Lua。");
        out.put("gotcha", "很多人以为 executePipelined 抛异常就代表没执行，于是安心重试——"
                + "结果同一批写被做了两次。正确姿势是：要么用 Lua/事务保证原子，"
                + "要么操作本身必须幂等。");
        cleanup();
        return out;
    }

    public int cleanup() {
        org.springframework.data.redis.core.Cursor<byte[]> cursor = null;
        int deleted = 0;
        try {
            cursor = redis.getConnectionFactory().getConnection().scan(
                    org.springframework.data.redis.core.ScanOptions.scanOptions()
                            .match(PREFIX + "*").count(500).build());
            List<String> batch = new ArrayList<String>();
            while (cursor.hasNext()) {
                batch.add(new String(cursor.next(), StandardCharsets.UTF_8));
                if (batch.size() >= 500) {
                    Long n = redis.delete(batch);
                    deleted += n == null ? 0 : n.intValue();
                    batch.clear();
                }
            }
            if (!batch.isEmpty()) {
                Long n = redis.delete(batch);
                deleted += n == null ? 0 : n.intValue();
            }
        } catch (Exception e) {
            log.warn("清理 pipeline 实验 key 失败：{}", e.toString());
        } finally {
            if (cursor != null) {
                try {
                    cursor.close();
                } catch (Exception ignore) {
                    // 忽略
                }
            }
        }
        return deleted;
    }
}
