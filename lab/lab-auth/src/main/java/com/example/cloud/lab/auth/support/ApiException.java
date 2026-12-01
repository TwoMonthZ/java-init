package com.example.cloud.lab.auth.support;

/**
 * 业务异常：带业务码与 HTTP 状态。
 *
 * <p>为什么不用 {@code RuntimeException} + 到处判空：权限服务的失败语义很集中——
 * 401 未登录、403 无权限、400 参数不对、409 冲突（例如单位下还有子单位）。
 * 抛一个带状态码的异常，由 {@link GlobalExceptionHandler} 统一转成 JSON，
 * 控制器里就能保持"成功路径一条直线"。</p>
 */
public class ApiException extends RuntimeException {

    private static final long serialVersionUID = 1L;

    /** HTTP 状态码，同时也是响应体里的业务码 */
    private final int status;

    public ApiException(int status, String message) {
        super(message);
        this.status = status;
    }

    public int getStatus() {
        return status;
    }

    public static ApiException badRequest(String msg) {
        return new ApiException(400, msg);
    }

    public static ApiException unauthorized(String msg) {
        return new ApiException(401, msg);
    }

    public static ApiException forbidden(String msg) {
        return new ApiException(403, msg);
    }

    public static ApiException notFound(String msg) {
        return new ApiException(404, msg);
    }

    public static ApiException conflict(String msg) {
        return new ApiException(409, msg);
    }
}
