package com.example.cloud.lab.auth.support;

import com.example.cloud.lab.auth.model.PermissionSet;
import com.example.cloud.lab.auth.model.SessionUser;
import com.example.cloud.lab.auth.service.PermissionService;
import com.example.cloud.lab.auth.service.SessionService;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;
import org.springframework.web.method.HandlerMethod;
import org.springframework.web.servlet.HandlerInterceptor;

import javax.servlet.http.HttpServletRequest;
import javax.servlet.http.HttpServletResponse;
import java.util.Arrays;
import java.util.HashSet;
import java.util.Set;

/**
 * 认证 / 鉴权拦截器：整个 {@code /auth/**} 都由它把关。
 *
 * <p>做三件事：
 * <ol>
 *   <li><b>解析 token</b>：从 {@code Authorization: Bearer xxx} 里取（兼容直接放裸 token、
 *       以及 {@code ?token=} 查询参数——演示台和 curl 都好用）；</li>
 *   <li><b>白名单放行</b>：登录、自检这些接口不需要 token；</li>
 *   <li><b>校验注解</b>：方法或类上有 {@link RequiresPerm} 就比对权限码，命中任一即放行。</li>
 * </ol>
 *
 * <p><b>为什么用拦截器而不是 Spring Security</b>：本服务只需要"会话 + 权限码"两件事，
 * 引入 starter-security 会连带装配一整条 Servlet 过滤器链（表单登录、HTTP Basic、CSRF、
 * 默认的全部拒绝），然后我们还得再写一个 SecurityFilterChain 把它整条关掉——
 * 多出来的是纯负收益的复杂度。拦截器 + 注解只有 100 行，行为一眼可见。</p>
 *
 * <p><b>ThreadLocal 必须清</b>：见 {@link AuthContext}。这里是唯一 set 的地方，
 * 也必须在这里 {@code afterCompletion} 清掉，否则 Tomcat 线程复用会串身份。</p>
 */
@Component
public class AuthInterceptor implements HandlerInterceptor {

    private static final Logger log = LoggerFactory.getLogger(AuthInterceptor.class);

    private static final String HEADER = "Authorization";
    private static final String BEARER = "Bearer ";

    /** 免登录路径（精确匹配，不用前缀匹配——前缀匹配容易误放行 /auth/login/xxx 之外的东西） */
    private static final Set<String> WHITE_LIST = new HashSet<String>(Arrays.asList(
            "/auth/login",
            "/auth/state"
    ));

    private final SessionService sessionService;
    private final PermissionService permissionService;

    public AuthInterceptor(SessionService sessionService, PermissionService permissionService) {
        this.sessionService = sessionService;
        this.permissionService = permissionService;
    }

    @Override
    public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
        String path = pathOf(request);

        // 预检请求直接放过：浏览器发 OPTIONS 时不带 Authorization，拦下来会让跨域调试无解
        if ("OPTIONS".equalsIgnoreCase(request.getMethod())) {
            return true;
        }

        if (WHITE_LIST.contains(path)) {
            return true;
        }

        String token = tokenOf(request);
        if (token == null) {
            throw ApiException.unauthorized("未登录或会话已过期，请重新登录");
        }
        SessionUser user = sessionService.find(token);
        if (user == null) {
            throw ApiException.unauthorized("未登录或会话已过期，请重新登录");
        }
        if ("02".equals(user.status)) {
            // 会话还没过期，但账号在别处被停用了：立刻拦住，并顺手清掉这个会话
            sessionService.remove(token);
            throw ApiException.forbidden("账号已被停用，请联系管理员");
        }
        sessionService.touch(token, user);

        // 权限包一律现取，不信任会话里的快照。
        //
        // 会话里存的那份 perm 是登录那一刻的快照。如果管理员刚改了这个用户的角色、或改了角色
        // 的权限，会话里的快照就过期了。早期实现靠"改权限时把所有持有者踢下线"来回避这个
        // 问题，代价是管理员点一次保存，在线用户全部 401——对一个"配置即代码"的权限系统来说
        // 太重了（而且多标签页场景下 removeAllOf 只能踢掉最近一个 token，也踢不干净）。
        // 现在改成：缓存失效 + 每次请求重新 resolve（命中 L1/L2 只是一次内存查表），
        // 权限变更对下一个请求立即生效，谁都不用重新登录。
        try {
            PermissionSet fresh = permissionService.resolve(user.userId);
            if (fresh != null) {
                user.perm = fresh;
            }
        } catch (RuntimeException e) {
            // 解析失败不能让整个请求 500：退化成用会话里的快照，但日志里必须留痕。
            // 这种情况通常是 Redis/DB 抖动，缓存恢复后下一个请求就自愈了。
            log.warn("[AUTH] 权限包解析失败，本次请求退化为使用会话快照：userId={}, 原因={}",
                    Long.valueOf(user.userId), e.getMessage());
        }

        AuthContext.set(user, token);

        // 注解校验：方法级优先，其次类级（方法上写了就以方法为准）
        if (handler instanceof HandlerMethod) {
            HandlerMethod hm = (HandlerMethod) handler;
            RequiresPerm perm = hm.getMethodAnnotation(RequiresPerm.class);
            if (perm == null) {
                perm = hm.getBeanType().getAnnotation(RequiresPerm.class);
            }
            if (perm != null) {
                check(user, perm, path);
            }
        }
        return true;
    }

    /** 校验权限码，语义 any-of */
    private void check(SessionUser user, RequiresPerm perm, String path) {
        String[] codes = perm.value();
        if (codes == null || codes.length == 0) {
            return;
        }
        PermissionSet set = user.perm;
        if (set == null) {
            throw ApiException.forbidden("权限信息缺失，请重新登录");
        }
        for (String code : codes) {
            if (set.hasPerm(code)) {
                return;
            }
        }
        log.warn("[AUTH] 权限不足：userId={}, username={}, path={}, 需要={}",
                Long.valueOf(user.userId), user.username, path, Arrays.toString(codes));
        throw ApiException.forbidden("没有权限访问该功能（需要权限码：" + join(codes) + "）");
    }

    @Override
    public void afterCompletion(HttpServletRequest request, HttpServletResponse response,
                                Object handler, Exception ex) {
        // 必须清：Tomcat 线程池会复用线程，残留的登录身份会被下一个请求读到
        AuthContext.clear();
    }

    /** 取请求路径；去掉上下文路径与重复斜杠，尾部斜杠也去掉，避免白名单被绕过 */
    private static String pathOf(HttpServletRequest request) {
        String uri = request.getRequestURI();
        if (uri == null) {
            return "";
        }
        String ctx = request.getContextPath();
        if (ctx != null && ctx.length() > 0 && uri.startsWith(ctx)) {
            uri = uri.substring(ctx.length());
        }
        while (uri.length() > 1 && uri.endsWith("/")) {
            uri = uri.substring(0, uri.length() - 1);
        }
        return uri;
    }

    /**
     * 取 token。支持三种携带方式，优先级：请求头 &gt; 查询参数。
     *
     * <p>支持 {@code ?token=} 是为了让演示台在 iframe / 图片这类没法加请求头的场景里也能用，
     * 但注意：<b>token 出现在 URL 里会被网关和代理的访问日志记录下来</b>，
     * 生产环境应只保留请求头方式。这里保留是因为本项目是演示 + 联调环境。</p>
     */
    private static String tokenOf(HttpServletRequest request) {
        String raw = request.getHeader(HEADER);
        if (raw == null || raw.trim().length() == 0) {
            raw = request.getHeader("X-Auth-Token");
        }
        String token = null;
        if (raw != null) {
            String v = raw.trim();
            if (v.length() > BEARER.length() && v.regionMatches(true, 0, BEARER, 0, BEARER.length())) {
                token = v.substring(BEARER.length()).trim();
            } else {
                token = v;
            }
        }
        if (token == null || token.length() == 0) {
            String q = request.getParameter("token");
            if (q != null && q.trim().length() > 0) {
                token = q.trim();
            }
        }
        return token == null || token.length() == 0 ? null : token;
    }

    private static String join(String[] arr) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < arr.length; i++) {
            if (i > 0) {
                sb.append(" / ");
            }
            sb.append(arr[i]);
        }
        return sb.toString();
    }
}
