package com.example.cloud.lab.spring.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

import com.example.cloud.lab.spring.config.LifecycleProbeConfig;
import com.example.cloud.lab.spring.config.LifecycleRecorder;

/**
 * 实验 1：把「一个 bean 从 new 到就绪」的全过程按真实发生顺序摊开。
 *
 * <p><b>本实验证明什么</b>：Spring 的生命周期不是"一堆回调差不多同时发生"，而是一条<b>严格有序的单链</b>。
 * 页面上的时间轴不是写死的常量，而是启动时真实被回调的方法按调用顺序记录的——
 * 换个 Spring 版本、或者你加了自己的 BeanPostProcessor，顺序就会真的变。</p>
 *
 * <p>三个必须记住的结论：</p>
 * <ol>
 *   <li><b>三个初始化回调的顺序固定</b>：{@code @PostConstruct} → {@code InitializingBean.afterPropertiesSet}
 *       → 自定义 {@code initMethod}。它们都在 {@code invokeInitMethods} 里串行执行，没有并发、没有随机。</li>
 *   <li><b>BPP 的两次调用把整段初始化夹住了</b>：{@code postProcessBeforeInitialization} 在最前，
 *       {@code postProcessAfterInitialization} 在最后。这就是 AOP 能在"bean 就绪之后"把它替换成代理对象的原因。</li>
 *   <li><b>{@code SmartInitializingSingleton} 在"所有单例创建完之后"</b>，是"依赖已全部就绪"类初始化
 *       （预热缓存、加载本地索引）的正确位置；比它更晚的是 {@code ContextRefreshedEvent} 和 runner。</li>
 * </ol>
 *
 * <p><b>为什么不实现 ApplicationContextAware 而是构造器注入</b>：本类要做的是"读取记录"，
 * 记录本身是静态的，不需要容器引用。少一个 Aware 就少一处隐式依赖。
 * 这也顺带说明：{@code Aware} 接口不是"高级特性"，大多数时候构造器注入是更好的选择。</p>
 */
@Service
public class LifecycleLab {

    /** 标本 bean。名字是 {@code lifecycleRecorder}，由 LifecycleProbeConfig 的 @Bean 方法名决定。 */
    private final LifecycleProbeConfig.Probe probe;

    public LifecycleLab(LifecycleProbeConfig.Probe probe) {
        this.probe = probe;
    }

    /**
     * 生成时间轴。
     *
     * <p>注意第一行的 {@code freezeIfAbsent()}：时间轴只在启动那一刻会被写满，
     * 一旦被 reset 清掉就再也长不回来（这些回调一辈子只发生一次）。所以第一次读的时候顺手冻一份基线，
     * reset 时从基线恢复，页面才不会变成空白。</p>
     */
    public Map<String, Object> run() {
        LifecycleRecorder.Timeline timeline = LifecycleRecorder.timeline();
        timeline.freezeIfAbsent();

        List<Map<String, Object>> steps = new ArrayList<Map<String, Object>>();
        int bppBefore = -1;
        int bppAfter = -1;
        int postConstruct = -1;
        int afterProperties = -1;
        int initMethod = -1;
        int smartSingleton = -1;

        for (LifecycleRecorder.Step step : timeline.snapshot()) {
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("order", step.order);
            item.put("phase", step.phase);
            item.put("source", step.source);
            // owner 决定页面上节点的颜色：spring = 框架调的，code = 你的代码被回调
            item.put("owner", step.owner);
            item.put("note", step.note);
            steps.add(item);

            // 顺便把关键节点下标找出来，下面要做"夹层区间"的可视化
            String phase = step.phase;
            if (phase.startsWith("BeanPostProcessor.postProcessBefore")) {
                bppBefore = step.order;
            } else if (phase.startsWith("BeanPostProcessor.postProcessAfter")) {
                bppAfter = step.order;
            } else if (phase.startsWith("@PostConstruct")) {
                postConstruct = step.order;
            } else if (phase.startsWith("InitializingBean")) {
                afterProperties = step.order;
            } else if (phase.startsWith("自定义 initMethod")) {
                initMethod = step.order;
            } else if (phase.startsWith("SmartInitializing")) {
                smartSingleton = step.order;
            }
        }

        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("total", steps.size());
        data.put("steps", steps);
        data.put("legend", legend());
        data.put("fixedOrder", fixedOrder());
        data.put("bracket", bracket(bppBefore, bppAfter, postConstruct, afterProperties, initMethod, smartSingleton));
        data.put("conclusions", conclusions(smartSingleton));
        data.put("probe", probeSnapshot());
        return data;
    }

    /** 图例：页面用它给节点上色，颜色语义写在后端，前端不要自己猜。 */
    private List<Map<String, Object>> legend() {
        List<Map<String, Object>> legend = new ArrayList<Map<String, Object>>();
        legend.add(entry("spring", "Spring 框架调的", "蓝色节点：容器在自己的源码里主动回调/注入，你没有控制权，只能选择实现哪个接口。"));
        legend.add(entry("code", "你的代码被回调", "琥珀色节点：框架按约定的名字调用你的方法，这才是你真正能写业务逻辑的地方。"));
        return legend;
    }

    /** 三个初始化回调的固定顺序：页面上单独用一条"顺序条"展示，比混在时间轴里更醒目。 */
    private List<Map<String, Object>> fixedOrder() {
        List<Map<String, Object>> list = new ArrayList<Map<String, Object>>();
        list.add(entry("@PostConstruct", "JSR-250 注解", "推荐。标准注解、不绑死 Spring，单元测试里也能手动调。"));
        list.add(entry("InitializingBean.afterPropertiesSet", "Spring 接口", "强耦合容器。适合框架级组件：此时能确认容器真的把属性都注入了。"));
        list.add(entry("自定义 initMethod", "声明式", "@Bean(initMethod) / XML init-method。唯一能给第三方类指定初始化方法的办法。"));
        return list;
    }

    /**
     * 「夹层」分析：BPP 两次调用之间的区间里到底发生了什么。
     *
     * <p>把这些下标算出来交给页面，前端就不需要写死任何数字——顺序变了页面自动跟着变，
     * 这也是"演示型页面"和"文档截图"的根本区别。</p>
     */
    private Map<String, Object> bracket(int bppBefore, int bppAfter, int postConstruct,
                                        int afterProperties, int initMethod, int smartSingleton) {
        Map<String, Object> bracket = new LinkedHashMap<String, Object>();
        bracket.put("before", bppBefore);
        bracket.put("after", bppAfter);
        bracket.put("postConstruct", postConstruct);
        bracket.put("afterPropertiesSet", afterProperties);
        bracket.put("initMethod", initMethod);
        bracket.put("smartInitializingSingleton", smartSingleton);
        bracket.put("wrapped", bppBefore > 0 && bppAfter > bppBefore);
        bracket.put("next", smartSingleton);
        bracket.put("text", bppBefore > 0 && bppAfter > bppBefore
                ? "第 " + bppBefore + " 步到第 " + bppAfter + " 步之间的所有初始化回调，都被 BPP 从两头夹住。"
                + "这中间发生的事：@PostConstruct（由 CommonAnnotationBeanPostProcessor 触发）、"
                + "afterPropertiesSet、initMethod。夹完之后容器才拿到最终对象——AOP 就是利用这个「之后」做替换的。"
                : "没有观测到 BPP 夹层，请检查 TimingBeanPostProcessor 是否被扫描到。");
        return bracket;
    }

    /** 三条结论。每条的 note 都回答「所以你在写业务代码时该怎么用」。 */
    private List<Map<String, Object>> conclusions(int smartSingleton) {
        List<Map<String, Object>> list = new ArrayList<Map<String, Object>>();

        Map<String, Object> c1 = new LinkedHashMap<String, Object>();
        c1.put("title", "初始化回调的顺序是固定的：@PostConstruct → afterPropertiesSet → initMethod");
        c1.put("text", "@PostConstruct 不是 JVM 的特殊待遇，它由 CommonAnnotationBeanPostProcessor 这个 BPP 触发；"
                + "afterPropertiesSet 由 invokeInitMethods 直接调用；initMethod 是反射调用。三者串行，"
                + "同时存在时按上面的顺序全部执行，不会互相覆盖。写代码时选一个就够，"
                + "同时用两个只会让后来的人搞不清初始化到底在哪。");
        list.add(c1);

        Map<String, Object> c2 = new LinkedHashMap<String, Object>();
        c2.put("title", "BPP 两次调用包住整段初始化 —— 这是 AOP 能织入的唯一原因");
        c2.put("text", "postProcessBeforeInitialization 在所有初始化回调之前，postProcessAfterInitialization 在之后。"
                + "AbstractAutoProxyCreator 就在「之后」那一次里返回代理对象，于是容器里留存的不再是原始实例。"
                + "推论：① @PostConstruct 里拿到的是原始 this，不是代理；② 在 @PostConstruct 里调用自己被 @Transactional 注解的方法，"
                + "代理还没生成，事务必然不生效；③ 你在 BPP 里再包一层，就得到了「比 AOP 更外层」的切面——"
                + "这正是 @Validated、@Async 的实现套路。");
        list.add(c2);

        Map<String, Object> c3 = new LinkedHashMap<String, Object>();
        c3.put("title", "SmartInitializingSingleton 在所有单例就绪之后（本次观测在第 " + smartSingleton + " 步）");
        c3.put("text", "它比 @PostConstruct 晚得多：后者执行时别的 bean 可能还没创建，你在里面 getBean 谁，"
                + "就等于替容器决定创建顺序，很容易踩循环依赖。afterSingletonsInstantiated 则保证「非懒加载单例都创建完了」，"
                + "适合预热缓存、建立本地索引、校验配置之间的一致性。再往后才是 ContextRefreshedEvent 与 runner。");
        list.add(c3);
        return list;
    }

    /** 证明三个 Aware 真的把东西递进来了（而不是我们嘴上说说）。 */
    private Map<String, Object> probeSnapshot() {
        Map<String, Object> probeInfo = new LinkedHashMap<String, Object>();
        probeInfo.put("beanName", probe.getBeanNameSnapshot());
        probeInfo.put("hasBeanFactory", probe.hasBeanFactory());
        probeInfo.put("hasApplicationContext", probe.hasApplicationContext());
        probeInfo.put("applicationContextType", probe.getApplicationContextType());
        return probeInfo;
    }

    private Map<String, Object> entry(String name, String desc, String note) {
        Map<String, Object> map = new LinkedHashMap<String, Object>();
        map.put("name", name);
        map.put("desc", desc);
        map.put("note", note);
        return map;
    }
}
