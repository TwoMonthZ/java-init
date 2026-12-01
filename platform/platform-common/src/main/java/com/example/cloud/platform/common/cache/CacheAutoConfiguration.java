package com.example.cloud.platform.common.cache;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.autoconfigure.condition.ConditionalOnClass;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.data.redis.listener.ChannelTopic;
import org.springframework.data.redis.listener.RedisMessageListenerContainer;

/**
 * 两级缓存自动装配。
 *
 * <p>只要服务引入 platform-common 并存在 Redis 依赖，就会自动获得：
 * <ul>
 *   <li>{@link TwoLevelCacheManager} —— Caffeine + Redis 两级缓存</li>
 *   <li>失效广播监听器 —— 任一实例 evict 后，其它实例清掉自己的本地缓存</li>
 * </ul>
 * 关闭方式：<code>integrated.cache.enabled=false</code>。</p>
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnClass({StringRedisTemplate.class})
@EnableConfigurationProperties(CacheProperties.class)
@ConditionalOnProperty(prefix = "integrated.cache", name = "enabled", havingValue = "true", matchIfMissing = true)
public class CacheAutoConfiguration {

    private static final Logger log = LoggerFactory.getLogger(CacheAutoConfiguration.class);

    @Bean
    @ConditionalOnMissingBean
    public StringRedisTemplate integratedStringRedisTemplate(RedisConnectionFactory factory) {
        return new StringRedisTemplate(factory);
    }

    @Bean
    @ConditionalOnMissingBean
    public TwoLevelCacheManager twoLevelCacheManager(CacheProperties props,
                                                     StringRedisTemplate integratedStringRedisTemplate) {
        log.info("两级缓存初始化：Caffeine(L1, maxSize={}) + Redis(L2, prefix={}, enabled={})",
                props.getLocalMaxSize(), props.getKeyPrefix(), props.isRedisEnabled());
        return new TwoLevelCacheManager(props, integratedStringRedisTemplate);
    }

    /**
     * 失效广播监听器（{@link #FAIL_TOLERANT_CONTAINER}：连接失败只降级、不阻断启动）。
     *
     * <p>多实例部署时，A 实例 evict 掉某键后，B 实例的 Caffeine 里还是旧值。
     * 这里订阅同一个频道，收到消息就清本地缓存（只清本地，不再转发，避免风暴）。</p>
     *
     * <p><b>为什么不是直接 <code>new RedisMessageListenerContainer()</code></b>：
     * 该容器是 {@code SmartLifecycle}，Spring 在 refresh 最后一步调 {@code start()}，
     * 而 {@code start()} 会同步连 Redis。早期版本直接返回容器，注释里想当然地写着
     * "对连接失败是后台重试的、不会阻断启动"，实测恰恰相反——连不上就抛异常，
     * 整个应用起不来：</p>
     * <pre>
     * Failed to start bean 'cacheEvictListenerContainer'; nested exception is
     *   RedisListenerExecutionFailedException: RedisConnectionFailureException:
     *   Unable to connect to Redis; ... Unable to connect to 127.0.0.1:6399
     * </pre>
     *
     * <p>后果很严重：Redis 只是<b>分布式缓存</b>，它挂了本该退化成"只有本地缓存 +
     * 直查数据库"，结果变成 5 个服务一个都起不来。所以这里改用
     * {@link FailTolerantRedisMessageListenerContainer}，把 {@code start()} 的异常吞掉。</p>
     *
     * <p><b>为什么是"子类"而不是"外层包装一个 SmartLifecycle 壳"</b>：容器实现了
     * {@code InitializingBean}，Spring 的 initializeBean 阶段必须调到它的
     * {@code afterPropertiesSet()}（负责创建 {@code Subscriber} 与监听映射）。
     * 第一版修改把 bean 换成了包装对象，结果 {@code afterPropertiesSet()} 再也没被调用，
     * Redis 正常时也报 <code>IllegalStateException: Subscriber not created. Configure
     * RedisConnectionFactory to create a Subscriber.</code>——服务能启动了，但失效广播
     * 永久失效，比原来的问题更隐蔽。子类方案同时满足两点：bean 仍是容器类型（
     * {@code afterPropertiesSet()} 照常调用），且 {@code start()} 不再往上抛。</p>
     */
    @Bean
    @ConditionalOnMissingBean(name = "cacheEvictListenerContainer")
    public RedisMessageListenerContainer cacheEvictListenerContainer(RedisConnectionFactory factory,
                                                                    CacheProperties props,
                                                                    final TwoLevelCacheManager manager) {
        RedisMessageListenerContainer container = new FailTolerantRedisMessageListenerContainer();
        container.setConnectionFactory(factory);
        container.addMessageListener((message, pattern) -> {
            try {
                String body = new String(message.getBody(), "UTF-8");
                int idx = body.indexOf('\u0001');
                if (idx > 0) {
                    String name = body.substring(0, idx);
                    String key = body.substring(idx + 1);
                    manager.invalidateLocalOnly(name, key);
                }
            } catch (Exception e) {
                log.warn("处理缓存失效广播失败: {}", e.toString());
            }
        }, new ChannelTopic(props.getEvictTopic()));
        // 断线后的重连间隔，默认 5 秒；显式写出来，避免以后有人不知道去哪改。
        container.setRecoveryInterval(5000L);
        return container;
    }

    /**
     * 连接失败也不阻断启动的 {@link RedisMessageListenerContainer}。
     *
     * <p>只重写 {@code start()}：异常一律吞掉并降级。{@code isRunning()} 等其余语义
     * 交给父类，{@code afterPropertiesSet()} 也照常由 Spring 调用（本类仍是
     * {@code InitializingBean}）。</p>
     *
     * <p>Redis 恢复后不会自动重新订阅（{@code start()} 只调一次），需要重启服务；
     * 这期间其它实例的 evict 广播收不到，各实例靠自己的 TTL 过期——对缓存来说是
     * 可接受的降级。</p>
     */
    static class FailTolerantRedisMessageListenerContainer extends RedisMessageListenerContainer {

        private static final Logger log = LoggerFactory.getLogger(FailTolerantRedisMessageListenerContainer.class);

        @Override
        public void start() {
            try {
                super.start();
                log.info("缓存失效广播已订阅（topic 见 CacheProperties.evictTopic）。");
            } catch (Exception e) {
                // 关键：不往上抛。Redis 不可用只应降级，不该拦住整个应用启动。
                log.warn("缓存失效广播订阅失败，本实例降级为仅本地缓存 + TTL 过期；"
                        + "Redis 恢复后需重启本服务才能重新订阅。原因={}", e.toString());
            }
        }
    }
}