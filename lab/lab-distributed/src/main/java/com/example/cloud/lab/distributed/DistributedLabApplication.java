package com.example.cloud.lab.distributed;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.client.discovery.EnableDiscoveryClient;

/**
 * 分布式基本功实验台：幂等、租约、最终一致、超时重试、注册发现
 *
 * <pre>
 * 端口规划：808x 是平台与业务，818x 是学习实验台。
 *   本服务 = lab-distributed : 8186，网关 8088 通过 lb://lab-distributed 转发 /distributed/**
 *
 * 为什么学习用的模块也要注册到 Nacos：
 *   1) 网关只认服务名，页面能用相对路径调接口，不用在 JS 里写死端口；
 *   2) 顺便练"服务注册与发现"这一项（JD 第 6 条）。
 *   不想起 Nacos 时加 --spring.cloud.nacos.discovery.enabled=false 即可单机调试。
 * </pre>
 */
@SpringBootApplication
@EnableDiscoveryClient
public class DistributedLabApplication {

    public static void main(String[] args) {
        SpringApplication.run(DistributedLabApplication.class, args);
    }
}
