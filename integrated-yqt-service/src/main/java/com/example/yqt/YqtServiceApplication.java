package com.example.yqt;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.cloud.client.discovery.EnableDiscoveryClient;

import com.example.yqt.config.YqtProperties;

/**
 * 一轻通（用友协同办公平台）待办 / 通知 / 预警 微服务。
 *
 * <h3>在微服务体系里的位置</h3>
 * <pre>
 *  浏览器 ──► integrated-gateway :8088 ──► integrated-yqt-service :8081
 *                                              │
 *                                              └─► 一轻通开放平台（经网关 /mock 模拟）
 *  主数据平台 ──► integrated-gateway ──► integrated-masterdata-service :8082
 * </pre>
 *
 * <p>对外访问入口仍是 <b>http://localhost:8088/demo</b>（网关），
 * 与原单体保持一致，前端演示页不需要改任何地址。</p>
 *
 * <p>本服务只提供 {@code /demo/api/**}、{@code /yqt/**}、{@code /mock/**}、
 * {@code /portal/**} 这几组路径，路由由网关按前缀转发过来（不 StripPrefix）。</p>
 */
@SpringBootApplication
@EnableDiscoveryClient
@EnableConfigurationProperties(YqtProperties.class)
public class YqtServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(YqtServiceApplication.class, args);
    }
}
