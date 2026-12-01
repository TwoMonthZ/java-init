package com.example.cloud.lab.netty.config;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * Netty 学习服务的配置。
 *
 * <p>几乎每个参数都能在页面上对应到一个可观察的现象，所以这里逐个解释"改它会发生什么"，
 * 而不是只列字段名。</p>
 */
@ConfigurationProperties(prefix = "integrated.netty")
public class NettyProperties {

    /** 阻塞式服务的 TCP 端口：业务代码跑在 EventLoop 线程上。 */
    private int blockingPort = 9199;

    /** 业务线程池式服务的 TCP 端口：业务代码跑在独立线程池上。 */
    private int offloadedPort = 9198;

    /**
     * EventLoop 线程数（即 bossGroup=1、workerGroup=N）。
     *
     * <p>默认 2 而不是 CPU 核数：本机 16 核，如果开 16 个 EventLoop，
     * blocking 服务的"排队"现象会被稀释（16 条通道并行，看不出串行）；
     * 2 个线程既能让观察变简单，又足够演示"一个线程服务多条连接"。
     * 真正生产环境按 {@code NettyRuntime.availableProcessors()} 取。</p>
     */
    private int workerThreads = 2;

    /**
     * 业务线程池大小，只对 offloaded 服务生效。
     *
     * <p>默认 4：配合页面的并发 8，刚好是"两轮"。</p>
     *
     * <p>注意实测出来的比值是 <b>2 倍</b>而不是 4 倍：offloaded 的并行度上限确实是 4，
     * 但它的对手 blocking 的并行度上限是 EventLoop 数（默认 2），4 / 2 = 2。
     * 想看 4 倍就把 {@code worker-threads} 改成 1 再压一次。</p>
     */
    private int businessThreads = 4;

    /**
     * 单行最大长度（字节）。
     *
     * <p>超过就抛 {@code TooLongFrameException} 并断开连接——这是 Netty 解码器的
     * 自我保护：不设上限的话，一个恶意客户端发一行 1GB 的数据就能把内存吃光。
     * 页面上发超长命令可以验证这条。</p>
     */
    private int maxFrameLength = 8192;

    /**
     * 空闲多少秒没有读操作就断开。
     *
     * <p>由 {@code IdleStateHandler} 实现。设 60 秒：足够长，不会干扰手工测试；
     * 又足够短，能演示"空闲连接会被自动清理"。设太短会把正常用户踢掉，
     * 设太长则连接泄漏迟迟不回收。</p>
     */
    private int idleSeconds = 60;

    /**
     * 单个慢命令最长允许多少毫秒。
     *
     * <p>这是<b>服务端</b>的保护，防止页面上的 SLOW 命令把线程池占死。
     * 注意它保护不了 EventLoop —— blocking 服务里 SLOW 就是直接在 EventLoop 上睡的，
     * 这正是要演示的问题。</p>
     */
    private int maxSlowMillis = 5000;

    /**
     * 教学接口里"探测单条命令"的默认超时。
     *
     * <p>页面调用 /netty/probe 时如果没传 timeoutMs 就用它。3000ms 的取值理由：
     * 正常命令都在 10ms 内返回，3 秒还没回来一定是出问题了（或者故意在测 SLOW）。</p>
     */
    private int probeTimeoutMs = 3000;

    /**
     * 延迟实验允许的最大并发数。
     *
     * <p>32：再大就会把页面卡住（浏览器同时开 32 个 fetch 也只是排队），
     * 而且 blocking 服务上 32×300ms = 9.6 秒，体验太差。</p>
     */
    private int labMaxConcurrency = 32;

    public int getBlockingPort() {
        return blockingPort;
    }

    public void setBlockingPort(int blockingPort) {
        this.blockingPort = blockingPort;
    }

    public int getOffloadedPort() {
        return offloadedPort;
    }

    public void setOffloadedPort(int offloadedPort) {
        this.offloadedPort = offloadedPort;
    }

    public int getWorkerThreads() {
        return workerThreads;
    }

    public void setWorkerThreads(int workerThreads) {
        this.workerThreads = workerThreads;
    }

    public int getBusinessThreads() {
        return businessThreads;
    }

    public void setBusinessThreads(int businessThreads) {
        this.businessThreads = businessThreads;
    }

    public int getMaxFrameLength() {
        return maxFrameLength;
    }

    public void setMaxFrameLength(int maxFrameLength) {
        this.maxFrameLength = maxFrameLength;
    }

    public int getIdleSeconds() {
        return idleSeconds;
    }

    public void setIdleSeconds(int idleSeconds) {
        this.idleSeconds = idleSeconds;
    }

    public int getMaxSlowMillis() {
        return maxSlowMillis;
    }

    public void setMaxSlowMillis(int maxSlowMillis) {
        this.maxSlowMillis = maxSlowMillis;
    }

    public int getProbeTimeoutMs() {
        return probeTimeoutMs;
    }

    public void setProbeTimeoutMs(int probeTimeoutMs) {
        this.probeTimeoutMs = probeTimeoutMs;
    }

    public int getLabMaxConcurrency() {
        return labMaxConcurrency;
    }

    public void setLabMaxConcurrency(int labMaxConcurrency) {
        this.labMaxConcurrency = labMaxConcurrency;
    }
}
