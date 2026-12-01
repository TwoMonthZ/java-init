package com.example.cloud.gateway;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.client.discovery.EnableDiscoveryClient;

/**
 * 统一入口网关（默认 8088，与原单体端口一致，上游调用方无需改配置）。
 *
 * <p>职责：</p>
 * <ul>
 *   <li>按业务域把请求路由到 integrated-yqt-service / integrated-masterdata-service；</li>
 *   <li>承载演示页 {@code /index.html} 与 {@code /demo} 跳转。</li>
 * </ul>
 *
 * <p>为了保持"路径不变"，路由规则故意做成前缀透传，不做 StripPrefix：</p>
 * <ul>
 *   <li>{@code /demo/api/**}、{@code /yqt/**}、{@code /mock/**}、{@code /portal/**} → 一轻通服务</li>
 *   <li>{@code /rest/services/masterdata/**}、{@code /api/masterdata/**} → 主数据服务</li>
 * </ul>
 * 这两个前缀是原单体里既有的对外路径，改了就会打断上游。
 */
@SpringBootApplication
@EnableDiscoveryClient
public class GatewayApplication {

    public static void main(String[] args) {
        SpringApplication.run(GatewayApplication.class, args);
    }
}
