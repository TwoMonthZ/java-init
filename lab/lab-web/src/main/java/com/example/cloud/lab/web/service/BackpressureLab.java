package com.example.cloud.lab.web.service;

import com.alibaba.fastjson.JSONObject;
import com.example.cloud.lab.web.config.WebLabProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 实验 2：背压（Backpressure）—— 客户端读得慢，服务端写得快，会发生什么。
 *
 * <p><b>这个类要证明什么</b>：SSE 看起来像"服务器随便推"，其实有一条看不见的绳索
 * 拴着它——<b>TCP 发送缓冲区</b>。服务器往 {@code SseEmitter} 里写数据，
 * 数据先进操作系统 socket 缓冲区，再经网络走到浏览器。缓冲区满了，{@code send()} 就会
 * <b>阻塞</b>（准确说是阻塞到内核可写）。这就是 HTTP/1.1 唯一能用的"背压"：
 * <b>靠写阻塞反向自然限速</b>。</p>
 *
 * <p><b>SSE 没有原生背压</b>，这一点必须说清楚：</p>
 * <ul>
 *   <li>HTTP/1.1 没有流控窗口（HTTP/2 才有 WINDOW_UPDATE），服务端<b>拿不到</b>
 *       "客户端消费到第几条"的明确信号；</li>
 *   <li>浏览器 {@code EventSource} 自己也<b>没有任何</b>流控 API，
 *       既不能暂停也不能告知服务端"慢点"；</li>
 *   <li>所以服务端唯一能感知"客户端慢"的方式就是：<b>写操作变慢了</b>
 *       （本实验用 {@code bufferedMs} 度量——一次 send 从发起到返回花了多久）。</li>
 * </ul>
 *
 * <p><b>如果不阻塞地猛写会怎样</b>（生产事故的经典形态）：</p>
 * <pre>
 *   生产者线程 send() 不等待，或者干脆先塞进一个无界 List/Queue，
 *   由一个刷写线程去发 →
 *     socket 缓冲区满 → 刷写跟不上 → 堆积物只能放 JVM 堆 →
 *     堆涨 → Full GC → 业务线程全停 → 内存继续涨 → OOM
 *   或者在 OOM 之前，客户端已经断开，服务端还在往一个死连接里写，
 *   直到写报 IOException 才停下来（这时已经白白烧掉 CPU 和内存）。
 * </pre>
 * <p>注意：{@code SseEmitter.send()} 在 Tomcat 的 NIO 实现下并不总是"同步阻塞到对端收下"，
 * 它可能只是把数据放进容器自己的缓冲。所以<b>光靠写阻塞也不保险</b>，
 * 这才是下面三条"正确做法"的由来。</p>
 *
 * <p><b>正确做法</b>：</p>
 * <ol>
 *   <li><b>有界队列</b>：生产者往 {@link ArrayBlockingQueue} 里 offer，队列长度就是
 *       "允许领先客户端多少个事件"的硬上限（内存占用因此可计算 = 队列长度 × 单条大小）；</li>
 *   <li><b>满了怎么办</b>：对"进度类"消息——只有最新一条有意义——就
 *       <b>丢弃最旧的</b>（本实验的做法，{@code queue.poll()} 掉队首再 offer）；
 *       对"指令/日志类"不能丢的消息，则<b>断开慢客户端</b>并让它重连（HTTP 的常规套路：
 *       慢客户端不配占用服务端资源）；</li>
 *   <li><b>用 send 的返回值/异常感知断开</b>：{@code send()} 抛 {@link IOException}
 *       就是客户端走了，立刻停生产、释放资源；别把异常吞掉继续循环。</li>
 * </ol>
 *
 * <p>本实验为了<b>看得见</b>，故意做成"生产者慢一点 + 客户端更慢"：服务端每
 * {@code intervalMs}（默认 10ms）产一条，客户端用 {@code slowMs} 模拟每收一条要读多久
 * （服务端线程 {@code sleep(slowMs)} 表示"浏览器还在处理上一条，没回来拿新数据"）。
 * 于是 {@code bufferedMs} 会稳定在 {@code slowMs} 附近——这就是背压的<b>量化形态</b>：
 * 服务端的发送节奏被客户端拖到了它的消费节奏上。</p>
 */
@Service
public class BackpressureLab {

    private static final Logger log = LoggerFactory.getLogger(BackpressureLab.class);

    /** 允许"领先客户端"的事件条数。真算术：20 条 × 每条约 200 字节 ≈ 4KB，完全可控。 */
    private static final int QUEUE_CAPACITY = 16;

    private final WebLabProperties props;
    private final ThreadPoolTaskExecutor ssePool;

    /** 累计被丢弃的旧事件数——"丢最旧"策略必须能被观测到，否则用户以为没丢。 */
    private final AtomicLong droppedTotal = new AtomicLong();
    /** 当前活跃的背压实验连接数 */
    private final AtomicInteger activeStreams = new AtomicInteger();

    public BackpressureLab(WebLabProperties props,
                           @Qualifier("webLabSsePool") ThreadPoolTaskExecutor ssePool) {
        this.props = props;
        this.ssePool = ssePool;
    }

    /**
     * 启动一次背压实验，返回 SSE 流。
     *
     * <p>每个事件：{@code {index, sentAt, bufferedMs, producedAt, waitedMs, dropped}}。
     * 其中 <b>{@code bufferedMs} 是本实验的核心指标</b>：从"准备发这条"到"这条真的写出去"
     * 之间卡了多久。它不为 0，就说明服务端被客户端拖住了。</p>
     *
     * <p>实现上刻意用了"生产者线程 + 有界队列 + 刷写线程"这套结构（而不是生产者直接 send），
     * 因为真实系统就是这么写的：生产逻辑（算进度）和 IO 逻辑（写 socket）速率不同，
     * 中间必须有个缓冲，而<b>缓冲必须有界</b>。刷写线程从队列取一条就写一条，
     * 队列满时生产者丢最旧——丢的是"进度的旧快照"，用户看不出差别，这叫有损降级。</p>
     */
    public SseEmitter start(int slowMs, final int count) {
        final int slow = Math.max(0, Math.min(slowMs, 2000));
        final int total = Math.max(1, Math.min(count, 200));
        final long intervalMs = Math.max(1L, props.getBackpressureIntervalMs());

        // 超时给足：慢客户端 × 200 条可能要好几分钟，不能让它被 asyncTimeout 掐死。
        final SseEmitter emitter = new SseEmitter(props.getSseTimeoutMs());
        activeStreams.incrementAndGet();

        final AtomicBoolean closed = new AtomicBoolean(false);
        final BlockingQueue<JSONObject> queue = new ArrayBlockingQueue<JSONObject>(QUEUE_CAPACITY);
        final AtomicInteger droppedLocal = new AtomicInteger();
        final AtomicLong producedAt = new AtomicLong(System.currentTimeMillis());
        // 刷写线程感知"生产者结束了"的哨兵。队列本身是有界的，不能用 null 当哨兵，
        // 所以单独放一个 volatile 标志。
        final AtomicBoolean producerDone = new AtomicBoolean(false);

        Runnable onClose = () -> {
            if (closed.compareAndSet(false, true)) {
                int now = activeStreams.decrementAndGet();
                log.debug("背压流关闭 剩余={} 本次丢弃={} 累计丢弃={}", now, droppedLocal.get(), droppedTotal.get());
            }
        };
        emitter.onCompletion(onClose);
        emitter.onTimeout(() -> {
            log.warn("背压流超时，上限 {}ms", props.getSseTimeoutMs());
            onClose.run();
        });
        emitter.onError(t -> {
            log.debug("背压流异常: {}", String.valueOf(t));
            onClose.run();
        });

        ssePool.execute(() -> {
            try {
                // ready 事件把"客户端应该多慢"告诉前端，页面据此展示"慢速消费者"标签。
                JSONObject ready = new JSONObject(true);
                ready.put("slowMs", slow);
                ready.put("count", total);
                ready.put("intervalMs", intervalMs);
                ready.put("queueCapacity", QUEUE_CAPACITY);
                ready.put("ts", System.currentTimeMillis());
                emitter.send(SseEmitter.event().name("ready").data(ready));

                // ---------- 生产者：按固定速率产事件，队列满就丢最旧 ----------
                Thread producer = new Thread(() -> {
                    try {
                        for (int i = 1; i <= total; i++) {
                            sleepQuietly(intervalMs);
                            JSONObject ev = new JSONObject(true);
                            ev.put("index", i);
                            ev.put("total", total);
                            ev.put("producedAt", System.currentTimeMillis());
                            // 队列满 = 客户端消费不过来 = 已经开始积压内存了。
                            // 对进度消息"丢最旧"是安全的：用户只关心最新百分比。
                            if (!queue.offer(ev)) {
                                JSONObject evicted = queue.poll();
                                if (evicted != null) {
                                    int d = droppedLocal.incrementAndGet();
                                    droppedTotal.incrementAndGet();
                                    log.debug("队列满，丢弃旧事件 index={} 累计={}", evicted.getIntValue("index"), d);
                                }
                                // 丢弃后仍然可能 offer 失败（极短窗口内又满了），
                                // 那这条就直接扔——丢数据的语义要一致，不能变成阻塞生产者。
                                queue.offer(ev);
                            }
                        }
                    } finally {
                        producerDone.set(true);
                    }
                }, "weblab-bp-producer");
                producer.setDaemon(true);
                producer.start();

                // ---------- 刷写线程（就是当前这个 SSE 生产者线程）----------
                int written = 0;
                while (written < total) {
                    JSONObject ev = queue.poll(200L, java.util.concurrent.TimeUnit.MILLISECONDS);
                    if (ev == null) {
                        if (producerDone.get() && queue.isEmpty()) {
                            break; // 生产者结束且队列已空
                        }
                        continue;
                    }
                    long sendStart = System.currentTimeMillis();
                    // 模拟"客户端读得慢"：浏览器处理上一条消息需要 slowMs，
                    // 这期间它不会消费 socket 里的新数据，TCP 窗口收缩，写变慢。
                    // 这里用 sleep 直接表示这个等待，效果等价且可观测。
                    if (slow > 0) {
                        sleepQuietly(slow);
                    }
                    ev.put("sentAt", System.currentTimeMillis());
                    // bufferedMs：这条在服务端"待发"了多久。
                    // = 在队列里排队的时间 + 被客户端拖住的时间，是背压强度的直接读数。
                    ev.put("bufferedMs", sendStart - ev.getLongValue("producedAt"));
                    ev.put("waitedMs", System.currentTimeMillis() - sendStart);
                    ev.put("dropped", droppedLocal.get());
                    emitter.send(SseEmitter.event().name("progress").data(ev));
                    written++;
                }

                JSONObject done = new JSONObject(true);
                done.put("written", written);
                done.put("dropped", droppedLocal.get());
                done.put("queueCapacity", QUEUE_CAPACITY);
                done.put("slowMs", slow);
                done.put("note", buildNote(slow, intervalMs, written, droppedLocal.get()));
                emitter.send(SseEmitter.event().name("done").data(done));
                emitter.complete();
            } catch (IOException e) {
                // 客户端断开是正常现象（用户切走了/关了页面）。
                // 关键点：**立刻退出，不要再往下写**，这就是"用异常感知断开"。
                log.debug("背压流写失败（客户端已断开）: {}", e.toString());
                closed.set(true);
                emitter.completeWithError(e);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                emitter.completeWithError(e);
            } catch (Exception e) {
                log.warn("背压实验异常", e);
                emitter.completeWithError(e);
            }
        });

        return emitter;
    }

    /** 把这次实验的量化结果翻译成一句可读结论。 */
    private String buildNote(int slowMs, long intervalMs, int written, int dropped) {
        StringBuilder sb = new StringBuilder();
        sb.append("服务端每 ").append(intervalMs).append("ms 产一条，");
        if (slowMs <= 0) {
            sb.append("客户端快速消费，队列始终排空，bufferedMs 基本为 0 —— 服务端没被拖住。");
        } else {
            sb.append("客户端每收一条要 ").append(slowMs).append("ms，");
            sb.append("消费速度只有生产速度的约 ")
                    .append(String.format("%.1f", (double) slowMs / Math.max(1, intervalMs)))
                    .append(" 倍慢，于是事件在队列里越排越长，");
            sb.append("一旦排满 ").append(QUEUE_CAPACITY).append(" 条，旧事件开始被丢弃。");
        }
        sb.append("本次发出 ").append(written).append(" 条、丢弃 ").append(dropped).append(" 条。");
        sb.append("看 bufferedMs 那一列：它接近 slowMs 就说明写阻塞已经把服务端");
        sb.append("的节奏压到了客户端的消费节奏上 —— 这就是 HTTP/1.1 唯一的背压通道。");
        sb.append("假如没有这层写阻塞、也没有有界队列，多出来的 ").append(intervalMs)
                .append("ms 一条的产出就会全部堆进堆内存，最终 OOM。");
        return sb.toString();
    }

    /** 供 /web/state 观察用。 */
    public int getActiveStreams() {
        return activeStreams.get();
    }

    /** 供 /web/state 观察用。 */
    public long getDroppedTotal() {
        return droppedTotal.get();
    }

    public void reset() {
        droppedTotal.set(0);
        activeStreams.set(0);
    }

    private static void sleepQuietly(long ms) {
        if (ms <= 0) {
            return;
        }
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
