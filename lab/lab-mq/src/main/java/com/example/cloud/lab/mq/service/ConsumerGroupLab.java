package com.example.cloud.lab.mq.service;

import com.example.cloud.lab.mq.config.MqProperties;
import org.springframework.dao.DataAccessException;
import org.springframework.data.redis.connection.stream.Consumer;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.PendingMessage;
import org.springframework.data.redis.connection.stream.PendingMessages;
import org.springframework.data.redis.connection.stream.PendingMessagesSummary;
import org.springframework.data.redis.connection.stream.ReadOffset;
import org.springframework.data.redis.connection.stream.StreamOffset;
import org.springframework.data.redis.connection.stream.StreamReadOptions;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 实验 2：消费组 —— 一条消息只被一个消费者拿到，ack 之后才算处理完。
 *
 * <pre>
 * 这个实验要证明的现象：
 *   同一个消费组里，两个消费者同时读，消息会被「分给你一条、分给我一条」，
 *   不会重复；而读走但没 ack 的消息会挂在 PENDING 表里，
 *   用 XPENDING 能查到「谁读走了、挂了多久、被投递过几次」。
 *
 * 核心概念：ReadOffset 里 "&gt;" 和 "0" 的区别（这是最容易搞混的一处）：
 *   - "&gt;"  意思是「我要新消息」：只把消费组的游标往后推，拿到从未投递给本组任何人的消息。
 *            用 "&gt;" 反复读，读过的不会再来（除非重新 XCLAIM）。
 *   - "0"  意思是「我要我 PENDING 里还没 ack 的消息」：把历史欠账重新拉一遍，
 *            常用于进程重启后「把上次没处理完的捞回来接着做」。
 *   初学者的典型 bug：重启后用 "&gt;" 读，结果上次没 ack 的消息永远躺在 PENDING 里没人管。
 *
 * 为什么必须 ACK：
 *   1) PENDING 表是按消费组存的，每条未 ack 的消息都要占内存（记录 ID + 消费者名 + 投递次数）；
 *      长期不 ack，PENDING 只增不减，最后把 Redis 内存吃光；
 *   2) 没 ack 的消息处于「归属某个消费者」的状态，别的消费者想接手必须 XCLAIM，
 *      而 XCLAIM 的目的是「故障转移」，不是「日常清理」；
 *   3) 很多监控（消息积压告警）看的就是 XPENDING 的数量，
 *      不 ack 会让监控一直红着，真正出问题时反而没人信。
 * </pre>
 */
@Service
public class ConsumerGroupLab {

    private final StringRedisTemplate redis;
    private final MqProperties props;

    public ConsumerGroupLab(StringRedisTemplate redis, MqProperties props) {
        this.redis = redis;
        this.props = props;
    }

    /**
     * 建消费组（XGROUP CREATE ... MKSTREAM）。
     *
     * <p>为什么要带 MKSTREAM：stream 还不存在时（新环境、刚 reset 完），
     * 不带 MKSTREAM 的 XGROUP CREATE 会直接报
     * "ERR The XGROUP subcommand requires the key to exist"，页面第一次点「初始化」就失败。
     * Spring Data 的 {@code createGroup(key, offset, group)} 内部已经带了 MKSTREAM=true。</p>
     *
     * <p>为什么要 try/catch：组已存在时 Redis 返回 BUSYGROUP 错误，
     * 但「组已经在了」对调用方来说其实是成功 —— 这种错误必须吃掉，
     * 否则页面第二次点「初始化」就红一片，用户以为是坏了。</p>
     *
     * @param stream 逻辑 stream 名
     * @param group  消费组名
     * @return group 名 + 是否新建
     */
    public Map<String, Object> ensureGroup(String stream, String group) {
        String key = props.key(stream);
        String g = (group == null || group.trim().isEmpty()) ? props.getGroup() : group.trim();

        boolean created = false;
        String note = "已存在，复用原组（消费游标不会被重置）";
        try {
            // ReadOffset.from("0")：游标从最早那条开始，这样实验 1 先造的数据，实验 2 也能消费到。
            // 如果用 ReadOffset.latest()（即 "$"），组只认「建组之后」的新消息，
            // 之前造的数据永远读不到 —— 页面会显示「消费到 0 条」，非常像 bug。
            redis.opsForStream().createGroup(key, ReadOffset.from("0"), g);
            created = true;
            note = "新建成功，游标从最早的消息开始（等价于 XGROUP CREATE ... 0 MKSTREAM）";
        } catch (DataAccessException e) {
            // BUSYGROUP Consumer Group name already exists —— 正常的幂等路径，不是错误
            if (!isBusyGroup(e)) {
                throw e;
            }
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("stream", key);
        out.put("group", g);
        out.put("created", Boolean.valueOf(created));
        out.put("note", note);
        return out;
    }

    /**
     * 消费（XREADGROUP ... COUNT n STREAMS key &gt;），读完**不自动 ack**。
     *
     * <p>为什么不 ack 才是这个实验的重点：如果不 ack 也看不到东西，
     * 就没法证明「消息已经被读走了，但仍然算在未确认里」这件事。
     * 具体做法是只调 read，不调 acknowledge：
     * Spring Data 的 {@code opsForStream().read(...)} 内部只发 XREADGROUP，不会替我们补 XACK，
     * 所以读到的消息会老老实实留在 PENDING 表里（这一点可以在 PENDING 卡片里立刻验证）。</p>
     *
     * <p>StreamReadOptions.empty() 里刻意**不加 noack()**：
     * noack 的意思是「读完直接从 PENDING 里划掉」，那是「至多一次」的语义，
     * 正好与实验目的相反（我们要的就是留在 PENDING）。</p>
     *
     * @param stream   逻辑 stream 名
     * @param group    消费组名
     * @param consumer 消费者名
     * @param count    本次最多读几条
     */
    public Map<String, Object> consume(String stream, String group, String consumer, int count) {
        String key = props.key(stream);
        String g = (group == null || group.trim().isEmpty()) ? props.getGroup() : group.trim();
        String c = (consumer == null || consumer.trim().isEmpty()) ? props.getConsumer() : consumer.trim();
        int n = count <= 0 ? 1 : count;
        if (n > 100) {
            n = 100;
        }

        // 组不存在时 XREADGROUP 会报 NOGROUP，先兜底建一次，
        // 这样用户不点「初始化」直接点「消费」也不会看到天书般的错误
        ensureGroup(stream, g);

        List<MapRecord<String, Object, Object>> records = redis.opsForStream().read(
                Consumer.from(g, c),
                StreamReadOptions.empty().count(n),
                // ">" = 只给我从未投递过的新消息；读走之后它们立刻进入本组 PENDING，等 XACK
                StreamOffset.create(key, ReadOffset.lastConsumed()));

        List<Map<String, Object>> messages = new ArrayList<Map<String, Object>>();
        if (records != null) {
            for (MapRecord<String, Object, Object> record : records) {
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                m.put("id", record.getId() == null ? "" : record.getId().getValue());
                m.put("consumer", c);
                Map<String, String> fields = new LinkedHashMap<String, String>();
                Map<Object, Object> raw = record.getValue();
                if (raw != null) {
                    for (Map.Entry<Object, Object> e : raw.entrySet()) {
                        fields.put(String.valueOf(e.getKey()),
                                e.getValue() == null ? "" : String.valueOf(e.getValue()));
                    }
                }
                m.put("fields", fields);
                messages.add(m);
            }
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("stream", key);
        out.put("group", g);
        out.put("consumer", c);
        out.put("readCount", Integer.valueOf(messages.size()));
        out.put("messages", messages);
        out.put("autoAck", Boolean.FALSE);
        // 把「读完之后 PENDING 涨了多少」直接给出来，页面能一眼看到「读了但没 ack 会挂着」
        out.put("pendingTotal", pendingTotal(key, g));
        return out;
    }

    /**
     * 确认（XACK）。
     *
     * <p>XACK 的语义要说清楚：它只做「从 PENDING 表里划掉」这一件事，
     * **不会删除消息本身**。消息还在 stream 里（XLEN 不变），
     * 所以已经 ack 的消息仍然能被 XRANGE 看到 —— 这是很多人第一次用 Stream 时最大的误解。</p>
     *
     * @param stream 逻辑 stream 名
     * @param group  消费组名
     * @param ids    要 ack 的消息 ID
     */
    public Map<String, Object> ack(String stream, String group, List<String> ids) {
        String key = props.key(stream);
        String g = (group == null || group.trim().isEmpty()) ? props.getGroup() : group.trim();

        long acked = 0L;
        List<String> skipped = new ArrayList<String>();
        if (ids != null) {
            for (String id : ids) {
                if (id == null || id.trim().isEmpty()) {
                    continue;
                }
                // 逐条 ack 而不是一次性传数组，是为了让「哪条没 ack 掉」能被单独报出来：
                // 一次性传 N 个 ID，Redis 只会回一个数字，
                // 当数字小于 N 时你根本不知道是哪几条 ID 写错了（少写一位、多了空格都会失败）
                Long r = redis.opsForStream().acknowledge(key, g, id.trim());
                if (r != null && r.longValue() > 0L) {
                    acked++;
                } else {
                    skipped.add(id.trim());
                }
            }
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("stream", key);
        out.put("group", g);
        out.put("acked", Long.valueOf(acked));
        // skipped 非空通常意味着：ID 从来不属于这个组，或者已经被 ack 过了
        out.put("skipped", skipped);
        out.put("pendingLeft", pendingTotal(key, g));
        return out;
    }

    /**
     * 查 PENDING（XPENDING key group - + 100）。
     *
     * <p>为什么固定取 100 条：XPENDING 的详细模式一次要回 4 个字段 × 条数，
     * 几千条未确认时这个响应会让页面直接卡死。学习场景看前 100 条足够看出规律。</p>
     *
     * <p>这里同时返回 summary（总条数、最小/最大 ID、每个消费者的欠账数），
     * 因为 summary 走的是 XPENDING 的聚合模式，只回一行，代价极低，
     * 适合放在每 3 秒轮询的 /mq/state 里（见 MqController#state）。</p>
     *
     * @param stream 逻辑 stream 名
     * @param group  消费组名
     */
    public Map<String, Object> pending(String stream, String group) {
        String key = props.key(stream);
        String g = (group == null || group.trim().isEmpty()) ? props.getGroup() : group.trim();

        List<Map<String, Object>> entries = new ArrayList<Map<String, Object>>();
        long total = 0L;
        Map<String, Long> perConsumer = new LinkedHashMap<String, Long>();
        String minId = null;
        String maxId = null;
        try {
            PendingMessagesSummary summary = redis.opsForStream().pending(key, g);
            if (summary != null) {
                total = summary.getTotalPendingMessages();
                minId = summary.minMessageId();
                maxId = summary.maxMessageId();
                Map<String, Long> raw = summary.getPendingMessagesPerConsumer();
                if (raw != null) {
                    perConsumer.putAll(raw);
                }
            }
        } catch (RuntimeException e) {
            // 组不存在时 XPENDING 会报 NOGROUP，页面在实验没开始时会调到这里
            entries.add(noteEntry("读 PENDING 汇总失败（通常是消费组还不存在）：" + e.getMessage()));
        }

        try {
            // Range.unbounded() 对应 XPENDING 的 "- +"
            PendingMessages messages = redis.opsForStream().pending(key, g,
                    org.springframework.data.domain.Range.<String>unbounded(), 100L);
            if (messages != null) {
                for (int i = 0; i < messages.size(); i++) {
                    PendingMessage pm = messages.get(i);
                    Map<String, Object> m = new LinkedHashMap<String, Object>();
                    m.put("id", pm.getIdAsString());
                    m.put("consumer", pm.getConsumerName());
                    // idleMs = 距上次投递过了多久，这个值超过阈值就说明消费者可能挂了
                    m.put("idleMs", Long.valueOf(pm.getElapsedTimeSinceLastDelivery() == null
                            ? 0L : pm.getElapsedTimeSinceLastDelivery().toMillis()));
                    // deliveryCount = 被投递过的次数，> 1 就说明「重试过」——
                    // 这是识别毒消息的关键信号
                    m.put("deliveryCount", Long.valueOf(pm.getTotalDeliveryCount()));
                    entries.add(m);
                }
            }
        } catch (RuntimeException e) {
            entries.add(noteEntry("读 PENDING 明细失败：" + e.getMessage()));
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("stream", key);
        out.put("group", g);
        out.put("total", Long.valueOf(total));
        out.put("minId", minId);
        out.put("maxId", maxId);
        out.put("perConsumer", perConsumer);
        out.put("entries", entries);
        return out;
    }

    /**
     * 只取「未确认条数」，给 /mq/state 轮询用。
     *
     * <p>单独抽一个方法而不是复用 pending()：state 每 3 秒被调一次，
     * 用详细模式会把 100 条 PENDING 明细白白查一遍再丢掉，
     * 纯浪费带宽和 Redis 的 CPU。</p>
     */
    public long pendingTotal(String stream, String group) {
        String key = props.key(stream);
        String g = (group == null || group.trim().isEmpty()) ? props.getGroup() : group.trim();
        try {
            PendingMessagesSummary summary = redis.opsForStream().pending(key, g);
            return summary == null ? 0L : summary.getTotalPendingMessages();
        } catch (RuntimeException e) {
            return 0L;
        }
    }

    /**
     * 判断异常里是不是 BUSYGROUP（消费组已存在）。
     *
     * <p>不能只 catch 特定异常类型：Redis 的错误信息被 Spring 包成了
     * RedisSystemException，原始文案埋在 message 里，只能看文本。</p>
     */
    private boolean isBusyGroup(Throwable e) {
        Throwable cur = e;
        int guard = 0;
        while (cur != null && guard++ < 8) {
            String msg = cur.getMessage();
            if (msg != null && msg.toUpperCase().contains("BUSYGROUP")) {
                return true;
            }
            cur = cur.getCause();
        }
        return false;
    }

    /** 造一条「说明性」的占位行，让页面能显示原因而不是一片空白 */
    private Map<String, Object> noteEntry(String note) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", "-");
        m.put("consumer", "-");
        m.put("idleMs", Long.valueOf(0L));
        m.put("deliveryCount", Long.valueOf(0L));
        m.put("note", note);
        return m;
    }
}
