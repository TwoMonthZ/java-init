package com.example.cloud.lab.netty.service;

import com.example.cloud.lab.netty.config.NettyProperties;
import com.example.cloud.lab.netty.core.NettyProbeClient;
import com.example.cloud.lab.netty.core.NettyServer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 延迟实验室：用同一批命令分别打 blocking 与 offloaded，把"线程模型差异"变成数字。
 *
 * <p>这个类存在的唯一目的就是<b>可证伪</b>。"Netty 要避免在 EventLoop 上做阻塞操作"
 * 是一句听了会点头的话，但只有亲手测出 {@code SLOW 300 × 8 并发} 在 blocking 上要 2400ms、
 * 在 offloaded 上只要 600ms，这句话才变成能拿来判断的技术直觉。</p>
 *
 * <p><b>为什么用固定线程池发请求而不是一个 for 循环顺序发</b>：顺序发的话，
 * 两个服务都是 8×300=2400ms，测不出差别。必须让请求真正"同时在飞"，
 * 才能看出服务端是并行处理还是排队。</p>
 *
 * <p><b>为什么并发线程数要 ≥ concurrency</b>：如果客户端只有 4 个线程去发 8 个请求，
 * 那 8 个请求天然就分成两批，测出来的 blocking 与 offloaded 都一样慢——
 * 那是客户端在排队，不是服务端。所以这里固定开 {@code concurrency} 个线程。</p>
 */
@Service
public class LatencyLabService {

    private static final Logger log = LoggerFactory.getLogger(LatencyLabService.class);

    private final NettyServerRegistry registry;
    private final NettyProperties props;

    public LatencyLabService(NettyServerRegistry registry, NettyProperties props) {
        this.registry = registry;
        this.props = props;
    }

    /**
     * 对指定服务并发发 N 条同样的命令，统计耗时分布。
     *
     * @param serverName  blocking / offloaded
     * @param command     要发的命令，通常是 {@code SLOW 300}
     * @param concurrency 并发数
     */
    public Map<String, Object> run(String serverName, String command, int concurrency) {
        NettyServer server = registry.byName(serverName);
        if (server == null) {
            throw new IllegalArgumentException("未知的 server：" + serverName + "，只支持 blocking / offloaded");
        }
        if (!server.isRunning()) {
            throw new IllegalStateException("server [" + serverName + "] 没有在运行，无法做实验。"
                    + "请先看 /netty/state 里的 running 字段，通常是端口被占用。");
        }
        final String cmd = (command == null || command.trim().isEmpty()) ? "SLOW 300" : command.trim();
        int c = concurrency;
        if (c < 1) {
            c = 1;
        }
        if (c > props.getLabMaxConcurrency()) {
            c = props.getLabMaxConcurrency();
        }

        final int port = server.getPort();
        // 超时要覆盖"最坏情况"：blocking 上 N 个请求串行，最慢的那个要等
        // (N-1)×单条耗时。这里给 (concurrency × 5 秒 + 5 秒) 的宽松上限，
        // 避免实验把 HTTP 请求拖死，又不至于误判成失败。
        final int timeoutMs = c * 5000 + 5000;

        ExecutorService pool = Executors.newFixedThreadPool(c);
        final CountDownLatch startGate = new CountDownLatch(1);
        final CountDownLatch doneGate = new CountDownLatch(c);
        final List<Long> latencies = new ArrayList<Long>();
        final List<String> responses = new ArrayList<String>();
        final AtomicInteger failures = new AtomicInteger();
        final String[] firstError = new String[1];

        long begin = System.nanoTime();
        try {
            for (int i = 0; i < c; i++) {
                pool.execute(new Runnable() {
                    @Override
                    public void run() {
                        try {
                            // 所有线程先在闸门前等待，一起放行——保证请求真的并发
                            startGate.await();
                            long t0 = System.nanoTime();
                            NettyProbeClient.ProbeResult r =
                                    NettyProbeClient.send(port, cmd, timeoutMs);
                            long cost = (System.nanoTime() - t0) / 1_000_000L;
                            synchronized (latencies) {
                                latencies.add(Long.valueOf(cost));
                                responses.add(r.response);
                            }
                        } catch (InterruptedException e) {
                            Thread.currentThread().interrupt();
                            recordFailure(failures, firstError, "被中断");
                        } catch (RuntimeException e) {
                            recordFailure(failures, firstError, e.getMessage());
                        } finally {
                            doneGate.countDown();
                        }
                    }
                });
            }
            startGate.countDown();
            doneGate.await(timeoutMs + 5000L, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new IllegalStateException("实验被中断");
        } finally {
            pool.shutdownNow();
        }
        long totalMs = (System.nanoTime() - begin) / 1_000_000L;

        return summarize(serverName, cmd, c, totalMs, latencies, responses, failures.get(),
                firstError[0], server.isOffloaded() ? props.getBusinessThreads() : 0);
    }

    private static void recordFailure(AtomicInteger failures, String[] firstError, String msg) {
        failures.incrementAndGet();
        synchronized (firstError) {
            if (firstError[0] == null) {
                firstError[0] = msg;
            }
        }
    }

    private Map<String, Object> summarize(String serverName, String command, int concurrency,
                                          long totalMs, List<Long> latencies, List<String> responses,
                                          int failures, String firstError, int businessThreads) {
        long min = Long.MAX_VALUE;
        long max = 0;
        long sum = 0;
        for (Long l : latencies) {
            long v = l.longValue();
            min = Math.min(min, v);
            max = Math.max(max, v);
            sum += v;
        }
        if (latencies.isEmpty()) {
            min = 0;
        }
        long avg = latencies.isEmpty() ? 0 : sum / latencies.size();

        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("server", serverName);
        m.put("concurrency", Integer.valueOf(concurrency));
        m.put("command", command);
        m.put("totalMs", Long.valueOf(totalMs));
        m.put("avgMs", Long.valueOf(avg));
        m.put("minMs", Long.valueOf(min));
        m.put("maxMs", Long.valueOf(max));
        m.put("successCount", Integer.valueOf(latencies.size()));
        m.put("failCount", Integer.valueOf(failures));
        m.put("firstError", firstError);
        m.put("responses", responses);
        m.put("businessThreads", Integer.valueOf(businessThreads));
        m.put("threadModel", businessThreads > 0
                ? "业务在独立线程池（" + businessThreads + " 线程）上并行"
                : "业务在 EventLoop 线程上串行排队");
        m.put("explain", explain(concurrency, totalMs, min, max, businessThreads, props.getWorkerThreads()));
        m.put("workerThreads", Integer.valueOf(props.getWorkerThreads()));
        log.info("[LAB] server={} concurrency={} command={} total={}ms avg={}ms max={}ms",
                serverName, Integer.valueOf(concurrency), command, Long.valueOf(totalMs),
                Long.valueOf(avg), Long.valueOf(max));
        return m;
    }

    /**
     * 生成一句"人话结论"。
     *
     * <p>这里刻意不返回固定文案：同一段代码在并发 1 时两边一样快，并发 8 时才拉开差距。
     * 结论要根据实测数字说，否则会误导——"blocking 一定慢"是错的，
     * 准确的说法是"blocking 的并行度上限就是 EventLoop 线程数"。</p>
     *
     * <p><b>两个分支的模型是同构的</b>，都是"并发数 ÷ 并行度上限 = 轮次"：</p>
     * <pre>
     *   blocking  ：并行度上限 = workerThreads   （业务跑在 EventLoop 上）
     *   offloaded ：并行度上限 = businessThreads （业务跑在业务线程池上）
     *   rounds = ceil(concurrency / 并行度上限)
     *   预期总耗时 ≈ 单条最慢耗时 × rounds
     * </pre>
     *
     * <p>最初这里把 blocking 的预期写成了 {@code max × concurrency}（假设完全串行），
     * 结果实测 8 并发只花 1212ms（= 300 × 4 轮，2 条 EventLoop 分担），
     * 而文案却说"明显小于串行预期 9680ms"——数字对、解释错。</p>
     *
     * <p><b>第二个坑：基准要用 {@code min}，不能用 {@code max}。</b>
     * {@code max} 是"最后回来的那个请求"的耗时，它本身已经包含了排队时间
     * （实测 blocking 8 并发里 max=1214ms 而 min=311ms）。
     * 拿 max 去乘轮次会算出 1214×4=4856ms，与实测 total=1215ms 完全对不上。
     * {@code min} 是"没排队的那个请求"，也就是单条命令的真实处理耗时，才是正确基准。</p>
     */
    private String explain(int concurrency, long totalMs, long min, long max,
                           int businessThreads, int workerThreads) {
        if (concurrency == 1) {
            return "并发为 1 时两条路径耗时接近——串行与并行在只有一个请求时没有区别。"
                    + "把并发调到 2 以上再看。";
        }
        int parallelism = businessThreads > 0 ? businessThreads : workerThreads;
        String who = businessThreads > 0
                ? "业务线程池（" + businessThreads + " 线程）"
                : "EventLoop（" + workerThreads + " 线程，业务就跑在它上面）";
        long rounds = (concurrency + parallelism - 1) / parallelism;
        // 基准取 min：这是"没有排队"的那条请求，反映单条命令的真实处理耗时。
        long expected = min * rounds;
        // 容差：越高说明调度/建连开销越大。给 30%，避免正常的抖动被判成"不符合模型"。
        long tolerance = Math.max(250, expected / 3);

        if (totalMs <= expected + tolerance) {
            String tail = businessThreads > 0
                    ? "EventLoop 没有被阻塞，扩展性取决于业务线程池大小。"
                    : "注意这已经是最优情况了：并行度上限就是 EventLoop 线程数，"
                      + "而且这些线程同时在负责所有其它连接的健康检查与读写——"
                      + "它们被 sleep 占住的这段时间，其它客户端的心跳也发不出去。";
            return "总耗时 " + totalMs + "ms ≈ 单条 " + min + "ms × 轮次 " + rounds
                    + "（并发 " + concurrency + " ÷ " + who + " 取整），符合预期。" + tail;
        }
        return "总耗时 " + totalMs + "ms 明显高于按「并行度 " + parallelism + " → " + rounds
                + " 轮 × 单条 " + min + "ms = " + expected + "ms」的推算，"
                + "说明瓶颈不在服务端的线程并行度，而在客户端建连、网络往返或调度开销上"
                + "（最慢单条 " + max + "ms 与最快单条 " + min + "ms 的差值就是排队时间）。";
    }
}
