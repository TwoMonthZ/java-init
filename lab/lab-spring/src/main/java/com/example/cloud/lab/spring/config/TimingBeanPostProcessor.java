package com.example.cloud.lab.spring.config;

import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanPostProcessor;
import org.springframework.core.Ordered;
import org.springframework.core.PriorityOrdered;
import org.springframework.stereotype.Component;

/**
 * 实验 1 的主角：一个只负责「打点」的 BeanPostProcessor。
 *
 * <p><b>本实验要证明什么</b>：{@code @PostConstruct} → {@code afterPropertiesSet} → {@code initMethod}
 * 这三个初始化回调的顺序是固定的，但更重要的是——<b>它们被 BeanPostProcessor 从两头夹住了</b>。
 * {@code postProcessBeforeInitialization} 排在所有初始化回调之前，
 * {@code postProcessAfterInitialization} 排在所有初始化回调之后。
 * 把这两条打点放进时间轴，就能一眼看出"整段初始化被 BPP 包住"。</p>
 *
 * <p><b>为什么这件事值得单独讲</b>：AOP 代理、{@code @Async}、{@code @Transactional}、
 * 参数校验（{@code @Validated}）……全都是靠 BPP 在
 * {@code postProcessAfterInitialization} 里「把原始对象换成代理对象」实现的。
 * 也就是说：<b>代理对象是在 bean 初始化完成之后才被塞回容器的</b>。
 * 一旦想明白这一点，后面「自调用为什么失效」（实验 5）就顺理成章了——
 * 方法内部写 {@code this.other()}，{@code this} 永远是最初那个原始对象，不是容器里的代理。</p>
 *
 * <p><b>为什么实现 {@code PriorityOrdered} 而不是什么都不实现</b>：BPP 是一条链，
 * 链上的<b>顺序</b>决定了 @PostConstruct 到底落在哪一步。@PostConstruct 由
 * {@code CommonAnnotationBeanPostProcessor} 触发，它虽然也是 PriorityOrdered，
 * 但 {@code getOrder()} 返回 {@code LOWEST_PRECEDENCE}。如果本类不声明优先级，
 * 它会被排到「所有 PriorityOrdered 之后」，于是时间轴会变成
 * 「BPP 第一夹 → @PostConstruct」，看起来像 BPP 没夹住 @PostConstruct。
 * 为了让时间轴呈现的是<b>调用链本身的结构</b>而不是排序巧合，这里显式拔到最高优先级。
 * 这也顺带说明一件事：<b>你写的 BPP 排在别人前面还是后面，是可以用 Ordered 控制的</b>，
 * 这类顺序敏感的逻辑（比如安全校验必须先于业务代理）就靠它保证。</p>
 *
 * <p><b>坑 1：只给一个 bean 打点</b>。容器里几百个 bean 都会过这里，全记下来时间轴会变成噪音。
 * 所以只对 {@code lifecycleRecorder} 这个"标本"打点，它由
 * {@link LifecycleProbeConfig#lifecycleRecorder()} 提供。</p>
 *
 * <p><b>坑 2：BPP 里绝对不要注入业务 bean</b>。BPP 必须在所有普通 bean 之前创建完成，
 * 一旦它依赖了某个业务 bean，那个 bean 就会被提前创建，从而绕过正常的依赖解析顺序，
 * 观测结果失真（更糟的是可能踩到 "not eligible for getting processed by all BeanPostProcessors" 警告）。
 * 所以这里不注入任何东西，直接写静态时间轴。</p>
 */
@Component
public class TimingBeanPostProcessor implements BeanPostProcessor, PriorityOrdered {

    /** 本实验的标本 bean 名。由 @Bean 方法名决定，不是类名首字母小写。 */
    private static final String TARGET = "lifecycleRecorder";

    @Override
    public int getOrder() {
        return Ordered.HIGHEST_PRECEDENCE;
    }

    @Override
    public Object postProcessBeforeInitialization(Object bean, String beanName) throws BeansException {
        if (TARGET.equals(beanName)) {
            LifecycleRecorder.timeline().add(
                    "BeanPostProcessor.postProcessBeforeInitialization",
                    "spring",
                    "Spring 框架 · BPP 第一夹",
                    "初始化回调的「前半夹」。此时 bean 已经 new 出来、依赖也注入了（populateBean 跑完），"
                            + "但 @PostConstruct / afterPropertiesSet / initMethod 一个都还没跑。"
                            + "能在这里干的事：改属性、做校验、替换成包装对象。注意此刻拿到的还是原始对象，"
                            + "AOP 还没机会动手。");
        }
        // 必须原样返回：这里返回 null 会让 Spring 认为"整个初始化被否决"，后续所有回调和 after 阶段全部跳过。
        return bean;
    }

    @Override
    public Object postProcessAfterInitialization(Object bean, String beanName) throws BeansException {
        if (TARGET.equals(beanName)) {
            LifecycleRecorder.timeline().add(
                    "BeanPostProcessor.postProcessAfterInitialization",
                    "spring",
                    "Spring 框架 · BPP 第二夹",
                    "初始化回调的「后半夹」：@PostConstruct / afterPropertiesSet / initMethod 全跑完了。"
                            + "AbstractAutoProxyCreator 就在这个位置决定「要不要生成代理」，并把返回值换成代理——"
                            + "所以 AOP 能织入的真正原因是：初始化完成后塞回容器的已经不是原始对象。"
                            + "本实验原样返回 bean，所以这里看不出差别；实验 5 就会看到 $$EnhancerBySpringCGLIB 类名。");
        }
        return bean;
    }
}
