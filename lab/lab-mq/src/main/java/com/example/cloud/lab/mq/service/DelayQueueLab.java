package com.example.cloud.lab.mq.service;

import com.example.cloud.lab.mq.config.MqProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.core.ZSetOperations;
import org.springframework.stereotype.Service;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentLinkedDeque;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 实验 6：延迟队列 —— 用 ZSET 实现「到点才执行」。
 *
 * <pre>
 * 这个实验要证明的现象：
 *   提交一个 5 秒后执行的任务，它不会立刻被执行；
 *   5 秒内点「手动扫描」都是空的，5 秒后再点，任务出现在 fired 里，
 *   并且 ZSET 的队列长度从 1 变回 0。
 *
 * 实现方式：ZSET 的 score 存「执行时刻的毫秒时间戳」，member 存任务 ID。
 *   入队：ZADD delay:queue &lt;executeAtMillis&gt; &lt;taskId&gt;
 *   扫描：ZRANGEBYSCORE delay:queue 0 now  → 捞出所有到期的
 *   出队：ZREM delay:queue &lt;taskId&gt;
 *   「取 + 删」的原子性靠「ZREM 返回 1 才算抢到」来保证（见 pollOnce 的注释）。
 *
 * 为什么不用 SET key value EX n + 监听 key 过期（keyspace notification）：
 *   1) 不保证准时。Redis 的过期删除是「惰性 + 定期抽样」两种策略：
 *      惰性删除只在你访问这个 key 时才删，定期抽样每 100ms 随机挑 20 个带 TTL 的 key 检查。
 *      所以 key 到期后可能几十秒都没被删，过期通知自然也晚 —— 延迟队列的精度完全不可控；
 *   2) 不可靠。通知走的是 pub/sub，**没有持久化、没有 ack、订阅端断线期间的事件直接丢失**。
 *      消费者重启的那 10 秒里过期的任务，永远不会被通知到，就永久丢了；
 *   3) 只在单个 Redis 有效。主从切换后，从库的过期通知行为不同（从库不主动删 key），
 *      订阅端连到从库就彻底收不到；
 *   4) 无法查询「队列里现在有哪些任务」—— 过期通知只能被动等事件，做不了后台管理页。
 *   ZSET 方案这四条全部解决：有序、可范围查、可持久化（AOF/RDB）、跨重启不丢。
 *
 * ZSET 方案的代价（必须说清楚，不然会以为它完美）：
 *   1) 精度上限 = 轮询间隔。任务是「被扫到」才执行的，最长会晚一个 delayPollMs。
 *      想要毫秒级精度就得把间隔调到很小，代价是空转的 ZRANGEBYSCORE 命令变多。
 *      所以延迟队列适合「分钟级/小时级」的定时任务（订单超时取消、预约提醒），
 *      不适合「毫秒级精确定时」；
 *   2) 并发扫描会重复取到同一条。两个线程同时 ZRANGEBYSCORE 都看到任务 A 到期，
 *      如果先处理再删除，A 就被执行了两次。
 *      正确做法有两种：
 *        a) ZREM 成功（返回 1）才算抢到执行权，返回 0 说明别人先删了，直接跳过 —— 本实验用这种；
 *        b) 用 Lua 脚本把「ZRANGEBYSCORE + ZREM」合成一次原子操作，彻底杜绝窗口。
 *      a 的窗口在于「ZREM 与执行业务之间」，但那个窗口只影响「执行失败后能否重试」，
 *      不影响「会不会重复执行」—— 因为 ZREM 是原子的，谁删到谁执行；
 *   3) 分区/水平扩展时要分片。所有任务挤在一个 ZSET 里，单 key 会变成热点，
 *      量大了要按任务类型或时间范围拆成多个 key。
 * </pre>
 */
@Service
public class DelayQueueLab {

    private static final Logger log = LoggerFactory.getLogger(DelayQueueLab.class);

    /** 后台线程每次最多捞多少个到期任务，防止一次扫太多把线程占住 */
    private static final int BATCH = 50;
    /** 页面上最多保留多少条「已触发」记录 */
    private static final int FIRED_KEEP = 50;

    private final StringRedisTemplate redis;
    private final MqProperties props;

    /** 后台扫描线程：单线程足够，扫描本身很轻，多线程反而增加重复取的风险 */
    private ScheduledExecutorService poller;
    /** 已触发的任务（最近 FIRED_KEEP 条），只放内存 —— 学习模块不要求它跨重启 */
    private final ConcurrentLinkedDeque<Map<String, Object>> fired = new ConcurrentLinkedDeque<Map<String, Object>>();
    /** 后台扫描累计触发了多少个，页面上能看到「自动跑」的证据 */
    private final AtomicLong autoFiredCount = new AtomicLong(0L);
    /** 后台扫描累计跑了几轮，用来证明线程确实活着 */
    private final AtomicLong pollRounds = new AtomicLong(0L);

    public DelayQueueLab(StringRedisTemplate redis, MqProperties props) {
        this.redis = redis;
        this.props = props;
    }

    /**
     * 启动后台扫描线程。
     *
     * <p>用 @PostConstruct 而不是在构造器里起线程：构造器执行时 Spring 还没把 bean 放进容器，
     * 如果线程一起跑就调用了别的 bean（比如这里将来要加的告警服务），会拿到 null 或者半初始化的对象。</p>
     *
     * <p>为什么是守护线程（setDaemon(true)）：万一 shutdownNow 没来得及执行，
     * 守护线程不会阻止 JVM 退出。反过来，如果做成非守护线程，
     * 一个卡住的扫描线程会让整个进程关不掉，重启时只能 kill -9。</p>
     */
    @PostConstruct
    public void start() {
        ThreadFactory tf = new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "mq-delay-poller");
                t.setDaemon(true);
                return t;
            }
        };
        poller = Executors.newSingleThreadScheduledExecutor(tf);
        long interval = props.getDelayPollMs() <= 0 ? 500L : props.getDelayPollMs();
        // scheduleWithFixedDelay 而不是 scheduleAtFixedRate：
        // 固定延迟能保证「上一次跑完再等 interval」，不会因为某次扫描变慢而堆积一串待执行任务
        poller.scheduleWithFixedDelay(new Runnable() {
            @Override
            public void run() {
                try {
                    pollRounds.incrementAndGet();
                    List<Map<String, Object>> due = pollOnce(BATCH);
                    if (!due.isEmpty()) {
                        autoFiredCount.addAndGet(due.size());
                        for (Map<String, Object> one : due) {
                            one.put("trigger", "auto");
                            pushFired(one);
                        }
                        log.info("延迟队列后台扫描触发 {} 个任务", Integer.valueOf(due.size()));
                    }
                } catch (Throwable e) {
                    // 后台线程绝不能因为一次异常就死掉：ScheduledExecutorService 里
                    // 一旦 Runnable 抛出未捕获异常，后续调度会被静默取消，
                    // 表现就是「延迟队列某天开始再也不执行了」，而且没有任何报错
                    log.warn("延迟队列后台扫描失败（已忽略，线程继续）", e);
                }
            }
        }, interval, interval, TimeUnit.MILLISECONDS);
        log.info("延迟队列后台扫描线程已启动，间隔 {}ms", Long.valueOf(interval));
    }

    /**
     * 停止后台线程。
     *
     * <p>shutdownNow 会中断正在执行的扫描。这里不需要「跑完手上的再退出」，
     * 因为到期任务还在 ZSET 里，进程重启后自然会被重新扫到（这正是 ZSET 方案比 pub/sub 好的地方）。</p>
     */
    @PreDestroy
    public void stop() {
        if (poller != null) {
            poller.shutdownNow();
            log.info("延迟队列后台扫描线程已停止");
        }
    }

    /**
     * 提交一个延迟任务。
     *
     * @param taskId  任务 ID（业务侧唯一标识）
     * @param delayMs 延迟毫秒数
     */
    public Map<String, Object> submit(String taskId, long delayMs) {
        String queueKey = props.key(props.getDelayQueueKey());
        String id = (taskId == null || taskId.trim().isEmpty())
                ? "task-" + System.currentTimeMillis() : taskId.trim();
        long delay = delayMs <= 0 ? 1000L : delayMs;
        // 上限 10 分钟：演示用，再长用户就等不到「自动触发」那一刻了
        if (delay > 600000L) {
            delay = 600000L;
        }
        long executeAt = System.currentTimeMillis() + delay;

        // score 用 double 存毫秒时间戳：2^53 以内都能精确表示，
        // 而毫秒时间戳现在是 1.7e12，远小于 9e15，所以不会丢精度。
        // 如果哪天有人想存「纳秒」，这里就会出问题 —— 纳秒时间戳已经接近 1e18 了
        redis.opsForZSet().add(queueKey, id, (double) executeAt);

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("taskId", id);
        out.put("executeAt", Long.valueOf(executeAt));
        out.put("executeAtText", formatTime(executeAt));
        out.put("delayMs", Long.valueOf(delay));
        out.put("queueSize", Long.valueOf(safeCard(queueKey)));
        out.put("nextDueInMs", Long.valueOf(nextDueInMs(queueKey)));
        return out;
    }

    /**
     * 手动触发一次扫描（页面上「立即扫描」按钮）。
     *
     * @return 本次到期的任务
     */
    public Map<String, Object> poll() {
        String queueKey = props.key(props.getDelayQueueKey());
        List<Map<String, Object>> due = pollOnce(BATCH);
        for (Map<String, Object> one : due) {
            one.put("trigger", "manual");
            pushFired(one);
        }
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("fired", due);
        out.put("firedCount", Integer.valueOf(due.size()));
        out.put("queueSize", Long.valueOf(safeCard(queueKey)));
        out.put("nextDueInMs", Long.valueOf(nextDueInMs(queueKey)));
        out.put("autoFiredTotal", Long.valueOf(autoFiredCount.get()));
        out.put("pollRounds", Long.valueOf(pollRounds.get()));
        out.put("explain", due.isEmpty()
                ? "没有到期任务：ZRANGEBYSCORE 用 score <= now 去捞，捞不到说明提交的任务还没到点"
                : "捞到 " + due.size() + " 个到期任务，并且 ZREM 成功删掉了它们");
        return out;
    }

    /**
     * 队列当前状态。
     */
    public Map<String, Object> state() {
        String queueKey = props.key(props.getDelayQueueKey());
        long size = safeCard(queueKey);

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("queueKey", queueKey);
        out.put("queueSize", Long.valueOf(size));
        out.put("nextDueInMs", Long.valueOf(nextDueInMs(queueKey)));
        out.put("nextDueAt", nextDueAt(queueKey));
        out.put("pollIntervalMs", Long.valueOf(props.getDelayPollMs()));
        out.put("autoFiredTotal", Long.valueOf(autoFiredCount.get()));
        out.put("pollRounds", Long.valueOf(pollRounds.get()));
        out.put("pollerAlive", Boolean.valueOf(poller != null && !poller.isShutdown()));
        out.put("recentFired", new ArrayList<Map<String, Object>>(fired));
        out.put("explain", "精度上限 = 轮询间隔（" + props.getDelayPollMs()
                + "ms）：任务是「被扫到」才执行，最长会晚一个扫描周期");
        return out;
    }

    /**
     * 真正执行「捞出到期任务 + 删除 + 返回」。
     *
     * <p>这是整个延迟队列唯一有并发风险的地方，注释写细一点：
     * 先用 rangeByScoreWithScores 拿到「到期候选」，再逐个 ZREM。
     * **只有 ZREM 返回 1 的那个线程才算抢到**，返回 0 说明它已经被别的线程删掉了，
     * 直接跳过、不执行 —— 这样即使后台线程和页面上的手动扫描同时跑，
     * 同一个任务也只会被执行一次。</p>
     *
     * <p>如果反过来写成「先执行业务、再 ZREM」，那么两个扫描线程会各自执行一次，
     * 结果就是任务被重复执行（比如重复发了两条短信）。
     * 这就是「先抢占再执行」和「先执行再删除」的本质差别。</p>
     *
     * @param limit 本次最多处理多少个
     */
    private List<Map<String, Object>> pollOnce(int limit) {
        String queueKey = props.key(props.getDelayQueueKey());
        long now = System.currentTimeMillis();

        // 用带 score 的版本，才能把「原定执行时间」和「实际延迟了多少」一起报给页面
        Set<ZSetOperations.TypedTuple<String>> due = redis.opsForZSet()
                .rangeByScoreWithScores(queueKey, 0D, (double) now, 0L, (long) limit);
        if (due == null || due.isEmpty()) {
            return new ArrayList<Map<String, Object>>();
        }

        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        for (ZSetOperations.TypedTuple<String> tuple : due) {
            String taskId = tuple.getValue();
            if (taskId == null) {
                continue;
            }
            // 抢占：删成功（1）才执行
            Long removed = redis.opsForZSet().remove(queueKey, taskId);
            if (removed == null || removed.longValue() != 1L) {
                // 别人先删了 —— 说明这个任务已经被执行过，跳过，避免重复执行
                continue;
            }
            Double score = tuple.getScore();
            long executeAt = score == null ? now : score.longValue();

            Map<String, Object> one = new LinkedHashMap<String, Object>();
            one.put("taskId", taskId);
            one.put("executeAt", Long.valueOf(executeAt));
            one.put("executeAtText", formatTime(executeAt));
            one.put("firedAt", Long.valueOf(now));
            one.put("firedAtText", formatTime(now));
            // lateMs = 实际执行时间 - 计划执行时间，正好等于「轮询带来的误差」
            one.put("lateMs", Long.valueOf(now - executeAt));
            out.add(one);
        }
        return out;
    }

    /** 把一次触发记录塞进最近列表，超过上限就从尾部丢 */
    private void pushFired(Map<String, Object> one) {
        fired.addFirst(one);
        while (fired.size() > FIRED_KEEP) {
            fired.pollLast();
        }
    }

    /**
     * 下一个任务还有多久到期（毫秒）。
     *
     * <p>用 rangeWithScores(key, 0, 0) 取 score 最小的那个：ZSET 天然按 score 升序，
     * 所以 index 0 就是「最早到期」的任务。
     * 返回 -1 表示队列为空（页面显示成「—」）。</p>
     */
    private long nextDueInMs(String queueKey) {
        try {
            Set<ZSetOperations.TypedTuple<String>> head = redis.opsForZSet().rangeWithScores(queueKey, 0L, 0L);
            if (head == null || head.isEmpty()) {
                return -1L;
            }
            ZSetOperations.TypedTuple<String> first = head.iterator().next();
            Double score = first.getScore();
            if (score == null) {
                return -1L;
            }
            // 可能已经过期但还没被扫走，这时返回负数；页面显示 0 更直观，
            // 所以这里保留真实差值，由前端决定怎么显示
            return score.longValue() - System.currentTimeMillis();
        } catch (RuntimeException e) {
            return -1L;
        }
    }

    /** 下一个任务的绝对到期时刻（毫秒），队列为空时返回 null */
    private Long nextDueAt(String queueKey) {
        long in = nextDueInMs(queueKey);
        if (in == -1L) {
            return null;
        }
        return Long.valueOf(System.currentTimeMillis() + in);
    }

    /** ZCARD 的安全版本 */
    private long safeCard(String queueKey) {
        try {
            Long n = redis.opsForZSet().zCard(queueKey);
            return n == null ? 0L : n.longValue();
        } catch (RuntimeException e) {
            return 0L;
        }
    }

    /** 毫秒时间戳 → "HH:mm:ss.SSS"，让页面上的时间线好读 */
    private String formatTime(long millis) {
        java.text.SimpleDateFormat sdf = new java.text.SimpleDateFormat("HH:mm:ss.SSS");
        return sdf.format(new java.util.Date(millis));
    }

    /**
     * 清空延迟队列（供 /mq/admin/reset 用）。
     *
     * @return 删掉的 key 个数
     */
    public long cleanup() {
        List<String> keys = new ArrayList<String>();
        keys.add(props.key(props.getDelayQueueKey()));
        keys.add(props.key(props.getDelayFiredKey()));
        Long n = redis.delete(keys);
        fired.clear();
        autoFiredCount.set(0L);
        pollRounds.set(0L);
        return n == null ? 0L : n.longValue();
    }

    /** 只读快照，避免外部直接改内部 deque */
    public List<Map<String, Object>> recentFired() {
        return Collections.unmodifiableList(new ArrayList<Map<String, Object>>(fired));
    }
}
