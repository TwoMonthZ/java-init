package com.example.cloud.lab.auth.web;

import com.alibaba.fastjson.JSONObject;
import com.example.cloud.lab.auth.model.SessionUser;
import com.example.cloud.lab.auth.service.AuthService;
import com.example.cloud.lab.auth.support.AuthContext;
import com.example.cloud.platform.common.api.ApiResult;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import javax.servlet.http.HttpServletRequest;

/**
 * 认证接口：登录 / 登出 / 当前用户 / 改密码。
 *
 * <p>{@code /auth/login} 与 {@code /auth/state} 在白名单里（免登录），
 * 其余都要带 token。返回统一用 {@link ApiResult}，
 * 失败由 {@code GlobalExceptionHandler} 转成 401/403/400/409。</p>
 */
@RestController
@RequestMapping("/auth")
public class AuthController {

    private final AuthService authService;

    public AuthController(AuthService authService) {
        this.authService = authService;
    }

    @PostMapping("/login")
    public ApiResult<Object> login(@RequestBody(required = false) String body, HttpServletRequest request) {
        JSONObject json;
        try {
            json = body == null || body.trim().length() == 0 ? new JSONObject() : JSONObject.parseObject(body);
        } catch (Exception e) {
            throw com.example.cloud.lab.auth.support.ApiException.badRequest("请求体不是合法 JSON");
        }
        return ApiResult.<Object>ok(authService.login(json, clientIp(request)));
    }

    @PostMapping("/logout")
    public ApiResult<Object> logout() {
        authService.logout(AuthContext.token());
        return ApiResult.<Object>ok();
    }

    @GetMapping("/me")
    public ApiResult<Object> me() {
        return ApiResult.<Object>ok(authService.me(AuthContext.user()));
    }

    @PostMapping("/password")
    public ApiResult<Object> changePassword(@RequestBody(required = false) String body) {
        JSONObject json;
        try {
            json = body == null || body.trim().length() == 0 ? new JSONObject() : JSONObject.parseObject(body);
        } catch (Exception e) {
            throw com.example.cloud.lab.auth.support.ApiException.badRequest("请求体不是合法 JSON");
        }
        SessionUser user = AuthContext.user();
        authService.changePassword(user, json);
        return ApiResult.ok();
    }

    /**
     * 取客户端 IP。
     *
     * <p>经过网关时 {@code remoteAddr} 是网关的地址，所以优先看
     * {@code X-Forwarded-For} 的第一段；取不到再退回 remoteAddr。
     * 这个值只用于记录与审计，<b>不参与任何安全判定</b>（可伪造）。</p>
     */
    private static String clientIp(HttpServletRequest request) {
        String xff = request.getHeader("X-Forwarded-For");
        if (xff != null && xff.trim().length() > 0) {
            int idx = xff.indexOf(',');
            return (idx > 0 ? xff.substring(0, idx) : xff).trim();
        }
        String real = request.getHeader("X-Real-IP");
        if (real != null && real.trim().length() > 0) {
            return real.trim();
        }
        return request.getRemoteAddr();
    }
}
