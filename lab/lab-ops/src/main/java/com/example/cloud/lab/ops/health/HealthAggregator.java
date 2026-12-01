package com.example.cloud.lab.ops.health;

import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 健康聚合器：把多个 indicator 的结果汇成一个总状态，并且<b>分两个视角</b>。
 *
 * <h3>这是 K8s 部署最容易搞错的地方：三种探针不是一回事</h3>
 * <table border="1">
 *   <tr><th>探针</th><th>回答的问题</th><th>失败后 K8s 干什么</th></tr>
 *   <tr><td><b>liveness</b></td><td>进程还活着吗？卡死了吗？</td>
 *       <td><b>重启容器</b>。所以它必须极简：只看「进程能不能响应」，不能依赖任何外部系统</td></tr>
 *   <tr><td><b>readiness</b></td><td>现在能接流量吗？</td>
 *       <td><b>从 Service 的 Endpoints 里摘掉</b>（不重启，只不转发流量）。
 *           依赖（Redis/Nacos/DB）挂了应该让这里 DOWN</td></tr>
 *   <tr><td><b>startup</b></td><td>启动完了吗？</td>
 *       <td>在它成功前，liveness/readiness 都不执行。给慢启动应用（Java 常见 30~60s）留时间，
 *           避免「还在启动就被 liveness 判死重启」的死循环</td></tr>
 * </table>
 *
 * <p><b>本类最重要的结论（面试与事故复盘的高频点）</b>：
 * <b>Redis 挂了，readiness 可以 DOWN，但 liveness 必须 UP。</b>
 * 如果 liveness 也去检查 Redis，那么 Redis 一抖，K8s 就会把<b>所有</b> Web 实例
 * 一个个重启——而重启并不能让 Redis 恢复，只是把「降级还能服务」变成「全站不可用」，
 * 并且重启期间还丢失了现场。这就是典型的「探针配置错误导致的雪崩」。</p>
 *
 * <p>反过来也错：<b>liveness 里什么都查，其实等于没查</b>。如果 liveness 永远返回 UP，
 * 那 JVM 真的死锁了（线程全卡住）也不会重启。所以 liveness 的正确形态是：
 * 一个极轻量的「当前线程还能跑」的检查——本实现就是直接返回 UP，
 * 因为<b>如果 Tomcat 还能处理这个 HTTP 请求，说明进程就没死</b>。
 * 这个「能被访问到」本身就是 liveness 的全部证据，不需要再查别的。
 * JDK 真正死锁的情况，可用 {@code /ops/runtime/threads} 里的死锁检测去发现（那是排查，不是探针）。</p>
 *
 * <p><b>并行执行</b>：三个探针顺序执行最坏是 1.5s + 1.5s + 0.01s ≈ 3s。
 * K8s 的 {@code timeoutSeconds} 通常就是 1~3 秒，串行必然超时。
 * 所以这里用线程池并行发，总耗时 ≈ 最慢的那个。
 * <b>探针的 timeout 必须小于 period</b>（比如 period=10s、timeout=3s、failureThreshold=3），
 * 否则探针还在跑下一次就开始了，K8s 会报「probe timeout」并开始算失败次数。</p>
 */
@Component
public class HealthAggregator {

    /** 聚合时的总超时：比单个探针的超时略大即可 */
    private static final long AGGREGATE_TIMEOUT_MS = 2500L;

    private final List<HealthIndicator> indicators;
    private final ExecutorService probePool;
    private final long startMs = System.currentTimeMillis();

    public HealthAggregator(List<HealthIndicator> indicators) {
        this.indicators = indicators;
        final AtomicInteger seq = new AtomicInteger(0);
        // 守护线程 + 固定大小：不要用 cachedThreadPool，探针并发是常量级的
        this.probePool = Executors.newFixedThreadPool(Math.max(2, indicators.size()), new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "health-agg-" + seq.incrementAndGet());
                t.setDaemon(true);
                return t;
            }
        });
    }

    /**
     * readiness 视角：<b>任一依赖 DOWN → 整体 DOWN</b>。
     *
     * <p>为什么是「任一」而不是「多数」：负载均衡只看健康与否，只要有一个依赖不可用，
     * 这台实例处理请求就会出错。**宁可摘掉它，让流量去别的实例**——
     * 这是一个「保守失败」的选择，符合「不要在坏机器上碰运气」的运维直觉。</p>
     */
    public Map<String, Object> readiness() {
        long start = System.currentTimeMillis();
        List<HealthIndicator.HealthResult> results = runAll();
        String status = "UP";
        int down = 0;
        int unknown = 0;
        for (HealthIndicator.HealthResult r : results) {
            if ("DOWN".equals(r.status)) {
                down++;
            } else if ("UNKNOWN".equals(r.status)) {
                unknown++;
            }
        }
        if (down > 0) {
            status = "DOWN";
        }
        // UNKNOWN 不降级整体状态：把「查不到」当成「挂了」会制造大量误告警。
        // 但要计数暴露出去，让运维知道「这个 UP 里有 N 个是不知道」。
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("status", status);
        out.put("scope", "readiness");
        out.put("question", "现在能接流量吗？依赖挂了就应该摘掉我，而不是重启我");
        out.put("downCount", down);
        out.put("unknownCount", unknown);
        out.put("costMs", System.currentTimeMillis() - start);
        out.put("indicators", toView(results));
        out.put("uptimeMs", System.currentTimeMillis() - startMs);
        return out;
    }

    /**
     * liveness 视角：<b>永远 UP</b>。
     *
     * <p>能执行到这里就说明：进程存在、线程池没卡死、Spring 上下文还在（否则这个
     * controller 根本不会被调到）。这就是 liveness 需要知道的全部信息。
     * 加上依赖检查只会制造「依赖挂了 → 重启所有实例」的雪崩。</p>
     */
    public Map<String, Object> liveness() {
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("status", "UP");
        out.put("scope", "liveness");
        out.put("question", "进程还活着吗？只有在真死锁/真卡死时才该返回 DOWN，让 K8s 重启");
        out.put("reason", "本接口能被响应，就证明进程与 Tomcat 线程池都在工作");
        out.put("uptimeMs", System.currentTimeMillis() - startMs);
        out.put("threadName", Thread.currentThread().getName());
        out.put("note", "刻意不检查 Redis/Nacos：依赖故障不该导致容器被重启。"
                + "如果本接口超时无响应，K8s 的 timeoutSeconds 会把实例判死并重启——这才是正确的重启信号。");
        return out;
    }

    /** 全量视角（/ops/health）：readiness 的完整版，页面用 */
    public Map<String, Object> full() {
        Map<String, Object> ready = readiness();
        Map<String, Object> out = new LinkedHashMap<String, Object>();
        out.put("status", ready.get("status"));
        out.put("indicators", ready.get("indicators"));
        out.put("uptimeMs", ready.get("uptimeMs"));
        out.put("downCount", ready.get("downCount"));
        out.put("unknownCount", ready.get("unknownCount"));
        out.put("costMs", ready.get("costMs"));
        out.put("liveStatus", "UP");
        out.put("readyStatus", ready.get("status"));
        out.put("explain", "整体状态取 readiness 视角：任一依赖 DOWN 即 DOWN。"
                + "liveness 恒为 UP——依赖故障不该重启容器，详见 /ops/health/live 的 note 字段。");
        return out;
    }

    /**
     * 并行跑所有 indicator，<b>并且把每个的异常都吃掉</b>。
     * 一个抛异常的探针不能把整个 /health 打成 500——那样连「哪儿坏了」都丢了。
     */
    private List<HealthIndicator.HealthResult> runAll() {
        List<Future<HealthIndicator.HealthResult>> futures = new ArrayList<Future<HealthIndicator.HealthResult>>();
        for (final HealthIndicator ind : indicators) {
            futures.add(probePool.submit(() -> {
                try {
                    HealthIndicator.HealthResult r = ind.check();
                    return r == null ? HealthIndicator.HealthResult.unknown(ind.name(), 0L, null) : r;
                } catch (Exception e) {
                    Map<String, Object> d = new LinkedHashMap<String, Object>();
                    d.put("error", e.getClass().getSimpleName());
                    d.put("message", String.valueOf(e.getMessage()));
                    return HealthIndicator.HealthResult.unknown(ind.name(), 0L, d);
                }
            }));
        }
        List<HealthIndicator.HealthResult> results = new ArrayList<HealthIndicator.HealthResult>();
        long deadline = System.currentTimeMillis() + AGGREGATE_TIMEOUT_MS;
        for (int i = 0; i < futures.size(); i++) {
            String fallbackName = indicators.get(i).name();
            long remain = deadline - System.currentTimeMillis();
            try {
                HealthIndicator.HealthResult r = futures.get(i).get(Math.max(1L, remain), TimeUnit.MILLISECONDS);
                results.add(r);
            } catch (java.util.concurrent.TimeoutException e) {
                Map<String, Object> d = new LinkedHashMap<String, Object>();
                d.put("error", "aggregate timeout");
                d.put("message", "该探针超过聚合总超时 " + AGGREGATE_TIMEOUT_MS + "ms 仍未返回");
                d.put("hint", "探针必须自带超时；卡住的探针会让 /health 一起超时，"
                        + "K8s 于是连「死没死」都判断不了");
                // 超时的探针记为 DOWN：它实际上就是「不可用」
                results.add(HealthIndicator.HealthResult.down(fallbackName, AGGREGATE_TIMEOUT_MS, d));
                futures.get(i).cancel(true);
            } catch (Exception e) {
                Map<String, Object> d = new LinkedHashMap<String, Object>();
                d.put("error", e.getClass().getSimpleName());
                results.add(HealthIndicator.HealthResult.unknown(fallbackName, 0L, d));
            }
        }
        return results;
    }

    private static List<Map<String, Object>> toView(List<HealthIndicator.HealthResult> results) {
        List<Map<String, Object>> out = new ArrayList<Map<String, Object>>();
        for (HealthIndicator.HealthResult r : results) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("name", r.name);
            m.put("status", r.status);
            m.put("costMs", r.costMs);
            m.put("details", r.details);
            out.add(m);
        }
        return out;
    }

    public long uptimeMs() {
        return System.currentTimeMillis() - startMs;
    }

    /** 探针名单，给 /ops/state 用 */
    public List<String> names() {
        List<String> out = new ArrayList<String>();
        for (HealthIndicator i : indicators) {
            out.add(i.name());
        }
        return out;
    }
}
