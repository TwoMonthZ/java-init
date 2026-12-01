package com.example.cloud.lab.spring.config;

import com.example.cloud.lab.spring.service.GreetingService;

/**
 * 实验 3 的"自定义实现"：只有 {@code integrated.spring.greeting.mode=custom} 时才会出现。
 *
 * <p><b>它和 DefaultGreeting 的区别只在 switch 条件</b>：一个由
 * {@code @ConditionalOnProperty(havingValue = "default", matchIfMissing = true)} 守门，
 * 一个由 {@code havingValue = "custom"} 守门。两者互斥，所以容器里永远只有一个
 * GreetingService，注入方不需要 @Qualifier、也不会撞 NoUniqueBeanDefinitionException。
 * 这正是 {@code @Conditional} 家族的用法本质：<b>用条件在"装配期"做减法</b>，
 * 而不是在运行期用 if-else 做选择。前者少一个分支判断，后者每次调用都要判断。</p>
 */
public class CustomGreeting implements GreetingService {

    @Override
    public String mode() {
        return "custom";
    }

    @Override
    public String origin() {
        return "自动配置（MaybeAutoConfiguration#customGreeting，由 integrated.spring.greeting.mode=custom 激活）";
    }

    @Override
    public String greet(String who) {
        return "嗨，" + (who == null || who.isEmpty() ? "同学" : who) + "（custom 模式问候语）";
    }
}
