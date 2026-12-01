package com.example.cloud.lab.ai.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 智能助手配置（前缀 integrated.ai）。
 *
 * 模型来源用 provider 一个键切换，其余键各自独立，互不干扰：
 * <ul>
 *   <li>mock  —— 进程内的假模型，不联网、不需要任何 API Key，用来跑通链路与回归测试；</li>
 *   <li>local —— 本机 Ollama（走它的 OpenAI 兼容端点 /v1），零成本、可离线；</li>
 *   <li>cloud —— 云端 OpenAI 兼容服务（DashScope / DeepSeek / OpenAI 等），换 baseUrl 与 modelName 即可。</li>
 * </ul>
 *
 * 之所以统一按 OpenAI 协议实现，是因为 OpenAI 的 /v1/chat/completions 事实上是行业公共方言，
 * Ollama、DashScope、DeepSeek、vLLM、one-api 都实现了它，换供应商时只改两个字符串，不用改代码。
 */
@ConfigurationProperties(prefix = "integrated.ai")
public class AiProperties {

    /** 模型来源：mock / local / cloud。默认 mock，保证任何环境拉下来都能直接启动。 */
    private String provider = "mock";

    /** 系统提示词，服务启动时注给 AiServices。 */
    private String systemPrompt = "你是一轻控股投资系统的智能助手，回答要简洁、准确，使用简体中文。";

    /** 会话窗口保留的消息条数（含 system）。太大会把 token 打满，太小会丢上下文。 */
    private int memoryMaxMessages = 20;

    /** 会话在 Redis 里的存活时间（秒），默认 30 分钟。 */
    private long sessionTtlSeconds = 1800L;

    /** 会话记忆在 Redis 中的键前缀。 */
    private String sessionKeyPrefix = "integrated:ai:memory:";

    /** 单次请求超时（秒）。本机小模型首包慢，给到 120 秒。 */
    private int timeoutSeconds = 120;

    /** 失败重试次数。 */
    private int maxRetries = 1;

    /** 是否把请求/响应写进日志（排查幻觉与超时用，生产建议关）。 */
    private boolean logRequests = false;

    private boolean logResponses = false;

    private final Local local = new Local();

    private final Cloud cloud = new Cloud();

    public static class Local {
        /** Ollama 的 OpenAI 兼容地址，注意结尾要带 /v1。 */
        private String baseUrl = "http://127.0.0.1:11434/v1";
        /** Ollama 不校验 Key，但 OpenAI 客户端要求非空，随便填。 */
        private String apiKey = "ollama";
        private String modelName = "qwen2.5:1.5b";
        private Double temperature = 0.3D;

        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public String getApiKey() { return apiKey; }
        public void setApiKey(String apiKey) { this.apiKey = apiKey; }
        public String getModelName() { return modelName; }
        public void setModelName(String modelName) { this.modelName = modelName; }
        public Double getTemperature() { return temperature; }
        public void setTemperature(Double temperature) { this.temperature = temperature; }
    }

    public static class Cloud {
        private String baseUrl = "https://dashscope.aliyuncs.com/compatible-mode/v1";
        /** 从环境变量 INTEGRATED_AI_CLOUD_API_KEY 读取，绝不写进代码或 yml 提交。 */
        private String apiKey = "";
        private String modelName = "qwen-plus";
        private Double temperature = 0.3D;

        public String getBaseUrl() { return baseUrl; }
        public void setBaseUrl(String baseUrl) { this.baseUrl = baseUrl; }
        public String getApiKey() { return apiKey; }
        public void setApiKey(String apiKey) { this.apiKey = apiKey; }
        public String getModelName() { return modelName; }
        public void setModelName(String modelName) { this.modelName = modelName; }
        public Double getTemperature() { return temperature; }
        public void setTemperature(Double temperature) { this.temperature = temperature; }
    }

    public String getProvider() { return provider; }
    public void setProvider(String provider) { this.provider = provider; }
    public String getSystemPrompt() { return systemPrompt; }
    public void setSystemPrompt(String systemPrompt) { this.systemPrompt = systemPrompt; }
    public int getMemoryMaxMessages() { return memoryMaxMessages; }
    public void setMemoryMaxMessages(int memoryMaxMessages) { this.memoryMaxMessages = memoryMaxMessages; }
    public long getSessionTtlSeconds() { return sessionTtlSeconds; }
    public void setSessionTtlSeconds(long sessionTtlSeconds) { this.sessionTtlSeconds = sessionTtlSeconds; }
    public String getSessionKeyPrefix() { return sessionKeyPrefix; }
    public void setSessionKeyPrefix(String sessionKeyPrefix) { this.sessionKeyPrefix = sessionKeyPrefix; }
    public int getTimeoutSeconds() { return timeoutSeconds; }
    public void setTimeoutSeconds(int timeoutSeconds) { this.timeoutSeconds = timeoutSeconds; }
    public int getMaxRetries() { return maxRetries; }
    public void setMaxRetries(int maxRetries) { this.maxRetries = maxRetries; }
    public boolean isLogRequests() { return logRequests; }
    public void setLogRequests(boolean logRequests) { this.logRequests = logRequests; }
    public boolean isLogResponses() { return logResponses; }
    public void setLogResponses(boolean logResponses) { this.logResponses = logResponses; }
    public Local getLocal() { return local; }
    public Cloud getCloud() { return cloud; }
}
