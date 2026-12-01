package com.example.cloud.lab.spring.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

import com.example.cloud.lab.spring.service.tx.TxDemoService;

/**
 * 实验 6：{@code @Transactional} 的六个失效场景（<b>纯原理演示，不连数据库</b>）。
 *
 * <p><b>本实验证明什么</b>：事务失效不是六种互不相干的"坑"，而是<b>同一个事实的六种表现</b>——
 * <b>事务的本质是「一个数据库连接 + 手动提交/回滚」，而这个连接被绑在 ThreadLocal 上。</b>
 * 由此可以直接推出全部六条：</p>
 * <ol>
 *   <li>连接绑在 ThreadLocal 上 → <b>跨线程必然失效</b>（场景 6）；</li>
 *   <li>连接由事务拦截器在方法入口处开启 → <b>没经过拦截器就没有连接</b>（场景 1 自调用、场景 2 private、
 *       场景 5 注解写错位置）；</li>
 *   <li>拦截器是靠"方法是否正常返回"决定提交还是回滚 → <b>异常没抛回去就等于成功</b>（场景 3）；
 *       而"抛什么异常算失败"是另一张白名单（场景 4）。</li>
 * </ol>
 *
 * <p>记住这三句，就不需要背六个场景了。</p>
 *
 * <p><b>为什么用内存账本而不是真数据库</b>：六个场景的成因全部在 Spring 的代理与 ThreadLocal 机制里，
 * 与用什么数据库无关。用内存账本反而能<b>把"余额"这个唯一可信的证据直接打出来</b>：
 * before/after 两个数字相等就是回滚了，不等就是钱真的动了。这比连一个 MySQL
 * 然后让你"相信我它没回滚"要硬得多，也不受本机环境限制。</p>
 *
 * <p><b>传播行为七种，各自什么时候用</b>（一句话版，页面右侧也展示）：</p>
 * <ul>
 *   <li>{@code REQUIRED}（默认）：有事务就加入，没有就新建。<b>绝大多数业务方法用它。</b></li>
 *   <li>{@code REQUIRES_NEW}：永远新建，挂起外层。<b>用于"外层失败也要留下的日志/审计"。</b></li>
 *   <li>{@code NESTED}：在外层里开保存点（savepoint），内层失败只回滚到保存点。<b>用于"部分失败可接受"，
 *       但要求数据源支持保存点，且它<b>不是</b>新事务——外层最终回滚会把它一起带走。</b></li>
 *   <li>{@code SUPPORTS}：有就加入，没有就以无事务方式跑。<b>用于查询方法，省一次事务开销。</b></li>
 *   <li>{@code NOT_SUPPORTED}：挂起外层事务，自己不用事务。<b>用于"不该占用连接的耗时操作"，如发消息。</b></li>
 *   <li>{@code MANDATORY}：必须在事务里调用，否则抛异常。<b>用于"我这个方法绝不允许裸奔"的内部强约束。</b></li>
 *   <li>{@code NEVER}：必须不在事务里调用，否则抛异常。<b>用于"这个方法一旦进事务就会出问题"的兜底。</b></li>
 * </ul>
 */
@Service
public class TxLab {

    private final TxDemoService txDemoService;

    public TxLab(TxDemoService txDemoService) {
        this.txDemoService = txDemoService;
    }

    /**
     * 跑六个场景。
     *
     * <p>每次调用都会重置账本（每个场景内部 reset），所以并发调用同一接口也不会互相污染
     * ——注意这是<b>演示</b>才敢这么写。真实业务里"每次请求都把账户余额重置"是不可想象的；
     * 这里能这么做，恰恰因为账本是模拟出来的。</p>
     */
    public Map<String, Object> run() {
        List<Map<String, Object>> scenes = txDemoService.runAll();

        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("total", scenes.size());
        data.put("scenes", scenes);
        data.put("failedCount", countNotRolled(scenes));
        data.put("initialBalance", txDemoService.getInitialBalance());
        data.put("ledger", txDemoService.ledgerSnapshot());
        data.put("accounts", txDemoService.accountNames());
        data.put("essence", essence());
        data.put("propagation", propagation());
        data.put("checklist", checklist());
        return data;
    }

    private int countNotRolled(List<Map<String, Object>> scenes) {
        int count = 0;
        for (Map<String, Object> scene : scenes) {
            Object rolled = scene.get("rolled");
            if (!Boolean.TRUE.equals(rolled)) {
                count++;
            }
        }
        return count;
    }

    /** 「事务的本质」——这四条比记六个场景有用。 */
    private List<Map<String, Object>> essence() {
        List<Map<String, Object>> list = new ArrayList<Map<String, Object>>();

        list.add(item("事务 = 一个连接 + 手动提交/回滚",
                "JDBC 里 autocommit=true 时每条 SQL 立刻生效；关闭 autocommit 后，同一个 Connection 上的多条 SQL "
                        + "要么一起 commit 要么一起 rollback。Spring 的 @Transactional 做的就是这件事："
                        + "方法进入时 getConnection + setAutoCommit(false)，方法返回时 commit，抛异常时 rollback。",
                "推论：任何让「同一条 SQL 不在那个连接上执行」的写法，都会失效。"));

        list.add(item("连接被绑在 ThreadLocal 上",
                "TransactionSynchronizationManager 用 ThreadLocal<Map<Object,Object>> resources 存「当前线程绑定的资源」。"
                        + "这是为了保证「同一个事务里所有 DAO 拿到同一个 Connection」。"
                        + "代价是：ThreadLocal 不跨线程，所以新线程/线程池/@Async 里的 DB 操作必然是另一条连接、另一个事务。",
                "推论：场景 6 无法用任何注解修好，只能改结构（afterCommit 回调 / 消息队列）。"));

        list.add(item("拦截器靠代理插入，走不到代理就没有事务",
                "@Transactional 不是编译器指令，是 TransactionInterceptor 在方法前后插入的 begin/commit/rollback。"
                        + "拦截器只能拦到「经过代理对象的调用」。自调用（this.xxx）、private 方法、"
                        + "自己 new 出来的对象、@PostConstruct 里调自己，都绕过了代理。",
                "推论：场景 1/2/5 是同一个根因。改成 public、挪到别的 bean，问题就消失。"));

        list.add(item("提交还是回滚，由「抛出去的异常类型」决定",
                "默认只对 RuntimeException 和 Error 回滚（DefaultTransactionAttribute#rollbackOn）。"
                        + "checked 异常被视为「可恢复的业务结果」，照常提交。"
                        + "而 catch 住不抛，等于告诉拦截器「一切正常」。",
                "推论：场景 3/4 的修法分别是「重新抛出」和「rollbackFor = Exception.class」。"));

        return list;
    }

    private Map<String, Object> item(String title, String text, String implication) {
        Map<String, Object> map = new LinkedHashMap<String, Object>();
        map.put("title", title);
        map.put("text", text);
        map.put("implication", implication);
        return map;
    }

    /** 七种传播行为。每条都给「什么时候真该用它」，而不是抄 Javadoc。 */
    private List<Map<String, Object>> propagation() {
        List<Map<String, Object>> list = new ArrayList<Map<String, Object>>();
        list.add(prop("REQUIRED", "默认值", "有事务就加入，没有就新建一个",
                "绝大多数业务方法的正确选择。同一个事务里多个方法共享一条连接，一起成功或一起失败。"));
        list.add(prop("REQUIRES_NEW", "永远新建", "挂起外层事务，自己开一个新事务，独立提交/回滚",
                "审计日志、操作流水：外层业务失败了，这条记录也必须留下。注意它要占用<b>两个</b>连接，"
                        + "嵌套层数多时容易把连接池打满。"));
        list.add(prop("NESTED", "保存点", "在外层事务里设 savepoint，回滚只退到这里",
                "「部分失败可接受」的场景。但它<b>不是独立事务</b>：外层最终回滚会连它一起回滚。"
                        + "且要求数据源支持 savepoint（MySQL InnoDB 支持，某些连接池/驱动配置下不行）。"));
        list.add(prop("SUPPORTS", "随缘", "有就加入，没有就以无事务方式执行",
                "纯查询方法。省掉一次事务开销，又能在被事务方法调用时保持一致性读。"));
        list.add(prop("NOT_SUPPORTED", "挂起", "挂起外层事务，自己不用事务",
                "发 MQ 消息、调外部 HTTP 这类耗时不长但不愿占着事务连接的操作用它，避免事务被拖长导致锁等待。"));
        list.add(prop("MANDATORY", "强制", "必须在已有事务中调用，否则抛 IllegalTransactionStateException",
                "内部强约束：这个方法一旦裸奔就会出数据问题，用它把错误提前到调用点暴露。"));
        list.add(prop("NEVER", "强制相反", "必须不在事务中调用，否则抛异常",
                "极少数场景：某个操作一旦进事务就会引发长事务或死锁，用它做兜底防护。"));
        return list;
    }

    private Map<String, Object> prop(String name, String alias, String behavior, String whenToUse) {
        Map<String, Object> map = new LinkedHashMap<String, Object>();
        map.put("name", name);
        map.put("alias", alias);
        map.put("behavior", behavior);
        map.put("whenToUse", whenToUse);
        return map;
    }

    /** 上线前自检清单：把这六条反向变成"怎么确认我没踩"。 */
    private List<String> checklist() {
        List<String> list = new ArrayList<String>();
        list.add("自调用：全局搜 this. 调用的方法里有没有 @Transactional / @Cacheable / @Async —— 有就是坑。"
                + "IDEA 装 SonarLint 会直接告警（SELF_INVOCATION）。");
        list.add("private：搜 @Transactional 下面紧跟着 private，基本是无效注解。"
                + "Spring 官方要求事务方法必须是 public。");
        list.add("吞异常：事务方法里的 catch 块，检查是 throw 还是只 log。只 log 的必须补 setRollbackOnly。");
        list.add("checked 异常：凡是 throws 了受检异常的方法，@Transactional 必须写 rollbackFor = Exception.class。");
        list.add("注解位置：确认 @Transactional 写在实现类上，不是接口上；确认类没有被 final 修饰。");
        list.add("异步：事务方法体内搜 new Thread / @Async / CompletableFuture —— 有一个就要重新设计。");
        return list;
    }
}
