package com.example.cloud.netty.web;

import com.example.cloud.netty.config.NettyProperties;
import com.example.cloud.netty.core.NettyProbeClient;
import com.example.cloud.netty.core.NettyServer;
import com.example.cloud.netty.service.ByteBufLabService;
import com.example.cloud.netty.service.LatencyLabService;
import com.example.cloud.netty.service.NettyServerRegistry;
import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import java.lang.management.ManagementFactory;
import java.lang.management.MemoryUsage;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Netty 学习服务的 HTTP 入口 —— 给页面用的"遥控器"。
 *
 * <p>本服务同时开着三个端口，职责分得很清楚：</p>
 * <pre>
 *   8085  HTTP   ← 就是这个 Controller，给浏览器用（Spring MVC / Tomcat）
 *   9099  TCP    ← blocking 演示：命令跑在 EventLoop 线程上
 *   9098  TCP    ← offloaded 演示：命令交给独立业务线程池
 * </pre>
 *
 * <p><b>为什么实验接口不放在 TCP 端口上做</b>：TCP 端口是用来"被探测"的，
 * 它要尽量简单、纯粹，只演示线程模型这一件事。把"发起 8 个并发请求并统计耗时"
 * 这种编排逻辑放进去，会让 TCP 服务的代码变成实验工具，反而看不清 Netty 本身。
 * 所以编排一律放在 HTTP 这一侧，TCP 侧保持"收到一行、回一行"的最小形态。</p>
 *
 * <p><b>为什么统一包一层 {@code {code,msg,data}}</b>：与本项目其它服务保持一致
 * （网关、前端都按这个形状解析），页面里统一取 {@code data}。本模块不依赖
 * integrated-common，所以这个包装在本类末尾手写（见 {@code ok()}）。</p>
 */
@RestController
@RequestMapping("/netty")
public class NettyController {

    private static final Logger log = LoggerFactory.getLogger(NettyController.class);

    /** 命令清单：页面的"命令台"直接渲染这张表，不在前端硬编码。 */
    private static final String[][] COMMANDS = {
            {"PING", "PING", "最简单的往返。用来测纯粹的网络+调度开销，正常在 1ms 内。"},
            {"ECHO", "ECHO <文本>", "把 <文本> 原样带回来。用来验证编解码与粘包处理。"},
            {"TIME", "TIME", "返回服务端当前时间。最直观地证明\"服务端真的在处理\"。"},
            {"SLOW", "SLOW <毫秒>", "在业务线程上 Thread.sleep 指定毫秒。这是本服务的核心："
                    + "同样的命令，blocking 服务上会卡住该 EventLoop 的所有连接，offloaded 上只占一个业务线程。"},
            {"WHO", "WHO", "返回当前连接数。配合\"打开多个终端\"能直观看到连接数变化。"},
            {"BYE", "BYE", "服务端主动关闭连接。用来演示优雅关闭与 channelInactive 回调。"}
    };

    private final NettyServerRegistry registry;
    private final NettyProperties props;
    private final LatencyLabService latencyLab;
    private final ByteBufLabService byteBufLab;

    public NettyController(NettyServerRegistry registry, NettyProperties props,
                           LatencyLabService latencyLab, ByteBufLabService byteBufLab) {
        this.registry = registry;
        this.props = props;
        this.latencyLab = latencyLab;
        this.byteBufLab = byteBufLab;
    }

    // ------------------------------------------------------------------
    // 概览
    // ------------------------------------------------------------------

    /**
     * 服务总览：两个 TCP 服务的运行状态 + 关键配置。
     *
     * <p>页面首选这个接口，因为"每个参数都能在别处对上号"是本服务的教学前提：
     * 页面上显示的 workerThreads=2，就是 EventLoop 真的只有 2 条线程。</p>
     */
    @GetMapping("/state")
    public Map<String, Object> state() {
        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("service", "integrated-netty-service");
        data.put("httpPort", Integer.valueOf(port()));
        data.put("servers", registry.serverViews());
        data.put("workerThreads", Integer.valueOf(registry.getWorkerThreads()));
        data.put("businessThreads", Integer.valueOf(registry.getBusinessThreads()));
        data.put("idleSeconds", Integer.valueOf(registry.getIdleSeconds()));
        data.put("maxFrameLength", Integer.valueOf(registry.getMaxFrameLength()));
        data.put("clientTimeoutMs", Integer.valueOf(registry.getProbeTimeoutMs()));
        data.put("maxSlowMillis", Integer.valueOf(registry.getMaxSlowMillis()));
        data.put("labMaxConcurrency", Integer.valueOf(registry.getLabMaxConcurrency()));
        return ok(data);
    }

    /**
     * 更细的运行指标：两个 TCP 服务的计数器 + JVM 概况。
     *
     * <p>带上 JVM 堆信息是为了对照：如果 blocking 模式下反复压 SLOW 命令，
     * 堆不会涨（sleep 不分配内存），但连接数会堆——这正是"线程被占住"的特征。</p>
     */
    @GetMapping("/metrics")
    public Map<String, Object> metrics() {
        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("servers", registry.serverViews());

        MemoryUsage heap = ManagementFactory.getMemoryMXBean().getHeapMemoryUsage();
        Map<String, Object> jvm = new LinkedHashMap<String, Object>();
        jvm.put("heapUsedMb", Long.valueOf(heap.getUsed() / 1024L / 1024L));
        jvm.put("heapMaxMb", Long.valueOf(heap.getMax() / 1024L / 1024L));
        jvm.put("threads", Integer.valueOf(ManagementFactory.getThreadMXBean().getThreadCount()));
        jvm.put("uptimeSeconds", Long.valueOf(ManagementFactory.getRuntimeMXBean().getUptime() / 1000L));
        data.put("jvm", jvm);
        return ok(data);
    }

    /** 命令清单（页面渲染用，避免前后端各写一份容易漂移）。 */
    @GetMapping("/commands")
    public Map<String, Object> commands() {
        List<Map<String, Object>> list = new ArrayList<Map<String, Object>>();
        for (String[] row : COMMANDS) {
            Map<String, Object> m = new LinkedHashMap<String, Object>();
            m.put("name", row[0]);
            m.put("syntax", row[1]);
            m.put("desc", row[2]);
            list.add(m);
        }
        return ok(list);
    }

    // ------------------------------------------------------------------
    // 单条命令探测
    // ------------------------------------------------------------------

    /**
     * 对一个 TCP 服务发一条命令，返回响应与耗时。
     *
     * <p>请求体：{@code {"server":"blocking","command":"PING","timeoutMs":3000}}</p>
     *
     * <p>耗时拆成 {@code connectMs} / {@code responseMs} 两段返回：这样能看到
     * "连接建立"与"业务处理"各占多少。本机连接通常 &lt; 1ms，
     * 如果 SLOW 300 的结果是 responseMs≈300、connectMs≈0，就说明时间真的花在业务上。</p>
     */
    @PostMapping("/probe")
    public Map<String, Object> probe(@RequestBody(required = false) String body) {
        JSONObject req = parse(body);
        String serverName = req.getString("server");
        String command = req.getString("command");
        if (command == null || command.trim().isEmpty()) {
            throw new IllegalArgumentException("command 不能为空");
        }
        NettyServer server = registry.byName(serverName);
        if (server == null) {
            throw new IllegalArgumentException("未知的 server：" + serverName + "，只支持 blocking / offloaded");
        }
        if (!server.isRunning()) {
            throw new IllegalStateException("server [" + server.getName() + "] 没有在运行。"
                    + "请先看 /netty/state 里的 running 字段与启动日志（常见原因：端口被占用）。");
        }
        int timeoutMs = req.getIntValue("timeoutMs");
        if (timeoutMs <= 0) {
            timeoutMs = props.getProbeTimeoutMs();
        }

        NettyProbeClient.ProbeResult r = NettyProbeClient.send(server.getPort(), command.trim(), timeoutMs);

        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("server", server.getName());
        data.put("port", Integer.valueOf(server.getPort()));
        data.put("command", command.trim());
        data.put("response", r.response);
        data.put("connectMs", Long.valueOf(r.connectMs));
        data.put("responseMs", Long.valueOf(r.responseMs));
        data.put("elapsedMs", Long.valueOf(r.getTotalMs()));
        data.put("threadModel", server.isOffloaded()
                ? "业务在独立线程池（" + props.getBusinessThreads() + " 线程）上执行"
                : "业务在 EventLoop 线程上执行（" + registry.getWorkerThreads() + " 条线程）");
        return ok(data);
    }

    // ------------------------------------------------------------------
    // 广播
    // ------------------------------------------------------------------

    /**
     * 向某个服务的所有已连接客户端广播一行文本。
     *
     * <p>用来演示 {@code ChannelGroup}：Netty 没有内置的"广播 API"，但
     * {@link io.netty.channel.group.DefaultChannelGroup} 就是为这个场景准备的——
     * 它自动忽略已关闭的通道，不用手写 for 循环 + 存活判断。</p>
     *
     * <p>请求体：{@code {"server":"blocking","message":"hello"}}</p>
     */
    @PostMapping("/broadcast")
    public Map<String, Object> broadcast(@RequestBody(required = false) String body) {
        JSONObject req = parse(body);
        String serverName = req.getString("server");
        String message = req.getString("message");
        if (message == null || message.trim().isEmpty()) {
            throw new IllegalArgumentException("message 不能为空");
        }
        NettyServer server = registry.byName(serverName);
        if (server == null) {
            throw new IllegalArgumentException("未知的 server：" + serverName + "，只支持 blocking / offloaded");
        }
        if (!server.isRunning()) {
            throw new IllegalStateException("server [" + server.getName() + "] 没有在运行，无法广播。");
        }
        int sent = server.broadcast(message.trim());

        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("server", server.getName());
        data.put("sent", Integer.valueOf(sent));
        data.put("message", "[广播] " + message.trim());
        data.put("hint", sent == 0
                ? "当前没有任何客户端连接。广播是把数据写给已存在的连接，"
                  + "不会缓存给未来的连接——用 nc/telnet 连上再看，或者用页面上的命令台先连一下。"
                : "已写给 " + sent + " 个连接。每个开着终端的人都会看到这一行。");
        return ok(data);
    }

    // ------------------------------------------------------------------
    // 实验一：线程模型（blocking vs offloaded）
    // ------------------------------------------------------------------

    /**
     * 并发延迟实验：对同一个服务并发发 N 条命令，比较总耗时。
     *
     * <p>请求体：{@code {"server":"blocking","command":"SLOW 300","concurrency":8}}</p>
     *
     * <p>预期结果（workerThreads=2、businessThreads=4）：</p>
     * <ul>
     *   <li>blocking 8 并发 × 300ms → 1200~2400ms，因为只有 2 条 EventLoop 线程在扛，
     *       最坏情况是 8 条请求排队在 2 条线程上。</li>
     *   <li>offloaded 8 并发 × 300ms → 约 600ms，4 个业务线程分两轮跑完。</li>
     * </ul>
     * <p>两组数字的比值就是"不要在 EventLoop 上做阻塞操作"这句话的价格。</p>
     */
    @PostMapping("/lab/latency")
    public Map<String, Object> latency(@RequestBody(required = false) String body) {
        JSONObject req = parse(body);
        String serverName = req.getString("server");
        String command = req.getString("command");
        int concurrency = req.getIntValue("concurrency");
        if (concurrency <= 0) {
            concurrency = 8;
        }
        return ok(latencyLab.run(serverName, command, concurrency));
    }

    // ------------------------------------------------------------------
    // 实验二：ByteBuf
    // ------------------------------------------------------------------

    /**
     * 跑一遍 ByteBuf 的 7 步演示，返回每一步的静态快照。
     *
     * <p>POST 而不是 GET：它虽然不写任何持久化状态，但内部真的会分配并释放内存，
     * 语义上是一次"执行操作"，用 POST 更准确（也避免浏览器/代理缓存结果）。</p>
     */
    @PostMapping("/lab/bytebuf")
    public Map<String, Object> bytebuf() {
        return ok(byteBufLab.run());
    }

    // ------------------------------------------------------------------
    // 实验三：管线可视化
    // ------------------------------------------------------------------

    /**
     * 返回两个服务的 pipeline 结构（页面画成管道图）。
     *
     * <p>两条管线的处理器完全相同，唯一差别在最后那个 {@code handler} 的执行线程——
     * 这正好是页面想强调的点：<b>代码没变，线程模型变了，行为就完全不同。</b></p>
     */
    @GetMapping("/lab/pipeline")
    public Map<String, Object> pipeline() {
        List<Map<String, Object>> servers = new ArrayList<Map<String, Object>>();
        for (NettyServer s : registry.all()) {
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("name", s.getName());
            item.put("port", Integer.valueOf(s.getPort()));
            item.put("running", Boolean.valueOf(s.isRunning()));
            item.put("threadModel", s.isOffloaded()
                    ? "业务在独立线程池（" + registry.getBusinessThreads() + " 线程）"
                    : "业务在 EventLoop 线程（" + registry.getWorkerThreads() + " 线程）");
            item.put("handlers", handlers(s));
            servers.add(item);
        }
        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("servers", servers);
        data.put("direction", "入站（读）从上到下流过 pipeline；出站（写）从下往上回流。"
                + "所以 encoder 在 decoder 后面，但写响应时先经过 encoder。");
        data.put("frameProtocol", "行文本协议：以 \\r\\n 结尾。可以用 nc 127.0.0.1 9099 手工敲命令。");
        return ok(data);
    }

    /**
     * 一条管线的处理器清单。
     *
     * <p>这些是<b>写死</b>的，不去反射真实 pipeline：真实 pipeline 每个连接一份，
     * 页面要的是"结构说明"而不是某个连接的瞬时状态。写死的好处是能带上
     * 每个 handler 的"为什么放这个位置"的解释，这比反射出类名有用得多。</p>
     */
    private List<Map<String, Object>> handlers(NettyServer s) {
        List<Map<String, Object>> list = new ArrayList<Map<String, Object>>();
        list.add(handler("idle", "IdleStateHandler",
                "读空闲 " + registry.getIdleSeconds() + " 秒就触发事件。放最前面是因为它只看"
                        + "\"有没有数据进来\"，与数据内容无关；放在解码器后面反而会被半包影响。"));
        list.add(handler("frame", "LineBasedFrameDecoder",
                "按 \\n 切帧，单行上限 " + registry.getMaxFrameLength() + " 字节。解决 TCP 粘包/半包："
                        + "一条命令可能被拆成多个 TCP 包，也可能多条命令挤在一个包里。"
                        + "超过上限抛 TooLongFrameException 并断开——这是防内存打爆的自我保护。"));
        list.add(handler("decoder", "StringDecoder",
                "ByteBuf → String。它内部用 CharsetDecoder 保留状态，"
                        + "所以一个 UTF-8 汉字被切在两个 TCP 包中间也能正确拼回。"));
        list.add(handler("encoder", "StringEncoder",
                "String → ByteBuf，出站方向。虽然写在 decoder 后面，但写响应时是从后往前回流，"
                        + "所以实际先经过它。这种\"声明顺序与执行方向相反\"是 Netty 新手最容易搞混的点。"));
        list.add(handler("handler", "CommandHandler",
                s.isOffloaded()
                        ? "业务处理器。本服务把命令交给独立线程池（" + registry.getBusinessThreads()
                          + " 线程），EventLoop 立刻返回去处理下一个连接。"
                        : "业务处理器。本服务直接在 EventLoop 线程上执行命令，SLOW 会卡住该线程上的所有连接。"));
        return list;
    }

    private static Map<String, Object> handler(String name, String type, String note) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("name", name);
        m.put("type", type);
        m.put("note", note);
        return m;
    }

    // ------------------------------------------------------------------
    // 工具
    // ------------------------------------------------------------------

    /**
     * 当前 HTTP 端口，用于页面显示。
     *
     * <p>用 {@code @Value} 注入而不是读 {@code System.getProperty("server.port")}：
     * 端口可能来自 application.yml（而不是命令行 -D），读系统属性会拿不到、
     * 悄悄退回默认值，页面上就显示了一个错端口。</p>
     */
    @org.springframework.beans.factory.annotation.Value("${server.port:8085}")
    private int httpPort;

    private int port() {
        return httpPort;
    }

    // ------------------------------------------------------------------
    // 错误处理
    // ------------------------------------------------------------------

    /**
     * 把参数错误转成 400，并且把"人话原因"放在 msg 里。
     *
     * <p>不这么做的话 Spring 默认返回 500 + 一大段堆栈，页面只能显示"服务器内部错误"，
     * 而本服务的错误几乎都是"用户填的参数不对"（未知 server 名、命令为空、并发超限），
     * 这些必须让用户看得懂。</p>
     */
    @org.springframework.web.bind.annotation.ExceptionHandler(IllegalArgumentException.class)
    public org.springframework.http.ResponseEntity<Map<String, Object>> onBadRequest(IllegalArgumentException e) {
        return fail(400, e.getMessage());
    }

    /** 状态类错误（server 没在运行、端口被占用）→ 409，比 500 准确。 */
    @org.springframework.web.bind.annotation.ExceptionHandler(IllegalStateException.class)
    public org.springframework.http.ResponseEntity<Map<String, Object>> onConflict(IllegalStateException e) {
        return fail(409, e.getMessage());
    }

    /** 兜底：真的崩了也要给出结构化的 msg，页面不用去猜。 */
    @org.springframework.web.bind.annotation.ExceptionHandler(Exception.class)
    public org.springframework.http.ResponseEntity<Map<String, Object>> onError(Exception e) {
        log.error("[NETTY] 接口异常", e);
        String msg = e.getMessage();
        if (msg == null || msg.isEmpty()) {
            msg = e.getClass().getSimpleName();
        }
        return fail(500, "服务器内部错误：" + msg);
    }

    private static org.springframework.http.ResponseEntity<Map<String, Object>> fail(int status, String msg) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("code", Integer.valueOf(status));
        m.put("msg", msg);
        m.put("data", null);
        m.put("service", "integrated-netty-service");
        m.put("timestamp", Long.valueOf(System.currentTimeMillis()));
        return org.springframework.http.ResponseEntity
                .status(org.springframework.http.HttpStatus.valueOf(status)).body(m);
    }

    /** 请求体是 String（不用 @RequestBody JSONObject），这样非法 JSON 能给出明确提示。 */
    private static JSONObject parse(String body) {
        if (body == null || body.trim().isEmpty()) {
            return new JSONObject();
        }
        try {
            JSONObject o = JSON.parseObject(body);
            return o == null ? new JSONObject() : o;
        } catch (RuntimeException e) {
            throw new IllegalArgumentException("请求体不是合法 JSON：" + e.getMessage());
        }
    }

    /**
     * 统一响应包装：{@code {code,msg,data,service,timestamp}}。
     *
     * <p>本模块故意不依赖 integrated-common（那会拉起两级缓存的自动装配，
     * 对学 Netty 是噪音），所以这里手写这 5 个字段，形状与本项目其它服务保持一致，
     * 页面侧可以用同一套解包逻辑。</p>
     */
    private static Map<String, Object> ok(Object data) {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("code", Integer.valueOf(200));
        m.put("msg", "ok");
        m.put("data", data);
        m.put("service", "integrated-netty-service");
        m.put("timestamp", Long.valueOf(System.currentTimeMillis()));
        return m;
    }
}
