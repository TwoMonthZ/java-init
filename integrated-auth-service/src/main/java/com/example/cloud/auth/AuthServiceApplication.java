package com.example.cloud.auth;

import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.SpringBootApplication;
import org.springframework.cloud.client.discovery.EnableDiscoveryClient;

/**
 * 权限服务（8084）。
 *
 * <pre>
 *   浏览器 / 调用方
 *        │  Authorization: Bearer &lt;token&gt;
 *        ▼
 *   integrated-gateway (8088)  ──/auth/**──▶  integrated-auth-service (8084)
 *                                                   │
 *                      ┌────────────────────────────┼───────────────────────────┐
 *                      ▼                            ▼                           ▼
 *              MySQL integrated_cloud        Redis（会话 / token）      Caffeine（L1）
 *              6 张 RBAC 表                   token → 会话 JSON          用户权限包
 * </pre>
 *
 * <p>本服务负责：登录认证、会话（token）管理、用户 / 单位 / 角色 / 权限的维护，
 * 以及「数据权限」的解析（ALL / ORG_TREE / ORG / SELF 四档）。</p>
 *
 * <p>设计上刻意<b>不引 spring-boot-starter-security</b>：本服务是纯 JSON API，
 * 不需要表单登录、CSRF、会话 Cookie 那一套；只要一个 BCrypt 校验器 +
 * 自己写的一个拦截器，职责边界清楚得多。理由写在 pom.xml 的注释里。</p>
 */
@SpringBootApplication
@EnableDiscoveryClient
public class AuthServiceApplication {

    public static void main(String[] args) {
        SpringApplication.run(AuthServiceApplication.class, args);
    }
}
