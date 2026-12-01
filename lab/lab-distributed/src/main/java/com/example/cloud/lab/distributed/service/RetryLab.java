package com.example.cloud.lab.distributed.service;

import com.example.cloud.lab.distributed.config.DistProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/**
 * 实验 4：超时与重试（Retry with Backoff + Jitter），外加熔断。
 *
 * <pre>
 * 本类要证明的现象：
 *   下游有 30% 概率失败时——不重试的成功率 70%；固定间隔重试 3 次能把成功率拉到 ~97%，
 *   但下游一旦进入"全挂"状态，固定间隔会让所有客户端在同一批时间点上一起重试，
 *   把本来只是"慢"的下游直接打成"死"。指数退避 + 抖动才是能扛住故障的做法。
 *
 * 一、超时必须小于上游超时。
 *   这是最容易搞错、也最容易造成雪崩的一条。假设网关对你的超时是 3 秒，你的下游超时设 5 秒：
 *   第 3 秒网关已经放弃并给用户回了 504，而你的线程还在等第 5 秒，等到之后可能还要再重试 3 次
 *   → 用户早就走了，你却还在占着线程、占着连接、占着下游的容量。
 *   正确关系：本层超时 × (重试次数+1) + 退避总时长 < 上游超时。
 *   本实验里 base=20ms、最多 3 次，总耗时被压在几十毫秒，就是为了让它跑在网关 5 秒连接超时之内。
 *
 * 二、重试只对幂等操作安全。
 *   "扣款"重试 = 可能扣两次（除非像实验 1 那样做了幂等）；"查询"重试 = 完全安全。
 *   一个动作能不能重试，取决于它<b>有没有幂等键</b>，而不是取决于它快不快。
 *   反过来说：给所有 RPC 无脑加重试，是分布式系统里最常见的"亲手制造重复数据"的方式。
 *
 * 三、没有抖动的指数退避 = 把请求排队打过去。
 *   纯指数退避（20ms、40ms、80ms）让所有客户端在几乎相同的时刻醒来——它们本来就同时被
 *   同一个故障打中，退避曲线又完全一样，于是第二批、第三批重试仍然是"齐步走"的尖峰。
 *   加抖动（random）把这一批请求打散到一个时间窗口里，下游看到的是平滑流量而不是脉冲。
 *   本实验用 "full jitter" 的变体：base * 2^n + random(0, base)。
 *
 * 四、熔断是重试的刹车。
 *   重试是"我多试几次"，熔断是"我先别试了"。当下游已经明确不健康时，继续重试只会
 *   让故障扩散（线程池被占满 → 自己也不可用）。熔断器三态：
 *     CLOSED    正常放行，统计失败率
 *     OPEN      直接快速失败，不碰下游（保护下游，也保护自己的线程池）
 *     HALF_OPEN 放少量探测请求，成功就回 CLOSED，失败就回 OPEN
 *   OPEN 的这段时间就是给下游"喘息"的窗口——这不是消极，恰恰是可用性设计。
 * </pre>
 */
@Service
public class RetryLab {

    private static final Logger log = LoggerFactory.getLogger(RetryLab.class);

    /** 固定种子：让"同样的参数跑两次结果接近"，页面上的对照才稳定可读。 */
    private final Random random = new Random(20240101L);

    private final DistProperties props;

    public RetryLab(DistProperties props) {
        this.props = props;
    }

    /**
     * 三种策略对照实验。
     *
     * @param totalCalls 总业务请求数（1~2000），每个请求独立判定成败
     * @param failRate   下游单次失败概率（0~1），默认 0.3
     */
    public Map<String, Object> run(int totalCalls, double failRate) {
        int total = Math.max(1, Math.min(totalCalls <= 0 ? 200 : totalCalls, 2000));
        double rate = (failRate <= 0 || failRate >= 1) ? 0.3 : failRate;
        long base = Math.max(1L, props.getRetryBaseMs());
        int maxAttempts = Math.max(1, props.getRetryMaxAttempts());

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("totalCalls", total);
        out.put("failRate", rate);
        out.put("baseMs", base);
        out.put("maxAttempts", maxAttempts);

        out.put("a", runNoRetry(total, rate));
        out.put("b", runFixedRetry(total, rate, base, maxAttempts));
        out.put("c", runBackoffJitter(total, rate, base, maxAttempts));

        out.put("timeoutNote", "超时必须小于上游超时：本实验最坏耗时约 "
                + (maxAttempts - 1) + " 次退避，合计几十毫秒，压在网关 5s 连接超时之内。"
                + "如果你的下游超时设得比上游还大，上游已经给用户回了 504，你的线程还在等——"
                + "这是雪崩最常见的起点");
        out.put("retrySafetyNote", "重试只对幂等操作安全。给「扣款」加无脑重试 = 主动制造重复扣款；"
                + "能不能重试取决于有没有幂等键（见实验 1），不取决于接口快不快");
        out.put("conclusion", "A 的成功率就是下游可用率；B 用时间换成功率但会形成重试风暴；"
                + "C 在同样的成功率下把重试压力摊平到时间轴上——分布式里「抖动」不是可选项，"
                + "而是把「同步的失败」变成「异步的流量」的唯一手段");
        return out;
    }

    // ------------------------------------------------------------------
    // 策略 A：不重试
    // ------------------------------------------------------------------

    private Map<String, Object> runNoRetry(int total, double rate) {
        long attempts = 0;
        long success = 0;
        long totalLatency = 0;
        long maxLatency = 0;

        for (int i = 0; i < total; i++) {
            attempts++;
            long cost = singleCallCost(rate);
            totalLatency += cost;
            maxLatency = Math.max(maxLatency, cost);
            if (cost >= 0) {
                success++;
            }
        }

        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("scheme", "A");
        m.put("title", "不重试：失败就失败");
        m.put("successRate", round(success * 100.0 / total));
        m.put("totalAttempts", attempts);
        m.put("avgLatencyMs", round(totalLatency / (double) total));
        m.put("maxLatencyMs", maxLatency);
        m.put("success", success);
        m.put("note", "成功率 ≈ 1 - failRate。这是对照组：所有提升都拿它当基准。"
                + "现实里很多「偶尔失败」的接口就是这么被接受的——直到业务方发现少了一部分数据");
        return m;
    }

    // ------------------------------------------------------------------
    // 策略 B：固定间隔重试
    // ------------------------------------------------------------------

    /**
     * 固定间隔重试。
     * 注意这里<b>不真的 sleep</b>：sleep 会让 2000 次调用耗时到秒级，页面直接卡死。
     * 延迟按公式累加计算，行为可读性和真实 sleep 完全一致（累计延迟就是"用户等了多久"）。
     */
    private Map<String, Object> runFixedRetry(int total, double rate, long base, int maxAttempts) {
        long attempts = 0;
        long success = 0;
        long totalLatency = 0;
        long maxLatency = 0;

        for (int i = 0; i < total; i++) {
            long latency = 0;
            boolean ok = false;
            for (int n = 0; n < maxAttempts; n++) {
                attempts++;
                long cost = singleCallCost(rate);
                latency += Math.abs(cost);
                if (cost >= 0) {
                    ok = true;
                    break;
                }
                // 固定间隔：每次失败后都等同样长的时间
                latency += base;
            }
            if (ok) {
                success++;
            }
            totalLatency += latency;
            maxLatency = Math.max(maxLatency, latency);
        }

        double theoretical = theoreticalSuccess(rate, maxAttempts);
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("scheme", "B");
        m.put("title", "固定间隔重试 " + maxAttempts + " 次");
        m.put("successRate", round(success * 100.0 / total));
        m.put("theoreticalSuccessRate", round(theoretical * 100.0));
        m.put("totalAttempts", attempts);
        m.put("avgLatencyMs", round(totalLatency / (double) total));
        m.put("maxLatencyMs", maxLatency);
        m.put("success", success);
        m.put("note", "成功率从 " + round(rate * 100) + "% 提到 " + round(theoretical * 100) + "% 左右"
                + "（理论值 1-failRate^n）。但代价是 totalAttempts 涨到 " + attempts + " 次，"
                + "而且<b>所有客户端在同一批时间点重试</b>——下游故障时这批重试会把「慢」打成「死」，"
                + "这就是重试风暴");
        return m;
    }

    // ------------------------------------------------------------------
    // 策略 C：指数退避 + 抖动
    // ------------------------------------------------------------------

    /**
     * 指数退避 + 抖动：第 n 次重试等 base * 2^n + random(0, base)。
     *
     * <p>为什么加的是 random(0, base) 而不是 random(0, base*2^n)：
     * 后者（full jitter）抖动幅度更大、更分散，但最坏情况下的等待时间也更长。
     * 这里选"退避量 + 一个小随机"是为了让页面上显示的退避序列仍然<b>看得出指数曲线</b>
     * ——教学场景要的是可读性；生产里两种都行，关键是有抖动。</p>
     */
    private Map<String, Object> runBackoffJitter(int total, double rate, long base, int maxAttempts) {
        long attempts = 0;
        long success = 0;
        long totalLatency = 0;
        long maxLatency = 0;
        long totalBackoff = 0;

        for (int i = 0; i < total; i++) {
            long latency = 0;
            boolean ok = false;
            for (int n = 0; n < maxAttempts; n++) {
                attempts++;
                long cost = singleCallCost(rate);
                latency += Math.abs(cost);
                if (cost >= 0) {
                    ok = true;
                    break;
                }
                long backoff = base * (1L << n) + (long) (random.nextDouble() * base);
                totalBackoff += backoff;
                latency += backoff;
            }
            if (ok) {
                success++;
            }
            totalLatency += latency;
            maxLatency = Math.max(maxLatency, latency);
        }

        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("scheme", "C");
        m.put("title", "指数退避 + 抖动（base*2^n + random(0,base)）");
        m.put("successRate", round(success * 100.0 / total));
        m.put("theoreticalSuccessRate", round(theoreticalSuccess(rate, maxAttempts) * 100.0));
        m.put("totalAttempts", attempts);
        m.put("avgLatencyMs", round(totalLatency / (double) total));
        m.put("maxLatencyMs", maxLatency);
        m.put("totalBackoffMs", totalBackoff);
        m.put("backoffSamples", sampleBackoff(base, maxAttempts));
        m.put("success", success);
        m.put("note", "成功率和 B 基本一样（都是 1-failRate^n），但重试时刻被抖动<b>打散</b>开了。"
                + "下游看到的不是整齐的脉冲，而是一条平滑的尾巴——这就是抖动唯一、也是全部的用处");
        return m;
    }

    // ------------------------------------------------------------------
    // 熔断
    // ------------------------------------------------------------------

    /**
     * 熔断演示：连续失败 N 次后打开断路器，后续请求快速失败，冷却后进入半开探测。
     *
     * <p>为什么用"连续失败次数"而不是"失败率"：失败率需要滑动窗口（一段时间窗内的统计），
     * 实现更重、也更容易在低流量下失真（3 次请求挂 2 次 = 66%，但其实毫无统计意义）。
     * 连续失败计数实现简单、对"下游彻底挂掉"这个最需要保护的情形反应最快。</p>
     *
     * @param mode 场景：normal（下游正常）/ flaky（30% 失败）/ down（下游全挂）。默认 flaky
     */
    public Map<String, Object> circuit(String mode) {
        String m = (mode == null || mode.trim().isEmpty()) ? "flaky" : mode.trim().toLowerCase();
        int threshold = 3;      // 连续失败 3 次 -> OPEN
        int coolDownCalls = 4;  // OPEN 状态下"挡掉"4 次请求后进入 HALF_OPEN
        int probeSuccessNeed = 2; // HALF_OPEN 需要连续成功 2 次才回 CLOSED

        double rate;
        if ("normal".equals(m)) {
            rate = 0.0;
        } else if ("down".equals(m)) {
            rate = 1.0;
        } else {
            rate = 0.3;
        }

        String state = "CLOSED";
        int consecutiveFail = 0;
        int consecutiveOk = 0;
        int openBlocked = 0;
        List<Map<String, Object>> timeline = new ArrayList<Map<String, Object>>();
        int allowed = 0;
        int blocked = 0;
        int success = 0;
        int failed = 0;

        int calls = 14;
        for (int i = 1; i <= calls; i++) {
            Map<String, Object> ev = new LinkedHashMap<String, Object>();
            ev.put("seq", i);
            ev.put("stateBefore", state);

            if ("OPEN".equals(state)) {
                openBlocked++;
                blocked++;
                ev.put("action", "快速失败（不碰下游）");
                ev.put("ok", false);
                if (openBlocked >= coolDownCalls) {
                    state = "HALF_OPEN";
                    openBlocked = 0;
                    consecutiveOk = 0;
                    ev.put("transition", "OPEN -> HALF_OPEN（冷却结束，放探测请求）");
                }
                ev.put("stateAfter", state);
                timeline.add(ev);
                continue;
            }

            // CLOSED 或 HALF_OPEN：真实打下游
            allowed++;
            long cost = singleCallCost(rate);
            boolean ok = cost >= 0;
            if (ok) {
                success++;
                consecutiveFail = 0;
                consecutiveOk++;
            } else {
                failed++;
                consecutiveOk = 0;
                consecutiveFail++;
            }
            ev.put("action", ok ? "放行 -> 下游成功" : "放行 -> 下游失败");
            ev.put("ok", ok);

            if ("HALF_OPEN".equals(state)) {
                if (ok && consecutiveOk >= probeSuccessNeed) {
                    state = "CLOSED";
                    consecutiveFail = 0;
                    ev.put("transition", "HALF_OPEN -> CLOSED（探测连续成功 " + probeSuccessNeed + " 次）");
                } else if (!ok) {
                    state = "OPEN";
                    openBlocked = 0;
                    ev.put("transition", "HALF_OPEN -> OPEN（探测失败，立刻重新熔断）");
                }
            } else if ("CLOSED".equals(state) && consecutiveFail >= threshold) {
                state = "OPEN";
                openBlocked = 0;
                ev.put("transition", "CLOSED -> OPEN（连续失败 " + threshold + " 次）");
            }

            ev.put("stateAfter", state);
            timeline.add(ev);
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("mode", m);
        out.put("failRate", rate);
        out.put("threshold", threshold);
        out.put("coolDownCalls", coolDownCalls);
        out.put("probeSuccessNeed", probeSuccessNeed);
        out.put("calls", calls);
        out.put("allowed", allowed);
        out.put("blocked", blocked);
        out.put("success", success);
        out.put("failed", failed);
        out.put("finalState", state);
        out.put("timeline", timeline);
        out.put("stateNote", "CLOSED 正常放行 → 连续失败 " + threshold + " 次 → OPEN 直接快速失败"
                + "（此时下游被彻底放过，自己的线程池也不会被拖死）→ 冷却 " + coolDownCalls
                + " 次请求后 → HALF_OPEN 放探测 → 连续成功 " + probeSuccessNeed + " 次回 CLOSED，"
                + "探测失败立刻回 OPEN");
        out.put("conclusion", "这次 " + calls + " 次调用里有 " + blocked + " 次被熔断器直接挡掉，"
                + "一次下游都没碰。熔断不是放弃请求，而是把「注定失败的等待」换成「立即可知的失败」"
                + "——这对上游意味着快速降级，对下游意味着恢复窗口");
        log.info("circuit lab done: mode={}, finalState={}, blocked={}", m, state, blocked);
        return out;
    }

    // ------------------------------------------------------------------
    // 小工具
    // ------------------------------------------------------------------

    /**
     * 模拟一次下游调用。返回 >=0 表示成功（值≈模拟耗时）；返回 -1 表示失败。
     * 用同一个 Random 实例连续取数，保证三种策略面对的是<b>同一串随机序列</b>，
     * 对照才公平（否则策略间的差异里会混进随机噪声）。
     */
    private long singleCallCost(double failRate) {
        double r = random.nextDouble();
        if (r < failRate) {
            return -1L;
        }
        // 基础耗时 1~3ms，让"平均延迟"这一列有真实感
        return 1L + (long) (random.nextDouble() * 2.0);
    }

    /** 理论成功率：1 - failRate^attempts。B 和 C 只改变重试时机，不改变这个上界。 */
    private double theoreticalSuccess(double failRate, int attempts) {
        double p = 1.0;
        for (int i = 0; i < attempts; i++) {
            p *= failRate;
        }
        return 1.0 - p;
    }

    /** 生成一段退避序列样例，页面上用来显示"退避长什么样"。 */
    private List<Long> sampleBackoff(long base, int maxAttempts) {
        List<Long> list = new ArrayList<Long>();
        Random r = new Random(7L);
        for (int n = 0; n < maxAttempts - 1; n++) {
            list.add(base * (1L << n) + (long) (r.nextDouble() * base));
        }
        return list;
    }

    private double round(double v) {
        return Math.round(v * 100.0) / 100.0;
    }
}
