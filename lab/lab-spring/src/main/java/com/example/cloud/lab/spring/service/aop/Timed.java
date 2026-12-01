package com.example.cloud.lab.spring.service.aop;

import java.lang.annotation.Documented;
import java.lang.annotation.ElementType;
import java.lang.annotation.Retention;
import java.lang.annotation.RetentionPolicy;
import java.lang.annotation.Target;

/**
 * 标记「这个方法需要被计时」。
 *
 * <p><b>为什么自定义一个注解，而不是直接切 {@code @Service} 里所有 public 方法</b>：
 * 切面表达式越宽，误伤越大。做成注解等价于「显式声明这里需要横切」，
 * 读代码的人一眼能看见「哪几个方法被织入了」——
 * 这比顺着 {@code execution(* com.example..*.*(..))} 去猜要可靠得多。
 * 生产里也正是这个思路：{@code @Transactional}、{@code @Cacheable}、{@code @RateLimit} 全是注解式切点。</p>
 *
 * <p><b>三个元注解逐一解释</b>：</p>
 * <ul>
 *   <li>{@code @Retention(RUNTIME)}：切面在<b>运行时</b>用反射读注解，必须是 RUNTIME；
 *       写成 CLASS 编译进字节码但反射读不到，切点永远匹配不上，且不会报错——这是最阴的坑。</li>
 *   <li>{@code @Target(METHOD)}：只允许标在方法上。<b>不要</b>加 {@code TYPE}——
 *       一旦能标在类上，就会出现「标了类却没生效」的困惑（类级注解需要另写切点逻辑）。</li>
 *   <li>{@code @Documented}：让它出现在 Javadoc 里，别人看 API 文档就知道这个方法带计时。</li>
 * </ul>
 */
@Documented
@Retention(RetentionPolicy.RUNTIME)
@Target(ElementType.METHOD)
public @interface Timed {

    /**
     * 指标的标签名，默认取方法名。
     *
     * <p>为什么给默认值：绝大多数情况方法名就够了，只在「同一个方法被不同入口调用、想分开统计」时才显式指定。
     * 给空字符串而不是方法名作为默认值，是因为注解的默认值必须是编译期常量，拿不到方法名。</p>
     */
    String value() default "";

    /**
     * 耗时超过这个阈值（毫秒）就按「慢调用」记一笔。
     *
     * <p>默认 {@code -1} 表示不判断。给具体数字而不是 0，是为了让「没配置」和「阈值 0（全都算慢）」
     * 能被区分开——0 在很多监控组件里是合法阈值，用 0 当"未设置"会丢掉这个能力。</p>
     */
    long slowMs() default -1L;
}
