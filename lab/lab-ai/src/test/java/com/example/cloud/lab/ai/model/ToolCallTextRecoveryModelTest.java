package com.example.cloud.lab.ai.model;

import dev.langchain4j.agent.tool.ToolExecutionRequest;
import dev.langchain4j.agent.tool.ToolSpecification;
import org.junit.jupiter.api.Test;

import java.util.Arrays;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;

/**
 * 锁住「模型把工具调用写成文本」这条兜底规则。
 *
 * <p>为什么值得专门写测试：1.5B 这类小模型退化时，HTTP 是 200、日志没有任何异常，
 * 只是回答变成一段 JSON —— 靠人眼看日志发现不了，必须用测试盯住。真实环境里
 * 这个概率还不低（本次联调 qwen2.5:1.5b 在 temperature=0.3 时 4/5 次退化）。</p>
 */
class ToolCallTextRecoveryModelTest {

    private static ToolSpecification spec(String name) {
        return ToolSpecification.builder().name(name).description(name + " 的描述").build();
    }

    private static final List<ToolSpecification> TOOLS = Arrays.asList(
            spec("findOrg"), spec("findEmployee"), spec("summary"));

    @Test
    void 纯JSON回答应还原成工具调用() {
        ToolExecutionRequest req = ToolCallTextRecoveryModel.parse(
                "{\"name\": \"findOrg\", \"arguments\": {\"codeOrName\": \"A2\"}}", TOOLS);
        assertNotNull(req);
        assertEquals("findOrg", req.name());
        assertEquals("{\"codeOrName\":\"A2\"}", req.arguments());
        assertEquals(true, req.id().startsWith("recovered-"));
    }

    @Test
    void markdown围栏包裹的JSON也应还原() {
        String text = "好的，我来查一下：\n```json\n{\"name\":\"summary\",\"arguments\":{}}\n```\n";
        ToolExecutionRequest req = ToolCallTextRecoveryModel.parse(text, TOOLS);
        assertNotNull(req);
        assertEquals("summary", req.name());
        assertEquals("{}", req.arguments());
    }

    @Test
    void 字符串形式的arguments原样保留() {
        ToolExecutionRequest req = ToolCallTextRecoveryModel.parse(
                "{\"name\":\"findEmployee\",\"arguments\":\"{\\\"codeOrName\\\":\\\"P1\\\"}\"}", TOOLS);
        assertNotNull(req);
        assertEquals("findEmployee", req.name());
        assertEquals("{\"codeOrName\":\"P1\"}", req.arguments());
    }

    @Test
    void 未下发过的工具名不还原() {
        // 模型幻觉出一个不存在的工具：绝不能还原，否则 AiServices 会报"找不到执行器"
        assertNull(ToolCallTextRecoveryModel.parse(
                "{\"name\":\"dropDatabase\",\"arguments\":{}}", TOOLS));
    }

    @Test
    void 普通自然语言回答不还原() {
        assertNull(ToolCallTextRecoveryModel.parse("单位 A2 是财务部。", TOOLS));
        assertNull(ToolCallTextRecoveryModel.parse("你好！有什么可以帮助你的吗？", TOOLS));
        assertNull(ToolCallTextRecoveryModel.parse("", TOOLS));
        assertNull(ToolCallTextRecoveryModel.parse(null, TOOLS));
    }

    @Test
    void 非法JSON不还原也不抛异常() {
        assertNull(ToolCallTextRecoveryModel.parse("{\"name\": \"findOrg\", \"arguments\": {", TOOLS));
        assertNull(ToolCallTextRecoveryModel.parse("{不是JSON}", TOOLS));
    }

    @Test
    void 含name但不是工具调用的JSON不还原() {
        // 比如模型在解释数据结构：「字段 name 的取值是 ...」
        assertNull(ToolCallTextRecoveryModel.parse("{\"name\":\"张三\",\"age\":30}", TOOLS));
    }

    @Test
    void 多个JSON片段时取第一个可用的() {
        String text = "{\"foo\":1} 然后是 {\"name\":\"findOrg\",\"arguments\":{\"codeOrName\":\"A1\"}}";
        ToolExecutionRequest req = ToolCallTextRecoveryModel.parse(text, TOOLS);
        assertNotNull(req);
        assertEquals("findOrg", req.name());
    }
}
