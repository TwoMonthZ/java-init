package com.example.cloud.lab.ai.config;

import com.example.cloud.lab.ai.assistant.AiAssistant;
import com.example.cloud.lab.ai.memory.RedisChatMemoryStore;
import com.example.cloud.lab.ai.model.MockChatModel;
import com.example.cloud.lab.ai.model.ToolCallNudgeModel;
import com.example.cloud.lab.ai.model.ToolCallTextRecoveryModel;
import com.example.cloud.lab.ai.tool.MasterDataTools;
import dev.langchain4j.memory.chat.ChatMemoryProvider;
import dev.langchain4j.memory.chat.MessageWindowChatMemory;
import dev.langchain4j.model.chat.ChatLanguageModel;
import dev.langchain4j.model.openai.OpenAiChatModel;
import dev.langchain4j.service.AiServices;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.cloud.client.loadbalancer.LoadBalanced;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.web.client.RestTemplate;

import java.time.Duration;

/**
 * 智能助手的装配：模型 + 会话记忆 + 工具 → AiServices 代理。
 *
 * <p>为什么手工装配而不引 {@code langchain4j-spring-boot-starter}：
 * 那个 starter 面向 Spring Boot 3（jakarta 包名、Java 17），本项目是 Boot 2.7 + Java 8，
 * 引进来会在类加载阶段就炸。手工 new 出 {@link OpenAiChatModel} 反而只有十几行，
 * 而且 provider 的切换逻辑一目了然，不依赖自动配置的隐含条件。</p>
 */
@Configuration
@EnableConfigurationProperties(AiProperties.class)
public class AiConfig {

    private static final Logger log = LoggerFactory.getLogger(AiConfig.class);

    /**
     * 按 provider 造模型。三个分支共用同一套调用代码，差别只在 baseUrl/apiKey/modelName。
     *
     * <p>两层装饰器的顺序是刻意的：</p>
     * <pre>
     *   ToolCallNudgeModel( ToolCallTextRecoveryModel( 真实模型 ) )
     * </pre>
     * <p>内层 {@link ToolCallTextRecoveryModel} 先救「调用了但写成文本」——回答是
     * {@code {"name":"findOrg",...}} 这种字符串时，HTTP 200 但工具根本没执行。
     * 放进内层，Nudge 判断"有没有发起工具调用"时看到的就是修好之后的结果，
     * 不会把已经还原成功的调用再重试一遍。</p>
     *
     * <p>外层 {@link ToolCallNudgeModel} 再救「压根没发起调用」——1.5B 这类小模型在多轮会话里
     * 会直接照抄上一轮的纯文本答法，回一句"没有找到该单位"，用户看起来像正常回答，
     * 实际根本没查库。这层会追加校验指令重试一次（最多一次）。</p>
     */
    @Bean
    public ChatLanguageModel chatLanguageModel(AiProperties props) {
        return new ToolCallNudgeModel(new ToolCallTextRecoveryModel(buildDelegate(props)));
    }

    private ChatLanguageModel buildDelegate(AiProperties props) {
        String provider = props.getProvider() == null ? "mock" : props.getProvider().trim().toLowerCase();
        if ("mock".equals(provider)) {
            return new MockChatModel("mock");
        }

        String baseUrl;
        String apiKey;
        String modelName;
        Double temperature;
        if ("local".equals(provider)) {
            baseUrl = props.getLocal().getBaseUrl();
            apiKey = props.getLocal().getApiKey();
            modelName = props.getLocal().getModelName();
            temperature = props.getLocal().getTemperature();
        } else if ("cloud".equals(provider)) {
            baseUrl = props.getCloud().getBaseUrl();
            apiKey = props.getCloud().getApiKey();
            modelName = props.getCloud().getModelName();
            temperature = props.getCloud().getTemperature();
            if (apiKey == null || apiKey.isEmpty()) {
                // 启动时不拦，只告警：有些环境是启动后由外部注入环境变量的
                log.warn("[AI] provider=cloud 但 apiKey 为空。请设置环境变量 INTEGRATED_AI_CLOUD_API_KEY，"
                        + "或改用 provider=mock 做链路验证。");
            }
        } else {
            throw new IllegalArgumentException("integrated.ai.provider 只支持 mock / local / cloud，当前=" + provider);
        }

        log.info("[AI] 模型来源 provider={}，baseUrl={}，modelName={}", provider, baseUrl, modelName);
        return OpenAiChatModel.builder()
                .baseUrl(baseUrl)
                .apiKey(apiKey == null || apiKey.isEmpty() ? "not-set" : apiKey)
                .modelName(modelName)
                .temperature(temperature == null ? 0.3D : temperature)
                .timeout(Duration.ofSeconds(props.getTimeoutSeconds()))
                .maxRetries(props.getMaxRetries())
                .logRequests(props.isLogRequests())
                .logResponses(props.isLogResponses())
                .build();
    }

    @Bean
    public RedisChatMemoryStore chatMemoryStore(StringRedisTemplate redis, AiProperties props) {
        return new RedisChatMemoryStore(redis, props.getSessionKeyPrefix(), props.getSessionTtlSeconds());
    }

    /**
     * 每个 sessionId 一个窗口记忆，底层共享同一个 Redis store。
     * maxMessages 含 system 消息，所以实际可见的历史轮次约是它的一半。
     */
    @Bean
    public ChatMemoryProvider chatMemoryProvider(RedisChatMemoryStore store, AiProperties props) {
        final int max = props.getMemoryMaxMessages() <= 2 ? 20 : props.getMemoryMaxMessages();
        return new ChatMemoryProvider() {
            @Override
            public dev.langchain4j.memory.ChatMemory get(Object memoryId) {
                return MessageWindowChatMemory.builder()
                        .id(memoryId)
                        .maxMessages(max)
                        .chatMemoryStore(store)
                        .build();
            }
        };
    }

    /** 服务间调用用 LoadBalanced：走 Nacos 注册表，本机单实例时等价于直连。 */
    @Bean
    @LoadBalanced
    public RestTemplate loadBalancedRestTemplate() {
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(3000);
        factory.setReadTimeout(10000);
        return new RestTemplate(factory);
    }

    @Bean
    public MasterDataTools masterDataTools(RestTemplate loadBalancedRestTemplate) {
        return new MasterDataTools(loadBalancedRestTemplate, "http://app-masterdata");
    }

    @Bean
    public AiAssistant aiAssistant(ChatLanguageModel chatLanguageModel,
                                   ChatMemoryProvider chatMemoryProvider,
                                   MasterDataTools masterDataTools,
                                   AiProperties props) {
        return AiServices.builder(AiAssistant.class)
                .chatLanguageModel(chatLanguageModel)
                .chatMemoryProvider(chatMemoryProvider)
                .tools(masterDataTools)
                .systemMessageProvider(new java.util.function.Function<Object, String>() {
                    @Override
                    public String apply(Object memoryId) {
                        return props.getSystemPrompt();
                    }
                })
                .build();
    }
}
