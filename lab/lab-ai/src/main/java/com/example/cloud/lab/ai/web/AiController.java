package com.example.cloud.lab.ai.web;

import com.example.cloud.lab.ai.assistant.AiAssistant;
import com.example.cloud.lab.ai.config.AiProperties;
import com.example.cloud.lab.ai.memory.RedisChatMemoryStore;
import com.example.cloud.lab.ai.tool.MasterDataTools;
import com.example.cloud.platform.common.api.ApiResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 智能助手对外接口（统一走网关 /ai/**）。
 *
 * <p>这几个接口的分工：
 * <ul>
 *   <li>POST /ai/chat —— 正常对话，带会话记忆；</li>
 *   <li>POST /ai/tool  —— 不经模型、直接调工具，用来验证"AI 服务能连上主数据服务"；</li>
 *   <li>GET  /ai/session —— 看某会话在 Redis 里存了什么、还剩多久过期；</li>
 *   <li>DELETE /ai/session —— 清掉一个会话（等价于"新建对话"）；</li>
 *   <li>GET  /ai/state —— 当前 provider、模型名、会话条数等自检信息。</li>
 * </ul>
 * 把「验证链路」和「验证模型」拆成两个接口，是为了在模型不可用（关机、没网、限流）时
 * 仍然能证明服务本身是活的——这也是把 provider=mock 作为默认值的原因。</p>
 */
@RestController
@RequestMapping("/ai")
public class AiController {

    private static final Logger log = LoggerFactory.getLogger(AiController.class);

    private final AiAssistant assistant;
    private final MasterDataTools tools;
    private final RedisChatMemoryStore memoryStore;
    private final AiProperties props;

    public AiController(AiAssistant assistant, MasterDataTools tools,
                        RedisChatMemoryStore memoryStore, AiProperties props) {
        this.assistant = assistant;
        this.tools = tools;
        this.memoryStore = memoryStore;
        this.props = props;
    }

    @PostMapping("/chat")
    public ApiResult<Map<String, Object>> chat(@RequestBody Map<String, String> body) {
        String sessionId = trimToNull(body.get("sessionId"));
        String question = trimToNull(body.get("question"));
        if (sessionId == null) {
            sessionId = "default";
        }
        if (question == null) {
            return ApiResult.fail("question 不能为空");
        }
        long start = System.currentTimeMillis();
        try {
            String answer = assistant.chat(sessionId, question);
            Map<String, Object> data = new LinkedHashMap<String, Object>();
            data.put("sessionId", sessionId);
            data.put("question", question);
            data.put("answer", answer);
            data.put("provider", props.getProvider());
            data.put("costMs", System.currentTimeMillis() - start);
            return ApiResult.ok(data);
        } catch (Exception e) {
            // 模型超时/限流是最常见故障，这里必须把原因带出去，否则前端只看到 500
            log.warn("[AI] 对话失败，sessionId={}，原因={}", sessionId, e.toString());
            return ApiResult.fail("调用模型失败：" + e.getMessage());
        }
    }

    @PostMapping("/tool")
    public ApiResult<Map<String, Object>> tool(@RequestBody Map<String, String> body) {
        String name = trimToNull(body.get("tool"));
        String arg = body.get("arg");
        if (name == null) {
            return ApiResult.fail("tool 不能为空（findOrg / findEmployee / summary）");
        }
        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("tool", name);
        data.put("arg", arg);
        data.put("result", tools.invoke(name, arg));
        return ApiResult.ok(data);
    }

    @GetMapping("/session")
    public ApiResult<Map<String, Object>> session(@RequestParam(value = "sessionId", defaultValue = "default") String sessionId) {
        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("sessionId", sessionId);
        data.put("redisKey", memoryStore.keyOf(sessionId));
        data.put("messages", memoryStore.getMessages(sessionId).size());
        data.put("ttlSeconds", memoryStore.ttlOf(sessionId));
        data.put("preview", memoryStore.getMessages(sessionId).toString());
        return ApiResult.ok(data);
    }

    @PostMapping("/session/clear")
    public ApiResult<Map<String, Object>> clearSession(@RequestBody(required = false) Map<String, String> body) {
        String sessionId = body == null ? null : trimToNull(body.get("sessionId"));
        if (sessionId == null) {
            sessionId = "default";
        }
        memoryStore.deleteMessages(sessionId);
        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("sessionId", sessionId);
        data.put("cleared", true);
        return ApiResult.ok(data);
    }

    @GetMapping("/state")
    public ApiResult<Map<String, Object>> state() {
        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("provider", props.getProvider());
        data.put("systemPrompt", props.getSystemPrompt());
        data.put("memoryMaxMessages", props.getMemoryMaxMessages());
        data.put("sessionTtlSeconds", props.getSessionTtlSeconds());
        data.put("sessionKeyPrefix", props.getSessionKeyPrefix());
        data.put("timeoutSeconds", props.getTimeoutSeconds());
        Map<String, Object> local = new LinkedHashMap<String, Object>();
        local.put("baseUrl", props.getLocal().getBaseUrl());
        local.put("modelName", props.getLocal().getModelName());
        Map<String, Object> cloud = new LinkedHashMap<String, Object>();
        cloud.put("baseUrl", props.getCloud().getBaseUrl());
        cloud.put("modelName", props.getCloud().getModelName());
        cloud.put("apiKeySet", props.getCloud().getApiKey() != null && !props.getCloud().getApiKey().isEmpty());
        data.put("local", local);
        data.put("cloud", cloud);
        return ApiResult.ok(data);
    }

    private static String trimToNull(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        return t.isEmpty() ? null : t;
    }
}
