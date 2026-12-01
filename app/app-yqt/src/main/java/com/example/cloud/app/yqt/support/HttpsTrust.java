package com.example.cloud.app.yqt.support;

import java.security.cert.X509Certificate;

import javax.net.ssl.HostnameVerifier;
import javax.net.ssl.HttpsURLConnection;
import javax.net.ssl.SSLContext;
import javax.net.ssl.SSLSession;
import javax.net.ssl.TrustManager;
import javax.net.ssl.X509TrustManager;

/**
 * 信任全部证书。
 *
 * <p>原项目调用的是 EOS 的 {@code com.sgtz.wfclient.MobileUtil.HttpsTrustManager.allowAllSSL()}，
 * 这里给出等价实现，保证移植后不依赖 EOS 包。</p>
 *
 * <p><b>使用边界：</b>只用于对接内网自签证书的一轻通网关。如果对方是正规 CA 证书，
 * 把这里的调用去掉即可，不要把它当成通用做法。</p>
 */
public final class HttpsTrust {

    private HttpsTrust() {
    }

    private static volatile boolean installed;

    public static void allowAll() {
        if (installed) {
            return;
        }
        synchronized (HttpsTrust.class) {
            if (installed) {
                return;
            }
            try {
                TrustManager[] trustAll = new TrustManager[] { new X509TrustManager() {
                    @Override
                    public void checkClientTrusted(X509Certificate[] chain, String authType) {
                    }

                    @Override
                    public void checkServerTrusted(X509Certificate[] chain, String authType) {
                    }

                    @Override
                    public X509Certificate[] getAcceptedIssuers() {
                        return new X509Certificate[0];
                    }
                } };
                SSLContext ctx = SSLContext.getInstance("TLS");
                ctx.init(null, trustAll, new java.security.SecureRandom());
                HttpsURLConnection.setDefaultSSLSocketFactory(ctx.getSocketFactory());
                HttpsURLConnection.setDefaultHostnameVerifier(new HostnameVerifier() {
                    @Override
                    public boolean verify(String hostname, SSLSession session) {
                        return true;
                    }
                });
                installed = true;
            } catch (Throwable ignore) {
                // 初始化失败时保持 JDK 默认行为
            }
        }
    }
}
