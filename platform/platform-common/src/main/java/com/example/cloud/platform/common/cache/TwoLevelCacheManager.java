package com.example.cloud.platform.common.cache;

import com.alibaba.fastjson.JSON;
import com.github.benmanes.caffeine.cache.Cache;
import com.github.benmanes.caffeine.cache.Caffeine;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.data.redis.core.StringRedisTemplate;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentMap;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * 两级缓存：Caffeine（L1，进程内）+ Redis（L2，跨实例）。
 *
 * <h3>读写路径</h3>
 * <pre>
 * 读: L1 命中 → 返回
 *     L1 未命中 → L2 命中 → 回填 L1 → 返回
 *                 L2 未命中 → loader() → 非空才写 L2 + L1 → 返回
 * 写: 业务侧 put / evict，evict 同时广播 Redis 频道让其它实例清掉各自的 L1
 * </pre>
 *
 * <h3>为什么"失败不缓存"是硬约束</h3>
 * <p>原单体里账号映射（localAccount → 一轻通 userId）缓存失败结果曾造成现场事故：
 * DNS 抖动导致一次查询失败，把"查不到"锁定 12 小时，期间所有推送都发给空账号、
 * 静默失败。所以这里 <b>loader 返回 null 时不写入任何一级缓存</b>，
 * 下一请求会重新穿透查询。</p>
 *
 * <h3>降级</h3>
 * <p>Redis 不可用时（连接失败、超时）自动跳过 L2，只用 L1，业务不中断；
 * <code>integrated.cache.redis-enabled=false</code> 可显式关闭 L2。</p>
 */
public class TwoLevelCacheManager {

    private static final Logger log = LoggerFactory.getLogger(TwoLevelCacheManager.class);

    private final CacheProperties props;
    /** 可以为 null：Redis 不可用或显式关闭 L2 时 */
    private final StringRedisTemplate redis;

    /** 缓存名 → 本地 Caffeine 实例 */
    private final ConcurrentMap<String, Cache<String, Object>> localCaches =
            new ConcurrentHashMap<String, Cache<String, Object>>();

    private final AtomicLong l1Hits = new AtomicLong();
    private final AtomicLong l2Hits = new AtomicLong();
    private final AtomicLong misses = new AtomicLong();
    private final AtomicLong loads = new AtomicLong();

    public TwoLevelCacheManager(CacheProperties props, StringRedisTemplate redis) {
        this.props = props;
        this.redis = redis;
        if (props != null && props.isRedisEnabled() && redis == null) {
            log.warn("integrated.cache.redis-enabled=true 但未注入 RedisTemplate，自动降级为纯本地缓存");
        }
    }

    // ---------------------------------------------------------------- 读

    /**
     * 读缓存，未命中则调用 loader 装载。
     *
     * @param name  缓存名（同时决定本地 cache 实例与 TTL，见 {@link CacheProperties#ttlOf}）
     * @param key   缓存键（不含前缀）
     * @param type  值类型（用于 Redis JSON 反序列化）
     * @param loader 装载函数；返回 null 表示"没有结果"，此时不会写入缓存
     */
    public <V> V get(String name, String key, Class<V> type, Supplier<V> loader) {
        if (!props.isEnabled()) {
            return loader.get();
        }
        String localKey = key;
        Cache<String, Object> local = localCache(name);
        Object hit = local.getIfPresent(localKey);
        if (hit != null) {
            l1Hits.incrementAndGet();
            return cast(hit, type);
        }

        String redisKey = redisKey(name, key);
        if (useRedis()) {
            try {
                String json = redis.opsForValue().get(redisKey);
                if (json != null && json.length() > 0) {
                    V value = JSON.parseObject(json, type);
                    if (value != null) {
                        l2Hits.incrementAndGet();
                        local.put(localKey, value);
                        return value;
                    }
                }
            } catch (RuntimeException e) {
                log.warn("读 Redis 缓存失败，降级到本地/装载 name={} key={} err={}", name, key, e.toString());
            }
        }

        // L1、L2 均未命中 → 装载
        loads.incrementAndGet();
        V value = loader.get();
        if (value == null) {
            // 关键：失败/未命中结果不缓存，避免把"查不到"锁死
            misses.incrementAndGet();
            return null;
        }
        put(name, key, value);
        return value;
    }

    // ---------------------------------------------------------------- 写

    /** 写缓存（同时写 L1 与 L2） */
    public void put(String name, String key, Object value) {
        if (value == null || !props.isEnabled()) {
            return;
        }
        long ttl = props.ttlOf(name);
        localCache(name).put(key, value);
        if (useRedis()) {
            try {
                redis.opsForValue().set(redisKey(name, key), JSON.toJSONString(value), ttl, TimeUnit.SECONDS);
            } catch (RuntimeException e) {
                log.warn("写 Redis 缓存失败，仅保留本地缓存 name={} key={} err={}", name, key, e.toString());
            }
        }
    }

    /** 失效单个键：本地 + Redis + 广播通知其它实例清本地 */
    public void evict(String name, String key) {
        localCache(name).invalidate(key);
        if (useRedis()) {
            try {
                redis.delete(redisKey(name, key));
                redis.convertAndSend(props.getEvictTopic(), name + "\u0001" + key);
            } catch (RuntimeException e) {
                log.warn("失效 Redis 缓存失败 name={} key={} err={}", name, key, e.toString());
            }
        }
    }

    /** 失效整个缓存名（本地 + Redis + 广播） */
    public void evictAll(String name) {
        localCache(name).invalidateAll();
        if (useRedis()) {
            try {
                java.util.Set<String> keys = redis.keys(props.getKeyPrefix() + name + ":*");
                if (keys != null && !keys.isEmpty()) {
                    redis.delete(keys);
                }
                redis.convertAndSend(props.getEvictTopic(), name + "\u0001*");
            } catch (RuntimeException e) {
                log.warn("清空 Redis 缓存失败 name={} err={}", name, e.toString());
            }
        }
    }

    /** 收到其它实例的失效广播后调用：只清本地，不再往外广播 */
    public void invalidateLocalOnly(String name, String key) {
        Cache<String, Object> local = localCaches.get(name);
        if (local == null) {
            return;
        }
        if ("*".equals(key)) {
            local.invalidateAll();
        } else {
            local.invalidate(key);
        }
    }

    // ---------------------------------------------------------------- 统计

    /** 缓存运行指标，供 /actuator 或调试端点展示 */
    public java.util.Map<String, Object> stats() {
        java.util.Map<String, Object> m = new java.util.LinkedHashMap<String, Object>();
        m.put("enabled", props.isEnabled());
        m.put("redisEnabled", useRedis());
        m.put("keyPrefix", props.getKeyPrefix());
        m.put("l1Hits", l1Hits.get());
        m.put("l2Hits", l2Hits.get());
        m.put("misses", misses.get());
        m.put("loads", loads.get());
        java.util.Map<String, Object> names = new java.util.LinkedHashMap<String, Object>();
        for (java.util.Map.Entry<String, Cache<String, Object>> e : localCaches.entrySet()) {
            java.util.Map<String, Object> one = new java.util.LinkedHashMap<String, Object>();
            one.put("size", e.getValue().estimatedSize());
            one.put("ttlSeconds", props.ttlOf(e.getKey()));
            names.put(e.getKey(), one);
        }
        m.put("localCaches", names);
        return m;
    }

    // ---------------------------------------------------------------- 内部

    private boolean useRedis() {
        return redis != null && props.isRedisEnabled();
    }

    private String redisKey(String name, String key) {
        return props.getKeyPrefix() + name + ":" + key;
    }

    private Cache<String, Object> localCache(final String name) {
        Cache<String, Object> c = localCaches.get(name);
        if (c != null) {
            return c;
        }
        final long ttl = props.ttlOf(name);
        Cache<String, Object> created = Caffeine.newBuilder()
                .maximumSize(props.getLocalMaxSize() > 0 ? props.getLocalMaxSize() : 10000L)
                .expireAfterWrite(ttl, TimeUnit.SECONDS)
                .recordStats()
                .build();
        Cache<String, Object> prev = localCaches.putIfAbsent(name, created);
        return prev != null ? prev : created;
    }

    @SuppressWarnings("unchecked")
    private <V> V cast(Object o, Class<V> type) {
        if (type == null || type.isInstance(o)) {
            return (V) o;
        }
        // 本地缓存里存的是原始对象，类型不符时按 JSON 再转一次（少见的泛型擦除场景）
        return JSON.parseObject(JSON.toJSONString(o), type);
    }
}
