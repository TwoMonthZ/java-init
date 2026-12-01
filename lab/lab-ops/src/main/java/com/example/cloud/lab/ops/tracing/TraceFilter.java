package com.example.cloud.lab.ops.tracing;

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

/**
 * 链路入口过滤器：<b>一条请求的 trace 从这里诞生，也在这里销毁</b>。
 *
 * <p>完整生命周期（顺序就是代码里的顺序）：
 * <ol>
 *   <li>读入站 header {@code X-Trace-Id} / {@code traceparent}。有就复用——
 *       这样上游（网关或另一个服务）发起的链路能连上；没有就新建一条链路。</li>
 *   <li>创建入口 span，塞进 {@link TraceContext}（ThreadLocal）。之后整条调用栈上
 *       任何位置 {@code TraceContext.current()} 都能拿到 traceId。</li>
 *   <li>把 traceId 写回响应头 {@code X-Trace-Id}。用户报障时截图/贴 curl 响应
 *       就能直接给出 traceId，这是排查效率最高的一步——<b>别省这个响应头</b>。</li>
 *   <li><b>finally 里 clear()</b>，见下面的大坑说明。</li>
 * </ol></p>
 *
 * <p><b>为什么 finally 里必须 remove()（本类最重要的一行）</b>：
 * Tomcat 用线程池处理请求，一条线程处理完请求 A 后不会销毁，而是回去接请求 B。
 * {@link ThreadLocal} 的值挂在线程对象上，<b>线程不销毁它就一直活着</b>。后果有两个：
 * <ul>
 *   <li><b>内存泄漏</b>：Trace 对象（含 tags Map）被线程的 ThreadLocalMap 强引用，
 *       GC 回收不掉；如果 Trace 里还引用着 Request/Response 之类的大对象，泄漏更明显。</li>
 *   <li><b>串号（更致命）</b>：如果请求 B 的代码路径没走到 set()（比如被别的 filter 短路、
 *       或者是个 {@code @Async} 线程复用），它读到的就是<b>请求 A 的 traceId</b>。
 *       日志里两段不相干的调用被串成一条链路，排查时会被引向完全错误的方向——
 *       这比没日志更坏。</li>
 * </ul>
 * 所以：<b>凡是 set 进 ThreadLocal 的东西，都必须在同一线程的 finally 里 remove</b>。
 * 这条规则对 MDC、{@code RequestContextHolder}、{@code SecurityContextHolder} 一样成立。</p>
 *
 * <p>{@code @Order(1)}：必须比 {@code MetricsFilter}(20) 更早，否则埋点时 traceId 还不存在。</p>
 */
@Component
@Order(1)
public class TraceFilter implements Filter {

    /** 跨服务透传用的头名。SkyWalking 用 sw8，Jaeger 用 uber-trace-id，我们用最常见的 X-Trace-Id */
    public static final String HEADER_TRACE_ID = "X-Trace-Id";
    /** 父 span 头：上游把自己的 spanId 传下来，我们据此把本服务的 span 挂成它的子节点 */
    public static final String HEADER_PARENT_SPAN = "X-Span-Id";
    /** W3C 标准头，格式 00-{traceId}-{spanId}-{flags} */
    public static final String HEADER_TRACEPARENT = "traceparent";

    private final SpanCollector collector;

    public TraceFilter(SpanCollector collector) {
        this.collector = collector;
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

        // 1) 解析上游上下文。优先级：traceparent（W3C 标准）> X-Trace-Id（自定义，更直观）
        String traceId = null;
        String parentSpanId = null;
        String tp = req.getHeader(HEADER_TRACEPARENT);
        String[] parsed = TraceContext.parseTraceparent(tp);
        if (parsed != null) {
            traceId = parsed[0];
            parentSpanId = parsed[1];
        }
        if (traceId == null) {
            String h = req.getHeader(HEADER_TRACE_ID);
            // 只接受 16~64 位 hex：外部头是不可信输入，随便一个长字符串就能把我们的日志撑爆
            if (isPlausibleTraceId(h)) {
                traceId = h.trim().toLowerCase();
            }
        }
        if (traceId == null) {
            traceId = TraceContext.randomTraceId();
        }
        if (parentSpanId == null) {
            parentSpanId = req.getHeader(HEADER_PARENT_SPAN);
        }

        // 2) 建入口 span 并放进 ThreadLocal
        Trace span = new Trace(traceId, TraceContext.randomSpanId(), parentSpanId,
                req.getMethod() + " " + req.getRequestURI());
        span.tag("http.method", req.getMethod())
                .tag("http.path", req.getRequestURI())
                .tag("service", "lab-ops")
                .tag("thread", Thread.currentThread().getName());
        TraceContext.set(span);
        long startNanos = System.nanoTime();

        // 3) 回写响应头，让调用方也能拿到 traceId
        resp.setHeader(HEADER_TRACE_ID, traceId);
        resp.setHeader(HEADER_PARENT_SPAN, span.spanId);

        try {
            chain.doFilter(request, response);
        } finally {
            // 4) 收尾：记入口 span 的耗时，然后【必须】清掉 ThreadLocal
            long costMs = (System.nanoTime() - startNanos) / 1_000_000L;
            span.tag("http.status", String.valueOf(resp.getStatus()))
                    .tag("duration.ms", String.valueOf(costMs));
            collector.add(span.toMap(), costMs);
            // ★ 本类最关键的一行：不 remove 会泄漏 + 串号，见类注释
            TraceContext.clear();
        }
    }

    /** 校验外部传入的 traceId：长度合理且全是 hex，否则视为没有 */
    private static boolean isPlausibleTraceId(String h) {
        if (h == null) {
            return false;
        }
        String s = h.trim();
        if (s.length() < 16 || s.length() > 64) {
            return false;
        }
        for (int i = 0; i < s.length(); i++) {
            char c = s.charAt(i);
            boolean ok = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'f') || (c >= 'A' && c <= 'F');
            if (!ok) {
                return false;
            }
        }
        return true;
    }
}
