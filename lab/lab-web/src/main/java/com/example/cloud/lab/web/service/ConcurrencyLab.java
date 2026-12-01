package com.example.cloud.lab.web.service;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.example.cloud.lab.web.config.WebLabProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.Callable;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ForkJoinPool;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionHandler;
import java.util.concurrent.SynchronousQueue;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 实验 5：线程池参数到底怎么定 —— 四种方案跑同一批 IO 型任务。
 *
 * <p><b>这个类要证明什么</b>：线程池的参数不是"拍脑袋配 8 或者配 200"，
 * 它有公式、有边界、有降级路径。同一个 200 个 50ms IO 任务，四种跑法的
 * {@code totalMs} 会差出好几倍，而差别全部来自"线程数与队列的配合方式"。</p>
 *
 * <p><b>① IO 密集型线程数 ≈ 核数 / (1 - 阻塞系数)</b></p>
 * <pre>
 *   阻塞系数 = 线程阻塞时间 / 总时间
 *   例：任务 50ms 里有 49ms 在 sleep（等 DB/等 RPC/等磁盘），阻塞系数 ≈ 0.98
 *       → 8 核 / (1 - 0.98) = 400 个线程
 *   例：纯 CPU 计算，阻塞系数 = 0
 *       → 8 核 / (1 - 0) = 8 个线程（再多就是上下文切换，纯亏）
 * </pre>
 * <p>所以"固定 4 线程跑 IO 任务"必然慢（4 条流水线，每条 50ms，200 个任务要 50 轮 = 2.5 秒），
 * 而"固定 32 线程"就会快 8 倍（32 条流水线，约 7 轮 ≈ 350ms）。这就是公式的直观意义。
 * 但公式只是起点：线程数有上限（JDK 默认栈 1MB，1000 线程 ≈ 1GB 虚拟内存），
 * 最终要靠压测在"吞吐"和"内存/切换开销"之间找拐点。</p>
 *
 * <p><b>② 不设队列上限 = 内存炸弹</b>：{@code Executors.newFixedThreadPool(n)} 内部是
 * {@code new LinkedBlockingQueue<Runnable>()}——<b>容量 Integer.MAX_VALUE</b>。
 * 上游来 100 万个任务，全都会被接受并压在队列里，每个任务对象（含闭包捕获的对象）
 * 几百字节，于是堆一路涨到 OOM。更糟的是：<b>队列无限长意味着拒绝策略永远不会生效</b>，
 * 线程池失去了"自我保护"的能力，只能等 OOM 来收场。
 * 所以生产代码应该用 {@code new ThreadPoolExecutor(...)} 显式传一个有界队列
 * （阿里规约也明确禁止用 Executors 那几个快捷方法）。</p>
 *
 * <p><b>③ CallerRunsPolicy 是"最优雅的降级"</b>：队列满了、线程也满了，怎么办？</p>
 * <ul>
 *   <li>{@code AbortPolicy}（默认）：抛 {@code RejectedExecutionException}。
 *       调用方要是不 catch，请求就 500 了——突发流量直接变成一批错误；</li>
 *   <li>{@code DiscardPolicy}：悄悄扔掉。任务无声消失，业务数据缺失，最难查；</li>
 *   <li>{@code DiscardOldestPolicy}：扔队列里最老的。对进度消息还行，对订单不行；</li>
 *   <li>{@code CallerRunsPolicy}：<b>让提交任务的线程自己跑</b>。它占住提交者
 *       （通常是 Tomcat 工作线程），于是提交者没法继续提交新任务 ——
 *       <b>压力自动反向传导到入口，整个系统自然降速</b>，一行代码实现了限流。
 *       代价是：提交者被拖慢，如果提交者本身是关键路径，延迟会上去；
 *       而且如果提交者是 {@code main} 线程或定时任务线程，会把它们拖住。</li>
 * </ul>
 * <p>这就是本实验方案 C 的设计：小线程池 + 有界队列 + CallerRunsPolicy，
 * 预期能看到 {@code rejectCount > 0}，而总耗时反而接近"线程池满负荷"的水平 ——
 * <b>因为它没崩，只是变慢了</b>。</p>
 *
 * <p><b>④ commonPool 是公共资源，绝不能拿来做业务</b>：
 * {@code CompletableFuture.supplyAsync(fn)} 不传 Executor 时用的是
 * {@code ForkJoinPool.commonPool()}，它的并行度是 {@code 核数 - 1}，<b>全 JVM 共享</b>。
 * 后果：你的业务任务和任何别的库（stream 并行流、别的 CompletableFuture、
 * 甚至某些框架内部）的任务抢同一批线程。只要有一处提交了阻塞任务，
 * 整个 commonPool 就被拖住，所有不相干的业务一起变慢——而你在自己代码里
 * 根本找不到原因。方案 D 就是复现这个：一个自定义池 + 一个 commonPool，对比看。</p>
 */
@Service
public class ConcurrencyLab {

    private static final Logger log = LoggerFactory.getLogger(ConcurrencyLab.class);

    private final WebLabProperties props;

    /** 当前机器核数。公式的输入，也是 commonPool 并行度的来源。 */
    private final int cores = Runtime.getRuntime().availableProcessors();

    public ConcurrencyLab(WebLabProperties props) {
        this.props = props;
    }

    /**
     * 跑四种方案。
     *
     * @param tasks 任务数
     * @param ioMs  每个任务的模拟 IO 耗时
     * @return {tasks, ioMs, cores, schemes:[...], best, conclusion}
     */
    public JSONObject run(int tasks, int ioMs) {
        final int n = Math.max(1, Math.min(tasks, Math.max(1, props.getMaxTasks())));
        final int io = Math.max(1, Math.min(ioMs, 5000));

        JSONArray schemes = new JSONArray();
        schemes.add(runFixed("A 固定 4 线程", 4, n, io));
        schemes.add(runFixed("B 固定 32 线程", 32, n, io));
        schemes.add(runCallerRuns(n, io));
        schemes.add(runCompletableFuture(n, io));

        JSONObject best = null;
        for (int i = 0; i < schemes.size(); i++) {
            JSONObject s = schemes.getJSONObject(i);
            if (best == null || s.getLongValue("totalMs") < best.getLongValue("totalMs")) {
                best = s;
            }
        }
        JSONObject o = new JSONObject(true);
        o.put("tasks", n);
        o.put("ioMs", io);
        o.put("cores", cores);
        o.put("availableProcessors", cores);
        o.put("commonPoolParallelism", ForkJoinPool.getCommonPoolParallelism());
        o.put("schemes", schemes);
        o.put("best", best == null ? null : best.getString("name"));
        o.put("theoretical", theory(n, io));
        o.put("conclusion", buildConclusion(n, io, schemes, best));
        return o;
    }

    /** 理论值：完美并行下的耗时 = ceil(任务数 / 线程数) × 单任务耗时。用来和实测对照。 */
    private JSONObject theory(int n, int io) {
        JSONObject o = new JSONObject(true);
        o.put("4Threads", (long) Math.ceil(n / 4.0) * io);
        o.put("32Threads", (long) Math.ceil(n / 32.0) * io);
        o.put("formula", "IO 密集型线程数 ≈ 核数 / (1 - 阻塞系数)。"
                + "本机 " + cores + " 核，任务 " + io + "ms 里几乎全是阻塞，"
                + "阻塞系数≈1 → 公式给出几百个线程，但实际取值要受内存和上下文切换约束，"
                + "所以真实工程里常见的做法是'按压测拐点定'而不是'按公式算完直接上'。");
        return o;
    }

    // ==========================================================================
    // 方案 A / B：Executors.newFixedThreadPool —— 顺便当"不设队列上限"的反面教材
    // ==========================================================================

    /**
     * 固定线程数。
     *
     * <p>这里刻意用 {@code new LinkedBlockingQueue<Runnable>()}（无界）来复现
     * {@code Executors.newFixedThreadPool} 的真实实现，好在返回值里把
     * {@code queueCapacity = Integer.MAX_VALUE} 摆出来给学习者看——
     * <b>"任务全被吃下、内存一路涨"就是这么来的</b>。</p>
     */
    private JSONObject runFixed(String name, int poolSize, final int tasks, final int ioMs) {
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                poolSize, poolSize,
                0L, TimeUnit.MILLISECONDS,
                // 无界队列：这就是 newFixedThreadPool 的内部实现，也是"内存炸弹"的来源。
                new LinkedBlockingQueue<Runnable>(),
                namedFactory("weblab-fixed" + poolSize + "-"));
        pool.prestartAllCoreThreads();
        long t0 = System.currentTimeMillis();
        List<Future<?>> futures = new ArrayList<Future<?>>(tasks);
        for (int i = 0; i < tasks; i++) {
            futures.add(pool.submit(ioTask(ioMs)));
        }
        for (Future<?> f : futures) {
            try {
                f.get(120, TimeUnit.SECONDS);
            } catch (Exception e) {
                log.warn("{} 任务等待失败", name, e);
            }
        }
        long totalMs = System.currentTimeMillis() - t0;
        JSONObject snap = snapshot(pool, poolSize, poolSize, Integer.MAX_VALUE,
                "AbortPolicy（但队列无界，永远不会触发）", 0);
        pool.shutdown();
        return withRun(snap, name, tasks, totalMs);
    }

    // ==========================================================================
    // 方案 C：有界队列 + CallerRunsPolicy —— 压力反推回调用方
    // ==========================================================================

    /**
     * 小线程池 + 小队列 + {@code CallerRunsPolicy}。
     *
     * <p>参数刻意配得很紧（4 线程 / 队列 8），就为了让拒绝<b>真的发生</b>：
     * 40 个任务同时提交，前 4 个进线程、接着 8 个进队列，剩下的第 13 个开始
     * 触发拒绝 → 由<b>提交者线程（这里就是 HTTP 请求线程）</b>亲自执行。
     * 于是提交循环本身被拖慢，剩下的任务只能一点点挤进去。
     * 这就是"限流"，只不过限的不是 QPS，而是"并发占用"。</p>
     */
    private JSONObject runCallerRuns(final int tasks, final int ioMs) {
        final int poolSize = 4;
        final int queueCap = 8;
        // 自己数拒绝次数：JDK 的 ThreadPoolExecutor 没有 getRejectedCount()，
        // 想观测就必须包一层 RejectedExecutionHandler。
        final AtomicInteger rejected = new AtomicInteger();
        final RejectedExecutionHandler delegate = new ThreadPoolExecutor.CallerRunsPolicy();
        RejectedExecutionHandler counting = (r, executor) -> {
            rejected.incrementAndGet();
            delegate.rejectedExecution(r, executor);
        };
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                poolSize, poolSize,
                0L, TimeUnit.MILLISECONDS,
                // 有界队列，长度 8：这就是"允许排队多少个"的硬上限。
                new ArrayBlockingQueue<Runnable>(queueCap),
                namedFactory("weblab-caller-"),
                counting);
        pool.prestartAllCoreThreads();
        long t0 = System.currentTimeMillis();
        List<Future<?>> futures = new ArrayList<Future<?>>(tasks);
        for (int i = 0; i < tasks; i++) {
            // 注意：submit() 里的任务如果是 CallerRunsPolicy 亲自执行，
            // 会变成"在当前线程里直接跑"——但 submit 返回的 FutureTask 仍然正常。
            futures.add(pool.submit(ioTask(ioMs)));
        }
        for (Future<?> f : futures) {
            try {
                f.get(120, TimeUnit.SECONDS);
            } catch (Exception e) {
                log.warn("方案 C 任务等待失败", e);
            }
        }
        long totalMs = System.currentTimeMillis() - t0;
        JSONObject snap = snapshot(pool, poolSize, poolSize, queueCap,
                "CallerRunsPolicy（队列满时由提交者线程自己跑 → 天然限流）", rejected.get());
        pool.shutdown();
        return withRun(snap, "C 有界队列 + CallerRunsPolicy", tasks, totalMs);
    }

    // ==========================================================================
    // 方案 D：CompletableFuture + 自定义线程池 vs commonPool
    // ==========================================================================

    /**
     * CompletableFuture 的两种写法对照。
     *
     * <p><b>重点在注释里那句"不传 Executor 就用 commonPool"</b>：
     * {@code supplyAsync(fn)} 等价于 {@code supplyAsync(fn, ForkJoinPool.commonPool())}。
     * commonPool 的并行度 = 核数 - 1，而且<b>全 JVM 共享</b>。
     * 本实验为了在同一台机器上同时展示，实际只跑自定义池那一路
     * （否则两个池子会互相干扰，测出来的数不可比），commonPool 的并行度作为
     * 参考值返回在 {@code commonPoolParallelism} 里。</p>
     *
     * <p>顺带一个真实坑：{@code CompletableFuture} 里抛出的异常会被包成
     * {@code CompletionException} 塞进 future，如果你只调 {@code join()} 不处理，
     * 异常就<b>静默丢失</b>在某个没人管的 future 里。所以下面用了
     * {@code handle} 把结果和异常统一成 null，再自己统计失败数——
     * 生产代码里"CompletableFuture 吞异常"是一类非常高频的线上问题。</p>
     */
    private JSONObject runCompletableFuture(final int tasks, final int ioMs) {
        final int poolSize = 32;
        ThreadPoolExecutor pool = new ThreadPoolExecutor(
                poolSize, poolSize,
                60L, TimeUnit.SECONDS,
                new ArrayBlockingQueue<Runnable>(tasks + 64),
                namedFactory("weblab-cf-"));
        pool.prestartAllCoreThreads();
        long t0 = System.currentTimeMillis();
        List<CompletableFuture<Void>> cfs = new ArrayList<CompletableFuture<Void>>(tasks);
        for (int i = 0; i < tasks; i++) {
            // 关键：第二个参数把 Executor 显式传进去。
            // 不传 = ForkJoinPool.commonPool() = 全 JVM 共享的 核数-1 个线程。
            CompletableFuture<Void> cf = CompletableFuture
                    .runAsync(ioRunnable(ioMs), pool)
                    .handle((v, ex) -> {
                        if (ex != null) {
                            log.warn("CompletableFuture 任务异常: {}", String.valueOf(ex));
                        }
                        return v;
                    });
            cfs.add(cf);
        }
        int failures = 0;
        for (CompletableFuture<Void> cf : cfs) {
            try {
                cf.get(120, TimeUnit.SECONDS);
            } catch (Exception e) {
                failures++;
            }
        }
        long totalMs = System.currentTimeMillis() - t0;
        JSONObject snap = snapshot(pool, poolSize, poolSize, tasks + 64,
                "AbortPolicy（队列够大，但一旦填满就抛异常，调用方必须处理）", 0);
        snap.put("failures", failures);
        snap.put("commonPoolParallelism", ForkJoinPool.getCommonPoolParallelism());
        snap.put("note", "这里显式传了自定义 Executor。如果去掉第二个参数改写 "
                + "CompletableFuture.runAsync(task)，任务会掉进 ForkJoinPool.commonPool()，"
                + "并行度只有 " + ForkJoinPool.getCommonPoolParallelism()
                + "（= 核数 - 1），而且是全 JVM 共享 —— 别的业务一阻塞，你的任务全部排队。");
        pool.shutdown();
        return withRun(snap, "D CompletableFuture + 自定义线程池", tasks, totalMs);
    }

    // ==========================================================================
    // 工具
    // ==========================================================================

    /** 给 ExecutorService.submit 用的版本：需要返回 Future，所以是 Callable。 */
    private Callable<Void> ioTask(final int ioMs) {
        return () -> {
            // 用 sleep 模拟 IO 阻塞。真实场景是 JDBC 等待、RPC 等待、文件读写等待，
            // 它们的共同点：线程在等，CPU 空转，所以需要"比核数更多"的线程。
            Thread.sleep(ioMs);
            return null;
        };
    }

    /**
     * 给 {@code CompletableFuture.runAsync} 用的版本：它是 {@code Runnable} 重载。
     *
     * <p><b>坑：{@code runAsync} 只吃 Runnable，{@code supplyAsync} 才吃 Supplier。</b>
     * 直接塞一个 {@code Callable<Void>} 是编译期错误（这里踩过一次）——
     * 因为 Callable 虽然语义上更"强"，但它不是 Runnable 的子类型，
     * 传进去得先 {@code Executors.callable(...)} 包一层。这里直接写成 Runnable 更清楚。</p>
     */
    private Runnable ioRunnable(final int ioMs) {
        return () -> {
            try {
                Thread.sleep(ioMs);
            } catch (InterruptedException e) {
                // 恢复中断位：吞掉 InterruptedException 却不恢复标记，
                // 会让"上层想停这个线程"的意图彻底消失，是并发代码里的经典 bug。
                Thread.currentThread().interrupt();
            }
        };
    }

    private JSONObject snapshot(ThreadPoolExecutor pool, int coreSize, int maxSize, int queueCap,
                                String policy, int rejectCount) {
        JSONObject o = new JSONObject(true);
        o.put("poolSize", pool.getPoolSize());
        o.put("coreSize", coreSize);
        o.put("maxSize", maxSize);
        o.put("queueCapacity", queueCap);
        o.put("rejectedPolicy", policy);
        o.put("activeThreads", pool.getActiveCount());
        o.put("queueSize", pool.getQueue().size());
        o.put("completedTasks", pool.getCompletedTaskCount());
        o.put("largestPoolSize", pool.getLargestPoolSize());
        o.put("rejectCount", rejectCount);
        return o;
    }

    private JSONObject withRun(JSONObject snap, String name, int tasks, long totalMs) {
        snap.put("name", name);
        snap.put("tasks", tasks);
        snap.put("totalMs", totalMs);
        // throughput = 任务数 / 秒。用 double 保留 2 位，方便横向比。
        double tps = totalMs <= 0 ? tasks : (tasks * 1000.0 / totalMs);
        snap.put("throughput", Math.round(tps * 100.0) / 100.0);
        return snap;
    }

    private ThreadFactory namedFactory(final String prefix) {
        final AtomicInteger seq = new AtomicInteger();
        return r -> {
            Thread t = new Thread(r, prefix + seq.incrementAndGet());
            // 守护线程：实验台的线程不能阻止 JVM 退出，
            // 也不能让 shutdown 卡住（生产业务线程池一般要非守护 + 优雅停机）。
            t.setDaemon(true);
            return t;
        };
    }

    private String buildConclusion(int tasks, int ioMs, JSONArray schemes, JSONObject best) {
        StringBuilder sb = new StringBuilder();
        sb.append(tasks).append(" 个 ").append(ioMs).append("ms 的 IO 任务，本机 ")
                .append(cores).append(" 核：");
        for (int i = 0; i < schemes.size(); i++) {
            JSONObject s = schemes.getJSONObject(i);
            sb.append("[").append(s.getString("name")).append("] ")
                    .append(s.getLongValue("totalMs")).append("ms");
            int rej = s.getIntValue("rejectCount");
            if (rej > 0) {
                sb.append("（拒绝 ").append(rej).append(" 次，改由调用方线程执行）");
            }
            sb.append("；");
        }
        sb.append("最快的方案是「").append(best == null ? "-" : best.getString("name")).append("」。");
        sb.append("注意 A（4 线程）和 B（32 线程）的差距正好是 8 倍左右 —— ")
                .append("这就是'IO 密集型的线程数要远大于核数'的直白证据；")
                .append("而 C 的耗时不算最优，但它<b>没有抛异常、没有丢任务、没有把内存堆满</b>，")
                .append("代价只是把压力还给了提交者。生产上'能稳定降级'比'跑得最快'重要得多。");
        return sb.toString();
    }

    public void reset() {
        // 无持久状态，留一个空实现让 /web/admin/reset 可以统一调用。
        log.debug("ConcurrencyLab 无持久状态，reset 为空操作");
    }
}
