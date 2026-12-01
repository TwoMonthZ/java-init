package com.example.cloud.lab.spring.service.aop;

import org.springframework.stereotype.Service;

/**
 * 实验 5 的被代理对象：三个方法分别对应「能被代理」「不能被代理」的两种原因。
 *
 * <p><b>注意这个类没有实现任何接口</b>——这是刻意的。无接口时 Spring 只能用 CGLIB
 * （生成子类），页面上的代理类名会是
 * {@code com.example.cloud.lab.spring.service.aop.BusinessService$$EnhancerBySpringCGLIB$$xxxx}。
 * 想看到 JDK 动态代理的 {@code $Proxy}，需要两个条件同时满足：
 * 业务类实现接口 <b>且</b> {@code spring.aop.proxy-target-class=false}（本工程默认 true）。</p>
 *
 * <p><b>为什么三个方法都加 {@code @Timed}</b>：只有加上才能证明「注解在、但没生效」——
 * 如果 private 方法压根没标注解，那"没被拦截"就成了废话，证明不了任何东西。
 * 本实验的论点是：<b>切点匹配成功 ≠ 切面执行成功</b>，中间还隔着"有没有代理、调用有没有经过代理"两道关。</p>
 */
@Service
public class BusinessService {

    /**
     * 方法 1：普通 public 方法 —— 会被拦截。
     *
     * <p>它是 public，CGLIB 子类能覆写；调用方拿到的是代理，所以 {@code this} 是代理，
     * 一次调用会完整走「代理 → 环绕通知 → 真实方法 → 环绕通知 → 返回」。</p>
     *
     * <p>方法体里 sleep 30ms 是为了让耗时数字不至于全是 0——真实业务里这个数字可能来自 DB 或下游 RPC。</p>
     */
    @Timed("pay")
    public String pay(String orderNo) {
        sleepQuietly(30L);
        return "支付成功:" + orderNo;
    }

    /**
     * 方法 2：private 方法 —— 永远拦截不到。
     *
     * <p><b>坑</b>：写 {@code @Timed} 在 private 方法上不会报错、不会告警，
     * 启动时切点表达式还能匹配上（AspectJ 的 {@code @annotation} 切点不区分可见性），
     * 但运行期一次都不会触发，因为 CGLIB 生成的子类<b>看不见</b>父类的 private 方法，
     * 无从覆写；调用也只会发生在父类内部，走不到子类。</p>
     *
     * <p>想给 private 方法加横切，只有三条路：①改成包可见/protected 并保证调用经过代理；
     * ②把逻辑挪到另一个 bean 的 public 方法上；③上编译期织入（AspectJ + ajc，或
     * {@code @EnableLoadTimeWeaving}），代价是构建/启动复杂度陡增。</p>
     */
    @Timed("auditLog")
    private String auditLog(String orderNo) {
        sleepQuietly(5L);
        return "审计已记录:" + orderNo;
    }

    /**
     * 方法 3：自调用 —— 外层被拦截，内层不被拦截。
     *
     * <p>这里 {@code this.settle()} 中的 {@code this} 是<b>原始对象</b>（CGLIB 子类里的 target），
     * 不是代理。所以 settle 上的 {@code @Timed} 完全不生效。
     * 页面会把这条标成 notIntercepted，理由就写这个。</p>
     *
     * <p><b>三种修法</b>（生产里按推荐度排序）：</p>
     * <ol>
     *   <li>把 settle 挪到另一个 bean（最干净，也符合"一个类一个职责"）；</li>
     *   <li>注入自己：{@code @Lazy @Autowired private BusinessService self;} 然后 {@code self.settle(...)}
     *       —— 注入的是代理，能生效，但要小心循环依赖（{@code @Lazy} 就是为了破这个环）；</li>
     *   <li>{@code ((BusinessService) AopContext.currentProxy()).settle(...)} —— 需要
     *       {@code @EnableAspectJAutoProxy(exposeProxy = true)}，且代码与 Spring API 强耦合，最不推荐。</li>
     * </ol>
     */
    @Timed("payThenSettle")
    public String payThenSettle(String orderNo) {
        // 自调用：绕过了代理对象，@Timed 失效
        String settled = this.settle(orderNo);
        // private 方法：根本没有代理入口，@Timed 也失效
        String audited = this.auditLog(orderNo);
        sleepQuietly(10L);
        return settled + " / " + audited;
    }

    /** 被自调用波及的那个方法。它本身是 public、有 @Timed，单独调用时完全正常。 */
    @Timed("settle")
    public String settle(String orderNo) {
        sleepQuietly(20L);
        return "已结算:" + orderNo;
    }

    /**
     * 让 AopLab 能"从外部"调用 settle，用来对比「同一次逻辑，经代理调 vs 自调用」的差异。
     *
     * <p>AopLab 注入的是本 bean 的<b>代理</b>，所以 {@code businessService.settle(...)} 会被拦截；
     * 而 {@code payThenSettle} 内部的 {@code this.settle(...)} 不会。同一次请求里两种结果并存，
     * 这就是最有说服力的证据。</p>
     */
    public String settleFromOutside(String orderNo) {
        return settle(orderNo);
    }

    /** 当前对象的真实类名。代理对象调用它时，返回的仍是原始类（因为方法体内 this 是 target）。 */
    public String realClassName() {
        return BusinessService.class.getName();
    }

    /**
     * 极简 sleep 封装：把 InterruptedException 转成「恢复中断位 + 返回」。
     *
     * <p>不要在这里 {@code throw new RuntimeException(e)}：教学代码里的 sleep 只是为了让耗时可见，
     * 没必要因为一次中断就让接口 500。但<b>必须</b> {@code Thread.currentThread().interrupt()} 恢复标记，
     * 否则中断信号被吞，上层线程池的关闭流程会一直等下去——这是并发代码的铁律。</p>
     */
    private void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }
}
