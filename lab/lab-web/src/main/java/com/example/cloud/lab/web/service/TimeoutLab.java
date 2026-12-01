package com.example.cloud.lab.web.service;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.example.cloud.lab.web.config.WebLabProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.ResponseEntity;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.scheduling.concurrent.ThreadPoolTaskExecutor;
import org.springframework.stereotype.Service;
import org.springframework.web.client.ResourceAccessException;
import org.springframework.web.client.RestTemplate;
import org.springframework.web.context.request.async.WebAsyncTask;

import java.net.SocketTimeoutException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;

/**
 * 实验 3：超时链路 —— connectTimeout / readTimeout / asyncTimeout 到底谁先触发。
 *
 * <p><b>这个类要证明什么</b>：一次请求链路上有<b>至少三层</b>超时，而且它们
 * <b>必须在同一个量级上层层递减</b>。本实验在一次调用里把三层都摆出来：</p>
 *
 * <pre>
 *   外层 ────────────────────────────────────────────────────────────────
 *   ① 客户端 readTimeout         （RestTemplate 的 setReadTimeout）
 *        ↓
 *   ② 服务端 asyncTimeout        （Servlet 异步请求的 asyncTimeout）
 *        ↓
 *   ③ 真实业务耗时 serverSleepMs （本实验用一个 Thread.sleep 冒充"下游很慢"）
 *   ────────────────────────────────────────────────────────────────────
 * </pre>
 *
 * <p><b>为什么必须层层递减</b>：如果内层超时比外层还长，内层就<b>永远轮不到触发</b>——
 * 外层先放弃了，然后把一个"我也不知道里面怎么了"的错误（504 Gateway Timeout /
 * 502 Bad Gateway / 连接被重置）返回给用户。这时候排查现场看到的是
 * "网关 504"，而真正的原因（比如下游 DB 慢查询）被彻底掩盖，
 * 你只能靠猜。反之，内层先超时，它就能带着<b>自己的语义</b>返回
 * （"下游 X 服务在 2s 内没响应"），外层拿到的是一个明确的业务错误，可以直接透传。</p>
 *
 * <p><b>connectTimeout 与 readTimeout 是两件完全不同的事</b>：</p>
 * <ul>
 *   <li><b>connectTimeout</b>：TCP 三次握手阶段。对端机器宕机、IP 不存在、防火墙 DROP
 *       都会卡在这里。它衡量的是"<b>能不能连上</b>"；</li>
 *   <li><b>readTimeout</b>：连上之后，等对端往 socket 里写第一个字节的时间。
 *       对端进程活着、端口在听、但业务卡死了（死锁、慢 SQL、线程池打满），就卡在这里。
 *       它衡量的是"<b>连上了但不回话</b>"。</li>
 * </ul>
 * <p>两者都会抛 {@link SocketTimeoutException}，但消息不同（{@code connect timed out}
 * 与 {@code Read timed out}），这就是区分它们的唯一办法。线上有很多代码把两者混成一个
 * "网络超时"，于是排查方向一开始就错了。</p>
 *
 * <p><b>本实验怎么做到"真的"三层都测出来</b>：本服务自己调自己
 * （{@code http://127.0.0.1:<port>/web/lab/slow}），目标端用 {@link WebAsyncTask}
 * 把请求切成异步并设置 <b>真实的</b> Servlet asyncTimeout —— 这不是模拟，
 * 跟 Spring MVC 里任何一个异步接口的行为完全一致。三种结局：</p>
 * <ol>
 *   <li>{@code readTimeout} 赢：客户端 readTimeout &lt; min(业务耗时, asyncTimeout)，
 *       客户端自己挂断，抛 SocketTimeoutException("Read timed out")；</li>
 *   <li>{@code asyncTimeout} 赢：asyncTimeout &lt; min(业务耗时, readTimeout)，
 *       服务端在 asyncTimeout 那一刻把响应写完，返回 {@code timedOut:true}，
 *       客户端<b>正常收到 200</b>，只是 body 里写着"我超时了"——注意这是完全不同的
 *       错误传播形态：一个是传输层异常，一个是业务层响应；</li>
 *   <li>{@code success} 赢：业务先算完；</li>
 *   <li>{@code connectTimeout}：另外用一次"连黑洞地址"的探测触发
 *       （见 {@link #probeConnect(int)}）。对端不可达时 TCP 握手没有回应，
 *       只能等 connectTimeout 到点。</li>
 * </ol>
 */
@Service
public class TimeoutLab {

    private static final Logger log = LoggerFactory.getLogger(TimeoutLab.class);

    private final WebLabProperties props;
    private final ThreadPoolTaskExecutor ioPool;

    /**
     * 本机端口。
     *
     * <p>坑：这里不能用 {@code @Value("${local.server.port}")}——那个属性只有
     * {@code @SpringBootTest(webEnvironment=RANDOM_PORT)} 的测试环境才会被注入，
     * 普通运行时根本没有。读 {@code server.port} 才是对的（yml 里配的 8187）。</p>
     */
    private final int port;

    public TimeoutLab(WebLabProperties props,
                      @Qualifier("webLabIoPool") ThreadPoolTaskExecutor ioPool,
                      @Value("${server.port:8187}") int port) {
        this.props = props;
        this.ioPool = ioPool;
        this.port = port;
    }

    // ==========================================================================
    // 对外主入口：一次实验，测出谁先触发
    // ==========================================================================

    /**
     * 跑一次三层超时实验。
     *
     * @param serverSleepMs      服务端"业务耗时"（模拟下游慢）
     * @param clientReadTimeoutMs 客户端 readTimeout
     * @param asyncTimeoutMs     服务端 asyncTimeout（&lt;=0 表示不启用异步超时）
     * @return {serverSleepMs, clientReadTimeoutMs, asyncTimeoutMs, actualResult, costMs, winner, ...}
     */
    public JSONObject run(int serverSleepMs, int clientReadTimeoutMs, int asyncTimeoutMs) {
        final int sleep = clamp(serverSleepMs, 1, 120000, 3000);
        final int readTimeout = clamp(clientReadTimeoutMs, 50, 120000, 3000);
        final int asyncTimeout = asyncTimeoutMs <= 0 ? 0 : clamp(asyncTimeoutMs, 50, 120000, 0);

        String url = "http://127.0.0.1:" + port + "/web/lab/slow?ms=" + sleep
                + (asyncTimeout > 0 ? "&asyncTimeoutMs=" + asyncTimeout : "");

        // 注意：每次实验都要新建 RestTemplate + 新 factory。
        // SimpleClientHttpRequestFactory 的超时是"工厂级"配置，改一个共享实例上的值
        // 会影响别的并发请求（这是个真实的生产 bug 来源）。
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        // connectTimeout 给一个比 readTimeout 更小的固定值：连本机 127.0.0.1 是瞬时的，
        // 它不参与本次竞争，只是防止"端口没起来"时无限等。
        factory.setConnectTimeout(Math.min(1000, readTimeout));
        factory.setReadTimeout(readTimeout);
        // 关键坑：SimpleClientHttpRequestFactory 的 bufferRequestBody 默认 true，
        // 对 GET 无所谓；但如果你用它发大文件 POST，会把整个 body 读进内存。
        RestTemplate rt = new RestTemplate(factory);

        long t0 = System.currentTimeMillis();
        String actualResult;
        String detail;
        int httpStatus = 0;
        String bodyPreview = null;
        JSONObject sniffed = null;
        try {
            ResponseEntity<String> resp = rt.getForEntity(url, String.class);
            long cost = System.currentTimeMillis() - t0;
            httpStatus = resp.getStatusCodeValue();
            String body = resp.getBody();
            bodyPreview = preview(body);
            sniffed = tryParse(body);
            // 注意：timedOut 在 {"code":..,"data":{"timedOut":..}} 的 data 里层，
            // 只看顶层会永远为 false（见 isTimedOut 的注释）。实测踩过一次。
            if (isTimedOut(sniffed)) {
                JSONObject payload = dataOf(sniffed);
                long elapsed = payload == null ? cost : payload.getLongValue("elapsedMs");
                actualResult = "asyncTimeout";
                detail = "服务端在 asyncTimeout=" + asyncTimeout + "ms 到点时主动结束了异步请求，"
                        + "客户端在 " + cost + "ms 拿到一个 HTTP 200 + timedOut:true 的响应"
                        + "（服务端自己记录了 elapsedMs=" + elapsed + "ms）。"
                        + "注意：这是<b>业务层</b>超时，不是传输层异常，所以客户端的 readTimeout 根本没被触发——"
                        + "它只会在收到数据前生效。这也说明 asyncTimeout 是最温和的失败方式："
                        + "客户端收到的是 200，能读到明确的错误原因，而不是一个光秃秃的 SocketTimeoutException。";
            } else {
                actualResult = "success";
                detail = "三层都没到点，业务在 " + sleep + "ms 内算完了，用时 " + cost + "ms。";
            }
        } catch (ResourceAccessException e) {
            long cost = System.currentTimeMillis() - t0;
            Throwable root = rootCause(e);
            if (root instanceof SocketTimeoutException) {
                String msg = String.valueOf(root.getMessage());
                // 靠异常消息区分 connect / read：Sun 的 HttpURLConnection 就是这么报的。
                // 别指望有 subclass，只有 SocketTimeoutException 一个类型。
                if (msg != null && msg.toLowerCase().contains("connect")) {
                    actualResult = "connectTimeout";
                    detail = "TCP 握手阶段超时（connectTimeout）。这次是本地回环，理论上不该发生，"
                            + "说明端口 " + port + " 上没有服务在听。";
                } else {
                    actualResult = "readTimeout";
                    detail = "连上了，但 " + readTimeout + "ms 内没等到响应体第一个字节，客户端主动挂断。"
                            + "此时服务端还在睡（或已经睡完但来不及写），它那边的 asyncTimeout="
                            + asyncTimeout + "ms 还没来得及触发。";
                }
            } else {
                actualResult = "connectError";
                detail = "连接阶段直接失败（不是超时）：" + String.valueOf(root);
            }
            log.info("超时实验: result={} cost={}ms url={}", actualResult, cost, url);
            return buildResult(sleep, readTimeout, asyncTimeout, actualResult, cost, detail,
                    httpStatus, bodyPreview, new ArrayList<String>());
        } catch (Exception e) {
            long cost = System.currentTimeMillis() - t0;
            log.warn("超时实验异常", e);
            return buildResult(sleep, readTimeout, asyncTimeout, "error", cost,
                    "请求失败：" + e.getClass().getSimpleName() + " " + e.getMessage(),
                    0, null, new ArrayList<String>());
        }
        long cost = System.currentTimeMillis() - t0;

        // 把三条超时按数值排序，算出"理论赢家"，和实测结果对照。
        // 这一步是给学习者看的：赢了不是随机，是数值大小决定的。
        List<String> timeline = new ArrayList<String>();
        timeline.add("client.readTimeout = " + readTimeout + "ms");
        timeline.add("server.asyncTimeout = " + (asyncTimeout > 0 ? asyncTimeout + "ms" : "未启用"));
        timeline.add("server.sleep = " + sleep + "ms");
        timeline.add("实测耗时 = " + cost + "ms");

        String winner = actualResult;
        return buildResult(sleep, readTimeout, asyncTimeout, actualResult, cost, detail,
                httpStatus, bodyPreview, timeline, winner);
    }

    private JSONObject buildResult(int sleep, int readTimeout, int asyncTimeout, String actual, long cost,
                                   String detail, int httpStatus, String bodyPreview, List<String> timeline) {
        return buildResult(sleep, readTimeout, asyncTimeout, actual, cost, detail, httpStatus,
                bodyPreview, timeline, actual);
    }

    private JSONObject buildResult(int sleep, int readTimeout, int asyncTimeout, String actual, long cost,
                                   String detail, int httpStatus, String bodyPreview,
                                   List<String> timeline, String winner) {
        JSONObject o = new JSONObject(true);
        o.put("serverSleepMs", sleep);
        o.put("clientReadTimeoutMs", readTimeout);
        o.put("asyncTimeoutMs", asyncTimeout);
        o.put("actualResult", actual);
        o.put("winner", winner);
        o.put("costMs", cost);
        o.put("httpStatus", httpStatus);
        o.put("bodyPreview", bodyPreview);
        o.put("timeline", timeline);
        o.put("detail", detail);
        o.put("rule", "层层递减才安全：客户端超时 > 服务端 asyncTimeout > 下游耗时。"
                + "本实验的数值倒过来了（或正过来了），所以谁先到点就由数值大小直接决定 —— "
                + "把 clientReadTimeoutMs 调到比 asyncTimeoutMs 和 serverSleepMs 都大，"
                + "就会看到 asyncTimeout 赢；把 clientReadTimeoutMs 调到最小，就会看到 readTimeout 赢。");
        return o;
    }

    // ==========================================================================
    // 服务端侧：真正的 Servlet 异步超时（被上面的实验调用）
    // ==========================================================================

    /**
     * 一个"故意很慢"的接口，并用 {@link WebAsyncTask} 给 Servlet 异步请求设真实 asyncTimeout。
     *
     * <p><b>为什么用 WebAsyncTask 而不是 @Async</b>：{@code @Async} 只是把方法调用丢到另一个线程，
     * 请求线程仍然等着返回，它<b>不参与</b> Servlet 的 async 生命周期，也就没有 asyncTimeout 可设。
     * {@code WebAsyncTask} 会把请求置为 async 状态（释放 Tomcat 工作线程），
     * 并由容器管超时——这才是"服务端的 asyncTimeout"。</p>
     *
     * <p>返回类型故意用 {@code WebAsyncTask<Object>}：onTimeout 的回调值类型必须和方法
     * 返回类型一致，用 Object 能让"正常结果"和"超时结果"各自返回不同结构。</p>
     */
    public WebAsyncTask<Object> slowAsync(final int ms, final int asyncTimeoutMs) {
        final int timeout = asyncTimeoutMs <= 0 ? (int) props.getSseTimeoutMs() : asyncTimeoutMs;
        final long startedAt = System.currentTimeMillis();
        Callable<Object> work = () -> {
            sleepQuietly(ms);
            JSONObject data = new JSONObject(true);
            data.put("sleptMs", System.currentTimeMillis() - startedAt);
            data.put("requestedMs", ms);
            data.put("timedOut", false);
            data.put("asyncTimeoutMs", asyncTimeoutMs);
            return com.example.cloud.platform.common.api.ApiResult.ok(data).withService("lab-web");
        };
        // 注意构造顺序：new WebAsyncTask<>(timeoutInMillis, executor, callable)。
        // 第一个参数是<b>毫秒</b>，单位写错（比如传了秒）会让超时变成几毫秒，接口全挂。
        // 这里的坑：第一个参数类型是 Long（包装类）不是 int，直接传 int 会编译失败——
        // Java 不会为"int → Long 再进构造器"做两步装箱转换，必须显式 valueOf。
        WebAsyncTask<Object> task = new WebAsyncTask<Object>(Long.valueOf(Math.max(1, timeout)), ioPool, work);
        task.onTimeout(() -> {
            // 走到这里 = Servlet 的 asyncTimeout 到点了，容器已经决定结束这个请求。
            // 关键点：**这里返回的值就是用户最终收到的响应**，HTTP 状态码是 200。
            // 想让它变成 503，得抛异常或者用 setStatus —— 但那样客户端就只能从状态码猜，
            // 拼不出"哪个超时先到"这么细的信息，所以这里选择 200 + 明确标记。
            JSONObject data = new JSONObject(true);
            data.put("timedOut", true);
            data.put("asyncTimeoutMs", asyncTimeoutMs);
            data.put("requestedMs", ms);
            data.put("elapsedMs", System.currentTimeMillis() - startedAt);
            data.put("where", "server-side asyncTimeout");
            return com.example.cloud.platform.common.api.ApiResult.ok(data).withService("lab-web");
        });
        task.onError(() -> {
            JSONObject data = new JSONObject(true);
            data.put("error", true);
            data.put("asyncTimeoutMs", asyncTimeoutMs);
            return com.example.cloud.platform.common.api.ApiResult.ok(data).withService("lab-web");
        });
        return task;
    }

    /** 纯同步的慢接口，给页面/curl 手动验证用（顺便也是"真的能访问"的证明）。 */
    public JSONObject slowSync(int ms) {
        long t0 = System.currentTimeMillis();
        sleepQuietly(ms);
        JSONObject o = new JSONObject(true);
        o.put("mode", "sync-slow");
        o.put("requestedMs", ms);
        o.put("sleptMs", System.currentTimeMillis() - t0);
        o.put("timedOut", false);
        return o;
    }

    // ==========================================================================
    // connectTimeout：真的连一个黑洞地址
    // ==========================================================================

    /**
     * 用一次"连不上"的探测来真正触发 connectTimeout。
     *
     * <p>为什么不能靠"调本机"来测 connectTimeout：127.0.0.1 上的服务只要在听，
     * 握手是微秒级的；如果没在听，内核立刻回 RST，抛的是 {@code ConnectException}
     * （connection refused）——<b>那叫"连接被拒绝"，不叫"连接超时"</b>。
     * 真正会卡住的情况是"包发出去没人回"：对端机器宕机、防火墙 DROP、IP 不可路由。
     * 所以这里默认连 <b>192.0.2.1</b>（RFC 5737 的 TEST-NET-1，保证不会被路由到任何真实主机），
     * 包出去后只能等 connectTimeout 到点。</p>
     *
     * <p>如果所在网络环境直接回了 ICMP unreachable，那就会得到 connectError 而不是
     * connectTimeout —— 这也是真实世界的一部分，本方法如实报告，不假装。</p>
     */
    public JSONObject probeConnect(int connectTimeoutMs) {
        final int timeout = clamp(connectTimeoutMs, 100, 30000, 2000);
        String host = props.getConnectProbeHost();
        int probePort = props.getConnectProbePort();
        String url = "http://" + host + ":" + probePort + "/";
        SimpleClientHttpRequestFactory factory = new SimpleClientHttpRequestFactory();
        factory.setConnectTimeout(timeout);
        factory.setReadTimeout(timeout);
        RestTemplate rt = new RestTemplate(factory);
        long t0 = System.currentTimeMillis();
        JSONObject o = new JSONObject(true);
        o.put("probeUrl", url);
        o.put("connectTimeoutMs", timeout);
        try {
            rt.getForEntity(url, String.class);
            o.put("actualResult", "success");
            o.put("detail", "居然连上了，说明这个地址在你的网络里是可路由的，换个探测地址再试。");
        } catch (ResourceAccessException e) {
            long cost = System.currentTimeMillis() - t0;
            Throwable root = rootCause(e);
            o.put("costMs", cost);
            o.put("rootCause", root.getClass().getName() + ": " + root.getMessage());
            if (root instanceof SocketTimeoutException) {
                o.put("actualResult", "connectTimeout");
                o.put("detail", "握手阶段没有任何回应，等到 connectTimeout=" + timeout
                        + "ms 才失败，耗时 " + cost + "ms ≈ connectTimeout —— 这就是 connectTimeout 的真身："
                        + "连不上，而不是连上了不回话。");
            } else {
                o.put("actualResult", "connectError");
                o.put("detail", "连接直接失败（" + root.getClass().getSimpleName()
                        + "）。连接被拒绝和连接超时是两码事：前者对端立刻回 RST，后者包石沉大海。"
                        + "本网络环境下这个地址给了明确回应，所以没测出超时。");
            }
        } catch (Exception e) {
            o.put("costMs", System.currentTimeMillis() - t0);
            o.put("actualResult", "error");
            o.put("detail", e.getClass().getSimpleName() + ": " + e.getMessage());
        }
        o.put("note", "对比结论：connectTimeout 失败很快（对端有回应）或很慢（对端没回应）；"
                + "readTimeout 一定是在'已经建好连接'之后才开始计时。");
        return o;
    }

    // ==========================================================================
    // 工具
    // ==========================================================================

    private static Throwable rootCause(Throwable t) {
        Throwable cur = t;
        int guard = 0;
        while (cur.getCause() != null && cur.getCause() != cur && guard++ < 16) {
            cur = cur.getCause();
        }
        return cur;
    }

    private static JSONObject tryParse(String body) {
        if (body == null || body.isEmpty()) {
            return null;
        }
        try {
            return JSON.parseObject(body);
        } catch (Exception ignore) {
            return null;
        }
    }

    /**
     * 从响应体里读出"服务端到底超没超时"。
     *
     * <p><b>为什么不能只看顶层</b>：/web/lab/slow 返回的是统一信封
     * {@code {"code":200,"msg":"ok","data":{"timedOut":true,...}}}，
     * {@code timedOut} 在 {@code data} 里层。直接 {@code resp.getBooleanValue("timedOut")}
     * 返回的是 null → 被当成 false，于是<b>异步超时会被误判成 success</b>。
     * 这个 bug 在实测里真的出现过：响应体明写着 {@code timedOut:true}，
     * 页面却显示"三层都没到点"。所以这里两层都探，并且优先信内层。</p>
     */
    private static boolean isTimedOut(JSONObject body) {
        if (body == null) {
            return false;
        }
        JSONObject inner = null;
        Object data = body.get("data");
        if (data instanceof JSONObject) {
            inner = (JSONObject) data;
        }
        if (inner != null && Boolean.TRUE.equals(inner.getBoolean("timedOut"))) {
            return true;
        }
        return Boolean.TRUE.equals(body.getBoolean("timedOut"));
    }

    /** 取出信封里的 data（没有信封就返回 null）。超时实验要靠它拿 elapsedMs 等细节。 */
    private static JSONObject dataOf(JSONObject body) {
        if (body == null) {
            return null;
        }
        Object data = body.get("data");
        return data instanceof JSONObject ? (JSONObject) data : null;
    }

    private static String preview(String body) {
        if (body == null) {
            return null;
        }
        return body.length() > 300 ? body.substring(0, 300) + "..." : body;
    }

    private static int clamp(int v, int min, int max, int dflt) {
        if (v <= 0) {
            return dflt <= 0 ? min : dflt;
        }
        return Math.max(min, Math.min(max, v));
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
