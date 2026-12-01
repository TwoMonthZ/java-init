package com.example.cloud.lab.spring.config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * 实验 1 的记录本：把「Spring 在什么时刻回调了什么」按发生顺序钉下来。
 *
 * <p><b>为什么这里不是 @Component</b>：本实验要演示自定义 {@code initMethod}，
 * 而 {@code @Component} 上根本没有这个属性——注解式声明初始化的唯一办法是
 * {@code @PostConstruct}。想让 {@code initMethod} 出现在时间轴上，只能通过
 * {@code @Bean(initMethod = "...")}（或 XML）声明这个 bean，见 {@link LifecycleProbeConfig}。
 * 这本身就是个知识点：<b>「注解初始化」和「声明式初始化」是两条不同的登记渠道</b>，
 * 但它们汇入同一个执行点（{@code AbstractAutowireCapableBeanFactory#invokeInitMethods}）。</p>
 *
 * <p><b>为什么用静态 Timeline 而不是实例字段</b>：{@link TimingBeanPostProcessor} 是 BeanPostProcessor，
 * 它是容器里最早创建的一批对象（{@code registerBeanPostProcessors} 阶段就要全部实例化），
 * 那时 {@code LifecycleRecorder} 这个 bean 还不存在。如果 BPP 反过来依赖 Recorder，
 * 就会把 Recorder 提前拉起来，观测到的顺序全乱（这正是"在 BPP 里注入业务 bean"的经典翻车点）。
 * 所以两边共享一个与 bean 生命周期无关的静态容器：BPP 先写，Recorder 后读，
 * 谁先被创建都不影响记录。</p>
 */
public class LifecycleRecorder {

    /** 全局唯一的时间轴。多线程会并发写（BPP 与业务线程），所以用同步 List。 */
    private static final Timeline TIMELINE = new Timeline();

    private LifecycleRecorder() {
        // 这只是个静态记录本，不需要实例。保留私有构造器防止误 new。
    }

    /** 对外暴露时间轴：BPP、配置类、Lab 都从这里读写。 */
    public static Timeline timeline() {
        return TIMELINE;
    }

    /**
     * 时间轴本体。
     *
     * <p>放在静态内部类里而不是直接用 {@code List<String>}，是为了让"一步"有结构：
     * 只存字符串的话，页面就没法区分"这一步是框架调的，还是你的代码写的"，
     * 而这正是本实验要讲的第一件事。</p>
     */
    public static final class Timeline {

        private final List<Step> steps = Collections.synchronizedList(new ArrayList<Step>());

        /** 启动收尾时冻结的快照，reset 用它恢复。用 volatile：写入在启动线程，读取在 Tomcat 线程。 */
        private volatile List<Step> baseline = new ArrayList<Step>();

        private Timeline() {
        }

        /**
         * 追加一步。
         *
         * @param phase  这一步的名字（回调方法名），页面上直接展示
         * @param owner  {@code spring} = Spring 框架自己调的；{@code code} = 你的代码被回调
         * @param source 人看的来源标签，和 owner 的区别是它允许写得更具体（比如"你的代码 · BPP"）
         * @param note   「这一步能干什么」——没有这句，时间轴就只是一串方法名，没有教学价值
         */
        public void add(String phase, String owner, String source, String note) {
            int order;
            synchronized (steps) {
                order = steps.size() + 1;
            }
            steps.add(new Step(order, phase, owner, source, note));
        }

        /** 返回快照（拷贝），避免调用方拿着 live list 边遍历边被 BPP 改。 */
        public List<Step> snapshot() {
            synchronized (steps) {
                return new ArrayList<Step>(steps);
            }
        }

        public int size() {
            return steps.size();
        }

        /** 清空：给 POST /spring/admin/reset 用。注意只能清成「当前状态」，历史发生的顺序清不回来。 */
        public void clear() {
            steps.clear();
        }

        /**
         * 启动完成时冻一份基线。
         *
         * <p>为什么需要它：时间轴只在<b>启动那一刻</b>会被写满，一旦被 reset 清空就再也长不回来
         * （这些回调只在 bean 创建时发生一次）。所以启动收尾时（ApplicationRunner 是最晚的回调）
         * 把整条时间轴存成基线，reset 时用它恢复，页面才不会变成一片空白。</p>
         */
        public void freeze() {
            synchronized (steps) {
                this.baseline = new ArrayList<Step>(steps);
            }
        }

        /** 从基线恢复：reset 用。基线本身是快照，恢复的是同一批 Step 对象，order 不会重新编号。 */
        public void restore() {
            freezeIfAbsent();
            synchronized (steps) {
                steps.clear();
                steps.addAll(baseline);
            }
        }

        /**
         * 基线为空就冻一份。
         *
         * <p>为什么是「懒冻结」而不是在某个回调里硬冻结：runner 有几个、什么时候跑完，
         * 取决于你自己实现了几个接口（ApplicationRunner 和 CommandLineRunner 同时实现时
         * Boot 会各调一次）。与其猜「哪个是最后一个」，不如让第一次读页面/第一次 reset 的时候
         * 顺手冻住——那一刻启动必然已经结束，时间轴一定是最全的。</p>
         */
        public void freezeIfAbsent() {
            if (baseline.isEmpty() && size() > 0) {
                freeze();
            }
        }

        /** 基线里有多少步（页面用来判断「是不是启动时就没记到」）。 */
        public int baselineSize() {
            return baseline.size();
        }
    }

    /**
     * 时间轴上的一步。
     *
     * <p>字段全是 public 且 final：这是一个纯数据载体（DTO），
     * 不需要 getter/setter 那一层噪音，也不需要保护——它创建后就不再变。</p>
     */
    public static final class Step {

        public final int order;
        public final String phase;
        public final String owner;
        public final String source;
        public final String note;

        public Step(int order, String phase, String owner, String source, String note) {
            this.order = order;
            this.phase = phase;
            this.owner = owner;
            this.source = source;
            this.note = note;
        }
    }
}
