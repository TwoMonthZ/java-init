package com.example.cloud.lab.auth.config;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;

/**
 * 权限服务的基础 Bean。
 *
 * <p>只有两样东西：密码编码器 + 配置绑定。刻意没有别的东西——
 * 权限校验写在自己那个 {@code AuthInterceptor} 里，不交给 Spring Security
 * 的过滤器链，这样可以一眼看完"谁能进来、谁不能"。理由见 pom.xml。</p>
 */
@Configuration(proxyBeanMethods = false)
@EnableConfigurationProperties(AuthProperties.class)
public class AuthConfig {

    /**
     * BCrypt 编码器。
     *
     * <p>数据库里存的是 {@code $2a$10$...} 形式的 60 字符密文，
     * 种子数据的密文是离线用同一个编码器生成的（可从 {@code admin / Admin@2026} 登录验证）。</p>
     */
    @Bean
    public PasswordEncoder passwordEncoder() {
        return new BCryptPasswordEncoder();
    }
}
