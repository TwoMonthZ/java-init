package com.example.cloud.lab.ai.assistant;

import dev.langchain4j.service.MemoryId;
import dev.langchain4j.service.SystemMessage;
import dev.langchain4j.service.UserMessage;

/**
 * 助手门面：由 langchain4j 的 AiServices 在运行时实现这个接口，我们不写实现类。
 *
 * <p>能这么写的前提是 langchain4j 用动态代理接管了"拼消息、取记忆、调模型、
 * 执行工具、回填记忆"这一整套流程——这正是引入它的价值：
 * 自己手写这套编排，最容易被漏掉的是「工具返回结果要作为 ToolExecutionResultMessage
 * 放回消息列表再问一次模型」，漏了就变成模型一直重复发起同一个工具调用。</p>
 *
 * <p>参数上的 {@code @MemoryId} 决定用哪个会话记忆桶：这里用调用方传的 sessionId，
 * 所以同一个 sessionId 在多实例间共享上下文（记忆在 Redis 里）。</p>
 */
public interface AiAssistant {

    /**
     * 单轮对话。
     *
     * @param sessionId 会话标识，调用方自己保证同一用户/同一窗口用同一个值
     * @param question  用户问题
     * @return 模型回答正文
     */
    String chat(@MemoryId String sessionId, @UserMessage String question);

    /**
     * 带固定人设的单轮对话（system 提示词写死在注解里，便于对比不同人设的效果）。
     */
    @SystemMessage("你是投资系统的数据分析助手。只回答与单位、员工、任职相关的信息；"
            + "不知道就说不知道，不要编造单位和工号。")
    String askMasterData(@MemoryId String sessionId, @UserMessage String question);
}
