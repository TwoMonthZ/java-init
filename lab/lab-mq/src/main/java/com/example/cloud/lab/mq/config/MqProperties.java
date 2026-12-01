package com.example.cloud.lab.mq.config;

import org.springframework.boot.context.properties.ConfigurationProperties;
import org.springframework.stereotype.Component;

/**
 * 消息队列实验台的配置项。
 *
 * <pre>
 * 为什么单独抽一个配置类，而不是在 6 个实验里各写一遍 "mq:stream:order" 这种魔法字符串：
 *   1) 6 个实验共用同一个 stream 和同一个消费组，名字一旦写歪，实验 2 建的组在实验 4 里会「找不到」，
 *      排查起来像是 Redis 出了问题，其实是两处字符串不一致；
 *   2) 网关/前端只认接口，改 stream 名不该动代码 —— 改 yml 就能换一套环境，不污染别人的 Redis；
 *   3) blockTimeoutMs 这类值直接决定了实验 3 的观感（阻塞多久），放在配置里才方便现场调。
 *
 * 为什么用 @Component 而不是靠启动类的 @EnableConfigurationProperties：
 *   本模块的启动类 MqLabApplication 是脚手架自带的，要求「不用改」；
 *   自己带 @Component 就能被组件扫描到，效果等价于 @EnableConfigurationProperties，
 *   不用去动别人的文件。
 * </pre>
 */
@Component
@ConfigurationProperties(prefix = "integrated.mq")
public class MqProperties {

    /**
     * Redis key 统一前缀。
     *
     * <p>本机 Redis 是多个学习模块共用的（lab-redis 也在用它），
     * 加前缀才能保证 /mq/admin/reset 的模糊删除不会把别人的 key 一起清掉。
     * 注意「reset 只删带前缀的 key」这条纪律，靠的就是这个值。</p>
     */
    private String streamPrefix = "integrated:mq:";

    /**
     * 默认的 Stream 名字（不含前缀）。
     *
     * <p>6 个实验都往 streamPrefix + stream 这个 key 里写，好处是实验之间能看到彼此留下的消息：
     * 实验 1 生产的消息，实验 2 的消费组立刻就能读到，不需要再造数据。</p>
     */
    private String stream = "stream:lab";

    /** 默认消费组名 */
    private String group = "lab-group";

    /**
     * 默认消费者名。
     *
     * <p>生产上消费者名一般用「主机名:进程号」或 Pod 名，这样 XPENDING 里能看出是谁没 ack。
     * 学习模块固定成一个名字，方便对照页面上返回的 consumer 字段。</p>
     */
    private String consumer = "consumer-a";

    /**
     * 阻塞读的默认超时（毫秒）。
     *
     * <p>这个值刻意压在 5 秒：Tomcat 默认 200 个工作线程，
     * 阻塞读会一直占着请求线程不放，超时给太大，几个人一起点页面就能把线程池抽干。
     * 生产上真正的做法是把 BLOCK 放到独立线程池（或 StreamMessageListenerContainer）里，
     * 而不是让 HTTP 请求线程去等（见 BacklogLab 的类注释）。</p>
     */
    private long blockTimeoutMs = 5000L;

    /**
     * 重试上限：超过这个次数就判定为「毒消息」，搬进死信 stream。
     *
     * <p>为什么必须有上限：一条注定处理失败的消息，如果无限重试，
     * 它会一直留在 PENDING 表里被反复 XCLAIM，这个消费组的 PENDING 永远不会清空，
     * 监控上表现为「积压不降、消费速率掉到 0」，等于整个消费组被一条消息卡死。</p>
     */
    private int maxRetry = 3;

    /**
     * 延迟队列后台扫描间隔（毫秒）。
     *
     * <p>这个值直接决定了延迟队列的精度上限：任务最多被推迟一个扫描周期才执行。
     * 调小精度高但空转多（每次都是一条 ZRANGEBYSCORE），调大省 CPU 但延迟不准。
     * 500ms 是「人感觉不到」和「Redis 扛得住」的折中。</p>
     */
    private long delayPollMs = 500L;

    /**
     * 幂等去重 key 的保留时长（秒）。
     *
     * <p>这是幂等实验里最容易被做错的一个参数：
     * TTL 必须覆盖「最坏情况下的重投间隔」—— 消息进了 PENDING 后可能几小时后才被 XCLAIM 重投，
     * TTL 太短，重投时去重 key 已经过期，业务会被重复执行；
     * TTL 太长，等于用 Redis 当永久去重表，内存会被慢慢吃光。
     * 默认 1 小时：覆盖一般 MQ 的重投窗口，同时 key 能自然回收。</p>
     */
    private long idempotentTtlSeconds = 3600L;

    /** 死信 stream 的默认名字（不含前缀） */
    private String deadLetterStream = "stream:lab:dlq";

    /**
     * 延迟队列的 ZSET key（不含前缀）。
     *
     * <p>这里能看出「实验 6 为什么用 ZSET 而不是另一个 Stream」：
     * 延迟队列要按「到期时间排序 + 范围查询」，ZSET 的 score 天然就是排序键；
     * Stream 的顺序由消息 ID（时间戳）决定，你没法按任意执行时间插入。</p>
     */
    private String delayQueueKey = "delay:queue";

    /** 延迟队列执行结果列表的 key（不含前缀），供页面查看最近触发了什么 */
    private String delayFiredKey = "delay:fired";

    public String getStreamPrefix() {
        return streamPrefix;
    }

    public void setStreamPrefix(String streamPrefix) {
        this.streamPrefix = streamPrefix;
    }

    public String getStream() {
        return stream;
    }

    public void setStream(String stream) {
        this.stream = stream;
    }

    public String getGroup() {
        return group;
    }

    public void setGroup(String group) {
        this.group = group;
    }

    public String getConsumer() {
        return consumer;
    }

    public void setConsumer(String consumer) {
        this.consumer = consumer;
    }

    public long getBlockTimeoutMs() {
        return blockTimeoutMs;
    }

    public void setBlockTimeoutMs(long blockTimeoutMs) {
        this.blockTimeoutMs = blockTimeoutMs;
    }

    public int getMaxRetry() {
        return maxRetry;
    }

    public void setMaxRetry(int maxRetry) {
        this.maxRetry = maxRetry;
    }

    public long getDelayPollMs() {
        return delayPollMs;
    }

    public void setDelayPollMs(long delayPollMs) {
        this.delayPollMs = delayPollMs;
    }

    public long getIdempotentTtlSeconds() {
        return idempotentTtlSeconds;
    }

    public void setIdempotentTtlSeconds(long idempotentTtlSeconds) {
        this.idempotentTtlSeconds = idempotentTtlSeconds;
    }

    public String getDeadLetterStream() {
        return deadLetterStream;
    }

    public void setDeadLetterStream(String deadLetterStream) {
        this.deadLetterStream = deadLetterStream;
    }

    public String getDelayQueueKey() {
        return delayQueueKey;
    }

    public void setDelayQueueKey(String delayQueueKey) {
        this.delayQueueKey = delayQueueKey;
    }

    public String getDelayFiredKey() {
        return delayFiredKey;
    }

    public void setDelayFiredKey(String delayFiredKey) {
        this.delayFiredKey = delayFiredKey;
    }

    /**
     * 拼出真正的 Redis key。
     *
     * <p>集中在一个方法里拼前缀，是为了让「谁都能少写一个冒号」这种低级错误只可能出现在一处；
     * 传入的名字里已经带前缀时不再重复拼，避免 reset 的匹配串和写入的 key 对不上
     * （对不上就意味着 reset 删不掉，这是最典型的一类「清理不干净」事故）。</p>
     *
     * @param name 不含前缀的逻辑名
     * @return 带前缀的完整 key
     */
    public String key(String name) {
        if (name == null || name.length() == 0) {
            return streamPrefix;
        }
        if (name.startsWith(streamPrefix)) {
            return name;
        }
        return streamPrefix + name;
    }

    @Override
    public String toString() {
        return "MqProperties{streamPrefix='" + streamPrefix + "', stream='" + stream
                + "', group='" + group + "', consumer='" + consumer
                + "', blockTimeoutMs=" + blockTimeoutMs + ", maxRetry=" + maxRetry
                + ", delayPollMs=" + delayPollMs + ", idempotentTtlSeconds=" + idempotentTtlSeconds
                + ", deadLetterStream='" + deadLetterStream + "', delayQueueKey='" + delayQueueKey + "'}";
    }
}
