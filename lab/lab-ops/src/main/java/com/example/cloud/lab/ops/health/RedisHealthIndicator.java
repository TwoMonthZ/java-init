package com.example.cloud.lab.ops.health;

import org.springframework.data.redis.connection.RedisConnection;
import org.springframework.data.redis.connection.RedisConnectionFactory;
import org.springframework.stereotype.Component;

import java.util.LinkedHashMap;
import java.util.Map;

/**
 * Redis 健康探针：发一条 {@code PING}，看能不能在超时内拿到 {@code PONG}。
 *
 * <p><b>为什么健康检查要真的「打一次网络」而不是看连接池状态</b>：
 * 连接池里有空闲连接不代表 Redis 还活着——网络分区、Redis 主从切换、
 * 甚至对端防火墙静默丢包，连接对象都还「存在」，只有真发一次请求才知道。
 * <b>健康检查必须探测真实的端到端路径</b>，这是它和「监控端口存活」的本质区别。</p>
 *
 * <p><b>为什么用 PING 而不是 {@code SET/GET}</b>：
 * PING 是 O(1)、无副作用、不写数据。健康检查每 10 秒跑一次，
 * 用写操作会污染数据、还会在 Redis 的慢日志里留下记录。
 * 同理，数据库健康检查应该用 {@code SELECT 1} 而不是 count 一张大表。</p>
 *
 * <p><b>坑：本探针必须在自己的线程里带超时</b>。Lettuce 的默认命令超时来自
 * {@code spring.redis.timeout}，但连接建立阶段可能更久（DNS 解析、TCP 握手）。
 * 本实现用「提交到独立线程 + {@code Future.get(timeout)}」兜底：
 * 探针挂住不返回，比探针返回 DOWN 危险得多——它会把整个 /health 接口拖死，
 * 于是 K8s 连「服务是死是活」都判断不了。真实 Actuator 的每个 indicator
 * 也是被包在带超时的执行器里的。</p>
 */
@Component
public class RedisHealthIndicator implements HealthIndicator {

    /** 探针自身的硬超时：必须远小于 K8s 探针的 timeoutSeconds */
    private static final long TIMEOUT_MS = 1500L;

    private final RedisConnectionFactory connectionFactory;

    /** 用单独的守护线程做探测，避免探针卡住主流程。见类注释最后的坑 */
    private final java.util.concurrent.ExecutorService probePool;

    public RedisHealthIndicator(RedisConnectionFactory connectionFactory) {
        this.connectionFactory = connectionFactory;
        this.probePool = java.util.concurrent.Executors.newSingleThreadExecutor(r -> {
            Thread t = new Thread(r, "health-probe-redis");
            t.setDaemon(true);
            return t;
        });
    }

    @Override
    public String name() {
        return "redis";
    }

    @Override
    public HealthResult check() {
        long start = System.currentTimeMillis();
        Map<String, Object> details = new LinkedHashMap<String, Object>();
        details.put("probe", "PING");
        details.put("timeoutMs", TIMEOUT_MS);
        try {
            final RedisConnectionFactory factory = connectionFactory;
            java.util.concurrent.Future<String> f = probePool.submit(() -> {
                RedisConnection conn = factory.getConnection();
                try {
                    // PING 期望返回 PONG。返回 null 说明连接被对端关了。
                    String pong = conn.ping();
                    return pong == null ? "null" : pong;
                } finally {
                    // 必须 close：不关连接会耗尽连接池，探针自己把服务搞挂
                    conn.close();
                }
            });
            String pong = f.get(TIMEOUT_MS, java.util.concurrent.TimeUnit.MILLISECONDS);
            long cost = System.currentTimeMillis() - start;
            details.put("reply", pong);
            if ("PONG".equalsIgnoreCase(pong)) {
                return HealthResult.up(name(), cost, details);
            }
            details.put("error", "unexpected reply: " + pong);
            return HealthResult.down(name(), cost, details);
        } catch (java.util.concurrent.TimeoutException e) {
            long cost = System.currentTimeMillis() - start;
            details.put("error", "timeout after " + TIMEOUT_MS + "ms");
            details.put("hint", "Redis 未启动或网络不可达；Lettuce 命令超时是 spring.redis.timeout");
            return HealthResult.down(name(), cost, details);
        } catch (Exception e) {
            long cost = System.currentTimeMillis() - start;
            details.put("error", e.getClass().getSimpleName());
            details.put("message", String.valueOf(e.getMessage()));
            return HealthResult.down(name(), cost, details);
        }
    }
}
