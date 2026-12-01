package com.example.cloud.lab.spring.config;

import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.EnableAspectJAutoProxy;

/**
 * 实验 5 的 AOP 开关。
 *
 * <p><b>为什么这里要显式写 {@code @EnableAspectJAutoProxy}，而 Spring Boot 不是已经自动开了吗</b>：
 * 是的，{@code AopAutoConfiguration} 在 classpath 有 {@code @Aspect} 时会自动加这个注解。
 * 但本实验的论点是「代理方式是可选的」，如果靠自动配置，学生永远看不到这个开关长什么样。
 * 显式写出来有三个好处：①页面上能展示 {@code proxyTargetClass} 的当前值；
 * ②想切成 JDK 代理时只改这一处；③注释可以就贴在开关旁边，而不是藏在 yml 里。</p>
 *
 * <p><b>{@code proxyTargetClass = true} 到底改变了什么</b>：</p>
 * <ul>
 *   <li>{@code false}（Spring 的历史默认）：<b>有接口就用 JDK 动态代理</b>（只能代理接口方法），
 *       没接口才退回 CGLIB。生成的类是 {@code com.sun.proxy.$Proxy12}，
 *       注入时只能按接口类型注入——按实现类注入会失败（{@code NoSuchBeanDefinitionException}），
 *       因为容器里压根没有那个实现类的实例。</li>
 *   <li>{@code true}（<b>Spring Boot 2.x 的默认</b>，由 {@code spring.aop.proxy-target-class=true} 控制）：
 *       一律 CGLIB，生成 {@code Xxx$$EnhancerBySpringCGLIB$$hash} 子类。
 *       好处是按实现类注入也能用、不要求接口；代价是<b>final 类/final 方法/private 方法都代理不了</b>
 *       （子类无法覆写）。</li>
 * </ul>
 *
 * <p><b>两处配置的关系</b>：yml 里的 {@code spring.aop.proxy-target-class} 是 Boot 的<b>默认值来源</b>；
 * 一旦本注解显式写了 {@code proxyTargetClass}，注解优先（因为 Boot 的自动配置带
 * {@code @ConditionalOnProperty} 并且用了 {@code @ConditionalOnMissingBean} 的语义）。
 * 这本身就是「自动配置让位给用户配置」的活例子，和实验 3 的
 * {@code @ConditionalOnMissingBean} 是同一套哲学。</p>
 */
@Configuration
@EnableAspectJAutoProxy(proxyTargetClass = true, exposeProxy = false)
public class AopConfig {

    /**
     * 关于 {@code exposeProxy}：设成 {@code true} 会把代理对象塞进
     * {@code AopContext} 的 ThreadLocal，从而允许在自调用处写
     * {@code ((BusinessService) AopContext.currentProxy()).settle(...)}。
     *
     * <p>本工程设成 {@code false}，原因是：<b>能不用 ThreadLocal 就不用</b>——
     * 它会带来"异步/线程池里取不到代理"的新坑，而且让业务代码依赖 Spring API。
     * 实验 5 要演示的是"自调用会失效"，而不是"教你用一个更绕的方式绕开它"。
     * 正确解法是把方法挪到另一个 bean，这在任何框架下都成立。</p>
     */
    public static final boolean EXPOSE_PROXY = false;

    /** 页面 /spring/state 要展示的当前代理策略，从这一个地方读，避免两处不一致。 */
    public static final boolean PROXY_TARGET_CLASS = true;

    public static boolean isProxyTargetClass() {
        return PROXY_TARGET_CLASS;
    }
}
