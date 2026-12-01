package com.example.cloud.lab.spring.web;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.beans.factory.annotation.Value;
import org.springframework.context.ApplicationContext;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestMethod;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.example.cloud.lab.spring.config.AopConfig;
import com.example.cloud.lab.spring.config.LifecycleRecorder;
import com.example.cloud.lab.spring.service.AopLab;
import com.example.cloud.lab.spring.service.AutoConfigLab;
import com.example.cloud.lab.spring.service.AutoConfigReader;
import com.example.cloud.lab.spring.service.DiLab;
import com.example.cloud.lab.spring.service.LifecycleLab;
import com.example.cloud.lab.spring.service.PatternLab;
import com.example.cloud.lab.spring.service.TxLab;
import com.example.cloud.lab.spring.service.aop.TimedAspect;
import com.example.cloud.lab.spring.service.tx.TxDemoService;
import com.example.cloud.platform.common.api.ApiResult;

/**
 * Spring 深水区实验台的唯一入口。
 *
 * <p><b>为什么所有接口都挂在 {@code /spring} 下</b>：网关的路由是
 * {@code /spring/** → lb://lab-spring}，<b>前缀原样透传</b>（没有 StripPrefix）。
 * 所以本服务的 Controller 必须自己带 {@code /spring} 前缀，否则页面用相对路径
 * {@code /spring/lab/di} 调过来会 404。这是一个非常常见的踩坑点：
 * 网关侧 StripPrefix=1 与服务侧前缀只能二选一，两边都写会双双失效。</p>
 *
 * <p><b>为什么 Controller 里没有业务逻辑</b>：每个实验的"知识"都放在对应的 Lab 类里，
 * 这里只做三件事——收参数、调服务、包 {@code ApiResult}。
 * 好处是这套实验数据能被单测直接调（不经过 HTTP），而且页面字段名在 Lab 里集中定义，
 * 加一列不用改两处。Controller 只有 200 行、Lab 类动辄三四百行，比例是对的。</p>
 *
 * <p><b>为什么统一返回 {@code ApiResult}</b>：页面里的 {@code api()} 函数只认
 * {@code {code:200, data:...}} 这一种信封，一个地方不统一就会让前端到处写兼容分支。
 * {@code withService()} 顺手把服务名带上，排查"到底打到哪个实例"时很有用。</p>
 */
@RestController
@RequestMapping("/spring")
public class SpringLabController {

    /**
     * 用 {@code @Value} 而不是 {@code System.getProperty("server.port")} 读端口。
     *
     * <p>坑：{@code server.port} 是 <b>Spring Environment</b> 里的属性，来源于 yml / 命令行 / 配置中心，
     * <b>不是 JVM 系统属性</b>。直接 {@code System.getProperty} 拿到的是 null，
     * 页面会显示 0 或 null，而且不报错——属于"看起来能跑其实数据是错的"那类问题。</p>
     */
    @Value("${server.port:8188}")
    private int port;

    @Value("${spring.application.name:lab-spring}")
    private String serviceName;

    @Value("${spring.aop.proxy-target-class:false}")
    private boolean aopProxyTargetClassProperty;

    @Value("${integrated.spring.aop.enabled:true}")
    private boolean aopEnabled;

    private final ApplicationContext applicationContext;
    private final LifecycleLab lifecycleLab;
    private final DiLab diLab;
    private final AutoConfigLab autoConfigLab;
    private final PatternLab patternLab;
    private final AopLab aopLab;
    private final TxLab txLab;
    private final TxDemoService txDemoService;

    /**
     * 构造器注入全部 Lab。
     *
     * <p>七个依赖全用 {@code final} 字段：构造完就不可变，也不会出现"某个 Lab 是 null"的
     * 半初始化状态。字段数量确实多，但这是<b>聚合端点</b>的固有代价——
     * 如果嫌多，正解是拆成六个 Controller，而不是改用字段注入把问题藏起来。</p>
     */
    public SpringLabController(ApplicationContext applicationContext,
                               LifecycleLab lifecycleLab,
                               DiLab diLab,
                               AutoConfigLab autoConfigLab,
                               PatternLab patternLab,
                               AopLab aopLab,
                               TxLab txLab,
                               TxDemoService txDemoService) {
        this.applicationContext = applicationContext;
        this.lifecycleLab = lifecycleLab;
        this.diLab = diLab;
        this.autoConfigLab = autoConfigLab;
        this.patternLab = patternLab;
        this.aopLab = aopLab;
        this.txLab = txLab;
        this.txDemoService = txDemoService;
    }

    /* ==================================================================
     *  总览：页面每 3 秒轮询一次，必须极轻——只读几个数字，不做任何遍历
     * ================================================================== */

    /**
     * 服务自检。页面顶栏那个绿点就是它的结果。
     *
     * <p>刻意<b>不</b>返回 bean 名列表、不返回时间轴：这个接口 3 秒被调一次，
     * 一旦它开始做 O(bean数量) 的活，页面挂在那儿就等于持续给服务加压。
     * 想看明细请点对应的实验页——那里是"用户主动触发"，成本可控。</p>
     */
    @GetMapping("/state")
    public ApiResult<Map<String, Object>> state() {
        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("service", serviceName);
        data.put("port", port);
        // bean 定义数量（含尚未实例化的），比 getBeansOfType().size() 稳定且便宜
        data.put("beanCount", applicationContext.getBeanDefinitionCount());
        // 自动配置条目：读一遍 classpath 上所有 spring.factories，结果在启动后不会变
        data.put("autoConfigCount", AutoConfigReader.readEnableAutoConfiguration().size());
        // 两个开关都展示：注解上的（AopConfig）和配置项里的（spring.aop.proxy-target-class）
        data.put("aopProxyTargetClass", AopConfig.isProxyTargetClass());
        data.put("aopProxyTargetClassProperty", aopProxyTargetClassProperty);
        data.put("aopEnabled", aopEnabled);
        data.put("profiles", autoConfigLab.activeProfiles());
        data.put("now", System.currentTimeMillis());
        return ApiResult.ok(data).withService(serviceName);
    }

    /* ==================================================================
     *  实验 1：生命周期与扩展点时序
     * ================================================================== */

    @GetMapping("/lab/lifecycle")
    public ApiResult<Map<String, Object>> lifecycle() {
        return ApiResult.ok(lifecycleLab.run()).withService(serviceName);
    }

    /* ==================================================================
     *  实验 2：依赖注入的多种姿势
     * ================================================================== */

    @GetMapping("/lab/di")
    public ApiResult<Map<String, Object>> di() {
        return ApiResult.ok(diLab.run()).withService(serviceName);
    }

    /* ==================================================================
     *  实验 3：自动装配原理
     * ================================================================== */

    @GetMapping("/lab/autoconfig")
    public ApiResult<Map<String, Object>> autoconfig() {
        return ApiResult.ok(autoConfigLab.run()).withService(serviceName);
    }

    /* ==================================================================
     *  实验 4：设计模式在本项目里的真实位置
     * ================================================================== */

    /**
     * 模式总表，或单个模式的详情。
     *
     * <p>{@code detail} 参数故意用 {@code required = false} + 手写判空，
     * 而不是声明两个路径：这样页面只要改一个 query 参数就能展开卡片，
     * 不需要切换两套 URL 拼接逻辑。</p>
     *
     * <p>找不到 key 时返回 {@code code=404} 的失败信封而不是空 data：
     * 空 data 会让页面渲染出一张空白卡片，用户分不清是"参数写错了"还是"这个模式没内容"。</p>
     */
    @GetMapping("/lab/patterns")
    public ApiResult<Map<String, Object>> patterns(
            @RequestParam(value = "detail", required = false) String detail) {
        if (detail == null || detail.trim().isEmpty()) {
            return ApiResult.ok(patternLab.run()).withService(serviceName);
        }
        Map<String, Object> one = patternLab.detail(detail);
        if (one == null) {
            return ApiResult.<Map<String, Object>>fail(404,
                    "没有这个模式：" + detail + "，可选值 = " + patternLab.keys()).withService(serviceName);
        }
        return ApiResult.ok(one).withService(serviceName);
    }

    /* ==================================================================
     *  实验 5：AOP 与代理（POST，因为要真跑几次调用、会产生耗时数据）
     * ================================================================== */

    /**
     * 为什么用 POST：这个接口<b>会真的执行业务方法</b>（含 sleep 若干毫秒）并产生副作用
     * （清空上一轮切面命中记录）。按 HTTP 语义，产生副作用的操作应该是 POST——
     * GET 允许被浏览器、代理、爬虫预取，一个"预取"就会把你页面上的耗时数据清掉。
     * 这是很多"调试端点"设计得不够严谨的地方，这里刻意做对。
     */
    @PostMapping("/lab/aop")
    public ApiResult<Map<String, Object>> aop() {
        if (!aopEnabled) {
            return ApiResult.<Map<String, Object>>fail(409,
                    "integrated.spring.aop.enabled=false，切面未启用，本次不执行演示。"
                            + "改成 true 重启即可。").withService(serviceName);
        }
        return ApiResult.ok(aopLab.run()).withService(serviceName);
    }

    /* ==================================================================
     *  实验 6：@Transactional 六个失效场景
     * ================================================================== */

    @GetMapping("/lab/tx")
    public ApiResult<Map<String, Object>> tx() {
        return ApiResult.ok(txLab.run()).withService(serviceName);
    }

    /* ==================================================================
     *  运维端点：清空所有"一次性"记录
     * ================================================================== */

    /**
     * 重置。
     *
     * <p>三类数据要分开处理，因为它们的<b>可再生性不同</b>：</p>
     * <ul>
     *   <li><b>生命周期时间轴</b>：那些回调一辈子只发生一次，清掉就再也长不回来。
     *       所以 {@code restore()} 是从启动时冻结的基线复制一份，而不是真的清空。</li>
     *   <li><b>AOP 命中记录</b>：每次都重新产生，直接清即可。</li>
     *   <li><b>内存账本</b>：恢复初始余额，下一次跑 tx 演示会重新算。</li>
     * </ul>
     *
     * <p>这个差异本身就是一堂课：<b>重置不是"删数据"，而是"恢复到已知的初始状态"</b>。
     * 分不清这两件事，就会写出"重置之后页面空了"的 bug。</p>
     */
    @RequestMapping(value = "/admin/reset", method = {RequestMethod.POST, RequestMethod.GET})
    public ApiResult<Map<String, Object>> reset() {
        LifecycleRecorder.timeline().restore();
        int aopHits = TimedAspect.drainHits().size();
        txDemoService.reset();

        List<String> cleared = new ArrayList<String>();
        cleared.add("lifecycle 时间轴已从启动基线恢复（共 " + LifecycleRecorder.timeline().size() + " 条）");
        cleared.add("aop 命中记录已清空（丢弃 " + aopHits + " 条）");
        cleared.add("tx 内存账本已恢复到初始余额 " + txDemoService.getInitialBalance());

        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("cleared", cleared);
        data.put("lifecycleSteps", LifecycleRecorder.timeline().size());
        return ApiResult.ok(data).withService(serviceName);
    }
}
