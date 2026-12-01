package com.example.cloud.lab.ai.model;

import com.alibaba.fastjson.JSON;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.output.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 进程内的假模型：不联网、不需要 API Key、响应稳定可断言。
 *
 * <p>存在意义不是"玩具"：大模型服务的三类问题（提示词拼装、会话记忆读写、工具调用编排）
 * 和模型本身是解耦的，它们必须能在 CI 里被稳定验证。真实模型的输出是概率性的，
 * 拿它做回归等于把随机数当基准。所以这里提供确定性实现，真实模型只用于人工体验与调参。</p>
 *
 * <p>它实现了工具调用的完整往返，这一点比"回显"重要得多：
 * <ol>
 *   <li>看到"单位/员工/统计"等意图时，返回一个带 {@link ToolExecutionRequest} 的 AiMessage；</li>
 *   <li>框架据此执行 {@code MasterDataTools}，把结果作为 ToolExecutionResultMessage 塞回消息列表；</li>
 *   <li>第二次进来时检测到工具结果，把它改写成自然语言答案。</li>
 * </ol>
 * 这正是真实模型走的同一条代码路径——所以用 mock 也能证明"工具链是通的"，
 * 而不需要等模型下载完、或烧云端 token。</p>
 */
public class MockChatModel implements ChatLanguageModel {

    private static final Logger log = LoggerFactory.getLogger(MockChatModel.class);

    private final String modelName;
    private final AtomicInteger round = new AtomicInteger();

    public MockChatModel(String modelName) {
        this.modelName = modelName;
        log.warn("[AI] 当前使用 mock 模型（provider=mock）：不联网、不调用真实大模型。"
                + "切到真实模型请把 integrated.ai.provider 改成 local 或 cloud。");
    }

    /**
     * 不带工具的重载：普通回显。
     */
    @Override
    public Response<AiMessage> generate(List<ChatMessage> messages) {
        int history = messages == null ? 0 : messages.size();
        String lastUser = lastUserText(messages);
        return Response.from(AiMessage.from(
                "[mock:" + modelName + "] 收到「" + lastUser + "」；上下文消息数=" + history
                        + "；第 " + round.incrementAndGet() + " 次调用。"));
    }

    /**
     * 带工具的重载：这是 AiServices 发现"这个模型能用工具"的唯一途径。
     *
     * <p>父接口的默认实现是直接抛 UnsupportedOperationException("Tools are currently not supported
     * by this model")，所以自定义模型只要不重写它，一旦 AiServices 里配了 tools 就会在第一次对话时炸掉。
     * 这个坑很容易踩：编译通过、启动正常，只有真正聊天时才失败。</p>
     */
    @Override
    public Response<AiMessage> generate(List<ChatMessage> messages, List<ToolSpecification> toolSpecifications) {
        if (log.isDebugEnabled()) {
            StringBuilder sb = new StringBuilder();
            if (messages != null) {
                for (ChatMessage m : messages) {
                    sb.append(m.type()).append(' ');
                }
            }
            log.debug("[AI-MOCK] 第2参重载入参: tools={} msgs=[{}]", 
                    toolSpecifications == null ? 0 : toolSpecifications.size(), sb.toString().trim());
        }
        // 先把本轮的工具结果捞出来：有的话说明这一轮该收尾了。
        // 只在「最后一条用户提问之后」找，不能全列表找——会话记忆里留着上一轮的工具结果，
        // 全列表找会把旧结果当成本轮的答案，于是第二个问题也回上一轮的答案（实测踩过）。
        // 真实模型能从完整对话里分辨历史，mock 必须靠这个边界条件才等价。
        int lastUserIdx = lastUserIndex(messages);
        ToolExecutionResultMessage toolResult = toolResultAfter(messages, lastUserIdx);
        if (toolResult != null) {
            return Response.from(AiMessage.from(
                    "[mock:" + modelName + "] 已调用工具 " + toolResult.toolName()
                            + "，结果是：" + toolResult.text()));
        }

        String lastUser = lastUserText(messages);
        String toolName = pickTool(lastUser);
        if (toolName == null || toolSpecifications == null || toolSpecifications.isEmpty()) {
            return Response.from(AiMessage.from(
                    "[mock:" + modelName + "] 收到「" + lastUser + "」；没有匹配到可用工具，直接作答。"));
        }
        // 工具名必须真的在本次可用清单里，否则框架会报「未找到工具执行器」
        String available = availableToolName(toolName, toolSpecifications);
        if (available == null) {
            return Response.from(AiMessage.from(
                    "[mock:" + modelName + "] 收到「" + lastUser + "」；本次没有匹配到可用工具，直接作答。"));
        }
        toolName = available;

        // 从问题里抠出查询参数：mock 用最朴素的方式（最后一个空格后的词 / 整个问题），
        // 目的是让「工具真的被调用了、参数真的传进去了」这件事可观测。
        String arg = extractArg(lastUser, toolName);
        ToolExecutionRequest request = ToolExecutionRequest.builder()
                .id("mock-" + UUID.randomUUID().toString().substring(0, 8))
                .name(toolName)
                .arguments(JSON.toJSONString(singleArg(toolName, arg)))
                .build();

        List<ToolExecutionRequest> requests = new ArrayList<ToolExecutionRequest>();
        requests.add(request);
        return Response.from(AiMessage.from(requests));
    }

    /** 供测试断言用的调用计数。 */
    public int rounds() {
        return round.get();
    }

    // ---------- 内部：意图识别与参数抠取 ----------

    private static String pickTool(String question) {
        String q = question == null ? "" : question;
        // 顺序即优先级，按「问法由具体到宽泛」排：
        // 1) 统计类问法最明确（"有多少个单位和员工"同时含"单位"和"员工"，只能是 summary）
        if (q.contains("多少") || q.contains("统计") || q.contains("几个")) {
            return "summary";
        }
        // 2) 问到人就查人。必须早于"单位"判断：典型问法「员工 P1 在哪个单位」两个词都含，
        //    但用户想查的是这个人，不是那个单位。实测踩过这个歧义。
        //    「财务部下面有哪些人」同理：主语是部门，但问的是人。
        if (q.contains("员工") || q.contains("工号") || q.contains("在职") || q.contains("人员")
                || q.contains("哪些人") || q.contains("有什么人") || q.contains("名单")) {
            return "findEmployee";
        }
        // 3) 剩下的提到组织才查组织
        if (q.contains("单位") || q.contains("部门") || q.contains("机构") || q.contains("组织")) {
            return "findOrg";
        }
        return null;
    }

    private static String extractArg(String question, String toolName) {
        if (!"findOrg".equals(toolName) && !"findEmployee".equals(toolName)) {
            return "";
        }
        // 形如「查一下单位 A2」「员工 P1 在哪个单位」——取第一个像编码的 token（含数字/下划线且长度>=2）
        if (question != null) {
            String[] parts = question.replaceAll("[，。？?、,.!！:：]", " ").trim().split("\\s+");
            for (String p : parts) {
                if (p.length() >= 2 && (p.matches(".*\\d.*") || p.matches("[A-Za-z_]+"))) {
                    return p;
                }
            }
        }
        return question == null ? "" : question.trim();
    }

    private static java.util.Map<String, Object> singleArg(String toolName, String value) {
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<String, Object>();
        if (!"summary".equals(toolName)) {
            m.put("codeOrName", value);
        }
        return m;
    }

    private static String lastUserText(List<ChatMessage> messages) {
        if (messages == null) {
            return "";
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            ChatMessage m = messages.get(i);
            if (m instanceof UserMessage) {
                UserMessage u = (UserMessage) m;
                return u.hasSingleText() ? u.singleText() : u.toString();
            }
        }
        return "";
    }

    /** 最后一条用户提问的下标；没有提问返回 -1。 */
    private static int lastUserIndex(List<ChatMessage> messages) {
        if (messages == null) {
            return -1;
        }
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof UserMessage) {
                return i;
            }
        }
        return -1;
    }

    /** 只取「最后一条用户提问之后」的工具结果，这样历史轮次的工具结果不会被误当本轮答案。 */
    private static ToolExecutionResultMessage toolResultAfter(List<ChatMessage> messages, int fromExclusive) {
        if (messages == null || messages.isEmpty()) {
            return null;
        }
        for (int i = messages.size() - 1; i > fromExclusive; i--) {
            ChatMessage m = messages.get(i);
            if (m instanceof ToolExecutionResultMessage) {
                return (ToolExecutionResultMessage) m;
            }
        }
        return null;
    }

    /** 在本次下发的工具清单里找同名工具，找不到返回 null。 */
    private static String availableToolName(String wanted, List<ToolSpecification> specs) {
        if (wanted == null || specs == null) {
            return null;
        }
        for (ToolSpecification s : specs) {
            if (s != null && wanted.equals(s.name())) {
                return s.name();
            }
        }
        return null;
    }
}
