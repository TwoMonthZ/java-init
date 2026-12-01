package com.example.cloud.lab.spring.service;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.springframework.stereotype.Service;

/**
 * 实验 4：设计模式不是用来「展示我会背 23 种」的，而是用来解释「这段代码为什么长这样」。
 *
 * <p><b>本实验证明什么</b>：本工程里每一个真实存在的模式，都是为了解决一个<b>具体的、当时就疼的问题</b>。
 * 所以这张表的每一条都必须能填满三格：模式名 / <b>真实的类名 + 方法名</b> / 不用它会怎样。
 * 填不满三格的模式就是在凑数——凑数的模式代码比没有模式更难维护，因为它多了一层间接，
 * 却没有换来任何可替换性。</p>
 *
 * <p><b>为什么不用玩具代码演示</b>：玩具代码只能证明"我会写这个形状"，证明不了"这个形状有用"。
 * 真实代码里的模式往往长得不标准：比如本工程的策略模式没有 {@code Strategy} 接口，
 * 而是用一个 {@code Supplier<V>} 参数把"怎么加载"推迟给调用方；责任链也不是手写的
 * {@code Handler.setNext()}，而是 Netty 自己的 pipeline。模式是<b>意图</b>，不是类图。</p>
 *
 * <p><b>怎么读这张表</b>：{@code where} 写模块和文件，{@code code} 写关键方法签名（可以拿去 grep），
 * {@code why} 写"这段代码解决了什么问题"。{@code detail} 里的 {@code without} 是重点——
 * 只有想清楚"不用它会怎样"，才知道这里该不该引入模式。</p>
 */
@Service
public class PatternLab {

    /**
     * 返回模式总表。
     *
     * <p>每条都是十来个字段的 Map 而不是一个强类型 DTO：这张表是给页面直接渲染的，
     * 字段名就是页面的列名，加一列不需要改两个类。教学代码里，这种"表即接口"的写法
     * 比为了类型安全而多写五个类更划算。</p>
     */
    public Map<String, Object> run() {
        Map<String, Object> data = new LinkedHashMap<String, Object>();
        data.put("total", PATTERNS.size());
        data.put("patterns", PATTERNS);
        data.put("principle", principle());
        return data;
    }

    /**
     * 单个模式的详细说明。
     *
     * <p>找不到时返回 {@code null}，由 Controller 转成 404 语义的提示，
     * 不要返回一个空对象——空对象会让页面显示一张空卡片，看不出是"参数错了"还是"没数据"。</p>
     */
    public Map<String, Object> detail(String key) {
        if (key == null || key.trim().isEmpty()) {
            return null;
        }
        String normalized = key.trim().toLowerCase();
        for (Map<String, Object> pattern : PATTERNS) {
            if (normalized.equals(pattern.get("key"))) {
                return pattern;
            }
        }
        return null;
    }

    /** 所有可用的 detail key，页面用它生成"点击卡片"的链接，避免前端写死列表。 */
    public List<String> keys() {
        List<String> keys = new ArrayList<String>();
        for (Map<String, Object> pattern : PATTERNS) {
            keys.add(String.valueOf(pattern.get("key")));
        }
        return keys;
    }

    /**
     * 模式总表。
     *
     * <p>做成 {@code static final} 常量而不是每次 run() 现造：这张表是纯静态知识，
     * 每次请求都 new 一遍 List 纯属浪费，也容易在复制粘贴时改错一处。
     * 注意：不要往里塞任何运行期数据（比如当前 bean 数量），那会让"静态表"变成"状态表"，
     * 并发下就得考虑线程安全。</p>
     */
    private static final List<Map<String, Object>> PATTERNS = buildPatterns();

    private static List<Map<String, Object>> buildPatterns() {
        List<Map<String, Object>> list = new ArrayList<Map<String, Object>>();

        /* ---------------- 1. 策略 ---------------- */
        Map<String, Object> strategy = pattern(
                "strategy", "策略模式", "行为型",
                "platform-common · com.example.cloud.platform.common.cache.TwoLevelCacheManager#get",
                "public <V> V get(String name, String key, Class<V> type, Supplier<V> loader)",
                "缓存管理器自己不知道数据从哪来。它只负责「先查本地 Caffeine，miss 再查 Redis，都 miss 才回源」，"
                        + "而「回源」这件事被抽象成一个 Supplier 参数，由调用方决定：查数据库、调别的服务、还是算出来。"
                        + "于是同一个缓存组件能服务所有业务，而不需要在缓存里写 if (业务类型) 分支。",
                "不用它：TwoLevelCacheManager 就得知道每个业务的加载逻辑，或者每个业务自己抄一遍「本地 + Redis」的两级查找。"
                        + "前者让缓存组件依赖所有业务（编译期循环依赖），后者让缓存策略改了要改 N 处。",
                "UML 文字版：\n"
                        + "  Context  = TwoLevelCacheManager（持有并调用策略，不知道策略实现）\n"
                        + "  Strategy = java.util.function.Supplier<V>（只有一个方法 V get()）\n"
                        + "  ConcreteStrategy = 调用方传进来的 lambda / 匿名类，如 () -> orgMapper.selectById(id)\n"
                        + "  Context.get(name,key,type,loader) → 命中直接返回；miss 时执行 loader.get() 并回填两级缓存\n"
                        + "关键点：策略是「参数级」的，不是「字段级」的——同一个缓存管理器每次调用可以传不同的策略，"
                        + "这比经典写法（构造器注入一个策略）更灵活，代价是调用方必须显式提供加载逻辑。");

        /* ---------------- 2. 模板方法 ---------------- */
        Map<String, Object> template = pattern(
                "template", "模板方法", "行为型",
                "lab-netty · com.example.cloud.lab.netty.core.CommandHandler#channelRead0",
                "class CommandHandler extends SimpleChannelInboundHandler<String> { protected void channelRead0(ChannelHandlerContext ctx, String msg) }",
                "框架（Netty）固定了「读字节 → 解码 → 分发到 handler → 释放引用 → 异常处理」这套流程，"
                        + "你的子类只需要填 channelRead0 这一个空。流程不变、变化点被隔离，这就是模板方法。"
                        + "注意它没有用 abstract class 强制你继承——SimpleChannelInboundHandler 自己就是那个抽象父类。",
                "不用它：每个 handler 都得自己写「try { 处理 } finally { ReferenceCountUtil.release(msg) }」，"
                        + "漏一个 finally 就是内存泄漏；异常传播、channelReadComplete 的时机也各写各的。",
                "UML 文字版：\n"
                        + "  AbstractClass = io.netty.channel.SimpleChannelInboundHandler<T>\n"
                        + "  templateMethod = channelRead()（final 语义：解码 + try/finally 释放 + 调钩子）\n"
                        + "  primitiveOperation = channelRead0(ctx, msg)（抽象，子类必须实现）\n"
                        + "  ConcreteClass = CommandHandler\n"
                        + "易混点：模板方法在父类里是「非抽象的具体方法」，它调用抽象方法；"
                        + "而策略模式是「整个算法被替换」。前者是继承复用流程，后者是组合替换算法。");

        /* ---------------- 3. 装饰器 ---------------- */
        Map<String, Object> decorator = pattern(
                "decorator", "装饰器", "结构型",
                "lab-ai · com.example.cloud.lab.ai.config.AiConfig#chatLanguageModel → ToolCallNudgeModel(ToolCallTextRecoveryModel(delegate))",
                "new ToolCallNudgeModel(new ToolCallTextRecoveryModel(buildDelegate(props)))",
                "同一件事要在模型调用前后加两层「补丁」：内层把「工具调用被写成文本」的回答修回来，"
                        + "外层在「压根没发起工具调用」时追加校验指令重试一次。两层都实现同一个 ChatLanguageModel 接口，"
                        + "所以可以任意叠加、顺序还可以换（顺序不同语义不同，代码里有注释说明为什么内层是 Recovery）。",
                "不用它：把两层逻辑塞进一个类 → 想只启用其中一层就得加布尔开关；"
                        + "或者塞进调用方 → 每个调用点都要重复这段补丁；或者继承 → 组合数爆炸（2 层就是 4 个类）。",
                "UML 文字版：\n"
                        + "  Component = dev.langchain4j.model.chat.ChatLanguageModel\n"
                        + "  ConcreteComponent = MockChatModel / OpenAiChatModel（buildDelegate 造出来的真实模型）\n"
                        + "  Decorator = ToolCallTextRecoveryModel（持有 ChatLanguageModel delegate）\n"
                        + "  Decorator2 = ToolCallNudgeModel（同样持有 delegate）\n"
                        + "  调用链：Nudge.generate() → 判断是否需要重试 → Recovery.generate() → 真实模型.generate()\n"
                        + "与代理的区别：装饰器是「你自己 new 出来的、编译期可见的包装」，目的是加职责；"
                        + "代理通常是「容器偷偷塞给你的、运行期生成的」，目的是加横切关注点（事务、日志、权限）。");

        /* ---------------- 4. 责任链 ---------------- */
        Map<String, Object> chain = pattern(
                "chain", "责任链", "行为型",
                "lab-netty · com.example.cloud.lab.netty.core.NettyServer（ChannelPipeline 组装）",
                "p.addLast(\"idle\", new IdleStateHandler(...)); p.addLast(\"frame\", new LineBasedFrameDecoder(...)); p.addLast(\"decoder\", new StringDecoder(UTF_8)); p.addLast(\"encoder\", new StringEncoder(UTF_8)); p.addLast(\"handler\", commandHandler);",
                "5 个 handler 依次处理同一个入站事件：空闲检测 → 拆包 → 字节转字符串 → （出站时反向）字符串转字节 → 业务。"
                        + "每个 handler 只关心一件事，可以单独替换（比如把 LineBasedFrameDecoder 换成 LengthFieldBasedFrameDecoder），"
                        + "也可以动态增删（比如鉴权通过后再 addLast 业务 handler）。",
                "不用它：所有解码、粘包处理、业务逻辑写在一个 handler 里，改拆包方式要动业务代码；"
                        + "而且 Netty 的入站/出站方向、引用计数释放时机都耦合在一起，几乎无法测试。",
                "UML 文字版：\n"
                        + "  Handler = ChannelHandler（每个节点）\n"
                        + "  Context = ChannelHandlerContext（节点之间的链指针，持有 next/prev）\n"
                        + "  Chain = DefaultChannelPipeline（双向链表）\n"
                        + "  入站：Head → idle → frame → decoder → handler → Tail\n"
                        + "  出站：Tail → encoder → ... → Head（方向相反！这是 Netty 最容易记错的点）\n"
                        + "与「手写责任链」的差别：标准写法每个 handler 自己决定要不要 setNext 继续；"
                        + "Netty 由 pipeline 统一驱动，handler 只需 fireChannelRead 传递。");

        /* ---------------- 5. 工厂 ---------------- */
        Map<String, Object> factory = pattern(
                "factory", "工厂（简单工厂）", "创建型",
                "lab-ai · com.example.cloud.lab.ai.config.AiConfig#buildDelegate",
                "private ChatLanguageModel buildDelegate(AiProperties props) { switch(provider) { mock → MockChatModel; local → OpenAiChatModel(local); cloud → OpenAiChatModel(cloud) } }",
                "三个 provider 造出来的对象类型可能相同也可能不同，但构造参数、默认值、校验规则完全不同"
                        + "（cloud 缺 apiKey 要告警、local 要拼 baseUrl）。把这些「怎么造」的知识集中在一个方法里，"
                        + "上层只拿到 ChatLanguageModel 接口，不关心实现细节。",
                "不用它：new 的散落在调用处 → 改一个默认超时时间要全局搜；"
                        + "配错了 provider 的报错会在第一次调用时才炸，而不是启动时；测试也没法只替换构造逻辑。",
                "UML 文字版：\n"
                        + "  Product = ChatLanguageModel\n"
                        + "  ConcreteProduct = MockChatModel / OpenAiChatModel\n"
                        + "  Factory = AiConfig#buildDelegate(AiProperties)（静态决策，按配置字符串分支）\n"
                        + "  为什么不是「工厂方法模式/抽象工厂」：这里没有「产品族」的概念，也没有子类化工厂的需求，"
                        + "一个方法足够。为了「模式正确」而引入 Factory 接口 + 三个实现类，是典型的过度设计。");

        /* ---------------- 6. 单例（容器级） ---------------- */
        Map<String, Object> singleton = pattern(
                "singleton", "单例（容器级）", "创建型",
                "lab-spring · 本模块所有 @Service / @Component / @Configuration",
                "@Service public class DiLab { ... }   // 等价于 @Scope(\"singleton\")，默认作用域",
                "Spring 的 singleton 作用域 = 每个容器每个 bean 定义只创建一个实例，缓存在 "
                        + "DefaultSingletonBeanRegistry#singletonObjects（一个 ConcurrentHashMap）。"
                        + "所以「单例」在本工程里不是手写 getInstance()，而是容器给你的默认行为——"
                        + "这也意味着单例 bean 里<b>绝对不能有可变的实例字段</b>，否则就是并发 bug。",
                "不用它：每次注入都 new 一个 → 连接池、线程池、缓存全部重建，内存和连接数爆炸；"
                        + "或者自己写双重检查锁 → 序列化/反射破坏单例，还要处理类加载器问题，纯属重复造轮子。",
                "UML 文字版：\n"
                        + "  Singleton = DefaultSingletonBeanRegistry（Spring 内部，不在本工程）\n"
                        + "  singletonObjects: ConcurrentHashMap<String, Object>  —— 一级缓存，存成品\n"
                        + "  earlySingletonObjects: HashMap  —— 二级缓存，存提前暴露的早期引用（解决循环依赖）\n"
                        + "  singletonFactories: Map<String, ObjectFactory>  —— 三级缓存，存能生成早期引用的工厂\n"
                        + "本工程里的「单例」全部是容器级单例，不是 GoF 的类级单例；"
                        + "后者（enum 单例）只在必须脱离容器使用的工具类里才值得写。");

        /* ---------------- 7. 观察者 ---------------- */
        Map<String, Object> observer = pattern(
                "observer", "观察者", "行为型",
                "lab-spring · LifecycleProbeConfig.Probe#onApplicationEvent（以及 Spring 的 ApplicationEventPublisher）",
                "implements ApplicationListener<ContextRefreshedEvent> { public void onApplicationEvent(ContextRefreshedEvent event) }",
                "容器把「刷新完成」这个事件广播给所有监听者，发布者不需要知道有谁在听、听了要做什么。"
                        + "本模块的时间轴里那一步就是这么来的：容器遍历监听者列表，逐个调用 onApplicationEvent。",
                "不用它：容器要硬编码调用每个「启动后要做点什么」的组件 → 每加一个就要改容器；"
                        + "或者用轮询/定时任务去 check 状态 → 延迟、空转，且无法保证顺序。",
                "UML 文字版：\n"
                        + "  Subject = ApplicationEventPublisher（ApplicationContext 实现了它）\n"
                        + "  Observer = ApplicationListener<E>\n"
                        + "  Event = ApplicationEvent 子类（ContextRefreshedEvent / ContextClosedEvent / 自定义事件）\n"
                        + "  注册：容器启动时把实现了 ApplicationListener 的 bean 收集进 "
                        + "AbstractApplicationEventMulticaster 的 listener 集合\n"
                        + "坑：父子容器会各发一次 ContextRefreshedEvent，判断 event.getApplicationContext() == this "
                        + "才能避免重复初始化；@EventListener 注解是同一套机制的另一层封装。");

        /* ---------------- 8. 代理 ---------------- */
        Map<String, Object> proxy = pattern(
                "proxy", "代理（动态代理）", "结构型",
                "lab-spring · AopLab / service/aop/TimedAspect（以及 @Transactional、@Async 的底层）",
                "BusinessService$$EnhancerBySpringCGLIB$$xxxx  —— 容器里存的是这个子类，不是 BusinessService 本身",
                "横切逻辑（计时、事务、日志、权限）不属于任何业务方法，但又必须织入每个业务方法。"
                        + "动态代理让容器在 postProcessAfterInitialization 里返回一个「长得像业务对象」的替身，"
                        + "替身在调用真实方法前后插入切面逻辑。业务代码一个字都不用改。",
                "不用它：每个方法里手写 try/finally 计时和事务模板 → 重复代码、容易漏、改策略要全改；"
                        + "或者用静态代理 → 每个类都要写一个包装类，类一多就维护不动。",
                "UML 文字版：\n"
                        + "  Subject = BusinessService（接口或类）\n"
                        + "  RealSubject = BusinessService 原始实例\n"
                        + "  Proxy = CGLIB 生成的子类（无接口，默认）或 JDK 的 $ProxyN（有接口且 proxyTargetClass=false）\n"
                        + "  InvocationHandler/MethodInterceptor = TimedAspect 的环绕通知\n"
                        + "本模块实测：proxyTargetClass=true → CGLIB 子类，类名含 $$EnhancerBySpringCGLIB$$；"
                        + "改成 false 且业务类实现接口 → JDK 代理，类名含 $Proxy。");

        /* ---------------- 9. 建造者 ---------------- */
        Map<String, Object> builder = pattern(
                "builder", "建造者", "创建型",
                "lab-netty · com.example.cloud.lab.netty.core.NettyServer（ServerBootstrap 链式配置）",
                "bootstrap.group(bossGroup, workerGroup).channel(NioServerSocketChannel.class).option(SO_BACKLOG, 128).childOption(SO_KEEPALIVE, true)",
                "一个 ServerBootstrap 有十几个可选参数，且大部分有默认值。用构造器就得写十几个重载，"
                        + "用 setter 就得先 new 再逐个设、还容易漏设关键项。链式建造者让「配置」读起来像一句话，"
                        + "而且最后一步 bind() 才真正生效——配置期和工作期是分开的。",
                "不用它：new ServerBootstrap(a,b,c,d,e,f,...) 参数顺序错了编译器不报错（同类型参数）；"
                        + "或者用可变对象 + setter，则无法保证「配置完成后不再被修改」，多线程下尤其危险。",
                "UML 文字版：\n"
                        + "  Builder = ServerBootstrap（链式方法返回 this）\n"
                        + "  Product = ServerBootstrap 内部的 ServerBootstrapConfig + ChannelFactory\n"
                        + "  Director = 调用方（没有独立的 Director 类，这里是自己按顺序调）\n"
                        + "  build 等价物 = bind(port).sync()，返回 Channel\n"
                        + "与「流式 API」的区别：建造者的核心是「分步构建 + 最后一次性产出不可变对象」；"
                        + "如果每个方法都立刻改变状态且没有终止步骤，那只是链式调用，不是建造者。");

        /* ---------------- 10. 享元 ---------------- */
        Map<String, Object> flyweight = pattern(
                "flyweight", "享元（池化复用）", "结构型",
                "lab-netty · com.example.cloud.lab.netty.service.ByteBufLabService（分配器说明）",
                "生产用 PooledByteBufAllocator（Netty 默认）——按 size class 复用内存块，而不是每次 new byte[]",
                "网络编程里每来一个包就 new 一个 byte[]，GC 会被小对象淹没。池化把「内存块」变成可复用的享元："
                        + "用的时候从池里借（retain），用完还回去（release）。本工程的演示用 Unpooled 是为了让指针变化可见，"
                        + "真正生产必须用 PooledByteBufAllocator。",
                "不用它：高并发下频繁分配/回收缓冲区 → GC 压力大、延迟抖动（P99 明显变差）；"
                        + "而且大 buffer 反复拷贝在多路复用场景下会直接吃掉 CPU。",
                "UML 文字版：\n"
                        + "  Flyweight = 内存块（PoolChunk / PoolSubpage 管理的最小分配单元）\n"
                        + "  FlyweightFactory = PooledByteBufAllocator（按 Arena → Chunk → Page 分层管理）\n"
                        + "  ExtrinsicState = 每个 ByteBuf 自己的 readerIndex / writerIndex（不共享，由使用者持有）\n"
                        + "  IntrinsicState = 底层内存块本身（可共享、可复用）\n"
                        + "同源思想：线程池复用线程、连接池复用 TCP 连接、Spring 的 singleton 复用 bean 实例——"
                        + "本质都是「把创建代价高的东西池化」，只是池的粒度不同。");

        list.add(strategy);
        list.add(template);
        list.add(decorator);
        list.add(chain);
        list.add(factory);
        list.add(singleton);
        list.add(observer);
        list.add(proxy);
        list.add(builder);
        list.add(flyweight);
        return list;
    }

    private static Map<String, Object> pattern(String key, String name, String category,
                                               String where, String code, String why,
                                               String without, String uml) {
        Map<String, Object> map = new LinkedHashMap<String, Object>();
        map.put("key", key);
        map.put("pattern", name);
        map.put("category", category);
        map.put("where", where);
        map.put("code", code);
        map.put("why", why);
        map.put("without", without);
        map.put("uml", uml);
        return map;
    }

    /** 「不要为了用而用」的具体判据。写成可执行的判断，而不是口号。 */
    private List<Map<String, Object>> principle() {
        List<Map<String, Object>> list = new ArrayList<Map<String, Object>>();
        list.add(rule("先有二义性，再谈抽象",
                "如果同一段逻辑永远只有一种实现，引入接口只会多一层跳转。"
                        + "本工程的 TwoLevelCacheManager 之所以用 Supplier，是因为「回源方式」天然有 N 种。"));
        list.add(rule("变化点必须是真的会变",
                "CommandHandler 只填 channelRead0，是因为「解码—释放—异常」这套流程确实不该变；"
                        + "如果连流程都每个 handler 不同，模板方法就成了枷锁。"));
        list.add(rule("能删掉的模式才是好模式",
                "Spring 已经用容器帮你实现了单例、观察者、代理。再手写一遍 getInstance()、手写监听器列表、"
                        + "手写 JDK Proxy，等于在框架里又搭了一套小框架——这是本工程最想避免的。"));
        return list;
    }

    private static Map<String, Object> rule(String title, String text) {
        Map<String, Object> map = new LinkedHashMap<String, Object>();
        map.put("title", title);
        map.put("text", text);
        return map;
    }
}
