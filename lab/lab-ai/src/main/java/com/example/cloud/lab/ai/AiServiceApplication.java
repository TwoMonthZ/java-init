package com.example.cloud.lab.ai;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.client.discovery.EnableDiscoveryClient;

/**
 * 智能助手服务（端口 8182）：基于 langchain4j 的会话式接口。
 *
 * <pre>
 *   浏览器/调用方
 *        |
 *        v
 *   platform-gateway :8088   /ai/**
 *        |
 *        v
 *   lab-ai :8182
 *        |            |
 *        |            +--> 进程内样例数据（工具：查单位/查员工/统计）
 *        +--> Redis（会话记忆 + 两级缓存）
 *        +--> 大模型（provider=mock/local/cloud 三选一，改配置即可切换）
 * </pre>
 *
 * 为什么单独一个服务而不塞进别的模块：
 * 大模型调用是长耗时（秒级到十几秒）、且需要随流量独立扩容的负载，
 * 与普通 CRUD（短报文、毫秒级）混在一起，一次模型超时就会拖住整条业务线程池。
 * 分开部署后互不影响。
 */
@SpringBootApplication
@EnableDiscoveryClient
public class AiServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(AiServiceApplication.class, args);
    }
}
