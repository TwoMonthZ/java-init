package com.example.cloud.lab.auth.config;

import com.example.cloud.lab.auth.support.AuthInterceptor;
import org.springframework.context.annotation.Configuration;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;

/**
 * 把认证 / 鉴权拦截器挂进 MVC。
 *
 * <p>拦截范围是整个 {@code /auth/**}，但真正决定"放不放行"的是
 * {@link AuthInterceptor} 里的白名单 + {@code @RequiresPerm} 注解。</p>
 */
@Configuration
public class WebConfig implements WebMvcConfigurer {

    private final AuthInterceptor authInterceptor;

    public WebConfig(AuthInterceptor authInterceptor) {
        this.authInterceptor = authInterceptor;
    }

    @Override
    public void addInterceptors(InterceptorRegistry registry) {
        registry.addInterceptor(authInterceptor)
                .addPathPatterns("/auth/**")
                .order(0);
    }
}
