package com.example.cloud.lab.ai.memory;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.store.memory.chat.ChatMemoryStore;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.lang.Nullable;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;

/**
 * 会话记忆存 Redis：多实例共享同一份上下文。
 *
 * <p>为什么不用 langchain4j 自带的 {@code InMemoryChatMemoryStore}：
 * 它是每个 JVM 一份 Map，服务扩到 2 个实例后就变成"同一用户在 A 实例问过的话，
 * 轮到 B 实例就忘了"——用户看到的是助手忽然失忆，排查时又复现不了。
 * 网关按轮询把请求派到哪个实例是随机的，所以记忆必须外置。</p>
 *
 * <p><b>工具消息必须一起存，这是踩过的坑：</b>
 * AiServices 执行工具调用时的循环是「模型返回 toolExecutionRequests → 框架执行工具 →
 * 把 ToolExecutionResultMessage 写进 ChatMemory → 再次调用模型」。如果这里把 tool 消息
 * 过滤掉（曾经认为它们是"单轮中间态"），第二次调用时模型就永远看不到工具结果，
 * 于是它继续发起同一个工具调用，直到触发
 * {@code IllegalStateException: Something is wrong, exceeded 100 sequential tool executions}。
 * 而且 AiMessage 里的 toolExecutionRequests 也必须存——真实 OpenAI 协议要求
 * tool 结果消息前面必须有对应的 assistant tool_calls 消息，缺了会被服务端拒掉。</p>
 *
 * <p>存储格式是自己序列化的 JSON（只保留 type/text/工具三要素），不用
 * {@code ChatMessageSerializer}：后者输出带完整类名的 POJO 结构，跨版本升级时字段变动
 * 会直接反序列化失败；这里存的字段是会话场景真正需要的全部信息，跨版本稳定。</p>
 */
public class RedisChatMemoryStore implements ChatMemoryStore {

    private static final Logger log = LoggerFactory.getLogger(RedisChatMemoryStore.class);

    private final StringRedisTemplate redis;
    private final String keyPrefix;
    private final long ttlSeconds;

    public RedisChatMemoryStore(StringRedisTemplate redis, String keyPrefix, long ttlSeconds) {
        this.redis = redis;
        this.keyPrefix = keyPrefix;
        this.ttlSeconds = ttlSeconds;
    }

    @Override
    public List<ChatMessage> getMessages(Object memoryId) {
        String key = keyOf(memoryId);
        try {
            String json = redis.opsForValue().get(key);
            if (json == null || json.isEmpty()) {
                return new ArrayList<ChatMessage>();
            }
            JSONArray arr = JSON.parseArray(json);
            List<ChatMessage> out = new ArrayList<ChatMessage>(arr.size());
            for (int i = 0; i < arr.size(); i++) {
                JSONObject o = arr.getJSONObject(i);
                ChatMessage m = toMessage(o);
                if (m != null) {
                    out.add(m);
                }
            }
            return out;
        } catch (Exception e) {
            // Redis 抖动不能让对话直接 500：降级成"这轮没有历史"，比整轮失败对用户友好
            log.warn("[AI] 读取会话记忆失败，本轮按空历史处理。key={}，原因={}", key, e.getMessage());
            return new ArrayList<ChatMessage>();
        }
    }

    @Override
    public void updateMessages(Object memoryId, List<ChatMessage> messages) {
        String key = keyOf(memoryId);
        try {
            JSONArray arr = new JSONArray();
            if (messages != null) {
                for (ChatMessage m : messages) {
                    JSONObject o = toJson(m);
                    if (o != null) {
                        arr.add(o);
                    }
                }
            }
            redis.opsForValue().set(key, arr.toJSONString(), ttlSeconds, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.warn("[AI] 写入会话记忆失败，本轮上下文不落库。key={}，原因={}", key, e.getMessage());
        }
    }

    @Override
    public void deleteMessages(Object memoryId) {
        try {
            redis.delete(keyOf(memoryId));
        } catch (Exception e) {
            log.warn("[AI] 删除会话记忆失败。原因={}", e.getMessage());
        }
    }

    /** 供管理接口用：当前会话在 Redis 里还剩多少秒过期（-2 表示不存在）。 */
    @Nullable
    public Long ttlOf(Object memoryId) {
        try {
            return redis.getExpire(keyOf(memoryId), TimeUnit.SECONDS);
        } catch (Exception e) {
            return null;
        }
    }

    public String keyOf(Object memoryId) {
        return keyPrefix + String.valueOf(memoryId);
    }

    // ---------- 序列化 ----------
    // 这两个方法开放为包内可见（而不是 private），唯一目的是让单元测试能直接验证
    // 「工具消息存取不丢」——这条规则一旦回归，表现是运行期 100 次工具调用死循环，
    // 排查成本极高，必须在编译期就能用测试锁住。

    static JSONObject toJson(ChatMessage m) {
        JSONObject o = new JSONObject();
        if (m instanceof UserMessage) {
            UserMessage u = (UserMessage) m;
            o.put("type", "user");
            o.put("text", u.hasSingleText() ? u.singleText() : u.toString());
            return o;
        }
        if (m instanceof AiMessage) {
            AiMessage ai = (AiMessage) m;
            o.put("type", "ai");
            o.put("text", ai.text());
            if (ai.hasToolExecutionRequests()) {
                JSONArray reqs = new JSONArray();
                for (ToolExecutionRequest r : ai.toolExecutionRequests()) {
                    JSONObject ro = new JSONObject();
                    ro.put("id", r.id());
                    ro.put("name", r.name());
                    ro.put("arguments", r.arguments());
                    reqs.add(ro);
                }
                o.put("toolRequests", reqs);
            }
            return o;
        }
        if (m instanceof ToolExecutionResultMessage) {
            ToolExecutionResultMessage t = (ToolExecutionResultMessage) m;
            o.put("type", "tool");
            o.put("id", t.id());
            o.put("toolName", t.toolName());
            o.put("text", t.text());
            return o;
        }
        if (m instanceof SystemMessage) {
            o.put("type", "system");
            o.put("text", ((SystemMessage) m).text());
            return o;
        }
        // 未知类型（未来的新消息类型）跳过，不要让整个会话读不出来
        return null;
    }

    static ChatMessage toMessage(JSONObject o) {
        String type = o.getString("type");
        String text = o.getString("text");
        if ("user".equals(type)) {
            // 空正文的 user 消息没有还原价值，宁可丢掉这一条，也不要抛异常把整个会话读废
            return isBlank(text) ? null : UserMessage.from(text);
        }
        if ("system".equals(type)) {
            return isBlank(text) ? null : SystemMessage.from(text);
        }
        if ("ai".equals(type)) {
            JSONArray reqs = o.getJSONArray("toolRequests");
            if (reqs == null || reqs.isEmpty()) {
                return isBlank(text) ? null : AiMessage.from(text);
            }
            List<ToolExecutionRequest> list = new ArrayList<ToolExecutionRequest>(reqs.size());
            for (int i = 0; i < reqs.size(); i++) {
                JSONObject ro = reqs.getJSONObject(i);
                list.add(ToolExecutionRequest.builder()
                        .id(ro.getString("id"))
                        .name(ro.getString("name"))
                        .arguments(ro.getString("arguments"))
                        .build());
            }
            // 模型只回工具调用、不回文字时 text 是 null（OpenAI 的 tool_calls 就是这个形态）。
            // 必须走 AiMessage.from(list) 这个重载：AiMessage.from(text, list) 会校验
            // "text cannot be null or blank" 直接抛 IllegalArgumentException，
            // 而 getMessages 把异常吞成"空历史"，表现就是用户下次来发现会话全丢了。
            return isBlank(text) ? AiMessage.from(list) : AiMessage.from(text, list);
        }
        if ("tool".equals(type)) {
            return ToolExecutionResultMessage.from(o.getString("id"), o.getString("toolName"),
                    text == null ? "" : text);
        }
        return null;
    }

    private static boolean isBlank(String s) {
        return s == null || s.trim().isEmpty();
    }

    /** 空实现，仅用于「Redis 不可用时退化」的极端场景，避免让 AiServices 拿到 null。 */
    public static ChatMemoryStore emptyStore() {
        return new ChatMemoryStore() {
            @Override
            public List<ChatMessage> getMessages(Object memoryId) {
                return Collections.emptyList();
            }

            @Override
            public void updateMessages(Object memoryId, List<ChatMessage> messages) {
                // no-op
            }

            @Override
            public void deleteMessages(Object memoryId) {
                // no-op
            }
        };
    }
}
