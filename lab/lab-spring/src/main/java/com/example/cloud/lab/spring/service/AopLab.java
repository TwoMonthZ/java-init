package com.example.cloud.lab.spring.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.aop.support.AopUtils;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Service;

import com.example.cloud.lab.spring.service.aop.BusinessService;
import com.example.cloud.lab.spring.service.aop.TimedAspect;

/**
 * 实验 5：AOP 与代理。
 *
 * <p><b>本实验证明什么</b>：Spring 的 AOP 是「运行期代理」，不是「编译期改字节码」。
 * 证据不在文档里，在<b>类名</b>里——容器里那个 bean 的 {@code getClass().getName()} 不是
 * {@code BusinessService}，而是一个 {@code $$EnhancerBySpringCGLIB$$} 的子类。
 * 一旦接受了「你拿到的不是你以为的那个对象」，实验 6 的事务失效、
 * 以及所有「注解没生效」的诡异问题，就都能用同一套逻辑解释。</p>
 *
 * <p><b>本实验实测三件事</b>：</p>
 * <ol>
 *   <li>普通 public 方法：被拦截，耗时被记录 → {@code intercepted}</li>
 *   <li>private 方法（标了 {@code @Timed}）：永远不拦截，因为 CGLIB 子类看不见、无法覆写</li>
 *   <li>自调用 {@code this.settle()}：不拦截，因为 {@code this} 是原始对象，绕过了代理</li>
 * </ol>
 * <p>第 2、3 条放一起看很有意思：<b>一个是"代理够不着"，一个是"调用没走代理"</b>，
 * 这是 AOP 失效的全部两种形态，其余都是它们的变体。</p>
 */
@Service
public class AopLab {

    private final ApplicationContext applicationContext;
    private final BusinessService businessService;

    public AopLab(ApplicationContext applicationContext, BusinessService businessService) {
        this.applicationContext = applicationContext;
        this.businessService = businessService;
    }

    /**
     * 跑一轮演示。
     *
     * <p>执行顺序是刻意安排的：先清空命中记录 → 调 {@code pay}（应命中）→
     * 从外部调 {@code settle}（应命中）→ 调 {@code payThenSettle}（外层命中、内层两个都不命中）。
     * 这样 {@code intercepted} 里会同时出现 {@code settle} 和 {@code payThenSettle}，
     * 而 {@code settle} 明明在 {@code payThenSettle} 内部也被调过一次——
     * <b>但只记录了一次</b>，这个"少了一次"就是自调用失效最直观的证据。</p>
     */
    public Map<String, Object> run() {
        // 丢掉上一轮的数据，保证每次演示都是干净的
        TimedAspect.drainHits();

        Map<String, Object> data = new LinkedHashMap<String, Object>();

        // ---------- 1. 代理对象是谁 ----------
        data.put("proxyClass", businessService.getClass().getName());
        data.put("realClass", BusinessService.class.getName());
        data.put("isProxy", AopUtils.isAopProxy(businessService));
        data.put("isCglib", AopUtils.isCglibProxy(businessService));
        data.put("isJdk", AopUtils.isJdkDynamicProxy(businessService));
        boolean cglib = AopUtils.isCglibProxy(businessService);
        boolean jdk = AopUtils.isJdkDynamicProxy(businessService);
        data.put("proxyType", cglib ? "CGLIB（子类代理）" : (jdk ? "JDK 动态代理（接口代理）" : "无代理"));
        data.put("proxyTypeKey", cglib ? "cglib" : (jdk ? "jdk" : "none"));
        data.put("proxyTypeExplain", explainProxyType(cglib, jdk));
        // 同一个 bean 从容器里按类型再取一次，必须是同一个实例（单例 + 代理只创建一次）
        data.put("sameInstanceFromContext", businessService == applicationContext.getBean(BusinessService.class));
        data.put("targetClass", AopUtils.getTargetClass(businessService).getName());

        // ---------- 2. 真跑三轮调用 ----------
        List<String> callLog = new ArrayList<String>();
        callLog.add(businessService.pay("ORD-1001"));
        callLog.add(businessService.settleFromOutside("ORD-1002"));   // 经代理调用 → 应命中
        callLog.add(businessService.payThenSettle("ORD-1003"));       // 自调用 → 内层不命中
        data.put("callLog", callLog);

        // ---------- 3. 命中 vs 未命中 ----------
        List<TimedAspect.Hit> hits = TimedAspect.drainHits();
        List<Map<String, Object>> intercepted = new ArrayList<Map<String, Object>>();
        for (TimedAspect.Hit hit : hits) {
            Map<String, Object> item = new LinkedHashMap<String, Object>();
            item.put("method", hit.getMethod());
            item.put("label", hit.getLabel());
            item.put("costMs", hit.getCostMs());
            item.put("success", hit.isSuccess());
            item.put("slowThresholdMs", hit.slowThresholdMs);
            intercepted.add(item);
        }
        data.put("intercepted", intercepted);
        data.put("interceptedCount", intercepted.size());
        data.put("notIntercepted", notIntercepted());
        data.put("expectation", expectation());
        data.put("proxyMechanism", proxyMechanism());
        data.put("selfInvocationFixes", selfInvocationFixes());
        return data;
    }

    /**
     * 没被拦截的方法及原因。
     *
     * <p>{@code private} 和「自调用」分两条列出，因为它们的<b>失效机制不同</b>：
     * 前者是「代理对象上不存在这个方法的覆写」，后者是「调用的起点根本不在代理上」。
     * 混成一条会让人误以为"private 方法改成 public 就能被自调用拦截"——
     * 事实是改成 public 之后自调用仍然不生效，只是从第 1 类变成了第 2 类。</p>
     */
    private List<Map<String, Object>> notIntercepted() {
        List<Map<String, Object>> list = new ArrayList<Map<String, Object>>();

        Map<String, Object> priv = new LinkedHashMap<String, Object>();
        priv.put("method", "BusinessService#auditLog（private）");
        priv.put("why", "CGLIB 代理的本质是「生成子类 + 覆写方法」，private 方法对子类不可见，"
                + "无法被覆写，所以代理对象上压根没有它的入口。JDK 动态代理更直接：它只实现接口方法，"
                + "private 方法不在接口里。切点表达式能匹配到它（@annotation 不看可见性），"
                + "但运行期永远等不到调用——这是最容易被误判为「AspectJ 没生效」的坑。");
        priv.put("fix", "把逻辑挪到另一个 bean 的 public 方法；或降到包可见并在同包调用（仍不可靠）；"
                + "真要织入 private，只能上编译期织入（ajc）或 @EnableLoadTimeWeaving，代价远大于收益。");
        list.add(priv);

        Map<String, Object> self = new LinkedHashMap<String, Object>();
        self.put("method", "BusinessService#payThenSettle 内的 this.settle()（自调用）");
        self.put("why", "this 指向原始对象（CGLIB 子类的 target），不是代理。方法内部直接调用不经过代理，"
                + "所以 settle 上的 @Timed 完全不触发。注意：settle 从外部被调用时是<b>正常生效</b>的——"
                + "本页 intercepted 里就有 settle，而 payThenSettle 内部那次调用没留任何记录。"
                + "同一个方法、同一个请求，两种结果，这就是最硬的证据。");
        self.put("fix", "①把 settle 挪到另一个 bean（最干净，也符合单一职责）；"
                + "②注入自己：@Lazy @Autowired private BusinessService self; 然后 self.settle(...)"
                + "（@Lazy 用于打破自依赖造成的循环依赖）；"
                + "③@EnableAspectJAutoProxy(exposeProxy=true) + ((BusinessService) AopContext.currentProxy()).settle(...)"
                + "（能work但把业务代码绑死在 Spring API 上，还会带来异步线程里取不到代理的新问题）。");
        list.add(self);

        Map<String, Object> finalMethod = new LinkedHashMap<String, Object>();
        finalMethod.put("method", "BusinessService 若把方法声明成 final（本类未这样做）");
        finalMethod.put("why", "final 方法不能被子类覆写，CGLIB 同样无能为力；"
                + "final 类更彻底——连子类都生成不了，CGLIB 会直接抛 "
                + "CannotSubclassThrowableException / IllegalArgumentException。"
                + "这是 proxyTargetClass=true 的一个真实代价，也是「为框架留余地，别随手加 final」的由来。");
        finalMethod.put("fix", "去掉 final；或改用 JDK 代理（要求实现接口）；或改用 AspectJ 编译期织入。");
        list.add(finalMethod);
        return list;
    }

    /** 预期结果表：让页面能"对答案"，而不是看了数字猜含义。 */
    private List<Map<String, Object>> expectation() {
        List<Map<String, Object>> list = new ArrayList<Map<String, Object>>();
        list.add(row("BusinessService#pay()", "public 普通方法", "命中", "调用来自代理，CGLIB 子类覆写了它"));
        list.add(row("BusinessService#settleFromOutside() → settle()", "外部调用，经代理", "命中", "注入的是代理，settle 也是 public"));
        list.add(row("BusinessService#settle() 被 payThenSettle 内部调用", "自调用", "不命中", "this 是原始对象，绕过代理"));
        list.add(row("BusinessService#auditLog()", "private 方法", "不命中", "子类无法覆写 private 方法"));
        return list;
    }

    private Map<String, Object> row(String target, String kind, String expect, String reason) {
        Map<String, Object> map = new LinkedHashMap<String, Object>();
        map.put("target", target);
        map.put("kind", kind);
        map.put("expect", expect);
        map.put("reason", reason);
        return map;
    }

    private String explainProxyType(boolean cglib, boolean jdk) {
        if (cglib) {
            return "CGLIB：因为本工程显式配置了 proxyTargetClass=true（yml 里 spring.aop.proxy-target-class"
                    + " 也是 true），Spring 生成 BusinessService 的子类来覆写方法。"
                    + "好处是不要求业务类实现接口、按实现类注入也能用；"
                    + "代价是 final 类/final 方法/private 方法都代理不了，且代理对象类型是子类而非原类。";
        }
        if (jdk) {
            return "JDK 动态代理：业务类实现了接口且 proxyTargetClass=false，"
                    + "Spring 生成实现同一接口的 $Proxy 类。只能拦截接口里声明的方法，"
                    + "注入也必须按接口类型——这是 JDK 代理最常见的「注入报错」原因。";
        }
        return "没有代理：说明 BusinessService 没被任何切面匹配到。"
                + "排查顺序：①@Aspect 类是否被扫描到（要有 @Component）②切点表达式是否拼错"
                + "③是否是同类内自调用 ④bean 是否由容器创建（自己 new 的永远不会被代理）。";
    }

    /** 代理是怎么被"塞"进容器的：串起实验 1 的 BPP 时间轴。 */
    private Map<String, Object> proxyMechanism() {
        Map<String, Object> info = new LinkedHashMap<String, Object>();
        info.put("title", "代理是在哪个瞬间替换掉原始对象的");
        info.put("steps", java.util.Arrays.asList(
                "① Bean 实例化：new BusinessService()，此时是纯净的原始对象",
                "② 属性填充：@Autowired 的依赖注入进去",
                "③ 初始化回调：@PostConstruct → afterPropertiesSet → initMethod（实验 1 那条时间轴）",
                "④ postProcessAfterInitialization：AbstractAutoProxyCreator 在这里判断「要不要包一层」",
                "⑤ wrapIfNecessary：有切面能匹配 → 生成 CGLIB 子类，value 换成代理对象",
                "⑥ 放进 singletonObjects 一级缓存的，已经是代理，不是原始对象",
                "⑦ 所有 @Autowired 注入的、getBean() 拿到的，都是代理"));
        info.put("keyPoint", "所以「初始化完成」和「代理织入」是同一步的先后关系："
                + "代理<b>包在</b>初始化完成的原始对象外面。这也解释了为什么 "
                + "@PostConstruct 里 this 指向原始对象（此时还没有代理），"
                + "而注入到别的 bean 里的字段指向代理。");
        return info;
    }

    /** 自调用三种修法的取舍。 */
    private List<Map<String, Object>> selfInvocationFixes() {
        List<Map<String, Object>> list = new ArrayList<Map<String, Object>>();
        list.add(fix("拆到另一个 bean（推荐）",
                "把 settle 挪到 SettlementService，BusinessService 注入它再调用。",
                "彻底解决，且任何框架下都成立；顺带改善职责划分。",
                "需要多一个类，且要小心两个 bean 互相注入形成循环依赖。"));
        list.add(fix("注入自己 self",
                "@Lazy @Autowired private BusinessService self; 调用 self.settle(...)。",
                "改动最小，能保留在同一个类里。",
                "@Lazy 掩盖了设计问题；单元测试里 self 是 null，需要额外处理；"
                        + "本质上是「用一个更绕的方式获得代理」。"));
        list.add(fix("AopContext.currentProxy()",
                "@EnableAspectJAutoProxy(exposeProxy=true)，然后 ((BusinessService) AopContext.currentProxy()).settle(...)。",
                "不需要额外注入，某些遗留代码改造时最省事。",
                "业务代码直接依赖 Spring API；代理存在 ThreadLocal 里，"
                        + "异步线程/线程池里取不到（抛 IllegalStateException）；可读性最差。"));
        return list;
    }

    private Map<String, Object> fix(String name, String how, String pros, String cons) {
        Map<String, Object> map = new LinkedHashMap<String, Object>();
        map.put("name", name);
        map.put("how", how);
        map.put("pros", pros);
        map.put("cons", cons);
        return map;
    }
}
