package com.example.cloud.lab.distributed.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 本模块所有"可调参数"的唯一入口。
 *
 * <pre>
 * 为什么把 TTL、重试基数、机器号这些东西提到配置里，而不是硬编码在 Lab 里：
 *   分布式里几乎所有"坑"最终都能归结成一个时间参数或一个编号参数没对齐。
 *   把它们集中暴露出来，实验时改一个数字就能看到行为翻转（比如把 dedupTtl 调到 5 秒，
 *   再等 6 秒重投一次，就能亲眼看到"去重键过期了，业务被重复执行"这个生产事故）。
 *
 * 为什么用 @Component 而不是靠启动类的 @EnableConfigurationProperties：
 *   DistributedLabApplication 是别的模块先写好的骨架，尽量不去动它；加一个 @Component
 *   就能让 Spring 自己扫到并完成绑定，改动面最小。
 * </pre>
 */
@Component
@ConfigurationProperties(prefix = "integrated.dist")
public class DistProperties {

    /**
     * 实验 1 去重占位键的 TTL（秒）。
     * 调小 = 更容易看到"重复执行"；调大 = Redis 里驻留的键更多。
     */
    private int dedupTtlSeconds = 600;

    /** 实验 2 租约默认有效期（毫秒）。默认给 3000，是为了能在浏览器上看到租约自然过期。 */
    private long leaseTtlMs = 3000L;

    /** 实验 4 指数退避的基数（毫秒）。第 n 次重试等待 base * 2^n + random(0, base)。 */
    private long retryBaseMs = 20L;

    /** 实验 4 重试策略的最大尝试次数（含第一次）。 */
    private int retryMaxAttempts = 3;

    /**
     * 实验 6 雪花算法的机器号（0~1023，占 10 位）。
     * 部署多实例时这个值必须唯一，否则同一毫秒、同一序列号会生成完全相同的 ID。
     */
    private long snowflakeWorkerId = 1L;

    public int getDedupTtlSeconds() {
        return dedupTtlSeconds;
    }

    public void setDedupTtlSeconds(int dedupTtlSeconds) {
        this.dedupTtlSeconds = dedupTtlSeconds;
    }

    public long getLeaseTtlMs() {
        return leaseTtlMs;
    }

    public void setLeaseTtlMs(long leaseTtlMs) {
        this.leaseTtlMs = leaseTtlMs;
    }

    public long getRetryBaseMs() {
        return retryBaseMs;
    }

    public void setRetryBaseMs(long retryBaseMs) {
        this.retryBaseMs = retryBaseMs;
    }

    public int getRetryMaxAttempts() {
        return retryMaxAttempts;
    }

    public void setRetryMaxAttempts(int retryMaxAttempts) {
        this.retryMaxAttempts = retryMaxAttempts;
    }

    public long getSnowflakeWorkerId() {
        return snowflakeWorkerId;
    }

    public void setSnowflakeWorkerId(long snowflakeWorkerId) {
        this.snowflakeWorkerId = snowflakeWorkerId;
    }
}
