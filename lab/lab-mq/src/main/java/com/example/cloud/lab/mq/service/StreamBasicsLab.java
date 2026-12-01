package com.example.cloud.lab.mq.service;

import com.example.cloud.lab.mq.config.MqProperties;
import org.springframework.data.domain.Range;
import org.springframework.data.redis.connection.RedisZSetCommands;
import org.springframework.data.redis.connection.stream.MapRecord;
import org.springframework.data.redis.connection.stream.RecordId;
import org.springframework.data.redis.connection.stream.StreamInfo;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 实验 1：Stream 基础 —— XADD / XLEN / XRANGE。
 *
 * <pre>
 * 这个实验要证明的现象：
 *   1) Stream 里每条消息都有 Redis 生成的、单调递增的消息 ID（形如 1700000000000-0），
 *      它既是「时间戳-序号」，也是消费组做 PENDING 记账的唯一凭据；
 *   2) 因此 Stream 可以被「多个消费者按 ID 顺序」读，而且读完还能回看（XRANGE/XREVRANGE），
 *      这是 List 做不到的。
 *
 * Stream 和 List 的本质区别（面试高频，也是本实验存在的原因）：
 *   - List 只有 LPUSH/RPOP，元素没有身份。你 RPOP 之后，这条消息就没了；
 *     消费者在 RPOP 之后、业务处理完之前崩掉，消息就永久丢失（这叫「至多一次」）。
 *   - Stream 的每条消息有 ID，消费组读消息不删除消息，而是把「谁读走了、还没 ack」记在
 *     每个消费组各自维护的 PENDING（未确认）表里。进程崩了，消息还在 PENDING 里，
 *     别的消费者可以 XCLAIM 接手重试（这就是「至少一次」的来源）。
 *   - List 想做「多消费者不重复」得自己实现分布式锁 + 补偿；Stream 的消费组
 *     （XGROUP / XREADGROUP）就是 Redis 原生提供的这套机制。
 *
 * 一句话：List 是队列，Stream 是「队列 + 消息身份 + 消费进度 + 未确认台账」。
 *
 * 本机 Redis 是 5.0.14，有三处高版本写法不能直接用，代码里统一换成了等价写法：
 *   1) XADD ... NOMKSTREAM（6.2+）—— 用来「stream 不存在就不创建」。本机不支持，
 *      这里改成「直接 XADD 让它自己创建」。在学习场景里两者行为等价（我们本来就要建它），
 *      区别只在生产上：NOMKSTREAM 能防止「上游拼错 key 名」时凭空造出一堆垃圾 stream。
 *   2) XINFO STREAM FULL（6.0+）—— 本机只有基础版 XINFO STREAM，
 *      拿不到「每个消费者各自 pending 了哪些 ID」，所以消费组明细只能走 XPENDING（见实验 2）。
 *   3) XAUTOCLAIM（6.2+）—— 一条命令批量接管「空闲超时」的消息。
 *      本机只能用 XCLAIM 逐条抢（见实验 4），语义一样，只是要多写一层循环。
 *   另外 XGROUP CREATE 的 MKSTREAM 在 5.0 就有了，可以放心用。
 * </pre>
 */
@Service
public class StreamBasicsLab {

    /** 消息体里业务字段的名字，前端表格按这个名字取值 */
    private static final String FIELD_PAYLOAD = "payload";
    /** 消息体里写入时间戳，方便页面看出「这条是什么时候生产的」 */
    private static final String FIELD_TS = "ts";

    private final StringRedisTemplate redis;
    private final MqProperties props;

    public StreamBasicsLab(StringRedisTemplate redis, MqProperties props) {
        this.redis = redis;
        this.props = props;
    }

    /**
     * 生产 N 条消息（XADD）。
     *
     * <p>为什么不用 LPUSH：LPUSH 回来的只是「插入后 List 的长度」，
     * 你没法知道刚插进去的那条消息的标识。XADD 返回的是消息 ID，
     * 拿这个 ID 才能去做 PENDING 对账、才能去 XACK —— 这是后面所有实验的地基。</p>
     *
     * @param stream  逻辑 stream 名（不含前缀）
     * @param count   条数
     * @param payload 业务负载
     * @return stream 完整 key、ID 列表、当前长度
     */
    public Map<String, Object> produce(String stream, int count, String payload) {
        String key = props.key(stream);
        int n = count <= 0 ? 1 : count;
        // 一次生产最多 200 条：页面点一下就往 Redis 灌几万条，后面实验的 PENDING 表会大到看不清
        if (n > 200) {
            n = 200;
        }
        String body = (payload == null || payload.trim().isEmpty()) ? "hello-stream" : payload;

        List<String> ids = new ArrayList<String>();
        long now = System.currentTimeMillis();
        for (int i = 0; i < n; i++) {
            Map<String, String> content = new LinkedHashMap<String, String>();
            content.put(FIELD_PAYLOAD, body + "#" + (i + 1));
            content.put(FIELD_TS, String.valueOf(now + i));
            // 注意：这里刻意不指定 ID（不传 "*" 以外的东西）。
            // 让 Redis 自己生成 ID，才能保证同毫秒内多条消息的顺序号递增；
            // 如果自己用时间戳当 ID，同一毫秒的两条会撞 ID 直接报错。
            RecordId id = redis.opsForStream().add(key, content);
            ids.add(id == null ? "" : id.getValue());
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("stream", key);
        out.put("produced", Integer.valueOf(ids.size()));
        out.put("ids", ids);
        out.put("xlen", redis.opsForStream().size(key));
        return out;
    }

    /**
     * 取最近 N 条（XREVRANGE key + - COUNT n）。
     *
     * <p>为什么用 XREVRANGE 而不是 XRANGE：页面上想看的是「刚生产的」，
     * XRANGE 从最早开始取，积压多了就只能看到几条老消息，看不出刚才点的效果。
     * 注意 XREVRANGE 返回的是倒序，前端会按「新→旧」显示。</p>
     *
     * @param stream 逻辑 stream 名
     * @param limit  条数上限
     */
    public Map<String, Object> list(String stream, int limit) {
        String key = props.key(stream);
        int n = limit <= 0 ? 20 : limit;
        if (n > 200) {
            n = 200;
        }

        // Range.unbounded() 对应 XREVRANGE 的 "+ -"（从最大 ID 到最小 ID）；
        // 第三个参数是 COUNT 的 offset/count 封装，offset 只能是 0
        List<MapRecord<String, Object, Object>> records = redis.opsForStream()
                .reverseRange(key, Range.<String>unbounded(), RedisZSetCommands.Limit.limit().offset(0).count(n));

        List<Map<String, Object>> messages = new ArrayList<Map<String, Object>>();
        if (records != null) {
            for (MapRecord<String, Object, Object> record : records) {
                messages.add(toMessage(record, null));
            }
        }

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("stream", key);
        out.put("total", redis.opsForStream().size(key));
        out.put("messages", messages);
        return out;
    }

    /**
     * Stream 概况（XLEN + XINFO STREAM + XINFO GROUPS）。
     *
     * <p>这里把三样东西一次返回，是因为排查「消息到底进没进 Redis」时，
     * 这三个值要一起看才有意义：
     * length 说明有没有数据，firstId/lastId 说明数据的时间跨度，
     * groups 说明有没有消费组在消费（没建组的话，XREADGROUP 会用 BUSYGROUP 报错）。</p>
     *
     * @param stream 逻辑 stream 名
     */
    public Map<String, Object> info(String stream) {
        String key = props.key(stream);

        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("stream", key);

        Long len = redis.opsForStream().size(key);
        out.put("length", len == null ? Long.valueOf(0L) : len);

        // XINFO STREAM 在 stream 不存在时会直接报错（ERR no such key），
        // 这里必须兜住：页面在实验没做之前就会调这个接口，不能因为「还没有 key」就 500
        StreamInfo.XInfoStream info = null;
        try {
            info = redis.opsForStream().info(key);
        } catch (RuntimeException e) {
            out.put("exists", Boolean.FALSE);
            out.put("firstId", null);
            out.put("lastId", null);
            out.put("groups", new ArrayList<Map<String, Object>>());
            out.put("radixTreeKeys", Integer.valueOf(0));
            out.put("radixTreeNodes", Integer.valueOf(0));
            out.put("message", "stream 还不存在（先去实验 1 生产几条消息）：" + e.getMessage());
            return out;
        }

        out.put("exists", Boolean.TRUE);
        out.put("firstId", info.firstEntryId());
        out.put("lastId", info.lastEntryId());
        // lastGeneratedId 和 lastEntryId 在「消息被 XDEL 删光」之后会不一样：
        // lastGeneratedId 记得「曾经生成到哪个 ID」，lastEntryId 才是当前最后一条
        out.put("lastGeneratedId", info.lastGeneratedId());
        out.put("radixTreeKeys", info.radixTreeKeySize());
        out.put("radixTreeNodes", info.radixTreeNodesSize());
        out.put("groupCount", info.groupCount());

        // 消息体的第一/最后一条也带出来，页面能直接看到字段长什么样
        out.put("firstEntry", stringifyEntry(info.getFirstEntry()));
        out.put("lastEntry", stringifyEntry(info.getLastEntry()));

        List<Map<String, Object>> groups = new ArrayList<Map<String, Object>>();
        try {
            StreamInfo.XInfoGroups xinfoGroups = redis.opsForStream().groups(key);
            if (xinfoGroups != null) {
                for (int i = 0; i < xinfoGroups.size(); i++) {
                    StreamInfo.XInfoGroup g = xinfoGroups.get(i);
                    Map<String, Object> gm = new LinkedHashMap<String, Object>();
                    gm.put("name", g.groupName());
                    gm.put("consumers", g.consumerCount());
                    gm.put("pending", g.pendingCount());
                    gm.put("lastDeliveredId", g.lastDeliveredId());
                    groups.add(gm);
                }
            }
        } catch (RuntimeException e) {
            // 没有消费组时 XINFO GROUPS 的行为在不同版本上不一致（有的返回空数组，有的报错），
            // 统一降级成空列表，页面不用关心版本差异
            out.put("groupsError", e.getMessage());
        }
        out.put("groups", groups);
        return out;
    }

    /**
     * 删除本实验产生的 stream。
     *
     * <p>这里直接 del 整个 key，而不是逐条 XDEL：
     * 学习模块要的是「清干净」，逐条删在消息多的时候会发上百条命令。
     * 真正生产环境里如果要「只删数据保留消费组」，才需要 XDEL 或 XTRIM。</p>
     *
     * @return 是否真的删掉了一个 key
     */
    public boolean cleanup(String stream) {
        String key = props.key(stream);
        Boolean deleted = redis.delete(key);
        return deleted != null && deleted.booleanValue();
    }

    /**
     * RecordId → String 的安全转换。
     *
     * <p>不直接拼接 RecordId 对象，是因为它的 toString 在部分版本里带类名，
     * 前端拿去当 id 回传给 XACK 时会「ack 不掉」，这类问题极难从现象上看出来。</p>
     */
    private String idOf(RecordId id) {
        return id == null ? "" : id.getValue();
    }

    /**
     * 把一条 Stream 记录转成前端友好的结构。
     *
     * @param record   记录
     * @param consumer 读走它的消费者名（基础实验里没有消费者，传 null）
     */
    Map<String, Object> toMessage(MapRecord<String, Object, Object> record, String consumer) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("id", idOf(record.getId()));
        m.put("fields", stringifyEntry(record.getValue()));
        m.put("consumer", consumer);
        return m;
    }

    /**
     * 消息字段表统一转成 <String,String>。
     *
     * <p>为什么要转：MapRecord 的 key/value 是 Object，
     * Jackson 直接序列化会有类型不稳定的问题（同一个字段这次是 String 下次是 byte[]），
     * 页面拿到就变成 [object Object]。统一转成字符串最稳。</p>
     */
    private Map<String, String> stringifyEntry(Map<?, ?> raw) {
        Map<String, String> out = new LinkedHashMap<String, String>();
        if (raw == null) {
            return out;
        }
        for (Map.Entry<?, ?> e : raw.entrySet()) {
            out.put(String.valueOf(e.getKey()), e.getValue() == null ? "" : String.valueOf(e.getValue()));
        }
        return out;
    }
}
