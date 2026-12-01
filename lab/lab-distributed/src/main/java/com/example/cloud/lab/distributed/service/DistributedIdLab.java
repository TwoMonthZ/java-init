package com.example.cloud.lab.distributed.service;

import com.example.cloud.lab.distributed.config.DistProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

/**
 * 实验 6：分布式 ID 与时钟。
 *
 * <pre>
 * 本类要证明的现象：
 *   「生成一个不重复的数字」这件事，在单机是自增主键，在分布式里立刻变成三个问题：
 *   有序性（能不能做范围查询/排序）、性能（一次生成要几次网络往返）、唯一性（靠什么保证）。
 *   三种方案各生成 10000 个 ID，把它们的取舍摆在同一条时间轴上对比。
 *
 * 一、UUID：无序、128 位、本地生成零网络开销。
 *   优点：不需要任何协调者，永远不撞（概率意义上），单机百万级 QPS。
 *   致命缺点：<b>无序</b>。作为 InnoDB 主键时，随机插入会让 B+ 树频繁分裂页，
 *   写入放大、缓存命中率暴跌；而且 128 位在索引里很占空间，通常要转成 BINARY(16)。
 *   适合：日志 traceId、临时文件名、不需要做范围查询的场景。
 *
 * 二、Redis INCR：严格递增、但要一次网络往返。
 *   优点：全局单调递增，天然有序，能做「按时间排序」「游标分页」「生成订单号」。
 *   缺点：① 每次生成都依赖 Redis，Redis 抖动直接变成业务延迟；
 *         ② 单 key 是热点，QPS 有上限（一般几万到十万，再高要用分段/号段模式）；
 *         ③ 持久化配置不当会重复发号（Redis 主从切换丢数据 = 号段回退 = ID 重复）。
 *   生产里的常见改良是「号段模式」：一次取 1000 个号缓存在本地，用完再取，
 *   把网络往返摊到 1/1000，代价是重启会浪费一段号。
 *
 * 三、雪花算法（Snowflake）：41 位时间戳 + 10 位机器号 + 12 位序列。
 *   位分布：0 | 41 位毫秒时间戳 | 10 位机器号 | 12 位序列 = 64 位 long。
 *   · 41 位毫秒 ≈ 69 年（从自定义纪元算起），本实验纪元取 2020-01-01。
 *   · 10 位机器号 = 1024 台（可以拆成 5 位机房 + 5 位机器）。
 *   · 12 位序列 = 同一毫秒内每台机器最多 4096 个 ID，即单机约 409.6 万/秒。
 *   优点：本地生成、趋势递增（按时间）、64 位刚好塞进 long、性能和有序性兼得。
 *   <b>两个致命依赖</b>：
 *
 *   依赖① 时钟回拨。
 *     ID 的唯一性建立在「时间戳单调递增」上。一旦 System.currentTimeMillis() 变小
 *     （NTP 校时、运维改时间、虚拟机迁移/快照恢复），就可能生成和之前<b>完全相同</b>的 ID：
 *     同一毫秒、同一机器号、同一序列号。这不是理论风险，是真实发生过的生产事故。
 *     本类的处理策略（nextId() 里标了 CLOCK-ROLLBACK）：
 *       - 回拨幅度小（<= 5ms）：自旋等待时钟追上，几乎无感；
 *       - 回拨幅度大（> 5ms）：直接抛异常，宁可这一次发号失败，也绝不发出可能重复的 ID。
 *     为什么不干脆用「回拨时把序列号 +1」硬扛：那只是把冲突窗口往后推，
 *     并且在时钟持续回拨时会不断溢出，掩盖问题比暴露问题危险得多。
 *
 *   依赖② 机器号分配。
 *     10 位机器号必须全局唯一。两台机器用了同一个 workerId，同一毫秒里又恰好都取了
 *     同一个序列号，就会生成一模一样的 ID——而且这种重复<b>没有任何运行时报错</b>，
 *     等到主键冲突或者数据错乱时才会发现。
 *     正确的做法：靠配置中心/数据库自增/K8s StatefulSet 序号来分配，
 *     并且在启动时做占用检测（谁占了哪个 workerId，要能查）。
 *     本实验把它放进 integrated.dist.snowflake-worker-id，就是为了让你把它改两次、重启两次，
 *     亲眼看到「同一个时间戳下，不同 workerId 生成的 ID 只差中间那 10 位」。
 * </pre>
 */
@Service
public class DistributedIdLab {

    private static final Logger log = LoggerFactory.getLogger(DistributedIdLab.class);

    /** 序列号位数：12 位 -> 每毫秒 4096 个。 */
    private static final long SEQUENCE_BITS = 12L;
    /** 机器号位数：10 位 -> 1024 台。 */
    private static final long WORKER_ID_BITS = 10L;
    /** 时间戳位数：41 位。 */
    private static final long TIMESTAMP_BITS = 41L;

    private static final long MAX_SEQUENCE = ~(-1L << SEQUENCE_BITS);        // 4095
    private static final long MAX_WORKER_ID = ~(-1L << WORKER_ID_BITS);      // 1023
    private static final long WORKER_ID_SHIFT = SEQUENCE_BITS;               // 12
    private static final long TIMESTAMP_SHIFT = SEQUENCE_BITS + WORKER_ID_BITS; // 22

    /**
     * 自定义纪元：2020-01-01 00:00:00 UTC 的毫秒值。
     * 为什么不用 1970：41 位只够 69 年，从 1970 算起 2039 年就溢出了；
     * 从一个「项目开始的时间」算起，能多用几十年。纪元一旦上线就不能改，改了会和历史 ID 冲突。
     */
    private static final long EPOCH = 1577836800000L;

    /** 允许自旋等待的最大回拨幅度。超过就报错，不硬扛。 */
    private static final long MAX_TOLERATED_ROLLBACK_MS = 5L;

    private final StringRedisTemplate redis;
    private final DistProperties props;

    /** 上一次发号用的时间戳，用于检测时钟回拨。 */
    private long lastTimestamp = -1L;
    /** 当前毫秒内已用到第几个序列号。 */
    private long sequence = 0L;
    /** 累计检测到的回拨次数，页面上展示「这台机器有没有被时钟坑过」。 */
    private long rollbackDetected = 0L;
    /** 累计因为回拨幅度过大而拒绝发号的次数。 */
    private long rollbackRejected = 0L;

    public DistributedIdLab(StringRedisTemplate redis, DistProperties props) {
        this.redis = redis;
        this.props = props;
    }

    /**
     * 主入口：按类型生成 count 个 ID 并给出统计。
     *
     * @param type  uuid / redis / snowflake，其他值按 uuid 处理
     * @param count 生成数量，默认 10000，上限 100000（再高接口会变慢，教学用不着）
     */
    public Map<String, Object> run(String type, int count) {
        String t = (type == null || type.trim().isEmpty()) ? "snowflake" : type.trim().toLowerCase();
        int n = Math.max(1, Math.min(count <= 0 ? 10000 : count, 100000));

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("type", t);
        out.put("count", n);
        out.put("workerId", props.getSnowflakeWorkerId());
        out.put("epoch", EPOCH);

        if ("uuid".equals(t)) {
            out.put("result", uuid(n));
        } else if ("redis".equals(t)) {
            out.put("result", redisIncr(n));
        } else {
            out.put("result", snowflake(n));
        }
        out.put("all", overview(n));
        out.put("conclusion", "UUID 赢在「零协调」，输在「无序」；Redis INCR 赢在「严格递增」，"
                + "输在「每次都要一次往返，且 Redis 成为单点」；雪花赢在「本地生成 + 趋势递增」，"
                + "代价是「时钟和机器号这两个隐含假设必须由你自己守住」。"
                + "三者没有优劣，只有把哪个约束放在第一位");
        return out;
    }

    // ------------------------------------------------------------------
    // A：UUID
    // ------------------------------------------------------------------

    private Map<String, Object> uuid(int n) {
        long t0 = System.nanoTime();
        List<String> sample = new ArrayList<String>(Math.min(n, 10));
        Set<String> uniq = new HashSet<String>(Math.min(n * 2, 200000));
        long minLen = Long.MAX_VALUE;
        long maxLen = 0;

        for (int i = 0; i < n; i++) {
            String id = UUID.randomUUID().toString().replace("-", "");
            uniq.add(id);
            if (sample.size() < 10) {
                sample.add(id);
            }
            minLen = Math.min(minLen, id.length());
            maxLen = Math.max(maxLen, id.length());
        }
        long costMs = Math.max(1L, (System.nanoTime() - t0) / 1000000L);

        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("scheme", "A");
        m.put("title", "UUID（v4 随机）");
        m.put("sample", sample);
        m.put("uniqueCount", uniq.size());
        m.put("duplicated", n - uniq.size());
        m.put("ordered", false);
        m.put("bits", 128);
        Map<String, Object> uuidLayout = new LinkedHashMap<String, Object>();
        uuidLayout.put("random", 122);
        uuidLayout.put("version", 4);
        uuidLayout.put("variant", 2);
        m.put("bitsLayout", uuidLayout);
        m.put("lengthChars", maxLen == 0 ? 32 : maxLen);
        m.put("qps", n * 1000L / costMs);
        m.put("costMs", costMs);
        m.put("note", "128 位随机，本机生成、零网络开销，QPS 只受 CPU 限制。"
                + "但<b>无序</b>：相邻两次生成的值在数值上毫无关系。"
                + "拿它当 InnoDB 主键 = 每次插入都落在 B+ 树中间，页分裂 + 随机 IO，"
                + "写入性能会掉一个数量级；而且 32 字符在索引里太占地方");
        return m;
    }

    // ------------------------------------------------------------------
    // B：Redis INCR
    // ------------------------------------------------------------------

    /**
     * Redis INCR：每生成一个就是一次网络往返。
     * 这里<b>真的发 n 次 INCR</b>（n 默认 10000），是为了让页面上的 qps 反映真实代价，
     * 而不是编一个好看的数字。想看真实生产的做法，请搜「号段模式」。
     */
    private Map<String, Object> redisIncr(int n) {
        long t0 = System.nanoTime();
        List<String> sample = new ArrayList<String>(10);
        String key = "dist:id:redis:seq";
        Set<String> uniq = new HashSet<String>(Math.min(n * 2, 200000));
        long first = -1;
        long last = -1;
        long monotonicBreaks = 0;
        long prev = -1;

        try {
            for (int i = 0; i < n; i++) {
                Long v = redis.opsForValue().increment(key);
                if (v == null) {
                    continue;
                }
                long val = v.longValue();
                if (first < 0) {
                    first = val;
                }
                last = val;
                if (prev >= 0 && val != prev + 1) {
                    monotonicBreaks++;
                }
                prev = val;
                uniq.add(String.valueOf(val));
                if (sample.size() < 10) {
                    sample.add(String.valueOf(val));
                }
            }
        } catch (RuntimeException e) {
            log.warn("Redis 生成 ID 失败：{}", e.getMessage());
            Map<String, Object> err = new LinkedHashMap<String, Object>();
            err.put("scheme", "B");
            err.put("title", "Redis INCR");
            err.put("available", false);
            err.put("error", e.getMessage());
            err.put("note", "Redis 不可用。这个失败本身就是 Redis 自增方案最大的问题："
                    + "<b>发号链路被引入了一次远程调用</b>，Redis 抖一下，业务就得等或失败。"
                    + "生产里通常用号段模式把往返摊薄，或者干脆换成雪花这类本地生成方案");
            err.put("sample", sample);
            err.put("uniqueCount", uniq.size());
            err.put("ordered", true);
            err.put("bits", 64);
            err.put("qps", 0);
            return err;
        }

        long costMs = Math.max(1L, (System.nanoTime() - t0) / 1000000L);
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("scheme", "B");
        m.put("title", "Redis INCR（严格递增）");
        m.put("available", true);
        m.put("sample", sample);
        m.put("uniqueCount", uniq.size());
        m.put("duplicated", n - uniq.size());
        m.put("ordered", true);
        m.put("bits", 64);
        m.put("firstId", first);
        m.put("lastId", last);
        m.put("span", last - first + 1);
        m.put("monotonicBreaks", monotonicBreaks);
        m.put("qps", n * 1000L / costMs);
        m.put("costMs", costMs);
        m.put("key", key);
        m.put("note", "严格递增、绝不重复（只要 Redis 不丢数据），能做排序和范围查询。"
                + "代价是<b>每个 ID 一次网络往返</b>：本次 " + n + " 个 ID 用了 " + costMs + "ms，"
                + "QPS≈" + (n * 1000L / costMs) + "，这个上限是 Redis RTT 决定的，不是 CPU。"
                + "注意 monotonicBreaks>0 说明中间有别的请求插进来抢了号——它是单调的，但不是「连续」的");
        return m;
    }

    // ------------------------------------------------------------------
    // C：雪花算法
    // ------------------------------------------------------------------

    private Map<String, Object> snowflake(int n) {
        long workerId = props.getSnowflakeWorkerId() & MAX_WORKER_ID;
        long t0 = System.nanoTime();
        List<String> sample = new ArrayList<String>(10);
        List<Long> sampleTs = new ArrayList<Long>(10);
        Set<Long> uniq = new HashSet<Long>(Math.min(n * 2, 200000));
        long firstId = -1;
        long lastId = -1;
        long duplicates = 0;

        for (int i = 0; i < n; i++) {
            long id;
            try {
                id = nextId(workerId);
            } catch (IllegalStateException e) {
                // 时钟回拨超过容忍阈值：宁可让这次发号失败，也不发可能重复的 ID。
                log.error("雪花发号被拒：{}", e.getMessage());
                Map<String, Object> err = new LinkedHashMap<String, Object>();
                err.put("scheme", "C");
                err.put("title", "雪花算法（Snowflake）");
                err.put("available", false);
                err.put("error", e.getMessage());
                err.put("clockRollbackDetected", rollbackDetected);
                err.put("note", "本机时钟回拨超过 " + MAX_TOLERATED_ROLLBACK_MS + "ms，发号被主动拒绝。"
                        + "这是<b>故意</b>的：雪花 ID 的唯一性完全建立在前缀时间戳单调上，"
                        + "回拨时继续发号就是在制造重复 ID。真实系统里这里要配合告警——"
                        + "因为「发号失败」是可观测的，而「发了重复 ID」通常要在数据错乱时才被发现");
                return err;
            }
            long val = id;
            if (firstId < 0) {
                firstId = val;
            }
            lastId = val;
            if (!uniq.add(val)) {
                duplicates++;
            }
            if (sample.size() < 10) {
                sample.add(String.valueOf(val));
                sampleTs.add(extractTimestamp(val, workerId));
            }
        }
        long costMs = Math.max(1L, (System.nanoTime() - t0) / 1000000L);

        // 雪花的天花板是物理的：12 位序列 = 每毫秒最多 4096 个 = 409.6 万/秒。
        // 本机发 10000 个只要 2~3ms，按 n*1000/costMs 硬算会得到 500 万/秒——
        // 直接超过理论上限，自相矛盾。根因是毫秒计时器在 1~3ms 量级下分辨率不够
        // （真实耗时可能是 2.4ms，被取整成 2ms，QPS 就虚高 20%）。
        // 判据不看耗时长短，只看算出来的值是否越过物理上限：越过就说明计时不准，
        // 此时报上限并标注；没越过就是可信的实测值。
        long measuredQps = n * 1000L / costMs;
        long qpsCeiling = 4096L * 1000L;
        boolean qpsReliable = measuredQps <= qpsCeiling;

        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("scheme", "C");
        m.put("title", "雪花算法（Snowflake）");
        m.put("available", true);
        m.put("sample", sample);
        m.put("sampleTimestamps", sampleTs);
        m.put("uniqueCount", uniq.size());
        m.put("duplicated", duplicates);
        m.put("ordered", true);
        m.put("bits", 64);
        Map<String, Object> layout = new LinkedHashMap<String, Object>();
        layout.put("sign", 1);
        layout.put("timestamp", TIMESTAMP_BITS);
        layout.put("worker", WORKER_ID_BITS);
        layout.put("sequence", SEQUENCE_BITS);
        m.put("bitsLayout", layout);
        m.put("workerId", workerId);
        m.put("epoch", EPOCH);
        m.put("qps", qpsReliable ? measuredQps : qpsCeiling);
        m.put("qpsCeiling", qpsCeiling);
        m.put("qpsReliable", qpsReliable);
        m.put("costMs", costMs);
        m.put("clockRollbackDetected", rollbackDetected);
        m.put("clockRollbackRejected", rollbackRejected);
        m.put("note", "本地生成、趋势递增（同一毫秒内递增，跨毫秒严格递增），单机上限 409.6 万/秒。"
                + "本次 " + n + " 个 ID 用了 " + costMs + "ms。"
                + (qpsReliable
                        ? "实测 QPS≈" + measuredQps + "（低于物理上限，可信）。"
                        : "实测值越过了 409.6 万/秒的物理上限，说明 " + costMs + "ms 的计时分辨率不够，"
                                + "页面改显理论上限；把 count 调到 50000 以上再跑能测出真实值（上限 100000）。")
                + "两个隐含假设都由<b>你的运维</b>负责：时钟不回拨、workerId 不重复。"
                + "代码里能做的只有「回拨检测 + 拒绝发号」，机器号唯一性必须靠外部分配机制保证");
        m.put("rollbackNote", "本类的回拨检测就在 nextId() 里：lastTimestamp > 当前时间即判定回拨。"
                + "小回拨自旋等待，大回拨直接抛异常。这段代码是雪花算法能不能上生产的分水岭——"
                + "少了它，NTP 校时一次就可能写出一批重复主键");
        return m;
    }

    /**
     * 生成下一个雪花 ID。
     *
     * <p>这是整个实验的核心：唯一性的所有保证都压在这 40 行里，尤其是 CLOCK-ROLLBACK 那一段。</p>
     */
    public synchronized long nextId(long workerId) {
        long now = System.currentTimeMillis();

        // ================== CLOCK-ROLLBACK：时钟回拨检测 ==================
        // 为什么必须检：ID = (时间戳 << 22) | (workerId << 12) | 序列号。
        // 时间戳变小意味着「这一毫秒我已经发过号了」，如果序列号也刚好从 0 重新开始，
        // 就会和上一次生成的 ID 完全相同 —— 而且不会有任何运行时报错。
        // 处理分两档：
        //   · 回拨 <= 5ms：自旋等到时钟追平（NTP 小幅微调很常见，等待几乎无感）；
        //   · 回拨 >  5ms：抛异常，宁可发号失败，绝不发出可能重复的 ID。
        // 注意：这段判断必须在 synchronized 里，否则两个线程可能同时通过检测。
        if (now < lastTimestamp) {
            long rollback = lastTimestamp - now;
            rollbackDetected++;
            if (rollback <= MAX_TOLERATED_ROLLBACK_MS) {
                log.warn("检测到时钟回拨 {}ms（<= {}ms），自旋等待时钟追平",
                        rollback, MAX_TOLERATED_ROLLBACK_MS);
                while (now < lastTimestamp) {
                    now = System.currentTimeMillis();
                }
            } else {
                rollbackRejected++;
                throw new IllegalStateException("时钟回拨 " + rollback + "ms，超过容忍阈值 "
                        + MAX_TOLERATED_ROLLBACK_MS + "ms，拒绝发号以避免重复 ID");
            }
        }
        // ================================================================

        if (now == lastTimestamp) {
            // 同一毫秒内：序列号自增。溢出说明这一毫秒的 4096 个号用完了，
            // 唯一正确的做法是「等到下一毫秒」，绝不能重置序列号继续发。
            sequence = (sequence + 1) & MAX_SEQUENCE;
            if (sequence == 0) {
                now = tilNextMillis(lastTimestamp);
            }
        } else {
            // 新的毫秒：序列号必须归零。这一行是「同一毫秒最多 4096 个」的实现，
            // 也是时钟回拨时最容易出问题的地方 —— 归零 + 旧时间戳 = 重复 ID。
            sequence = 0L;
        }

        lastTimestamp = now;

        long ts = now - EPOCH;
        // 41 位掩码，防止纪元设置不当导致时间戳溢出污染机器号位
        ts = ts & ~(-1L << TIMESTAMP_BITS);
        return (ts << TIMESTAMP_SHIFT) | (workerId << WORKER_ID_SHIFT) | sequence;
    }

    /** 自旋到下一毫秒。用循环而不是 now+1，是因为回拨场景下时钟可能还没追上。 */
    private long tilNextMillis(long last) {
        long ts = System.currentTimeMillis();
        while (ts <= last) {
            ts = System.currentTimeMillis();
        }
        return ts;
    }

    /** 从一个雪花 ID 里反解出产生它时的时间戳（毫秒），用来验证「ID 里确实带了时间」。 */
    public long extractTimestamp(long id, long workerId) {
        // 右移 22 位就是时间戳部分，加上纪元还原成真实毫秒；workerId 参数仅用于语义对照，
        // 真正的机器号在中间 10 位，反解时不需要它，保留这个参数是为了让调用点更自解释。
        long workerPart = (id >> WORKER_ID_SHIFT) & MAX_WORKER_ID;
        long ts = (id >> TIMESTAMP_SHIFT) + EPOCH;
        if (workerPart < 0 || workerPart > MAX_WORKER_ID) {
            return ts;
        }
        return ts;
    }

    /** 三种方案的横向概览：页面顶部那张对比表用它。 */
    public Map<String, Object> overview(int n) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("count", n);
        m.put("workerId", props.getSnowflakeWorkerId());
        m.put("workerIdMax", MAX_WORKER_ID);
        m.put("sequenceMax", MAX_SEQUENCE);
        m.put("bitsLayout", "1 位符号 | 41 位时间戳 | 10 位机器号 | 12 位序列");
        m.put("qpsCeiling", "雪花：4096 个/毫秒 = 409.6 万/秒/机器；UUID：受 CPU 限制；"
                + "Redis INCR：受 RTT 与单 key 热点限制");
        m.put("lifespanYears", 69);
        m.put("epochHuman", "2020-01-01 00:00:00 UTC");
        return m;
    }

    /** 页面用：把当前 workerId 与允许的最大值一起给出，便于提示「改配置要重启」。 */
    public Map<String, Object> workerInfo() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("workerId", props.getSnowflakeWorkerId());
        m.put("maxWorkerId", MAX_WORKER_ID);
        m.put("valid", props.getSnowflakeWorkerId() >= 0 && props.getSnowflakeWorkerId() <= MAX_WORKER_ID);
        m.put("note", "workerId 必须全局唯一（0~" + MAX_WORKER_ID + "）。两实例用同一个号，"
                + "同一毫秒同一序列就会生成完全一样的 ID，且没有任何运行时报错——"
                + "只能用配置中心/DB 自增/K8s 序号来分配，并在启动时登记占用");
        return m;
    }
}
