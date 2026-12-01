package com.example.cloud.lab.ai.model;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 锁住 mock 模型的两条编排规则。
 *
 * <p>这两条都不是"假模型的细节"，而是 AiServices 工具循环的通用约束，
 * 真实模型同样要满足，只是它由服务端保证、不写在我们的代码里：
 * <ol>
 *   <li><b>必须重写带工具的重载</b>：父接口默认抛 UnsupportedOperationException，
 *       不重写就"编译通过、启动正常、一聊天就 500"；</li>
 *   <li><b>工具结果必须只认本轮</b>：会话记忆里留着上一轮的工具结果，
 *       如果全列表找就会把旧结果当本轮答案，第二个问题回上一轮的答（实测踩过）。</li>
 * </ol>
 */
class MockChatModelTest {

    private static final List<ToolSpecification> TOOLS = Arrays.asList(
            ToolSpecification.builder().name("findOrg").description("查单位").build(),
            ToolSpecification.builder().name("findEmployee").description("查员工").build(),
            ToolSpecification.builder().name("summary").description("统计").build());

    @Test
    @DisplayName("带工具重载：识别出意图时返回工具调用请求，且工具名在可用清单内")
    void emitsToolExecutionRequest() {
        MockChatModel model = new MockChatModel("mock");
        List<ChatMessage> messages = new ArrayList<ChatMessage>();
        messages.add(UserMessage.from("查一下单位 A2"));

        Response<AiMessage> resp = model.generate(messages, TOOLS);
        AiMessage ai = resp.content();

        assertTrue(ai.hasToolExecutionRequests(), "问到单位时必须发起工具调用");
        ToolExecutionRequest req = ai.toolExecutionRequests().get(0);
        assertEquals("findOrg", req.name());
        assertTrue(req.arguments().contains("A2"), "参数里必须带上用户问的编码，实际=" + req.arguments());
        assertTrue(req.id() != null && !req.id().isEmpty(), "工具调用必须有 id，否则结果回填时对不上号");
    }

    @Test
    @DisplayName("本轮的工具结果回来后收尾作答，不再重复发起调用")
    void finishesWhenToolResultArrives() {
        MockChatModel model = new MockChatModel("mock");
        List<ChatMessage> messages = new ArrayList<ChatMessage>();
        messages.add(UserMessage.from("查一下单位 A2"));
        messages.add(AiMessage.from(java.util.Collections.singletonList(ToolExecutionRequest.builder()
                .id("mock-1").name("findOrg").arguments("{\"codeOrName\":\"A2\"}").build())));
        messages.add(ToolExecutionResultMessage.from("mock-1", "findOrg", "单位：财务部（编码 A2）"));

        AiMessage ai = model.generate(messages, TOOLS).content();
        assertFalse(ai.hasToolExecutionRequests(), "工具结果已经回来了，这一轮必须收尾，不能再发起调用");
        assertTrue(ai.text().contains("财务部"), "答案里要带上工具返回的内容，实际=" + ai.text());
    }

    @Test
    @DisplayName("上一轮的工具结果不能被当成这一轮的答案")
    void ignoresToolResultFromPreviousTurn() {
        MockChatModel model = new MockChatModel("mock");
        List<ChatMessage> messages = new ArrayList<ChatMessage>();
        // 第一轮：查单位 A2，结果回来了
        messages.add(UserMessage.from("查一下单位 A2"));
        messages.add(AiMessage.from(java.util.Collections.singletonList(ToolExecutionRequest.builder()
                .id("mock-1").name("findOrg").arguments("{\"codeOrName\":\"A2\"}").build())));
        messages.add(ToolExecutionResultMessage.from("mock-1", "findOrg", "单位：财务部（编码 A2）"));
        messages.add(AiMessage.from("财务部的编码是 A2。"));
        // 第二轮：新问题，问统计
        messages.add(UserMessage.from("主数据里有多少个单位和员工"));

        AiMessage ai = model.generate(messages, TOOLS).content();
        assertTrue(ai.hasToolExecutionRequests(), "新问题必须重新发起工具调用，不能复用上一轮的结果");
        assertEquals("summary", ai.toolExecutionRequests().get(0).name());
    }

    @Test
    @DisplayName("意图优先级：问人时不能被问题里的「单位」二字带偏去查组织")
    void intentPriorityEmployeeBeforeOrg() {
        MockChatModel model = new MockChatModel("mock");

        assertEquals("findEmployee", firstTool(model, "员工 P1 在哪个单位"));
        assertEquals("findEmployee", firstTool(model, "财务部下面有哪些人"));
        assertEquals("findOrg", firstTool(model, "查一下单位 A2"));
        assertEquals("summary", firstTool(model, "主数据里有多少个单位和员工"));
    }

    @Test
    @DisplayName("没有匹配意图时不发起工具调用，直接作答")
    void noToolWhenIntentUnclear() {
        MockChatModel model = new MockChatModel("mock");
        List<ChatMessage> messages = new ArrayList<ChatMessage>();
        messages.add(UserMessage.from("你好"));

        AiMessage ai = model.generate(messages, TOOLS).content();
        assertFalse(ai.hasToolExecutionRequests());
        assertTrue(ai.text().contains("你好"));
    }

    private static String firstTool(MockChatModel model, String question) {
        List<ChatMessage> messages = new ArrayList<ChatMessage>();
        messages.add(UserMessage.from(question));
        AiMessage ai = model.generate(messages, TOOLS).content();
        assertTrue(ai.hasToolExecutionRequests(), "问题「" + question + "」应当触发工具调用");
        return ai.toolExecutionRequests().get(0).name();
    }
}
