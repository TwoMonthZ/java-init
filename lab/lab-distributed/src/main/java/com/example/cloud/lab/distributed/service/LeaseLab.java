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
 * 实验 2：租约与归属（Lease / Ownership / Fencing）。
 *
 * <pre>
 * 本类要证明的现象：
 *   多个实例抢同一个"定时任务"时，只靠 Redis 的一个 key 是挡不住脏写的。因为持有者可能
 *   <b>自己并不知道自己已经不是持有者了</b>：GC 停顿（STW 几秒）、网络分区、容器被挂起，
 *   都会让一个"以为还持有租约"的旧实例从暂停里醒来，接着往共享存储里写数据。
 *   本实验用两段演示把这个过程演出来，第二段（fencing）才是真正的解法。
 *
 * 一、租约不是锁。
 *   锁追求的是"互斥"：同一时刻只有一个人能进临界区，用完必须显式释放。
 *   租约追求的是"带过期时间的归属"：持有者必须<strong>定期续租</strong>来证明自己还活着，
 *   一旦续不上，租约自动过期，别人可以接管。
 *   为什么分布式场景更爱用租约而不是锁：
 *     ① 进程崩溃在持锁状态下，锁永远不会释放（死锁）；租约到期自动恢复。
 *     ② 锁的正确性依赖"释放一定被执行"，而崩溃恰恰让这件事不成立。
 *   代价是：租约把"谁持有"变成了一个<b>会随时间自动失效的猜想</b>——持有者与旁观者对
 *   "现在谁是持有者"的判断可能短暂不一致。fencing token 就是为了兜住这个不一致。
 *
 * 二、为什么必须配 fencing token。
 *   租约 TTL 只能保证"过期后别人能拿到"，不能保证"过期后旧持有者不再写"。
 *   典型事故时序：
 *     T0  实例 A 拿到租约（fencing=1）
 *     T1  A 发生 10 秒 STW，租约在 T1+3s 过期
 *     T2  实例 B 拿到租约（fencing=2），开始正常处理
 *     T3  A 从 STW 醒来，它本地的变量里"我还是持有者"，于是接着往存储写 token=1 的数据
 *     → 存储里 token=1 的写入覆盖了 token=2 的成果，数据被旧持有者污染
 *   解法的关键是把"归属"这件事<b>下沉到下游存储</b>：每次 acquire 成功都拿一个单调递增的
 *   fencing token，写数据时必须带上它；存储只接受 token >= 已见过的最大值，旧 token 的写入
 *   直接被拒绝。这样 A 醒来后的写不会生效，事故变成一次"无害的失败"。
 *
 * 三、本实验还顺手演示的两个细节。
 *   ① 续租必须是"比对 + 续期"的原子操作（Lua），否则 A 读完"是我的"、还没 PEXPIRE 时
 *      租约过期、B 抢到，A 的 PEXPIRE 就把 B 的租约续上了——这是经典的 ABA。
 *   ② 释放同理，只能删自己名下的租约，否则 A 退出时会把 B 的租约删掉。
 * </pre>
 */
@Service
public class LeaseLab {

    private static final Logger log = LoggerFactory.getLogger(LeaseLab.class);

    /** key 前缀：dist:lease:... 与实验 1 的 dist:idem: 分开，admin/reset 统一按 dist: 清。 */
    private static final String PREFIX = "dist:lease:";

    /**
     * 续租：比对 owner 前缀 + 续期，两步必须在同一段 Lua 里。
     * 返回值约定：1=续租成功；0=租约在但不是我的（已易主）；-1=租约已过期/不存在。
     */
    private static final String LUA_RENEW =
            "local v = redis.call('GET', KEYS[1])\n"
            + "if (not v) then return -1 end\n"
            + "local expect = ARGV[1] .. ':'\n"
            + "if (string.sub(v, 1, string.len(expect)) ~= expect) then return 0 end\n"
            + "redis.call('PEXPIRE', KEYS[1], ARGV[2])\n"
            + "return 1\n";

    /**
     * 释放：同样先比对再删。
     * 为什么不能直接 DEL：A 的租约过期后 B 抢到了，A 的退出逻辑一个 DEL 就把 B 的租约删了，
     * B 会以为自己还在持有，实际已经裸奔。
     */
    private static final String LUA_RELEASE =
            "local v = redis.call('GET', KEYS[1])\n"
            + "if (not v) then return -1 end\n"
            + "local expect = ARGV[1] .. ':'\n"
            + "if (string.sub(v, 1, string.len(expect)) ~= expect) then return 0 end\n"
            + "redis.call('DEL', KEYS[1])\n"
            + "return 1\n";

    /**
     * 模拟"下游存储"的 fencing 校验：只有 token 不小于已见过的最大值才允许写入。
     * 这是整个实验的核心一行：存储自己记住"我见过最大的 token"，旧持有者写不进来。
     * 返回值：1=接受；-1=拒绝（携带的 token 比存储见过的更旧）。
     */
    private static final String LUA_FENCED_WRITE =
            "local cur = tonumber(redis.call('GET', KEYS[1]) or '0')\n"
            + "local n = tonumber(ARGV[1])\n"
            + "if (n < cur) then return -1 end\n"
            + "redis.call('SET', KEYS[1], ARGV[1])\n"
            + "return 1\n";

    private static final DefaultRedisScript<Long> SCRIPT_RENEW =
            new DefaultRedisScript<Long>(LUA_RENEW, Long.class);
    private static final DefaultRedisScript<Long> SCRIPT_RELEASE =
            new DefaultRedisScript<Long>(LUA_RELEASE, Long.class);
    private static final DefaultRedisScript<Long> SCRIPT_FENCED_WRITE =
            new DefaultRedisScript<Long>(LUA_FENCED_WRITE, Long.class);

    private final StringRedisTemplate redis;
    private final DistProperties props;

    public LeaseLab(StringRedisTemplate redis, DistProperties props) {
        this.redis = redis;
        this.props = props;
    }

    private String leaseKey(String resource) {
        return PREFIX + resource;
    }

    private String tokenKey(String resource) {
        return PREFIX + "token:" + resource;
    }

    private String storeKey(String resource) {
        return PREFIX + "store:" + resource;
    }

    // ------------------------------------------------------------------
    // 三个原语
    // ------------------------------------------------------------------

    /**
     * 抢租约：SET lease:{resource} {owner}:{fencing} NX PX ttlMs。
     *
     * <p>为什么 value 里要带上 fencing token 而不是只写 owner：这样 renew / release 的 Lua
     * 只要比对前缀就能确认"是不是我的"，同时也让持有者自己知道自己的写入序号是多少，
     * 不需要再多一次网络往返去查。</p>
     *
     * <p>坑：NX 和 INCR 不是原子的。本实现先 INCR 再 SETNX，如果 SETNX 失败，
     * token 就"被浪费"了一个号——这没关系，<b>fencing token 只要求单调递增，不要求连续</b>。
     * 反过来写（先 SETNX 成功再 INCR）就危险了：两条命令之间进程崩溃，租约里会留下一个
     * 不存在的 token。</p>
     */
    public Map<String, Object> acquire(String resource, String owner, long ttlMs) {
        long ttl = ttlMs > 0 ? ttlMs : props.getLeaseTtlMs();
        String leaseKey = leaseKey(resource);
        Map<String, Object> out = new LinkedHashMap<String, Object>();

        long token = redis.opsForValue().increment(tokenKey(resource));
        String value = owner + ":" + token;
        Boolean ok = redis.opsForValue().setIfAbsent(leaseKey, value, ttl, TimeUnit.MILLISECONDS);

        out.put("resource", resource);
        out.put("owner", owner);
        out.put("ttlMs", ttl);
        out.put("acquired", Boolean.TRUE.equals(ok));
        out.put("fencingToken", token);
        if (Boolean.TRUE.equals(ok)) {
            out.put("leaseValue", value);
            out.put("note", owner + " 抢到租约，fencing token=" + token + "，有效期 " + ttl + "ms");
        } else {
            String holder = redis.opsForValue().get(leaseKey);
            out.put("holder", holder);
            out.put("note", "租约已被 " + (holder == null ? "他人" : holder) + " 持有，本次抢租约失败"
                    + "（本次 INCR 得到的 token=" + token + " 被丢弃——fencing 只要求单调，不要求连续）");
        }
        return out;
    }

    /** 续租：只有 owner 匹配才续期。返回 renewed / remainingMs。 */
    public Map<String, Object> renew(String resource, String owner, long ttlMs) {
        long ttl = ttlMs > 0 ? ttlMs : props.getLeaseTtlMs();
        Long r = redis.execute(SCRIPT_RENEW, Arrays.asList(leaseKey(resource)),
                owner, String.valueOf(ttl));
        long code = r == null ? -1L : r.longValue();
        long remain = remainingMs(resource);

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("resource", resource);
        out.put("owner", owner);
        out.put("renewed", code == 1L);
        out.put("code", code);
        out.put("remainingMs", remain);
        out.put("note", code == 1L
                ? "续租成功，租约剩余 " + remain + "ms（注意：续租不改变 fencing token，它标识的是「第几次成功 acquire」）"
                : (code == 0L
                        ? "续租被拒：租约还在，但已经不是我的（已易主）。必须立刻停止一切写操作"
                        : "续租失败：租约已过期或不存在。旧持有者此刻已经是「僵尸」，继续写就是脏写"));
        return out;
    }

    /** 释放：只有 owner 匹配才删除。 */
    public Map<String, Object> release(String resource, String owner) {
        Long r = redis.execute(SCRIPT_RELEASE, Arrays.asList(leaseKey(resource)), owner);
        long code = r == null ? -1L : r.longValue();
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("resource", resource);
        out.put("owner", owner);
        out.put("released", code == 1L);
        out.put("code", code);
        out.put("note", code == 1L
                ? "释放成功（比对 owner 后 DEL，不会误删别人的租约）"
                : (code == 0L ? "释放被拒：租约已易主，不能删别人的" : "租约本就不存在"));
        return out;
    }

    /**
     * 带 fencing token 的写入：模拟"旧持有者苏醒后往共享存储写"。
     * 存储层会拒绝 token 比已见最大值更小的写入——这就是"仅靠 TTL 不够"的补丁。
     */
    public Map<String, Object> fencedWrite(String resource, long token, String payload) {
        Long r = redis.execute(SCRIPT_FENCED_WRITE, Arrays.asList(storeKey(resource)),
                String.valueOf(token));
        long code = r == null ? 0L : r.longValue();
        String seen = redis.opsForValue().get(storeKey(resource));
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("resource", resource);
        out.put("token", token);
        out.put("payload", payload);
        out.put("accepted", code == 1L);
        out.put("storeTokenAfter", seen);
        out.put("note", code == 1L
                ? "写入被接受，存储的已见 token 更新为 " + seen
                : "写入被拒绝：存储已见过更高的 token=" + seen + "，token=" + token
                        + " 属于更旧的持有者。这就是 fencing 生效的样子——事故退化成一次无害失败");
        return out;
    }

    // ------------------------------------------------------------------
    // 主流程：多个实例抢同一个任务
    // ------------------------------------------------------------------

    /**
     * 跑一遍"多实例抢租约 + 旧持有者苏醒写脏"的完整时序。
     *
     * <p>为什么用顺序脚本而不是真的起多线程：实验要的是<b>确定的时序</b>，方便在页面上
     * 逐行读懂每一步发生了什么。真实世界里这些事件的顺序由 GC 和网络决定，你永远复现不了。</p>
     *
     * @param resource 被争抢的资源名（模拟"定时任务名"）
     * @param owners   参与竞争的实例数（1~8）
     * @param ttlMs    租约有效期，<=0 时取配置 integrated.dist.lease-ttl-ms
     */
    public Map<String, Object> run(String resource, int owners, long ttlMs) {
        String res = (resource == null || resource.trim().isEmpty())
                ? "cron-settle" : resource.trim();
        int n = Math.max(1, Math.min(owners <= 0 ? 3 : owners, 8));
        long ttl = ttlMs > 0 ? ttlMs : props.getLeaseTtlMs();

        // 每次实验先清掉上一次的残留，否则 fencing token 是接着涨的，看不出"这次的第 1 号"。
        redis.delete(Arrays.asList(leaseKey(res), tokenKey(res), storeKey(res)));

        List<Map<String, Object>> timeline = new ArrayList<Map<String, Object>>();
        List<Map<String, Object>> ownerStats = new ArrayList<Map<String, Object>>();
        Map<Long, Long> tokens = new LinkedHashMap<Long, Long>();

        // ---------- 阶段 1：所有实例同时抢 ----------
        for (int i = 1; i <= n; i++) {
            String owner = "instance-" + i;
            Map<String, Object> acq = acquire(res, owner, ttl);
            Object token = acq.get("fencingToken");
            tokens.put((long) i, token == null ? 0L : ((Number) token).longValue());

            Map<String, Object> stat = new LinkedHashMap<String, Object>();
            stat.put("owner", owner);
            stat.put("acquired", acq.get("acquired"));
            stat.put("fencingToken", acq.get("fencingToken"));
            stat.put("renewed", false);
            stat.put("released", false);
            stat.put("rejectedWrites", 0);
            ownerStats.add(stat);

            timeline.add(step("acquire", owner, acq.get("acquired"),
                    String.valueOf(acq.get("note"))));
        }

        // 找出真正的持有者（第一个抢到的）
        Map<String, Object> holder = null;
        for (Map<String, Object> s : ownerStats) {
            if (Boolean.TRUE.equals(s.get("acquired"))) {
                holder = s;
                break;
            }
        }

        if (holder != null) {
            String holderName = String.valueOf(holder.get("owner"));
            long holderToken = ((Number) holder.get("fencingToken")).longValue();

            // ---------- 阶段 2：持有者正常续租 ----------
            Map<String, Object> rn = renew(res, holderName, ttl);
            holder.put("renewed", rn.get("renewed"));
            timeline.add(step("renew", holderName, rn.get("renewed"), String.valueOf(rn.get("note"))));

            // ---------- 阶段 3：持有者写一次，存储记住 token ----------
            Map<String, Object> w1 = fencedWrite(res, holderToken, "结算批次 #1");
            timeline.add(step("fenced-write", holderName, w1.get("accepted"),
                    "持有者正常写入：token=" + holderToken + "，" + w1.get("note")));

            // ---------- 阶段 4：模拟 GC 停顿 -> 租约过期（直接删 key 代替等 ttl）----------
            // 为什么要删 key 而不是真的 sleep ttlMs：页面不能等 3 秒，而"过期"这件事的客观效果
            // 就是 key 没了。用 DEL 表示它，时序等价，可读性更好。
            redis.delete(leaseKey(res));
            timeline.add(step("lease-expired", holderName, null,
                    "模拟 GC 停顿/网络分区：租约在 " + ttl + "ms 后自然过期（这里直接删除 key 等价表示）。"
                            + "注意此时 " + holderName + " 的<b>本地变量里仍然认为自己持有</b>——这就是后面脏写的根源"));
        }

        // ---------- 阶段 5：第二个实例接管（拿到更大的 token）----------
        String newOwner = "instance-" + Math.min(2, n);
        if (n == 1) {
            newOwner = "instance-1-again";
        }
        Map<String, Object> acq2 = acquire(res, newOwner, ttl);
        long newToken = ((Number) acq2.get("fencingToken")).longValue();
        Map<String, Object> newStat = new LinkedHashMap<String, Object>();
        newStat.put("owner", newOwner);
        newStat.put("acquired", acq2.get("acquired"));
        newStat.put("fencingToken", acq2.get("fencingToken"));
        newStat.put("renewed", false);
        newStat.put("released", false);
        newStat.put("rejectedWrites", 0);
        ownerStats.add(newStat);
        timeline.add(step("acquire", newOwner, acq2.get("acquired"),
                "租约过期后由 " + newOwner + " 接管，" + acq2.get("note")
                        + "。fencing token 单调递增，所以新持有者的号码一定比旧的大"));

        // ---------- 阶段 6：新持有者先落一笔正常写入（存储记住更大的 token）----------
        // 顺序很关键：必须让新持有者"先写成功"，存储里记住的 token 才会抬到新值，
        // 后面旧持有者的写入才会被判为"更旧"而被拒。如果反过来先让僵尸写，
        // 存储里还只是旧 token，这次脏写就会被照单全收——这正是没有 fencing 的世界。
        Map<String, Object> w3 = fencedWrite(res, newToken, "结算批次 #2");
        timeline.add(step("fenced-write", newOwner, w3.get("accepted"),
                "新持有者正常写入：token=" + newToken + "，" + w3.get("note")));

        // ---------- 阶段 7：旧持有者苏醒，先续租（失败），再写脏（被拒），再释放（被拒）----------
        if (holder != null) {
            String holderName = String.valueOf(holder.get("owner"));
            long holderToken = ((Number) holder.get("fencingToken")).longValue();

            Map<String, Object> rn2 = renew(res, holderName, ttl);
            timeline.add(step("renew", holderName, rn2.get("renewed"),
                    "旧持有者苏醒后想续租：" + rn2.get("note")));

            Map<String, Object> w2 = fencedWrite(res, holderToken, "结算批次 #1（僵尸重写）");
            if (!Boolean.TRUE.equals(w2.get("accepted"))) {
                incrementRejected(ownerStats, holderName);
            }
            timeline.add(step("fenced-write", holderName, w2.get("accepted"),
                    "旧持有者带着 token=" + holderToken + " 写：" + w2.get("note")));

            Map<String, Object> rl = release(res, holderName);
            timeline.add(step("release", holderName, rl.get("released"),
                    "旧持有者退出时想释放：" + rl.get("note")));
        }

        // ---------- 阶段 8：新持有者正常释放 ----------
        Map<String, Object> rl2 = release(res, newOwner);
        for (Map<String, Object> s : ownerStats) {
            if (newOwner.equals(s.get("owner"))) {
                s.put("released", rl2.get("released"));
            }
        }
        timeline.add(step("release", newOwner, rl2.get("released"), String.valueOf(rl2.get("note"))));

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("resource", res);
        out.put("owners", n);
        out.put("ttlMs", ttl);
        out.put("leaseKey", leaseKey(res));
        out.put("tokenKey", tokenKey(res));
        out.put("storeKey", storeKey(res));
        out.put("finalFencingToken", newToken);
        out.put("storeToken", redis.opsForValue().get(storeKey(res)));
        out.put("ownerStats", ownerStats);
        out.put("timeline", timeline);
        out.put("noFencingNote",
                "如果没有 fencing token 会怎样：阶段 4 之后旧持有者并不知道自己已经出局（它本地的 "
                + "boolean 还是 true），阶段 6 的那次写入会被下游<b>照单全收</b>，"
                + "把新持有者刚写的「结算批次 #2」覆盖成「结算批次 #1（僵尸重写）」。"
                + "更糟的是这种覆盖不报错、不告警，等对账时才发现一笔结算被算了两次。"
                + "加上 fencing 之后，下游只认更大的 token，旧持有者的写入原地失败——"
                + "故障从「数据被污染」降级成「一次可重试的写失败」，这是数量级的差别。");
        out.put("conclusion",
                "租约负责「谁该干」，fencing token 负责「谁写的算数」，两件事必须同时做。"
                        + "只做租约 = 相信每个进程都能准时醒来；只做 fencing = 不知道当前该谁干。");
        log.info("lease lab done: resource={}, owners={}, ttl={}ms", res, n, ttl);
        return out;
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    private Map<String, Object> step(String phase, String owner, Object ok, String note) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("at", System.currentTimeMillis());
        m.put("phase", phase);
        m.put("owner", owner);
        m.put("ok", ok);
        m.put("note", note);
        return m;
    }

    private void incrementRejected(List<Map<String, Object>> ownerStats, String owner) {
        for (Map<String, Object> s : ownerStats) {
            if (owner.equals(s.get("owner"))) {
                Object v = s.get("rejectedWrites");
                long cur = v == null ? 0L : ((Number) v).longValue();
                s.put("rejectedWrites", cur + 1L);
            }
        }
    }

    /** 剩余 TTL（毫秒），-1 表示 key 不存在或没有过期时间。页面用来显示"租约还剩多久"。 */
    public long remainingMs(String resource) {
        try {
            Long t = redis.getExpire(leaseKey(resource), TimeUnit.MILLISECONDS);
            return t == null ? -1L : t.longValue();
        } catch (RuntimeException e) {
            return -1L;
        }
    }

    /** /dist/state 用：当前是否存在活跃租约（不抛异常）。 */
    public String peekHolder(String resource) {
        try {
            String v = redis.opsForValue().get(leaseKey(resource));
            return v == null ? "" : v;
        } catch (RuntimeException e) {
            return "";
        }
    }
}
