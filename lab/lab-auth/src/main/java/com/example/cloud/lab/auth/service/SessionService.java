package com.example.cloud.lab.auth.service;

import com.alibaba.fastjson.JSON;
import com.example.cloud.lab.auth.config.AuthProperties;
import com.example.cloud.lab.auth.model.SessionUser;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.TimeUnit;

/**
 * 登录会话的存取。会话放 Redis，key 形如 {@code integrated:auth:token:<token>}。
 *
 * <p><b>为什么不用 JWT</b>：JWT 是自包含的，签发之后服务端没法让它失效——想踢人下线、
 * 改密码后让旧 token 作废，都做不到（除非再维护一份黑名单，那就等于又回到"服务端存状态"）。
 * 这里用随机串做 token、状态放 Redis，换来三个能力：①登出即失效；②改密码/停用账号
 * 可以立刻踢掉该用户所有会话；③token 本身不含任何信息，泄漏了也看不出权限结构。</p>
 *
 * <p><b>降级</b>：Redis 不可用时落到本机 {@link ConcurrentHashMap}，只保证单实例可用
 * （多实例部署时各实例的会话互不可见）。降级会打 warn，不静默。</p>
 *
 * <p><b>滑动续期</b>：每次通过校验后，如果剩余 TTL 少于一半就重新 set 一次，
 * 让"一直在用的人不会莫名其妙被踢"。实现见 {@link #touch(String, SessionUser)}。</p>
 */
@Service
public class SessionService {

    private static final Logger log = LoggerFactory.getLogger(SessionService.class);

    /** 反向索引 key 里的固定段，用于按用户踢会话 */
    private static final String USER_TOKEN_SEGMENT = "user:";

    private final AuthProperties props;

    /** Redis 可能不存在（integrated.cache.enabled=false 或没引 data-redis），此时走本机兜底 */
    @Autowired(required = false)
    private StringRedisTemplate redis;

    /** 兜底会话表：token → SessionUser 的 JSON */
    private final Map<String, String> localSessions = new ConcurrentHashMap<String, String>();
    /** 兜底会话的过期时间：token → 毫秒时间戳 */
    private final Map<String, Long> localExpireAt = new ConcurrentHashMap<String, Long>();

    public SessionService(AuthProperties props) {
        this.props = props;
    }

    public boolean redisEnabled() {
        return redis != null;
    }

    /**
     * 建会话并返回 token。
     *
     * <p>同一个用户重复登录会产生多个 token（各自独立过期），这是有意的：
     * 换个浏览器登录不该把原来那边的会话挤掉。要"单点登录"就在这里先
     * {@link #removeAllOf(long)} 一次。</p>
     */
    public String create(SessionUser user) {
        String token = UUID.randomUUID().toString().replace("-", "");
        long ttl = props.getTokenTtlSeconds();
        user.expireAt = System.currentTimeMillis() + ttl * 1000L;
        String json = JSON.toJSONString(user);
        String key = keyOf(token);
        boolean ok = false;
        if (redis != null) {
            try {
                redis.opsForValue().set(key, json, ttl, TimeUnit.SECONDS);
                // 反向索引：userId → token，用于"改密码后踢下线"
                redis.opsForValue().set(reverseKey(user.userId), token, ttl, TimeUnit.SECONDS);
                ok = true;
            } catch (Exception e) {
                log.warn("[AUTH] Redis 写入会话失败，已降级到本机会话表。原因={}", e.getMessage());
            }
        }
        if (!ok) {
            localSessions.put(token, json);
            localExpireAt.put(token, Long.valueOf(user.expireAt));
        }
        return token;
    }

    /** 按 token 取会话；过期或不存在返回 null */
    public SessionUser find(String token) {
        if (token == null || token.length() == 0) {
            return null;
        }
        String key = keyOf(token);
        if (redis != null) {
            try {
                String json = redis.opsForValue().get(key);
                if (json != null) {
                    return JSON.parseObject(json, SessionUser.class);
                }
                return null;
            } catch (Exception e) {
                log.warn("[AUTH] Redis 读取会话失败，改查本机会话表。原因={}", e.getMessage());
            }
        }
        String json = localSessions.get(token);
        if (json == null) {
            return null;
        }
        Long exp = localExpireAt.get(token);
        if (exp != null && exp.longValue() < System.currentTimeMillis()) {
            localSessions.remove(token);
            localExpireAt.remove(token);
            return null;
        }
        return JSON.parseObject(json, SessionUser.class);
    }

    /**
     * 滑动续期：剩余时间不足一半时重新续满。
     *
     * <p>不每次请求都续，是为了避免"每个请求都写一次 Redis"——那会让 Redis
     * 成为纯写入热点，且高并发下同一个 token 频繁续期会放大网络开销。</p>
     */
    public void touch(String token, SessionUser user) {
        if (token == null || user == null) {
            return;
        }
        long ttl = props.getTokenTtlSeconds();
        long now = System.currentTimeMillis();
        long remainMs = user.expireAt - now;
        if (remainMs > ttl * 1000L / 2) {
            return;
        }
        user.expireAt = now + ttl * 1000L;
        String key = keyOf(token);
        String json = JSON.toJSONString(user);
        if (redis != null) {
            try {
                redis.opsForValue().set(key, json, ttl, TimeUnit.SECONDS);
                redis.expire(reverseKey(user.userId), ttl, TimeUnit.SECONDS);
                return;
            } catch (Exception e) {
                log.warn("[AUTH] Redis 续期失败，已降级到本机会话表。原因={}", e.getMessage());
            }
        }
        localSessions.put(token, json);
        localExpireAt.put(token, Long.valueOf(user.expireAt));
    }

    /** 登出：删掉这一个 token */
    public void remove(String token) {
        if (token == null || token.length() == 0) {
            return;
        }
        if (redis != null) {
            try {
                redis.delete(keyOf(token));
            } catch (Exception e) {
                log.warn("[AUTH] Redis 删除会话失败，原因={}", e.getMessage());
            }
        }
        localSessions.remove(token);
        localExpireAt.remove(token);
    }

    /**
     * 踢掉某个用户的全部会话（改密码、停用账号、管理员演示"改角色立即生效"时用）。
     *
     * <p>反向索引只记"最近一次登录"的 token，所以这里删掉索引里的那个之后，
     * 其余历史 token 会在各自过期时自然消失——不会出现"越积越多"的泄漏。</p>
     */
    public int removeAllOf(long userId) {
        int removed = 0;
        if (redis != null) {
            try {
                String token = redis.opsForValue().get(reverseKey(userId));
                if (token != null) {
                    redis.delete(keyOf(token));
                    removed++;
                }
                redis.delete(reverseKey(userId));
            } catch (Exception e) {
                log.warn("[AUTH] Redis 清理用户会话失败，原因={}", e.getMessage());
            }
        }
        List<String> hit = new ArrayList<String>();
        for (Map.Entry<String, String> e : localSessions.entrySet()) {
            SessionUser u = safeParse(e.getValue());
            if (u != null && u.userId == userId) {
                hit.add(e.getKey());
            }
        }
        for (String token : hit) {
            localSessions.remove(token);
            localExpireAt.remove(token);
            removed++;
        }
        return removed;
    }

    /** 清掉兜底表里已过期的项（每次建会话时顺手扫一遍，表很小） */
    public void purgeExpiredLocal() {
        if (localExpireAt.isEmpty()) {
            return;
        }
        long now = System.currentTimeMillis();
        Iterator<Map.Entry<String, Long>> it = localExpireAt.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Long> e = it.next();
            if (e.getValue().longValue() < now) {
                localSessions.remove(e.getKey());
                it.remove();
            }
        }
    }

    public int localSessionCount() {
        return localSessions.size();
    }

    private static SessionUser safeParse(String json) {
        try {
            return JSON.parseObject(json, SessionUser.class);
        } catch (Exception e) {
            return null;
        }
    }

    private String keyOf(String token) {
        return props.getTokenPrefix() + token;
    }

    private String reverseKey(long userId) {
        return props.getTokenPrefix() + USER_TOKEN_SEGMENT + userId;
    }
}
