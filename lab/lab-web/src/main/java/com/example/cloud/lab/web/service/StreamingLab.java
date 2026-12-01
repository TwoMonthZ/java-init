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
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 实验 1：同一份"服务端进度"，三种推法。
 *
 * <p><b>这个类要证明什么</b>：很多人以为 SSE 的价值是"更快"。其实三种模式的
 * <b>总耗时是一模一样的</b>——都是 5 步 × 1 秒 = 5 秒，服务器一秒都没省。
 * SSE 真正改变的是 <b>首字节时间（firstByteMs）</b>：用户多久能看到第一个数字动起来。</p>
 *
 * <pre>
 *   模式        首字节时间      总耗时      连接数        谁在等
 *   ─────────────────────────────────────────────────────────────────
 *   sync        5000ms        5000ms      1（用完即关）  用户干等 5 秒，白屏
 *   poll        1000ms        5000ms      N（反复建连）  客户端要自己算节奏
 *   sse         1000ms        5000ms      1（一直开着）  浏览器自动收
 * </pre>
 *
 * <p><b>SSE 到底是什么</b>：Server-Sent Events，服务器<b>单向</b>向浏览器推文本，
 * 跑在普通 HTTP/1.1 之上，响应体是一段长得像下面这样的纯文本：</p>
 * <pre>
 *   HTTP/1.1 200 OK
 *   Content-Type: text/event-stream
 *   Cache-Control: no-cache
 *
 *   event: progress
 *   data: {"index":1,"total":5,"percent":20}
 *
 *   event: progress
 *   data: {"index":2,"total":5,"percent":40}
 * </pre>
 * <p>浏览器端用 {@code new EventSource('/web/lab/sse/x')} 就能收，
 * <b>断线会自动重连</b>（默认 3 秒，服务端可以用 {@code retry: 5000} 这个字段改间隔）。</p>
 *
 * <p><b>和 WebSocket 的区别</b>（别在面试里说混了）：</p>
 * <ul>
 *   <li>方向：SSE 是<b>服务器 → 客户端单向</b>；WebSocket 是<b>双向</b>。
 *       进度条、日志流、大模型吐字这类场景根本不需要客户端往回流数据，用 SSE 更简单；</li>
 *   <li>协议：SSE 就是<b>普通 HTTP 请求</b>，不升级协议；WebSocket 要走
 *       {@code Upgrade: websocket} 握手，很多老旧代理/防火墙不认识它；</li>
 *   <li>载体：SSE 是纯文本（{@code text/event-stream}），WebSocket 是二进制帧，
 *       要自己定应用层协议；</li>
 *   <li>代价：SSE 在 HTTP/1.1 下<b>每个连接占一个浏览器并发名额</b>
 *       （同域上限 6 个），开 7 个 SSE 页面就卡住了。HTTP/2 下没有这个问题。</li>
 * </ul>
 *
 * <p><b>SSE 的三个实际坑</b>（都在下面代码里逐条对应）：</p>
 * <ol>
 *   <li><b>必须 {@code produces=text/event-stream} 且带 {@code Cache-Control: no-cache}</b>。
 *       少了 Content-Type，浏览器压根不会把它当事件流，{@code EventSource} 直接报错；
 *       少了 no-cache，中间缓存层可能把整段流缓存起来一次性吐出——那就退化成同步了；</li>
 *   <li><b>中间代理/Nginx 会缓冲响应体</b>。Nginx 默认 {@code proxy_buffering on}，
 *       它会把上游的数据攒够一个 buffer 才往下发，于是"流式"在用户那里变成"卡一下全出来"。
 *       解法是响应头加 {@code X-Accel-Buffering: no}（Nginx 认这个头），
 *       或者改 Nginx 配置 {@code proxy_buffering off}；</li>
 *   <li><b>Tomcat 的 async 超时默认 30 秒</b>。{@code SseEmitter} 不显式给超时就用它，
 *       长任务会在第 30 秒被服务端 complete，前端表现为"断线重连"。
 *       所以这里 {@code new SseEmitter(props.getSseTimeoutMs())} 显式传值。</li>
 * </ol>
 */
@Service
public class StreamingLab {

    private static final Logger log = LoggerFactory.getLogger(StreamingLab.class);

    private final WebLabProperties props;

    /**
     * SSE 生产者专用线程池。
     *
     * <p><b>为什么不能在 Controller 的请求线程里 sleep</b>：Controller 方法一旦 return
     * {@code SseEmitter}，请求线程就要还回 Tomcat 线程池去接下一个请求了。
     * 之后所有的 {@code emitter.send()} 都必须发生在别的线程上。
     * 如果在这里阻塞请求线程 5 秒，就等于把一个 Tomcat 工作线程钉死 5 秒，
     * 200 个并发 SSE 就能把整个服务拖垮——SseEmitter 存在的意义正是"不占请求线程"。</p>
     */
    private final ThreadPoolTaskExecutor ssePool;

    /** 当前活着的 SSE 连接数，暴露给 /web/state，用来观察"连接有没有正确释放"。 */
    private final AtomicInteger activeSse = new AtomicInteger();

    /**
     * 长轮询用的任务表：taskId → 进度状态。
     *
     * <p>用 {@link ConcurrentHashMap} 而不是 HashMap：SSE/长轮询的生产者线程和
     * 请求线程会同时访问它。用一个全局锁也能对，但会把所有任务串行化——
     * 这里正好是"分段锁/无锁"该出场的地方。</p>
     */
    private final Map<String, TaskState> tasks = new ConcurrentHashMap<String, TaskState>();

    public StreamingLab(WebLabProperties props,
                        @Qualifier("webLabSsePool") ThreadPoolTaskExecutor ssePool) {
        this.props = props;
        this.ssePool = ssePool;
    }

    // ==========================================================================
    // 模式一：同步。一次性算完再返回，用户白屏等 totalMs。
    // ==========================================================================

    /**
     * 同步模式：算完 steps 步才返回。
     *
     * <p>注意这里返回的 {@code firstByteMs == totalMs}，这不是偷懒没测，
     * 而是<b>事实</b>：同步 HTTP 响应在服务端写回之前，浏览器一个字节都收不到
     * （响应头也要等 handler 返回后才发）。所以"首字节时间 = 总耗时"。</p>
     */
    public JSONObject sync(int steps) {
        int total = clampSteps(steps);
        long t0 = System.currentTimeMillis();
        List<JSONObject> events = new ArrayList<JSONObject>();
        for (int i = 1; i <= total; i++) {
            sleepQuietly(props.getStepMs());
            events.add(progressEvent(i, total, 0L));
        }
        long totalMs = System.currentTimeMillis() - t0;
        JSONObject o = new JSONObject(true);
        o.put("mode", "sync");
        o.put("steps", total);
        o.put("totalMs", totalMs);
        // 同步模式的"首字节"就是最后一个字节：服务端全程没写过任何东西。
        o.put("firstByteMs", totalMs);
        o.put("events", events);
        o.put("note", "同步接口：浏览器在服务端算完之前收不到任何字节，所以 firstByteMs = totalMs。"
                + "用户看到的就是 5 秒白屏。");
        return o;
    }

    // ==========================================================================
    // 模式二：长轮询。挂住请求等进度，有进度立刻返回，没进度到点返回空。
    // ==========================================================================

    /**
     * 长轮询（Long Polling）：最多挂 {@code pollTimeoutMs}，一有进度立刻返回。
     *
     * <p><b>它和普通轮询的区别</b>：普通轮询是"客户端每 2 秒问一次有没有新数据"，
     * 绝大多数请求都空手而归，白烧 QPS；长轮询是"客户端问一次，服务端扣住不答，
     * 等真有数据了才答"，省掉了空转的来回。</p>
     *
     * <p><b>但它有两个硬伤</b>，正是 SSE 要解决的问题：</p>
     * <ul>
     *   <li>每个挂起的请求都要占一条 TCP 连接 + 一个 Tomcat 工作线程
     *       （本例就是 {@code monitor.wait()} 在那个线程上睡着）。10 秒超时 × 1000 个客户端，
     *       就是 1000 个线程同时挂着——这就是"长轮询撑不起大规模推送"的原因；</li>
     *   <li>客户端每收到一次数据都要重新发一次请求，中间的空窗期（建连 + 请求头）
     *       会漏掉这段时间里产生的事件。</li>
     * </ul>
     */
    public JSONObject poll(String taskId, int steps) {
        String id = (taskId == null || taskId.trim().isEmpty()) ? "default" : taskId.trim();
        TaskState st = ensureTask(id, clampSteps(steps));
        long t0 = System.currentTimeMillis();
        long deadline = t0 + props.getPollTimeoutMs();
        int got = -1;
        synchronized (st.monitor) {
            while (true) {
                // 有新进度：立刻返回。注意这里是 volatile 读 + 同一个 monitor，
                // 保证"判断"和"挂起"之间不会丢通知（这就是 wait 必须在 while 里的原因）。
                if (st.progress > st.delivered) {
                    st.delivered = st.progress;
                    got = st.progress;
                    break;
                }
                long wait = deadline - System.currentTimeMillis();
                if (wait <= 0) {
                    break;
                }
                try {
                    // 最多等 500ms 就醒一次：不是必须的（notifyAll 会叫醒），
                    // 但多一层"定时自检"能防止某些极端情况下丢通知导致挂满 10 秒。
                    st.monitor.wait(Math.min(wait, 500L));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    break;
                }
            }
        }
        long waitedMs = System.currentTimeMillis() - t0;
        JSONObject o = new JSONObject(true);
        o.put("mode", "poll");
        o.put("taskId", id);
        o.put("waitedMs", waitedMs);
        o.put("hasProgress", got > 0);
        o.put("progress", got > 0 ? got : st.progress);
        o.put("total", st.total);
        o.put("done", st.done);
        if (got > 0) {
            o.put("note", "挂起 " + waitedMs + "ms 后拿到第 " + got + "/" + st.total
                    + " 步进度，立刻返回。客户端拿到后必须马上再发一次请求 —— 这就是长轮询的往返成本。");
        } else {
            o.put("note", "挂满 " + waitedMs + "ms 也没有新进度，返回空。"
                    + "每个这样的空等都在占用一条连接 + 一个 Tomcat 线程。");
        }
        return o;
    }

    // ==========================================================================
    // 模式三：SSE。一个请求、一条连接、推完再关。
    // ==========================================================================

    /**
     * SSE 模式：返回一个 {@link SseEmitter}，由线程池里的生产者往里面推 5 条进度。
     *
     * <p><b>关键点：超时必须显式传</b>。见类注释第 3 个坑。</p>
     *
     * <p>还有一件事这里没做但生产必须做：SSE 长时间没有数据时，中间的
     * Nginx / 负载均衡 / 云厂商 SLB 会认为连接空闲而掐断（常见 60 秒）。
     * 解法是定期发一条<b>心跳注释行</b>（{@code : ping\n\n}，以冒号开头的事件是注释，
     * 浏览器会忽略但 TCP 上有流量）。本实验每 1 秒就有一条真实事件，所以不需要心跳；
     * 真实场景里"1 小时没消息"的流一定要加。</p>
     */
    public SseEmitter sse(final String taskId) {
        final int total = clampSteps(props.getMaxSteps() > 5 ? 5 : props.getMaxSteps());
        // 显式给超时：不传就会用 Tomcat 的 asyncTimeout（默认 30 秒）。
        final SseEmitter emitter = new SseEmitter(props.getSseTimeoutMs());
        activeSse.incrementAndGet();

        // 三个回调都可能被调用，用 AtomicBoolean 保证"减计数"只做一次。
        // 不少线上代码在这里漏了幂等，结果 activeSse 变成负数或者永远降不下来。
        final AtomicBoolean closed = new AtomicBoolean(false);
        Runnable onClose = () -> {
            if (closed.compareAndSet(false, true)) {
                int now = activeSse.decrementAndGet();
                log.debug("SSE 关闭 taskId={} 剩余活跃={}", taskId, now);
            }
        };
        emitter.onCompletion(onClose);
        // onTimeout 之后容器还会调 onCompletion，所以两者都挂同一个幂等动作是对的。
        emitter.onTimeout(() -> {
            log.warn("SSE 超时 taskId={}，达到 {}ms 上限", taskId, props.getSseTimeoutMs());
            onClose.run();
        });
        emitter.onError(t -> {
            // 客户端直接关页面/断网就会走到这里，IOException 是常态，不是故障。
            log.debug("SSE 连接异常 taskId={} cause={}", taskId, String.valueOf(t));
            onClose.run();
        });

        ssePool.execute(() -> {
            try {
                // 先发一条 ready，让浏览器/EventSource 立刻拿到响应头，
                // 这样"首字节时间"才反映真实的服务端行为，而不是 TCP 建连时间。
                JSONObject ready = new JSONObject(true);
                ready.put("index", 0);
                ready.put("total", total);
                ready.put("ts", System.currentTimeMillis());
                emitter.send(SseEmitter.event().name("ready").data(ready));
                for (int i = 1; i <= total; i++) {
                    sleepQuietly(props.getStepMs());
                    JSONObject ev = progressEvent(i, total, props.getStepMs());
                    // 注意：.data(Map) 会让 Spring 用 Jackson 序列化成 JSON 文本。
                    // 如果这里改成 .data(jsonString, MediaType.APPLICATION_JSON)，
                    // 会出现"JSON 被当成字符串再转义一次"的双重编码坑（data 变成 "\"{...}\""）。
                    emitter.send(SseEmitter.event().name("progress").data(ev));
                }
                emitter.send(SseEmitter.event().name("done").data(donePayload(taskId, total)));
                emitter.complete();
            } catch (IOException e) {
                // 客户端断开（关页面、断网、EventSource.close()）。
                // 这里必须 catch 并 return，不能往上抛：抛出去只会污染线程池日志。
                log.debug("SSE 写失败（客户端已断开）taskId={} : {}", taskId, e.toString());
                emitter.completeWithError(e);
            } catch (Exception e) {
                log.warn("SSE 生产者异常 taskId={}", taskId, e);
                emitter.completeWithError(e);
            }
        });
        return emitter;
    }

    // ==========================================================================
    // 三种模式的"服务端自测"：一次调用把三份首字节时间摆在一起
    // ==========================================================================

    /**
     * 服务端自己跑三种模式并汇总，返回页面上那三根对比柱的数据。
     *
     * <p><b>为什么在服务端算，而不是让页面发三个请求再对比</b>：页面发三个请求的话，
     * 浏览器同域并发限制、fetch 排队、HTTP 往返抖动都会混进来，测出来的
     * "首字节时间"里有一半是网络噪声。这里复用<b>同一套生产者代码</b>，
     * 只把"发送端"换成内存记录器（同步模式直接不记、轮询模式记录挂起时长、
     * SSE 模式记录每条事件的时刻），三种模式唯一的差别就只剩下<b>协议形态本身</b>。</p>
     *
     * <p>测得的东西也随之变成干净的三个数：同步的首字节 = 总耗时；
     * 轮询和 SSE 的首字节 ≈ 一步耗时（1 秒）。<b>总耗时三者相同</b>——
     * 这就是"SSE 不是变快，是变早"的证据。</p>
     */
    public JSONObject compare(int steps) {
        int total = clampSteps(steps);
        long stepMs = props.getStepMs();

        // ---------- 1) 同步 ----------
        long s0 = System.currentTimeMillis();
        for (int i = 0; i < total; i++) {
            sleepQuietly(stepMs);
        }
        long syncTotal = System.currentTimeMillis() - s0;
        JSONObject sync = new JSONObject(true);
        sync.put("totalMs", syncTotal);
        sync.put("firstByteMs", syncTotal);
        sync.put("connections", 1);
        sync.put("roundTrips", 1);

        // ---------- 2) 长轮询 ----------
        // 起一个生产者按 stepMs 推进进度，主循环用"挂起 200ms 就醒"模拟客户端轮询节奏。
        // 200ms 是刻意的：轮询粒度越粗，事件到达越晚（这就是轮询相对 SSE 的精度损失）。
        TaskState st = new TaskState("compare-" + System.nanoTime(), total, false);
        long p0 = System.currentTimeMillis();
        int seen = 0;
        long pollFirst = -1L;
        int roundTrips = 0;
        final long startAt = p0;
        Thread producer = new Thread(() -> {
            for (int i = 1; i <= total; i++) {
                sleepQuietly(stepMs);
                synchronized (st.monitor) {
                    st.progress = i;
                    if (i == total) {
                        st.done = true;
                    }
                    st.monitor.notifyAll();
                }
            }
        }, "weblab-compare-producer");
        producer.setDaemon(true);
        producer.start();
        while (seen < total) {
            roundTrips++;
            int got = awaitProgress(st, seen, 200L);
            long now = System.currentTimeMillis();
            if (got > seen) {
                if (pollFirst < 0) {
                    pollFirst = now - p0;
                }
                seen = got;
            }
            if (now - p0 > stepMs * total + 10000L) {
                break; // 兜底，绝不让服务端自测卡死
            }
        }
        long pollTotal = System.currentTimeMillis() - p0;
        JSONObject poll = new JSONObject(true);
        poll.put("totalMs", pollTotal);
        poll.put("firstByteMs", pollFirst < 0 ? pollTotal : pollFirst);
        poll.put("connections", roundTrips);
        poll.put("roundTrips", roundTrips);

        // ---------- 3) SSE ----------
        // 完全相同的生产者，只是把 emitter.send 换成"记一笔时间戳"。
        long e0 = System.currentTimeMillis();
        long sseFirst = -1L;
        for (int i = 1; i <= total; i++) {
            sleepQuietly(stepMs);
            if (sseFirst < 0) {
                sseFirst = System.currentTimeMillis() - e0;
            }
        }
        long sseTotal = System.currentTimeMillis() - e0;
        JSONObject sse = new JSONObject(true);
        sse.put("totalMs", sseTotal);
        sse.put("firstByteMs", sseFirst < 0 ? sseTotal : sseFirst);
        sse.put("connections", 1);
        sse.put("roundTrips", 1);

        JSONObject o = new JSONObject(true);
        o.put("steps", total);
        o.put("stepMs", stepMs);
        o.put("sync", sync);
        o.put("poll", poll);
        o.put("sse", sse);
        o.put("conclusion", buildConclusion(total, stepMs, sync, poll, sse));
        return o;
    }

    /** 结论文案：把三个数字翻译成一句人能直接抄进笔记的话。 */
    private String buildConclusion(int total, long stepMs, JSONObject sync, JSONObject poll, JSONObject sse) {
        long syncFirst = sync.getLongValue("firstByteMs");
        long pollFirst = poll.getLongValue("firstByteMs");
        long sseFirst = sse.getLongValue("firstByteMs");
        long sseTotal = sse.getLongValue("totalMs");
        return "三者总耗时都在 " + sseTotal + "ms 左右，服务端一秒都没省 —— 变的只有首字节时间："
                + "同步 " + syncFirst + "ms（= 总耗时，用户全程白屏）、"
                + "长轮询 " + pollFirst + "ms、SSE " + sseFirst + "ms。"
                + "为什么 SSE 的首字节比总耗时早了 " + (sseTotal - sseFirst) + "ms？因为它把'一次响应'拆成了"
                + "『一次响应 + " + total + " 个事件』，响应头一发出就能开始写第一段 body。"
                + "长轮询的首字节也早，但它用掉了 " + poll.getLongValue("roundTrips") + " 次请求/响应往返，"
                + "每次都要重新带一遍 Cookie 和请求头，服务端也要多占一次线程；SSE 只用 "
                + sse.getLongValue("connections") + " 条连接从头推到尾。"
                + "所以选型结论是：需要'早看到'就上 SSE；只需要'最终结果'、且数据量大到不适合流式，就老老实实同步。";
    }

    // ==========================================================================
    // 内部工具
    // ==========================================================================

    /**
     * 一个任务的进度状态。
     *
     * <p>字段全部 {@code volatile}：写线程改 {@link #progress}，读线程在
     * {@code synchronized} 里判断它。<b>光有 volatile 还不够</b>——
     * "检查进度 → 挂起等待"这两步必须原子，否则会踩到经典的丢通知：
     * 生产者在检查之后、wait 之前把进度推了并 notifyAll，消费者随后才 wait，
     * 于是它睡满整个超时时间才醒。<b>所以 monitor 锁不能省。</b></p>
     */
    private static final class TaskState {
        final String taskId;
        final int total;
        /** 生产者的 notifyAll 用的锁，也是消费者的 wait 用的锁。 */
        final Object monitor = new Object();
        final boolean producerOwned;
        /** 已完成步数 */
        volatile int progress;
        /** 已经返回给轮询方的步数，用来判断"有没有新东西" */
        int delivered;
        volatile boolean done;
        final long createdAt = System.currentTimeMillis();

        TaskState(String taskId, int total, boolean producerOwned) {
            this.taskId = taskId;
            this.total = total;
            this.producerOwned = producerOwned;
        }
    }

    /** 取任务，没有就创建并起一个生产者。任务的进度节奏与 sync/sse 完全一致。 */
    private TaskState ensureTask(String taskId, int steps) {
        TaskState exist = tasks.get(taskId);
        if (exist != null) {
            return exist;
        }
        final TaskState created = new TaskState(taskId, steps, true);
        TaskState prev = tasks.putIfAbsent(taskId, created);
        if (prev != null) {
            return prev;
        }
        ssePool.execute(() -> {
            try {
                for (int i = 1; i <= created.total; i++) {
                    sleepQuietly(props.getStepMs());
                    synchronized (created.monitor) {
                        created.progress = i;
                        if (i == created.total) {
                            created.done = true;
                        }
                        created.monitor.notifyAll();
                    }
                }
            } catch (Exception e) {
                created.done = true;
                log.warn("进度生产者异常 taskId={}", created.taskId, e);
            }
        });
        return created;
    }

    /** 最多等 {@code maxWaitMs}，返回当前进度。抽出来给 poll() 和 compare() 共用。 */
    private int awaitProgress(TaskState st, int seen, long maxWaitMs) {
        long deadline = System.currentTimeMillis() + maxWaitMs;
        synchronized (st.monitor) {
            while (true) {
                if (st.progress > seen || st.done) {
                    return st.progress;
                }
                long wait = deadline - System.currentTimeMillis();
                if (wait <= 0) {
                    return st.progress;
                }
                try {
                    st.monitor.wait(wait);
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    return st.progress;
                }
            }
        }
    }

    private JSONObject progressEvent(int index, int total, long costMs) {
        JSONObject ev = new JSONObject(true);
        ev.put("index", index);
        ev.put("total", total);
        ev.put("percent", (int) Math.round(index * 100.0 / total));
        ev.put("ts", System.currentTimeMillis());
        if (costMs > 0) {
            ev.put("stepCostMs", costMs);
        }
        return ev;
    }

    private JSONObject donePayload(String taskId, int total) {
        JSONObject o = new JSONObject(true);
        o.put("taskId", taskId == null ? "default" : taskId);
        o.put("total", total);
        o.put("ts", System.currentTimeMillis());
        return o;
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

    private int clampSteps(int steps) {
        int max = Math.max(1, props.getMaxSteps());
        if (steps < 1) {
            return Math.min(5, max);
        }
        return Math.min(steps, max);
    }

    /** 当前活跃 SSE 连接数，给 /web/state 用。 */
    public int getActiveSse() {
        return activeSse.get();
    }

    /** 清空所有实验状态（/web/admin/reset）。 */
    public void reset() {
        tasks.clear();
        activeSse.set(0);
        log.info("StreamingLab 状态已重置");
    }
}
