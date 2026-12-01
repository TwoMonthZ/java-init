package com.example.cloud.lab.auth.support;

import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 声明访问该接口需要的权限码，由 {@link AuthInterceptor} 校验。
 *
 * <p>语义是 <b>any-of</b>：写了多个权限码时，命中任意一个即可放行。</p>
 *
 * <p>例：{@code @RequiresPerm("user:add")}、
 * {@code @RequiresPerm({"role:list", "role:assignPerm"})}。</p>
 *
 * <p>不加这个注解的接口（在白名单之外的）只要求"已登录"，不要求具体权限——
 * 例如 {@code /auth/me}、{@code /auth/password}，谁都能查自己、改自己。</p>
 */
@Target({ElementType.METHOD, ElementType.TYPE})
@Retention(RetentionPolicy.RUNTIME)
public @interface RequiresPerm {

    /** 需要的权限码，任一命中即可 */
    String[] value();
}
