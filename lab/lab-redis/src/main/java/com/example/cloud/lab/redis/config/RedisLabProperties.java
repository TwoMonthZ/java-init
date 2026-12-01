package com.example.cloud.lab.redis.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Redis 实验台的配置项。
 *
 * <p>所有参数都给了默认值，所以 {@code application.yml} 里不写也能跑 ——
 * 这样做的原因是：学习模块最怕"改了配置起不来"，默认值必须保证开箱可用。</p>
 */
@ConfigurationProperties(prefix = "integrated.redis-lab")
public class RedisLabProperties {

    /** Lua 实验的初始库存。设小一点（100）能让非原子版的超卖稳定复现。 */
    private int luaInitialStock = 100;

    /** Lua 实验的并发线程数。低于 4 时非原子版可能侥幸不超卖。 */
    private int luaConcurrency = 8;

    /** Pipeline 实验一次写多少个 key。 */
    private int pipelineCount = 1000;

    /** Pipeline 每批 flush 多少条。0 表示不分批（不推荐）。 */
    private int pipelineBatchSize = 200;

    /** 延迟队列扫描间隔（毫秒），同时决定延迟精度的上限。 */
    private long delayPollIntervalMs = 500L;

    public int getLuaInitialStock() {
        return luaInitialStock;
    }

    public void setLuaInitialStock(int luaInitialStock) {
        this.luaInitialStock = luaInitialStock;
    }

    public int getLuaConcurrency() {
        return luaConcurrency;
    }

    public void setLuaConcurrency(int luaConcurrency) {
        this.luaConcurrency = luaConcurrency;
    }

    public int getPipelineCount() {
        return pipelineCount;
    }

    public void setPipelineCount(int pipelineCount) {
        this.pipelineCount = pipelineCount;
    }

    public int getPipelineBatchSize() {
        return pipelineBatchSize;
    }

    public void setPipelineBatchSize(int pipelineBatchSize) {
        this.pipelineBatchSize = pipelineBatchSize;
    }

    public long getDelayPollIntervalMs() {
        return delayPollIntervalMs;
    }

    public void setDelayPollIntervalMs(long delayPollIntervalMs) {
        this.delayPollIntervalMs = delayPollIntervalMs;
    }
}
