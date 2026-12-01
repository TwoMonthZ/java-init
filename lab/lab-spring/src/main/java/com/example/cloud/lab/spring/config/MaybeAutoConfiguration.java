package com.example.cloud.lab.spring.config;

import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.example.cloud.lab.spring.service.DefaultGreeting;
import com.example.cloud.lab.spring.service.GreetingService;

/**
 * 实验 3 的核心：一个「starter 风格」的自动配置类。
 *
 * <p><b>它凭什么叫自动配置</b>：这个类上<b>没有</b> {@code @ComponentScan} 能扫到它的路径关系，
 * 它也不是 {@code @SpringBootApplication} 所在包下的 {@code @Component}。它能生效，
 * 唯一的原因是 {@code META-INF/spring.factories} 里登记了它：
 * <pre>
 * org.springframework.boot.autoconfigure.EnableAutoConfiguration=\
 * com.example.cloud.lab.spring.config.MaybeAutoConfiguration
 * </pre>
 * {@code @EnableAutoConfiguration} 启动时把 classpath 上<b>所有</b> jar 的 spring.factories
 * 读出来，取这个 key 下的类名列表，去重、按 {@code @AutoConfigureOrder}/{@code @AutoConfigureAfter}
 * 排好、再过一遍 {@code @Conditional*} 过滤，最后才把活下来的类注册成 bean 定义。
 * 换句话说：<b>自动配置 = "猜你要什么"的 Configuration + 条件过滤 + 一个登记文件</b>。</p>
 *
 * <p><b>为什么两个 @Bean 方法都挂 {@code @ConditionalOnMissingBean(GreetingService.class)}</b>：
 * 这是自动配置的<b>灵魂</b>。执行时机上，用户自己的 {@code @Configuration} 先于自动配置被处理
 * （{@code ConfigurationClassParser} 先处理主配置类，后处理 deferredImport 进来的自动配置），
 * 所以当自动配置跑到这里时，"用户有没有自己提供 GreetingService"这个问题的答案是确定的。
 * 用户提供了 → 条件不成立 → 自动配置<b>悄悄让位</b>，不报错、不冲突。
 * 没有它，任何 starter 都会和用户的自定义 bean 撞 {@code NoUniqueBeanDefinitionException}，
 * 或者更糟：被自动配置的默认实现静默覆盖掉，用户以为自己生效了其实没有。</p>
 *
 * <p><b>关于 Spring Boot 2.7 的登记方式</b>：2.7 起官方推荐
 * {@code META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports}
 * （一行一个类名，不再需要 key），{@code spring.factories} 的
 * {@code EnableAutoConfiguration} 键在 2.7 仍兼容、3.0 才移除。
 * 本项目统一走 spring.factories，就是为了让"读一个文本文件就能看懂自动配置"这件事成立。
 * 本模块两种方式都能用，但只登记了 spring.factories 一份——<b>两边都登记会导致类被加载两次</b>
 * （去重能兜住，但会白白多一次条件评估）。</p>
 */
@Configuration
public class MaybeAutoConfiguration {

    /**
     * 默认实现：属性没配、或配成 {@code default} 时生效。
     *
     * <p>{@code matchIfMissing = true} 是关键：yml 里<b>没写</b>这个 key 的绝大多数场景
     * 也应该走默认分支，否则用户不配置就直接启动失败，自动配置就变成了"必须配置"，
     * 与它的定位相反。</p>
     */
    @Bean
    @ConditionalOnProperty(name = "integrated.spring.greeting.mode", havingValue = "default", matchIfMissing = true)
    @ConditionalOnMissingBean(GreetingService.class)
    public GreetingService defaultGreeting() {
        return new DefaultGreeting();
    }

    /**
     * 自定义实现：只有显式把属性写成 {@code custom} 时才生效。
     *
     * <p>能这样"两选一"，靠的是 {@code @ConditionalOnProperty} 在<b>bean 定义注册阶段</b>
     * 就完成了取舍——被条件否决的方法根本不会进容器，也不会有代理、不会有初始化开销。
     * 对比"运行期 if-else 返回两个实现"，装配期做减法的好处是：容器里只有一份，
     * 注入方不用做任何选择，测试里替换也只要改一个 yml 键。</p>
     */
    @Bean
    @ConditionalOnProperty(name = "integrated.spring.greeting.mode", havingValue = "custom")
    @ConditionalOnMissingBean(GreetingService.class)
    public GreetingService customGreeting() {
        return new CustomGreeting();
    }
}
