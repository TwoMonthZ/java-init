package com.example.cloud.lab.distributed.service;

import com.example.cloud.lab.distributed.config.DistProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.script.DefaultRedisScript;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.TimeUnit;

/**
 * 实验 1：幂等（Idempotency）——"同一个请求重投 5 次，钱被扣几次？"
 *
 * <pre>
 * 本类要证明的现象：
 *   同一笔"扣款 100 元"的请求，因为客户端超时重投 / MQ 重投 / 网关重试，会被投递多次。
 *   三个方案跑同一个业务、同一个 requestId、同样的重投次数，只有后两个能保证"钱只扣一次"，
 *   而且只有第三个能让客户端在重投时拿到<b>和第一次一模一样的结果</b>。
 *
 * 三个必须讲清的坑（下面每个坑在 run() 里都有对应的现场证明）：
 *
 * 坑① SETNX 与业务不在同一个事务里。
 *     SETNX 是 Redis 的事，扣款是数据库的事，两者没有共同的事务边界。
 *     于是存在"占位成功、业务失败、占位还在"的中间态：后面所有重投都会被当成"已处理"而跳过，
 *     这笔钱永远扣不成，也没有人再去扣——业务被静默丢失，比重复扣款更难发现。
 *     解法只有两条：失败时释放占位（DEL / 置 FAILED 允许重试），或者先执行后写标记（会牺牲一部分去重能力）。
 *
 * 坑② 去重 key 的 TTL 必须覆盖最坏重投间隔。
 *     TTL 到期 = 去重能力消失 = 重投能再扣一次。真实场景里这个间隔由上游决定（支付网关常见 24 小时），
 *     不能拍脑袋写 60 秒。本实验把 TTL 放在 integrated.dist.dedup-ttl-seconds 里，
 *     就是为了让你把它改成 5 秒、等 6 秒再重投一次，亲眼看到"过期后重复执行"。
 *
 * 坑③ 结果缓存 ≠ 简单去重。
 *     B 方案（SETNX 跳过）保证"业务不重复执行"，但第 2~5 次请求拿到的是"什么都不做"的空结果，
 *     客户端不知道这钱到底扣没扣、扣到多少余额。
 *     C 方案把首次执行的<b>结果</b>也存下来，重投时直接回放这份结果，客户端看到的东西前后一致
 *     ——这才是"幂等"在接口语义上的完整含义（同一个请求，返回同一个响应），而不是"只执行一次"。
 * </pre>
 */
@Service
public class IdempotencyLab {

    private static final Logger log = LoggerFactory.getLogger(IdempotencyLab.class);

    /** 本模块所有 Redis key 统一用 dist: 前缀，admin/reset 靠它整批清理，也避免和平台缓存 integrated:cache: 撞车。 */
    private static final String PREFIX = "dist:idem:";

    /** 实验用的账户初始余额：250 元、每次扣 100 元。这样 A 方案在第 3 次就会因余额不足失败，
     *  能顺带把"重复扣款一直扣到扣不动"这个真实事故形态演出来。 */
    private static final long INIT_BALANCE = 250L;
    private static final long AMOUNT = 100L;

    /**
     * 扣款用 Lua 一次做完"判断余额 + 扣减"。
     * 为什么不能用 GET 再 DECRBY：两个命令之间别的请求插进来，余额就会扣成负数（超扣）。
     * 这个坑跟幂等无关，但同样常见，所以顺手用正确写法打底，别让实验业务本身的 bug 干扰结论。
     */
    private static final String LUA_DEDUCT =
            "local bal = tonumber(redis.call('GET', KEYS[1]) or '-1')\n"
            + "local amount = tonumber(ARGV[1])\n"
            + "if bal < amount then return -1 end\n"
            + "return redis.call('DECRBY', KEYS[1], amount)\n";

    private static final DefaultRedisScript<Long> SCRIPT_DEDUCT =
            new DefaultRedisScript<Long>(LUA_DEDUCT, Long.class);

    private final StringRedisTemplate redis;
    private final DistProperties props;

    public IdempotencyLab(StringRedisTemplate redis, DistProperties props) {
        this.redis = redis;
        this.props = props;
    }

    /** 控制器入口：默认业务不会失败（failBusiness=false），跑的是"正常重投"场景。 */
    public Map<String, Object> run(String requestId, int attempts) {
        return run(requestId, attempts, false);
    }

    /**
     * 跑三种方案。
     *
     * @param requestId   业务请求号，重投时保持不变（真实系统里由客户端生成或网关生成）
     * @param attempts    这个请求被投递几次（含首次）
     * @param failBusiness 是否让扣款业务本身失败，用来演示坑①"占位成功但业务失败"
     */
    public Map<String, Object> run(String requestId, int attempts, boolean failBusiness) {
        String rid = (requestId == null || requestId.trim().isEmpty()) ? "req-" + System.currentTimeMillis() : requestId.trim();
        int times = Math.max(1, Math.min(attempts, 50));

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("requestId", rid);
        out.put("attempts", times);
        out.put("amount", AMOUNT);
        out.put("initialBalance", INIT_BALANCE);
        out.put("failBusiness", failBusiness);
        out.put("dedupTtlSeconds", props.getDedupTtlSeconds());

        out.put("a", runWithoutIdempotency(rid, times, failBusiness));
        out.put("b", runSetnxDedup(rid, times, failBusiness));
        out.put("c", runStateMachine(rid, times, failBusiness));

        out.put("conclusion", "A 重复扣款（executed=重投次数）；B 只执行一次但重投方拿不到结果；"
                + "C 只执行一次且重投直接回放首次结果（resultCacheHit>0）。"
                + "注意 C 在业务失败后必须释放占位，否则后续重投会被永远跳过（试一次 failBusiness=true）。");
        return out;
    }

    // ------------------------------------------------------------------
    // 方案 A：没有任何幂等
    // ------------------------------------------------------------------

    /**
     * A：完全不幂等。每来一次就扣一次，这是"默认行为"——也是为什么真实系统的幂等必须显式写，
     * 它不会因为"用了 Redis / 用了 MQ"就自动拥有。
     */
    private Map<String, Object> runWithoutIdempotency(String rid, int times, boolean failBusiness) {
        String balanceKey = PREFIX + "bal:a";
        redis.opsForValue().set(balanceKey, String.valueOf(INIT_BALANCE));

        int executed = 0;
        long deducted = 0L;
        List<Map<String, Object>> trace = new ArrayList<Map<String, Object>>();

        for (int i = 1; i <= times; i++) {
            Map<String, Object> step = new LinkedHashMap<String, Object>();
            step.put("attempt", i);
            if (failBusiness) {
                executed++;
                step.put("accepted", false);
                step.put("note", "业务异常：扣款失败（没有去重，下一次重投还会再试一遍）");
                trace.add(step);
                continue;
            }
            long left = tryDeduct(balanceKey, AMOUNT);
            if (left < 0) {
                step.put("accepted", false);
                step.put("balanceAfter", currentBalance(balanceKey));
                step.put("note", "余额不足，业务拒绝——重复扣款一直是扣到扣不动为止，这就是真实事故的形态");
            } else {
                executed++;
                deducted += AMOUNT;
                step.put("accepted", true);
                step.put("balanceAfter", left);
                step.put("note", "第 " + i + " 次真的扣了 " + AMOUNT + " 元");
            }
            trace.add(step);
        }

        Map<String, Object> m = baseScheme("A", "无幂等：来一次扣一次", trace);
        m.put("executed", executed);
        m.put("deducted", deducted);
        m.put("finalBalance", currentBalance(balanceKey));
        m.put("resultCacheHit", 0);
        m.put("note", "requestId 完全没参与判断，重投几次就扣几次。方案 A 的错不是实现得糙，而是根本没有去重概念。");
        return m;
    }

    // ------------------------------------------------------------------
    // 方案 B：SETNX 去重（只保证不重复执行）
    // ------------------------------------------------------------------

    /**
     * B：SET dedup:{reqId} 1 NX EX ttl —— 只有抢到占位的那一次才执行业务。
     *
     * <p>坑①在这里暴露：SETNX 成功之后如果业务抛异常，占位已经写进 Redis 了，
     * 后面的重投全部被跳过，业务被静默丢失。真实代码里必须 try/catch 后 DEL 掉占位。
     * 本方法在没有打开 failBusiness 时故意<b>不</b>释放占位，就是为了让你用 failBusiness=true
     * 看到"executed=1 但 deducted=0，且后面 4 次全被跳过"这个错误现场。</p>
     */
    private Map<String, Object> runSetnxDedup(String rid, int times, boolean failBusiness) {
        String balanceKey = PREFIX + "bal:b";
        String dedupKey = PREFIX + "dedup:" + rid;
        redis.opsForValue().set(balanceKey, String.valueOf(INIT_BALANCE));
        redis.delete(dedupKey);

        int executed = 0;
        long deducted = 0L;
        int skipped = 0;
        List<Map<String, Object>> trace = new ArrayList<Map<String, Object>>();

        for (int i = 1; i <= times; i++) {
            Map<String, Object> step = new LinkedHashMap<String, Object>();
            step.put("attempt", i);
            Boolean first = redis.opsForValue().setIfAbsent(
                    dedupKey, "1", props.getDedupTtlSeconds(), TimeUnit.SECONDS);
            if (Boolean.TRUE.equals(first)) {
                if (failBusiness) {
                    executed++;
                    step.put("accepted", false);
                    step.put("note", "占位成功但业务失败，且占位没释放 -> 后面所有重投都会被当成已处理而跳过");
                } else {
                    long left = tryDeduct(balanceKey, AMOUNT);
                    executed++;
                    if (left >= 0) {
                        deducted += AMOUNT;
                    }
                    step.put("accepted", true);
                    step.put("balanceAfter", currentBalance(balanceKey));
                    step.put("note", "抢到 SETNX 占位，执行扣款");
                }
            } else {
                skipped++;
                step.put("accepted", false);
                step.put("note", "SETNX 未抢到 -> 直接跳过。业务没重复执行，但客户端拿到的是空结果，"
                        + "不知道钱扣没扣、余额是多少（这就是「简单去重」和「结果缓存」的差别）");
            }
            trace.add(step);
        }

        Map<String, Object> m = baseScheme("B", "SETNX 去重：只有第一次执行", trace);
        m.put("executed", executed);
        m.put("deducted", deducted);
        m.put("finalBalance", currentBalance(balanceKey));
        m.put("resultCacheHit", 0);
        m.put("skipped", skipped);
        m.put("note", "dedupKey=" + dedupKey + "，TTL=" + props.getDedupTtlSeconds()
                + "s。TTL 一定要覆盖上游最坏重投间隔，否则过期后又能扣一次。");
        return m;
    }

    // ------------------------------------------------------------------
    // 方案 C：SETNX 占位 + 状态机 + 结果缓存
    // ------------------------------------------------------------------

    /**
     * C：占位（SETNX）→ 执行中（PROCESSING）→ 成功（SUCCESS）/ 失败（FAILED），并把首次结果缓存下来。
     *
     * <pre>
     * 为什么多用了一个 state key 和 result hash，而不像 B 那样只放一个 1：
     *   1) PROCESSING 能让"上一个请求还在跑"的重投既不重复执行、也不谎报成功（B 的跳过等于谎报）；
     *   2) SUCCESS + result hash 让重投可以回放结果（resultCacheHit），客户端语义一致；
     *   3) FAILED 让"业务失败"这件事可以被后续重投重试——这正是坑①的正确解法：
     *      失败不是"跳过"，而是"允许再来一次"。
     * </pre>
     */
    private Map<String, Object> runStateMachine(String rid, int times, boolean failBusiness) {
        String balanceKey = PREFIX + "bal:c";
        String stateKey = PREFIX + "state:" + rid;
        String resultKey = PREFIX + "result:" + rid;
        redis.opsForValue().set(balanceKey, String.valueOf(INIT_BALANCE));
        redis.delete(Arrays.asList(stateKey, resultKey));

        int executed = 0;
        long deducted = 0L;
        int resultCacheHit = 0;
        List<Map<String, Object>> trace = new ArrayList<Map<String, Object>>();

        for (int i = 1; i <= times; i++) {
            Map<String, Object> step = new LinkedHashMap<String, Object>();
            step.put("attempt", i);

            Boolean first = redis.opsForValue().setIfAbsent(
                    stateKey, "PROCESSING", props.getDedupTtlSeconds(), TimeUnit.SECONDS);

            if (Boolean.TRUE.equals(first)) {
                // ---- 首次（或释放过占位后的重试）：真正执行业务 ----
                executed++;
                boolean ok = false;
                long left = -1L;
                String errMsg = null;
                try {
                    if (failBusiness) {
                        throw new IllegalStateException("模拟下游扣款通道异常");
                    }
                    left = tryDeduct(balanceKey, AMOUNT);
                    if (left < 0) {
                        throw new IllegalStateException("余额不足");
                    }
                    ok = true;
                } catch (RuntimeException e) {
                    errMsg = e.getMessage();
                }

                if (ok) {
                    deducted += AMOUNT;
                    // 先把结果写进 result hash，再改状态：顺序反过来的话，
                    // 重投方看到 SUCCESS 却读不到结果，会拿到一个"成功但没有数据"的响应。
                    writeResult(resultKey, "SUCCESS", left, AMOUNT, null);
                    redis.opsForValue().set(stateKey, "SUCCESS", props.getDedupTtlSeconds(), TimeUnit.SECONDS);
                    step.put("state", "SUCCESS");
                    step.put("accepted", true);
                    step.put("balanceAfter", left);
                    step.put("note", "占位成功，扣款成功，状态 PROCESSING -> SUCCESS，并把结果写入结果缓存");
                } else {
                    // 坑①的正解：失败必须把状态改成 FAILED（等价于"释放占位"），
                    // 后面的重投才可能重新尝试；如果这里不处理，业务就永远丢了。
                    writeResult(resultKey, "FAILED", currentBalance(balanceKey), 0L, errMsg);
                    redis.opsForValue().set(stateKey, "FAILED", props.getDedupTtlSeconds(), TimeUnit.SECONDS);
                    step.put("state", "FAILED");
                    step.put("accepted", false);
                    step.put("note", "业务失败 -> 状态置 FAILED（=释放占位），下一次重投允许重试。"
                            + "若不释放，后续请求全部被跳过，业务静默丢失");
                }
                trace.add(step);
                continue;
            }

            // ---- 没抢到占位：读状态决定怎么回应 ----
            String state = redis.opsForValue().get(stateKey);
            step.put("state", state == null ? "GONE" : state);

            if ("SUCCESS".equals(state)) {
                resultCacheHit++;
                Map<Object, Object> cached = redis.opsForHash().entries(resultKey);
                step.put("accepted", false);
                step.put("cached", true);
                step.put("cachedResult", toMap(cached));
                step.put("note", "命中结果缓存：不重复执行，直接把首次的 {status=SUCCESS, balanceAfter="
                        + String.valueOf(cached.get("balanceAfter")) + "} 原样返回，客户端语义一致");
            } else if ("PROCESSING".equals(state)) {
                step.put("accepted", false);
                step.put("note", "首个请求还在处理中：既不能重复执行，也不能谎报成功，只能回「处理中，请稍后查询」");
            } else if ("FAILED".equals(state)) {
                // 演示"失败释放占位"：清掉 state 后本次重投变成首个请求（在真实实现里这里可以直接重试）
                redis.delete(stateKey);
                Map<String, Object> retryStep = new LinkedHashMap<String, Object>();
                retryStep.put("attempt", i);
                retryStep.put("state", "FAILED->RELEASED");
                retryStep.put("accepted", false);
                retryStep.put("note", "读到 FAILED：释放占位，容下一次重投重新执行（本次不再执行，避免同一轮里自旋）");
                trace.add(retryStep);
            } else {
                step.put("accepted", false);
                step.put("note", "占位键已过期或不存在，本次按首个请求处理");
                trace.add(step);
            }
            trace.add(step);
        }

        Map<String, Object> m = baseScheme("C", "状态机 + 结果缓存：只执行一次，且结果可回放", trace);
        m.put("executed", executed);
        m.put("deducted", deducted);
        m.put("finalBalance", currentBalance(balanceKey));
        m.put("resultCacheHit", resultCacheHit);
        m.put("note", "stateKey=" + stateKey + "，resultKey=" + resultKey
                + "：状态管「还能不能执行」，结果管「重投看到什么」，两件事分开存才不会被互相污染。");
        return m;
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    private Map<String, Object> baseScheme(String id, String title, List<Map<String, Object>> trace) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("scheme", id);
        m.put("title", title);
        m.put("trace", trace);
        return m;
    }

    /** 返回扣款后的余额；-1 表示余额不足（和 Lua 的约定保持一致）。 */
    private long tryDeduct(String balanceKey, long amount) {
        Long left = redis.execute(SCRIPT_DEDUCT, Arrays.asList(balanceKey), String.valueOf(amount));
        return left == null ? -1L : left.longValue();
    }

    private long currentBalance(String balanceKey) {
        String v = redis.opsForValue().get(balanceKey);
        try {
            return v == null ? 0L : Long.parseLong(v);
        } catch (NumberFormatException e) {
            return 0L;
        }
    }

    private void writeResult(String resultKey, String status, long balanceAfter, long deducted, String msg) {
        Map<String, String> m = new LinkedHashMap<String, String>();
        m.put("status", status);
        m.put("balanceAfter", String.valueOf(balanceAfter));
        m.put("deducted", String.valueOf(deducted));
        m.put("msg", msg == null ? "" : msg);
        m.put("at", String.valueOf(System.currentTimeMillis()));
        redis.opsForHash().putAll(resultKey, m);
        // 结果缓存和状态 key 用同一个 TTL：只要状态还在，就一定读得到结果，不会出现"成功但没数据"。
        redis.expire(resultKey, props.getDedupTtlSeconds(), TimeUnit.SECONDS);
    }

    private Map<String, Object> toMap(Map<Object, Object> raw) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        for (Map.Entry<Object, Object> e : raw.entrySet()) {
            m.put(String.valueOf(e.getKey()), e.getValue());
        }
        return m;
    }

    /** /dist/state 用：Redis 探活。Redis 挂了不该让状态接口 500，页面顶栏还要能正常显示。 */
    public boolean redisReachable() {
        try {
            redis.hasKey(PREFIX + "ping");
            return true;
        } catch (RuntimeException e) {
            log.warn("Redis 探活失败：{}", e.getMessage());
            return false;
        }
    }
}
