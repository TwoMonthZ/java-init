package com.example.cloud.lab.web.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * HTTP / SSE 实验台的配置项（前缀 {@code integrated.web}）。
 *
 * <p><b>这个类为什么存在</b>：本模块几乎所有"能观察到现象"的地方，背后都是一个
 * <b>超时值</b>或<b>时间间隔</b>。如果把它们硬编码在 Java 里，读者只能改代码重编译；
 * 抽到配置里之后，改一行 yml 就能让页面上的现象变样——比如把
 * {@code sse-timeout-ms} 从 300000 改成 3000，SSE 流就会在第 3 秒被服务端掐断，
 * 页面上能直接看到断线重连。这才是"学超时"该有的手感。</p>
 *
 * <p><b>为什么用 {@code @Component} 而不是在启动类上写
 * {@code @EnableConfigurationProperties}</b>：两种都行。这里选 @Component，是因为
 * 启动类 {@code WebLabApplication} 是"已经存在、尽量别动"的文件，
 * 少改一个文件就少一处和别人冲突的地方。</p>
 */
@Component
@ConfigurationProperties(prefix = "integrated.web")
public class WebLabProperties {

    /**
     * SSE 单条流的存活上限（毫秒）。
     *
     * <p><b>这是 SSE 最容易踩的坑之一</b>：Spring MVC 的 {@code SseEmitter} 如果不显式
     * 调用 {@code new SseEmitter(timeout)} 并传超时，默认走容器的 asyncTimeout
     * （Tomcat 30 秒）。长任务（比如导出进度、大模型流式输出）超过 30 秒就会被
     * 服务端无情地 complete 掉，前端表现为"进度条卡住然后 EventSource 自动重连"——
     * 你会以为是网络问题，其实是 Tomcat 的 async 超时。</p>
     *
     * <p>这里取 300000（5 分钟），和网关 {@code lab-web} 路由的
     * {@code response-timeout: 300000} <b>对齐</b>。两边不一致的后果：
     * 网关比服务短 → 网关先掐，服务端还在傻写；服务比网关短 → 服务先 complete，
     * 网关正常收尾。前者更难排查，所以两个值必须一起改。</p>
     */
    private long sseTimeoutMs = 300000L;

    /**
     * 长轮询单次挂起的上限（毫秒）。
     *
     * <p>长轮询的本质是"服务端把请求扣住不返回，直到有数据或超时"。这个值就是
     * "扣多久"。太短 → 退化成普通轮询，QPS 下不来；太长 → 每个挂起的请求都占着
     * 一条 Tomcat 工作线程 + 一条 TCP 连接，1000 个客户端就能把线程池占干
     * （这正是长轮询和 SSE/WebSocket 的差距所在）。10 秒是常见折中。</p>
     */
    private long pollTimeoutMs = 10000L;

    /**
     * 模拟"一步计算"要花多久（毫秒）。
     *
     * <p>同步 / 长轮询 / SSE 三种模式都用它作为单步耗时。默认 1000ms，
     * 于是 {@code steps=5} 的同步接口正好要等 5 秒——页面上一眼就能看出
     * "用户要干等 5 秒"。想快点看结果就把它改成 300。</p>
     */
    private long stepMs = 1000L;

    /**
     * {@code /web/lab/slow} 在不传 ms 参数时睡多久（毫秒）。
     *
     * <p>5000 的取值理由：它必须大于默认的 {@code client-read-timeout-ms}(3000)，
     * 这样"超时实验"一进去第一次点，就能看到 readTimeout 先触发；
     * 读者再自己去调小 asyncTimeout 才能看到第二种结果。</p>
     */
    private long slowDefaultMs = 5000L;

    /**
     * 超时实验里 RestTemplate 的默认读超时（毫秒）。
     *
     * <p><b>connectTimeout 和 readTimeout 是两件事</b>：前者是 TCP 三次握手等多久，
     * 后者是"连上了、请求发出去了、等第一段响应字节等多久"。这个值只影响后者。
     * 生产里两者要分别设，只设一个等于另一个是无限等。</p>
     */
    private int clientReadTimeoutMs = 3000;

    /**
     * 背压实验里"名义发送间隔"（毫秒）。
     *
     * <p>10ms 意味着理论吞吐 100 条/秒。快读模式下实际发送间隔约等于它，
     * 慢读模式下实际间隔会被"模拟阻塞"顶到 200ms——两条曲线的差值就是背压。</p>
     */
    private long backpressureIntervalMs = 10L;

    /**
     * 单次实验允许的最大步数 / 任务数。
     *
     * <p>上限不是为了省事，而是<b>保护实验台自己</b>：这里每个任务都会真的开线程、
     * 真的 sleep，不设上限的话页面上填个 100000 就能把实验机拖死。
     * 学习环境里"能被自己弄挂"不算 bug，但会浪费排查时间。</p>
     */
    private int maxSteps = 20;

    /** 并发实验允许的最大任务数。见 {@link #maxSteps} 的说明。 */
    private int maxTasks = 200;

    /** 连接复用实验允许的最大请求数。见 {@link #maxSteps} 的说明。 */
    private int maxKeepAliveRequests = 50;

    /**
     * connectTimeout 探测用的目标地址。
     *
     * <p>默认 {@code 192.0.2.1} 是 RFC 5737 划给文档用的 TEST-NET-1 网段，
     * <b>保证不会路由到任何真实主机</b>。这正是测 connectTimeout 需要的条件：
     * 包发出去石沉大海，只能等到握手超时。如果指向一个真实但已宕机的 IP，
     * 或者指向不可达网段，测出来的行为是"连接被拒绝"(RST) 而不是"超时"——
     * 两者是不同的事，别混。</p>
     */
    private String connectProbeHost = "192.0.2.1";

    /** connectTimeout 探测用的目标端口。80 只是习惯，黑洞地址上任何端口都不会回应。 */
    private int connectProbePort = 80;

    public long getSseTimeoutMs() {
        return sseTimeoutMs;
    }

    public void setSseTimeoutMs(long sseTimeoutMs) {
        this.sseTimeoutMs = sseTimeoutMs;
    }

    public long getPollTimeoutMs() {
        return pollTimeoutMs;
    }

    public void setPollTimeoutMs(long pollTimeoutMs) {
        this.pollTimeoutMs = pollTimeoutMs;
    }

    public long getStepMs() {
        return stepMs;
    }

    public void setStepMs(long stepMs) {
        this.stepMs = stepMs;
    }

    public long getSlowDefaultMs() {
        return slowDefaultMs;
    }

    public void setSlowDefaultMs(long slowDefaultMs) {
        this.slowDefaultMs = slowDefaultMs;
    }

    public int getClientReadTimeoutMs() {
        return clientReadTimeoutMs;
    }

    public void setClientReadTimeoutMs(int clientReadTimeoutMs) {
        this.clientReadTimeoutMs = clientReadTimeoutMs;
    }

    public long getBackpressureIntervalMs() {
        return backpressureIntervalMs;
    }

    public void setBackpressureIntervalMs(long backpressureIntervalMs) {
        this.backpressureIntervalMs = backpressureIntervalMs;
    }

    public int getMaxSteps() {
        return maxSteps;
    }

    public void setMaxSteps(int maxSteps) {
        this.maxSteps = maxSteps;
    }

    public int getMaxTasks() {
        return maxTasks;
    }

    public void setMaxTasks(int maxTasks) {
        this.maxTasks = maxTasks;
    }

    public int getMaxKeepAliveRequests() {
        return maxKeepAliveRequests;
    }

    public void setMaxKeepAliveRequests(int maxKeepAliveRequests) {
        this.maxKeepAliveRequests = maxKeepAliveRequests;
    }

    public String getConnectProbeHost() {
        return connectProbeHost;
    }

    public void setConnectProbeHost(String connectProbeHost) {
        this.connectProbeHost = connectProbeHost;
    }

    public int getConnectProbePort() {
        return connectProbePort;
    }

    public void setConnectProbePort(int connectProbePort) {
        this.connectProbePort = connectProbePort;
    }
}
