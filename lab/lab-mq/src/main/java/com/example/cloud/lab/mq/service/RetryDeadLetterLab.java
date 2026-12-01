package com.example.cloud.lab.mq.service;

import com.example.cloud.lab.mq.config.MqProperties;
import org.springframework.data.redis.connection.RedisStreamCommands;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 实验 4：重试与死信。
 *
 * <pre>
 * 这个实验要证明的现象：
 *   一条「注定处理失败」的消息（业务异常、脏数据、下游 500），
 *   消费 → 失败 → 不 ACK → 它留在 PENDING 里 →
 *   另一个消费者用 XCLAIM 把它抢过去再试一次 → 又失败 → ……
 *   累计失败到上限后，把它 XADD 进死信 stream 并 XACK 原消息，
 *   从此这个消费组不再被它拖累。
 *
 * 先说清一件事：Redis 没有「死信队列」这个内置功能。
 *   RabbitMQ 有 x-dead-letter-exchange，RocketMQ 有 %DLQ% 消费组，Redis 什么都没有。
 *   所谓死信队列，就是「自己约定一个 stream 名字 + 失败超过阈值就把它搬过去」这套人工规则。
 *   搬过去之后要做两件事，缺一不可：
 *     1) XADD 到死信 stream（带上原 ID、失败原因、投递次数 —— 否则死信里全是裸消息，没法排查）；
 *     2) XACK 原消息（否则它还在 PENDING 里，下次 XPENDING 还是能看到它，
 *        监控上依旧算「未消费」，等于没搬）。
 *   注意：XACK 只是把它从 PENDING 里划掉，消息本体还在原 stream 里（XLEN 不变）。
 *   想彻底删掉要再 XDEL —— 但生产上一般故意不删，留一份原始证据。
 *
 * 为什么不能无限重试（这是死信队列存在的唯一理由）：
 *   一条毒消息（比如反序列化不了、依赖的数据已经不存在）重试多少次都会失败。
 *   如果无限重试：它一直在 PENDING 里被 XCLAIM 来 XCLAIM 去，
 *   每次都要占一次「读取 + 业务处理 + 抛异常」的时间和日志，
 *   并且 XPENDING 的总数永远不会归零，告警一直红着。
 *   更糟的是如果代码是「顺序读、遇到失败就停」，这一条就能把整个消费组卡死（队头阻塞）。
 *   所以必须有上限：到上限就搬走，让消费组继续往前跑，人再慢慢查死信。
 *
 * 什么时候用 XCLAIM 而不是「重新 XREADGROUP」：
 *   "&gt;" 只给从未投递过的消息，已经投递过、只是没 ack 的消息用 "&gt;" 永远读不到；
 *   用 "0" 读能拿到「我自己的」PENDING，但拿不到「别人的」PENDING（别的消费者挂掉留下的）。
 *   要把别人的欠账接过来，唯一的手段就是 XCLAIM（改归属 + 重置空闲时间 + 投递次数 +1）。
 * </pre>
 */
@Service
public class RetryDeadLetterLab {

    /** 死信消息里附加的元数据字段：原消息 ID */
    private static final String DL_FIELD_ORIGIN_ID = "originId";
    /** 死信消息里附加的元数据字段：失败原因 */
    private static final String DL_FIELD_REASON = "reason";
    /** 死信消息里附加的元数据字段：总投递次数 */
    private static final String DL_FIELD_DELIVERY = "deliveryCount";
    /** 死信消息里附加的元数据字段：搬进死信的时间 */
    private static final String DL_FIELD_MOVED_AT = "movedAt";

    private final StringRedisTemplate redis;
    private final MqProperties props;

    public RetryDeadLetterLab(StringRedisTemplate redis, MqProperties props) {
        this.redis = redis;
        this.props = props;
    }

    /**
     * 跑一次完整的「失败 → 重试 → 死信」流程。
     *
     * @param stream           逻辑 stream 名
     * @param deadLetterStream 逻辑死信 stream 名
     * @param maxRetry         最多投递几次（含第一次），到上限就搬死信
     * @return attempts 时间线、死信条数、最终 PENDING 条数
     */
    public Map<String, Object> run(String stream, String deadLetterStream, int maxRetry) {
        String key = props.key(stream);
        String dlKey = props.key((deadLetterStream == null || deadLetterStream.trim().isEmpty())
                ? props.getDeadLetterStream() : deadLetterStream.trim());
        String group = props.getGroup();
        int limit = maxRetry <= 0 ? props.getMaxRetry() : maxRetry;
        // 上限 10 次：再多页面上的时间线就长得没法看了，而且每次重试都有真实的 Redis 往返
        if (limit > 10) {
            limit = 10;
        }

        // 组必须先存在，否则 XREADGROUP / XPENDING 全部报 NOGROUP
        try {
            redis.opsForStream().createGroup(key, ReadOffset.from("0"), group);
        } catch (RuntimeException ignore) {
            // BUSYGROUP：组已存在，正常路径
        }

        long dlBefore = safeSize(dlKey);
        List<Map<String, Object>> attempts = new ArrayList<Map<String, Object>>();

        // 第一步：拿一条「待处理」的消息。优先读真正的新消息（"&gt;"），
        // 读不到就自己造一条「毒消息」—— 这样即使 stream 是空的、页面第一次点也能跑出完整时间线
        MapRecord<String, Object, Object> msg = readOne(key, group, consumerName(1));
        if (msg == null) {
            Map<String, String> poison = new LinkedHashMap<String, String>();
            poison.put("payload", "poison-pill");
            poison.put("simulate", "always-fail");
            poison.put("ts", String.valueOf(System.currentTimeMillis()));
            RecordId id = redis.opsForStream().add(key, poison);
            // 刚写完立刻用同一个消费者读回来；读不到说明并发下被别人抢了，直接如实报错比假装成功好
            msg = readOne(key, group, consumerName(1));
            if (msg == null) {
                Map<String, Object> out = new LinkedHashMap<String, Object>();
                out.put("stream", key);
                out.put("deadLetterStream", dlKey);
                out.put("attempts", attempts);
                out.put("deadLetterCount", Long.valueOf(0L));
                out.put("finalPending", Long.valueOf(safePending(key, group)));
                out.put("error", "刚写入的毒消息没读到（可能被并发的消费者抢走了），请重试一次");
                out.put("poisonId", id == null ? "" : id.getValue());
                return out;
            }
        }

        String recordId = msg.getId() == null ? "" : msg.getId().getValue();
        String originPayload = fieldOf(msg, "payload");

        // 第二步：反复「处理失败」。第一轮用 read 拿到的那条，后面每轮都换一个消费者名去 XCLAIM。
        // 换名字是刻意为之：XCLAIM 的真实用途就是「消费者 A 挂了，B 接手」，
        // 用同一个名字 claim 看不出这层意思。
        int round = 0;
        long deliveryCount = 0L;
        String currentConsumer = consumerName(1);
        MapRecord<String, Object, Object> current = msg;

        while (round < limit) {
            round++;
            // 模拟业务处理：这里必然抛异常（真实项目里可能是「下游返回 500」「数据不存在」）
            boolean ok = simulateProcess(originPayload);
            deliveryCount = deliveryCountOf(key, group, recordId);

            Map<String, Object> step = new LinkedHashMap<String, Object>();
            step.put("round", Integer.valueOf(round));
            step.put("consumer", currentConsumer);
            step.put("id", recordId);
            step.put("result", ok ? "成功（理论上不会走到这里）" : "失败：模拟业务异常 SimulatedProcessException");
            step.put("deliveryCount", Long.valueOf(deliveryCount));
            step.put("acked", Boolean.FALSE);
            step.put("note", round == 1
                    ? "第一次投递，失败后不 ACK，消息沉到 PENDING 里"
                    : "用 XCLAIM 从上一个消费者手里抢回来重试（投递次数 +1）");
            attempts.add(step);

            if (deliveryCount >= limit) {
                // 到达上限：判定为毒消息，搬死信。
                // 顺序很重要 —— 先 XADD 到死信、再 XACK 原消息。
                // 反过来的话，如果 XADD 失败，消息已经被 ack 掉了，
                // 这条消息就彻底消失（数据丢失），属于不可接受的失败模式。
                Map<String, String> dl = new LinkedHashMap<String, String>();
                dl.put("originalStream", key);
                dl.put("originalGroup", group);
                dl.put(DL_FIELD_ORIGIN_ID, recordId);
                dl.put("payload", originPayload == null ? "" : originPayload);
                dl.put(DL_FIELD_REASON, "重试 " + deliveryCount + " 次仍失败，判定为毒消息");
                dl.put(DL_FIELD_DELIVERY, String.valueOf(deliveryCount));
                dl.put(DL_FIELD_MOVED_AT, String.valueOf(System.currentTimeMillis()));
                RecordId dlId = redis.opsForStream().add(dlKey, dl);

                // XACK：把它从 PENDING 里划掉。注意消息本体仍在原 stream 里（XLEN 不变），
                // 这是「留证据」；要真删得 XDEL，生产上一般不做
                Long acked = redis.opsForStream().acknowledge(key, group, recordId);

                Map<String, Object> last = new LinkedHashMap<String, Object>();
                last.put("round", Integer.valueOf(round));
                last.put("consumer", "dlq-mover");
                last.put("id", recordId);
                last.put("result", "搬入死信：" + dlKey + " → " + (dlId == null ? "" : dlId.getValue()));
                last.put("deliveryCount", Long.valueOf(deliveryCount));
                last.put("acked", Boolean.TRUE);
                last.put("ackResult", acked);
                last.put("note", "先 XADD 到死信 stream 再 XACK 原消息：顺序反了会丢消息");
                attempts.add(last);
                break;
            }

            // 没到上限：换一个消费者名，用 XCLAIM 抢回来。
            // minIdle 传 0 是「不等空闲时间」，学习场景要立刻重试；
            // 生产上这里应该传一个真实阈值（比如 30 秒），否则会跟正在正常处理消息的消费者抢，
            // 造成「两条业务同时处理同一条消息」——那正是需要幂等的原因（见实验 5）。
            currentConsumer = consumerName(round + 1);
            current = claimOne(key, group, currentConsumer, recordId);
            if (current == null) {
                Map<String, Object> step2 = new LinkedHashMap<String, Object>();
                step2.put("round", Integer.valueOf(round + 1));
                step2.put("consumer", currentConsumer);
                step2.put("id", recordId);
                step2.put("result", "XCLAIM 失败：消息可能已被别人 ack 或已被删除");
                step2.put("deliveryCount", Long.valueOf(deliveryCount));
                step2.put("acked", Boolean.FALSE);
                attempts.add(step2);
                break;
            }
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("stream", key);
        out.put("deadLetterStream", dlKey);
        out.put("maxRetry", Integer.valueOf(limit));
        out.put("attempts", attempts);
        out.put("deadLetterCount", Long.valueOf(safeSize(dlKey) - dlBefore));
        out.put("deadLetterTotal", Long.valueOf(safeSize(dlKey)));
        out.put("finalPending", Long.valueOf(safePending(key, group)));
        out.put("originalId", recordId);
        out.put("explain", "死信不是 Redis 内置的：就是约定一个 stream 名字，失败超过阈值就 XADD 过去再 XACK 原消息");
        return out;
    }

    /**
     * 模拟业务处理，永远失败。
     *
     * <p>为什么写成「必然返回 false」而不是随机失败：
     * 这个实验要演示的是「毒消息必定被搬进死信」这条确定性路径。
     * 随机失败会让时间线时短时长，读代码的人反而看不出规律。</p>
     */
    private boolean simulateProcess(String payload) {
        // 保留参数是为了让「这里本该拿 payload 去干活」这层意思在代码里可见
        if (payload != null && payload.startsWith("should-succeed")) {
            return true;
        }
        return false;
    }

    /** 第 N 轮用第 N 个消费者名，模拟「换了台机器/进程重启」 */
    private String consumerName(int round) {
        return props.getConsumer() + "-r" + round;
    }

    /** 用 "&gt;" 读一条新消息 */
    private MapRecord<String, Object, Object> readOne(String key, String group, String consumer) {
        List<MapRecord<String, Object, Object>> records = redis.opsForStream().read(
                Consumer.from(group, consumer),
                StreamReadOptions.empty().count(1L),
                StreamOffset.create(key, ReadOffset.lastConsumed()));
        if (records == null || records.isEmpty()) {
            return null;
        }
        return records.get(0);
    }

    /**
     * 用 XCLAIM 把一条消息从原消费者手里抢过来。
     *
     * <p>XClaimOptions 的 builder 只能以 {@code ids(...)} 结尾（它返回的是 XClaimOptions 而不是 builder），
     * 所以链式写法必须是 {@code minIdle(...).ids(...)}，
     * 先写 {@code ids(...)} 再调 {@code minIdle(...)} 编译不过 —— 这是这套 API 唯一的怪癖。</p>
     */
    private MapRecord<String, Object, Object> claimOne(String key, String group, String newConsumer, String recordId) {
        try {
            List<MapRecord<String, Object, Object>> claimed = redis.opsForStream().claim(
                    key, group, newConsumer,
                    RedisStreamCommands.XClaimOptions
                            .minIdleMs(0L)          // 0 = 不等空闲，立刻可抢
                            // 这里刻意不写 retryCount：XCLAIM 默认会把投递次数 +1，
                            // 而「重试上限」正是靠这个计数判断的，写了 RETRYCOUNT 反而会把累加重置掉。
                            // 注意 builder 只有 ids(...) 一个出口，所以链式调用必须以 ids 结尾
                            .ids(RecordId.of(recordId)));
            if (claimed == null || claimed.isEmpty()) {
                return null;
            }
            return claimed.get(0);
        } catch (RuntimeException e) {
            return null;
        }
    }

    /** 从 XPENDING 里查这条消息当前被投递过几次 */
    private long deliveryCountOf(String key, String group, String recordId) {
        try {
            PendingMessages pm = redis.opsForStream().pending(key, group,
                    org.springframework.data.domain.Range.<String>unbounded(), 100L);
            if (pm == null) {
                return 0L;
            }
            for (int i = 0; i < pm.size(); i++) {
                PendingMessage one = pm.get(i);
                if (recordId.equals(one.getIdAsString())) {
                    return one.getTotalDeliveryCount();
                }
            }
        } catch (RuntimeException ignore) {
            // 查不到就按 0 处理，主流程不因为「统计失败」而中断
        }
        return 0L;
    }

    /** XLEN 的安全版本（key 不存在时返回 0，不抛异常） */
    private long safeSize(String key) {
        try {
            Long n = redis.opsForStream().size(key);
            return n == null ? 0L : n.longValue();
        } catch (RuntimeException e) {
            return 0L;
        }
    }

    /** 未确认条数的安全版本 */
    private long safePending(String key, String group) {
        try {
            return redis.opsForStream().pending(key, group).getTotalPendingMessages();
        } catch (RuntimeException e) {
            return 0L;
        }
    }

    /** 取消息里的某个字段 */
    private String fieldOf(MapRecord<String, Object, Object> record, String field) {
        Map<Object, Object> v = record.getValue();
        if (v == null) {
            return null;
        }
        Object o = v.get(field);
        return o == null ? null : String.valueOf(o);
    }

    /** 清空死信 stream（供 /mq/admin/reset 用） */
    public boolean cleanupDeadLetter(String stream) {
        String dlKey = props.key((stream == null || stream.trim().isEmpty())
                ? props.getDeadLetterStream() : stream.trim());
        Boolean deleted = redis.delete(dlKey);
        return deleted != null && deleted.booleanValue();
    }
}
