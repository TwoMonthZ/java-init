package com.example.cloud.lab.spring.service;

/**
 * 实验 3 的默认实现：由 {@code MaybeAutoConfiguration} 在「没人提供 GreetingService」时补上。
 *
 * <p><b>为什么它不在 {@code config} 包里加 {@code @Component}</b>：加了 {@code @Component}
 * 它就成了"用户自己的 bean"，此时自动配置里的 {@code @ConditionalOnMissingBean} 会主动让位，
 * 整条自动配置链路都不会被执行——那这个实验就永远只能看到默认实现，
 * 无法演示"用户覆盖自动配置"这一半。让它<b>只能被自动配置创建</b>，
 * 才能把 {@code @ConditionalOnMissingBean} 的两个分支都演示到。</p>
 */
public class DefaultGreeting implements GreetingService {

    @Override
    public String mode() {
        return "default";
    }

    @Override
    public String origin() {
        return "自动配置（MaybeAutoConfiguration#defaultGreeting）";
    }

    @Override
    public String greet(String who) {
        return "你好，" + (who == null || who.isEmpty() ? "同学" : who) + "（默认问候语）";
    }
}
