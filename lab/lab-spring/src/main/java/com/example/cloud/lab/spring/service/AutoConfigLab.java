package com.example.cloud.lab.spring.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationContext;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Service;

/**
 * 实验 3 的观测端：把「自动配置到底做了什么」变成页面上看得见的数字。
 *
 * <p><b>本实验证明什么</b>：{@code @SpringBootApplication} 里的
 * {@code @EnableAutoConfiguration} 不是魔法，它只是
 * 「读 classpath 上所有 jar 的 {@code META-INF/spring.factories} → 取出 EnableAutoConfiguration 键的类名
 * → 去重 → 按 {@code @AutoConfigureOrder}/{@code @AutoConfigureBefore/After} 排序
 * → 逐个过 {@code @Conditional*} → 活下来的注册成 bean 定义」。
 * 本实验把这个过程的两端都暴露出来：<b>输入</b>是 spring.factories 的条目数，
 * <b>输出</b>是容器里最终有多少个 bean、当前生效的是哪个实现。</p>
 *
 * <p><b>为什么「本模块自己注册的那条」要单独标出来</b>：从几百个自动配置里找出自己写的那一条，
 * 是第一次写 starter 时最实在的成就感来源——它证明你写的类<b>真的</b>被 Boot 当成自动配置加载了，
 * 而不是靠 {@code @ComponentScan} 碰巧扫到。如果它没出现在列表里，问题一定在 spring.factories
 * 的路径或键名上（{@code META-INF/spring.factories}，注意是 META-INF 不是 META-INF/spring）。</p>
 */
@Service
public class AutoConfigLab {

    /** 本模块在 spring.factories 里登记的那一条。硬编码在代码里是刻意的：它是"期望值"，用来和实际加载结果比对。 */
    private static final String SELF_CONFIG = "com.example.cloud.lab.spring.config.MaybeAutoConfiguration";

    private final ApplicationContext applicationContext;
    private final Environment environment;
    private final GreetingService greetingService;

    /** 读 yml 的键，用于展示"当前属性和生效实现是否一致"。必须用 @Value 读，System.getProperty 读不到 yml。 */
    private final String greetingMode;

    public AutoConfigLab(ApplicationContext applicationContext,
                         Environment environment,
                         GreetingService greetingService,
                         @Value("${integrated.spring.greeting.mode:default}") String greetingMode) {
        this.applicationContext = applicationContext;
        this.environment = environment;
        this.greetingService = greetingService;
        this.greetingMode = greetingMode;
    }

    /**
     * 返回自动配置观测结果。
     *
     * <p>注意这里没有真的去反射调 {@code AutoConfigurationImportSelector}：
     * 那需要 {@code ImportMetadata} 和一堆 Boot 内部类，版本一变就崩。
     * 教学代码里，<b>可读性和稳定性比"用上内部 API"重要</b>——
     * 用 {@code getBeanDefinitionNames()} 加 {@code getBeanNamesForType} 已经能说明全部问题。</p>
     */
    public Map<String, Object> run() {
        Map<String, Object> data = new LinkedHashMap<String, Object>();

        // 1) 当前生效的实现：谁的 mode()、谁提供的、问候语长什么样
        Map<String, Object> effective = new LinkedHashMap<String, Object>();
        effective.put("impl", greetingService.getClass().getName());
        effective.put("mode", greetingService.mode());
        effective.put("origin", greetingService.origin());
        effective.put("greetSample", greetingService.greet("Spring"));
        effective.put("propertyValue", greetingMode);
        effective.put("propertyKey", "integrated.spring.greeting.mode");
        effective.put("consistent", greetingMode.equals(greetingService.mode()));
        data.put("effective", effective);

        // 2) 容器里 GreetingService 类型有几个 bean：@ConditionalOnMissingBean 生效的直观证据
        String[] names = applicationContext.getBeanNamesForType(GreetingService.class);
        List<String> beanNames = new ArrayList<String>();
        for (String name : names) {
            beanNames.add(name);
        }
        data.put("greetingBeans", beanNames);
        data.put("greetingBeanCount", beanNames.size());

        // 3) 自动配置条目：从 META-INF/spring.factories 真实读一遍（classpath 上所有 jar 都会贡献）
        List<String> autoConfigs = AutoConfigReader.readEnableAutoConfiguration();
        data.put("autoConfigEntries", autoConfigs);
        data.put("autoConfigCount", autoConfigs.size());
        data.put("selfRegistered", autoConfigs.contains(SELF_CONFIG));
        data.put("selfConfig", SELF_CONFIG);

        // 4) 容器规模，用来对比"自动配置条目"和"最终 bean 数"不是一个量级
        data.put("beanDefinitionCount", applicationContext.getBeanDefinitionCount());
        data.put("beanNamesSample", beanNamesSample(12));

        // 5) 条件注解家族 + 为什么 @ConditionalOnMissingBean 是灵魂（文字部分由后端给，前端不做判断）
        data.put("conditions", conditions());
        data.put("missingBeanIsSoul", missingBeanIsSoul());
        data.put("enableAutoConfigSteps", enableAutoConfigSteps());
        data.put("switchHint", "把 application.yml 里 integrated.spring.greeting.mode 改成 custom 重启，"
                + "本页会显示 mode=custom、origin=自动配置（customGreeting），bean 定义数量不变。");
        return data;
    }

    /** 只取前 N 个 bean 名：全量有几百个，页面根本展示不下，也浪费带宽。 */
    private List<String> beanNamesSample(int limit) {
        String[] all = applicationContext.getBeanDefinitionNames();
        List<String> sample = new ArrayList<String>();
        for (int i = 0; i < all.length && i < limit; i++) {
            sample.add(all[i]);
        }
        return sample;
    }

    /** {@code @Conditional*} 家族：每一个都回答"什么时候用它"，而不是抄一遍 Javadoc。 */
    private List<Map<String, Object>> conditions() {
        List<Map<String, Object>> list = new ArrayList<Map<String, Object>>();
        list.add(cond("@ConditionalOnClass", "classpath 上有某个类才生效",
                "用来做「可选依赖」：比如 Redis 相关自动配置只在 classpath 有 Redis 客户端时才装配。"));
        list.add(cond("@ConditionalOnMissingClass", "classpath 上没有某个类才生效", "用于「不要和别的实现撞车」。"));
        list.add(cond("@ConditionalOnBean", "容器里已有某类型的 bean 才生效",
                "用于「我依赖别人的成果」，比如某个自动配置要求先有 DataSource。注意顺序敏感，要用 @AutoConfigureAfter 保证评估时机。"));
        list.add(cond("@ConditionalOnMissingBean", "容器里没有某类型的 bean 才生效",
                "<b>自动配置的灵魂</b>：它让用户的自定义 bean 能覆盖默认实现，而不需要报错或写开关。"));
        list.add(cond("@ConditionalOnProperty", "配置项等于某个值（或存在/缺失）才生效",
                "特性开关。本模块用它切换 default / custom 两种问候实现。"));
        list.add(cond("@ConditionalOnWebApplication / OnNotWebApplication", "按应用类型过滤",
                "同一个 starter 既要服务 Web 也要服务批处理时用。"));
        list.add(cond("@ConditionalOnExpression", "SpEL 表达式为真才生效", "兜底手段，可读性差，能用专用注解就别用它。"));
        list.add(cond("@ConditionalOnSingleCandidate", "某类型恰好只有一个候选（或有 @Primary）才生效",
                "避免「我以为只有一个，结果注入了别的东西」。"));
        return list;
    }

    private Map<String, Object> cond(String name, String when, String why) {
        Map<String, Object> map = new LinkedHashMap<String, Object>();
        map.put("name", name);
        map.put("when", when);
        map.put("why", why);
        return map;
    }

    /**
     * 为什么 {@code @ConditionalOnMissingBean} 是自动配置的灵魂。
     *
     * <p>关键在于<b>执行时机</b>：{@code ConfigurationClassParser} 先处理用户自己的配置类，
     * 最后才处理 deferredImport 进来的自动配置。所以自动配置评估条件时，
     * 「用户有没有提供」这个问题已经有确定答案。这不是巧合，是 Boot 刻意设计的顺序，
     * 也是自定义 starter 必须遵守的契约：<b>永远不要在你的自动配置里假设"没有别人提供"</b>。</p>
     */
    private Map<String, Object> missingBeanIsSoul() {
        Map<String, Object> info = new LinkedHashMap<String, Object>();
        info.put("title", "@ConditionalOnMissingBean：让「覆盖默认实现」不需要任何开关");
        info.put("mechanism", "Boot 的处理顺序是：用户配置类 → 自动配置类（deferred import 最后处理）。"
                + "所以自动配置里的 @ConditionalOnMissingBean 评估时，用户 bean 定义已经注册完了，判断是准确的。");
        info.put("withoutIt", "没有它，任何一个 starter 都会和用户的同名/同类型 bean 撞车："
                + "要么抛 NoUniqueBeanDefinitionException（两个都注册了），"
                + "要么自动配置先注册、用户后注册导致定义被覆盖，行为变得依赖加载顺序、难以排查。");
        info.put("futureProof", "它还让 starter 能「向后兼容地长出新能力」：新版本加一个默认实现，"
                + "老用户已经自己定义过同类型 bean，升级时自动让位，不会突然多出一个候选。");
        info.put("pitfall", "坑：@ConditionalOnMissingBean 只能判断「同类型」，判断不了「同名不同类」；"
                + "而且它对 @Bean 方法所在类的加载顺序敏感——如果你在自己的 @Configuration 里用 @Bean 覆盖，"
                + "要确保该配置类被先处理（不要放到自动配置里）。");
        return info;
    }

    /** @EnableAutoConfiguration 的四个动作，页面上做成步骤条。 */
    private List<Map<String, Object>> enableAutoConfigSteps() {
        List<Map<String, Object>> steps = new ArrayList<Map<String, Object>>();
        steps.add(step("1", "读清单",
                "AutoConfigurationImportSelector 通过 SpringFactoriesLoader 读所有 jar 的 "
                        + "META-INF/spring.factories，取 org.springframework.boot.autoconfigure.EnableAutoConfiguration 键。"));
        steps.add(step("2", "去重与排除",
                "合并成一个去重列表，再剔除 @SpringBootApplication(exclude=...) 和 spring.autoconfigure.exclude 指定的类。"));
        steps.add(step("3", "排序",
                "按 @AutoConfigureOrder、@AutoConfigureBefore、@AutoConfigureAfter 排出拓扑序——"
                        + "因为自动配置之间可能互相依赖（DataSource 必须先于 JdbcTemplate）。"));
        steps.add(step("4", "条件过滤 + 注册",
                "逐个评估 @Conditional*，活下来的类被当成普通 @Configuration 处理，其 @Bean 方法注册成 bean 定义。"
                        + "被过滤掉的不报错，这就是「自动配置总是能启动」的原因。"));
        return steps;
    }

    private Map<String, Object> step(String no, String action, String detail) {
        Map<String, Object> map = new LinkedHashMap<String, Object>();
        map.put("no", no);
        map.put("action", action);
        map.put("detail", detail);
        return map;
    }

    /** 暴露环境对象给 /spring/state 用（只读几个关键值，不把整个 Environment 序列化出去）。 */
    public String activeProfiles() {
        String[] profiles = environment.getActiveProfiles();
        if (profiles.length == 0) {
            return "default";
        }
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < profiles.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(profiles[i]);
        }
        return sb.toString();
    }
}
