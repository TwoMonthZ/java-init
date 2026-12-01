package com.example.cloud.lab.ai.model;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import dev.langchain4j.data.message.AiMessage;
import dev.langchain4j.data.message.ChatMessage;
import dev.langchain4j.data.message.ToolExecutionResultMessage;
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
import java.util.UUID;

/**
 * 小参数模型的「工具调用写成文本」兜底。
 *
 * <p>为什么需要它：工具调用协议要求模型把调用意图放进 {@code tool_calls} 字段，
 * 但 1.5B 这类小模型有很高概率把这个意图**当成普通回答的文字**输出，于是前端收到的是</p>
 *
 * <pre>{"name": "findOrg", "arguments": {"codeOrName": "A2"}}</pre>
 *
 * <p>而不是「财务部」。这种失败很阴险：HTTP 200、没有异常日志、模型「看起来」答了，
 * 但工具根本没执行，用户拿到一段 JSON。换大模型（qwen-plus / DeepSeek）能显著降低概率，
 * 但不可能消除，所以这一层是模型无关的保险。</p>
 *
 * <p>做法是装饰器模式，在模型返回之后、AiServices 消费之前改写：如果本轮还没有任何工具结果
 * （说明模型是在"第一次问"就退化），且回答内容能解析成一个**本次真实下发过的**工具名 + 参数，
 * 就把它还原成 {@link AiMessage#from(ToolExecutionRequest)}，让 AiServices 正常走工具循环。</p>
 *
 * <p>三条自我约束，防止这个兜底自己变成 bug：</p>
 * <ol>
 *   <li>只还原**下发清单里真实存在**的工具名。凭空的 name 不还原，交给模型当文本处理。</li>
 *   <li>只在本轮还没有工具结果时还原。已经有结果还吐 JSON，说明是别的毛病，
 *       硬还原会和 AiServices 的循环叠成死循环（100 次上限）。</li>
 *   <li>解析失败一律原样放行。兜底层的错误只能让回答变差，绝不能让链路 500。</li>
 * </ol>
 */
public class ToolCallTextRecoveryModel implements ChatLanguageModel {

    private static final Logger log = LoggerFactory.getLogger(ToolCallTextRecoveryModel.class);

    private final ChatLanguageModel delegate;

    public ToolCallTextRecoveryModel(ChatLanguageModel delegate) {
        this.delegate = delegate;
    }

    @Override
    public Response<AiMessage> generate(List<ChatMessage> messages) {
        return recover(delegate.generate(messages), messages, null);
    }

    @Override
    public Response<AiMessage> generate(List<ChatMessage> messages, List<ToolSpecification> toolSpecifications) {
        return recover(delegate.generate(messages, toolSpecifications), messages, toolSpecifications);
    }

    @Override
    public Response<AiMessage> generate(List<ChatMessage> messages, ToolSpecification toolSpecification) {
        Response<AiMessage> original = delegate.generate(messages, toolSpecification);
        List<ToolSpecification> specs = toolSpecification == null
                ? null : java.util.Collections.singletonList(toolSpecification);
        return recover(original, messages, specs);
    }

    @Override
    public ChatResponse chat(ChatRequest chatRequest) {
        return delegate.chat(chatRequest);
    }

    @Override
    public Set<Capability> supportedCapabilities() {
        return delegate.supportedCapabilities();
    }

    private Response<AiMessage> recover(Response<AiMessage> original, List<ChatMessage> messages,
                                        List<ToolSpecification> specs) {
        try {
            if (original == null || specs == null || specs.isEmpty()) {
                return original;
            }
            AiMessage content = original.content();
            if (content == null || content.hasToolExecutionRequests()) {
                return original;
            }
            if (hasToolResultAfterLastUser(messages)) {
                // 本轮已经有工具结果了，模型仍在输出这段文字，属于另一种问题，不在这里救。
                return original;
            }
            ToolExecutionRequest request = parse(content.text(), specs);
            if (request == null) {
                return original;
            }
            log.info("[AI-GUARD] 模型把工具调用写成了文本，已还原为真实调用：name={} arguments={}",
                    request.name(), request.arguments());
            return Response.from(AiMessage.from(request), original.tokenUsage(),
                    original.finishReason(), original.metadata());
        } catch (Exception e) {
            // 兜底层绝不能把整轮对话打成 500
            log.warn("[AI-GUARD] 工具调用文本还原失败，按原回答放行，原因={}", e.getMessage());
            return original;
        }
    }

    /**
     * 从回答文本里抠出工具调用。允许前后有解释性文字和 markdown 代码围栏：
     * 小模型经常输出「好的，我来查一下：```json {...}```」这种混合内容。
     */
    static ToolExecutionRequest parse(String rawText, List<ToolSpecification> specs) {
        if (rawText == null || specs == null) {
            return null;
        }
        String text = rawText.trim();
        if (text.isEmpty()) {
            return null;
        }
        JSONObject obj = firstJsonObject(text);
        if (obj == null) {
            return null;
        }
        String name = obj.getString("name");
        if (name == null || name.trim().isEmpty()) {
            return null;
        }
        name = name.trim();
        if (!isKnownTool(name, specs)) {
            return null;
        }
        Object args = obj.get("arguments");
        String arguments;
        if (args == null) {
            arguments = "{}";
        } else if (args instanceof String) {
            String s = ((String) args).trim();
            arguments = s.isEmpty() ? "{}" : s;
        } else {
            arguments = JSON.toJSONString(args);
        }
        return ToolExecutionRequest.builder()
                .id("recovered-" + UUID.randomUUID().toString().substring(0, 8))
                .name(name)
                .arguments(arguments)
                .build();
    }

    private static boolean isKnownTool(String name, List<ToolSpecification> specs) {
        for (ToolSpecification spec : specs) {
            if (spec != null && name.equals(spec.name())) {
                return true;
            }
        }
        return false;
    }

    /** 取文本里第一个能解析成 JSON 对象的片段（从每个 '{' 起尝试配平括号）。 */
    private static JSONObject firstJsonObject(String text) {
        for (int start = text.indexOf('{'); start >= 0; start = text.indexOf('{', start + 1)) {
            int end = matchingBrace(text, start);
            if (end < 0) {
                continue;
            }
            try {
                JSONObject obj = JSON.parseObject(text.substring(start, end + 1));
                if (obj != null && obj.containsKey("name")) {
                    return obj;
                }
            } catch (Exception ignore) {
                // 不是合法 JSON，继续找下一个 '{'
            }
        }
        return null;
    }

    private static int matchingBrace(String text, int openIndex) {
        int depth = 0;
        boolean inString = false;
        boolean escaped = false;
        for (int i = openIndex; i < text.length(); i++) {
            char c = text.charAt(i);
            if (inString) {
                if (escaped) {
                    escaped = false;
                } else if (c == '\\') {
                    escaped = true;
                } else if (c == '"') {
                    inString = false;
                }
                continue;
            }
            if (c == '"') {
                inString = true;
            } else if (c == '{') {
                depth++;
            } else if (c == '}') {
                depth--;
                if (depth == 0) {
                    return i;
                }
            }
        }
        return -1;
    }

    /** 最后一轮用户提问之后是否已经有工具执行结果。 */
    private static boolean hasToolResultAfterLastUser(List<ChatMessage> messages) {
        if (messages == null || messages.isEmpty()) {
            return false;
        }
        int lastUser = -1;
        for (int i = messages.size() - 1; i >= 0; i--) {
            if (messages.get(i) instanceof UserMessage) {
                lastUser = i;
                break;
            }
        }
        for (int i = messages.size() - 1; i > lastUser; i--) {
            if (messages.get(i) instanceof ToolExecutionResultMessage) {
                return true;
            }
        }
        return false;
    }
}
