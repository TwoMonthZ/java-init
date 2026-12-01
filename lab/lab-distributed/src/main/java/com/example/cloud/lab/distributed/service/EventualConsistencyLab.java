package com.example.cloud.lab.distributed.service;

import com.example.cloud.lab.distributed.config.DistProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * 实验 3：最终一致（Eventual Consistency）与补偿。
 *
 * <pre>
 * 本类要证明的现象：
 *   "下单扣库存"和"发积分"在服务化之后是两个独立的事务，本地事务没法把它们包在一起。
 *   于是必然存在一段时间窗口：库存已经扣了，积分还没发。这个窗口不可消除，只能
 *   <b>收敛</b>——最终一致不是"很快一致"，而是"一致这件事一定会发生，但不是现在"。
 *   本实验跑一遍：本地事务写「待确认」→ 异步确认第二步 → 失败进补偿队列 → 重试成功后收敛。
 *
 * 一、CAP 里我们选的是 AP。
 *   两个服务各自可用、各自能写，代价是任何时刻都可能读到"一半完成"的中间态。
 *   为什么不选 CP：跨服务的强一致需要分布式事务（2PC/XA），它把可用性押在协调者身上，
 *   协调者一挂全体阻塞，而且网络抖动会让参与者长时间持锁。对下单这种业务，
 *   "多卖一件后补偿"远比"整站下不了单"可接受。
 *   <b>选 AP 的前提是你能补偿</b>——不能补偿的 AP 就是在丢数据。
 *
 * 二、四种方案的取舍（本实验用最轻的 Saga 式补偿）。
 *   · 本地消息表（Local Message Table）
 *       业务和"待发消息"写进同一个本地事务，再由后台任务扫表投递。
 *       优点：实现简单、不引入中间件、消息不会丢。缺点：消息有延迟；
 *       依赖数据库表轮询，量大时要分库分表。适合"已有可靠 DB、团队不想引 MQ"。
 *   · 事务消息（RocketMQ Transactional Message）
 *       把上面那张表交给 MQ 保管，half message + 回查。
 *       优点：不用自己扫表。缺点：绑定特定 MQ；回查接口必须实现幂等。
 *   · TCC（Try-Confirm-Cancel）
 *       每个服务都要实现三个方法，Try 预占资源、Confirm 真正提交、Cancel 释放。
 *       优点：一致性最强（资源在 Try 阶段就锁住了）。缺点：侵入性最大，
 *       三个方法都要幂等、都要防悬挂（Cancel 比 Try 先到）、防空回滚。
 *       适合资金类、库存类等"宁可不可用也不能错"的场景。
 *   · Saga（本实验采用）
 *       一串本地事务，每个都配一个反向补偿动作，失败就逆序补偿。
 *       优点：模型最轻，不需要预留资源，长流程友好。缺点：<b>没有隔离性</b>，
 *       中间态对别人可见（别人可能看到"库存已扣、积分没发"）；
 *       补偿可能失败，所以必须有重试队列兜底（本实验的 ZSET 就是它）。
 *
 * 三、为什么补偿动作本身也必须幂等。
 *   补偿队列是"至少一次"投递的：投递成功但 ACK 丢失 → 消息重投 → 补偿执行第二次。
 *   如果补偿是"库存 +1"，执行两次就凭空多出一件库存，账目再也对不平。
 *   本实验的补偿用 `SETNX` 占位（comp:{txId}:{step}）保证同一笔交易的同一个补偿只生效一次，
 *   并且把结果写进 hash，第二次执行直接回放——和实验 1 的 C 方案是同一套思路，
 *   <b>幂等是分布式里唯一的通用货币</b>，任何会被重投的动作都要付这笔成本。
 * </pre>
 */
@Service
public class EventualConsistencyLab {

    private static final Logger log = LoggerFactory.getLogger(EventualConsistencyLab.class);

    private static final String PREFIX = "dist:tx:";
    /** 补偿队列：ZSET，score = 下次可重试的时间戳（毫秒），支持"到点才捞"和"按时间排序"。 */
    private static final String COMPENSATION_QUEUE = PREFIX + "compensation:queue";

    private static final long STOCK_STEP_COST = 6L;
    private static final long POINT_STEP_COST = 9L;

    private final StringRedisTemplate redis;
    private final DistProperties props;

    public EventualConsistencyLab(StringRedisTemplate redis, DistProperties props) {
        this.redis = redis;
        this.props = props;
    }

    /**
     * 跑一笔"下单 + 发积分"的 Saga。
     *
     * @param txId          交易号；为空时自动生成。重投同一个 txId 会命中结果缓存，不会二次扣库存。
     * @param failSecondStep 是否让第二步（发积分）失败，用来演示补偿链路
     */
    public Map<String, Object> run(String txId, boolean failSecondStep) {
        String id = (txId == null || txId.trim().isEmpty())
                ? "tx-" + System.currentTimeMillis() : txId.trim();
        String txKey = PREFIX + id;

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("txId", id);
        out.put("txKey", txKey);
        out.put("failSecondStep", failSecondStep);

        // 幂等入口：同一个 txId 重投时，直接把上次的最终状态回放出去。
        // 为什么不直接重跑：Saga 的每一步都有副作用，重跑等于重复扣库存。
        String existing = hashGet(txKey, "status");
        if (existing != null && !"PENDING".equals(existing)) {
            out.put("replayed", true);
            out.put("finalStatus", existing);
            out.put("steps", readSteps(txKey));
            out.put("compensations", readCompensations(txKey));
            out.put("note", "txId 已处理过（status=" + existing + "），直接回放上次结果。"
                    + "这就是 Saga 入口必须做的幂等——否则一次重投就是一次重复扣库存");
            return out;
        }
        out.put("replayed", false);

        long t0 = System.currentTimeMillis();
        List<Map<String, Object>> steps = new ArrayList<Map<String, Object>>();
        List<Map<String, Object>> compensations = new ArrayList<Map<String, Object>>();

        // ---------- 第一步：本地事务（扣库存）+ 写「待确认」----------
        // 关键顺序：先写"待确认"再执行真实业务，还是先业务再写？
        // 这里选"先写待确认"是为了让崩溃可追溯——崩在业务中间时，至少有一条 PENDING 记录
        // 能被对账任务捞出来补偿。反过来的话崩溃点直接丢单，没人知道发生过。
        Map<String, String> initial = new LinkedHashMap<String, String>();
        initial.put("status", "PENDING");
        initial.put("txId", id);
        initial.put("createdAt", String.valueOf(t0));
        initial.put("failSecondStep", String.valueOf(failSecondStep));
        redis.opsForHash().putAll(txKey, initial);
        redis.expire(txKey, props.getDedupTtlSeconds(), TimeUnit.SECONDS);

        Map<String, Object> s1 = new LinkedHashMap<String, Object>();
        s1.put("name", "扣库存（本地事务）");
        s1.put("service", "inventory-service");
        s1.put("status", "SUCCESS");
        s1.put("costMs", STOCK_STEP_COST);
        s1.put("note", "本地事务 + 写「待确认」记录，二者同一个 DB 事务，不会出现「扣了库存但没记录」");
        steps.add(s1);

        // ---------- 第二步：远程调用（发积分）----------
        Map<String, Object> s2 = new LinkedHashMap<String, Object>();
        s2.put("name", "发积分（远程调用）");
        s2.put("service", "point-service");
        if (failSecondStep) {
            s2.put("status", "FAILED");
            s2.put("costMs", POINT_STEP_COST);
            s2.put("note", "远程调用失败（超时/5xx）。此刻数据不一致：库存已扣、积分没发。"
                    + "注意这个窗口<b>一定会</b>存在，方案的好坏只看它多长、以及最终能不能收敛");
            steps.add(s2);

            // ---------- 第三步：补偿已完成的步骤（逆序）----------
            Map<String, Object> comp = compensate(id, "扣库存（本地事务）", "库存 +1", t0);
            compensations.add(comp);

            Map<String, Object> finalHash = new LinkedHashMap<String, Object>();
            finalHash.put("status", "COMPENSATED");
            finalHash.put("finishedAt", String.valueOf(System.currentTimeMillis()));
            redis.opsForHash().putAll(txKey, finalHash);
            // 快照要在收尾时写：重投同一个 txId 时回放的就是这份快照，而不是重跑一遍业务。
            snapshot(txKey, steps, compensations);

            out.put("steps", steps);
            out.put("finalStatus", "COMPENSATED");
            out.put("compensations", compensations);
            // 用「步骤耗时之和」而不是墙钟时间：这两步是模拟耗时，墙钟只反映 Redis 往返（1ms），
            // 跟页面上一行行 6ms/9ms 对不上，看起来像 bug。让总量和分项自洽。
            out.put("costMs", STOCK_STEP_COST + POINT_STEP_COST);
            out.put("wallClockMs", System.currentTimeMillis() - t0);
            out.put("note", "第二步失败 → 补偿队列接管。补偿不保证立即成功，所以它被放进 ZSET "
                    + "按「下次重试时间」排队；重试直到成功为止，这正是「最终一致」里「最终」两个字的来源");
            out.put("conclusion", "AP 选择 + Saga 补偿：接受中间态，用可重试的补偿把状态推回一致。"
                    + "代价是没有隔离性——中间态期间别人读到的就是「库存已扣、积分没发」");
            return out;
        }

        s2.put("status", "SUCCESS");
        s2.put("costMs", POINT_STEP_COST);
        s2.put("note", "远程调用成功，把「待确认」改成「已确认」。到这一步两个服务才真正一致");
        steps.add(s2);

        Map<String, Object> finalHash = new LinkedHashMap<String, Object>();
        finalHash.put("status", "CONFIRMED");
        finalHash.put("finishedAt", String.valueOf(System.currentTimeMillis()));
        redis.opsForHash().putAll(txKey, finalHash);
        snapshot(txKey, steps, compensations);

        out.put("steps", steps);
        out.put("finalStatus", "CONFIRMED");
        out.put("compensations", compensations);
        // 同失败分支：模拟耗时之和，让页面上的分项与总量自洽
        out.put("costMs", STOCK_STEP_COST + POINT_STEP_COST);
        out.put("wallClockMs", System.currentTimeMillis() - t0);
        out.put("note", "两步都成功，中间态窗口只有 " + POINT_STEP_COST + "ms。"
                + "把 failSecondStep 改成 true 再跑一次，就能看到窗口被打开、补偿接手的过程");
        out.put("conclusion", "正常路径下 Saga 的表现和本地事务几乎一样；它的价值体现在失败路径上"
                + "——失败不会让数据停在中间态，而是被补偿推回去");
        return out;
    }

    /**
     * 执行一次补偿：先 SETNX 占位（保证同一笔交易的同一个补偿只生效一次），再入 ZSET 队列。
     *
     * <p>为什么要先占位再入队，而不是直接入队：队列是"至少一次"投递的，
     * 同一笔补偿可能被捞两次。占位键让第二次执行变成"回放结果"而不是"再补一次"。</p>
     */
    private Map<String, Object> compensate(String txId, String stepName,
                                           String action, long now) {
        String compKey = PREFIX + "comp:" + txId + ":" + stepName;
        Boolean first = redis.opsForValue().setIfAbsent(compKey, "RUNNING",
                props.getDedupTtlSeconds(), TimeUnit.SECONDS);

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("step", stepName);
        out.put("action", action);
        out.put("firstTime", Boolean.TRUE.equals(first));
        out.put("status", "PENDING_RETRY");
        out.put("retries", 0);

        if (!Boolean.TRUE.equals(first)) {
            out.put("status", "DUPLICATE_SKIPPED");
            out.put("note", "补偿键已存在 -> 这不是第一次执行，直接跳过。"
                    + "队列重投时能到这里，说明幂等生效了，库存不会被加两次");
            return out;
        }

        // score 用"下次可重试的时间"：现在是 now + 1s，表示 1 秒后可以再试。
        // 用 ZSET 而不是 LIST 的原因：需要「到点才捞」和「按时间排序」，LIST 做不到按 score 取。
        redis.opsForZSet().add(COMPENSATION_QUEUE, txId + "|" + stepName, now + 1000.0);
        out.put("queueScore", now + 1000.0);
        out.put("note", "首次补偿：写入 ZSET 队列（score=now+1000ms 表示 1 秒后可重试）。"
                + "补偿动作本身必须幂等——它的占位键就是这道保险");
        return out;
    }

    /**
     * 补偿队列快照：捞出一批待重试的补偿。
     * 真实实现里这是一个定时任务的方法体；这里开成只读接口，方便页面上看到"队列里还剩什么"。
     */
    public Map<String, Object> compensationQueue(int limit) {
        int n = Math.max(1, Math.min(limit <= 0 ? 20 : limit, 100));
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        try {
            Set<String> members = redis.opsForZSet().rangeByScore(
                    COMPENSATION_QUEUE, 0, Double.MAX_VALUE, 0, n);
            List<Map<String, Object>> items = new ArrayList<Map<String, Object>>();
            long now = System.currentTimeMillis();
            if (members != null) {
                for (String m : members) {
                    Double score = redis.opsForZSet().score(COMPENSATION_QUEUE, m);
                    Map<String, Object> it = new LinkedHashMap<String, Object>();
                    it.put("member", m);
                    it.put("dueAt", score == null ? 0L : score.longValue());
                    it.put("dueInMs", score == null ? 0L : score.longValue() - now);
                    it.put("ready", score != null && score <= now);
                    items.add(it);
                }
            }
            out.put("queueKey", COMPENSATION_QUEUE);
            out.put("size", items.size());
            out.put("items", items);
            out.put("note", "score 到点之后才 ready。用 ZSET 而不是 LIST，就是为了能「只捞到点的那些」，"
                    + "否则重试间隔完全靠 sleep，既不准也浪费线程");
        } catch (RuntimeException e) {
            log.warn("读取补偿队列失败：{}", e.getMessage());
            out.put("queueKey", COMPENSATION_QUEUE);
            out.put("size", 0);
            out.put("items", new ArrayList<Map<String, Object>>());
            out.put("note", "Redis 不可用：" + e.getMessage());
        }
        return out;
    }

    /** 当前所有交易的快照（页面上用来展示"还有几笔停在中间态"）。 */
    public List<Map<String, Object>> pendingTransactions(int limit) {
        int n = Math.max(1, Math.min(limit <= 0 ? 20 : limit, 100));
        List<Map<String, Object>> list = new ArrayList<Map<String, Object>>();
        try {
            Set<String> keys = redis.keys(PREFIX + "tx-*");
            if (keys == null) {
                return list;
            }
            int i = 0;
            for (String k : keys) {
                if (i++ >= n) {
                    break;
                }
                Map<Object, Object> h = redis.opsForHash().entries(k);
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                m.put("key", k);
                m.put("txId", h.get("txId"));
                m.put("status", h.get("status"));
                list.add(m);
            }
        } catch (RuntimeException e) {
            log.warn("读取交易快照失败：{}", e.getMessage());
        }
        return list;
    }

    /** 清理：admin/reset 用。 */
    public long reset() {
        try {
            Set<String> keys = redis.keys(PREFIX + "*");
            if (keys == null || keys.isEmpty()) {
                return 0L;
            }
            Long n = redis.delete(keys);
            return n == null ? 0L : n.longValue();
        } catch (RuntimeException e) {
            return 0L;
        }
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    private String hashGet(String key, String field) {
        try {
            Object v = redis.opsForHash().get(key, field);
            return v == null ? null : String.valueOf(v);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 从 hash 里把之前写入的步骤列表读回来（回放用）。实际存储时序列化成简化的文本，够演示即可。 */
    private List<Map<String, Object>> readSteps(String txKey) {
        List<Map<String, Object>> list = new ArrayList<Map<String, Object>>();
        String raw = hashGet(txKey, "stepsSnapshot");
        if (raw == null || raw.isEmpty()) {
            return list;
        }
        for (String seg : raw.split(";;")) {
            String[] parts = seg.split("\\|");
            if (parts.length < 3) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("name", parts[0]);
            m.put("status", parts[1]);
            m.put("costMs", parts[2]);
            list.add(m);
        }
        return list;
    }

    private List<Map<String, Object>> readCompensations(String txKey) {
        List<Map<String, Object>> list = new ArrayList<Map<String, Object>>();
        String raw = hashGet(txKey, "compSnapshot");
        if (raw == null || raw.isEmpty()) {
            return list;
        }
        for (String seg : raw.split(";;")) {
            String[] parts = seg.split("\\|");
            if (parts.length < 2) {
                continue;
            }
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("step", parts[0]);
            m.put("action", parts[1]);
            m.put("status", "REPLAYED");
            list.add(m);
        }
        return list;
    }

    /** 把本次的步骤/补偿快照写进 hash，供下一次同 txId 重投回放（回放是幂等语义的一部分）。 */
    private void snapshot(String txKey, List<Map<String, Object>> steps,
                          List<Map<String, Object>> compensations) {
        StringBuilder sb = new StringBuilder();
        for (Map<String, Object> s : steps) {
            if (sb.length() > 0) {
                sb.append(";;");
            }
            sb.append(s.get("name")).append('|').append(s.get("status")).append('|').append(s.get("costMs"));
        }
        StringBuilder cb = new StringBuilder();
        for (Map<String, Object> c : compensations) {
            if (cb.length() > 0) {
                cb.append(";;");
            }
            cb.append(c.get("step")).append('|').append(c.get("action"));
        }
        Map<String, String> m = new LinkedHashMap<String, String>();
        m.put("stepsSnapshot", sb.toString());
        m.put("compSnapshot", cb.toString());
        redis.opsForHash().putAll(txKey, m);
    }

    /** 预先校验：Redis 里的 dist:tx: 前缀是否可写（/dist/state 用）。 */
    public boolean redisReachable() {
        try {
            redis.hasKey(PREFIX + "ping");
            return true;
        } catch (RuntimeException e) {
            return false;
        }
    }
}
