package com.example.cloud.lab.ops.tracing;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * 一次调用链路上的一个「节点快照」。
 *
 * <p><b>TraceId 与 SpanId 的关系是理解 APM 的第一道坎</b>：
 * <ul>
 *   <li><b>TraceId</b>：一整条链路的身份证。<b>一次用户请求</b>（即使横跨 8 个服务）
 *       只有一个 traceId。网关生成，然后一路透传，所有服务的日志里都带它。</li>
 *   <li><b>SpanId</b>：其中<b>一跳</b>的身份证。一个请求里有多个 span
 *       （HTTP 入口一个、RPC 调用一个、DB 查询一个），每个 span 有自己的 spanId，
 *       并通过 {@code parentSpanId} 组成一棵树。</li>
 * </ul>
 * 所以：<b>traceId 用来捞全链路日志，spanId + parentSpanId 用来还原调用树</b>。
 * 这跟前面 Netty 实验里「一条连接 vs 一个帧」是同一类「整体 vs 局部」的区分。</p>
 *
 * <p><b>32 位 / 16 位 hex 的来历</b>：W3C Trace Context 规范规定 traceId 是 16 字节
 * （32 个 hex 字符）、spanId 是 8 字节（16 个 hex 字符）。这套长度来自
 * Google Dapper 论文，概率上足够保证全局唯一（traceId 空间是 2^128）。</p>
 *
 * <p>本类<b>不用 lombok</b>：手写 getter/setter，字段全是 public 的原因见下——
 * 这是学习代码，字段公开能让 Jackson 序列化时字段名与 Java 名完全一致，
 * 排查 JSON 字段对不上时少一层猜测。生产代码请用 private + getter。</p>
 */
public class Trace {

    /** 32 位十六进制，整条链路唯一 */
    public String traceId;
    /** 16 位十六进制，当前这一跳唯一 */
    public String spanId;
    /** 16 位十六进制，父 span；入口 span 为 null */
    public String parentSpanId;
    /** span 开始的毫秒时间戳（wall clock，用于和日志对齐） */
    public long startMs;
    /** span 名字，例如 "GET /ops/health"、"TraceFilter" */
    public String name;
    /** 自定义标签：http.status、db.rows、user.region……注意只放低基数、非敏感值 */
    public Map<String, String> tags = new LinkedHashMap<String, String>();

    public Trace() {
    }

    public Trace(String traceId, String spanId, String parentSpanId, String name) {
        this.traceId = traceId;
        this.spanId = spanId;
        this.parentSpanId = parentSpanId;
        this.name = name;
        this.startMs = System.currentTimeMillis();
    }

    /** 打标签；值为 null 时忽略（避免 JSON 里出现 "k":null） */
    public Trace tag(String key, String value) {
        if (key != null && value != null) {
            tags.put(key, value);
        }
        return this;
    }

    /**
     * 派生子 span：<b>traceId 不变、spanId 新建、parentSpanId 指向当前 span</b>。
     * 这三条正是「span 树」能够被还原的全部信息。
     */
    public Trace child(String childName) {
        Trace c = new Trace(this.traceId, TraceContext.randomSpanId(), this.spanId, childName);
        c.tags.put("parent.name", this.name == null ? "" : this.name);
        return c;
    }

    public String getTraceId() {
        return traceId;
    }

    public String getSpanId() {
        return spanId;
    }

    public String getParentSpanId() {
        return parentSpanId;
    }

    public long getStartMs() {
        return startMs;
    }

    public String getName() {
        return name;
    }

    public Map<String, String> getTags() {
        return tags;
    }

    /** 给页面用的扁平 Map（不暴露 public 字段的原始对象，便于以后字段改名） */
    public Map<String, Object> toMap() {
        Map<String, Object> m = new LinkedHashMap<String, Object>();
        m.put("traceId", traceId);
        m.put("spanId", spanId);
        m.put("parentSpanId", parentSpanId);
        m.put("name", name);
        m.put("startMs", startMs);
        m.put("tags", tags);
        return m;
    }
}
