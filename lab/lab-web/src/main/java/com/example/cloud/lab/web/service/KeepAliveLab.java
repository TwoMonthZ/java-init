package com.example.cloud.lab.web.service;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import com.example.cloud.lab.web.config.WebLabProperties;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 实验 4：连接复用与 Keep-Alive —— 请求数 vs 真实 TCP 连接数。
 *
 * <p><b>这个类要证明什么</b>：一个 HTTP 接口被调用 20 次，<b>不代表</b>底下开了 20 条
 * TCP 连接。HTTP/1.1 默认开 Keep-Alive：一条 TCP 连接上可以串行跑很多个请求/响应。
 * 本实验的判定方法极其朴素但极其可靠——<b>数端口</b>：</p>
 * <pre>
 *   客户端每次建新连接，操作系统都会分配一个新的<b>源端口</b>
 *   （ephemeral port，Linux 默认 32768-60999，Windows 默认 49152-65535）；
 *   服务端通过 request.getRemotePort() 就能看到这个数字。
 *     20 个请求 → 20 个不同的 remotePort  ⇒ 每次都是新连接，没复用
 *     20 个请求 → 1 个 remotePort         ⇒ 复用了，20 个请求共享 1 条 TCP
 * </pre>
 * <p>为什么不数"服务端侧连接数"？因为那条路太脏：Netty 要 {@code ChannelGroup}，
 * Tomcat 要 {@code ProtocolHandler} 的 MBean，还得区分 BIO/NIO/APR。
 * 而 remotePort 是<b>协议内明文可见</b>的，跟容器实现无关，也不需要任何脏反射。</p>
 *
 * <p><b>Keep-Alive 的收益是什么</b>：省掉<b>两次握手</b>的往返。</p>
 * <ul>
 *   <li>省 TCP 三次握手：同机房约 0.1~0.5ms，跨公网 30~100ms（RTT 就是这么多）；</li>
 *   <li>省 TLS 握手（HTTPS 场景）：TLS 1.2 完整握手 2-RTT + 密钥交换，
 *       比三次握手贵得多，一次 100~300ms；TLS 1.3 也还有 1-RTT；</li>
 *   <li>省慢启动：新 TCP 连接的拥塞窗口从 10 个 MSS 开始，传不了多少就限速；
 *       复用连接时窗口已经涨大，吞吐立刻上满。</li>
 * </ul>
 * <p>所以"连接池"不只是省资源，它直接决定<b>吞吐量</b>。这就是为什么生产上
 * 一定要配连接池，而不是每次 new 一个客户端。</p>
 *
 * <p><b>连接池的三个经典坑</b>（本实验的 phaser 参数各自对应一条）：</p>
 * <ol>
 *   <li><b>连接不归还（泄漏）</b>：从池里 borrow 了，出错路径上没 return。
 *       池子很快被抽干，之后所有请求都在 borrow 处排队等超时。
 *       本实验的第四阶段（只读一半就 close）就是这个坑的 HTTP 版：
 *       连接没被"干净地"还给池子，客户端只能丢弃它。</li>
 *   <li><b>归还前没读完响应体 ⇒ 连接被污染</b>。这是最隐蔽的一个：
 *       你只读了响应的一部分就 close，剩下的字节还躺在 socket 缓冲区里。
 *       如果这条连接被放回池子，下一个请求就会读到<b>上一个请求残留的响应体</b>——
 *       表现为"偶尔解析 JSON 失败""偶尔拿到别人的数据"，而且不可复现。
 *       所有成熟客户端（Apache HttpClient、OkHttp）的处理都是：<b>读不完就丢弃连接</b>，
 *       绝不归还。本实验用"只读 2 个字节就 close"来复现这个分支。</li>
 *   <li><b>池大小与服务端 maxConnections 不匹配</b>：客户端池 200、服务端
 *       {@code server.tomcat.max-connections=100}，多出来的连接会在服务端排队或被拒；
 *       反过来服务端大、客户端小，则服务端资源空转。两边要一起算：
 *       服务端接收能力 ≥ 所有上游实例数 × 每个实例的池大小 × 冗余系数。</li>
 * </ol>
 */
@Service
public class KeepAliveLab {

    private static final Logger log = LoggerFactory.getLogger(KeepAliveLab.class);

    private final WebLabProperties props;
    private final int port;

    /**
     * 服务端观测到的源端口 → 该连接上打了多少次请求。
     *
     * <p>用 {@link ConcurrentHashMap} 的 {@code merge} 计数，而不是 {@code get}+{@code put}：
     * 后者在两个并发请求命中同一端口时会计错（经典 check-then-act）。
     * key 用字符串 {@code "addr:port"}，顺带把 IPv6 和 127.0.0.1 一起处理了。</p>
     */
    private final Map<String, AtomicInteger> observedPorts = new ConcurrentHashMap<String, AtomicInteger>();
    /** 本次实验的总命中次数（服务端侧计数，和客户端发起的请求数对账用） */
    private final AtomicInteger observedHits = new AtomicInteger();

    public KeepAliveLab(WebLabProperties props, @Value("${server.port:8187}") int port) {
        this.props = props;
        this.port = port;
    }

    // ==========================================================================
    // 服务端侧：每个被请求的接口都调一次，记录"这条请求是从哪个源端口来的"
    // ==========================================================================

    /**
     * 记录一次服务端命中。由 {@code /web/lab/keepalive/ping} 调用（等价于一个 Filter，
     * 但少一层组件、少一个文件——本实验只需要"每个请求记一笔"这个最小能力）。
     *
     * @return 这条连接上到目前为止的第几次请求（从 1 开始）
     */
    public int recordHit(String remoteAddr, int remotePort) {
        String key = remoteAddr + ":" + remotePort;
        observedHits.incrementAndGet();
        AtomicInteger counter = observedPorts.get(key);
        if (counter == null) {
            AtomicInteger fresh = new AtomicInteger();
            AtomicInteger prev = observedPorts.putIfAbsent(key, fresh);
            counter = (prev != null) ? prev : fresh;
        }
        return counter.incrementAndGet();
    }

    // ==========================================================================
    // 客户端侧：用 HttpURLConnection 真的打 N 次
    // ==========================================================================

    /**
     * 跑一组对照实验。四个阶段各打 N 次，唯一变量是"怎么用连接"：
     *
     * <pre>
     *   阶段                  预期 distinctRemotePorts    说明
     *   ─────────────────────────────────────────────────────────────────────
     *   1. 禁用 keep-alive     = requests               每次都 Connection: close + 新连接
     *   2. 正常复用            = 1（或很少几个）        默认行为，读完 body、正确 close
     *   3. 复用 + 长间隔       &gt; 1                   连接在池里被 TTL 淘汰后又重连
     *   4. 只读一半就 close     = requests               响应体没读完，连接被污染只能丢弃
     * </pre>
     */
    public JSONObject run(int requests, int idleGapMs) {
        final int n = Math.max(1, Math.min(requests, Math.max(1, props.getMaxKeepAliveRequests())));
        final int gap = Math.max(0, Math.min(idleGapMs, 8000));

        List<JSONObject> phases = new ArrayList<JSONObject>();
        // 第一阶段的端口集合要先清空，否则会混进上一阶段的数据。
        phases.add(phase("disable-keep-alive", n, 0, Mode.DISABLE_KEEP_ALIVE));
        phases.add(phase("keep-alive", n, 0, Mode.KEEP_ALIVE));
        if (gap > 0) {
            phases.add(phase("keep-alive-with-gap", n, gap, Mode.KEEP_ALIVE));
        }
        phases.add(phase("partial-read", n, 0, Mode.PARTIAL_READ));

        JSONObject primary = phases.get(1);
        JSONObject o = new JSONObject(true);
        o.put("requests", n);
        // 顶层字段按约定的最小契约给：以"正常复用"阶段为准，这是实验要证明的那个结论。
        o.put("distinctRemotePorts", primary.getIntValue("distinctRemotePorts"));
        o.put("reused", n - primary.getIntValue("distinctRemotePorts"));
        o.put("idleGapMs", gap);
        o.put("phases", phases);
        o.put("note", buildNote(n, phases));
        o.put("conclusion", "请求数 ≠ 连接数。看第 2 阶段：打了 " + n + " 次，服务端只看到 "
                + primary.getIntValue("distinctRemotePorts") + " 个源端口 —— 一条 TCP 上串行跑了 "
                + n + " 个请求，省掉了 " + (n - 1) + " 次 TCP 握手（HTTPS 下还省了 " + (n - 1)
                + " 次 TLS 握手）。第 1、4 阶段端口数等于请求数，是因为 Connection: close 或"
                + "响应体没读完 —— 后者的连接在被放回池子之前就被丢弃了，"
                + "这就是'归还前必须读完响应体'这条铁律的由来。");
        return o;
    }

    /** 单个阶段的执行 + 统计。 */
    private JSONObject phase(String name, int n, int gapMs, Mode mode) {
        // 每阶段都重置观测表：不然端口集合会跨阶段污染，结论就不可信了。
        observedPorts.clear();
        observedHits.set(0);
        long t0 = System.currentTimeMillis();
        Map<String, AtomicInteger> perPhase = new LinkedHashMap<String, AtomicInteger>();
        int ok = 0;
        int failed = 0;
        String lastError = null;
        for (int i = 0; i < n; i++) {
            if (gapMs > 0 && i > 0) {
                sleepQuietly(gapMs);
            }
            try {
                String usedPort = oneRequest(mode);
                ok++;
                if (usedPort != null) {
                    AtomicInteger c = perPhase.get(usedPort);
                    if (c == null) {
                        c = new AtomicInteger();
                        perPhase.put(usedPort, c);
                    }
                    c.incrementAndGet();
                }
            } catch (Exception e) {
                failed++;
                lastError = e.getClass().getSimpleName() + ": " + e.getMessage();
            }
        }
        long cost = System.currentTimeMillis() - t0;

        // 服务端视角的端口集合才是权威答案；客户端视角（perPhase）只是拿来对账。
        List<String> ports = new ArrayList<String>(observedPorts.keySet());
        Collections.sort(ports);
        JSONArray portDetail = new JSONArray();
        for (String p : ports) {
            JSONObject d = new JSONObject(true);
            d.put("remote", p);
            d.put("hits", observedPorts.get(p).get());
            portDetail.add(d);
        }

        JSONObject o = new JSONObject(true);
        o.put("name", name);
        o.put("requests", n);
        o.put("okCount", ok);
        o.put("failedCount", failed);
        o.put("lastError", lastError);
        o.put("distinctRemotePorts", ports.size());
        o.put("reused", Math.max(0, n - ports.size()));
        o.put("serverObservedHits", observedHits.get());
        o.put("costMs", cost);
        o.put("perRequestAvgMs", n == 0 ? 0 : Math.round(cost * 1.0 / n));
        o.put("ports", portDetail);
        o.put("clientSidePorts", perPhase.size());
        o.put("note", phaseNote(name, n, ports.size(), gapMs));
        log.info("keep-alive 阶段 {}: requests={} distinctPorts={} cost={}ms", name, n, ports.size(), cost);
        return o;
    }

    private String phaseNote(String name, int n, int distinct, int gapMs) {
        if ("disable-keep-alive".equals(name)) {
            return "显式发了 Connection: close。服务端在响应末尾也带 Connection: close 并主动关连接，"
                    + "所以 " + n + " 个请求 = " + distinct + " 条 TCP。"
                    + "代价就是每次都要重新三次握手（HTTPS 还要重新 TLS 握手）。";
        }
        if ("keep-alive".equals(name)) {
            return "默认行为：读完响应体、把 InputStream 关掉，连接就干净地回到 KeepAliveCache 里，"
                    + "下一个请求复用它。" + n + " 个请求只用了 " + distinct + " 个源端口。"
                    + "这就是连接池的全部价值所在——前提是'读完'和'关对'。";
        }
        if ("keep-alive-with-gap".equals(name)) {
            return "每个请求之间故意空闲 " + gapMs + "ms。HttpURLConnection 的 KeepAliveCache 默认只保留 "
                    + "5 秒，超过就被淘汰（socket 被关闭），下次请求只能重连。"
                    + "本阶段看到 " + distinct + " 个端口——如果 gapMs 已超过 5000，"
                    + "这里会明显多于第 2 阶段。这就是'连接池 idle 超时要和下游 keepalive_timeout 对齐'的原因。";
        }
        if ("partial-read".equals(name)) {
            return "每次只读响应体的前 2 个字节就 close。响应体没读完，"
                    + "剩下的字节还躺在 socket 缓冲区里，这条连接<b>不可复用</b>——"
                    + "否则下一个请求会读到上一个请求的残留。所以 " + n + " 个请求用了 " + distinct
                    + " 条新连接。这是连接池第二大坑：归还前没读完响应体。";
        }
        return "";
    }

    /** 一次请求的四种"用法"。返回值是服务端视角的 key（从响应体里解析出来）。 */
    private String oneRequest(Mode mode) throws IOException {
        String url = "http://127.0.0.1:" + port + "/web/lab/keepalive/ping";
        HttpURLConnection conn = null;
        try {
            URL u = new URL(url);
            conn = (HttpURLConnection) u.openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(2000);
            conn.setReadTimeout(3000);
            // 关键：必须置 false，否则 HttpURLConnection 会走 POST 的缓冲逻辑（对 GET 无影响，
            // 但一旦你要发 body 又忘了置 false，会得到一个莫名其妙的 411 或者被改成 POST）。
            conn.setDoOutput(false);
            if (mode == Mode.DISABLE_KEEP_ALIVE) {
                // 让 JVM 不要复用：这个 header 会一路传到服务端，Tomcat 收到后
                // 在响应里也回 Connection: close，然后主动关连接。
                conn.setRequestProperty("Connection", "close");
            } else {
                // 显式 keep-alive：HttpURLConnection 默认就是 keep-alive，
                // 但写出来更能说明"这行不是可有可无的"。
                conn.setRequestProperty("Connection", "keep-alive");
            }
            int code = conn.getResponseCode();
            if (code != 200) {
                throw new IOException("状态码 " + code);
            }
            InputStream in = conn.getInputStream();
            String body;
            if (mode == Mode.PARTIAL_READ) {
                // 故意只读 2 个字节。真实世界里这是"Jackson 解析到一半抛异常就 close()"的场景。
                // 注意：这里读到的是响应体的开头（"{..."），剩下的字节留在 socket 里。
                byte[] two = new byte[2];
                int read = in.read(two, 0, 2);
                body = null;
                if (read < 0) {
                    log.debug("响应体比预期短");
                }
            } else {
                body = readFully(in);
            }
            in.close();
            // 解析响应体里服务端回带的 "youArePort" 字段 —— 来自服务端自己看到的 remotePort，
            // 用它可以在客户端侧独立验证"这次用的是不是新连接"。
            if (body == null) {
                return null;
            }
            int i = body.indexOf("\"remotePort\":");
            if (i < 0) {
                return null;
            }
            int start = i + "\"remotePort\":".length();
            int end = start;
            while (end < body.length() && Character.isDigit(body.charAt(end))) {
                end++;
            }
            if (end <= start) {
                return null;
            }
            return "127.0.0.1:" + body.substring(start, end);
        } finally {
            // disconnect() 的语义坑：对于流式连接，它会关闭 socket；
            // 对于已经读完并归还到 KeepAliveCache 的连接，它只是把这条 HttpURLConnection
            // 标记为"不再使用"，<b>不会</b>关掉底层 socket —— 连接仍然留在池里可被复用。
            // 所以"每个请求都 disconnect() 就不会复用"是个常见误解。
            if (conn != null) {
                conn.disconnect();
            }
        }
    }

    /**
     * 完整读完响应体。
     *
     * <p><b>为什么必须真的"读完"而不是"读一个大概"</b>：HttpURLConnection 只有在
     * 遇到流末尾（read() 返回 -1）时，才会把连接标记为可复用并放回 KeepAliveCache。
     * 用 {@code ByteArrayOutputStream} 循环读到 -1 是最稳的写法；
     * 用 {@code IOUtils.toString} 之类也是一样的道理。反过来，
     * 用 {@code read(buf, 0, len)} 只读一次就 close —— 如果是分块传输，
     * 大概率没读完，连接就废了。</p>
     */
    private static String readFully(InputStream in) throws IOException {
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        byte[] buf = new byte[256];
        int r;
        while ((r = in.read(buf)) != -1) {
            bos.write(buf, 0, r);
        }
        return new String(bos.toByteArray(), "UTF-8");
    }

    private String buildNote(int n, List<JSONObject> phases) {
        StringBuilder sb = new StringBuilder();
        sb.append("每次请求都新建 TCP？数据说话：");
        for (JSONObject p : phases) {
            sb.append("[").append(p.getString("name")).append("] ").append(p.getIntValue("requests"))
                    .append(" 个请求 → ").append(p.getIntValue("distinctRemotePorts"))
                    .append(" 条连接；");
        }
        sb.append("服务端只认 remotePort 这一个事实：端口相同就是同一条 TCP。");
        sb.append("所以'我的接口 QPS 高但连接数很低'不是 bug，是 Keep-Alive 在干活；");
        sb.append("反过来'每条请求都新连接'通常意味着客户端没读完响应体、或者服务端配了 Connection: close。");
        return sb.toString();
    }

    /** 四种"用法"的枚举，比传一堆 boolean 清楚。 */
    private enum Mode {
        /** 显式 Connection: close，不复用 */
        DISABLE_KEEP_ALIVE,
        /** 默认复用 */
        KEEP_ALIVE,
        /** 只读一部分响应体就关闭 */
        PARTIAL_READ
    }

    /** 给 /web/state 观察用。 */
    public int getObservedHits() {
        return observedHits.get();
    }

    /** 给 /web/state 观察用：当前观测到的不同源端口数。 */
    public int getObservedPortCount() {
        return observedPorts.size();
    }

    public void reset() {
        observedPorts.clear();
        observedHits.set(0);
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
