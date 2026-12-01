package com.example.cloud.lab.spring.service;

/**
 * 实验 3 的被装配目标：一个「可被自动配置提供、也可被用户覆盖」的小接口。
 *
 * <p><b>为什么专门造一个这么小的接口</b>：自动配置的精髓不在于"提供一个复杂服务"，
 * 而在于<b>「我提供一个默认的，你能换掉」</b>。所以要验证 @ConditionalOnMissingBean，
 * 就需要一个实现足够简单、一眼能看出"现在生效的到底是哪一个"的契约。
 * {@link #mode()} 返回实现标识，页面直接展示它。</p>
 */
public interface GreetingService {

    /** 实现标识：{@code default} / {@code custom}，页面用它判断当前生效的是哪个实现类。 */
    String mode();

    /** 这个 bean 是谁提供的：{@code 自动配置} / {@code 手工配置}，用来证明 @ConditionalOnMissingBean 生效了。 */
    String origin();

    /** 真正的业务能力，故意做得很小，避免遮掩"谁提供了 bean"这个真正的观察点。 */
    String greet(String who);
}
