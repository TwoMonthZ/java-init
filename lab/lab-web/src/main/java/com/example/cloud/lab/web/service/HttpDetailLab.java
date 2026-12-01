package com.example.cloud.lab.web.service;

import com.alibaba.fastjson.JSONArray;
import com.alibaba.fastjson.JSONObject;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

import javax.servlet.http.HttpServletRequest;
import java.io.UnsupportedEncodingException;
import java.nio.charset.Charset;
import java.util.Collections;
import java.util.Enumeration;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 实验 6：HTTP 细节对照表 —— 把一个请求的"原始面貌"摊开给你看。
 *
 * <p><b>这个类要证明什么</b>：日常写 Controller 只关心 {@code @RequestParam}
 * 和 {@code @RequestBody}，很容易忘记底下那一层 HTTP 报文长什么样。
 * 一旦排查线上问题（"为什么这个 header 没传过来""为什么中文乱码""为什么 remoteAddr 是网关的 IP"），
 * 你就必须能背出报文里到底有哪几样东西。这个接口把它们一次性列出来。</p>
 *
 * <p><b>第一个大坑：Content-Type 里的 charset 决定服务端怎么解 body</b></p>
 * <pre>
 *   Content-Type                                 默认 charset（无显式 charset 时）
 *   ─────────────────────────────────────────────────────────────────────────────
 *   application/json                             UTF-8（RFC 8259 规定，JSON 必须是 UTF-8）
 *   application/x-www-form-urlencoded            ISO-8859-1（Servlet 规范的默认值！）
 *   text/plain / text/html                       ISO-8859-1
 *   multipart/form-data                          -（每段自己的 header 决定）
 * </pre>
 * <p><b>{@code application/x-www-form-urlencoded} 默认 ISO-8859-1 是中文乱码的头号来源。</b>
 * 而且是"双重坑"：</p>
 * <ol>
 *   <li>浏览器一般会按页面编码（UTF-8）编码表单，<b>但不会</b>在 Content-Type 里写上
 *       {@code charset=UTF-8}；</li>
 *   <li>服务端收到后按 ISO-8859-1 解码，于是 UTF-8 的三字节汉字被当成三个
 *       独立的 Latin-1 字符 → 典型的"锟斤拷"或"ï¿½ï¿½"。</li>
 * </ol>
 * <p>解法有两个层次：①Tomcat 的 {@code server.tomcat.uri-encoding=UTF-8} 只管 URI 和
 * query string，<b>不管 body</b>；真正的 body 编码要靠
 * {@code request.setCharacterEncoding("UTF-8")}（必须在第一次读参数之前调）
 * 或者 Spring Boot 的 {@code server.servlet.encoding.charset=UTF-8} +
 * {@code force=true}（它本质就是一个 CharacterEncodingFilter）。</p>
 *
 * <p><b>第二个大坑：{@code X-Forwarded-For} 为什么不可信</b></p>
 * <pre>
 *   X-Forwarded-For: 1.2.3.4, 10.0.0.7, 10.0.0.9
 *                    ↑ 客户端自己可以随便写     ↑ 代理追加的
 * </pre>
 * <p>XFF 是<b>明文请求头</b>，客户端想写什么就写什么。它的约定是"每个代理把自己看到的
 * 对端 IP <b>追加到末尾</b>"，所以：</p>
 * <ul>
 *   <li>只有<b>最外层代理写的那一段（最右边的、由你自己信任的代理追加的）</b>可信；</li>
 *   <li>最左边那段是客户端自报的，可以用来伪造，"刷限流""伪装内网来源"全靠它；</li>
 *   <li>正确做法：只在<b>确定请求来自你自己的代理</b>时才解析 XFF，
 *       并且从右往左数、跳过你已知的代理 IP，取第一个不属于你代理网段的地址
 *       （Spring 的 {@code ForwardedHeaderFilter} 就是这么做的，且必须显式开启，
 *       因为一旦开启就等于信任这个头）。</li>
 * </ul>
 * <p>本接口会把 XFF 原样吐出来，并在返回里标注"这段不可信"，
 * 页面上可以直接用 curl 带一个假的 XFF 试。</p>
 */
@Service
public class HttpDetailLab {

    private static final Logger log = LoggerFactory.getLogger(HttpDetailLab.class);

    /**
     * 值得展示的请求头白名单。
     *
     * <p><b>为什么不返回全部 header</b>：真实请求带几十个 header，全返回会淹没重点；
     * 更重要的是有些 header 含敏感信息（{@code Cookie}、{@code Authorization}），
     * 一个"调试接口"把它们原样吐出来就是安全事故。白名单是安全默认值。</p>
     */
    private static final String[] INTERESTING_HEADERS = {
            "host", "user-agent", "accept", "accept-encoding", "accept-language",
            "connection", "content-type", "content-length", "transfer-encoding",
            "cache-control", "cookie-size", "x-forwarded-for", "x-real-ip",
            "x-forwarded-proto", "x-request-id", "referer", "origin"
    };

    /**
     * 组装一个请求的完整"解剖图"。
     *
     * @param request 当前请求；本方法只读，不修改请求状态
     */
    public JSONObject details(HttpServletRequest request) {
        JSONObject o = new JSONObject(true);

        // ---------- 行（request line）----------
        o.put("method", request.getMethod());
        o.put("uri", request.getRequestURI());
        // getRequestURL() 是"协议+主机+端口+路径"，不含 query；
        // getRequestURI() 是"路径"，不含 query。两者容易搞混。
        o.put("requestURL", request.getRequestURL() == null ? null : request.getRequestURL().toString());
        o.put("queryString", request.getQueryString());
        o.put("protocol", request.getProtocol());
        // scheme 决定是 http 还是 https。注意：经过反向代理时，服务端看到的是 http，
        // 真实 scheme 在 X-Forwarded-Proto 里 —— 这是"重定向到 https 变成一个死循环"的经典原因。
        o.put("scheme", request.getScheme());
        o.put("secure", request.isSecure());

        // ---------- 连接信息 ----------
        // 注意：经过网关/代理后，remoteAddr 是"最后一跳代理"的 IP，
        // 不是终端用户的 IP。这就是为什么需要 XFF（以及为什么 XFF 不可信）。
        o.put("remoteAddr", request.getRemoteAddr());
        o.put("remoteHost", request.getRemoteHost());
        o.put("remotePort", request.getRemotePort());
        o.put("localAddr", request.getLocalAddr());
        o.put("localPort", request.getLocalPort());
        o.put("serverName", request.getServerName());
        o.put("serverPort", request.getServerPort());

        // ---------- 报文头 ----------
        JSONObject headers = new JSONObject(true);
        Map<String, String> allHeaders = new LinkedHashMap<String, String>();
        Enumeration<String> names = request.getHeaderNames();
        if (names != null) {
            for (String name : Collections.list(names)) {
                allHeaders.put(name, request.getHeader(name));
            }
        }
        for (String h : INTERESTING_HEADERS) {
            if (allHeaders.containsKey(h)) {
                headers.put(h, allHeaders.get(h));
            }
        }
        o.put("headers", headers);
        o.put("headerCount", allHeaders.size());
        // Cookie 只报大小，不报内容 —— 调试接口不该泄露凭据。
        String cookie = request.getHeader("Cookie");
        o.put("cookieSize", cookie == null ? 0 : cookie.length());

        // ---------- 实体（body）相关的元信息 ----------
        o.put("contentType", request.getContentType());
        // getContentLength() 返回 int，-1 表示"未知"（通常是 chunked 传输）。
        // 要拿 long 用 getContentLengthLong()。大文件上传超过 2GB 时，int 会溢出成负数。
        int contentLength = request.getContentLength();
        o.put("contentLength", contentLength);
        o.put("contentLengthLong", request.getContentLengthLong());
        o.put("contentLengthKnown", contentLength >= 0);
        o.put("charset", resolveCharset(request));
        o.put("requestedCharset", request.getCharacterEncoding());
        // getCharacterEncoding() 返回 null 时，容器会用默认值 —— 那个默认值就是坑的源头。
        o.put("effectiveCharsetHint", charsetHint(request.getContentType()));

        // ---------- 连接复用 ----------
        // 判断"这条连接会不会被复用"的规则：HTTP/1.1 默认复用，除非客户端说 close；
        // HTTP/1.0 默认不复用，除非客户端说 keep-alive。
        // 注意 Tomcat 也可能因为 maxKeepAliveRequests 到顶而强制关连接。
        String connection = request.getHeader("Connection");
        boolean http11 = request.getProtocol() != null && request.getProtocol().toUpperCase().contains("1.1");
        boolean keepAlive;
        if (connection == null) {
            keepAlive = http11; // 1.1 默认 keep-alive，1.0 默认 close
        } else {
            String lower = connection.toLowerCase();
            if (lower.contains("close")) {
                keepAlive = false;
            } else if (lower.contains("keep-alive")) {
                keepAlive = true;
            } else {
                keepAlive = http11;
            }
        }
        o.put("keepAlive", keepAlive);
        o.put("connectionHeader", connection);

        // ---------- 代理相关 ----------
        String xff = request.getHeader("X-Forwarded-For");
        JSONObject forwarded = new JSONObject(true);
        forwarded.put("xForwardedFor", xff);
        forwarded.put("xRealIp", request.getHeader("X-Real-IP"));
        forwarded.put("xForwardedProto", request.getHeader("X-Forwarded-Proto"));
        forwarded.put("xForwardedHost", request.getHeader("X-Forwarded-Host"));
        forwarded.put("parsedChain", parseXff(xff));
        forwarded.put("trustedNote", buildXffNote(xff));
        o.put("forwarded", forwarded);

        // ---------- 其他常用 ----------
        o.put("sessionId", request.getRequestedSessionId());
        o.put("locale", String.valueOf(request.getLocale()));
        o.put("asyncSupported", request.isAsyncSupported());
        o.put("now", System.currentTimeMillis());

        o.put("note", "重点看三处：①charset —— charset 缺省时 "
                + "application/x-www-form-urlencoded 按 ISO-8859-1 解，中文必乱码；"
                + "②remoteAddr —— 经过网关后这里是网关 IP，不是用户 IP；"
                + "③forwarded.xForwardedFor —— 明文头，客户端可伪造，只有最外层可信代理追加的那一段可信。");
        return o;
    }

    /**
     * body 回显。
     *
     * <p><b>怎么读 body 才不会踩坑</b>：{@code request.getInputStream()} 只能读一次
     * （Servlet 规范），而且<b>只要容器已经解析过参数（比如调了 getParameter），
     * 对 form 类型的请求 body 就可能已经被消费掉了</b>。所以这个接口的 Controller
     * 用 {@code @RequestBody byte[]} 直接拿原始字节，再由本方法自己按 charset 解码 ——
     * 这样才能真正"原样"回显，也顺便证明"解码用的是哪个 charset"。</p>
     *
     * @param body    原始字节（由 Spring 传进来）
     * @param charset 期望的字符集；为空则按 Content-Type 推断，再不行用 UTF-8
     */
    public JSONObject echo(byte[] body, String contentType, String charset) {
        byte[] bytes = body == null ? new byte[0] : body;
        String used = charset;
        boolean inferred = false;
        if (used == null || used.trim().isEmpty()) {
            used = charsetFromContentType(contentType);
            inferred = true;
        }
        if (used == null || used.trim().isEmpty()) {
            used = "UTF-8";
            inferred = true;
        }
        Charset cs;
        try {
            cs = Charset.forName(used);
        } catch (Exception e) {
            log.warn("非法 charset: {}，回退 UTF-8", used);
            cs = Charset.forName("UTF-8");
            used = "UTF-8";
        }
        String text;
        try {
            text = new String(bytes, cs);
        } catch (Exception e) {
            text = null;
        }
        // 同一个字节序列用不同 charset 解出来完全不同，把对照直接摆出来。
        String asUtf8 = safeDecode(bytes, "UTF-8");
        String asLatin1 = safeDecode(bytes, "ISO-8859-1");
        String asGbk = safeDecode(bytes, "GBK");

        JSONObject o = new JSONObject(true);
        o.put("contentType", contentType);
        o.put("bodyLength", bytes.length);
        o.put("charset", used);
        o.put("charsetInferred", inferred);
        o.put("body", text);
        JSONObject compare = new JSONObject(true);
        compare.put("UTF-8", asUtf8);
        compare.put("ISO-8859-1", asLatin1);
        compare.put("GBK", asGbk);
        o.put("decodedByCharset", compare);
        o.put("note", "bodyLength 是<b>字节数</b>，不是字符数。一个汉字在 UTF-8 里占 3 字节、"
                + "GBK 里占 2 字节 —— 所以'Content-Length 比中文个数大'完全正常。"
                + "把 decodedByCharset 里三种解法的结果对比一下，就能直观看到"
                + "'同一串字节用错 charset 解码 = 乱码'。");
        return o;
    }

    // ==========================================================================
    // 工具
    // ==========================================================================

    /** 请求体实际会被用哪个 charset 解码（推断过程）。 */
    private String resolveCharset(HttpServletRequest request) {
        // ① 容器/过滤器显式设置过的优先（这就是 CharacterEncodingFilter 的作用）
        String explicit = request.getCharacterEncoding();
        if (explicit != null && !explicit.trim().isEmpty()) {
            return explicit;
        }
        // ② Content-Type 里带的 charset
        String fromCt = charsetFromContentType(request.getContentType());
        if (fromCt != null) {
            return fromCt;
        }
        // ③ 容器默认值。这里返回 null 让页面显示"未设置"，
        //    比硬编一个 "ISO-8859-1" 更诚实 —— 不同容器的默认值确实不一样。
        return null;
    }

    /** 从 Content-Type 里抠 charset 参数。 */
    private static String charsetFromContentType(String contentType) {
        if (contentType == null) {
            return null;
        }
        String lower = contentType.toLowerCase();
        int i = lower.indexOf("charset=");
        if (i < 0) {
            return null;
        }
        String cs = contentType.substring(i + "charset=".length()).trim();
        int semi = cs.indexOf(';');
        if (semi >= 0) {
            cs = cs.substring(0, semi);
        }
        cs = cs.trim();
        if (cs.startsWith("\"") && cs.endsWith("\"") && cs.length() > 1) {
            cs = cs.substring(1, cs.length() - 1);
        }
        // 顺手把常见的 x-gbk / gb2312 归一化，避免 Charset.forName 抛异常
        if ("x-gbk".equalsIgnoreCase(cs) || "gb2312".equalsIgnoreCase(cs)) {
            return "GBK";
        }
        return cs.isEmpty() ? null : cs;
    }

    /** 说明"这个 Content-Type 在不带 charset 时会被当成什么编码"。 */
    private static String charsetHint(String contentType) {
        if (contentType == null) {
            return "没有 Content-Type，容器按默认编码处理（Servlet 规范给的是 ISO-8859-1）";
        }
        String base = contentType.toLowerCase();
        int semi = base.indexOf(';');
        if (semi >= 0) {
            base = base.substring(0, semi);
        }
        base = base.trim();
        if ("application/json".equals(base) || base.endsWith("+json")) {
            return "application/json 按 RFC 8259 必须是 UTF-8，这是唯一不用担心的类型";
        }
        if ("application/x-www-form-urlencoded".equals(base)) {
            return "form-urlencoded 不带 charset 时按 ISO-8859-1 解码 —— 中文乱码的头号来源！"
                    + "必须靠 server.servlet.encoding.charset=UTF-8 + force=true，"
                    + "或者在读参数前 request.setCharacterEncoding(\"UTF-8\")";
        }
        if (base.startsWith("text/")) {
            return "text/* 不带 charset 时容器默认 ISO-8859-1，中文一样会乱";
        }
        if (base.startsWith("multipart/")) {
            return "multipart 的每个 part 自带 Content-Type 和 charset，不继承外层";
        }
        return "未知类型，容器按默认编码处理";
    }

    /** 把 XFF 拆成数组。约定是"逗号分隔，从客户端到代理依次追加"。 */
    private static JSONArray parseXff(String xff) {
        JSONArray arr = new JSONArray();
        if (xff == null || xff.trim().isEmpty()) {
            return arr;
        }
        String[] parts = xff.split(",");
        for (int i = 0; i < parts.length; i++) {
            JSONObject item = new JSONObject(true);
            item.put("index", i);
            item.put("ip", parts[i].trim());
            // 最左 = 客户端自报（可伪造）；最右 = 最后一跳代理追加（相对可信）
            if (parts.length == 1) {
                item.put("trust", "只有一段：可能是唯一代理追加的，也可能是客户端直接伪造的，无法区分");
            } else if (i == 0) {
                item.put("trust", "不可信：这是客户端自己写的第一段，用 curl 就能随便伪造");
            } else if (i == parts.length - 1) {
                item.put("trust", "相对可信：这是最外层可信代理追加的，前提是你确认请求来自自己的代理");
            } else {
                item.put("trust", "中间跳：由中间代理追加，可信度取决于该代理是否可靠");
            }
            arr.add(item);
        }
        return arr;
    }

    private static String buildXffNote(String xff) {
        if (xff == null) {
            return "没有 X-Forwarded-For 头，说明请求可能没经过代理（也可能是代理没追加）。"
                    + "此时 remoteAddr 才是真实对端。";
        }
        int count = xff.split(",").length;
        if (count == 1) {
            return "只有一段 XFF。无法判断它是'代理追加的真实 IP'还是'客户端伪造的值' —— "
                    + "只有在确认请求来自你自己的代理之后，才能采信这一段。";
        }
        return "有 " + count + " 段。规则：从右往左数，跳过你已知的代理 IP，第一个不属于代理网段的才是客户端 IP。"
                + "最左边那一段<b>永远不可信</b>——它是客户端自己填的，"
                + "常见的'伪造内网来源绕过鉴权''刷爆限流'都是这么来的。";
    }

    private static String safeDecode(byte[] bytes, String charset) {
        try {
            return new String(bytes, charset);
        } catch (UnsupportedEncodingException e) {
            return "<不支持 " + charset + ">";
        }
    }
}
