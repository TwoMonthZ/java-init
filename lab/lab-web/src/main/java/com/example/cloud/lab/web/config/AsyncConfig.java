package com.example.cloud.lab.web.config;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Primary;
import org.springframework.scheduling.annotation.EnableAsync;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;

import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 本模块自己的线程池。
 *
 * <p><b>为什么 SSE 实验一定要有独立线程池</b>：SSE 的本质是"请求线程先返回、往后再推数据"，
 * 也就是说 {@code SseEmitter} 一旦返回给 Spring MVC，真正的写操作只能发生在<b>别的线程</b>。
 * 如果偷懒用 {@code new Thread(...)} 或者容器线程去写，会出现三个问题：
 * <ol>
 *   <li>无界创建线程 —— 页面上连开 20 个 SSE，就是 20 个裸线程，没有上限也没有回收；</li>
 *   <li>拿不到线程名 —— 出问题时 jstack 里全是 {@code Thread-37}，没法定位；</li>
 *   <li>无法在停机时优雅收尾 —— 容器关闭时生产者线程还在往已关闭的连接写，日志一片红。</li>
 * </ol>
 * 所以这里给 SSE 生产者单独一个池，并且和"普通异步 IO 任务"分开。</p>
 *
 * <p><b>为什么是两个池而不是一个</b>：两者的故障模式不一样。{@code webLabIoPool} 里跑的是
 * "睡 N 秒再返回"这类<b>会一直占着线程</b>的任务（超时实验的 /web/lab/slow 就是），
 * 而 {@code webLabSsePool} 里跑的是"隔一会儿推一条、推完就结束"的流式任务。
 * 如果共用一个池：有人点一次 {@code ms=30000} 的缓慢接口，就可能把池占满，
 * 结果是<b>SSE 推不出数据</b>——现象和"SSE 坏了"一模一样，排查成本极高。
 * 隔离之后，两种负载互不影响。</p>
 */
@Configuration
@EnableAsync
public class AsyncConfig {

    /**
     * 通用异步 IO 池：给 {@code /web/lab/slow}（DeferredResult）这类"睡一会儿再返回"的接口用。
     *
     * <p>参数选择的理由：
     * <ul>
     *   <li>core=8：实验台的并发量很小，8 个足够；</li>
     *   <li>max=32：超时实验会连续发几个慢请求，留点余量；</li>
     *   <li>queue=200：<b>必须是有界队列</b>。无界队列的坑是"请求一直排队、
     *       内存一直涨、直到 OOM 都没人拒绝"——这也是实验 5 要讲的东西；</li>
     *   <li>{@link ThreadPoolExecutor.CallerRunsPolicy}：队列满了不丢任务、也不抛异常，
     *       而是让提交者自己执行。在 Web 场景里这就等于"把压力推回 Tomcat 线程"，
     *       自然形成限流（实验 5 的 C 方案就是这个策略的正面演示）。</li>
     * </ul>
     */
    @Bean(name = "webLabIoPool")
    @Primary
    public ThreadPoolTaskExecutor webLabIoPool() {
        return buildPool("weblab-io-", 8, 32, 200);
    }

    /**
     * SSE 生产者池：只负责"按节奏往 SseEmitter 里写"。
     *
     * <p>core=8 / max=64：SSE 生产者大部分时间在 {@code Thread.sleep} 等下一个时间点，
     * 占 CPU 极少，所以可以比 IO 池开得大一些——这是典型的"IO 密集型"配置，
     * 对应实验 5 里讲的 {@code 线程数 ≈ 核数 / (1 - 阻塞系数)}。</p>
     *
     * <p>线程名前缀特意写成 {@code weblab-sse-}：出问题时一眼就能在 jstack 里认出
     * 是哪一类任务在跑，这个习惯比任何监控都便宜。</p>
     */
    @Bean(name = "webLabSsePool")
    public ThreadPoolTaskExecutor webLabSsePool() {
        return buildPool("weblab-sse-", 8, 64, 100);
    }

    /**
     * 抽出来的建池逻辑：三个池只有线程数不同，策略必须完全一致。
     *
     * <p>注意这里用的是 Spring 的 {@link ThreadPoolTaskExecutor} 而不是裸
     * {@code ThreadPoolExecutor}：前者在容器关闭时会走 {@code shutdown()} +
     * {@code awaitTermination}，后者需要自己写 {@code @PreDestroy}，漏写就会在
     * 停机时看到"线程还在跑、JVM 迟迟不退"。</p>
     *
     * <p>计数器 {@code seq} 必须<b>每个池一个</b>：如果所有池共用一个计数器，
     * 线程名会变成 {@code weblab-io-7}、{@code weblab-sse-8} 这种不连续的编号，
     * 看日志时很难判断到底开了多少线程。</p>
     */
    private ThreadPoolTaskExecutor buildPool(String prefix, int core, int max, int queue) {
        final AtomicInteger seq = new AtomicInteger(1);
        ThreadPoolTaskExecutor executor = new ThreadPoolTaskExecutor();
        executor.setCorePoolSize(core);
        executor.setMaxPoolSize(max);
        executor.setQueueCapacity(queue);
        executor.setKeepAliveSeconds(60);
        executor.setThreadNamePrefix(prefix);
        // 队列满了由提交者自己跑：不丢任务、不抛异常，只是变慢（实验 5 的 C 方案）。
        executor.setRejectedExecutionHandler(new ThreadPoolExecutor.CallerRunsPolicy());
        executor.setThreadFactory(r -> {
            Thread t = new Thread(r, prefix + seq.getAndIncrement());
            // 设为非守护线程会让 JVM 等它结束；这里由 Spring 容器负责优雅停机，
            // 所以保持默认（非守护）即可，setAwaitTerminationSeconds 会兜住。
            return t;
        });
        executor.setWaitForTasksToCompleteOnShutdown(false);
        executor.setAwaitTerminationSeconds(5);
        executor.initialize();
        return executor;
    }
}
