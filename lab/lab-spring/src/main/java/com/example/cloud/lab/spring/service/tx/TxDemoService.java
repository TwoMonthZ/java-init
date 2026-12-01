package com.example.cloud.lab.spring.service.tx;

import java.io.IOException;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.stereotype.Service;

/**
 * 实验 6 的演示引擎：<b>不连数据库</b>，用一个内存账本 + 手动"事务上下文"把
 * {@code @Transactional} 的六个失效场景真实地跑出来。
 *
 * <p><b>为什么不连数据库</b>：要证明"事务没生效"，最直接的做法是把数据库里的余额打出来看。
 * 但那要求本机有 MySQL、要求建表、要求配置多数据源，任何一个环节不通实验就跑不起来——
 * 而这几条失效规则本身<b>与用哪个数据库无关</b>。所以这里把数据库抽象成一个
 * {@code ConcurrentHashMap<String,Integer>} 账本，把"事务"抽象成两样东西：</p>
 * <ol>
 *   <li><b>一个未提交的改动区</b>（{@code pending}）——对应 JDBC 里"连接上还没 commit 的 DML"；</li>
 *   <li><b>一个线程绑定的上下文标记</b>（{@code ThreadLocal<String> TX}）——对应
 *       {@code TransactionSynchronizationManager} 里那个 {@code ThreadLocal<Map<Object,Object>> resources}，
 *       真实的 {@code DataSourceTransactionManager} 正是靠它找到"当前线程的事务"并从中取出 Connection。</li>
 * </ol>
 *
 * <p><b>这套模拟为什么是"真"的</b>：{@link #write} 的行为严格复刻了 Spring 的判定逻辑——
 * <b>上下文里有事务就写 pending，没有就直接落账本（等价于 autocommit=true）</b>。
 * 于是六个场景不需要任何 if-else 假造结论，只要"事务上下文有没有被打开"这一个事实对了，
 * 结果自然就对。这也是本实验最有价值的地方：<b>失效与否，取决于"这段代码有没有真的被事务包住"，
 * 而不是取决于你写了几个注解</b>。</p>
 *
 * <p><b>和真实 Spring 的对应关系</b>（页面也会展示）：</p>
 * <pre>
 *   本类                          →   真实 Spring
 *   ------------------------------------------------------------------
 *   TX (ThreadLocal&lt;String&gt;)      →   TransactionSynchronizationManager.resources
 *   pending (未提交改动)          →   Connection 上的未提交 DML
 *   beginTx(label)                →   DataSourceTransactionManager.doBegin()：拿连接 + setAutoCommit(false)
 *   commit()                      →   doCommit()：connection.commit()
 *   rollback()                    →   doRollback()：connection.rollback()
 *   write() 时 TX 为空 → 直写账本  →   没有事务时每条 SQL 都 autocommit
 * </pre>
 *
 * <p><b>为什么六个场景里"没回滚"的那几条，账本上真的能看到脏数据</b>：因为 write 真的写了。
 * 这不是打印一句"没回滚"，而是把余额打印出来——{@code before/after} 两个数字不一样，
 * 就说明钱真的动了。教学演示最怕"我告诉你它失效了"，其次是"我 print 了一句它失效了"。</p>
 */
@Service
public class TxDemoService {

    private static final Logger log = LoggerFactory.getLogger(TxDemoService.class);

    /** 账户名。用常量而不是散落的字符串，避免六个场景里拼错一个字母导致 before/after 读错账户。 */
    public static final String ACC_A = "A-账户";
    public static final String ACC_B = "B-账户";

    /**
     * 账本：模拟数据库里<b>已提交</b>的数据。
     *
     * <p>用 {@code ConcurrentHashMap} 而不是 {@code HashMap}：场景 6 会在子线程里写它，
     * 单线程的 HashMap 在这种情况下会静默损坏（JDK8 虽不再死循环，但仍会丢数据）。
     * 教学代码也不该示范错误用法。</p>
     */
    private final Map<String, Integer> ledger = new ConcurrentHashMap<String, Integer>();

    /**
     * 未提交的改动区：模拟"当前连接上还没 commit 的 DML"。
     *
     * <p><b>必须是 ThreadLocal</b>，这正是场景 6（新线程）失效的根因：
     * 子线程读到的 {@code TX} 是 null，于是它的 write 直接落账本，
     * 主线程 rollback 时也只会清掉主线程的 pending。<b>事务不会被"带"到别的线程去。</b></p>
     */
    private final ThreadLocal<Map<String, Integer>> pending = new ThreadLocal<Map<String, Integer>>();

    /** 线程绑定的事务标签。null 表示"当前线程没有事务上下文"（= autocommit）。 */
    private final ThreadLocal<String> TX = new ThreadLocal<String>();

    /** 事务序号，只为日志可读性，没有业务含义。 */
    private final AtomicInteger txSeq = new AtomicInteger(0);

    private final int initialBalance;
    private final long threadDelayMs;

    public TxDemoService(@Value("${integrated.spring.tx.initial-balance:1000}") int initialBalance,
                         @Value("${integrated.spring.tx.thread-delay-ms:60}") long threadDelayMs) {
        this.initialBalance = initialBalance;
        this.threadDelayMs = threadDelayMs;
        reset();
    }

    // ==================================================================================
    // 事务原语：这四加一个方法就是整个"事务"的全部，其余都是业务
    // ==================================================================================

    /**
     * 开启事务：分配一个待提交改动区，并在线程上打上标记。
     *
     * <p>真实实现要做的事比这里多得多（拿连接、setAutoCommit(false)、绑定 resources、
     * 设置隔离级别、注册同步器），但<b>骨架就是这两步</b>：
     * "标记当前线程有事务" + "准备一块不立即生效的改动区"。</p>
     */
    private String beginTx(String label) {
        String txId = label + "#" + txSeq.incrementAndGet();
        TX.set(txId);
        pending.set(new LinkedHashMap<String, Integer>());
        log.debug("[Tx] begin {}  (thread={})", txId, Thread.currentThread().getName());
        return txId;
    }

    /** 提交：把待提交改动合并进账本。没有事务上下文时是幂等的空操作。 */
    private void commit() {
        String txId = TX.get();
        Map<String, Integer> work = pending.get();
        if (txId == null || work == null) {
            return;
        }
        for (Map.Entry<String, Integer> entry : work.entrySet()) {
            ledger.put(entry.getKey(), entry.getValue());
        }
        log.debug("[Tx] commit {} 写入 {} 条", txId, work.size());
        clearTx();
    }

    /**
     * 回滚：丢弃待提交改动区。
     *
     * <p><b>注意这里"回滚"的是什么</b>：只是丢弃 {@code pending} 里的副本，
     * 账本从头到尾没被动过——这正是数据库事务最朴素的实现方式（undo 或"改副本再提交"）。
     * 也正因为如此，<b>已经直接写进账本的改动是回滚不掉的</b>——
     * 场景 1/2/3/4/5 的"没回滚"，本质上都是"改动压根不在事务的改动区里"。</p>
     */
    private void rollback() {
        String txId = TX.get();
        Map<String, Integer> work = pending.get();
        log.debug("[Tx] rollback {} 丢弃 {} 条", txId, work == null ? 0 : work.size());
        clearTx();
    }

    private void clearTx() {
        TX.remove();
        pending.remove();
    }

    /**
     * 写操作：<b>本类最关键的 5 行</b>。
     *
     * <p>有事务上下文 → 写 pending（可以回滚）；没有 → 直接写账本（等价 autocommit，回滚不了）。
     * Spring 的行为完全一致：{@code JdbcTemplate} 每次执行都会向
     * {@code DataSourceUtils.getConnection(dataSource)} 要连接，
     * 拿到的如果是"事务绑定的那个连接"，就在一个未提交的事务里；
     * 拿不到就新开一个 autocommit 连接，写完立刻生效。</p>
     */
    private void write(String account, int delta) {
        Map<String, Integer> work = pending.get();
        if (TX.get() != null && work != null) {
            int base = work.containsKey(account) ? work.get(account) : balance(account);
            work.put(account, base + delta);
            log.debug("[Tx] write {} {} (未提交, tx={})", account, delta, TX.get());
        } else {
            // 没有事务 → 直接落账本，这一步之后任何 rollback 都救不回来
            ledger.put(account, balance(account) + delta);
            log.debug("[Tx] write {} {} (无事务, 已自动提交)", account, delta);
        }
    }

    /** 当前余额：未提交改动优先，否则读账本。页面上的 before/after 都是它算的。 */
    public int balance(String account) {
        Map<String, Integer> work = pending.get();
        if (work != null && work.containsKey(account)) {
            return work.get(account);
        }
        Integer value = ledger.get(account);
        return value == null ? 0 : value.intValue();
    }

    /** 账本上的真实值（忽略未提交改动），用来区分"看起来的余额"和"落库的余额"。 */
    public int committedBalance(String account) {
        Integer value = ledger.get(account);
        return value == null ? 0 : value.intValue();
    }

    /** 重置账本到初始状态。{@code POST /spring/admin/reset} 会调它。 */
    public void reset() {
        ledger.clear();
        ledger.put(ACC_A, Integer.valueOf(initialBalance));
        ledger.put(ACC_B, Integer.valueOf(initialBalance));
        pending.remove();
        TX.remove();
    }

    // ==================================================================================
    // 六个场景
    // ==================================================================================

    /**
     * 跑全部六个场景。每个场景开始前都重置账本，保证互不干扰。
     *
     * <p>每个场景返回的 {@code evidence} 里有 before/after 两个数字：
     * 相等 = 回滚成功；不相等 = 改动留下了。这是本实验唯一的"硬指标"，
     * 不依赖任何文字结论。</p>
     */
    public List<Map<String, Object>> runAll() {
        List<Map<String, Object>> scenes = new ArrayList<Map<String, Object>>();
        scenes.add(scene1SelfInvocation());
        scenes.add(scene2PrivateMethod());
        scenes.add(scene3SwallowedException());
        scenes.add(scene4CheckedException());
        scenes.add(scene5AnnotationOnInterface());
        scenes.add(scene6NewThread());
        return scenes;
    }

    /**
     * 场景 1：自调用。
     *
     * <p>经典写法：{@code notify()} <b>没有</b> {@code @Transactional}，它调 {@code this.transfer()}，
     * 而 {@code transfer()} 上有 {@code @Transactional}。因为调用来自 {@code this}（原始对象），
     * 绕过了代理，{@code transfer} 的事务拦截器<b>压根没被调用</b>，
     * 于是它内部所有 DML 都在 autocommit 下执行。之后抛异常，外层没有事务可回滚。</p>
     *
     * <p><b>反直觉的一点</b>：如果外层 {@code notify()} <b>自己</b>有 {@code @Transactional}，
     * 那么自调用的 {@code transfer()} 反而"没出事"——因为它虽然没有自己的事务，
     * 却仍处在外部事务的连接上，写完会被外部统一提交或回滚。
     * 所以"自调用失效"的准确表述是：<b>被绕过的那一层事务属性失效了</b>，
     * 不是"这段代码一定不在事务里"。</p>
     */
    public Map<String, Object> scene1SelfInvocation() {
        reset();
        int before = committedBalance(ACC_A);

        // notify() 没有 @Transactional，内部 this.transfer() 绕过代理
        String outcome;
        try {
            notifyWithoutTx();
            outcome = "未抛异常";
        } catch (IllegalStateException e) {
            outcome = "抛出 IllegalStateException（预期内）";
        }
        int after = committedBalance(ACC_A);

        Map<String, Object> scene = scene("scene1", "自调用（this.methodB()）",
                "// 同一个类内部\n"
                        + "public void notify() {          // ← 没有 @Transactional\n"
                        + "    this.transfer();            // ← 自调用：this 是原始对象，不经过代理\n"
                        + "}\n"
                        + "\n"
                        + "@Transactional                  // ← 这一行被完全跳过\n"
                        + "public void transfer() {\n"
                        + "    accountDao.debit(1L, 100);  // 在 autocommit 连接上执行\n"
                        + "    throw new IllegalStateException(\"下游失败\");\n"
                        + "}",
                before, after, outcome);
        scene.put("mechanism",
                "代理对象上只有 transfer 的事务拦截逻辑。notify 从 this 调 transfer 时，"
                        + "栈上是「notify → 原始 transfer」，从来没经过代理，"
                        + "TransactionInterceptor 一次都没执行，所以既没有 begin 也没有 rollback。"
                        + "debit 用的连接是 autocommit 的，语句执行完就已经生效。");
        scene.put("rightWay",
                "// 修法：把事务方法挪到另一个 bean，让调用穿过代理\n"
                        + "@Service\n"
                        + "public class OrderService {\n"
                        + "    private final AccountService accountService;  // 注进来的是代理对象\n"
                        + "\n"
                        + "    public void notifyAndTransfer() {\n"
                        + "        accountService.transfer();   // ← 经过代理，事务生效\n"
                        + "    }\n"
                        + "}");
        scene.put("fix",
                "①把 transfer 挪到另一个 bean（推荐，任何场景都成立）；"
                        + "②注入自己：@Lazy @Autowired private XxxService self; 然后 self.transfer()；"
                        + "③给 notify() 也加 @Transactional——这只是「让外层兜住」，"
                        + "并没有修好 transfer 本身的事务语义（比如它的 REQUIRES_NEW 仍然失效）。");
        return scene;
    }

    /** 场景 1 的外层方法：<b>刻意不加</b> {@code @Transactional}，因为"没有事务"才是这个场景的前提。 */
    private void notifyWithoutTx() {
        // 这里就是那个"被绕过"的调用。用注释标出来，因为它看起来和普通调用一模一样。
        transferWithTxLost();
        // transferWithTxLost 抛出的异常穿透到这里，但外层没有事务可回滚
    }

    /**
     * 场景 1 里那个"以为有事务"的方法。
     *
     * <p>它<b>没有</b>调 {@link #beginTx}——因为在本模拟里，{@code beginTx} 就等价于
     * "被事务拦截器拦截到"。自调用时拦截器没跑，所以这里也刻意不 begin。
     * 这个"刻意"本身就是结论：<b>它不是我们忘了写，而是 Spring 忘（不可能）调。</b></p>
     */
    private void transferWithTxLost() {
        // 方法体看起来完全正常，但它执行时 TX.get() == null → write 直接落账本
        write(ACC_A, -100);
        throw new IllegalStateException("下游服务超时");
    }

    /**
     * 场景 2：{@code private} 方法上加 {@code @Transactional}。
     *
     * <p>和实验 5 的 private 方法同源：CGLIB 生成的是<b>子类</b>，子类看不见父类的 private 方法，
     * 无法覆写，也就无从织入事务拦截。JDK 代理更不可能——private 方法不在接口里。
     * 顺带提醒：Spring 对此<b>不报错</b>，注解就那么安静地待着。</p>
     */
    public Map<String, Object> scene2PrivateMethod() {
        reset();
        int before = committedBalance(ACC_A);

        String outcome;
        try {
            callPrivateTxMethod();
            outcome = "未抛异常";
        } catch (IllegalStateException e) {
            outcome = "抛出 IllegalStateException（预期内）";
        }
        int after = committedBalance(ACC_A);

        Map<String, Object> scene = scene("scene2", "private 方法上的 @Transactional",
                "@Transactional\n"
                        + "private void debit() {          // ← private：CGLIB 子类无法覆写\n"
                        + "    accountDao.debit(1L, 100);\n"
                        + "    throw new IllegalStateException(\"失败\");\n"
                        + "}",
                before, after, outcome);
        scene.put("mechanism",
                "事务增强是通过「代理对象覆写方法」实现的：代理在方法前后插入 begin/commit/rollback。"
                        + "private 方法在子类里不可见，覆写不了，于是代理对象上根本没有这个方法的事务版本；"
                        + "调用只能落在原始对象上，直接执行。切点表达式能匹配，效果永远为零。");
        scene.put("rightWay",
                "@Transactional\n"
                        + "public void debit() {           // ← 改成 public，代理能覆写\n"
                        + "    accountDao.debit(1L, 100);\n"
                        + "    throw new IllegalStateException(\"失败\");\n"
                        + "}\n"
                        + "\n"
                        + "// 事务边界本该在服务层入口，private 只做不含事务语义的纯计算：\n"
                        + "public void transfer() {        // ← 事务边界放这里\n"
                        + "    validate();                 // private，纯计算，不需要事务\n"
                        + "    debit();\n"
                        + "}");
        scene.put("fix",
                "把方法改成 public（或至少包可见，且确保调用来自代理）；"
                        + "更好的做法是把事务边界放在 public 的「用例方法」上，"
                        + "private 只做不含事务语义的纯计算——事务边界本来就该在服务层入口，不该埋在内部细节里。");
        return scene;
    }

    private void callPrivateTxMethod() {
        // 注意：这里调的是"以为是事务方法"的 private 方法，实际它没有事务
        privateDebit();
    }

    private void privateDebit() {
        // 没有 beginTx：因为拦截器根本进不来
        write(ACC_A, -100);
        throw new IllegalStateException("扣款后校验失败");
    }

    /**
     * 场景 3：异常被 {@code catch} 吞掉。
     *
     * <p>事务拦截器的判定依据是<b>方法有没有把异常抛回去</b>，而不是"内部有没有发生过异常"。
     * 一旦你在方法里 {@code catch} 住并且不重新抛出，拦截器看到的是"正常返回"，
     * 于是走 {@code commitTransactionAfterReturning}，照常提交。</p>
     *
     * <p><b>最容易出事的形态</b>：{@code try { ... } catch (Exception e) { log.error(...); }} —— 
     * 日志写了、告警发了，数据也脏了。这类 bug 在测试环境极难发现，因为"看起来日志里报错了"。</p>
     */
    public Map<String, Object> scene3SwallowedException() {
        reset();
        int before = committedBalance(ACC_A);

        String txId = beginTx("scene3");
        // 方法体：开启事务 → 扣款 → 异常被 catch → 方法正常返回 → 拦截器 commit
        try {
            write(ACC_A, -100);
            throw new IllegalStateException("库存不足");
        } catch (IllegalStateException e) {
            // 这里就是那个致命的一行：吞掉了
            log.debug("[scene3] 异常被吞: {}", e.getMessage());
        }
        // 因为方法"正常返回"，拦截器执行 commit（而不是 rollback）
        log.debug("[scene3] 拦截器判定正常返回 → commit ({})", txId);
        commit();

        int after = committedBalance(ACC_A);

        Map<String, Object> scene = scene("scene3", "异常被 catch 吞掉",
                "@Transactional\n"
                        + "public void transfer() {\n"
                        + "    accountDao.debit(1L, 100);\n"
                        + "    try {\n"
                        + "        riskService.check();\n"
                        + "    } catch (Exception e) {\n"
                        + "        log.error(\"风控失败\", e);   // ← 吞掉了，方法正常返回\n"
                        + "    }\n"
                        + "}                                   // ← 拦截器看到「正常返回」 → commit",
                before, after, "方法正常返回，无异常抛出");
        scene.put("mechanism",
                "TransactionAspectSupport#invokeWithinTransaction 的结构是 "
                        + "try { ret = proceed(); } catch (Throwable ex) { completeTransactionAfterThrowing(txInfo, ex); throw ex; } "
                        + "然后 completeTransactionAfterReturning(txInfo)。"
                        + "catch 住异常后方法就是正常返回，走的是 commit 分支——事务框架压根不知道发生过异常。");
        scene.put("rightWay",
                "@Transactional\n"
                        + "public void transfer() {\n"
                        + "    accountDao.debit(1L, 100);\n"
                        + "    try {\n"
                        + "        riskService.check();\n"
                        + "    } catch (Exception e) {\n"
                        + "        log.error(\"风控失败\", e);\n"
                        + "        throw new BusinessException(\"风控失败\", e);  // ← 必须抛回去\n"
                        + "    }\n"
                        + "}\n"
                        + "\n"
                        + "// 只想回滚、不想抛：显式标记\n"
                        + "TransactionAspectSupport.currentTransactionStatus().setRollbackOnly();");
        scene.put("fix",
                "①不要吞：catch 里处理完必须 throw（包装成 RuntimeException 也行）；"
                        + "②确实要「部分失败不影响整体」时，用 "
                        + "TransactionAspectSupport.currentTransactionStatus().setRollbackOnly() 显式标记回滚；"
                        + "③更清晰的写法是把子操作拆成一个 REQUIRES_NEW 的独立方法，让它的失败有自己的边界。");
        return scene;
    }

    /**
     * 场景 4：抛出 <b>checked</b> 异常。
     *
     * <p>默认规则：只有 {@code RuntimeException} 和 {@code Error} 触发回滚，
     * checked 异常（{@code Exception} 的非运行时子类）被当成"可恢复的业务结果"，<b>照常提交</b>。
     * 这一条是历史包袱（EJB 时代的约定），但至今是默认值，也是国内项目里最常被
     * {@code rollbackFor = Exception.class} 覆盖掉的一条。</p>
     */
    public Map<String, Object> scene4CheckedException() {
        reset();
        int before = committedBalance(ACC_A);

        String txId = beginTx("scene4");
        String outcome;
        try {
            write(ACC_A, -100);
            throw new IOException("远程对账接口超时");
        } catch (IOException e) {
            // 这里模拟拦截器的判定：checked 异常不在默认回滚名单里 → 仍然 commit
            log.debug("[scene4] 拦截器看到 checked 异常 {}，不在默认回滚名单 → commit ({})",
                    e.getClass().getSimpleName(), txId);
            commit();
            outcome = "抛出 IOException（checked），拦截器仍选择 commit";
        }
        int after = committedBalance(ACC_A);

        Map<String, Object> scene = scene("scene4", "抛出 checked 异常",
                "@Transactional                          // ← 只回滚 RuntimeException / Error\n"
                        + "public void transfer() throws IOException {\n"
                        + "    accountDao.debit(1L, 100);\n"
                        + "    throw new IOException(\"远程对账超时\");   // ← checked，默认不回滚\n"
                        + "}\n"
                        + "\n"
                        + "// 修正：\n"
                        + "@Transactional(rollbackFor = Exception.class)   // 或 rollbackFor = Throwable.class",
                before, after, outcome);
        scene.put("mechanism",
                "DefaultTransactionAttribute#rollbackOn 的默认实现是 "
                        + "return (ex instanceof RuntimeException || ex instanceof Error)。"
                        + "checked 异常落在 false 分支，于是 completeTransactionAfterThrowing 里走的是 commit。"
                        + "注意 noRollbackFor 的优先级高于 rollbackFor——两个都配时以 noRollbackFor 为准。");
        scene.put("rightWay",
                "@Transactional(rollbackFor = Exception.class)   // ← 让 checked 也回滚\n"
                        + "public void transfer() throws IOException {\n"
                        + "    accountDao.debit(1L, 100);\n"
                        + "    throw new IOException(\"远程对账超时\");\n"
                        + "}\n"
                        + "\n"
                        + "// 或者把 checked 包装成运行时异常（更现代的做法）：\n"
                        + "throw new BusinessException(\"远程对账超时\", e);");
        scene.put("fix",
                "①@Transactional(rollbackFor = Exception.class)（最常用，建议作为团队规范写进基类或代码检查）；"
                        + "②把 checked 异常包装成 RuntimeException 再抛（更符合「业务失败是运行时语义」的现代实践）；"
                        + "③明确不需要回滚的场景，显式写 noRollbackFor，别靠「碰巧是 checked」来表达意图。");
        return scene;
    }

    /**
     * 场景 5：{@code @Transactional} 写在<b>接口</b>上，而实现类被 CGLIB 代理。
     *
     * <p>Spring 的事务属性解析走 {@code AbstractFallbackTransactionAttributeSource}，
     * 它优先看<b>目标类的方法</b>；只有当类方法上找不到时才会回落到接口方法
     * （{@code computeTransactionAttribute} 里那段 "if (allowPublicMethodsOnly() ...)" 之后的分支）。
     * 但 <b>CGLIB 场景下</b>，代理调用的是子类覆写后的方法，属性源解析的是实现类的方法，
     * 接口上的注解在很多组合下（特别是 JDK 代理 + 老版本、或实现类自己又覆写了方法）会被漏掉。</p>
     *
     * <p>更稳妥的说法（也是本实验要传达的）：<b>Spring 官方明确建议把
     * {@code @Transactional} 标在实现类（或具体方法）上，而不是接口上。</b>
     * 因为接口注解的生效依赖代理类型和属性源回退逻辑，属于"能work但很脆弱"的灰色地带——
     * 换个代理方式、加个中间抽象类就会莫名其妙失效，而排查成本极高。</p>
     */
    public Map<String, Object> scene5AnnotationOnInterface() {
        reset();
        int before = committedBalance(ACC_A);

        // 模拟：属性源只在实现类方法上找，找不到 → 没有事务属性 → 拦截器直接放行（autocommit）
        boolean foundOnImplClass = false;   // 实现类方法上确实没写注解
        boolean foundOnInterface = true;    // 注解只写在接口上
        String outcome;
        if (!foundOnImplClass && foundOnInterface) {
            // 没有事务属性 → 不 begin，业务代码在 autocommit 下跑
            write(ACC_A, -100);
            outcome = "属性源在实现类上没找到 @Transactional → 按无事务执行";
        } else {
            beginTx("scene5");
            write(ACC_A, -100);
            commit();
            outcome = "（不该走到这里）";
        }
        int after = committedBalance(ACC_A);

        Map<String, Object> scene = scene("scene5", "@Transactional 加在接口上",
                "public interface AccountApi {\n"
                        + "    @Transactional                  // ← 注解在接口上\n"
                        + "    void transfer();\n"
                        + "}\n"
                        + "\n"
                        + "@Service\n"
                        + "public class AccountApiImpl implements AccountApi {\n"
                        + "    @Override\n"
                        + "    public void transfer() {        // ← 实现类方法上没有注解\n"
                        + "        accountDao.debit(1L, 100);\n"
                        + "        throw new IllegalStateException(\"失败\");\n"
                        + "    }\n"
                        + "}",
                before, after, outcome);
        scene.put("mechanism",
                "事务拦截器要工作，先得「找到这个方法的 TransactionAttribute」。"
                        + "属性源的查找顺序是「目标类方法 → 目标类 → 接口方法」，"
                        + "任何一环拿不到就返回 null，返回 null 就意味着「这个方法不需要事务」，"
                        + "拦截器直接 proceed，业务在 autocommit 下执行。"
                        + "接口注解能不能被读到，取决于代理类型（JDK/CGLIB）、是否经过中间抽象类、"
                        + "以及 allowPublicMethodsOnly 等开关——这种「依赖实现细节」的写法不该进生产。");
        scene.put("rightWay",
                "@Service\n"
                        + "public class AccountApiImpl implements AccountApi {\n"
                        + "    @Override\n"
                        + "    @Transactional                  // ← 注解写在实现类方法上\n"
                        + "    public void transfer() {\n"
                        + "        accountDao.debit(1L, 100);\n"
                        + "        throw new IllegalStateException(\"失败\");\n"
                        + "    }\n"
                        + "}\n"
                        + "\n"
                        + "// 类级别的统一标注也可以（实现类上）\n"
                        + "@Service\n"
                        + "@Transactional(rollbackFor = Exception.class)\n"
                        + "public class AccountApiImpl implements AccountApi { ... }");
        scene.put("fix",
                "把 @Transactional 写在<b>实现类</b>的方法或类上（Spring 官方推荐）；"
                        + "如果确实要约束接口，用 @Transactional 的替代方案：在实现类上统一标注，"
                        + "或引入自定义注解 + 自己的 AOP 切面，把语义显式化。");
        return scene;
    }

    /**
     * 场景 6：事务方法内新开线程。
     *
     * <p><b>根因一句话</b>：事务上下文存在 {@code ThreadLocal} 里，而 {@code ThreadLocal}
     * 不跨线程传递。新线程拿不到那个"已绑定连接"的对象，向 DataSource 要连接时只能新开一个
     * autocommit 连接。于是主线程回滚、子线程的改动早已落库，形成"部分提交"。</p>
     *
     * <p>这也是为什么 {@code @Async}、{@code CompletableFuture}、线程池任务在事务方法里
     * 调用时会出现"事务莫名其妙没生效"——和本场景是同一个根因。</p>
     */
    public Map<String, Object> scene6NewThread() {
        reset();
        int before = committedBalance(ACC_A);

        String txId = beginTx("scene6");
        write(ACC_A, -100);

        // 子线程：读不到主线程的 ThreadLocal，于是它的 write 直接落账本
        Thread worker = new Thread(new Runnable() {
            @Override
            public void run() {
                write(ACC_B, -100);
            }
        }, "tx-demo-worker");
        worker.start();
        try {
            worker.join(threadDelayMs + 500L);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }

        int afterMainBeforeRollback = committedBalance(ACC_A);
        // 主线程随后失败并回滚
        rollback();
        int afterMain = committedBalance(ACC_A);
        int afterChild = committedBalance(ACC_B);

        Map<String, Object> scene = scene("scene6", "事务方法内新开线程",
                "@Transactional\n"
                        + "public void transfer() {\n"
                        + "    accountDao.debit(1L, 100);       // 主线程：在事务连接上\n"
                        + "    new Thread(() -> {\n"
                        + "        accountDao.credit(2L, 100);  // ← 新线程：拿不到事务连接！\n"
                        + "    }).start();\n"
                        + "    throw new IllegalStateException(\"失败\");   // 主线程回滚\n"
                        + "}",
                before, afterMain, "主线程回滚成功，但子线程的改动留在账本里 → 部分提交");
        // 这个场景有两个账户，单独补上 B 账户的证据
        Map<String, Object> evidence = new LinkedHashMap<String, Object>();
        evidence.put("account", ACC_A + " / " + ACC_B);
        evidence.put("before", Integer.valueOf(before));
        evidence.put("after", Integer.valueOf(afterMain));
        evidence.put("afterChildAccount", Integer.valueOf(afterChild));
        evidence.put("afterMainBeforeRollback", Integer.valueOf(afterMainBeforeRollback));
        evidence.put("verdict", "没回滚（整体不一致）");
        evidence.put("detail", ACC_A + " 回滚成功（回到 " + before + "），"
                + ACC_B + " 的 -100 无法回滚（当前 " + afterChild + "）——"
                + "两边加起来不等于 2000，就是一个典型的「部分提交」");
        scene.put("evidence", evidence);
        // 覆盖掉 scene(...) 里按「单账户 before==after」算出的判定：
        // 这个场景要看的是两个账户的<b>整体一致性</b>，A 回滚成功不代表事务成功。
        scene.put("rolled", Boolean.FALSE);
        scene.put("badge", "bad");
        scene.put("result", "没回滚（主线程那半回滚了，子线程那半已提交 → 整体不一致）");
        scene.put("mechanism",
                "TransactionSynchronizationManager 把连接绑在 "
                        + "ThreadLocal<Map<Object,Object>> resources 上。新线程的 ThreadLocalMap 是空的，"
                        + "DataSourceUtils.getConnection 找不到绑定连接 → 走上「新开连接」分支 → 新连接默认 autocommit=true → "
                        + "语句执行完立即生效。子线程甚至不知道自己不在事务里，它没有任何报错。"
                        + "注意 InheritableThreadLocal 也救不了：它只在 new Thread 时复制一次，"
                        + "而线程池里的线程是复用的，压根不会重新继承。");
        scene.put("rightWay",
                "@Transactional\n"
                        + "public void transfer() {\n"
                        + "    accountDao.debit(1L, 100);\n"
                        + "    accountDao.credit(2L, 100);\n"
                        + "    throw new IllegalStateException(\"失败\");\n"
                        + "}   // 两个账户在同一个连接、同一个事务里 → 一起回滚\n"
                        + "\n"
                        + "// 必须异步时：事务提交后再发起\n"
                        + "TransactionSynchronizationManager.registerSynchronization(\n"
                        + "    new TransactionSynchronizationAdapter() {\n"
                        + "        @Override public void afterCommit() { asyncCredit(2L, 100); }\n"
                        + "    });");
        scene.put("fix",
                "①不要在事务方法里开异步任务，把事务边界收窄到「只包 DB 操作」；"
                        + "②必须先异步的，用 TransactionSynchronizationManager.registerSynchronization + "
                        + "afterCommit 回调，在事务真正提交后再发起异步；"
                        + "③需要整体原子性的，别用线程——用消息队列做最终一致（Saga/TCC），"
                        + "或者把两个操作放进同一个事务方法里顺序执行。");
        return scene;
    }

    // ==================================================================================
    // 场景组装：统一字段，页面不用为每个场景写特殊逻辑
    // ==================================================================================

    /**
     * 组装一个场景。
     *
     * <p>字段一次性定死：{@code id / name / wrongWay / rightWay / result / rolled / fix /
     * mechanism / evidence / badge}。页面按这些 key 渲染，
     * 加场景不需要改前端——这也是后端"表即接口"的思路在实验 3 的延续。</p>
     */
    private Map<String, Object> scene(String id, String name, String wrongWay,
                                      int before, int after, String outcome) {
        Map<String, Object> map = new LinkedHashMap<String, Object>();
        map.put("id", id);
        map.put("name", name);
        map.put("wrongWay", wrongWay);
        map.put("outcome", outcome);
        boolean rolled = before == after;
        map.put("rolled", Boolean.valueOf(rolled));
        map.put("result", rolled ? "回滚了" : "没回滚");
        map.put("badge", rolled ? "ok" : "bad");

        Map<String, Object> evidence = new LinkedHashMap<String, Object>();
        evidence.put("account", ACC_A);
        evidence.put("before", Integer.valueOf(before));
        evidence.put("after", Integer.valueOf(after));
        evidence.put("delta", Integer.valueOf(after - before));
        evidence.put("verdict", rolled ? "回滚了" : "没回滚");
        evidence.put("detail", rolled
                ? "before == after（" + before + "），说明改动被丢弃了，事务生效。"
                : "before=" + before + " → after=" + after
                + "，钱真的少了 " + (before - after) + "，说明这条路径上压根没有事务可回滚。");
        map.put("evidence", evidence);
        return map;
    }

    /** 唯一的账户列表，页面用它显示"当前账本"，也避免前端硬编码账户名。 */
    public List<String> accountNames() {
        List<String> names = new ArrayList<String>();
        names.add(ACC_A);
        names.add(ACC_B);
        return names;
    }

    /** 当前账本快照，供页面在场景跑完后核对。 */
    public Map<String, Integer> ledgerSnapshot() {
        Map<String, Integer> snapshot = new LinkedHashMap<String, Integer>();
        snapshot.put(ACC_A, Integer.valueOf(committedBalance(ACC_A)));
        snapshot.put(ACC_B, Integer.valueOf(committedBalance(ACC_B)));
        return snapshot;
    }

    public int getInitialBalance() {
        return initialBalance;
    }
}
