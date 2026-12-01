package com.example.cloud.lab.ai.model;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.SystemMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 守护「该查没查」这条兜底规则。
 *
 * <p>这些用例锁住的是**边界**：什么时候必须介入（否则用户会看到"单位不存在"这种假答案），
 * 以及什么时候绝对不能介入（闲聊、已经查完在总结）。改判定条件时先看这里。</p>
 */
public class ToolCallNudgeModelTest {

    private static final List<ToolSpecification> TOOLS = Arrays.asList(
            ToolSpecification.builder().name("findOrg").description("查单位").build(),
            ToolSpecification.builder().name("findEmployee").description("查员工").build(),
            ToolSpecification.builder().name("summary").description("统计").build());

    private static ToolExecutionRequest toolRequest(String name) {
        return ToolExecutionRequest.builder()
                .id("t-" + name)
                .name(name)
                .arguments("{}")
                .build();
    }

    private static Response<AiMessage> textResponse(String text) {
        return Response.from(AiMessage.from(text));
    }

    private static Response<AiMessage> toolResponse(String toolName) {
        return Response.from(AiMessage.from(Collections.singletonList(toolRequest(toolName))));
    }

    private static List<ChatMessage> ask(String question) {
        return new ArrayList<ChatMessage>(Collections.singletonList(UserMessage.from(question)));
    }

    // ---------- shouldNudge 的四道门 ----------

    @Test
    public void 没有下发工具时不介入() {
        List<ChatMessage> messages = ask("单位 C2 是什么部门？");
        assertFalse(ToolCallNudgeModel.shouldNudge(messages, Collections.<ToolSpecification>emptyList(),
                textResponse("对不起，我没有找到与单位 C2 相关的信息。")));
        assertFalse(ToolCallNudgeModel.shouldNudge(messages, null,
                textResponse("对不起，我没有找到与单位 C2 相关的信息。")));
    }

    @Test
    public void 模型已经发起工具调用时不介入() {
        assertFalse(ToolCallNudgeModel.shouldNudge(ask("单位 C2 是什么部门？"), TOOLS, toolResponse("findOrg")));
    }

    /**
     * 第二轮模型调用发生在"工具已执行、结果已回填"之后，此时它不调工具是在总结，必须放行。
     * 漏掉这条判定就会和 AiServices 的工具循环打架，变成反复重试。
     */
    @Test
    public void 本轮已有工具结果时不介入() {
        List<ChatMessage> messages = Arrays.<ChatMessage>asList(
                SystemMessage.from("你是助手"),
                UserMessage.from("单位 C2 是什么部门？"),
                AiMessage.from(Collections.singletonList(toolRequest("findOrg"))),
                ToolExecutionResultMessage.from("t-findOrg", "findOrg", "没有找到单位 C2"));

        assertFalse(ToolCallNudgeModel.shouldNudge(messages, TOOLS,
                textResponse("对不起，我没有找到与单位 C2 相关的信息。")));
    }

    @Test
    public void 闲聊不介入() {
        assertFalse(ToolCallNudgeModel.shouldNudge(ask("你好"), TOOLS,
                textResponse("你好！有什么可以帮助你的吗？")));
    }

    @Test
    public void 数据问题加否认措辞时介入() {
        assertTrue(ToolCallNudgeModel.shouldNudge(ask("财务中心下面有哪些人？"), TOOLS,
                textResponse("对不起，我没有找到与财务中心相关的单位信息。")));
    }

    /**
     * 模型没调工具却编出"主数据里有 1 个员工"这种看着正常的结论，也必须介入。
     *
     * <p>这条用例来自一次真实事故：问「财务中心下面有哪些人？」，1.5B 模型没查库，
     * 直接列出了三名不存在的员工（工号 100001 张三 / 100002 李四 …），而库里只有赵六一人。
     * 最初的实现要求"回答里带找不到/无法"才介入，结果这种编造型回答被放过去了 ——
     * 对主数据系统来说，假数据比"查不到"危险得多。</p>
     */
    @Test
    public void 编造数据的自信回答也必须介入() {
        assertTrue(ToolCallNudgeModel.shouldNudge(ask("财务中心下面有哪些人？"), TOOLS,
                textResponse("财务中心有以下员工：工号 100001 张三，工号 100002 李四。")));
        assertTrue(ToolCallNudgeModel.shouldNudge(ask("主数据里有多少个员工？"), TOOLS,
                textResponse("主数据里有 1 个员工。")));
    }

    // ---------- 问题信号识别 ----------

    @Test
    public void 识别数据类问题() {
        assertTrue(ToolCallNudgeModel.looksLikeDataQuestion("财务中心下面有哪些人？"));
        assertTrue(ToolCallNudgeModel.looksLikeDataQuestion("主数据里有多少个单位和员工？"));
        assertTrue(ToolCallNudgeModel.looksLikeDataQuestion("查询员工 E10"));
        assertTrue(ToolCallNudgeModel.looksLikeDataQuestion("单位 C2 是什么部门？"));
        assertTrue(ToolCallNudgeModel.looksLikeDataQuestion("A1 的上级是谁"));
        assertTrue(ToolCallNudgeModel.looksLikeDataQuestion("统计一下任职记录"));

        assertFalse(ToolCallNudgeModel.looksLikeDataQuestion("你好"));
        assertFalse(ToolCallNudgeModel.looksLikeDataQuestion("谢谢"));
        assertFalse(ToolCallNudgeModel.looksLikeDataQuestion(""));

        // 排除 nudge 消息自身，避免把重试消息误判成新问题
        assertFalse(ToolCallNudgeModel.looksLikeDataQuestion("【系统校验】随便说点什么"));
    }

    @Test
    public void 识别否认措辞() {
        assertTrue(ToolCallNudgeModel.looksLikeDenial("对不起，我没有找到与财务中心相关的单位信息。"));
        assertTrue(ToolCallNudgeModel.looksLikeDenial("无法获取到单位 C2 的详细信息"));
        assertTrue(ToolCallNudgeModel.looksLikeDenial("该单位不存在"));
        assertTrue(ToolCallNudgeModel.looksLikeDenial("我不知道"));

        assertFalse(ToolCallNudgeModel.looksLikeDenial("主数据里有 1 个员工。"));
        assertFalse(ToolCallNudgeModel.looksLikeDenial("你好！有什么可以帮助你的吗？"));
        assertFalse(ToolCallNudgeModel.looksLikeDenial(null));
    }

    // ---------- 重试行为 ----------

    /** 第一次不调工具 → 追加校验消息重试一次 → 第二次调了工具就用第二次的结果。 */
    @Test
    public void 首次未调工具时重试一次并采用重试结果() {
        CountingModel delegate = new CountingModel(
                textResponse("对不起，我没有找到与单位 C2 相关的信息。"),
                toolResponse("findOrg"));
        ToolCallNudgeModel model = new ToolCallNudgeModel(delegate);

        Response<AiMessage> resp = model.generate(ask("单位 C2 是什么部门？"), TOOLS);

        assertEquals(2, delegate.calls);
        assertNotNull(resp.content());
        assertTrue(resp.content().hasToolExecutionRequests());
        assertEquals("findOrg", resp.content().toolExecutionRequests().get(0).name());
        // 重试时必须把校验指令追加进消息列表，否则模型收到的是同一份输入
        assertEquals(2, delegate.lastMessages.size());
        assertTrue(delegate.lastMessages.get(1) instanceof UserMessage);
        assertTrue(((UserMessage) delegate.lastMessages.get(1)).singleText().contains("【系统校验】"));
    }

    /**
     * 两次都不调工具 → 不循环，也绝不把任何一次的自由文本放给用户。
     *
     * <p>首次可能是编造的数据（实测编出三名不存在的员工），重试可能是模型的自言自语
     * "对不起，我刚才没有调用工具。我需要先调用 findOrg 查看单位信息。" ——
     * 后者把内部校验指令泄漏给了用户。两害都不可取，所以统一换成确定性文案。</p>
     */
    @Test
    public void 两次都不调工具时改用确定性兜底回答() {
        CountingModel delegate = new CountingModel(
                textResponse("财务中心有以下员工：工号 100001 张三，工号 100002 李四。"),
                textResponse("对不起，我刚才没有调用工具。我需要先调用 findOrg 查看单位信息。"));
        ToolCallNudgeModel model = new ToolCallNudgeModel(delegate);

        Response<AiMessage> resp = model.generate(ask("财务中心下面有哪些人？"), TOOLS);

        assertEquals(2, delegate.calls);
        assertFalse(resp.content().hasToolExecutionRequests());
        assertEquals("抱歉，我暂时没能查到相关的主数据，请稍后重试或换一种问法。", resp.content().text());
        // 必须确保既没漏出幻觉数据，也没漏出内部指令
        assertFalse(resp.content().text().contains("100001"));
        assertFalse(resp.content().text().contains("系统校验"));
        assertFalse(resp.content().text().contains("findOrg"));
    }

    /** 不该介入时只调用一次，不能白烧一次模型。 */
    @Test
    public void 不需要介入时只调用一次() {
        CountingModel delegate = new CountingModel(toolResponse("findOrg"));
        ToolCallNudgeModel model = new ToolCallNudgeModel(delegate);

        model.generate(ask("单位 C2 是什么部门？"), TOOLS);

        assertEquals(1, delegate.calls);
    }

    /** 重试抛异常时也不能放行没查过库的首次回答，同样换成确定性文案。 */
    @Test
    public void 重试异常时改用确定性兜底回答() {
        ThrowingOnRetryModel delegate = new ThrowingOnRetryModel(
                textResponse("对不起，我没有找到与单位 C2 相关的信息。"));
        ToolCallNudgeModel model = new ToolCallNudgeModel(delegate);

        Response<AiMessage> resp = model.generate(ask("单位 C2 是什么部门？"), TOOLS);

        assertEquals("抱歉，我暂时没能查到相关的主数据，请稍后重试或换一种问法。", resp.content().text());
        assertEquals(2, delegate.calls);
    }

    /** 只传单个 ToolSpecification 的重载也要走同一套兜底逻辑。 */
    @Test
    public void 单工具重载同样生效() {
        CountingModel delegate = new CountingModel(
                textResponse("对不起，我没有找到与单位 C2 相关的信息。"),
                toolResponse("findOrg"));
        ToolCallNudgeModel model = new ToolCallNudgeModel(delegate);

        model.generate(ask("单位 C2 是什么部门？"), TOOLS.get(0));

        assertEquals(2, delegate.calls);
    }

    /** 按调用顺序返回预置结果，并记录入参，便于断言"重试确实带了新消息"。 */
    private static class CountingModel implements ChatLanguageModel {
        final List<Response<AiMessage>> queue;
        int calls;
        List<ChatMessage> lastMessages;

        @SafeVarargs
        CountingModel(Response<AiMessage>... responses) {
            this.queue = Arrays.asList(responses);
        }

        @Override
        public Response<AiMessage> generate(List<ChatMessage> messages) {
            calls++;
            lastMessages = messages;
            return queue.get(Math.min(calls - 1, queue.size() - 1));
        }

        @Override
        public Response<AiMessage> generate(List<ChatMessage> messages, List<ToolSpecification> specs) {
            calls++;
            lastMessages = messages;
            return queue.get(Math.min(calls - 1, queue.size() - 1));
        }
    }

    /** 第一次正常返回，第二次抛异常，用来验证兜底层"绝不 500"的承诺。 */
    private static class ThrowingOnRetryModel implements ChatLanguageModel {
        private final Response<AiMessage> first;
        int calls;

        ThrowingOnRetryModel(Response<AiMessage> first) {
            this.first = first;
        }

        @Override
        public Response<AiMessage> generate(List<ChatMessage> messages) {
            calls++;
            return first;
        }

        @Override
        public Response<AiMessage> generate(List<ChatMessage> messages, List<ToolSpecification> specs) {
            calls++;
            if (calls == 1) {
                return first;
            }
            throw new IllegalStateException("boom");
        }
    }
}
