package com.example.cloud.lab.auth.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * 权限服务自己的配置项，前缀 {@code integrated.auth}。
 *
 * <p>缓存相关的配置（TTL、key 前缀、广播频道）不在这里——那些由
 * platform-common 的 {@code integrated.cache.*} 统一管，本服务只声明
 * 自己用到哪两个缓存名。</p>
 */
@ConfigurationProperties(prefix = "integrated.auth")
public class AuthProperties {

    /** token 有效期（秒）。每次访问会滑动续期，所以这是"闲置超时"而不是"绝对过期"。 */
    private int tokenTtlSeconds = 7200;

    /** 连续密码错误多少次后锁定账号 */
    private int maxFailCount = 5;

    /** 锁定时长（分钟） */
    private int lockMinutes = 15;

    /** 会话在 Redis 里的 key 前缀 */
    private String tokenPrefix = "integrated:auth:token:";

    /** 用户权限包（角色 + 权限码 + 数据范围 + 可见单位）的两级缓存名 */
    private String cacheUserBundle = "auth-user-bundle";

    /** 单位树（整体）的两级缓存名 */
    private String cacheOrgTree = "auth-org-tree";

    public int getTokenTtlSeconds() {
        return tokenTtlSeconds;
    }

    public void setTokenTtlSeconds(int tokenTtlSeconds) {
        this.tokenTtlSeconds = tokenTtlSeconds;
    }

    public int getMaxFailCount() {
        return maxFailCount;
    }

    public void setMaxFailCount(int maxFailCount) {
        this.maxFailCount = maxFailCount;
    }

    public int getLockMinutes() {
        return lockMinutes;
    }

    public void setLockMinutes(int lockMinutes) {
        this.lockMinutes = lockMinutes;
    }

    public String getTokenPrefix() {
        return tokenPrefix;
    }

    public void setTokenPrefix(String tokenPrefix) {
        this.tokenPrefix = tokenPrefix;
    }

    public String getCacheUserBundle() {
        return cacheUserBundle;
    }

    public void setCacheUserBundle(String cacheUserBundle) {
        this.cacheUserBundle = cacheUserBundle;
    }

    public String getCacheOrgTree() {
        return cacheOrgTree;
    }

    public void setCacheOrgTree(String cacheOrgTree) {
        this.cacheOrgTree = cacheOrgTree;
    }
}
