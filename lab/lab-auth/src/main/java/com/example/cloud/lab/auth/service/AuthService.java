package com.example.cloud.lab.auth.service;

import com.alibaba.fastjson.JSONObject;
import com.example.cloud.lab.auth.config.AuthProperties;
import com.example.cloud.lab.auth.model.PermissionSet;
import com.example.cloud.lab.auth.model.SessionUser;
import com.example.cloud.lab.auth.model.UserRecord;
import com.example.cloud.lab.auth.store.AuthStore;
import com.example.cloud.lab.auth.support.ApiException;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.Timestamp;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 认证主流程：登录、登出、当前用户、改密码。
 *
 * <p><b>登录为什么要一次查这么多东西</b>：登录是唯一一个"可以慢一点"的时机。
 * 在这里把角色、权限码、数据范围、可见单位一次性算好塞进会话，后面每个请求
 * 就只需要读一次 Redis，不再碰数据库。反过来若把权限查询摊到每个接口上，
 * 高峰期数据库会被权限查询打满。</p>
 *
 * <p><b>登录失败的三道闸</b>（缺一不可，都是真实攻击面）：
 * <ol>
 *   <li>账号锁定中 → 直接拒绝并告知剩余分钟数（不泄露"密码错了几次"）；</li>
 *   <li>账号被停用（status=02）→ 拒绝，且不累加失败次数；</li>
 *   <li>密码错误 → 失败计数 +1，达到阈值就锁定一段时间。</li>
 * </ol>
 * 注意：<b>用户不存在与密码错误返回同一句提示</b>，否则等于给攻击者一个
 * "哪些用户名存在"的枚举接口。</p>
 */
@Service
public class AuthService {

    private static final Logger log = LoggerFactory.getLogger(AuthService.class);

    private final AuthStore store;
    private final PasswordEncoder passwordEncoder;
    private final PermissionService permissionService;
    private final SessionService sessionService;
    private final AuthProperties props;

    public AuthService(AuthStore store, PasswordEncoder passwordEncoder,
                       PermissionService permissionService, SessionService sessionService,
                       AuthProperties props) {
        this.store = store;
        this.passwordEncoder = passwordEncoder;
        this.permissionService = permissionService;
        this.sessionService = sessionService;
        this.props = props;
    }

    /**
     * 登录，返回 {token, expireAt, user:{...}}。
     *
     * <p><b>这个方法刻意不加 {@code @Transactional}</b>。早期版本加了，结果是失败计数
     * 永远不涨：方法体里 {@code increaseFailCount()} / {@code lockUser()} 写完之后抛出
     * {@code ApiException}（RuntimeException），事务管理器看到异常就把整笔事务回滚了，
     * 于是"连续错 5 次锁账号"这个防护从来没生效过（实测连续错 3 次，库里
     * LOGIN_FAIL_COUNT 一直是 0，每次都提示"还可尝试 4 次"）。
     * 现在每条写路径各自是单条 SQL（自动提交），抛异常不影响已写入的计数。</p>
     *
     * @param ip 客户端 IP，仅用于记录，不参与判定
     */
    public Map<String, Object> login(JSONObject body, String ip) {
        String username = body == null ? null : trimToNull(body.getString("username"));
        String password = body == null ? null : body.getString("password");
        if (username == null) {
            throw ApiException.badRequest("请输入用户名");
        }
        if (password == null || password.length() == 0) {
            throw ApiException.badRequest("请输入密码");
        }

        UserRecord user = store.findUserByUsername(username);

        // 用户不存在：不区分提示，且刻意不做"假校验"式的延时补偿——
        // 本项目是企业内网系统，接口层另有网关与审计，不引入会拖慢登录的随机延时。
        if (user == null) {
            log.warn("[AUTH] 登录失败：用户不存在。username={}, ip={}", username, ip);
            throw ApiException.unauthorized("用户名或密码错误");
        }

        // 闸一：锁定期内
        if (user.lockUntil != null && user.lockUntil.getTime() > System.currentTimeMillis()) {
            long remainMin = (user.lockUntil.getTime() - System.currentTimeMillis()) / 60000L + 1;
            log.warn("[AUTH] 登录失败：账号锁定中。username={}, 剩余{}分钟, ip={}",
                    username, Long.valueOf(remainMin), ip);
            throw ApiException.forbidden("账号因多次密码错误已被锁定，" + remainMin + " 分钟后再试");
        }

        // 闸二：账号停用
        if ("02".equals(user.status)) {
            log.warn("[AUTH] 登录失败：账号已停用。username={}, ip={}", username, ip);
            throw ApiException.forbidden("账号已被停用，请联系管理员");
        }

        // 闸三：密码
        boolean ok;
        try {
            ok = passwordEncoder.matches(password, user.password);
        } catch (IllegalArgumentException e) {
            // 库里存的不是合法 BCrypt 串（历史数据/手工改库）：当作密码错误，但要留痕
            log.error("[AUTH] 密码哈希格式非法，无法校验。username={}, 原因={}", username, e.getMessage());
            ok = false;
        }
        if (!ok) {
            int fails = user.loginFailCount + 1;
            if (fails >= props.getMaxFailCount()) {
                long until = System.currentTimeMillis() + props.getLockMinutes() * 60000L;
                store.lockUser(user.userId, new Timestamp(until));
                log.warn("[AUTH] 登录失败并锁定账号：username={}, 失败{}次, 锁定{}分钟, ip={}",
                        username, Integer.valueOf(fails), Integer.valueOf(props.getLockMinutes()), ip);
                throw ApiException.forbidden("密码错误次数过多，账号已锁定 " + props.getLockMinutes() + " 分钟");
            }
            store.increaseFailCount(user.userId);
            log.warn("[AUTH] 登录失败：密码错误。username={}, 累计{}次, ip={}",
                    username, Integer.valueOf(fails), ip);
            throw ApiException.unauthorized("用户名或密码错误（还可尝试 " + (props.getMaxFailCount() - fails) + " 次）");
        }

        // 登录成功：记录 + 清零计数
        store.markLoginSuccess(user.userId, ip == null ? "" : ip);

        PermissionSet perm = permissionService.resolve(user.userId);
        SessionUser su = new SessionUser();
        su.userId = user.userId;
        su.username = user.username;
        su.realName = user.realName;
        su.orgId = user.orgId;
        su.orgName = user.orgName;
        su.email = user.email;
        su.mobile = user.mobile;
        su.status = user.status;
        su.perm = perm;

        sessionService.purgeExpiredLocal();
        String token = sessionService.create(su);
        log.info("[AUTH] 登录成功：userId={}, username={}, roles={}, 权限码{}个, dataScope={}, ip={}",
                Long.valueOf(user.userId), user.username, su.roleCodes(),
                Integer.valueOf(perm.perms == null ? 0 : perm.perms.size()), perm.dataScope, ip);

        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("token", token);
        data.put("expireAt", Long.valueOf(su.expireAt));
        data.put("user", userView(su));
        return data;
    }

    public void logout(String token) {
        if (token != null) {
            sessionService.remove(token);
            log.info("[AUTH] 登出：token 尾号={}", tail(token));
        }
    }

    /** 当前登录用户（含重新解析的权限包，便于页面刷新后拿到最新权限） */
    public Map<String, Object> me(SessionUser session) {
        if (session == null) {
            throw ApiException.unauthorized("未登录或会话已过期，请重新登录");
        }
        // 会话里是快照；这里再取一次（带缓存）可以拿到"管理员刚给我加的角色"。
        // 代价是一次缓存读，换来的是不必强制用户重新登录。
        PermissionSet fresh = permissionService.resolve(session.userId);
        session.perm = fresh;
        return userView(session);
    }

    /** 改自己的密码 */
    @Transactional(rollbackFor = Exception.class)
    public void changePassword(SessionUser session, JSONObject body) {
        if (session == null) {
            throw ApiException.unauthorized("未登录或会话已过期，请重新登录");
        }
        String oldPwd = body == null ? null : body.getString("oldPassword");
        String newPwd = body == null ? null : body.getString("newPassword");
        if (oldPwd == null || oldPwd.length() == 0) {
            throw ApiException.badRequest("请输入原密码");
        }
        validatePasswordStrength(newPwd);

        UserRecord user = store.findUserById(session.userId);
        if (user == null) {
            throw ApiException.notFound("用户不存在");
        }
        if (!passwordEncoder.matches(oldPwd, user.password)) {
            throw ApiException.badRequest("原密码不正确");
        }
        if (oldPwd.equals(newPwd)) {
            throw ApiException.badRequest("新密码不能与原密码相同");
        }
        store.updatePassword(user.userId, passwordEncoder.encode(newPwd));
        // 改完密码踢掉该用户所有会话：这是安全基线，不能省
        sessionService.removeAllOf(user.userId);
        log.info("[AUTH] 修改密码成功并踢下线：userId={}, username={}", Long.valueOf(user.userId), user.username);
    }

    /**
     * 密码强度：长度 ≥ 8，且同时含字母与数字。
     *
     * <p>故意不强制特殊字符：企业内网口令通常还要过 AD 策略，
     * 这里再加一层特殊字符要求只会让人把密码写在便签上。</p>
     */
    public static void validatePasswordStrength(String pwd) {
        if (pwd == null || pwd.length() < 8) {
            throw ApiException.badRequest("密码长度不能少于 8 位");
        }
        boolean hasLetter = false;
        boolean hasDigit = false;
        for (int i = 0; i < pwd.length(); i++) {
            char c = pwd.charAt(i);
            if ((c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z')) {
                hasLetter = true;
            } else if (c >= '0' && c <= '9') {
                hasDigit = true;
            }
        }
        if (!hasLetter || !hasDigit) {
            throw ApiException.badRequest("密码必须同时包含字母和数字");
        }
    }

    /** 会话 -> 前端要的用户视图（字段与 UI 契约逐字一致） */
    public static Map<String, Object> userView(SessionUser su) {
        Map<String, Object> u = new LinkedHashMap<String, Object>();
        u.put("userId", Long.valueOf(su.userId));
        u.put("username", su.username);
        u.put("realName", su.realName);
        u.put("orgId", su.orgId);
        u.put("orgName", su.orgName);
        u.put("email", su.email);
        u.put("mobile", su.mobile);
        u.put("status", su.status);
        PermissionSet p = su.perm == null ? new PermissionSet() : su.perm;
        u.put("roles", p.roles);
        u.put("perms", p.perms);
        u.put("dataScope", p.dataScope);
        u.put("dataScopeDesc", p.dataScopeDesc);
        u.put("orgScopeIds", p.orgScopeIds);
        u.put("selfOnly", Boolean.valueOf(p.selfOnly));
        return u;
    }

    private static String trimToNull(String s) {
        if (s == null) {
            return null;
        }
        String t = s.trim();
        return t.length() == 0 ? null : t;
    }

    private static String tail(String token) {
        if (token == null || token.length() <= 6) {
            return "***";
        }
        return token.substring(token.length() - 6);
    }

    /** 给控制器记录用：把 Date 转成毫秒，避免前端解析时区踩坑 */
    public static Long millis(Date d) {
        return d == null ? null : Long.valueOf(d.getTime());
    }
}
