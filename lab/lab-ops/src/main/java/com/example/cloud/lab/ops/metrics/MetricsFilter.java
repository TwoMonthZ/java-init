package com.example.cloud.lab.ops.metrics;

import com.example.cloud.lab.ops.tracing.Trace;
import com.example.cloud.lab.ops.tracing.TraceContext;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

import javax.servlet.Filter;
import javax.servlet.FilterChain;
import javax.servlet.ServletException;
import javax.servlet.ServletRequest;
import javax.servlet.ServletResponse;
import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * 自动埋点过滤器：每个 HTTP 请求结束前，记两个指标。
 *
 * <pre>
 * http_requests_total{path="/ops/metrics", status="200"}        Counter  一共成功多少次
 * http_request_duration_ms{path="/ops/metrics"}                 Histogram 耗时分布（桶）
 * http_request_duration_ms{path="/ops/metrics"}                 Timer     P50/P90/P99（页面用）
 * </pre>
 *
 * <p><b>这就是 Spring Boot Actuator 的 {@code http.server.requests} 在做的事</b>：
 * 一个 {@code OncePerRequestFilter} + 一个 MeterRegistry。区别只在于它埋得更细
 * （method、uri、outcome、exception 四组标签）并且能导出到多种后端。</p>
 *
 * <p><b>三个必须踩过的坑</b>：
 * <ol>
 *   <li><b>必须在 finally 里记录</b>：业务抛异常时也要记一条（status 会是 500），
 *       否则「出错的请求」在指标里完全消失，你会看到 QPS 掉了一半却不知道去哪了。</li>
 *   <li><b>计时用 nanoTime 差值</b>，不能用 {@code currentTimeMillis()}：后者会被
 *       NTP 校时往回拨，算出负耗时的 Timer 会把分位数污染成 0。</li>
 *   <li><b>path 标签必须低基数</b>：拿 {@code request.getRequestURI()} 直接当标签，
 *       RESTful 风格接口 {@code /order/123}、{@code /order/124} 就爆炸了。
 *       本类用 {@link #normalizePath(String)} 把路径段里的数字 / 长 ID 折叠成 {@code {id}}，
 *       并且用 {@code MAX_PATHS} 做了兜底——超过就统一记成 {@code _other}。
 *       这一条是 Prometheus 运维里最常见的线上事故。</li>
 * </ol></p>
 *
 * <p>{@code @Order(20)}：在 {@code TraceFilter}（10）之后执行，这样埋点时 traceId 已经在
 * ThreadLocal 里，可以给指标日志带上（本实验只在 trace tag 里用，不给指标加 traceId 标签——
 * 那会立刻造成基数爆炸）。</p>
 */
@Component
@Order(20)
public class MetricsFilter implements Filter {

    /** 最多跟踪多少个不同的 path。超过就折叠成 _other，防止基数爆炸。 */
    private static final int MAX_PATHS = 200;

    private final MetricsRegistry registry;
    /** 已见过的 path 集合，用于快速判断是否超限 */
    private final Map<String, Boolean> seenPaths = new ConcurrentHashMap<String, Boolean>();
    private final AtomicLong droppedPaths = new AtomicLong(0L);

    public MetricsFilter(MetricsRegistry registry) {
        this.registry = registry;
        registry.describe("http_requests_total", "HTTP 请求总数（按路由模板与状态码分组）");
        registry.describe("http_request_duration_ms", "HTTP 请求耗时分布（毫秒）");
    }

    @Override
    public void doFilter(ServletRequest request, ServletResponse response, FilterChain chain)
            throws IOException, ServletException {
        if (!(request instanceof HttpServletRequest) || !(response instanceof HttpServletResponse)) {
            chain.doFilter(request, response);
            return;
        }
        HttpServletRequest req = (HttpServletRequest) request;
        HttpServletResponse resp = (HttpServletResponse) response;
        String path = normalizePath(req.getRequestURI());
        long startNanos = System.nanoTime();
        boolean failed = false;
        try {
            chain.doFilter(request, response);
        } catch (IOException e) {
            failed = true;
            throw e;
        } catch (ServletException e) {
            failed = true;
            throw e;
        } catch (RuntimeException e) {
            failed = true;
            throw e;
        } finally {
            // 关键：一定要在 finally 里记。抛异常的请求同样是「发生过的请求」。
            long costMs = (System.nanoTime() - startNanos) / 1_000_000L;
            int status = failed ? 500 : resp.getStatus();
            try {
                record(path, status, costMs, startNanos);
            } catch (RuntimeException ignore) {
                // 埋点永远不能反过来影响业务：指标记不上就丢，不能把正常响应变成 500
            }
        }
    }

    private void record(String rawPath, int status, long costMs, long startNanos) {
        // 先过基数护栏：path 种类超过 MAX_PATHS 之后统一折叠成 _other，
        // 保证任何情况下时间序列条数都有上界（这是 Prometheus 运维的硬约束）。
        String path = guardCardinality(rawPath);
        registry.counter("http_requests_total", MetricsRegistry.labels(
                "path", path, "status", String.valueOf(status))).inc();
        registry.histogram("http_request_duration_ms", MetricsRegistry.labels("path", path))
                .observe(costMs);
        // 全量 Timer（不分 status）：页面看整体延迟趋势用
        registry.timer("http_request_duration_ms", MetricsRegistry.labels("path", path))
                .record(System.nanoTime() - startNanos);
        if (status >= 500) {
            registry.counter("http_requests_errors_total", MetricsRegistry.labels("path", path)).inc();
        }
        // 顺带把 traceId 塞进 span tag，排查时能对上（不加进指标标签，见类注释坑 3）
        Trace t = TraceContext.current();
        if (t != null) {
            t.tag("http.status", String.valueOf(status));
        }
    }

    /**
     * 路径归一化：把数字段和疑似 ID 段替换成 {@code {id}}。
     *
     * <pre>
     * /ops/deploy/scripts/start-service.sh   -> /ops/deploy/scripts/{file}
     * /order/12345                            -> /order/{id}
     * /user/550e8400-e29b-41d4-a716-446655440000 -> /user/{id}
     * </pre>
     *
     * <p>真实项目里更稳的做法是请 Spring 给出「路由模板」而不是自己猜：
     * {@code HandlerMapping.BEST_MATCHING_PATTERN_ATTRIBUTE}（在 filter 里拿不到，
     * 因为它要等 DispatcherServlet 匹配完；用 {@code HandlerInterceptor} 才能拿到）。
     * 这正是 Actuator 用 {@code WebMvcTagsProvider} 而不是靠字符串猜的原因。</p>
     */
    static String normalizePath(String uri) {
        if (uri == null || uri.isEmpty()) {
            return "/";
        }
        // 去掉 query 和结尾斜杠
        int q = uri.indexOf('?');
        if (q >= 0) {
            uri = uri.substring(0, q);
        }
        String[] segs = uri.split("/");
        StringBuilder sb = new StringBuilder(uri.length());
        for (int i = 0; i < segs.length; i++) {
            String seg = segs[i];
            if (seg.isEmpty()) {
                continue;
            }
            sb.append('/');
            if (isDynamic(seg)) {
                sb.append("{id}");
            } else {
                sb.append(seg);
            }
        }
        String out = sb.length() == 0 ? "/" : sb.toString();
        if (out.length() > 120) {
            out = out.substring(0, 120) + "…";
        }
        return out;
    }

    /** 纯数字、UUID、超长串都视为动态段 */
    private static boolean isDynamic(String seg) {
        if (seg.isEmpty()) {
            return false;
        }
        boolean allDigit = true;
        for (int i = 0; i < seg.length(); i++) {
            char c = seg.charAt(i);
            if (c < '0' || c > '9') {
                allDigit = false;
                break;
            }
        }
        if (allDigit) {
            return true;
        }
        if (seg.length() >= 32) {
            return true;
        }
        return seg.length() == 36 && seg.indexOf('-') == 8;
    }

    /** 基数护栏：path 种类超限时统一折叠，见类注释坑 3 */
    String guardCardinality(String path) {
        if (seenPaths.containsKey(path)) {
            return path;
        }
        if (seenPaths.size() >= MAX_PATHS) {
            droppedPaths.incrementAndGet();
            return "_other";
        }
        seenPaths.put(path, Boolean.TRUE);
        return path;
    }

    public long droppedPathCount() {
        return droppedPaths.get();
    }
}
