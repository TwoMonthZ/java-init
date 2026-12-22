package com.example.cloud.platform.gateway;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.client.discovery.EnableDiscoveryClient;

/**
 * 统一入口网关（默认 8088，与原单体端口一致，上游调用方无需改配置）。
 *
 * <p>职责：</p>
 * <ul>
 *   <li>按前缀把请求路由到 9 个 lab 服务；</li>
 *   <li>承载首页 {@code home.html} 与各实验台页面，以及短路径跳转。</li>
 * </ul>
 *
 * <p>为了保持"路径不变"，路由规则故意做成前缀透传，不做 StripPrefix：</p>
 * <ul>
 *   <li>{@code /auth/**} → lab-auth；{@code /ai/**} → lab-ai；{@code /netty/**} → lab-netty</li>
 *   <li>{@code /redis/**} → lab-redis；{@code /mq/**} → lab-mq；{@code /dist/**} → lab-distributed</li>
 *   <li>{@code /web/**} → lab-web；{@code /spring/**} → lab-spring；{@code /ops/**} → lab-ops</li>
 * </ul>
 * 下游服务的路径前缀就是网关前缀，形如 {@code /redis/state}。
 */
@SpringBootApplication
@EnableDiscoveryClient
public class GatewayApplication {

    public static void main(String[] args) {
        SpringApplication.run(GatewayApplication.class, args);
    }
}
