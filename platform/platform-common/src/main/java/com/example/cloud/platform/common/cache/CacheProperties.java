package com.example.cloud.platform.common.cache;

import org.springframework.boot.context.properties.ConfigurationProperties;

import java.util.HashMap;
import java.util.Map;

/**
 * 两级缓存配置。
 *
 * <pre>
 * integrated:
 *   cache:
 *     enabled: true
 *     redis-enabled: true          # false 时退化为纯本地缓存（断网/无 Redis 环境）
 *     key-prefix: "integrated:cache:"
 *     evict-topic: "integrated:cache:evict"
 *     local-max-size: 10000        # 每个缓存名在本地 Caffeine 里的最大条目数
 *     default-ttl-seconds: 600
 *     ttls:
 *       yqt-user-map: 43200        # 账号映射 12 小时（原单体 user-cache-ttl-min=720）
 *       masterdata-org-index: 300
 * </pre>
 */
@ConfigurationProperties(prefix = "integrated.cache")
public class CacheProperties {

    /** 总开关：关闭后 get/put 直接穿透到 loader */
    private boolean enabled = true;

    /** 是否启用 Redis 作为第二级；false 时只保留 Caffeine 本地缓存 */
    private boolean redisEnabled = true;

    /** Redis key 前缀 */
    private String keyPrefix = "integrated:cache:";

    /** 缓存失效广播频道（多实例间同步清理本地缓存） */
    private String evictTopic = "integrated:cache:evict";

    /** 单个缓存名的本地最大条目数 */
    private long localMaxSize = 10000L;

    /** 缺省过期时间（秒） */
    private long defaultTtlSeconds = 600L;

    /** 按缓存名指定的过期时间（秒） */
    private Map<String, Long> ttls = new HashMap<String, Long>();

    /** 取某个缓存名的 TTL */
    public long ttlOf(String name) {
        Long v = ttls.get(name);
        if (v != null && v > 0) {
            return v;
        }
        return defaultTtlSeconds > 0 ? defaultTtlSeconds : 600L;
    }

    public boolean isEnabled() {
        return enabled;
    }

    public void setEnabled(boolean enabled) {
        this.enabled = enabled;
    }

    public boolean isRedisEnabled() {
        return redisEnabled;
    }

    public void setRedisEnabled(boolean redisEnabled) {
        this.redisEnabled = redisEnabled;
    }

    public String getKeyPrefix() {
        return keyPrefix;
    }

    public void setKeyPrefix(String keyPrefix) {
        this.keyPrefix = keyPrefix;
    }

    public String getEvictTopic() {
        return evictTopic;
    }

    public void setEvictTopic(String evictTopic) {
        this.evictTopic = evictTopic;
    }

    public long getLocalMaxSize() {
        return localMaxSize;
    }

    public void setLocalMaxSize(long localMaxSize) {
        this.localMaxSize = localMaxSize;
    }

    public long getDefaultTtlSeconds() {
        return defaultTtlSeconds;
    }

    public void setDefaultTtlSeconds(long defaultTtlSeconds) {
        this.defaultTtlSeconds = defaultTtlSeconds;
    }

    public Map<String, Long> getTtls() {
        return ttls;
    }

    public void setTtls(Map<String, Long> ttls) {
        this.ttls = ttls;
    }
}
