package com.example.cloud.lab.ai.model;

import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.UserMessage;
import dev.langchain4j.model.chat.Capability;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.chat.request.ChatRequest;
import dev.langchain4j.model.chat.response.ChatResponse;
import dev.langchain4j.model.output.Response;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.List;
import java.util.Set;

/**
 * 「模型压根没调工具」的兜底：当它明明该查库却直接编了个结论时，逼它重试一次。
 *
 * <p>与 {@link ToolCallTextRecoveryModel} 是两件事：那个救的是「调用了，但把调用写成了文本」，
 * 这个救的是「连调用都没发起」。实测 qwen2.5:1.5b 两种退化都会出现，而且后者更危险 ——
 * 用户看到的是"单位 C2 不存在"这种**看起来很像正常回答**的假消息，比报错更难发现。</p>
 *
 * <p>判定条件刻意收得很窄，只在这种情况介入：</p>
 * <ol>
 *   <li>本次下发了工具清单，且模型返回的 {@link AiMessage} 没有任何工具请求；</li>
 *   <li>本轮（最后一条用户消息之后）还没有工具结果，说明不是"已经查完了在总结"；</li>
 *   <li>用户问题里出现了"实体指代信号"——纯字母数字编码（如 {@code C2}/{@code E10}）
 *       或"单位/部门/员工/工号/任职/多少/统计"这类业务词。</li>
 * </ol>
 *
 * <p><b>为什么不再要求回答里带"找不到"这类措辞</b>：最初的版本要求"模型承认查不到"才介入，
 * 想法是"自信的回答可能是它真从上下文里知道了"。实测被这个条件放过去一类更危险的退化 ——
 * 问"财务中心下面有哪些人？"，1.5B 模型没调工具，却**编出了三名不存在的员工**
 * （工号 100001 张三、100002 李四…），而库里当时只有赵六一人。这种假数据看着像正常回答，
 * 比"查不到"更难发现，对主数据系统是致命错误。所以现在只要"业务问题 + 本轮没调工具"就介入，
 * 代价是多一次推理（1.5B 本地模型约 1-4 秒），换的是不许编数据。</p>
 *
 * <p>同时满足才算"该查没查"。满足后追加一条更强的系统指令重试一次；重试仍不调工具，
 * 就放行重试结果（最多重试 1 次，绝不循环），并打 WARN 便于统计模型退化率。</p>
 *
 * <p>反例也是刻意保护的：闲聊（"你好"）不含业务词，不会被这条规则碰到。</p>
 */
public class ToolCallNudgeModel implements ChatLanguageModel {

    private static final Logger log = LoggerFactory.getLogger(ToolCallNudgeModel.class);

    private static final String NUDGE = "【系统校验】你刚才没有调用任何工具就直接回答了。"
            + "现在请务必先调用合适的工具（findOrg 查单位、findEmployee 查员工或某单位的人员、"
            + "summary 做统计），把工具返回的真实结果作为依据，再重新回答用户的问题。"
            + "只发起工具调用，不要输出任何文字解释。不要猜测，不要凭印象回答。";

    /**
     * 重试后仍然没调工具时给用户的回答。
     *
     * <p>不能把重试的文字回答放出去：实测 1.5B 模型会回一句
     * "对不起，我刚才没有调用工具。我需要先调用 findOrg 查看单位信息。" ——
     * 这句话把内部校验指令泄漏给了用户，而且它自己也承认没查库。
     * 也不能退回首次回答：那正可能是编造的数据（实测编出过三名不存在的员工）。</p>
     *
     * <p>所以给一句确定性的话：既不含幻觉数据，也不泄漏内部机制。
     * 主数据系统的原则是宁可说"查不到"，也不能给一个看着像真的假答案。</p>
     */
    private static final String FALLBACK = "抱歉，我暂时没能查到相关的主数据，请稍后重试或换一种问法。";

    /**
     * 重试的代价是一条额外的推理（本地 1.5B 约 1-4 秒，云端 1-3 秒）。
     * 但首次请求常常正赶上模型冷启动（实测 29 秒），再叠一次重试就会顶到
     * {@code integrated.ai.timeout-seconds} 上限，把整轮对话打成 InterruptedIOException。
     * 所以给整个重试动作设一个预算：首次已经用掉太多时间时直接放行，不做无谓的重试。
     */
    private static final long RETRY_BUDGET_MS = 30000L;

    private final ChatLanguageModel delegate;

    public ToolCallNudgeModel(ChatLanguageModel delegate) {
        this.delegate = delegate;
    }

    @Override
    public Response<AiMessage> generate(List<ChatMessage> messages) {
        return delegate.generate(messages);
    }

    @Override
    public Response<AiMessage> generate(List<ChatMessage> messages, List<ToolSpecification> specs) {
        long start = System.currentTimeMillis();
        Response<AiMessage> first = delegate.generate(messages, specs);
        try {
            if (!shouldNudge(messages, specs, first)) {
                return first;
            }
            long spent = System.currentTimeMillis() - start;
            if (spent > RETRY_BUDGET_MS) {
                // 首次已接近超时上限（典型场景：模型冷启动），再重试只会把整轮请求打成超时。
                // 但仍然不能把这次自由发挥的回答放出去 —— 它没查过库。
                log.warn("[AI-NUDGE] 首次调用已耗时 {}ms 超过重试预算，放弃重试并改用兜底回答。问题={}",
                        spent, lastUserText(messages));
                return fallback(first);
            }
            List<ChatMessage> retry = new java.util.ArrayList<ChatMessage>(messages);
            retry.add(UserMessage.from(NUDGE));
            log.info("[AI-NUDGE] 业务问题未调用工具，强制重试一次。类型={}，问题={}",
                    classify(first), lastUserText(messages));
            Response<AiMessage> second = delegate.generate(retry, specs);
            if (second != null && second.content() != null && second.content().hasToolExecutionRequests()) {
                log.info("[AI-NUDGE] 模型首次未调工具，已强制重试并成功发起工具调用。问题={}",
                        lastUserText(messages));
                return second;
            }
            // 两次都没调工具：不放行任何一次的自由文本。
            // 首次可能是编造的数据，重试可能是"我还没调工具"的内部独白泄漏。
            log.warn("[AI-NUDGE] 模型两次都未调工具，改用确定性兜底回答。首次类型={}，问题={}",
                    classify(first), lastUserText(messages));
            return fallback(second == null ? first : second);
        } catch (Exception e) {
            // 兜底层不许把对话打成 500；同样也不能放行没查过库的自由发挥
            log.warn("[AI-NUDGE] 重试失败，改用确定性兜底回答，原因={}，问题={}",
                    e.getMessage(), lastUserText(messages));
            return fallback(first);
        }
    }

    /**
     * 构造确定性兜底回答：保留原响应的 token 用量与结束原因（便于统计），
     * 但正文换成固定文案，绝不透出模型那段没查库的自由发挥。
     */
    private static Response<AiMessage> fallback(Response<AiMessage> origin) {
        if (origin == null) {
            return Response.from(AiMessage.from(FALLBACK));
        }
        return Response.from(AiMessage.from(FALLBACK), origin.tokenUsage(), origin.finishReason());
    }

    /** 仅用于日志分级：带"找不到"措辞的属于已知退化，编造型的更要当心，分开记便于排查。 */
    private static String classify(Response<AiMessage> resp) {
        return looksLikeDenial(resp.content() == null ? null : resp.content().text())
                ? "否认型（回答里带了找不到/无法）" : "编造型（回答看着像正常结论）";
    }

    @Override
    public Response<AiMessage> generate(List<ChatMessage> messages, ToolSpecification spec) {
        return generate(messages, spec == null
                ? null : java.util.Collections.singletonList(spec));
    }

    @Override
    public ChatResponse chat(ChatRequest chatRequest) {
        return delegate.chat(chatRequest);
    }

    @Override
    public Set<Capability> supportedCapabilities() {
        return delegate.supportedCapabilities();
    }

    /** 判定是否"该查没查"。包内可见，便于单测直接覆盖各种问法与回答。 */
    static boolean shouldNudge(List<ChatMessage> messages, List<ToolSpecification> specs,
                               Response<AiMessage> resp) {
        if (specs == null || specs.isEmpty() || resp == null || resp.content() == null) {
            return false;
        }
        if (resp.content().hasToolExecutionRequests()) {
            return false;
        }
        if (hasToolResultAfterLastUser(messages)) {
            return false;
        }
        String question = lastUserText(messages);
        if (question == null || !looksLikeDataQuestion(question)) {
            return false;
        }
        // 业务问题 + 本轮没调工具 = 让模型重新查一次。
        // 不再要求回答里带"找不到"：实测模型会直接编造员工名单，那种回答看着更像真的。
        return true;
    }

    /** 问题里是否出现了"要查数据"的信号：业务词，或形如 C2 / E10 的编码。 */
    static boolean looksLikeDataQuestion(String q) {
        if (q == null || q.trim().isEmpty()) {
            return false;
        }
        String s = q.replace("【系统校验】", "");
        if (s.contains("单位") || s.contains("部门") || s.contains("机构") || s.contains("组织")
                || s.contains("员工") || s.contains("工号") || s.contains("人员")
                || s.contains("哪些人") || s.contains("什么人") || s.contains("名单")
                || s.contains("姓名") || s.contains("名字")
                || s.contains("任职") || s.contains("在职") || s.contains("登录名")
                || s.contains("多少") || s.contains("几个") || s.contains("统计")) {
            return true;
        }
        // 纯字母数字编码：C2、E10、A1 这类是最强的"查一条具体记录"信号
        return s.matches(".*(?<![A-Za-z0-9])[A-Za-z]{1,4}\\d{1,6}(?![A-Za-z0-9]).*");
    }

    /** 回答里是否带了"我查不到 / 我无法"这类推脱措辞。 */
    static boolean looksLikeDenial(String answer) {
        if (answer == null) {
            return false;
        }
        return answer.contains("找不到") || answer.contains("没有找到") || answer.contains("未找到")
                || answer.contains("无法找到") || answer.contains("无法获取") || answer.contains("无法提供")
                || answer.contains("无法确定") || answer.contains("不知道")
                || answer.contains("不存在") || answer.contains("没有相关")
                || answer.contains("请提供") || answer.contains("请检查");
    }

    private static boolean hasToolResultAfterLastUser(List<ChatMessage> messages) {
        int lastUser = -1;
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof UserMessage) {
                lastUser = i;
                break;
            }
        }
        for (int i = messages.size() - 1; i > lastUser; i--) {
            if (messages.get(i) instanceof dev.langchain4j.data.message.ToolExecutionResultMessage) {
                return true;
            }
        }
        return false;
    }

    private static String lastUserText(List<ChatMessage> messages) {
        for (int i = messages.size() - 1; i >= 0; i--) {
            ChatMessage m = messages.get(i);
            if (m instanceof UserMessage) {
                UserMessage um = (UserMessage) m;
                if (um.hasSingleText()) {
                    // 0.35.0 的 singleText() 直接返回 String（不是 TextContent）
                    return um.singleText();
                }
                return String.valueOf(um.contents());
            }
        }
        return null;
    }
}
