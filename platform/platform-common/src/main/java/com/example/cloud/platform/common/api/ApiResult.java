package com.example.cloud.platform.common.api;

import java.io.Serializable;
import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 统一响应体。
 *
 * <p>注意：一轻通（用友协同）对外接口有一批<b>固定的历史报文格式</b>
 * （如 <code>{"code":200,"msg":"接收成功","data":[...]}</code>、待办推送
 * <code>{"code":"200","data":{"flag":0}}</code> 判定），这些格式由上游系统按字面
 * 解析，不能替换成通用包装。因此本类只用于<b>本工程内部接口</b>
 * （服务自检、健康检查、调试端点等）；对外报文仍由各业务类按原样拼装。</p>
 *
 * @param <T> 数据体类型
 */
public class ApiResult<T> implements Serializable {

    private static final long serialVersionUID = 1L;

    /** 业务码，200 表示成功 */
    private int code;
    /** 提示信息 */
    private String msg;
    /** 数据体 */
    private T data;
    /** 服务名，便于排查是哪个微服务返回的 */
    private String service;
    /** 服务器时间戳（毫秒） */
    private long timestamp = System.currentTimeMillis();

    public ApiResult() {
    }

    public ApiResult(int code, String msg, T data) {
        this.code = code;
        this.msg = msg;
        this.data = data;
    }

    public static <T> ApiResult<T> ok(T data) {
        return new ApiResult<T>(200, "ok", data);
    }

    public static <T> ApiResult<T> ok() {
        return new ApiResult<T>(200, "ok", null);
    }

    public static <T> ApiResult<T> fail(String msg) {
        return new ApiResult<T>(500, msg, null);
    }

    public static <T> ApiResult<T> fail(int code, String msg) {
        return new ApiResult<T>(code, msg, null);
    }

    public ApiResult<T> withService(String service) {
        this.service = service;
        return this;
    }

    /** 转成 Map 便于在调试端点上直接序列化（保持字段顺序稳定） */
    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("code", code);
        m.put("msg", msg);
        m.put("data", data);
        m.put("service", service);
        m.put("timestamp", timestamp);
        return m;
    }

    public int getCode() {
        return code;
    }

    public void setCode(int code) {
        this.code = code;
    }

    public String getMsg() {
        return msg;
    }

    public void setMsg(String msg) {
        this.msg = msg;
    }

    public T getData() {
        return data;
    }

    public void setData(T data) {
        this.data = data;
    }

    public String getService() {
        return service;
    }

    public void setService(String service) {
        this.service = service;
    }

    public long getTimestamp() {
        return timestamp;
    }

    public void setTimestamp(long timestamp) {
        this.timestamp = timestamp;
    }
}
