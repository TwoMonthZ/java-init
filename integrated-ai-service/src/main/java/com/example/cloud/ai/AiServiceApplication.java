package com.example.cloud.ai;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.client.discovery.EnableDiscoveryClient;

/**
 * 智能助手服务（端口 8083）：基于 langchain4j 的会话式接口。
 *
 * <pre>
 *   浏览器/调用方
 *        |
 *        v
 *   integrated-gateway :8088   /ai/**
 *        |
 *        v
 *   integrated-ai-service :8083
 *        |            |
 *        |            +--> integrated-masterdata-service :8082  （工具调用：查单位/查员工）
 *        +--> Redis（会话记忆 + 两级缓存）
 *        +--> 大模型（provider=mock/local/cloud 三选一，改配置即可切换）
 * </pre>
 *
 * 为什么单独一个服务而不塞进 yqt / masterdata：
 * 大模型调用是长耗时（秒级到十几秒）、且需要随流量独立扩容的负载，
 * 与一轻通推送（短报文、失败要重试）和主数据接收（批量写库、要快）混在一起，
 * 一次模型超时就会拖住整条业务线程池。分开部署后互不影响。
 */
@SpringBootApplication
@EnableDiscoveryClient
public class AiServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(AiServiceApplication.class, args);
    }
}
