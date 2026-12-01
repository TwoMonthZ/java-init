package com.example.cloud.lab.auth.support;

import com.example.cloud.lab.auth.model.SessionUser;

/**
 * 当前请求的登录上下文。
 *
 * <p>由 {@link AuthInterceptor} 在 {@code preHandle} 里塞进去，
 * 在 {@code afterCompletion} 里清掉。<b>必须清</b>：Tomcat 复用线程，
 * 不清掉就会出现"上一个人的身份被下一个人看到"这种最难查的越权问题。</p>
 */
public final class AuthContext {

    private static final ThreadLocal<SessionUser> USER = new ThreadLocal<SessionUser>();
    private static final ThreadLocal<String> TOKEN = new ThreadLocal<String>();

    private AuthContext() {
    }

    public static void set(SessionUser user, String token) {
        USER.set(user);
        TOKEN.set(token);
    }

    /** 当前登录用户；未登录返回 null（白名单接口里就是 null） */
    public static SessionUser user() {
        return USER.get();
    }

    /** 当前请求携带的 token，登出时要用 */
    public static String token() {
        return TOKEN.get();
    }

    /** 当前用户ID；未登录返回 -1（调用方应先判断 isLogin()） */
    public static long userId() {
        SessionUser u = USER.get();
        return u == null ? -1L : u.userId;
    }

    public static boolean isLogin() {
        return USER.get() != null;
    }

    public static void clear() {
        USER.remove();
        TOKEN.remove();
    }
}
