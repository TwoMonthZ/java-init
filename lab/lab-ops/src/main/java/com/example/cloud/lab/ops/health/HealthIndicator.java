package com.example.cloud.lab.ops.health;

import java.util.Map;

/**
 * 健康检查指标的统一接口。
 *
 * <p><b>它在模仿谁</b>：Spring Boot Actuator 的 {@code org.springframework.boot.actuate.health.HealthIndicator}。
 * Actuator 里 {@code /actuator/health} 的返回体是
 * <pre>{"status":"UP","components":{"redis":{"status":"UP","details":{...}}}}</pre>
 * 本接口的 {@code name/status/details} 就是它的三段。手写一遍的意义在于：
 * 你会意识到<b>「健康检查」的本质是「一次带超时的探测 + 一个状态枚举」</b>，
 * 而不是什么框架魔法。</p>
 *
 * <p><b>为什么每个 indicator 都要带 {@code costMs}</b>：
 * 健康检查自己也可能变慢。一个 Redis PING 卡 5 秒，健康检查就卡 5 秒；
 * 如果 K8s 的探针 timeout 是 1 秒，它会把一个「其实活着只是 Redis 慢」的实例判定为不可用，
 * 于是反复重启——<b>健康检查拖垮服务的事故里，一半是这个原因</b>。
 * 所以每个探针必须：① 自己带超时；② 把耗时暴露出来，让运维能看到
 * 「探针耗时 P99 已经接近 timeout 了」这个早期信号。</p>
 *
 * <p><b>状态为什么要有 UNKNOWN</b>：世界不是二元的。Nacos 没配置、磁盘信息读不到，
 * 这些既不是「健康」也不是「故障」。真实运维里 UP/DOWN 二元会把「信息缺失」
 * 误报成「服务挂了」，制造大量无效告警。Actuator 也有 UNKNOWN，
 * 只是默认不展示（{@code management.endpoint.health.show-details=when-authorized}）。</p>
 */
public interface HealthIndicator {

    /** 指标名，展示用，例如 "redis" / "nacos" / "disk" */
    String name();

    /**
     * 执行探测并返回结果。
     *
     * <p><b>实现必须保证：不抛异常、不阻塞超过超时值。</b>
     * 一个会抛异常的健康检查比没有健康检查更糟：它会让整个 /health 接口 500，
     * 于是「哪个依赖挂了」这个信息本身也丢了。</p>
     */
    HealthResult check();

    /** 单次探测的结果。用 public 字段 + 手写 getter，不用 lombok。 */
    class HealthResult {
        public String name;
        /** UP / DOWN / UNKNOWN */
        public String status;
        public Map<String, Object> details;
        public long costMs;

        public HealthResult() {
        }

        public HealthResult(String name, String status, Map<String, Object> details, long costMs) {
            this.name = name;
            this.status = status;
            this.details = details;
            this.costMs = costMs;
        }

        public static HealthResult up(String name, long costMs, Map<String, Object> details) {
            return new HealthResult(name, "UP", details, costMs);
        }

        public static HealthResult down(String name, long costMs, Map<String, Object> details) {
            return new HealthResult(name, "DOWN", details, costMs);
        }

        public static HealthResult unknown(String name, long costMs, Map<String, Object> details) {
            return new HealthResult(name, "UNKNOWN", details, costMs);
        }

        public boolean isUp() {
            return "UP".equals(status);
        }

        public String getName() {
            return name;
        }

        public String getStatus() {
            return status;
        }

        public Map<String, Object> getDetails() {
            return details;
        }

        public long getCostMs() {
            return costMs;
        }
    }
}
