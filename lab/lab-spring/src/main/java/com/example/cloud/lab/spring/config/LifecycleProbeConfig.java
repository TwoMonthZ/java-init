package com.example.cloud.lab.spring.config;

import java.util.List;

import javax.annotation.PostConstruct;
import javax.annotation.PreDestroy;

import org.springframework.beans.BeansException;
import org.springframework.beans.factory.BeanFactory;
import org.springframework.beans.factory.BeanFactoryAware;
import org.springframework.beans.factory.BeanNameAware;
import org.springframework.beans.factory.InitializingBean;
import org.springframework.beans.factory.SmartInitializingSingleton;
import org.springframework.boot.ApplicationArguments;
import org.springframework.boot.ApplicationRunner;
import org.springframework.boot.CommandLineRunner;
import org.springframework.context.ApplicationContext;
import org.springframework.context.ApplicationContextAware;
import org.springframework.context.ApplicationListener;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.event.ContextRefreshedEvent;

/**
 * 实验 1 的标本：一个把「bean 一生中能被回调的钩子」全部实现一遍的 bean。
 *
 * <p><b>为什么用 {@code @Bean(initMethod = "customInit")} 而不是 {@code @Component}</b>：
 * {@code @Component} 上没法写 initMethod（注解没有这个属性），只能用 {@code @PostConstruct}。
 * 想亲眼看到 {@code initMethod} 排在 {@code afterPropertiesSet} 后面，就必须走
 * {@code @Bean} 声明这条路。这正是「声明式注册」和「注解式注册」的差别：
 * <b>两条登记渠道，汇入同一个执行点</b>（{@code AbstractAutowireCapableBeanFactory#invokeInitMethods}）。</p>
 *
 * <p><b>为什么这个类是 public 而 Recorder 是纯静态工具</b>：时间轴必须能被 Controller 读到，
 * 所以记录本做成静态的；但「谁被回调了」这件事必须落在一个真实存在的 bean 上，
 * 否则没有任何回调可看。标本 bean 的 bean 名是 {@code lifecycleRecorder}
 * （由 @Bean 方法名决定，不是类名），{@link TimingBeanPostProcessor} 就是按这个名字筛选的。</p>
 *
 * <p><b>它同时是 ApplicationRunner 和 CommandLineRunner</b>：Boot 启动收尾时会把两类 runner
 * 都收集起来挨个调用，所以时间轴末尾会连着出现两条。这不是 bug，是 Boot 的收集逻辑
 * （先 ApplicationRunner 后 CommandLineRunner，各自按 @Order 排序）。</p>
 */
@Configuration
public class LifecycleProbeConfig {

    /**
     * 声明标本 bean。
     *
     * <p>{@code initMethod = "customInit"}：容器会在 {@code afterPropertiesSet} 之后
     * 反射调用这个方法。反射调用意味着它<b>不需要是 public</b>（但也不能是 private，
     * 见 {@code invokeCustomInitMethod} 里 {@code ClassUtils.getMethod} 的取法），
     * 为了能用 {@code this.} 直调，这里写成 public 省心。</p>
     */
    @Bean(initMethod = "customInit")
    public Probe lifecycleRecorder() {
        return new Probe();
    }

    /**
     * 标本本体。所有回调都只做一件事：往时间轴上写一行。
     *
     * <p>写成静态内部类而不是独立文件，是因为它只在实验 1 有意义，
     * 拆出去会让别人误以为这是个可复用的组件。</p>
     */
    public static class Probe implements BeanNameAware, BeanFactoryAware, ApplicationContextAware,
            InitializingBean, SmartInitializingSingleton, ApplicationListener<ContextRefreshedEvent>,
            ApplicationRunner, CommandLineRunner {

        /* ---------- 注意：下面这些字段只是为了让编译器闭嘴、顺便证明「Aware 真的塞进来了」 ---------- */

        private String beanName;
        private BeanFactory beanFactory;
        private ApplicationContext applicationContext;

        /**
         * 构造器是第一站。
         *
         * <p>此刻 bean 还是个「裸对象」：没有依赖、没有名字、没有容器引用。
         * 构造器里绝对不能依赖「Spring 已经准备好什么」——这也是构造器注入被推荐的原因：
         * 编译器强迫你在构造器里就声明清楚需要什么，而不是在方法里靠字段存在性赌运气。</p>
         */
        public Probe() {
            LifecycleRecorder.timeline().add(
                    "构造器 new Probe()",
                    "code",
                    "你的代码 · 构造器",
                    "一切从这里开始。此刻 bean 是裸对象：依赖没注入、beanName 没设置、容器引用是 null。"
                            + "构造器里只能做「纯内存、只依赖入参」的初始化，任何 @Autowired 字段都还是 null。");
        }

        /* ================== 三个 Aware：容器把自己的内部对象递给你 ================== */

        @Override
        public void setBeanName(String name) {
            this.beanName = name;
            LifecycleRecorder.timeline().add(
                    "BeanNameAware.setBeanName",
                    "spring",
                    "Spring 框架 · invokeAwareMethods",
                    "拿到自己在容器里的 bean 名（这里是 " + name + "）。"
                            + "注意它来自 @Bean 的方法名或 @Component 的类名首字母小写——"
                            + "这就是 @Autowired 按字段名兜底时比对的「名字」从哪来。"
                            + "顺序上它是所有 Aware 里最早的：Aware 回调在 invokeAwareMethods 里跑，"
                            + "比任何 BeanPostProcessor 都早。");
        }

        @Override
        public void setBeanFactory(BeanFactory beanFactory) throws BeansException {
            this.beanFactory = beanFactory;
            LifecycleRecorder.timeline().add(
                    "BeanFactoryAware.setBeanFactory",
                    "spring",
                    "Spring 框架 · invokeAwareMethods",
                    "拿到 BeanFactory：可以 getBean 任意其它 bean，也能查 bean 定义。"
                            + "坑：在这里 getBean 会触发别的 bean 提前初始化，"
                            + "如果那个 bean 又反向依赖你，就是一个诡异的循环依赖甚至死锁。"
                            + "所以 Aware 只适合「登记一下、存起来」，不适合主动拉起别人。");
        }

        @Override
        public void setApplicationContext(ApplicationContext applicationContext) throws BeansException {
            this.applicationContext = applicationContext;
            LifecycleRecorder.timeline().add(
                    "ApplicationContextAware.setApplicationContext",
                    "spring",
                    "Spring 框架 · ApplicationContextAwareProcessor",
                    "拿到容器本体，从此可以 publishEvent、查环境和 profile。"
                            + "关键细节：这个回调不是 invokeAwareMethods 调的，"
                            + "而是 ApplicationContextAwareProcessor —— 它本身就是一个 BeanPostProcessor，"
                            + "在 prepareBeanFactory 阶段被塞到 BPP 列表最前面，所以它排在 invokeAwareMethods 之后、"
                            + "普通 BPP 之前。能看出「Aware 也是可以被 BPP 实现的」，这是读源码时最容易被绕晕的一处。");
        }

        /* ================== 三个初始化回调：固定顺序，一步都不能换 ================== */

        @PostConstruct
        public void postConstruct() {
            LifecycleRecorder.timeline().add(
                    "@PostConstruct",
                    "code",
                    "你的代码 · JSR-250 注解",
                    "第一个初始化回调。它由 CommonAnnotationBeanPostProcessor 在 "
                            + "postProcessBeforeInitialization 里触发——也就是说 @PostConstruct 本质上是"
                            + "「一个 BPP 帮你调的普通方法」，不是 JVM 或类加载器给的特殊待遇。"
                            + "顺序上：本实验的 TimingBeanPostProcessor 排在它前面（见下一个卡片的方向），"
                            + "所以时间轴上它是「BPP 第一夹」之后的第一个初始化回调。");
        }

        @Override
        public void afterPropertiesSet() throws Exception {
            LifecycleRecorder.timeline().add(
                    "InitializingBean.afterPropertiesSet",
                    "code",
                    "你的代码 · Spring 接口",
                    "第二个初始化回调，由 invokeInitMethods 直接调用。"
                            + "它和 @PostConstruct 的差别只在「谁调的」：前者是 Spring 的接口、强耦合容器；"
                            + "后者是标准注解、换容器还能用。所以官方推荐 @PostConstruct，"
                            + "InitializingBean 留给「必须拿到 BeanFactory 才能初始化」的框架级场景。"
                            + "两者同时存在时都可以写，顺序固定为 @PostConstruct 在前。");
        }

        /** 由 @Bean(initMethod = "customInit") 登记，反射调用。 */
        public void customInit() {
            LifecycleRecorder.timeline().add(
                    "自定义 initMethod（@Bean(initMethod) / XML init-method）",
                    "code",
                    "你的代码 · 声明式初始化的方法",
                    "第三个初始化回调，也是三者里最后一个。它最大的价值是「不用改代码就能指定初始化方法」——"
                            + "可以作用于第三方 jar 里的类（你没法给别人的类加 @PostConstruct）。"
                            + "代价是：方法名是字符串，重构改名时 IDE 不一定能帮你改，"
                            + "拼错了只会在启动时报 NoSuchMethodException。"
                            + "至此三个初始化回调结束，紧接着就会看到 BPP 的第二夹。");
        }

        /* ================== 收尾阶段：单例全就绪 → 容器刷新完成 → 启动参数到手 ================== */

        @Override
        public void afterSingletonsInstantiated() {
            LifecycleRecorder.timeline().add(
                    "SmartInitializingSingleton.afterSingletonsInstantiated",
                    "spring",
                    "Spring 框架 · preInstantiateSingletons 收尾",
                    "所有单例都创建完了（注意：只保证「非懒加载单例」），但 ContextRefreshedEvent 还没发。"
                            + "这是做「依赖全部就绪」类初始化的最佳位置：预热缓存、建立本地索引、"
                            + "校验配置之间的一致性。为什么不用 @PostConstruct？因为那时别的 bean 可能还没创建，"
                            + "你 getBean 谁就等于替容器决定创建顺序，很容易踩循环依赖。");
        }

        @Override
        public void onApplicationEvent(ContextRefreshedEvent event) {
            LifecycleRecorder.timeline().add(
                    "ApplicationListener<ContextRefreshedEvent>",
                    "spring",
                    "Spring 框架 · finishRefresh 广播事件",
                    "容器 refresh() 走完，广播「刷新完成」。观察者模式的教科书入口："
                            + "你实现 ApplicationListener，容器遍历所有监听者调用；"
                            + "父子容器会各发一次（判断 event.getApplicationContext() 是不是自己，"
                            + "否则同一段逻辑会执行两遍，这是老项目里常见的重复初始化 bug）。");
        }

        @Override
        public void run(ApplicationArguments args) {
            LifecycleRecorder.timeline().add(
                    "ApplicationRunner.run(ApplicationArguments)",
                    "code",
                    "你的代码 · Boot 启动收尾",
                    "容器已经 refresh 完、Web 服务器也起来了，Boot 在 callRunners 里回调你。"
                            + "比 ContextRefreshedEvent 更晚，所以适合「启动后要做一次、失败就该让进程退出」的事："
                            + "数据校验、缓存预热、打印启动横幅。args 比 CommandLineRunner 友好，"
                            + "能直接拿到 --key=value 形式的可选参数。");
        }

        @Override
        public void run(String... args) {
            LifecycleRecorder.timeline().add(
                    "CommandLineRunner.run(String...)",
                    "code",
                    "你的代码 · Boot 启动收尾",
                    "和 ApplicationRunner 同一批被调用，区别只在参数形态（原始 String[] vs 解析过的对象）。"
                            + "两者同时实现时 Boot 会各调一次——所以时间轴末尾连着的两条不是重复记录。"
                            + "实现多个 runner 时用 @Order 控制顺序。");
        }

        /** 容器关闭时跑，页面上看不到（进程都停了），留在这里是为了让「一生」这段闭环完整。 */
        @PreDestroy
        public void preDestroy() {
            LifecycleRecorder.timeline().add(
                    "@PreDestroy",
                    "code",
                    "你的代码 · 销毁阶段",
                    "容器 close() 时调用：关连接池、停线程、刷缓冲。注意它和 @PostConstruct 对称，"
                            + "但<b>原型(prototype) bean 的销毁回调压根不会被调用</b>——容器不管理它们的生命周期，"
                            + "这是内存泄漏的经典来源。");
        }

        /* ---------- 只读访问器：让 Lab 能展示「Aware 真的把东西递进来了」 ---------- */

        public String getBeanNameSnapshot() {
            return beanName;
        }

        public boolean hasBeanFactory() {
            return beanFactory != null;
        }

        public boolean hasApplicationContext() {
            return applicationContext != null;
        }

        public String getApplicationContextType() {
            return applicationContext == null ? "null" : applicationContext.getClass().getSimpleName();
        }
    }
}
