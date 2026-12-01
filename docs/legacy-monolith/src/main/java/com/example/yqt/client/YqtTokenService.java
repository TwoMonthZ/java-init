package com.example.yqt.client;

import java.io.BufferedReader;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.HttpURLConnection;
import java.net.URL;
import java.net.URLEncoder;

import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

import com.alibaba.fastjson.JSON;
import com.alibaba.fastjson.JSONObject;
import com.example.yqt.config.YqtProperties;
import com.example.yqt.support.HttpsTrust;
import com.example.yqt.support.YqtTrace;

/**
 * 一轻通（用友 iuap 开放平台）access_token 换取与缓存。
 *
 * <p>接口（2026-10-28 在本环境实测通过）：</p>
 * <pre>
 * GET {域}/iuap-api-auth/open-auth/selfAppAuth/getAccessToken
 *     ?appKey={appKey}&amp;timestamp={13位毫秒}&amp;signature={签名}
 *
 * signature = URLEncode( Base64( HmacSHA256("appKey{appKey}timestamp{timestamp}", key=appSecret) ) )
 *
 * 返回：{"code":"00000","message":"成功！","data":{"access_token":"...","expire":7200}}
 * </pre>
 *
 * <p>实测结论：不需要传 tenantId；token 有效期 7200 秒；网关侧无效 token 回 310036、
 * 不传回 310001。因此这里做内存缓存，并在过期前 {@link #REFRESH_AHEAD_MS} 提前刷新。</p>
 *
 * <p>拿不到 token 时不抛异常：返回 null，由调用方回退到配置里的静态 access-token
 * （一轻通若直接给长期 token，只配 access-token 也能跑）。</p>
 */
@Component
public class YqtTokenService {

    private static final Logger logger = LoggerFactory.getLogger(YqtTokenService.class);

    /** 提前刷新窗口：过期前 5 分钟 */
    private static final long REFRESH_AHEAD_MS = 5 * 60 * 1000L;
    /** 取不到 expire 时的兜底有效期 */
    private static final long DEFAULT_EXPIRE_MS = 7000L * 1000L;
    /** 签名 payload 与签名失败后的最小重试间隔，避免每秒都去敲鉴权服务 */
    private static final long MIN_RETRY_INTERVAL_MS = 30 * 1000L;

    private final YqtProperties cfg;
    private final YqtTrace tracer;

    private final Object lock = new Object();
    private volatile String cachedToken = null;
    private volatile long expireAt = 0L;
    private volatile long lastFailAt = 0L;
    private volatile boolean missLogged = false;

    public YqtTokenService(YqtProperties cfg, YqtTrace tracer) {
        this.cfg = cfg;
        this.tracer = tracer;
    }

    /**
     * 取可用的 access_token。
     *
     * @return token；取不到返回 null（调用方回退到配置 access-token）
     */
    public String getToken() {
        String t = cachedToken;
        if (t != null && System.currentTimeMillis() < expireAt - REFRESH_AHEAD_MS) {
            return t;
        }
        synchronized (lock) {
            long now = System.currentTimeMillis();
            if (cachedToken != null && now < expireAt - REFRESH_AHEAD_MS) {
                return cachedToken;
            }
            if (now - lastFailAt < MIN_RETRY_INTERVAL_MS) {
                // 刚失败过，先用旧 token 顶着，避免每条待办都去打鉴权接口
                return cachedToken;
            }
            String fresh = fetch();
            if (fresh == null) {
                lastFailAt = now;
                return cachedToken;
            }
            return fresh;
        }
    }

    /** 供排障：清空缓存，下次强制重取 */
    public void clearCache() {
        synchronized (lock) {
            cachedToken = null;
            expireAt = 0L;
            lastFailAt = 0L;
            missLogged = false;
        }
        logger.info("[YQT] token 缓存已清空");
    }

    // ==================================================================
    // 换取 token
    // ==================================================================

    private String fetch() {
        String appKey = cfg.dict(YqtApiClient.K_APP_KEY);
        String appSecret = cfg.dict(YqtApiClient.K_APP_SECRET);
        if (YqtProperties.isBlank(appKey) || YqtProperties.isBlank(appSecret)) {
            if (!missLogged) {
                missLogged = true;
                logger.info("[YQT] 未配置 APP_KEY/APP_SECRET，跳过动态换取 token"
                        + "（若已配 ACCESS_TOKEN 则继续用静态 token）");
                tracer.trace("token: 未配 APP_KEY/APP_SECRET，跳过动态换取");
            }
            return null;
        }
        String ts = String.valueOf(System.currentTimeMillis());
        try {
            String payload = "appKey" + appKey.trim() + "timestamp" + ts;
            String signature = URLEncoder.encode(hmacSha256Base64(payload, appSecret.trim()), "UTF-8");
            String url = tokenUrl() + "?appKey=" + URLEncoder.encode(appKey.trim(), "UTF-8")
                    + "&timestamp=" + ts + "&signature=" + signature;

            String resp = httpGet(url);
            if (YqtProperties.isBlank(resp)) {
                logger.warn("[YQT] 换取 token 无返回");
                return null;
            }
            JSONObject jo = JSON.parseObject(resp);
            if (jo == null || !"00000".equals(jo.getString("code"))) {
                logger.warn("[YQT] 换取 token 失败：" + YqtApiClient.brief(resp));
                tracer.trace("token: 换取失败 " + YqtApiClient.brief(resp));
                return null;
            }
            JSONObject data = jo.getJSONObject("data");
            String token = data == null ? null : data.getString("access_token");
            if (YqtProperties.isBlank(token)) {
                logger.warn("[YQT] 换取 token 返回缺少 access_token：" + YqtApiClient.brief(resp));
                return null;
            }
            long expireSec = data.getLongValue("expire") > 0 ? data.getLongValue("expire") : 0L;
            long ttl = expireSec > 0 ? expireSec * 1000L : DEFAULT_EXPIRE_MS;

            cachedToken = token;
            expireAt = System.currentTimeMillis() + ttl;
            logger.info("[YQT] 换取 token 成功，有效期 " + (ttl / 1000L) + " 秒");
            tracer.trace("token: 换取成功，有效期 " + (ttl / 1000L) + " 秒");
            return token;
        } catch (Throwable t) {
            logger.warn("[YQT] 换取 token 异常：" + t.getMessage());
            tracer.trace("token: 换取异常 " + t.getMessage());
            return null;
        }
    }

    /** 取 token 接口地址：配置 TOKEN_URL 优先，否则由 BASE_URL 推导 */
    private String tokenUrl() {
        String v = cfg.dict(YqtApiClient.K_TOKEN_URL);
        if (!YqtProperties.isBlank(v)) {
            return v.trim();
        }
        // 默认：与 BASE_URL 同源，但去掉 /iuap-api-gateway 前缀，换成 /iuap-api-auth
        String base = cfg.dict(YqtApiClient.K_BASE_URL);
        if (!YqtProperties.isBlank(base)) {
            String b = base.trim();
            int idx = b.indexOf("/iuap-api-gateway");
            if (idx > 0) {
                return b.substring(0, idx) + "/iuap-api-auth/open-auth/selfAppAuth/getAccessToken";
            }
        }
        throw new IllegalStateException("字典 YQT_INTERFACE_INFO.TOKEN_URL 未配置");
    }

    private String httpGet(String urlStr) throws Exception {
        HttpURLConnection conn = null;
        try {
            HttpsTrust.allowAll();
            conn = (HttpURLConnection) new URL(urlStr).openConnection();
            conn.setRequestMethod("GET");
            conn.setConnectTimeout(cfg.getConnectTimeout());
            conn.setReadTimeout(cfg.getReadTimeout());
            conn.setRequestProperty("Accept", "application/json");
            int code = conn.getResponseCode();
            InputStream in = code >= 400 ? conn.getErrorStream() : conn.getInputStream();
            BufferedReader br = new BufferedReader(new InputStreamReader(in, "UTF-8"));
            try {
                StringBuilder sb = new StringBuilder();
                String line;
                while ((line = br.readLine()) != null) {
                    sb.append(line);
                }
                return sb.toString();
            } finally {
                br.close();
            }
        } finally {
            if (conn != null) {
                try {
                    conn.disconnect();
                } catch (Throwable ignore) {
                    // ignore
                }
            }
        }
    }

    // ==================================================================
    // HmacSHA256 + Base64（沿用原项目手写实现，避免依赖 JDK 版本）
    // ==================================================================

    private static String hmacSha256Base64(String payload, String key) throws Exception {
        Mac mac = Mac.getInstance("HmacSHA256");
        mac.init(new SecretKeySpec(key.getBytes("UTF-8"), "HmacSHA256"));
        return base64(mac.doFinal(payload.getBytes("UTF-8")));
    }

    private static final char[] B64 =
            "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray();

    private static String base64(byte[] data) {
        StringBuilder sb = new StringBuilder();
        int len = data.length;
        for (int i = 0; i < len; i += 3) {
            int b0 = data[i] & 0xff;
            int b1 = (i + 1 < len) ? (data[i + 1] & 0xff) : -1;
            int b2 = (i + 2 < len) ? (data[i + 2] & 0xff) : -1;
            sb.append(B64[b0 >> 2]);
            sb.append(B64[((b0 << 4) & 0x3f) | (b1 == -1 ? 0 : (b1 >> 4))]);
            sb.append(b1 == -1 ? '=' : B64[((b1 << 2) & 0x3f) | (b2 == -1 ? 0 : (b2 >> 6))]);
            sb.append(b2 == -1 ? '=' : B64[b2 & 0x3f]);
        }
        return sb.toString();
    }
}
