package com.example.cloud.lab.spring.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.context.ApplicationContext;
import org.springframework.stereotype.Service;

import com.example.cloud.lab.spring.service.payment.PaymentGateway;

/**
 * 实验 2：同类型多个 bean 时，{@code @Autowired} 到底怎么选。
 *
 * <p><b>本实验证明什么</b>：注入不是"按类型找一个"，而是一套有优先级的解析流程。
 * 三种支付通道同时存在时，五种注入姿势各自能拿到什么，页面上一目了然。</p>
 *
 * <p><b>{@code @Autowired} 的解析顺序</b>（{@code DefaultListableBeanFactory#doResolveDependency}）：</p>
 * <ol>
 *   <li>先按<b>类型</b>找出所有候选；只有一个就直接返回，收工。</li>
 *   <li>多个候选时看 {@code @Qualifier}（或 {@code @Resource} 的名字）——精确点名，优先级最高。</li>
 *   <li>没有 Qualifier 就看 {@code @Primary}——"默认那一个"。</li>
 *   <li>还没有就看 {@code @Priority}（javax.annotation.Priority 值最小的）。</li>
 *   <li>最后兜底：<b>用字段名 / 参数名去匹配 bean 名</b>。这就是 {@code @Autowired PaymentGateway alipayGateway}
 *       能命中的原因——纯靠运气好，改个字段名就炸。</li>
 *   <li>全都对不上 → {@code NoUniqueBeanDefinitionException}。本类会真的把它 catch 出来展示。</li>
 * </ol>
 *
 * <p><b>为什么 {@code Map<String, T>} 是最优雅的策略模式写法</b>：key 是 bean 名、value 是实例，
 * 调用方按业务码查表即可。新增一个支付通道只要加一个 {@code @Component}，这里一行都不用改——
 * 这就是"对扩展开放、对修改关闭"在 Spring 里最省事的落地方式。对比 {@code if ("alipay".equals(type))}
 * 那种写法，每加一个通道都要改分派代码，还要改测试。</p>
 *
 * <p><b>构造器注入 vs 字段注入</b>：本类故意两种都用，方便对照。
 * 构造器注入的字段能声明 {@code final}、对象一旦创建就处于可用状态、脱离 Spring 也能 new 出来做单测；
 * 字段注入则做不到这三点（反射塞值，绕过构造器）。Spring 官方从 4.3 起就推荐构造器注入，
 * 本类保留字段注入只是为了演示"字段名兜底"这个特性——它<b>只对字段注入/参数注入生效</b>，
 * 是这套机制里最容易踩的隐式行为。</p>
 */
@Service
public class DiLab {

    /**
     * 姿势 A：按<b>字段名</b>兜底。
     *
     * <p>没有 @Qualifier、没有 @Primary，三个 PaymentGateway 实现都在。Spring 在最后一步
     * 拿字段名 {@code alipayGateway} 去比对 bean 名，正好命中 {@code AlipayGateway} 的默认 bean 名。
     * <b>这是隐式约定，不是契约</b>：把字段改名成 {@code payGateway} 立刻抛
     * NoUniqueBeanDefinitionException。生产代码里请用 @Qualifier 明确表达意图。</p>
     */
    @Autowired
    private PaymentGateway alipayGateway;

    /**
     * 姿势 B：{@code @Qualifier} 点名。
     *
     * <p>字符串是 bean 名，不是类名——写 {@code "WechatGateway"} 会失败（除非你给 @Component 起了别名）。
     * 好处是意图显式、重构时 IDE 能提示；坏处是字符串没有编译期检查。</p>
     */
    @Autowired
    @Qualifier("wechatGateway")
    private PaymentGateway qualifiedGateway;

    /**
     * 姿势 C：注入 {@code List<T>}，拿到<b>全部</b>实现。
     *
     * <p>顺序由 {@code @Order} 决定（本模块里 alipay=1、wechat=2、mock=3），
     * 没有 @Order 时按 bean 定义的注册顺序。注意：<b>List 注入不会因为"多个候选"报错</b>，
     * 这是它和单值注入最大的区别——想遍历所有策略实现时用它。</p>
     */
    @Autowired
    private List<PaymentGateway> allGateways;

    /**
     * 姿势 D：注入 {@code Map<String, T>}，key 是 <b>bean 名</b>。
     *
     * <p>策略模式的标准写法。业务侧拿到 {@code gatewayMap.get("wechatGateway")} 即可，
     * 不需要 if-else、不需要工厂类、新增实现零改动。
     * 注意 Map 的 key 一定是 bean 名（{@code AlipayGateway} → {@code alipayGateway}），
     * 不是你 {@code name()} 方法返回的值——想要自定义 key 得自己转一道。</p>
     */
    @Autowired
    private Map<String, PaymentGateway> gatewayMap;

    /**
     * 姿势 E：{@code ObjectProvider}，<b>延迟解析</b>。
     *
     * <p>注入时不会立刻去容器里找（甚至允许目标 bean 还不存在），只有调 {@code getObject()} 时才解析。
     * 典型用途：① 打破循环依赖；② 可选依赖（没有就 {@code getIfAvailable()} 返回 null，不报错）；
     * ③ 每次 {@code getObject()} 在 prototype 场景下拿到新实例。本实验只用它证明"能拿到"。</p>
     */
    @Autowired
    private ObjectProvider<PaymentGateway> gatewayProvider;

    /** 姿势 F（对照）：构造器注入。final 字段 + 参数上带 @Qualifier，是生产代码里最推荐的形态。 */
    private final PaymentGateway constructorInjected;

    /** 用来现场演示"去掉 @Qualifier 会报什么错"——真的去容器里按类型要一个。 */
    private final ApplicationContext applicationContext;

    public DiLab(@Qualifier("mockGateway") PaymentGateway constructorInjected,
                 ApplicationContext applicationContext) {
        this.constructorInjected = constructorInjected;
        this.applicationContext = applicationContext;
    }

    /**
     * 跑一遍五种注入，返回"各自注入了谁"。
     *
     * <p>返回结构和页面一一对应：每个姿势一条 {@code {mode, injected, how, willBreak}}。
     * {@code willBreak} 是"如果去掉这个限定条件会发生什么"，比单纯展示成功更有教学价值。</p>
     */
    public Map<String, Object> run() {
        List<Map<String, Object>> modes = new ArrayList<Map<String, Object>>();
        modes.add(mode("A 按字段名兜底", describe(alipayGateway),
                "@Autowired PaymentGateway alipayGateway",
                "字段名 == bean 名时命中。改名即爆炸，属于隐式约定。"));
        modes.add(mode("B @Qualifier 点名", describe(qualifiedGateway),
                "@Autowired @Qualifier(\"wechatGateway\") PaymentGateway qualifiedGateway",
                "去掉 @Qualifier 且没有 @Primary 时，会抛 NoUniqueBeanDefinitionException。"));
        modes.add(mode("C 注入 List<T>", listNames(),
                "@Autowired List<PaymentGateway> allGateways",
                "List 注入永远不报「多个候选」的错，它就是要全部。顺序受 @Order 控制。"));
        modes.add(mode("D 注入 Map<String,T>", mapKeys(),
                "@Autowired Map<String, PaymentGateway> gatewayMap",
                "key 是 bean 名。策略模式标准写法：新增实现类零改动。"));
        // 姿势 E 的坑：这个接口第一版就是在这里 500 的。
        // ObjectProvider 只是"延迟解析"，不等于"不会报错"：候选不唯一时 getObject()
        // 照样抛 NoUniqueBeanDefinitionException，只有 getIfUnique() 才会安全返回 null。
        String providerObjectError;
        try {
            gatewayProvider.getObject();
            providerObjectError = "意外地成功了（说明存在 @Primary 或只剩一个候选）";
        } catch (RuntimeException ex) {
            providerObjectError = ex.getClass().getSimpleName() + ": " + ex.getMessage();
        }
        PaymentGateway providerUnique = gatewayProvider.getIfUnique();
        modes.add(mode("E ObjectProvider 延迟解析",
                providerUnique == null ? "getIfUnique() 返回 null（候选不唯一，且无 @Primary）" : describe(providerUnique),
                "@Autowired ObjectProvider<PaymentGateway> gatewayProvider",
                "延迟解析只解决「何时解析」，不解决「解析不到怎么办」——这两件事经常被混为一谈，"
                        + "本接口第一版就是在 getObject() 上直接 500 的（原文见 providerObjectError）。"
                        + "要「拿不到就给 null」必须用 getIfUnique()。"));
        modes.add(mode("F 构造器注入（推荐）", describe(constructorInjected),
                "DiLab(@Qualifier(\"mockGateway\") PaymentGateway g, ApplicationContext ctx)",
                "final 字段 + 构造期校验，脱离容器也能 new 出来测试。官方推荐形态。"));

        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("modes", modes);
        data.put("candidates", listNames());
        data.put("resolutionOrder", resolutionOrder());
        data.put("noUniqueError", captureNoUniqueError());
        data.put("providerObjectError", providerObjectError);
        data.put("mapIsStrategy", mapIsStrategy());
        data.put("constructorVsField", constructorVsField());
        return data;
    }

    /** 真的按类型要一个，把异常原样抓出来——比在注释里写"会报错"可信得多。 */
    private Map<String, Object> captureNoUniqueError() {
        Map<String, Object> error = new LinkedHashMap<String, Object>();
        error.put("trigger", "applicationContext.getBean(PaymentGateway.class)  —— 等价于去掉 @Qualifier 的字段注入");
        try {
            PaymentGateway gateway = applicationContext.getBean(PaymentGateway.class);
            error.put("thrown", false);
            error.put("exception", "意外地成功了，拿到了 " + gateway.name()
                    + "（说明存在 @Primary 或只剩一个候选）");
        } catch (RuntimeException ex) {
            error.put("thrown", true);
            error.put("exception", ex.getClass().getName());
            error.put("message", ex.getMessage());
            error.put("tip", "Expected single matching bean but found 3 —— 数字就是候选 bean 的数量。"
                    + "解决办法三选一：加 @Qualifier 点名、给某一个加 @Primary、或把注入类型换成 List/Map。");
        }
        return error;
    }

    /** 把"解析顺序"做成结构化数据，页面直接渲染成步骤条，避免前端硬编码文字。 */
    private List<Map<String, Object>> resolutionOrder() {
        List<Map<String, Object>> steps = new ArrayList<Map<String, Object>>();
        steps.add(step("1", "按类型找候选", "findAutowireCandidates：类型匹配即入选，不考虑名字。", "唯一候选 → 直接返回"));
        steps.add(step("2", "@Qualifier / @Resource 名字", "精确点名，最高优先级。", "命中 → 返回"));
        steps.add(step("3", "@Primary", "标记「默认那一个」，全局只能有一个。", "命中 → 返回"));
        steps.add(step("4", "@Priority", "javax.annotation.Priority，值最小者胜。", "命中 → 返回"));
        steps.add(step("5", "字段名/参数名 == bean 名", "隐式兜底，最容易踩的隐式行为。", "命中 → 返回"));
        steps.add(step("6", "全部失败", "抛 NoUniqueBeanDefinitionException。", "启动/注入失败"));
        return steps;
    }

    /** 「为什么 Map 就是策略模式」——把对比写清楚，避免读者以为这只是个语法糖。 */
    private Map<String, Object> mapIsStrategy() {
        Map<String, Object> info = new LinkedHashMap<String, Object>();
        info.put("title", "Map<String, T> = 策略表，容器替你维护注册表");
        info.put("ifElse", "if (\"alipay\".equals(type)) { return alipay; } else if (\"wechat\".equals(type)) { ... } "
                + "—— 每加一个通道都要改这里，还要补测试，还在一个文件里越堆越长。");
        info.put("mapWay", "return gatewayMap.get(type);  —— 加通道只需新建一个 @Component，"
                + "Spring 自动把它放进 Map，这段分派代码一个字都不用改。");
        info.put("caveat", "坑：Map 的 key 是 bean 名，不是业务码。若通道标识与 bean 名不一致，"
                + "需要自己收集成 Map<String, T>（遍历 List 后按 name() 归集），别直接把注入的 Map 当业务字典用。");
        info.put("keys", mapKeys());
        return info;
    }

    /** 构造器注入 vs 字段注入：三条具体差异，不写空话。 */
    private List<Map<String, Object>> constructorVsField() {
        List<Map<String, Object>> list = new ArrayList<Map<String, Object>>();
        list.add(compare("final 不可变", "可以。构造器注入的字段能声明 final，创建后无法被反射改掉。",
                "不行。字段注入靠反射在构造器之后塞值，只能是非 final。"));
        list.add(compare("可测试性", "new DiLab(mockGateway, ctx) 就能单测，不需要 Spring。",
                "必须反射注入或起容器，测试成本高一个数量级。"));
        list.add(compare("依赖可见性", "构造器签名就是依赖清单，缺一个编译不过。",
                "字段散落在类里，读代码要滚到下面才知道这个类到底依赖了什么。"));
        return list;
    }

    /* ------------------------------ 小工具 ------------------------------ */

    private Map<String, Object> mode(String mode, Object injected, String code, String willBreak) {
        Map<String, Object> map = new LinkedHashMap<String, Object>();
        map.put("mode", mode);
        map.put("injected", injected);
        map.put("code", code);
        map.put("willBreak", willBreak);
        return map;
    }

    private Map<String, Object> step(String no, String action, String detail, String result) {
        Map<String, Object> map = new LinkedHashMap<String, Object>();
        map.put("no", no);
        map.put("action", action);
        map.put("detail", detail);
        map.put("result", result);
        return map;
    }

    private Map<String, Object> compare(String dimension, String constructor, String field) {
        Map<String, Object> map = new LinkedHashMap<String, Object>();
        map.put("dimension", dimension);
        map.put("constructor", constructor);
        map.put("field", field);
        return map;
    }

    private String describe(PaymentGateway gateway) {
        return gateway.name() + "（" + gateway.scene() + "）";
    }

    private List<String> listNames() {
        List<String> names = new ArrayList<String>();
        for (PaymentGateway gateway : allGateways) {
            names.add(gateway.name());
        }
        return names;
    }

    private List<String> mapKeys() {
        return new ArrayList<String>(gatewayMap.keySet());
    }
}
