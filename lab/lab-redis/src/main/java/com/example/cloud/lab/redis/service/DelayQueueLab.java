package com.example.cloud.lab.redis.service;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.connection.RedisZSetCommands;
import org.springframework.data.redis.core.DefaultTypedTuple;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;

/**
 * 延迟队列实验：ZSET 是 Redis 里最实用的"定时器"。
 *
 * <p>需求很常见：下单 30 分钟未支付自动取消、订单完成后 7 天自动评价、
 * 优惠券到期前 1 小时提醒。这些"未来某刻要做的事"就是延迟队列。</p>
 *
 * <p>本实验用 <b>ZSET</b> 实现，member 是任务 id，score 是"该执行的毫秒时间戳"。
 * 出队就是</p>
 * <pre>
 *   到期的 = ZRANGEBYSCORE queue 0 now LIMIT 0 N     // 取到期任务
 *   ZREM queue 该任务                                // 抢占（谁删掉谁负责执行）
 * </pre>
 *
 * <p><b>为什么必须 ZREM 成功才执行</b>：如果有两个消费者同时 {@code ZRANGEBYSCORE}
 * 拿到同一个任务，谁都不删就都会执行——重复。正确姿势是"先删再执行"，
 * 用 {@code ZREM} 的返回值（1 表示真删掉了）当作分布式抢占凭证。
 * 更严谨的做法是整段写成 Lua，把"取+删"做成原子操作。</p>
 *
 * <p><b>为什么不用 {@code SET key value EX n} + key 过期通知</b>：
 * Redis 的过期删除是"惰性 + 定期抽样"，通知不保证准时到达（可能延迟几十秒甚至丢），
 * 且 pub/sub 不持久化——订阅方断线期间的通知永久丢失。延迟队列要求"至少一次"，
 * 这两点都不满足。</p>
 *
 * <p><b>代价</b>：轮询间隔决定精度上限（本实验 500ms），且空转时也占 CPU。
 * 生产上通常按"最小堆 + 定时唤醒"优化，或者直接用 Redis 5.0+ 的 Stream。</p>
 */
@Service
public class DelayQueueLab {

    private static final Logger log = LoggerFactory.getLogger(DelayQueueLab.class);

    /** ZSET：score = 执行时刻（毫秒时间戳），member = 任务 id。 */
    public static final String QUEUE_KEY = "lab:delay:queue";
    /** 已触发任务的记录（方便页面看"刚才放了什么炮"）。 */
    private static final String FIRED_KEY = "lab:delay:fired";

    private final StringRedisTemplate redis;

    /** 后台扫描线程：单线程就够，扫 ZSET 很快。 */
    private ScheduledExecutorService poller;

    /** 扫描间隔，决定延迟精度上限。 */
    private static final long POLL_INTERVAL_MS = 500L;

    public DelayQueueLab(StringRedisTemplate redis) {
        this.redis = redis;
    }

    @PostConstruct
    public void start() {
        poller = Executors.newSingleThreadScheduledExecutor(r -> {
            Thread t = new Thread(r, "delay-queue-poller");
            t.setDaemon(true);
            return t;
        });
        poller.scheduleWithFixedDelay(() -> {
            try {
                poll();
            } catch (Throwable e) {
                // 后台线程绝不能因为一次异常就死掉，否则延迟队列静默失效
                log.warn("延迟队列扫描失败：{}", e.toString());
            }
        }, POLL_INTERVAL_MS, POLL_INTERVAL_MS, TimeUnit.MILLISECONDS);
        log.info("延迟队列扫描线程已启动，间隔 {}ms，key={}", Long.valueOf(POLL_INTERVAL_MS), QUEUE_KEY);
    }

    @PreDestroy
    public void stop() {
        if (poller != null) {
            poller.shutdownNow();
        }
    }

    /**
     * 投递一个延迟任务。
     *
     * @param taskId  任务标识（重复投递同一个 id 会覆盖 score，这是 ZSET 的语义）
     * @param delayMs 延迟多少毫秒执行
     */
    public Map<String, Object> submit(String taskId, long delayMs) {
        long executeAt = System.currentTimeMillis() + Math.max(0, delayMs);
        redis.opsForZSet().add(QUEUE_KEY, taskId, (double) executeAt);
        Long size = redis.opsForZSet().zCard(QUEUE_KEY);

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("taskId", taskId);
        out.put("delayMs", Long.valueOf(delayMs));
        out.put("executeAt", Long.valueOf(executeAt));
        out.put("queueSize", size == null ? Integer.valueOf(0) : Integer.valueOf(size.intValue()));
        out.put("note", "同一个 taskId 重复 submit 会覆盖 score（ZSET 语义）。"
                + "如果你的业务要求「同 id 只能有一个待执行任务」，这正好是想要的行为；"
                + "如果要求「每个请求都独立执行」，taskId 必须带唯一后缀。");
        return out;
    }

    /**
     * 手动触发一次扫描，返回本次到期的任务。
     *
     * <p>注意这是"手动",后台线程也在扫，所以两边可能抢同一批——这正是
     * {@code ZREM} 返回值判断的价值：抢不到的那个拿到 0，直接跳过。</p>
     */
    public List<String> poll() {
        long now = System.currentTimeMillis();
        // 取到期的前 100 个
        Set<String> due = redis.opsForZSet().rangeByScore(QUEUE_KEY, 0, (double) now, 0, 100);
        if (due == null || due.isEmpty()) {
            return Collections.emptyList();
        }
        List<String> fired = new ArrayList<String>();
        for (String taskId : due) {
            // 关键：ZREM 返回 1 才说明"这个任务归我执行"。
            // 两个扫描线程同时看到同一个任务时，只有一个能拿到 1。
            Long removed = redis.opsForZSet().remove(QUEUE_KEY, taskId);
            if (removed != null && removed.longValue() == 1L) {
                fired.add(taskId);
                // 记录已触发，供页面查看（用 ZSET 存触发时刻，最多留最近 100 条）
                redis.opsForZSet().add(FIRED_KEY, taskId, (double) System.currentTimeMillis());
            }
        }
        if (!fired.isEmpty()) {
            // 修剪历史记录，避免无限增长
            Long firedSize = redis.opsForZSet().zCard(FIRED_KEY);
            if (firedSize != null && firedSize.longValue() > 100L) {
                redis.opsForZSet().removeRange(FIRED_KEY, 0, firedSize.longValue() - 101L);
            }
            log.info("延迟队列触发 {} 个任务：{}", Integer.valueOf(fired.size()), fired);
        }
        return fired;
    }

    /** 队列状态：长度、最早到期、剩余毫秒、已触发记录。 */
    public Map<String, Object> state() {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        Long size = redis.opsForZSet().zCard(QUEUE_KEY);
        out.put("queueSize", size == null ? Integer.valueOf(0) : Integer.valueOf(size.intValue()));

        Set<ZSetOperations.TypedTuple<String>> first =
                redis.opsForZSet().rangeWithScores(QUEUE_KEY, 0, 0);
        if (first != null && !first.isEmpty()) {
            ZSetOperations.TypedTuple<String> tuple = first.iterator().next();
            long executeAt = tuple.getScore() == null ? 0L : tuple.getScore().longValue();
            long remain = executeAt - System.currentTimeMillis();
            out.put("nextTaskId", tuple.getValue());
            out.put("nextExecuteAt", Long.valueOf(executeAt));
            out.put("nextDueInMs", Long.valueOf(remain));
            out.put("nextDueInText", remain > 0 ? (remain + " ms 后") : "已到期，等下一轮扫描");
        } else {
            out.put("nextTaskId", null);
            out.put("nextDueInMs", null);
            out.put("nextDueInText", "队列为空");
        }

        // 最近触发的 20 条（按触发时刻倒序）
        Set<ZSetOperations.TypedTuple<String>> fired =
                redis.opsForZSet().reverseRangeWithScores(FIRED_KEY, 0, 19);
        List<Map<String, Object>> recent = new ArrayList<Map<String, Object>>();
        if (fired != null) {
            for (ZSetOperations.TypedTuple<String> t : fired) {
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                m.put("taskId", t.getValue());
                m.put("firedAt", t.getScore() == null ? null : Long.valueOf(t.getScore().longValue()));
                recent.add(m);
            }
        }
        out.put("recentFired", recent);
        out.put("pollIntervalMs", Long.valueOf(POLL_INTERVAL_MS));
        out.put("precisionNote", "扫描间隔 " + POLL_INTERVAL_MS + "ms 决定了延迟精度的上限："
                + "到期时间落在两次扫描之间的任务，最多晚 " + POLL_INTERVAL_MS + "ms 被执行。"
                + "要更精确就得缩短间隔，代价是空转的 CPU 与 Redis 请求量。");
        return out;
    }

    /** 清空队列与历史。 */
    public int cleanup() {
        // 注意：RedisTemplate.delete(String) 返回 Boolean，delete(Collection) 才返回 Long。
        // 单 key 版本返回的是"删掉了没有"，不是"删了几个"。
        Boolean a = redis.delete(QUEUE_KEY);
        Boolean b = redis.delete(FIRED_KEY);
        int n = 0;
        if (Boolean.TRUE.equals(a)) {
            n++;
        }
        if (Boolean.TRUE.equals(b)) {
            n++;
        }
        return n;
    }

    /**
     * 批量压入 N 个任务，用于压测"同一秒到期"时 ZREM 抢占是否可靠。
     */
    public Map<String, Object> burst(int count, long delayMs) {
        int n = Math.max(1, Math.min(count, 5000));
        long executeAt = System.currentTimeMillis() + Math.max(0, delayMs);
        Set<ZSetOperations.TypedTuple<String>> tuples = new java.util.LinkedHashSet<ZSetOperations.TypedTuple<String>>();
        for (int i = 0; i < n; i++) {
            tuples.add(new DefaultTypedTuple<String>("burst-" + i + "-" + executeAt, (double) executeAt));
        }
        redis.opsForZSet().add(QUEUE_KEY, tuples);
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("pushed", Integer.valueOf(n));
        out.put("executeAt", Long.valueOf(executeAt));
        out.put("note", "这批任务会在同一毫秒到期。等 " + delayMs + "ms 后看队列被消费掉多少 —— "
                + "应该一个不多一个不少，证明 ZREM 抢占是可靠的。");
        return out;
    }
}
