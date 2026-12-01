package com.example.cloud.lab.mq.service;

import com.example.cloud.lab.mq.config.MqProperties;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;

/**
 * 实验 5：幂等消费 —— 同一条消息重复投递，业务只能被执行一次。
 *
 * <pre>
 * 这个实验要证明的现象：
 *   给同一个 bizId 连续「投递」N 次（模拟 MQ 重投），
 *   只有第 1 次真正执行业务（processed=1），
 *   后面 N-1 次全部被去重键挡掉（skipped=N-1），
 *   并且 processedBy 里只有一条记录 —— 这就是幂等的效果。
 *
 * 为什么消息队列一定是「至少一次（at-least-once）」而不是「恰好一次」：
 *   消费的流程是「读消息 → 执行业务 → 发 ACK」三步，ACK 和业务处理不可能原子化
 *   （业务可能写 MySQL，ACK 写 Redis，两个系统没有共同的事务）。
 *   于是必然存在这两个窗口：
 *     1) 业务执行成功、ACK 还没发出去，进程崩了 → 消息留在 PENDING → 被别人 XCLAIM 重投 → 业务被重复执行；
 *     2) 网络分区：ACK 发出去但 Redis 没收到 → 同上。
 *   所以「恰好一次」在分布式系统里做不到（要么靠两阶段提交，性价比极低），
 *   工程上统一的做法是：投递侧做到「至少一次」，消费侧靠幂等把「至少一次」变成「效果上恰好一次」。
 *
 * 去重怎么做：SET key value NX（等价于 SETNX）。
 *   NX 的语义是「key 不存在才设置成功」，返回 true 表示「我是第一个」，
 *   返回 false 表示「别人已经处理过了」。这个「判断 + 占位」是原子的，不用担心并发。
 *
 * SETNX 去重的两个坑（这是本实验的重点，比「怎么写 SETNX」重要得多）：
 *
 *   坑一：去重 key 的 TTL 必须覆盖「最坏的重投间隔」。
 *     不设 TTL → key 永久存在 → Redis 内存被慢慢吃光（每条消息一个 key，一天百万级）。
 *     TTL 太短 → 消息进了 PENDING 后可能几小时后才被 XCLAIM 重投，
 *               这时候 key 早过期了，去重完全失效，业务被重复执行。
 *     所以 TTL 要按「MQ 的最大重投延迟」来定（常见 24h 或 7 天），
 *     而不是拍脑袋写个 60 秒。本实验用配置项 idempotentTtlSeconds（默认 1 小时）。
 *
 *   坑二：SETNX 成功 ≠ 业务成功。如果先占用键、再执行业务、业务抛异常了，
 *     这个 key 已经写上去了，重投时会被判成「重复」直接跳过 ——
 *     结果这条消息永远没人处理（静默丢消息，比重复执行更可怕）。
 *     两种正确写法：
 *       a) 业务失败时主动 DEL 掉去重键（本实验演示这种，直观）；
 *       b) 两段式：先写「处理中」状态，业务成功后再改「已完成」，
 *          重投时看到「处理中」说明可能是上一次崩了，按超时决定是否重做。
 *     生产上 b 更稳（能区分「正在处理」和「处理完了」），a 更简单，
 *     但 a 有个残留风险：如果 DEL 之前进程就崩了，键还是会在。
 *
 * 代码里额外做了一个演示：用「业务里抛异常」的开关，让你能亲眼看到
 * 「SETNX 成功、业务失败、键被回滚」这条路径 —— 页面上的 rolledBack 计数就是它。
 * </pre>
 */
@Service
public class IdempotentLab {

    /** 去重键前缀（不含 MqProperties 的全局前缀） */
    private static final String DEDUP_PREFIX = "idem:";
    /** 处理记录 key 前缀，用来展示「是哪一次投递真正执行的」 */
    private static final String PROCESSED_PREFIX = "idem:proc:";

    private final StringRedisTemplate redis;
    private final MqProperties props;

    public IdempotentLab(StringRedisTemplate redis, MqProperties props) {
        this.redis = redis;
        this.props = props;
    }

    /**
     * 模拟「同一条业务消息被投递 N 次」。
     *
     * @param bizId      业务消息 ID（幂等键，真实项目里就是订单号 + 业务类型这种）
     * @param deliveries 投递次数（模拟重投）
     * @return 处理结果统计
     */
    public Map<String, Object> run(String bizId, int deliveries) {
        String id = (bizId == null || bizId.trim().isEmpty())
                ? "biz-" + UUID.randomUUID().toString().substring(0, 8)
                : bizId.trim();
        int times = deliveries <= 0 ? 5 : deliveries;
        // 上限 50 次：每次投递都是一次真实的 Redis 往返，再多页面就等很久了
        if (times > 50) {
            times = 50;
        }

        String dedupKey = props.key(DEDUP_PREFIX + id);
        String processedKey = props.key(PROCESSED_PREFIX + id);
        // 从头开始看这次实验：清掉上一轮的痕迹，否则第二次点「投递」会全部 skipped，
        // 页面上看不出「第一次 processed」的效果（这类「实验不可重复」是学习模块最常见的毛病）
        redis.delete(dedupKey);
        redis.delete(processedKey);

        int processed = 0;
        int skipped = 0;
        int rolledBack = 0;
        List<Map<String, Object>> timeline = new ArrayList<Map<String, Object>>();
        List<String> processedBy = new ArrayList<String>();

        for (int i = 1; i <= times; i++) {
            String deliveryId = "delivery-" + i;
            Map<String, Object> step = new LinkedHashMap<String, Object>();
            step.put("seq", Integer.valueOf(i));
            step.put("deliveryId", deliveryId);

            // 关键的原子操作：SET key value NX EX ttl
            // 用 setIfAbsent 的带过期时间重载，而不是「先 setIfAbsent 再 expire」——
            // 后者两条命令之间如果进程崩了，就会留下一个永不过期的去重键（内存泄漏 + 永久误判重复）
            Boolean first = redis.opsForValue().setIfAbsent(dedupKey, deliveryId,
                    props.getIdempotentTtlSeconds(), java.util.concurrent.TimeUnit.SECONDS);

            if (first == null || !first.booleanValue()) {
                // 已经是重复投递：直接跳过业务
                skipped++;
                step.put("action", "skipped");
                step.put("reason", "去重键已存在（SET NX 返回 false）：这条消息之前已经处理过");
                step.put("dedupKeyTtl", redis.getExpire(dedupKey));
                timeline.add(step);
                continue;
            }

            // 抢到了：第一次投递，真正执行业务
            boolean bizOk = executeBiz(id, deliveryId);
            if (bizOk) {
                processed++;
                processedBy.add(deliveryId);
                // 只有业务成功才留「已处理」标记；
                // 这个标记的 TTL 一般比去重键更长，因为它是给排查用的证据
                redis.opsForValue().set(processedKey, deliveryId + "@" + System.currentTimeMillis());
                step.put("action", "processed");
                step.put("reason", "SET NX 抢到去重键 → 执行业务成功");
                step.put("dedupKeyTtl", redis.getExpire(dedupKey));
            } else {
                // 业务失败：必须回滚去重键，否则这条消息以后每次重投都会被当成「重复」跳过，
                // 等于永久丢失（比重复执行危险得多）
                redis.delete(dedupKey);
                rolledBack++;
                step.put("action", "rolled-back");
                step.put("reason", "业务失败 → 删掉去重键，让下一次重投还能重新处理（否则消息永远被跳过）");
                step.put("dedupKeyTtl", Long.valueOf(-2L));
            }
            timeline.add(step);
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("bizId", id);
        out.put("deliveries", Integer.valueOf(times));
        out.put("processed", Integer.valueOf(processed));
        out.put("skipped", Integer.valueOf(skipped));
        out.put("rolledBack", Integer.valueOf(rolledBack));
        out.put("processedBy", processedBy);
        out.put("dedupKey", dedupKey);
        out.put("dedupTtlSeconds", Long.valueOf(props.getIdempotentTtlSeconds()));
        out.put("timeline", timeline);
        out.put("explain", "N 次投递里只有 1 次真正执行业务，其余全部被 SET NX 挡住 —— 这就是消费端幂等");
        out.put("pitfalls", buildPitfalls());
        return out;
    }

    /**
     * 两个坑写成结构化数据，页面直接渲染成列表。
     *
     * <p>放在返回值里而不是只写在注释里，是因为看页面的人往往不读源码，
     * 但「TTL 要多长」「失败了要不要删键」这两个问题恰恰是最容易踩的。</p>
     */
    private List<Map<String, Object>> buildPitfalls() {
        List<Map<String, Object>> list = new ArrayList<Map<String, Object>>();

        Map<String, Object> p1 = new LinkedHashMap<String, Object>();
        p1.put("title", "坑一：去重键的 TTL 必须覆盖最坏的重投间隔");
        p1.put("detail", "不设 TTL = 内存泄漏（每条消息一个 key）；TTL 太短 = 重投时键已过期、幂等失效。"
                + "当前 TTL=" + props.getIdempotentTtlSeconds() + " 秒，按「MQ 最大重投延迟」配置，不能拍脑袋。");
        list.add(p1);

        Map<String, Object> p2 = new LinkedHashMap<String, Object>();
        p2.put("title", "坑二：SET NX 成功但业务失败时必须删掉去重键");
        p2.put("detail", "否则这条消息以后每次重投都被判成「重复」直接跳过，等于永久丢消息。"
                + "更稳的做法是两段式：先写「处理中」，业务成功后再改「已完成」，"
                + "重投时看到「处理中」按超时决定是否重做。");
        list.add(p2);

        Map<String, Object> p3 = new LinkedHashMap<String, Object>();
        p3.put("title", "串行压测开关（可选）");
        p3.put("detail", "本实验用「制造业务异常」来演示回滚路径。要看回滚效果，"
                + "把 bizId 写成以 fail- 开头的字符串再点一次投递。");
        list.add(p3);
        return list;
    }

    /**
     * 模拟业务处理。
     *
     * <p>bizId 以 "fail-" 开头时故意失败，用来演示「SETNX 成功 + 业务失败 → 回滚去重键」这条路径。
     * 这条路径如果没被演示过，很多人写幂等时根本想不到要回滚。</p>
     */
    private boolean executeBiz(String bizId, String deliveryId) {
        if (bizId != null && bizId.startsWith("fail-")) {
            return false;
        }
        return deliveryId != null;
    }

    /** 当前去重键还剩多久过期（-2 = key 不存在），页面上显示成「TTL」列 */
    public Long dedupTtl(String bizId) {
        String id = (bizId == null || bizId.trim().isEmpty()) ? "" : bizId.trim();
        return redis.getExpire(props.key(DEDUP_PREFIX + id));
    }

    /** 清掉本实验产生的去重键（供 /mq/admin/reset 用） */
    public long cleanup(String bizId) {
        String id = (bizId == null || bizId.trim().isEmpty()) ? "" : bizId.trim();
        List<String> keys = new ArrayList<String>();
        keys.add(props.key(DEDUP_PREFIX + id));
        keys.add(props.key(PROCESSED_PREFIX + id));
        Long n = redis.delete(keys);
        return n == null ? 0L : n.longValue();
    }
}
