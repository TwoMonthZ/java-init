package com.example.cloud.lab.ops.logging;

import com.example.cloud.lab.ops.config.OpsProperties;
import com.example.cloud.lab.ops.tracing.Trace;
import com.example.cloud.lab.ops.tracing.TraceContext;
import com.example.cloud.platform.common.api.ApiResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.ThreadFactory;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 日志实验的 HTTP 入口（{@code /ops/log/**}）。
 *
 * <p>三个接口对应三件事：<b>怎么打</b>（/demo）、<b>打出来什么样</b>（/recent）、
 * <b>框架层的 MDC 是怎么帮你的、它的边界在哪</b>（/mdc）。</p>
 *
 * <p><b>MDC（Mapped Diagnostic Context）是什么</b>：
 * SLF4J / Logback 提供的一个 {@code ThreadLocal<Map<String,String>>}。你把
 * {@code MDC.put("traceId", x)} 放进去，然后在 logback.xml 的 pattern 里写
 * {@code %X{traceId}}，框架就会自动给每条日志加上这个字段——
 * <b>业务代码不用每行都拼 traceId</b>。这是 Spring Cloud Sleuth / SkyWalking
 * 让「日志自带链路 ID」的实现方式。</p>
 *
 * <p><b>但它有两个必须知道的限制</b>：
 * <ol>
 *   <li><b>MDC 也是 ThreadLocal，跨线程一样会丢</b>。{@code @Async}、线程池、
 *       {@code CompletableFuture} 里的日志，{@code %X{traceId}} 会打印成空。
 *       解决办法同样是「提交时捕获、执行时恢复」（Spring 的 {@code TaskDecorator}
 *       正是为此存在，Sleuth 会帮你装饰线程池，所以很多人「用了 Sleuth 就好了」，
 *       其实是 Sleuth 替你做了这件事）。</li>
 *   <li><b>必须 {@code MDC.clear()} / {@code MDC.remove()}</b>。跟 TraceContext 一样，
 *       线程池复用线程时不清理，下一个请求的日志会带上上一个请求的 traceId。
 *       Sleuth 在 filter 的 finally 里清，这就是为什么「自己 put 了忘了清」的 bug
 *       表现为「偶发串号」而不是稳定报错。</li>
 * </ol></p>
 */
@RestController
@RequestMapping("/ops/log")
public class LogController {

    private static final Logger LOG = LoggerFactory.getLogger(LogController.class);

    private final StructuredLogger structuredLogger;
    private final OpsProperties props;

    /** 演示 MDC 跨线程丢失用的线程池 */
    private final ExecutorService pool;

    public LogController(StructuredLogger structuredLogger, OpsProperties props) {
        this.structuredLogger = structuredLogger;
        this.props = props;
        final AtomicInteger seq = new AtomicInteger(0);
        this.pool = Executors.newFixedThreadPool(2, new ThreadFactory() {
            @Override
            public Thread newThread(Runnable r) {
                Thread t = new Thread(r, "log-demo-pool-" + seq.incrementAndGet());
                t.setDaemon(true);
                return t;
            }
        });
    }

    /**
     * 打一条结构化日志并把它本身返回给页面——
     * 这样你能同时看到「服务端记录的字段」和「真实落地的 JSON 字符串」。
     */
    @PostMapping("/demo")
    public ApiResult<Map<String, Object>> demo(
            @RequestParam(defaultValue = "info") String level,
            @RequestParam(defaultValue = "hello structured logging") String message) {
        Map<String, Object> kv = new LinkedHashMap<String, Object>();
        kv.put("demo", true);
        kv.put("request.message.length", message == null ? 0 : message.length());
        // 注意这里刻意「不」把 message 塞进 kv：msg 与 kv 的职责要分清，
        // 否则 ES 里同一份信息有两份，看板会统计重复。
        Map<String, Object> line = structuredLogger.log(level, message, kv);
        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("line", line);
        data.put("level", StructuredLogger.normalizeLevel(level));
        data.put("raw", com.alibaba.fastjson.JSON.toJSONString(line));
        data.put("note", "msg 放人类可读文本，kv 放可检索字段；traceId/spanId 自动从 ThreadLocal 取。");
        return ApiResult.ok(data).withService(props.getServiceName());
    }

    /** 最近 N 条日志（内存环形缓冲，新的在前） */
    @GetMapping("/recent")
    public ApiResult<Map<String, Object>> recent(@RequestParam(defaultValue = "50") int limit) {
        int lim = limit < 1 ? 50 : (limit > 500 ? 500 : limit);
        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("capacity", structuredLogger.capacity());
        data.put("size", structuredLogger.size());
        data.put("total", structuredLogger.total());
        List<Map<String, Object>> lines = structuredLogger.recent(lim, true);
        data.put("count", lines.size());
        data.put("lines", lines);
        return ApiResult.ok(data).withService(props.getServiceName());
    }

    /**
     * MDC 演示：把 traceId 放进 MDC，然后对比「同线程」与「跨线程」两次读取。
     *
     * <p>本接口会用真实 SLF4J 打一行带 MDC 的日志。要在控制台看到 {@code %X{traceId}} 生效，
     * 需要在 logback 的 pattern 里加 {@code [%X{traceId}]}——本工程的 pattern 是 Spring Boot
     * 默认值（不含 %X），所以这里额外把「pattern 应该怎么写」作为字段返回给页面。</p>
     */
    @GetMapping("/mdc")
    public ApiResult<Map<String, Object>> mdc() {
        Trace t = TraceContext.current();
        String traceId = t == null ? TraceContext.randomTraceId() : t.traceId;
        String spanId = t == null ? TraceContext.randomSpanId() : t.spanId;

        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("traceId", traceId);
        data.put("spanId", spanId);

        // ① 当前线程：放进 MDC 后立刻能读到
        MDC.put("traceId", traceId);
        MDC.put("spanId", spanId);
        try {
            data.put("sameThread", readMdc());

            // ② 跨线程：MDC 是 ThreadLocal，子线程读不到——这正是最常见的「日志丢 traceId」现象
            final Map<String, Object> crossThread = new LinkedHashMap<String, Object>();
            pool.submit(new Runnable() {
                @Override
                public void run() {
                    Map<String, Object> m = readMdc();
                    m.put("threadName", Thread.currentThread().getName());
                    crossThread.putAll(m);
                }
            }).get();

            // ③ 手动把 MDC 复制过去（等价于 TraceContext 的 wrap()）
            final Map<String, Object> propagated = new LinkedHashMap<String, Object>();
            final Map<String, String> captured = MDC.getCopyOfContextMap();
            pool.submit(new Runnable() {
                @Override
                public void run() {
                    if (captured != null) {
                        MDC.setContextMap(captured);
                    }
                    try {
                        Map<String, Object> m = readMdc();
                        m.put("threadName", Thread.currentThread().getName());
                        propagated.putAll(m);
                    } finally {
                        // ★ 子线程同样必须清理：线程池复用，不清理会串到下一个任务
                        MDC.clear();
                    }
                }
            }).get();

            data.put("crossThread", crossThread);
            data.put("propagated", propagated);
            data.put("mdcContextMap", MDC.getCopyOfContextMap());
        } catch (Exception e) {
            data.put("error", e.getClass().getSimpleName() + ": " + e.getMessage());
        } finally {
            // ★ 本线程也必须清理。跟 TraceContext 一样，这是纪律问题不是可选项。
            MDC.clear();
        }

        data.put("userDir", System.getProperty("user.dir"));
        data.put("patternExample",
                "%d{yyyy-MM-dd HH:mm:ss.SSS} %-5level [%thread] [%X{traceId:-},%X{spanId:-}] %logger{36} - %msg%n");
        data.put("lesson", "MDC 也是 ThreadLocal：同线程能读到，线程池里的任务读不到；"
                + "必须 put 之后在 finally 里 clear，否则线程复用会导致日志串号。"
                + "Spring Cloud Sleuth 就是靠自动装饰线程池 + filter 里 clear 做到「日志自带 traceId」的。");
        data.put("warning", "MDC 里只放 ID 和枚举这类短值。放用户输入会导致日志注入（换行伪造日志行）。");
        // 真实打一行，验证 pattern 里若配了 %X 就能看到 traceId
        LOG.info("MDC demo executed, traceId={} (this line is plain slf4j, not structured)", traceId);
        return ApiResult.ok(data).withService(props.getServiceName());
    }

    /** 读当前线程的 MDC，null 安全 */
    private static Map<String, Object> readMdc() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        String tid = MDC.get("traceId");
        String sid = MDC.get("spanId");
        m.put("traceId", tid == null ? "-" : tid);
        m.put("spanId", sid == null ? "-" : sid);
        m.put("hasMdc", tid != null);
        return m;
    }
}
