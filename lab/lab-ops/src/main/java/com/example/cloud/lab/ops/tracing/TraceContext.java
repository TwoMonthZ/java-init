package com.example.cloud.lab.ops.tracing;

import java.util.Random;

/**
 * Trace 的<b>线程级持有者</b>：把当前线程正在处理的 Trace 放进 {@link ThreadLocal}。
 *
 * <p><b>为什么用 ThreadLocal 而不是方法参数一路传</b>：一个请求要穿过 Filter → Controller
 * → Service → DAO → 各种工具类，如果 traceId 靠参数传，每一层签名都得加一个 TraceContext 参数，
 * 侵入性极大。ThreadLocal 让「当前请求的上下文」变成隐式可得的——
 * 这正是 MDC、Spring 的 {@code RequestContextHolder}、Spring Security 的
 * {@code SecurityContextHolder} 用的同一套手法。</p>
 *
 * <p><b>ThreadLocal 的三个致命坑（本实验会让你亲眼看到）</b>：
 * <ol>
 *   <li><b>{@code InheritableThreadLocal} 也救不了线程池</b>：它只在 {@code new Thread()}
 *       那一刻复制一次。Tomcat / 业务线程池的线程是复用的，创建时父线程早就不是
 *       正在处理请求的那个线程了，复制过去的 traceId 是<b>上一个请求</b>的。</li>
 *   <li><b>不 remove 就内存泄漏 + 串号</b>：线程池里的线程活多久，它的 ThreadLocal 引用就活多久；
 *       更糟的是下一个请求复用这条线程时，如果代码路径没重新 set，
 *       就会读到上一个请求的 traceId——日志里两个不相干的请求串在一起，
 *       排查时会被引到完全错误的方向。所以 {@link TraceFilter} 的 finally 里必须 remove()。</li>
 *   <li><b>跨线程一定丢</b>：{@code @Async}、{@code CompletableFuture.supplyAsync}、
 *       手动 new Thread 拿到的都是另一个线程的 ThreadLocal，默认是空的。
 *       解决办法只有两个：手动把上下文<b>捕获-恢复</b>（{@link Tracer#wrap(Runnable)}），
 *       或者用阿里 TransmittableThreadLocal / Spring 的 {@code TaskDecorator} 做自动装饰。</li>
 * </ol></p>
 */
public final class TraceContext {

    private static final ThreadLocal<Trace> HOLDER = new ThreadLocal<Trace>();

    /** 随机源只用于生成 ID，不参与业务逻辑，ThreadLocalRandom 就够；这里用 Random 兼容 Java 8 的静态方法 */
    private static final Random RANDOM = new Random();

    private TraceContext() {
    }

    public static Trace current() {
        return HOLDER.get();
    }

    /** 设置当前线程的 trace；传 null 等价于 clear() */
    public static void set(Trace trace) {
        if (trace == null) {
            HOLDER.remove();
        } else {
            HOLDER.set(trace);
        }
    }

    /**
     * <b>必须调用</b>：Filter 的 finally 里、线程池任务结束时。
     * 见类注释坑 2。
     */
    public static void clear() {
        HOLDER.remove();
    }

    /** 便捷方法：拿当前 traceId，没有就返回 "-"（日志里占位，避免 null 打印成 "null"） */
    public static String currentTraceId() {
        Trace t = HOLDER.get();
        return t == null || t.traceId == null ? "-" : t.traceId;
    }

    public static String currentSpanId() {
        Trace t = HOLDER.get();
        return t == null || t.spanId == null ? "-" : t.spanId;
    }

    /**
     * 生成 32 位 hex traceId。
     *
     * <p>真实实现（如 Zipkin 的 Brave）用的是 {@code SecureRandom} 或 XorShift 保证
     * 100ns 内不重复；这里用 {@code Random} 是因为两个线程撞 2^128 空间的概率可以忽略，
     * 而 SecureRandom 在高 QPS 下反而可能成为瓶颈（它会阻塞取熵）。</p>
     */
    public static String randomTraceId() {
        return hex(16);
    }

    /** 生成 16 位 hex spanId */
    public static String randomSpanId() {
        return hex(8);
    }

    private static String hex(int bytes) {
        StringBuilder sb = new StringBuilder(bytes * 2);
        for (int i = 0; i < bytes; i++) {
            int v = RANDOM.nextInt(256);
            if (i == 0 && v == 0) {
                // 规范要求 traceId/spanId 不能全 0（全 0 表示「无效 / 未采样」）
                v = 1;
            }
            if (v < 16) {
                sb.append('0');
            }
            sb.append(Integer.toHexString(v));
        }
        return sb.toString();
    }

    /**
     * 构造 W3C Trace Context 的 {@code traceparent} 头值。
     *
     * <pre>
     * 00-4bf92f3577b34da6a3ce929d0e0e4736-00f067aa0ba902b7-01
     * │  │                                │                │
     * │  │                                │                └─ flags：01=sampled
     * │  │                                └────────────────── parent-id（即调用方的 spanId）
     * │  └─────────────────────────────────────────────────── trace-id（32 hex）
     * └────────────────────────────────────────────────────── version 00
     * </pre>
     *
     * <p>注意：<b>跨进程传递的本质就是把 header 透传下去</b>。服务之间能连成一条链路，
     * 不是因为有什么魔法，而是因为每一跳都：
     * ① 从入站 header 里读 traceId；② 把它塞进出站 header；③ 把自己的 spanId 作为
     * 下一跳的 parentId。SkyWalking / Zipkin / Jaeger 在这一层做的事情完全一样，
     * 区别只是用 HTTP header、gRPC metadata 还是 MQ message 属性承载。</p>
     *
     * @param traceId 32 hex
     * @param spanId  16 hex，当前服务的 span
     * @param sampled 是否采样（0=不采样，1=采样）
     */
    public static String traceparent(String traceId, String spanId, boolean sampled) {
        String t = traceId == null ? randomTraceId() : traceId;
        String s = spanId == null ? randomSpanId() : spanId;
        return "00-" + t + "-" + s + "-" + (sampled ? "01" : "00");
    }

    /**
     * 解析 {@code traceparent}，返回 {@code [traceId, spanId]}；格式不对返回 null。
     *
     * <p>解析必须<b>宽容</b>：任何不符合规范的输入都应该被当成「没有上下文」并新建一条链路，
     * 绝不能抛异常。一个坏 header 不能把请求打挂——这是所有中间件的默认姿态。</p>
     */
    public static String[] parseTraceparent(String header) {
        if (header == null) {
            return null;
        }
        String[] parts = header.trim().split("-");
        if (parts.length != 4) {
            return null;
        }
        if (!"00".equals(parts[0])) {
            return null;
        }
        if (parts[1].length() != 32 || parts[2].length() != 16) {
            return null;
        }
        if (!isHex(parts[1]) || !isHex(parts[2])) {
            return null;
        }
        return new String[]{parts[1], parts[2]};
    }

    private static boolean isHex(String s) {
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
