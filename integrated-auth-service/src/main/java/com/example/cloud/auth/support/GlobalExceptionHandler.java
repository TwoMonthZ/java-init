package com.example.cloud.auth.support;

import com.example.cloud.common.api.ApiResult;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.http.HttpStatus;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.RestControllerAdvice;

/**
 * 全局异常 → 统一 JSON。
 *
 * <p>约定：HTTP 状态码与响应体里的 {@code code} 保持一致
 * （401 未登录、403 无权限、400 参数、404 不存在、409 冲突、500 其它）。
 * 前端只判 HTTP 状态就能决定是"回登录页"还是"提示没权限"。</p>
 */
@RestControllerAdvice
public class GlobalExceptionHandler {

    private static final Logger log = LoggerFactory.getLogger(GlobalExceptionHandler.class);

    private static final String SERVICE = "integrated-auth-service";

    @ExceptionHandler(ApiException.class)
    public ResponseEntity<ApiResult<Object>> handleApi(ApiException e) {
        HttpStatus status = HttpStatus.resolve(e.getStatus());
        if (status == null) {
            status = HttpStatus.INTERNAL_SERVER_ERROR;
        }
        // 401/403 是正常业务分支，用 debug；5xx 才算需要关注
        if (e.getStatus() >= 500) {
            log.warn("[AUTH] 请求失败：{}", e.getMessage());
        } else {
            log.debug("[AUTH] 请求被拒绝：{} {}", e.getStatus(), e.getMessage());
        }
        ApiResult<Object> body = ApiResult.fail(e.getStatus(), e.getMessage()).withService(SERVICE);
        return ResponseEntity.status(status).body(body);
    }

    @ExceptionHandler(IllegalArgumentException.class)
    public ResponseEntity<ApiResult<Object>> handleIllegalArgument(IllegalArgumentException e) {
        return ResponseEntity.status(HttpStatus.BAD_REQUEST)
                .body(ApiResult.fail(400, e.getMessage()).withService(SERVICE));
    }

    @ExceptionHandler(Exception.class)
    public ResponseEntity<ApiResult<Object>> handleOther(Exception e) {
        log.error("[AUTH] 未预期异常", e);
        return ResponseEntity.status(HttpStatus.INTERNAL_SERVER_ERROR)
                .body(ApiResult.fail(500, "服务器内部错误：" + e.getMessage()).withService(SERVICE));
    }
}
