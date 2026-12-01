package com.example.yqt.masterdata;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.client.discovery.EnableDiscoveryClient;

/**
 * 主数据接收微服务（投资系统侧接口，由主数据平台调用推送）。
 *
 * <h3>对外契约（不能改）</h3>
 * <ul>
 *   <li>{@code POST /rest/services/masterdata/org} —— 内部单位模型 NEIBUDANWEI</li>
 *   <li>{@code POST /rest/services/masterdata/employee} —— 员工模型 YUANGONG</li>
 *   <li>返回 {@code {"code":200,"msg":"接收成功","data":[{"code":"1000","isSuccess":true,"errorMsg":"操作成功"}]}}，
 *       整批全部成功 code=200，任一条失败 code=500，单条失败不影响其它条。</li>
 * </ul>
 *
 * <h3>在微服务体系里的位置</h3>
 * <pre>
 *   主数据平台 ──► integrated-gateway :8088 ──► integrated-masterdata-service :8082
 *   浏览器     ──► integrated-gateway :8088 ──► integrated-masterdata-service :8082（/api/masterdata 调试接口）
 * </pre>
 * 网关按前缀透传，不 StripPrefix，所以服务内路径与原来完全一致。
 */
@SpringBootApplication
@EnableDiscoveryClient
public class MasterDataApplication {

    public static void main(String[] args) {
        SpringApplication.run(MasterDataApplication.class, args);
    }
}
