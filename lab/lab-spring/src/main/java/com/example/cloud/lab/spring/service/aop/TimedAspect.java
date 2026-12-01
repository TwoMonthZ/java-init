package com.example.cloud.lab.spring.service.aop;

import java.util.ArrayList;
import java.util.List;

import org.aspectj.lang.ProceedingJoinPoint;
import org.aspectj.lang.annotation.Around;
import org.aspectj.lang.annotation.Aspect;
import org.aspectj.lang.reflect.MethodSignature;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.core.annotation.Order;
import org.springframework.stereotype.Component;

/**
 * 实验 5 的切面：环绕所有被 {@link Timed} 标记的方法，记录耗时。
 *
 * <p><b>本实验证明什么</b>：AOP 不是「Spring 帮你多调了一个方法」，而是
 * <b>容器里放的压根不是你写的那个对象</b>。{@code postProcessAfterInitialization} 阶段，
 * {@code AbstractAutoProxyCreator} 判断这个 bean 需要被代理，于是返回一个
 * CGLIB 子类（或 JDK {@code $Proxy}）代替原始对象放进单例池。
 * 之后任何人拿到这个 bean，调到的都是替身的方法；替身负责在调用真实方法前后插入本切面的逻辑。</p>
 *
 * <p><b>三个由此推出的结论（也是本实验三个演示点的成因）</b>：</p>
 * <ol>
 *   <li><b>private 方法不会被拦截</b>：CGLIB 的代理是「生成子类 + 覆写方法」，
 *       private 方法对子类不可见，无处覆写；JDK 代理更是要求方法来自接口，
 *       private 方法从来不在接口里。所以即使 {@code @Timed} 标在 private 方法上，
 *       切点表达式能匹配它，也<b>永远不会被调用到</b>——因为没有任何一层会去调它。</li>
 *   <li><b>{@code this.xxx()} 自调用不会被拦截</b>：{@code this} 是原始对象，
 *       不是代理对象。方法内部调 {@code this.settle()} 走的是原始对象的直接调用，
 *       绕过了替身，自然没有切面。这与事务失效是<b>同一个根因</b>（见实验 6 场景 1）。</li>
 *   <li><b>不需要改业务代码</b>：{@code BusinessService} 里除了一个注解，没有一行计时逻辑。
 *       这正是横切关注点（cross-cutting concern）该有的样子。</li>
 * </ol>
 *
 * <p><b>为什么用 {@code @Order} 排序</b>：多个切面套在同一个方法上时，
 * {@code @Order} 小的在外层（先进入、后退出）。计时切面应该是<b>最外层</b>——
 * 否则它测到的是「扣掉事务提交时间之后」的耗时，与实际接口 RT 对不上。
 * 这里给 {@code Ordered.HIGHEST_PRECEDENCE + 100}，留出 100 个位置给真正需要更外层的切面
 * （比如全链路 trace 的 MDC 注入）。</p>
 */
@Aspect
@Component
@Order(org.springframework.core.Ordered.HIGHEST_PRECEDENCE + 100)
public class TimedAspect {

    private static final Logger log = LoggerFactory.getLogger(TimedAspect.class);

    /**
     * 切面命中的记录。
     *
     * <p>用 {@code static} 是因为：这个列表是<b>观测数据</b>，不是业务状态；
     * 切面本身是单例，用实例字段也能work，但那样 AopLab 就得注入切面才能读数据，
     * 而「读观测数据」这件事不该产生对切面的依赖（否则删掉切面 Lab 就编译不过）。
     * 改成 {@code synchronizedList} 是因为环绕通知可能被并发调用——
     * 教学代码也必须是线程安全的，否则演示时偶发 ConcurrentModificationException 很难解释。</p>
     */
    private static final List<Hit> HITS = java.util.Collections.synchronizedList(new ArrayList<Hit>());

    /**
     * 环绕通知。
     *
     * <p><b>为什么必须调 {@code pjp.proceed()}</b>：{@code @Around} 的价值就在于「调用权在我手里」——
     * 可以改参数、可以改返回值、可以重试、可以根本不调。代价是<b>忘记调 proceed 就等于方法没执行</b>，
     * 而且编译期不会有任何提示，只有运行时业务莫名其妙没生效。这是 {@code @Around} 最常见的生产事故。</p>
     *
     * <p><b>为什么 finally 里记耗时而不是直接 return</b>：异常路径也要有耗时数据，
     * 否则「慢 + 报错」的请求在监控里完全消失——而这恰恰是最需要看的。</p>
     */
    @Around("@annotation(timed)")
    public Object around(ProceedingJoinPoint pjp, Timed timed) throws Throwable {
        MethodSignature signature = (MethodSignature) pjp.getSignature();
        // getMethod() 拿到的是声明该方法的类上的 Method；getName 就是业务方法名。
        String methodName = signature.getMethod().getName();
        String label = (timed.value() == null || timed.value().isEmpty()) ? methodName : timed.value();

        long start = System.nanoTime();
        boolean success = true;
        try {
            return pjp.proceed();
        } catch (Throwable t) {
            success = false;
            throw t;
        } finally {
            long costMs = (System.nanoTime() - start) / 1000000L;
            HITS.add(new Hit(methodName, label, costMs, success, timed.slowMs()));
            if (timed.slowMs() >= 0 && costMs >= timed.slowMs()) {
                log.warn("[Timed] 慢调用 {}.{} 耗时 {}ms 超过阈值 {}ms",
                        signature.getDeclaringType().getSimpleName(), methodName, costMs, timed.slowMs());
            }
        }
    }

    /** 读取并清空命中记录：每次 POST /spring/lab/aop 都演示一轮全新的，避免历史数据干扰判断。 */
    public static List<Hit> drainHits() {
        synchronized (HITS) {
            List<Hit> copy = new ArrayList<Hit>(HITS);
            HITS.clear();
            return copy;
        }
    }

    /** 当前累计命中数，用于 /spring/state 展示"切面是否真的在工作"。 */
    public static int hitCount() {
        return HITS.size();
    }

    /**
     * 一次切面命中。
     *
     * <p>public 字段 + 手写 getter：页面的 JSON 序列化直接读字段，
     * getter 是给 Java 侧调用方用的。不用 lombok 是任务硬性要求，
     * 而且这个类只有 5 个字段，手写比引一个注解处理器更符合"教学代码要能一眼看懂"。</p>
     */
    public static class Hit {
        public final String method;
        public final String label;
        public final long costMs;
        public final boolean success;
        public final long slowThresholdMs;

        public Hit(String method, String label, long costMs, boolean success, long slowThresholdMs) {
            this.method = method;
            this.label = label;
            this.costMs = costMs;
            this.success = success;
            this.slowThresholdMs = slowThresholdMs;
        }

        public String getMethod() {
            return method;
        }

        public String getLabel() {
            return label;
        }

        public long getCostMs() {
            return costMs;
        }

        public boolean isSuccess() {
            return success;
        }
    }
}
