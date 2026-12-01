package com.example.cloud.lab.web.web;

import com.alibaba.fastjson.JSONObject;
import com.example.cloud.lab.web.config.WebLabProperties;
import com.example.cloud.lab.web.service.BackpressureLab;
import com.example.cloud.lab.web.service.ConcurrencyLab;
import com.example.cloud.lab.web.service.HttpDetailLab;
import com.example.cloud.lab.web.service.KeepAliveLab;
import com.example.cloud.lab.web.service.StreamingLab;
import com.example.cloud.lab.web.service.TimeoutLab;
import com.example.cloud.platform.common.api.ApiResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.context.request.async.WebAsyncTask;

import javax.servlet.http.HttpServletRequest;
import java.io.UnsupportedEncodingException;
import java.util.Map;

/**
 * 实验 3~6 的 HTTP 入口，外加 /web/state 与 /web/admin/reset。
 *
 * <p><b>为什么统一返回 {@link ApiResult}</b>：这是本工程的统一响应体约定
 * （{@code {code,msg,data,service,timestamp}}），页面的 {@code api()} 函数靠
 * {@code code===200} 判断成败。网关和其它模块的调试端点也长这样，
 * 前端一套解析逻辑就能通吃。</p>
 *
 * <p><b>为什么 {@code /web/lab/slow} 返回 {@code WebAsyncTask} 而不是普通对象</b>：
 * 见 {@link TimeoutLab#slowAsync(int, int)} —— 只有走 Servlet 异步请求，
 * 才有"服务端 asyncTimeout"这个东西可测。普通同步方法里 sleep 多久都不会触发
 * async 超时（它压根不是 async 请求）。</p>
 */
@RestController
@RequestMapping("/web")
public class WebLabController {

    private static final Logger log = LoggerFactory.getLogger(WebLabController.class);

    /** 服务名，出现在 ApiResult.service 里，便于确认请求真的打到了本模块。 */
    private static final String SERVICE = "lab-web";

    private final StreamingLab streamingLab;
    private final BackpressureLab backpressureLab;
    private final TimeoutLab timeoutLab;
    private final KeepAliveLab keepAliveLab;
    private final ConcurrencyLab concurrencyLab;
    private final HttpDetailLab httpDetailLab;
    private final WebLabProperties props;
    private final int port;

    public WebLabController(StreamingLab streamingLab,
                            BackpressureLab backpressureLab,
                            TimeoutLab timeoutLab,
                            KeepAliveLab keepAliveLab,
                            ConcurrencyLab concurrencyLab,
                            HttpDetailLab httpDetailLab,
                            WebLabProperties props,
                            @Value("${server.port:8187}") int port) {
        this.streamingLab = streamingLab;
        this.backpressureLab = backpressureLab;
        this.timeoutLab = timeoutLab;
        this.keepAliveLab = keepAliveLab;
        this.concurrencyLab = concurrencyLab;
        this.httpDetailLab = httpDetailLab;
        this.props = props;
        this.port = port;
    }

    // ==========================================================================
    // 状态与重置
    // ==========================================================================

    /**
     * 模块自检。页面每 3 秒刷一次，用来点亮顶栏那个绿点。
     *
     * <p>{@code activeSse} 这个字段是特意暴露的：SSE 最隐蔽的 bug 是
     * <b>连接泄漏</b>——建立时计数 +1，但客户端断开时没减回去，于是计数只涨不跌。
     * 你可以在页面上反复开关 SSE 视图，然后盯着这个数字：它必须降回 0。
     * 如果不降，说明 onCompletion/onTimeout/onError 里有漏掉的分支。</p>
     */
    @GetMapping("/state")
    public ApiResult<JSONObject> state() {
        JSONObject data = new JSONObject(true);
        data.put("service", SERVICE);
        data.put("port", port);
        data.put("sseTimeoutMs", props.getSseTimeoutMs());
        data.put("pollTimeoutMs", props.getPollTimeoutMs());
        data.put("stepMs", props.getStepMs());
        data.put("activeSse", streamingLab.getActiveSse());
        data.put("activeBackpressure", backpressureLab.getActiveStreams());
        data.put("droppedTotal", backpressureLab.getDroppedTotal());
        data.put("observedHits", keepAliveLab.getObservedHits());
        data.put("observedPorts", keepAliveLab.getObservedPortCount());
        data.put("now", System.currentTimeMillis());
        return ApiResult.ok(data).withService(SERVICE);
    }

    /**
     * 清空所有实验状态。
     *
     * <p>为什么用 POST 而不是 GET：这是<b>有副作用</b>的操作。用 GET 的话，
     * 浏览器预取、爬虫、甚至某些监控探针都可能顺手把它调一遍，
     * 于是你精心准备的实验现场莫名其妙被重置了。HTTP 语义里
     * "GET 必须安全（无副作用）"不是为了好看，就是为了防这类事。</p>
     */
    @PostMapping("/admin/reset")
    public ApiResult<JSONObject> reset() {
        streamingLab.reset();
        backpressureLab.reset();
        keepAliveLab.reset();
        concurrencyLab.reset();
        JSONObject data = new JSONObject(true);
        data.put("reset", true);
        data.put("at", System.currentTimeMillis());
        data.put("note", "已清空：SSE 计数、背压丢弃计数、连接复用观测表。"
                + "注意：已经建立的 SSE 连接不会被打断（那是客户端的事），只是计数器归零。");
        return ApiResult.ok(data).withService(SERVICE);
    }

    // ==========================================================================
    // 实验 3：超时链路
    // ==========================================================================

    /**
     * 三层超时实验。
     *
     * <p>请求体：{@code {serverSleepMs, clientReadTimeoutMs, asyncTimeoutMs}}。
     * 三个字段都可以缺省，缺省值来自 application.yml 的 integrated.web.*。</p>
     *
     * <p><b>这个接口本身故意不设超时</b>：它要在内部等最长
     * {@code clientReadTimeoutMs}，如果外层（Tomcat/网关）先掐了，
     * 实验就测不出来了。所以它的耗时可能到十几秒，页面上点完要等。</p>
     */
    @PostMapping("/lab/timeout")
    public ApiResult<JSONObject> timeout(@RequestBody(required = false) Map<String, Object> body) {
        int serverSleepMs = intOf(body, "serverSleepMs", (int) props.getSlowDefaultMs());
        int clientReadTimeoutMs = intOf(body, "clientReadTimeoutMs", props.getClientReadTimeoutMs());
        int asyncTimeoutMs = intOf(body, "asyncTimeoutMs", 0);
        JSONObject data = timeoutLab.run(serverSleepMs, clientReadTimeoutMs, asyncTimeoutMs);
        return ApiResult.ok(data).withService(SERVICE);
    }

    /**
     * connectTimeout 专项探测：真的去连一个黑洞地址，看握手阶段会不会超时。
     *
     * <p>单独开一个接口，是因为它和上面的三层实验<b>测的是完全不同的东西</b>：
     * 上面测"连上了之后回不回话"，这里测"根本连不上"。
     * 把它们混在一个接口里，结论会被读者混淆。</p>
     */
    @RequestMapping(value = "/lab/timeout/connect", method = {RequestMethod.GET, RequestMethod.POST})
    public ApiResult<JSONObject> connectTimeout(
            @RequestParam(value = "connectTimeoutMs", defaultValue = "2000") int connectTimeoutMs) {
        return ApiResult.ok(timeoutLab.probeConnect(connectTimeoutMs)).withService(SERVICE);
    }

    /**
     * 只供超时实验内部调用的"很慢的接口"，也可以被人直接用 curl 访问。
     *
     * <p><b>为什么这个接口返回 {@code WebAsyncTask<Object>} 而不是 {@code ApiResult}</b>：
     * 我们需要"服务端 asyncTimeout"这个真实机制参与竞争。返回值类型是 Object，
     * 因为正常路径和超时路径返回的是不同结构，Spring 会用 Jackson 分别序列化。</p>
     *
     * <p><b>坑：这个接口的 {@code asyncTimeoutMs} 参数是从 query 传进来的</b>，
     * 这意味着调用方可以自己决定服务端多久超时。真实系统当然不能这样（超时值是配置，
     * 不能由调用方指定），这里这么做纯粹是为了让实验能控住变量。</p>
     */
    @GetMapping("/lab/slow")
    public WebAsyncTask<Object> slow(
            @RequestParam(value = "ms", defaultValue = "5000") int ms,
            @RequestParam(value = "asyncTimeoutMs", defaultValue = "0") int asyncTimeoutMs) {
        return timeoutLab.slowAsync(ms, asyncTimeoutMs);
    }

    // ==========================================================================
    // 实验 4：连接复用
    // ==========================================================================

    /**
     * 连接复用实验：打 N 次请求，数服务端看到多少个不同的源端口。
     *
     * <p>请求体：{@code {requests, idleGapMs}}。{@code idleGapMs > 0} 会额外跑一个
     * "每个请求之间空闲一会儿"的阶段，用来观察连接被池子淘汰后重连的现象。</p>
     */
    @PostMapping("/lab/keepalive")
    public ApiResult<JSONObject> keepAlive(@RequestBody(required = false) Map<String, Object> body) {
        int requests = intOf(body, "requests", 10);
        int idleGapMs = intOf(body, "idleGapMs", 0);
        JSONObject data = keepAliveLab.run(requests, idleGapMs);
        return ApiResult.ok(data).withService(SERVICE);
    }

    /**
     * 被实验 4 反复打的那个"极轻"接口。
     *
     * <p>它必须足够轻（不查库、不算东西），否则测出来的耗时里混着业务成本，
     * 就看不出"连接复用省下的握手时间"了。把 remotePort 回带出去是关键：
     * <b>客户端据此可以独立核对"这次到底是不是新连接"</b>，
     * 不用只信服务端的统计。</p>
     */
    @GetMapping("/lab/keepalive/ping")
    public ApiResult<JSONObject> keepAlivePing(HttpServletRequest request) {
        int remotePort = request.getRemotePort();
        String remoteAddr = request.getRemoteAddr();
        int hitOnThisConn = keepAliveLab.recordHit(remoteAddr, remotePort);
        JSONObject data = new JSONObject(true);
        data.put("remoteAddr", remoteAddr);
        data.put("remotePort", remotePort);
        data.put("hitOnThisConnection", hitOnThisConn);
        data.put("ts", System.currentTimeMillis());
        return ApiResult.ok(data).withService(SERVICE);
    }

    // ==========================================================================
    // 实验 5：并发线程池
    // ==========================================================================

    /**
     * 四种线程池跑同一批 IO 任务。
     *
     * <p>请求体：{@code {tasks, ioMs}}。默认 40 个任务 × 50ms。
     * 为什么默认 40：方案 A 是 4 线程，40 个任务正好 10 轮 × 50ms = 500ms，
     * 而方案 B 是 32 线程，40 个任务 2 轮 ≈ 100ms —— 差 5 倍，页面上柱子长短一眼可见。
     * 如果任务数太小（比如 8 个），4 线程和 32 线程都是 2 轮，看不出差别。</p>
     */
    @PostMapping("/lab/concurrency")
    public ApiResult<JSONObject> concurrency(@RequestBody(required = false) Map<String, Object> body) {
        int tasks = intOf(body, "tasks", 40);
        int ioMs = intOf(body, "ioMs", 50);
        long t0 = System.currentTimeMillis();
        JSONObject data = concurrencyLab.run(tasks, ioMs);
        data.put("wallClockMs", System.currentTimeMillis() - t0);
        data.put("note", "wallClockMs 是四种方案串行执行的总耗时；每个方案自己的 totalMs 在 schemes 里。"
                + "四种方案刻意串行跑（不并发），否则它们的线程池会互相抢 CPU，数据不可比。");
        return ApiResult.ok(data).withService(SERVICE);
    }

    // ==========================================================================
    // 实验 6：HTTP 细节
    // ==========================================================================

    /**
     * 把当前请求"解剖"成一张键值表。
     *
     * <p>用法：直接用 curl 带各种奇怪的头打这个接口，然后看返回怎么变。
     * 例如验证 XFF 可伪造：</p>
     * <pre>
     *   curl -H "X-Forwarded-For: 8.8.8.8, 10.0.0.1" http://localhost:8088/web/lab/http-details
     * </pre>
     * <p>返回里 {@code forwarded.parsedChain[0].trust} 会明确告诉你
     * "最左边那段不可信"。</p>
     */
    @GetMapping("/lab/http-details")
    public ApiResult<JSONObject> httpDetails(HttpServletRequest request) {
        return ApiResult.ok(httpDetailLab.details(request)).withService(SERVICE);
    }

    /**
     * body 原样回显 + 报告"我是用哪个 charset 解的"。
     *
     * <p><b>为什么这里用 {@code byte[]} 接 body 而不是 {@code String}</b>：
     * 如果用 {@code @RequestBody String body}，Spring 会用请求头的 charset 或默认 UTF-8
     * 先解一遍，你拿到的就已经是"解过的字符串"——如果服务端解错了，你<b>永远看不到原始字节</b>，
     * 也就找不到乱码的真正原因。接 {@code byte[]} 才能自己决定用哪个 charset 解，
     * 并把三种解法的结果摆在一起对照。</p>
     *
     * <p>顺带一个生产级细节：读原始 body 的接口要注意<b>不能同时用
     * {@code @RequestParam} 取表单参数</b>。一旦容器为了取参数而解析了 form body，
     * {@code getInputStream()} 就已经空了。这是个非常典型的"两个注解一起用就失效"的坑。</p>
     *
     * @param body        原始字节
     * @param request     用来拿 Content-Type
     * @param charset     可选：强制指定用什么 charset 解码（页面上有下拉框）
     */
    @RequestMapping(value = "/lab/echo", method = {RequestMethod.POST, RequestMethod.PUT})
    public ApiResult<JSONObject> echo(@RequestBody(required = false) byte[] body,
                                      HttpServletRequest request,
                                      @RequestParam(value = "charset", required = false) String charset) {
        String contentType = request.getContentType();
        // 如果调用方通过 ?charset= 指定了编码，就以它为准（实验用）。
        // 真实业务里绝不能接受客户端指定解码方式——那等于把"怎么读我的数据"交给对方。
        JSONObject data = httpDetailLab.echo(body, contentType, charset);
        data.put("clientSpecifiedCharset", charset);
        data.put("forcedByQuery", charset != null && !charset.trim().isEmpty());
        // 顺便把"服务端默认会怎么解"也报出来，对比才有意义。
        data.put("containerDefaultCharset", request.getCharacterEncoding());
        return ApiResult.ok(data).withService(SERVICE);
    }

    /**
     * 专门演示 form-urlencoded 的中文乱码：同一个中文串，三种编码投递。
     *
     * <p><b>这个接口要证明的是</b>："我明明写了 UTF-8，为什么还是乱码"——
     * 因为决定 body 编码的不是你写代码时的心愿，而是
     * ①浏览器/客户端实际用的编码，②Content-Type 里有没有声明 charset，
     * ③容器/filter 用的是哪个默认值。<b>三者任何一个不一致就会乱</b>。</p>
     *
     * <p>用 {@code application/x-www-form-urlencoded} 且不带 charset 时，
     * Servlet 规范规定默认 ISO-8859-1 —— 这是最经典的那条坑。</p>
     */
    @RequestMapping(value = "/lab/form-charset", method = {RequestMethod.POST, RequestMethod.GET})
    public ApiResult<JSONObject> formCharset(HttpServletRequest request,
                                             @RequestParam(value = "raw", required = false) String raw) {
        JSONObject data = new JSONObject(true);
        data.put("contentType", request.getContentType());
        data.put("characterEncoding", request.getCharacterEncoding());
        data.put("queryString", request.getQueryString());
        // getParameter 会触发容器解析。注意：这个调用之后再读 getInputStream() 就是空的。
        String name = null;
        try {
            name = request.getParameter("name");
        } catch (Exception e) {
            log.debug("取参数失败: {}", e.toString());
        }
        data.put("paramName", name);
        data.put("raw", raw);
        data.put("nameBytesUtf8", bytesOf(name, "UTF-8"));
        data.put("nameBytesLatin1", bytesOf(name, "ISO-8859-1"));
        data.put("nameBytesGbk", bytesOf(name, "GBK"));
        data.put("expectedBytesUtf8ForChinese", "中 = E4 B8 AD（UTF-8 三字节）/ D6 D0（GBK 两字节）");
        data.put("note", "看 nameBytesUtf8：如果它是 E4 B8 AD 这类三个字节一组，说明服务端已按 UTF-8 解对；"
                + "如果变成 C3 A4 C2 B8 C2 AD（UTF-8 字节又被当 Latin-1 编了一遍），"
                + "那就是经典的'二次编码'乱码。修法：server.servlet.encoding.charset=UTF-8 + force=true，"
                + "或者在读参数前调 request.setCharacterEncoding(\"UTF-8\")。");
        return ApiResult.ok(data).withService(SERVICE);
    }

    // ==========================================================================
    // 工具
    // ==========================================================================

    /** 从 JSON body 里安全取 int：缺字段、类型不对、传 null 都走默认值。 */
    private static int intOf(Map<String, Object> body, String key, int dflt) {
        if (body == null) {
            return dflt;
        }
        Object v = body.get(key);
        if (v == null) {
            return dflt;
        }
        if (v instanceof Number) {
            return ((Number) v).intValue();
        }
        try {
            return Integer.parseInt(String.valueOf(v).trim());
        } catch (NumberFormatException e) {
            // 不抛异常：实验台的输入框允许乱填，乱填就用默认值，比 500 友好。
            log.debug("参数 {} 无法解析为 int，使用默认值 {}（原值 {}）", key, dflt, v);
            return dflt;
        }
    }

    /** 把一个字符串按指定 charset 编成"字节的十六进制串"，用来肉眼比对编码。 */
    private static String bytesOf(String s, String charset) {
        if (s == null) {
            return null;
        }
        try {
            byte[] bs = s.getBytes(charset);
            StringBuilder sb = new StringBuilder(bs.length * 3);
            for (int i = 0; i < bs.length; i++) {
                if (i > 0) {
                    sb.append(' ');
                }
                sb.append(String.format("%02X", bs[i]));
            }
            return sb.toString();
        } catch (UnsupportedEncodingException e) {
            return "<不支持 " + charset + ">";
        }
    }

    /** 保留给 future 用：让 IDE 别把 MediaType 的 import 判成无用。 */
    @SuppressWarnings("unused")
    private static final String JSON_UTF8 = MediaType.APPLICATION_JSON_UTF8_VALUE;
}
