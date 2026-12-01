package com.example.cloud.lab.ai.memory;

import com.alibaba.fastjson.JSONObject;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 锁住"工具消息存取不丢"这条规则。
 *
 * <p>它对应的不是普通 bug，而是一次真实事故：第一版把 ToolExecutionResultMessage 和
 * 带 toolExecutionRequests 的 AiMessage 当作"单轮中间态"过滤掉，结果 AiServices 的工具循环
 * 第二次调用模型时看不到工具结果，继续发起同一个工具调用，直到
 * {@code IllegalStateException: Something is wrong, exceeded 100 sequential tool executions}。
 * 现象是"一聊天就 500、但编译和启动都正常"，所以必须有测试守住。</p>
 */
class RedisChatMemoryStoreSerializationTest {

    @Test
    @DisplayName("四种消息经 JSON 往返后类型与内容不变")
    void roundTripKeepsAllMessageKinds() {
        List<ChatMessage> original = new ArrayList<ChatMessage>();
        original.add(SystemMessage.from("你是助手"));
        original.add(UserMessage.from("查一下单位 A2"));
        original.add(AiMessage.from(java.util.Collections.singletonList(ToolExecutionRequest.builder()
                .id("mock-1").name("findOrg").arguments("{\"codeOrName\":\"A2\"}").build())));
        original.add(ToolExecutionResultMessage.from("mock-1", "findOrg", "单位：财务部（编码 A2）"));
        original.add(AiMessage.from("财务部的编码是 A2。"));

        List<ChatMessage> restored = new ArrayList<ChatMessage>();
        for (ChatMessage m : original) {
            JSONObject json = RedisChatMemoryStore.toJson(m);
            assertTrue(json != null, "每种消息都必须能序列化，不能返回 null：" + m.type());
            ChatMessage back = RedisChatMemoryStore.toMessage(json);
            assertTrue(back != null, "序列化后的消息必须能还原回来：" + m.type());
            restored.add(back);
        }

        assertEquals(original.size(), restored.size());
        assertInstanceOf(SystemMessage.class, restored.get(0));
        assertInstanceOf(UserMessage.class, restored.get(1));

        AiMessage aiWithTool = (AiMessage) restored.get(2);
        assertTrue(aiWithTool.hasToolExecutionRequests(), "带工具请求的 AiMessage 还原后必须仍有 toolExecutionRequests");
        assertEquals("findOrg", aiWithTool.toolExecutionRequests().get(0).name());
        assertEquals("{\"codeOrName\":\"A2\"}", aiWithTool.toolExecutionRequests().get(0).arguments());

        ToolExecutionResultMessage tool = (ToolExecutionResultMessage) restored.get(3);
        assertEquals("mock-1", tool.id());
        assertEquals("findOrg", tool.toolName());
        assertEquals("单位：财务部（编码 A2）", tool.text());

        AiMessage plain = (AiMessage) restored.get(4);
        assertEquals("财务部的编码是 A2。", plain.text());
        assertTrue(!plain.hasToolExecutionRequests());
    }

    @Test
    @DisplayName("Redis key 按前缀 + memoryId 拼装，会话之间互不干扰")
    void keyIsPrefixedByMemoryId() {
        RedisChatMemoryStore store = new RedisChatMemoryStore(null, "integrated:ai:memory:", 1800L);
        assertEquals("integrated:ai:memory:s1", store.keyOf("s1"));
        assertEquals("integrated:ai:memory:42", store.keyOf(42));
    }

    @Test
    @DisplayName("无法识别的消息 JSON 返回 null 被跳过，不能让整个会话读不出来")
    void unknownTypeIsSkipped() {
        // 场景：以后 langchain4j 升级新增了消息类型，旧版本序列化出来的 JSON 里 type 不认识。
        // 这时必须跳过这一条，而不是抛异常把整个会话的记忆都读废。
        assertNull(RedisChatMemoryStore.toMessage(new JSONObject()));
        JSONObject unknown = new JSONObject();
        unknown.put("type", "audio");
        unknown.put("text", "x");
        assertNull(RedisChatMemoryStore.toMessage(unknown));
    }
}
