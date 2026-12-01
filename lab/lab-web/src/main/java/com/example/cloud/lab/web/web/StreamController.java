package com.example.cloud.lab.web.web;

import com.alibaba.fastjson.JSONObject;
import com.example.cloud.lab.web.config.WebLabProperties;
import com.example.cloud.platform.common.api.ApiResult;
import com.example.cloud.lab.web.service.BackpressureLab;
import com.example.cloud.lab.web.service.StreamingLab;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

/**
 * 实验 1 / 实验 2 的 HTTP 入口：三种推法 + 背压。
 *
 * <p><b>为什么 SSE 接口的返回类型是 {@code ResponseEntity<SseEmitter>} 而不是
 * 直接 {@code SseEmitter}</b>：因为我们必须手动加两个响应头，
 * 而它们<b>决定了这条流能不能真的"流"起来</b>：</p>
 *
 * <pre>
 *   Content-Type: text/event-stream     ← 少了它，浏览器不认，EventSource 直接 error
 *   Cache-Control: no-cache             ← 少了它，中间缓存层可能把整条流缓存后一次性吐出
 *   X-Accel-Buffering: no               ← 少了它，Nginx 默认 proxy_buffering on 会攒够再发
 * </pre>
 *
 * <p>{@code produces = MediaType.TEXT_EVENT_STREAM_VALUE} 这个注解参数<b>不能只写在
 * {@code @GetMapping} 上就算完</b>：虽然大多数情况下 Spring MVC 会据此设置
 * Content-Type，但只要你在方法里返回了自定义的 {@code ResponseEntity} 并且
 * 自己设置了 headers，就存在"两个地方都设、后者覆盖前者"的可能。
 * 显式写在 headers 里是最不容易出错的做法，所以这里两处都写了。</p>
 *
 * <p><b>坑：绝不能加 {@code Content-Length}</b>。事件流的长度事先不知道，
 * 硬写一个 Content-Length 会让浏览器在收到那么多字节后<b>立刻关闭连接</b>，
 * 表现就是"只收到第一条就断了"。正确的做法是不写（即由容器用
 * {@code Transfer-Encoding: chunked}）。同理也不能手动 gzip —— 压缩要攒缓冲，
 * 和"逐条立刻发出去"直接冲突（Tomcat 的 compression 对 text/event-stream
 * 通常默认不压缩，但有的网关会自作主张压，这也是 SSE 被缓冲的常见原因）。</p>
 */
@RestController
@RequestMapping("/web")
public class StreamController {

    /** 与 WebLabController 保持一致：出现在 ApiResult.service 里，便于确认落到哪个模块。 */
    private static final String SERVICE = "lab-web";

    private final StreamingLab streamingLab;
    private final BackpressureLab backpressureLab;
    private final WebLabProperties props;

    public StreamController(StreamingLab streamingLab,
                            BackpressureLab backpressureLab,
                            WebLabProperties props) {
        this.streamingLab = streamingLab;
        this.backpressureLab = backpressureLab;
        this.props = props;
    }

    // ==========================================================================
    // 实验 1：三种推法
    // ==========================================================================

    /**
     * 同步：算完 5 步再一次性返回。
     *
     * <p>这个接口<b>故意做得很"笨"</b>——它就是大多数人写的第一版接口。
     * 用户点一下，白屏等 5 秒，然后看到完整结果。</p>
     *
     * <p><b>坑：返回体一定要套统一信封 {@link ApiResult}</b>。页面的 {@code api()}
     * 只认 {@code {code:200,msg,data}} 这一层，直接把业务对象当响应体会被判定成
     * "业务码不是 200"，现象是接口明明 200 了、页面却报"接口返回非 200 业务码"。
     * 信封本身不改变实验结论：{@code data} 里仍然是 {@code {mode,totalMs,events}}。</p>
     */
    @GetMapping("/lab/sync")
    public ResponseEntity<ApiResult<JSONObject>> sync(@RequestParam(value = "steps", defaultValue = "5") int steps) {
        JSONObject data = streamingLab.sync(steps);
        // 同步接口不需要任何特殊响应头：一个普通 JSON 响应，Content-Length 由容器算。
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON_UTF8)
                .body(ApiResult.ok(data).withService(SERVICE));
    }

    /**
     * 长轮询：挂起等进度，有就立刻返回，没有就等到超时返回空。
     *
     * <p><b>注意这个接口是"阻塞"的</b>：它在 Tomcat 工作线程上一直
     * {@code monitor.wait(...)} 到有进度或超时。这是长轮询的固有代价，
     * 也是它不如 SSE 的地方——代码看着简单，但每个挂起的客户端都在吃一个线程。
     * 想看这个代价：同时开 50 个浏览器标签页刷这个接口，然后看 /web/state 里的线程情况。</p>
     *
     * <p>如果要做成"不占线程"的长轮询，得用 {@code DeferredResult} 或
     * {@code AsyncContext}——那就是另一个实验了，本模块用 SSE 来展示"真正的非阻塞推送"。</p>
     */
    @GetMapping("/lab/poll")
    public ResponseEntity<ApiResult<JSONObject>> poll(
            @RequestParam(value = "taskId", defaultValue = "default") String taskId,
            @RequestParam(value = "steps", defaultValue = "5") int steps) {
        JSONObject data = streamingLab.poll(taskId, steps);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON_UTF8)
                // 长轮询的响应绝对不能缓存的：缓存层会把"这一次的进度"当成
                // 后续请求的固定答案返回，于是客户端永远看到同一个进度。
                .header(HttpHeaders.CACHE_CONTROL, "no-cache, no-store, must-revalidate")
                .header("Pragma", "no-cache")
                .body(ApiResult.ok(data).withService(SERVICE));
    }

    /**
     * SSE：一个请求、一条连接，推完 5 条进度再 complete。
     *
     * <p>事件协议见 {@link #sseHeaders()} 里的说明。前端用法：</p>
     * <pre>
     *   const es = new EventSource('/web/lab/sse/t1');
     *   es.addEventListener('progress', e =&gt; { ...JSON.parse(e.data)... });
     *   es.addEventListener('done', e =&gt; es.close());   // 服务端推完要主动 close
     * </pre>
     *
     * <p><b>为什么前端收到 done 之后必须显式 close()</b>：EventSource 的语义是
     * "断线自动重连"。服务端 {@code emitter.complete()} 对浏览器来说就是
     * "这条流正常结束了"——但 EventSource <b>不会</b>认为"结束"等于"不用再连"，
     * 它会按 retry 间隔<b>重新发起同一个 GET</b>，于是前端会看到进度条从 0 重新开始。
     * 这个"推完又从头来一遍"的现象几乎每个初学 SSE 的人都遇到过。</p>
     */
    @GetMapping(value = "/lab/sse/{taskId}", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> sse(@PathVariable("taskId") String taskId) {
        SseEmitter emitter = streamingLab.sse(taskId);
        return ResponseEntity.ok()
                .headers(sseHeaders())
                .body(emitter);
    }

    /**
     * 服务端自测：三种模式各跑一遍，汇总首字节时间。
     *
     * <p>这个接口会是本模块里<b>最慢</b>的那个（默认 5 步 × 1 秒 × 3 种模式 ≈ 15 秒+），
     * 所以页面上点它要给一个"正在跑，别急"的提示。网关的 response-timeout
     * 已经放宽到 300 秒，不用担心被掐。</p>
     */
    @GetMapping("/lab/compare")
    public ResponseEntity<ApiResult<JSONObject>> compare(
            @RequestParam(value = "steps", defaultValue = "5") int steps) {
        JSONObject data = streamingLab.compare(steps);
        return ResponseEntity.ok()
                .contentType(MediaType.APPLICATION_JSON_UTF8)
                .body(ApiResult.ok(data).withService(SERVICE));
    }

    // ==========================================================================
    // 实验 2：背压
    // ==========================================================================

    /**
     * 背压实验的 SSE 流。
     *
     * @param slowMs 模拟"客户端每收一条要读多久"。0 = 快速消费者，200 = 慢速消费者。
     *               服务端在每写一条之后 sleep 这么久，用来制造"生产快、消费慢"的落差。
     * @param count  一共推多少条
     */
    @GetMapping(value = "/lab/backpressure/start", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
    public ResponseEntity<SseEmitter> backpressure(
            @RequestParam(value = "slowMs", defaultValue = "200") int slowMs,
            @RequestParam(value = "count", defaultValue = "20") int count) {
        SseEmitter emitter = backpressureLab.start(slowMs, count);
        return ResponseEntity.ok()
                .headers(sseHeaders())
                .body(emitter);
    }

    // ==========================================================================
    // 工具
    // ==========================================================================

    /**
     * SSE 必须的三个响应头，抽出来给两处共用。
     *
     * <p>逐个说清"少了会怎样"：</p>
     * <ul>
     *   <li>{@code Content-Type: text/event-stream}：浏览器的 {@code EventSource}
     *       会校验它，类型不对直接 {@code onerror}，一行数据都收不到；</li>
     *   <li>{@code Cache-Control: no-cache}：防止中间缓存/浏览器把响应缓存。
     *       严格说这里还该带 {@code no-transform}（告诉代理"别压缩别转码"），
     *       因为压缩需要攒缓冲，会把流变成批量；</li>
     *   <li>{@code X-Accel-Buffering: no}：这是 <b>Nginx 专属</b>的私有头，
     *       用来单条请求关掉 {@code proxy_buffering}。没有它，Nginx 会攒够
     *       buffer（默认 4k/8k）才往下发，于是"实时进度"变成"卡几秒然后一次出来"。
     *       这个头对 Tomcat 本身没有任何作用——它只是写给中间的 Nginx 看的。</li>
     * </ul>
     */
    private HttpHeaders sseHeaders() {
        HttpHeaders headers = new HttpHeaders();
        headers.set(HttpHeaders.CONTENT_TYPE, MediaType.TEXT_EVENT_STREAM_VALUE + ";charset=UTF-8");
        headers.set(HttpHeaders.CACHE_CONTROL, "no-cache, no-transform");
        // 别设 Content-Length：事件流长度未知，由容器用 chunked 编码。
        headers.set("X-Accel-Buffering", "no");
        // 告诉 Nginx/CDN：这条连接不能复用给别的请求（HTTP/1.1 下 SSE 独占连接）
        headers.set(HttpHeaders.CONNECTION, "keep-alive");
        return headers;
    }

    /**
     * 暴露当前 SSE 超时配置，方便页面说明"为什么我的流 5 分钟就断了"。
     */
    @GetMapping("/lab/sse-timeout")
    public ResponseEntity<ApiResult<JSONObject>> sseTimeout() {
        JSONObject o = new JSONObject(true);
        o.put("sseTimeoutMs", props.getSseTimeoutMs());
        o.put("pollTimeoutMs", props.getPollTimeoutMs());
        o.put("stepMs", props.getStepMs());
        o.put("backpressureIntervalMs", props.getBackpressureIntervalMs());
        o.put("activeSse", streamingLab.getActiveSse());
        o.put("note", "这五个值全部来自 application.yml 的 integrated.web.*，"
                + "改 yml 重启即可让页面上的现象变样（比如把 sse-timeout-ms 改成 3000，"
                + "就能看到流在第 3 秒被服务端掐断）。");
        return ResponseEntity.ok().contentType(MediaType.APPLICATION_JSON_UTF8)
                .body(ApiResult.ok(o).withService(SERVICE));
    }
}
