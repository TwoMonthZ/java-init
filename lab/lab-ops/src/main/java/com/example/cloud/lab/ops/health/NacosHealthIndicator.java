package com.example.cloud.lab.ops.health;

import com.alibaba.nacos.api.NacosFactory;
import com.alibaba.nacos.api.naming.NamingService;
import com.alibaba.nacos.api.naming.pojo.Instance;
import com.example.cloud.lab.ops.config.OpsProperties;
import org.springframework.stereotype.Component;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Properties;

/**
 * Nacos 健康探针：查一次服务列表，顺便统计本服务在注册中心里有没有实例。
 *
 * <p><b>它能回答两个不同的问题</b>，这在运维上非常重要：
 * <ol>
 *   <li><b>Nacos 服务器活不活</b> —— 请求能不能返回。挂了 → 服务发现失效，
 *       网关找不到下游（{@code lb://lab-ops} 解析不出地址）。</li>
 *   <li><b>我自己在不在注册列表里</b> —— 这才是「我能不能被网关发现」。
 *       常见故障：服务进程好好的、端口通、本机 curl 也正常，但<b>网关就是 503</b>，
 *       原因是注册失败（namespace 写错、group 写错、网络单向）。这种情况
 *       只看「进程存活」是绝对查不出来的，必须问注册中心。</li>
 * </ol></p>
 *
 * <p><b>坑 1：不要复用 Spring Cloud 的 DiscoveryClient 来做这件事</b>。
 * 它是带本地缓存的（免得每次调用都打 Nacos），读缓存做健康检查等于自欺欺人——
 * 缓存里永远是「上次还活着」。所以这里<b>自己建一个 NamingService</b>，
 * 每次都真的发一次 {@code getAllInstances} 请求。收益是探针可信。</p>
 *
 * <p><b>坑 2：探针里绝不能重试</b>。健康检查的超时预算就 1~2 秒，
 * SDK 默认的重试会让探针必然超时，然后把「Nacos 抖动一下」放大成「我 DOWN 了」。
 * 所以创建 NamingService 时把超时调短、重试关掉。</p>
 *
 * <p><b>坑 3：NamingService 要复用，不要每次 shutdown</b>。
 * 它底层是一条 gRPC 长连接 + 若干线程。每 10 秒 new 一个再关一个，
 * 一小时就是几百次连接建立，日志里全是重连噪声，还可能把 Nacos 端打到限流。
 * 所以下面用 volatile 字段缓存实例，只在创建失败后重试。</p>
 *
 * <p><b>坑 4（本机实测踩出来的）：请求失败后<b>不要</b>把缓存的实例置空</b>。
 * 最初写成「失败 → naming=null，下次重建」，Nacos 没启动时探针每 3 秒重建一个
 * NamingService，每个都会拉起 gRPC 客户端线程池：实测 10 分钟线程数 50 → 157，
 * 其中 {@code nacos-grpc-client-executor} 38 个、{@code grpc-nio-worker} 16 个。
 * 健康检查本身成了内存/线程泄漏源，这是可观测性代码反噬业务的经典例子。
 * 正确做法：保留实例让 SDK 自己重连；只在「创建」失败时清空，并加 30 秒冷却。</p>
 */
@Component
public class NacosHealthIndicator implements HealthIndicator {

    private static final long TIMEOUT_MS = 1500L;
    /** 创建失败后的冷却窗口，见 namingService() 注释 */
    private static final long CREATE_COOLDOWN_MS = 30_000L;
    /** 拿哪个服务来验证 Nacos 可用：拿自己，一举两得 */
    private static final String PROBE_SERVICE = "lab-ops";
    private static final String SERVER_ADDR = "127.0.0.1:8848";

    private final OpsProperties props;
    /** 见类注释坑 3：复用，不每次新建 */
    private volatile NamingService naming;
    /** 上次「创建」失败的时刻，0 表示从未失败 */
    private volatile long lastCreateFailMs = 0L;

    public NacosHealthIndicator(OpsProperties props) {
        this.props = props;
    }

    @Override
    public String name() {
        return "nacos";
    }

    @Override
    public HealthResult check() {
        long start = System.currentTimeMillis();
        Map<String, Object> details = new LinkedHashMap<String, Object>();
        details.put("serverAddr", SERVER_ADDR);
        details.put("probeService", PROBE_SERVICE);
        NamingService ns = null;
        try {
            ns = namingService();
            List<Instance> instances = ns.getAllInstances(PROBE_SERVICE);
            long cost = System.currentTimeMillis() - start;
            details.put("instanceCount", instances.size());
            List<Map<String, Object>> list = new ArrayList<Map<String, Object>>();
            for (Instance ins : instances) {
                Map<String, Object> m = new LinkedHashMap<String, Object>();
                m.put("ip", ins.getIp());
                m.put("port", ins.getPort());
                m.put("healthy", ins.isHealthy());
                m.put("enabled", ins.isEnabled());
                m.put("weight", ins.getWeight());
                list.add(m);
            }
            details.put("instances", list);
            if (instances.isEmpty()) {
                // 关键判断：列表为空 ≠ Nacos 挂了。Nacos 能正常回「没有实例」，
                // 说明它是活着的，问题在注册侧（namespace/group/网络方向）。
                details.put("hint", "Nacos 可达，但 " + PROBE_SERVICE + " 没有注册实例——"
                        + "检查 namespace/group 是否与服务端一致，或本进程是否注册成功");
                return HealthResult.up(name(), cost, details);
            }
            return HealthResult.up(name(), cost, details);
        } catch (Exception e) {
            long cost = System.currentTimeMillis() - start;
            details.put("error", e.getClass().getSimpleName());
            details.put("message", String.valueOf(e.getMessage()));
            details.put("hint", "Nacos 未启动时服务本身仍可运行，只是网关的 lb:// 找不到实例");
            // 坑 4（实测踩出来的）：请求失败时**不要**把 naming 置空。
            // NamingService 底层是 gRPC 长连接 + 一组线程，置空等于「每次探针都重建一个」，
            // 而探针 3 秒一次 —— 实测 10 分钟内线程数从 50 涨到 157，直接把进程拖垮。
            // 正确的做法是保留实例让 SDK 自己重连；只有当「创建」本身失败时才清空，
            // 并加一个冷却窗口，避免创建失败时反复重建。
            if (ns == null) {
                lastCreateFailMs = System.currentTimeMillis();
            }
            return HealthResult.down(name(), cost, details);
        }
    }

    /**
     * 懒加载并缓存 NamingService。
     *
     * <p>第二个参数是「冷却窗口」：创建失败后 30 秒内不再尝试。
     * 探针是有周期的，没有冷却的话一次 Nacos 重启会触发几十次 createNamingService，
     * 每次都留下半初始化的连接。</p>
     */
    private NamingService namingService() throws Exception {
        NamingService ns = this.naming;
        if (ns != null) {
            return ns;
        }
        long sinceFail = System.currentTimeMillis() - lastCreateFailMs;
        if (lastCreateFailMs > 0 && sinceFail < CREATE_COOLDOWN_MS) {
            throw new IllegalStateException("上次创建 NamingService 失败，冷却中（还剩 "
                    + ((CREATE_COOLDOWN_MS - sinceFail) / 1000) + " 秒）");
        }
        synchronized (this) {
            if (this.naming != null) {
                return this.naming;
            }
            Properties p = new Properties();
            p.put("serverAddr", SERVER_ADDR);
            // 关重试、调短超时：见类注释坑 2
            p.put("namingRequestTimeout", String.valueOf(TIMEOUT_MS));
            p.put("namingRequestDomainMaxRetry", "0");
            try {
                this.naming = NacosFactory.createNamingService(p);
            } catch (Exception e) {
                lastCreateFailMs = System.currentTimeMillis();
                throw e;
            }
            return this.naming;
        }
    }

    /** 容器关闭时释放 gRPC 连接（@PreDestroy 是 Spring 的销毁回调，见实验 6 的 kill -15 说明） */
    @javax.annotation.PreDestroy
    public void shutdown() {
        NamingService ns = this.naming;
        this.naming = null;
        if (ns != null) {
            try {
                ns.shutDown();
            } catch (Exception ignore) {
                // 关闭失败不影响进程退出
            }
        }
    }
}
