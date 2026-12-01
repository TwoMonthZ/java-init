package com.example.cloud.gateway.config;

import java.net.URI;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.cloud.gateway.config.GatewayProperties;
import org.springframework.cloud.gateway.route.RouteDefinition;
import org.springframework.cloud.loadbalancer.core.ReactorServiceInstanceLoadBalancer;
import org.springframework.cloud.loadbalancer.support.LoadBalancerClientFactory;
import org.springframework.context.SmartLifecycle;
import org.springframework.stereotype.Component;

/**
 * 启动时预热每个 lb:// 服务的负载均衡上下文。
 *
 * <p>不预热会出现什么问题（实测踩到过）：网关第一次转发到某个 lb:// 服务时，
 * {@code NamedContextFactory.createContext} 才懒创建该服务的 LoadBalancer 子上下文，
 * 创建完要发布 ContextRefreshedEvent，而 {@code WeightCalculatorWebFilter} 收到事件后
 * 在 {@code onApplicationEvent} 里调用了 {@code Flux.blockLast()}。这时如果创建动作发生在
 * Netty 的 {@code reactor-http-nio-*} 线程上（也就是第一个真正的用户请求），Reactor 会直接
 * 抛 {@code IllegalStateException: block()/blockFirst()/blockLast() are blocking,
 * which is not supported in thread reactor-http-nio-2}，那个请求得到 500：
 *
 * <pre>
 * 21:12:05.153 ERROR [reactor-http-nio-2] 500 Server Error for HTTP GET "/demo/api/state"
 * java.lang.IllegalStateException: block()/blockFirst()/blockLast() are blocking ...
 *   at ...WeightCalculatorWebFilter.lambda$onApplicationEvent$0(WeightCalculatorWebFilter.java:133)
 *   at ...NamedContextFactory.createContext(NamedContextFactory.java:155)
 * </pre>
 *
 * <p>这是 Spring Cloud Gateway 3.1.x 的框架内部顺序问题，不是本项目配置错。
 * 现象上就是"网关重启后头几个请求偶发 500，重试就好了"，但演示页每 5 秒轮询
 * /demo/api/state，一旦重启就会在浏览器上冒一个红叉，看起来像不稳定。
 *
 * <p>修法：抢在 Web 服务器启动之前（phase 比 WebServerStartStopLifecycle 的
 * {@code Integer.MAX_VALUE - 1} 更早 1 格），在主线程上把所有 lb:// 路线的子上下文先建出来。
 * 主线程不是 reactor 线程，blockLast() 在这里合法；等真正来请求时上下文已经存在，
 * 走的是 getContext 的缓存分支，不会再触发事件发布。
 *
 * <p>为什么不用"run.bat 里启动后自己 curl 一下"这种预热：那只是把 500 提前到脚本里，
 * 手工 java -jar 启动、或者外部监控抢在前面时照样会露出 500。这里在进程内部解决更彻底。
 */
@Component
public class LoadBalancerWarmup implements SmartLifecycle {

    private static final Logger log = LoggerFactory.getLogger(LoadBalancerWarmup.class);

    /** 比 WebServerStartStopLifecycle（Integer.MAX_VALUE - 1）早启动。 */
    private static final int PHASE = Integer.MAX_VALUE - 2;

    private final GatewayProperties gatewayProperties;
    private final ObjectProvider<LoadBalancerClientFactory> loadBalancerClientFactory;

    private volatile boolean running;

    public LoadBalancerWarmup(GatewayProperties gatewayProperties,
                              ObjectProvider<LoadBalancerClientFactory> loadBalancerClientFactory) {
        this.gatewayProperties = gatewayProperties;
        this.loadBalancerClientFactory = loadBalancerClientFactory;
    }

    @Override
    public void start() {
        running = true;
        LoadBalancerClientFactory factory = loadBalancerClientFactory.getIfAvailable();
        if (factory == null) {
            log.warn("[GW-WARMUP] 容器里没有 LoadBalancerClientFactory，跳过负载均衡上下文预热。");
            return;
        }
        int ok = 0;
        int failed = 0;
        for (RouteDefinition route : gatewayProperties.getRoutes()) {
            String serviceId = serviceIdOf(route.getUri());
            if (serviceId == null) {
                continue;
            }
            try {
                // 这一步就是让 NamedContextFactory 立刻建出该服务的子上下文。
                factory.getInstances(serviceId, ReactorServiceInstanceLoadBalancer.class);
                ok++;
                log.info("[GW-WARMUP] 已预热负载均衡上下文：route={}, service={}", route.getId(), serviceId);
            } catch (Exception e) {
                // 预热失败不能拦住启动：真来请求时还会走原来的懒加载分支（可能仍报 500，但不影响进程起来）。
                failed++;
                log.warn("[GW-WARMUP] 预热失败，route={}, service={}, 原因={}", route.getId(), serviceId,
                        e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        }
        if (ok > 0 || failed > 0) {
            log.info("[GW-WARMUP] 预热结束：成功 {} 个，失败 {} 个。", ok, failed);
        }
    }

    /**
     * 从路由 uri 里取服务名：{@code lb://integrated-yqt-service} → {@code integrated-yqt-service}。
     * 非 lb 协议（http/https/ws 等直连路由）不需要负载均衡上下文，返回 null。
     */
    private static String serviceIdOf(URI uri) {
        if (uri == null || uri.getScheme() == null) {
            return null;
        }
        if (!"lb".equalsIgnoreCase(uri.getScheme())) {
            return null;
        }
        String host = uri.getHost();
        return (host == null || host.trim().isEmpty()) ? null : host.trim();
    }

    @Override
    public void stop() {
        running = false;
    }

    @Override
    public boolean isRunning() {
        return running;
    }

    @Override
    public boolean isAutoStartup() {
        return true;
    }

    @Override
    public int getPhase() {
        return PHASE;
    }
}
