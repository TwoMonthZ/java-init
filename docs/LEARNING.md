# 从单体到微服务：microservice-lab 全链路学习手册

> 这份文档是**贯穿式**的：从改造前的单体原貌开始，一路走到今天的 11 个模块（platform 2 个 + lab 9 个）。
> 每一节都回答三个问题：**原来是什么样 → 为什么这样改 → 改完怎么验**。
>
> - 面向读者：接手这套代码的人、准备在面试里讲这套架构的人、想照着做一次单体拆微服务的人。
> - 配套文档：[README.md](../README.md) 是**操作手册**（怎么装、怎么起、怎么调），本文是**理解手册**（为什么是这样）。
> - 所有行号、类名、SQL 片段都来自当前工作区实物，可直接对照阅读。
> - 代码规模基线：**152 个 Java 文件 / 27956 行**（main 146 / 27153，test 6 / 803），其中 6 个测试类 / **42 个用例**。
> - 分支说明：原 `app` 层的两条业务线（app-yqt / app-masterdata）已在 `minimal` 分支剥离，本文第 1 章保留改造前的单体原貌作为历史起点，原第 6、7 章已删除，其代码见 git 历史与 `docs/legacy-monolith/` 归档。

---

## 目录

- [第 0 章 五条阅读路线](#第-0-章-五条阅读路线)
- [第 1 章 起点：改造前的单体原貌](#第-1-章-起点改造前的单体原貌)
- [第 2 章 拆分决策：为什么是 2+9](#第-2-章-拆分决策为什么是-29)
- [第 3 章 工程底座：父 POM 与依赖治理](#第-3-章-工程底座父-pom-与依赖治理)
- [第 4 章 platform-common：两级缓存是核心资产](#第-4-章-platform-common两级缓存是核心资产)
- [第 5 章 platform-gateway：入口与一个框架级坑](#第-5-章-platform-gateway入口与一个框架级坑)
- [第 6 章 lab-ai：langchain4j 智能助手](#第-6-章-lab-ailangchain4j-智能助手)
- [第 7 章 lab-auth：登录与 RBAC](#第-7-章-lab-auth登录与-rbac)
- [第 8 章 lab-netty：一个专门用来学 Netty 的服务](#第-8-章-lab-netty一个专门用来学-netty-的服务)
- [第 9 章 lab-redis：Redis 的四个"必须亲眼看见"](#第-9-章-lab-redisredis-的四个必须亲眼看见)
- [第 10 章 lab-mq：用 Redis Stream 把消息队列的六个问题讲透](#第-10-章-lab-mq用-redis-stream-把消息队列的六个问题讲透)
- [第 11 章 lab-distributed：分布式系统的六个老问题](#第-11-章-lab-distributed分布式系统的六个老问题)
- [第 12 章 lab-web：HTTP 与 SSE 的六个真问题](#第-12-章-lab-webhttp-与-sse-的六个真问题)
- [第 13 章 lab-spring：Spring 的六个"用错不报错"](#第-13-章-lab-springspring-的六个用错不报错)
- [第 14 章 lab-ops：不用 actuator，手写一遍可观测](#第-14-章-lab-ops不用-actuator手写一遍可观测)
- [第 15 章 数据层全景：MySQL / Redis / Caffeine 各管什么](#第-15-章-数据层全景mysql--redis--caffeine-各管什么)
- [第 16 章 踩坑总账（按现象索引）](#第-16-章-踩坑总账按现象索引)
- [第 17 章 怎么验证一套微服务真的通了](#第-17-章-怎么验证一套微服务真的通了)
- [第 18 章 代码地图：按学习优先级排序](#第-18-章-代码地图按学习优先级排序)
- [第 19 章 练习题与自测题](#第-19-章-练习题与自测题)
- [第 20 章 术语表](#第-20-章-术语表)
- [附录 A：一次完整的"从零启动"时间线](#附录-a一次完整的从零启动时间线)
- [附录 B：这份文档与其它文档的分工](#附录-b这份文档与其它文档的分工)

---

## 第 0 章 五条阅读路线

不同目的走不同路线，不要从头读到尾。

| 路线 | 顺序 | 耗时 | 适合谁 |
| --- | --- | --- | --- |
| **A. 快速上手** | 1 → 2 → 17 → 18 | 40 分钟 | 明天就要改一个接口的人 |
| **B. 系统学习** | 1 → 2 → 3 → 4 → 5 → 6 → 7 → 8 → 9 → 10 → 11 → 12 → 13 → 14 | 5–6 小时 | 要维护 platform + lab 全部 11 个模块的人 |
| **C. 复盘/面试** | 2 → 4 → 8 → 9 → 18 → 19 | 2 小时 | 要讲清"为什么这么设计"的人 |
| **D. 只学 Netty** | 8 → 17.9 → 19（第 27–32 题）| 1 小时 | 只想看 Netty 那部分的人 |
| **E. 按 JD 补短板** | 2.1 的映射表 → 9–14 里缺的那几章 | 3–4 小时 | 准备面试、想补齐题库的人 |

**E 路线怎么用**：第 2.1 节每张 lab 卡片都标了对应 JD 的第几条（①②③…）。
先看自己想补哪条，直接跳到对应章节——九个 lab 章节彼此独立，可以按任意顺序读。

| JD 条目 | 对应章节 |
| --- | --- |
| ② Spring Boot / Cloud、设计模式、源码阅读 | 第 3–5 章 + **第 13 章** |
| ③ LLM 应用（Prompt / Tool Calling / 多轮会话） | **第 6 章** |
| ⑤ MySQL / Redis（Cluster key 设计、Lua、Stream） | **第 7 章**、**第 9 章**、**第 10 章** |
| ⑥ 分布式 / HTTP-SSE / Java 并发 | **第 11 章**、**第 12 章**、第 8 章 |
| ⑦ Linux / Shell / 部署 / 日志与 APM | **第 14 章** |
| ⑧ 契约与文档 | 第 1.4 节的契约表 + 第 7 章 |

读之前先建立一个全局印象：

```
                                 浏览器
                                    │  http://localhost:8088
                                    ▼
        ┌────────────────────────────────────────────────────────┐
        │   platform-gateway                          :8088     │
        │   Spring Cloud Gateway (WebFlux)                       │
        │   ├─ 静态资源 9 张页：/home.html /rbac.html /netty.html  │
        │   │   /redis.html /mq.html /dist.html /web.html         │
        │   │   /spring.html /ops.html                            │
        │   ├─ 短路径 / 、/rbac、/netty、/redis… → 302              │
        │   ├─ 9 条 lb:// 路由                                    │
        │   └─ lb 上下文预热（LoadBalancerWarmup, phase=MAX-2）     │
        └──┬────────┬────────┬────────┬────────┬────────┬─────────┘
           │        │        │        │        │        │
    ┌──────┴──┐┌────┴────┐┌──┴────┐┌──┴────┐┌──┴────┐┌──┴────────┐
    │ lab 层  ││ lab 层  ││ lab 层 ││ lab 层 ││ lab 层 ││ lab 层     │
    └─────────┘└─────────┘└────────┘└────────┘└────────┘└───────────┘

  platform 层（2 个模块，可复用的底座）
   platform-common —— ApiResult、两级缓存（Caffeine L1 + Redis L2）、自动装配
   platform-gateway —— 8088，上面的入口

  lab 层（9 个模块，学习台，每章一个知识点）
   :8181 lab-auth (RBAC)      :8182 lab-ai (langchain4j)
   :8183 lab-netty            :8184 lab-redis
      └ 裸 TCP :9199 blocking / :9198 offloaded（网关转不了）
   :8185 lab-mq               :8186 lab-distributed
   :8187 lab-web (SSE)        :8188 lab-spring
   :8189 lab-ops

              ┌──────────────┐ ┌──────────────┐ ┌───────────────┐
              │ MySQL 8.0    │ │ Redis 5      │ │ Nacos 2.3.2   │
              │ 只有 1 个库   │ │ 缓存/token/  │ │ 注册中心 :8848 │
              │ integrated_  │ │ 会话/广播/MQ │ │ gRPC :9848    │
              │ cloud 6 张表 │ │              │ │               │
              └──────────────┘ └──────────────┘ └───────────────┘

  lab-ai ──▶ Ollama qwen2.5:1.5b :11434（仅 provider=local 时需要）
  lab-netty 的 :9198/:9199 是裸 TCP，网关转发不了，只能直连（见第 8 章）
```

---

## 第 1 章 起点：改造前的单体原貌

### 1.1 原项目是什么

改造前是 Spring Boot **2.7.18** 单体，坐标 `com.example:integrated-code:1.0.0`（原始单体），端口 **8088**，Java **1.8**，
全部依赖只有两个：`spring-boot-starter-web` + `fastjson 1.2.83`。

它在实际业务里承担**两条互不相干的集成线**：

| 线 | 方向 | 说明 |
| --- | --- | --- |
| 一轻通（用友协同 OA） | 我方 → 一轻通 | 待办推送/转已办/撤回、通知推送、预警推送、账号映射；一轻通回调我方做已读/删除 |
| 主数据平台 | 主数据 → 我方 | 主数据平台把「内部单位 / 员工 / 任职」推给我方投资系统，我方落库 |

> **分支说明**：本章讲的是改造前的单体，属于历史起点。单体里的这两条业务线在最早的三层版本里被拆成了
> `app/app-yqt` 与 `app/app-masterdata` 两个模块；**当前 `minimal` 分支已经把它们整体剥离**（目录、网关路由、库表、脚本都删了），
> 只留下 platform + lab 两层共 11 个模块。本章的单体代码归档在 [`docs/legacy-monolith/src/`](legacy-monolith/src) 里，仍然可读；
> 那两个 app 模块的实现见 `master` 分支的 git 历史。下面的表描述的是**当年为什么这么拆**，正文其余章节已按 minimal 的 11 模块口径重写。

两条线的**技术特征完全相反**：

- 一轻通：**短报文 + 大量外网 HTTP 调用 + 幂等键必须精确 + 失败要能重试**。一次调用 100ms 级。
- 主数据：**单次批量大（几十到几百条）+ 要在一个事务语义里把上级/序列回填正确 + 落库要快**。
- 新增的 AI：**秒级到十几秒的长耗时 + 会超时 + 会重试**。

这三类负载混在同一个 8088 进程里，就是后面拆分的直接动因。

### 1.2 单体时代的目录（已归档）

原 `src/` 已完整归档到 [`docs/legacy-monolith/src/`](legacy-monolith/src)，共 31 个文件，**不要删**——它是本文所有"原来是什么样"的证据源。

```
docs/legacy-monolith/src/main/
├── java/com/example/yqt/
│   ├── YqtApplication.java              # 唯一启动类
│   ├── bps/          BpsGateway, DemoBpsGateway          # 流程状态/待阅状态（内存 Map）
│   ├── client/       YqtApiClient(745→原716), YqtTokenService(原240)
│   ├── config/       YqtProperties(484)                  # EOS 字典风格的配置读取
│   ├── service/      YqtTodoSyncService(504), YqtMessageSyncService(284)
│   ├── staff/        EmployeeDirectory, DemoEmployeeDirectory   # 账号目录（内存 Map）
│   ├── support/      HttpsTrust(63), YqtTrace(87)
│   ├── web/          DemoController(415), MockYqtGatewayController, MockCallLog,
│   │                 PageController, YqtCallbackController(277)
│   └── masterdata/   MasterData{Controller,DebugController,EmpService,OrgService,
│                     Receiver,Util}, model/*, store/MasterDataStore(139，内存 Map)
└── resources/
    ├── application.yml                  # 端口 8088 + yqt.* 30 余项
    ├── sql/dm-schema.sql                # ⚠ 达梦 DM8 语法
    └── static/index.html                # 演示台
```

此外 [`docs/legacy-eos/masterdata/`](legacy-eos/masterdata) 里还有 **EOS 平台的原始实现**
（`MasterDataReceiveServlet` / `MasterDataReceiveInterface` / `masterdata.namingsqlx`），
是这套主数据接口的"祖父版本"，读它能明白为什么字段名这么怪（`porgCode`、`orgPath`、`parentMgmtOrg` 都是 EOS 遗留）。

### 1.3 单体时代的 5 个硬伤

这 5 条是拆分的**真实理由**，不是"微服务比较时髦"。

| # | 硬伤 | 具体表现 | 后果 |
| --- | --- | --- | --- |
| 1 | **状态全在内存** | `DemoBpsGateway` 用 `ConcurrentHashMap` + `AtomicLong(1024)`；`DemoEmployeeDirectory` 用 `LinkedHashMap` 装了 5 条数据；`MasterDataStore` 用 4 个 `ConcurrentHashMap` + 3 个 `AtomicLong(100000)` | 进程一重启，通知状态、机构/员工/任职**全部消失**；只能单实例，多开就各存各的 |
| 2 | **账号映射缓存单机** | `YqtApiClient` 里 `Map<String,String> userCache` + `Map<String,Long> userCacheAt` | 每个实例各自调一次一轻通 `staff/list`；扩容后调用量线性涨 |
| 3 | **token 单机** | `YqtTokenService` 里 `volatile cachedToken/expireAt` | N 个实例各自换一次 token；一轻通侧只看得到一个 appKey 的频繁鉴权 |
| 4 | **数据库是达梦** | `dm-schema.sql` 用 `VARCHAR2/NUMBER/CREATE SEQUENCE/SYSDATE/ALTER TABLE ... ADD (...)` | 换环境要装达梦；本项目要求 MySQL 8 |
| 5 | **负载互相拖累** | 三类负载同进程共用 Tomcat 线程池 | 一次大模型超时/一批大报文落库，会拖住整条业务线程池 |

### 1.4 单体时代**不能动**的东西（业务契约）

这是全文最重要的一张表。**微服务改造可以换技术，但这些口径一个字都不能改**，否则对接方立刻失败。

| 契约 | 内容 | 违反的后果 |
| --- | --- | --- |
| `srcMsgId` 幂等键 | push / done / revoke 必须是**三个不同值**，形如 `YQT:TODO:{workId}:{taskId}:PUSH` | 一轻通当重复消息**静默丢弃**，接口还返回成功——查不出来 |
| `businessKey` | 三个动作必须**完全一致**，用 `{流程实例}_{工作项}` | 一轻通侧关联不上，待办变孤儿 |
| `esnData` | 必须是**对象**，不能是数组 | 回 `310071` / 400 |
| URL 里的 `&amp;` | OA 送的报文里是 HTML 转义，必须还原成 `&`（`cleanUrl`） | 跳转链接 404 |
| 账号映射失败不缓存 | 只缓存**成功**结果 | 现场事故：DNS 抖动把"查不到"锁定 12 小时 |
| 回调防回环 | 回写 BPS 待阅会再次触发 `afterConfirm`，用 ThreadLocal `suppressed` 抑制 | 无限回调 |
| 预警已读不回写 | `ALARM_READ_CONFIRM=false` | 与现场口径冲突 |
| 主数据返回结构 | `{"code":200,"msg":"接收成功","data":[{"code":"1000","isSuccess":true,"errorMsg":"操作成功"}]}` | 主数据平台判失败 |
| 单位解析不到不清空 | COALESCE 语义，保留原 `unitCode/unitName` | 一次失败把所有员工归属清空 |
| `USERID == LOGINNAME` | 同值，且 `USERID` 列宽 30 | 列宽超限报错 |

> **学习提示**：这些契约是"隐式契约"的活教材——改造时真正容易出事的不是框架，而是这类口径。
> 即使 app 层已经剥离，这套"先盘点契约、再动手拆"的方法仍然适用于任何迁移。
> 后文第 4 章的缓存铁律与第 16 章的踩坑总账里，有一部分条目正是从这张表演化出来的。

---

## 第 2 章 拆分决策：为什么是 2+9

### 2.1 拆分结果

工程分两层，端口也按层分段：**`808x` 平台、`818x` 学习台、`919x` 裸 TCP**。

**platform 层（可复用底座）**

| 模块 | 端口 | 职责 | Java 文件 | 行数 |
| --- | --- | --- | --- | --- |
| `platform-common` | — | 统一响应 `ApiResult`、两级缓存（Caffeine L1 + Redis L2）、`spring.factories` 自动装配 | 4 | 585 |
| `platform-gateway` | **8088** | 统一入口、9 条 `lb://` 路由、9 张静态页、短路径跳转白名单 | 3 | 251 |

**lab 层（学习台，每个模块讲透一个知识点）**

| 模块 | 端口 | 对应 JD 的哪条 | Java 文件 | 行数 |
| --- | --- | --- | --- | --- |
| `lab-redis` | **8184** | ⑤ Redis：key 设计/slot、Lua 原子性、pipeline、ZSET 延迟队列 | 7 | 1435 |
| `lab-mq` | **8185** | ⑤ 消息队列：Stream、消费组、积压、重试死信、幂等消费 | 9 | 2577 |
| `lab-distributed` | **8186** | ⑥ 分布式：幂等、租约+fencing、Saga、退避重试、熔断、服务发现、雪花 ID | 9 | 3009 |
| `lab-web` | **8187** | ⑥ HTTP/SSE：长轮询 vs SSE、背压、超时链路、Keep-Alive、线程池参数 | 11 | 3362 |
| `lab-spring` | **8188** | ② Spring 深水区：生命周期、DI、自动装配、设计模式实景、AOP、事务失效 | 25 | 3687 |
| `lab-ops` | **8189** | ⑦ 可观测：手写指标/链路/结构化日志/健康检查/JVM 自查 + 部署脚本 | 28 | 4853 |
| `lab-ai` | **8182** | ③ LLM 应用：Prompt、Tool Calling、多轮会话、四层防退化 | 10 | 1675 |
| `lab-auth` | **8181** | ⑤⑥ MySQL/Redis 实战 + ⑧ 契约文档：RBAC、会话、数据权限 | 30 | 3881 |
| `lab-netty` | **8183** + TCP 9198/9199 | ⑥ 网络编程：EventLoop、管线、ByteBuf 引用计数、blocking vs offloaded | 10 | 1838 |

**合计 152 个 Java 文件 / 27956 行**（main 146 / 27153，test 6 / 803；6 个测试类 42 个用例）。

**对外入口仍是 `http://localhost:8088`**——上游页面、脚本、浏览器书签都不需要改地址；
原来承载业务对外契约的那两个 app 模块已剥离，只有 lab 套件与网关在跑。

### 2.2 五个关键决策及其理由

#### 决策 1：按业务域拆，先证明"耦合为零"再动手

拆成 `controller / service / dao` 三个服务是反模式（每次改一个需求要动三个仓库）。
最早的三层版本是按"一轻通"和"主数据"两个天然业务域拆的，判断依据很硬：

> **`app-yqt` 里 17 个 java 文件，没有一行引用 `com.example.cloud.app.masterdata.*`。**
> 反过来 masterdata 也只引用自己。→ 天然可拆，不需要任何代码重构。

这是拆微服务最理想的情况：**先证明耦合为零，再动手**。反例就是硬拆一个高度内聚的模块，最后靠分布式事务擦屁股。

> **现在的 minimal 分支**：这两个业务域已整体剥离，只留 platform + lab。决策本身仍然成立——
> 剥离之后 `platform-common`（4 文件）、`platform-gateway`（3 文件）、9 个 lab 彼此独立编译，
> 任意一个都能单独 `mvn -pl` 构建，这正是"低耦合"的红利。

#### 决策 2：网关只做前缀透传，**不做 StripPrefix**

```yaml
# platform/platform-gateway/src/main/resources/application.yml:13
# 不做全局 StripPrefix：下游服务自己带着前缀，路径与单体时代完全一致
```

原因：单体时代的对外路径（如 `/auth/**`、`/redis/**`）和网关短路径是**两套约定**；
如果网关剥掉前缀，下游就得改 `@RequestMapping`，浏览器里直接访问服务的地址也会跟着变。

代价是网关配置里 9 条路由的 `Path` 谓词必须和下游控制器前缀一一对齐——见第 5 章的对齐表。

#### 决策 3：**网关绝不依赖 platform-common**

`platform-common` 的 pom 里有 `spring-boot-starter-web`（Servlet 栈）。
Spring Cloud Gateway 是 **WebFlux（Reactive）** 栈。
两者同时出现在 classpath，Spring Boot 会判定为 Servlet 应用，网关直接起不来。

```xml
<!-- platform/platform-gateway/pom.xml 的注释（精简） -->
<!-- 绝不能依赖 platform-common：网关是 WebFlux，公共库带 spring-boot-starter-web(Servlet)，
     同时出现会把容器顶掉 -->
```

**这就是"公共库"这类聚合模块的经典陷阱**：公共库一旦带了某个启动器，所有依赖它的模块都被污染。
正确做法是公共库只放**不绑栈**的东西（数据类、纯工具、Caffeine 这种纯函数库），
或者像这里一样——绑定栈的部分用 `@ConditionalOnClass` 做条件装配（见 4.4）。

#### 决策 4：AI 单独成服务，而不是塞进别的服务

| 维度 | 短接口（如 lab-auth 登录） | 批量接口（如 lab-ops 指标） | AI 对话 |
| --- | --- | --- | --- |
| 单次耗时 | 100ms 级 | 100ms–数秒（批量） | **1–30 秒** |
| 超时策略 | 短超时 + 重试 | 中长超时 | **超长超时（180s）+ 不重试** |
| 线程池特征 | 数量多、单次短 | 数量少、单次重 | 数量少、单次极长 |
| 失败语义 | 重试即可 | 逐条报失败 | 会"胡说"，要兜底 |

把 1–30 秒的大模型调用和 100ms 的本地接口放一个 Tomcat 线程池，最坏情况是：
AI 请求堆积占满 200 个线程 → 其它接口全部排队 → 上游（或浏览器）判超时。

拆分之后，AI 的超时配置、重试配置、线程池、甚至 JVM 都能独立调，互不影响。
在 minimal 分支里 lab-ai 还是独立的 `:8182`，网关单独给它 `response-timeout: 180000`（见 5.4），
它调用的"主数据"已改成**进程内样例数据**，不再依赖别的服务（见第 6 章）。

#### 决策 5：lab 层与 platform **完全隔离**

学习台本来可以直接塞进业务层。但拆开的收益很具体：

| 隔离点 | 如果混在一起会怎样 |
| --- | --- |
| **独立的 `@RequestMapping` 前缀**（`/redis`、`/mq`…） | 与平台层接口彻底分开，不会相互干扰路径匹配 |
| **独立的 `integrated.*` 配置前缀** | 学习台的参数（`integrated.redis-lab.*`、`integrated.netty.*`）不会混在一个命名空间 |
| **大部分不接数据库**（只有 lab-auth 一个接 MySQL） | 避免"MySQL 连不上就起不来"干扰实验；`lab-netty` 连 Redis 都不引 |
| **平台层只有 2 个模块** | 故障面小：网关崩了只是入口没了，9 个 lab 仍可直连 |

> 注意：minimal 分支里 9 个 lab 中有 8 个引了 `platform-common`（只有 `lab-netty` 不引），
> 所以"不引 platform-common"不再是隔离手段——`lab-netty` 不引是因为它只用 Netty + fastjson，保持最小依赖。
> lab 里除了 lab-auth 的 6 张表，其余都不碰 MySQL。
>
> 一句话：**lab 层是"随便改的"**。这个边界如果一开始不划清，
> 学习代码会慢慢渗进业务代码，最后谁也说不清哪段能删。

### 2.3 迁移映射表：原单体文件去哪了

读代码时最常问的问题。**"改了什么"这一列是学习重点**。
原单体里属于两条业务线的那部分文件（`Yqt*`、`MasterData*` 等）在 minimal 分支里已随 app 层一起剥离，
这里只列出**仍然存在于工程中**的映射；带 `(历史)` 的说明只出现在 `master` 分支：

| 单体原文件 | 现在的位置 | 改了什么 |
| --- | --- | --- |
| （无） | `platform/platform-common/**`（4 文件 585 行） | 全新：统一响应 + 两级缓存 |
| （无） | `platform/platform-gateway/**`（3 文件 251 行） | 全新：启动类 + 跳转 + lb 预热 |
| （无） | `lab/lab-ai/**`（10 文件 1675 行） | 全新：langchain4j 智能助手（minimal 改用进程内样例数据） |
| （无） | `lab/lab-auth/**`（30 文件 3881 行） | 全新：登录与 RBAC，见第 7 章 |
| （无） | `lab/lab-netty/**`（10 文件 1838 行） | 全新：Netty 学习实验台，见第 8 章 |
| （无） | `lab/lab-redis/**` … `lab/lab-ops/**` | 全新：其余六个 lab，见第 9–14 章 |
| 原单体 `Yqt*` / `MasterData*` 等 20 余个文件 | （历史）`master` 分支的 `app/app-yqt`、`app/app-masterdata` | 已随 app 层剥离；原代码见 `docs/legacy-monolith/`，原第 6、7 章已从本文删除 |

**这张表就是本文的骨架**：后面每一章都在展开其中几行。


---

## 第 3 章 工程底座：父 POM 与依赖治理

### 3.1 父 POM 的三层职责

`pom.xml`（164 行，root，`packaging=pom`）做三件事：

**(1) 版本统一**：`spring-cloud-dependencies:2021.0.5` + `spring-cloud-alibaba-dependencies:2021.0.5.0` 用 `import` 方式引入 BOM，
子模块写依赖**不写版本号**。

```xml
<dependencyManagement>
  <dependencies>
    <dependency>
      <groupId>org.springframework.cloud</groupId>
      <artifactId>spring-cloud-dependencies</artifactId>
      <version>${spring-cloud.version}</version>
      <type>pom</type><scope>import</scope>
    </dependency>
    ...
```

**(2) 内部模块管理**：`platform-common` 用 `${project.version}` 管理，子模块引用它也不写版本。

**(3) 构建插件固定**：

```xml
<!-- 本机离线仓库只完整缓存了 3.8.1 的依赖链，固定该版本 -->
<artifactId>maven-compiler-plugin</artifactId>
<version>3.8.1</version>
```

> **这里的教训是通用的**：`maven-compiler-plugin` 的版本不要交给 `spring-boot-starter-parent` 隐式决定，
> 显式固定能避免"换了网络环境/仓库镜像就构建不出来"。

### 3.2 版本选择的三条硬约束

| 组件 | 版本 | 约束来自哪里 |
| --- | --- | --- |
| Spring Boot | **2.7.18** | 原项目就是它，且是 **最后一个支持 Java 8 的 Boot 2.x** |
| Spring Cloud | **2021.0.5** | 与 Boot 2.7.x 唯一兼容的官方组合（2022.x 起要求 Boot 3） |
| Spring Cloud Alibaba | **2021.0.5.0** | 与 Spring Cloud 2021.0.5 对齐 |
| langchain4j | **0.35.0** | **最后一个支持 Java 8 的版本**（0.36.0 起 class major 升到 61 = Java 17） |
| Java | **1.8.0_144** | 运行环境是 `D:\Jdk\jdk1.8` |

**怎么验证一个 jar 支不支持 Java 8**（这个技巧要会）：读 jar 里第一个 `.class` 的第 7–8 字节（major version），52 = Java 8，61 = Java 17。

实测结果留档：

| langchain4j-core | major | 结论 |
| --- | --- | --- |
| 1.23.0（latest） | 61 | Java 17 |
| 1.0.1 | 61 | Java 17 |
| 0.36.2 | 61 | Java 17 |
| 0.36.0 | 61 | Java 17 |
| **0.35.0** | **52** | **Java 8 ✅** |
| 0.34.0 / 0.30.0 / 0.28.0 | 52 | Java 8 |

### 3.3 一个必须知道的构建坑：`-pl` 要配 `-am`

```bash
# ❌ 失败：Could not find artifact com.example.cloud:platform-common:jar:2.0.0
mvn -pl lab-auth package

# ✅ 正确：-am 会把依赖的上游模块一起构建
mvn -pl lab-auth -am package
```

原因：`platform-common` 从没被 `install` 到本地仓库，`-pl` 只构建指定模块，找不到依赖。
全量构建 `mvn clean package` 则不受影响（reactor 会自动排序）。

### 3.4 `spring.factories`：让别的模块拿到你的 `@Configuration`

Spring Boot **不会**自动扫描其它 jar 里的 `@Configuration`（扫描只针对启动类所在包及子包）。
`platform-common` 里的 `CacheAutoConfiguration` 在 `com.example.cloud.platform.common.cache` 包下，
而各 lab 的启动类在 `com.example.cloud.lab.*` 包下——**扫不到**。

解决办法（`platform/platform-common/src/main/resources/META-INF/spring.factories`，2 行）：

```properties
org.springframework.boot.autoconfigure.EnableAutoConfiguration=\
com.example.cloud.platform.common.cache.CacheAutoConfiguration
```

> **注意**：Boot 2.7 同时支持 `spring.factories` 和新的 `AutoConfiguration.imports`，
> 但本项目 Boot 2.7 + Cloud Alibaba 的组合下 `spring.factories` 稳定可用，就用了它。
> 升级到 Boot 3 时必须迁到 `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`。

---

## 第 4 章 platform-common：两级缓存是核心资产

这个模块 4 个文件 585 行，但它是**全项目唯一被多个服务共用的技术资产**（9 个 lab 里 8 个都依赖它），也是面试最容易被追问的部分。

```
platform/platform-common/src/main/java/com/example/cloud/platform/common/
├── api/ApiResult.java                    88 行   统一响应（只给内部接口用！）
└── cache/
    ├── CacheProperties.java              85 行   @ConfigurationProperties(prefix="integrated.cache")
    ├── TwoLevelCacheManager.java         195 行  ★ 核心：L1 Caffeine + L2 Redis
    └── CacheAutoConfiguration.java       105 行  条件装配 + 失效监听
```

### 4.1 `ApiResult`：为什么它不能用在对外接口上

`ApiResult<T>` 提供 `ok()/ok(T)/fail(String)/fail(int,String)`、`withService()`、`toMap()`（LinkedHashMap 保序）。

但类注释明确写了一条禁令：

> 原单体对外固定报文格式（`{"code":200,"msg":"接收成功","data":[...]}`、`{"code":"200","data":{"flag":0}}`）**不能**替换成本类，
> 本类只用于**内部接口**。

原因：`ApiResult` 的 `code` 是 **int**，而那两个外部系统要求 `"code":"200"`（字符串）或 `code:200` + `data` 数组里逐条 `{code,isSuccess,errorMsg}`。
**"统一响应格式"在对外集成场景中是伪需求**——对方的契约不能改。

实际使用处：9 个 lab 中 8 个都用它（只有 lab-netty 不用），`/ai/**`、`/auth/**`、`/redis/**` 等全是自家新造的内部接口。

### 4.2 读路径：`get(name, key, type, loader)`

```java
// TwoLevelCacheManager.java:72
public <V> V get(String name, String key, Class<V> type, Supplier<V> loader) {
    if (!props.isEnabled()) {
        return loader.get();                          // 总开关关 → 完全直查
    }
    Cache<String, Object> local = localCache(name);
    Object hit = local.getIfPresent(key);
    if (hit != null) {
        l1Hits.incrementAndGet();                     // ① L1 命中
        return cast(hit, type);
    }

    String redisKey = redisKey(name, key);
    if (useRedis()) {
        try {
            String json = redis.opsForValue().get(redisKey);
            if (json != null && json.length() > 0) {
                V value = JSON.parseObject(json, type);
                if (value != null) {
                    l2Hits.incrementAndGet();          // ② L2 命中
                    local.put(key, value);             //    回填 L1
                    return value;
                }
            }
        } catch (RuntimeException e) {
            log.warn("读 Redis 缓存失败，降级到本地/装载 …");   // Redis 挂了不影响业务
        }
    }

    loads.incrementAndGet();
    V value = loader.get();
    if (value == null) {
        misses.incrementAndGet();
        return null;                                   // ③ ★ 关键：null 不写缓存
    }
    put(name, key, value);
    return value;
}
```

**三个设计点**：

1. **"失败不缓存"是硬约束**（第 104–107 行）。类 Javadoc 记录了现场事故：
   原单体里一轻通账号映射查询失败（DNS 抖动）后把"查不到"缓存了 12 小时（TTL 720 分钟），
   期间所有该账号的待办推送全部失败，人工重启才恢复。
   → 现在的规则是：**`loader` 返回 `null` 就当"这次没查到"，两层都不写**。
2. **Redis 异常一律降级**，只 warn。缓存是加速器不是数据源，它挂了业务必须能跑（只是变慢）。
3. **TTL 按"缓存名"配置**，不是按 key。见 4.5。

### 4.3 写路径、失效路径、广播

| 方法 | 行为 |
| --- | --- |
| `put(name, key, value)` | 同时写 L1 与 L2（L2 带 TTL）。`value == null` 直接返回 |
| `evict(name, key)` | `local.invalidate` + `redis.delete` + **广播** `name\u0001key` |
| `evictAll(name)` | `local.invalidateAll` + `redis.keys(prefix+name+":*")` 批量删 + 广播 `name\u0001*` |
| `invalidateLocalOnly(name, key)` | 只在本地清；`key == "*"` 时 `invalidateAll` |

**为什么要广播**：4 个实例各有自己的 Caffeine。A 实例改了数据、清了 Redis，B/C/D 的 Caffeine 里还是旧值。
所以失效动作必须发到 Redis pub/sub 频道 `integrated:cache:evict`，所有实例收到后**只清本地、不再广播**（避免风暴）。

分隔符用的是 `\u0001`（控制字符）而不是 `:`，因为 `name` 和 `key` 里都可能出现 `:`（key 常是 URL 或 `auth:user:1001` 这种业务 ID）。

### 4.4 自动装配：三级条件保护

```java
// CacheAutoConfiguration.java
@Configuration(proxyBeanMethods = false)
@ConditionalOnClass({StringRedisTemplate.class})              // ① classpath 有 Redis 才装配
@EnableConfigurationProperties(CacheProperties.class)
@ConditionalOnProperty(prefix = "integrated.cache", name = "enabled",
                       havingValue = "true", matchIfMissing = true)   // ② 开关
```

三个 Bean：

| Bean | 作用 |
| --- | --- |
| `integratedStringRedisTemplate` | 专用的 `StringRedisTemplate`（不污染业务方默认的） |
| `twoLevelCacheManager` | 核心缓存管理器 |
| `cacheEvictListenerContainer` | `RedisMessageListenerContainer` 订阅 `evictTopic`，收到广播调 `invalidateLocalOnly` |

> **注意（曾被写反过）**：`RedisMessageListenerContainer` 在 Redis 连不上时**并不是**"后台重试、不阻断启动"——
> 它是 `SmartLifecycle`，refresh 最后一步同步 `start()` 连 Redis，连不上就抛异常把整个应用带崩。
> 这正是 4.8 要讲的两个真实缺陷；修好之后才做到"Redis 一挂，服务照常起来，只是失效广播降级"。

业务方注入用的是 `@Autowired(required = false)`：

```java
// lab-auth/.../service/OrgService.java（PermissionService 同款写法）
@Autowired(required = false)
private TwoLevelCacheManager cacheManager;
```

→ `integrated.cache.enabled=false` 时容器里没有这个 Bean，注入到 `null`，代码退化为"每次实时查"（`if (cacheManager == null)` 分支），**不需要改代码、不需要重启配置**。

### 4.5 配置样例与 TTL 决策

以 `lab/lab-auth/src/main/resources/application.yml` 为例（全工程只有它真的配了 `ttls`，其余 lab 只保留 `integrated.cache` 骨架）：

```yaml
integrated:
  cache:
    enabled: true
    redis-enabled: true
    key-prefix: "integrated:cache:"
    evict-topic: "integrated:cache:evict"
    local-max-size: 10000          # 每个 cache name 的 Caffeine 上限
    default-ttl-seconds: 300       # 兜底 TTL
    ttls:
      auth-user-bundle: 600        # 权限包 10 分钟；改权限时主动失效 + 踢会话，TTL 只是兜底
      auth-org-tree: 3600          # 单位树 1 小时；单位改动极少，任何写操作都会 evictAll
```

`CacheProperties.ttlOf(name)` 的三级回退：

```java
// CacheProperties.java:50
public long ttlOf(String name) {
    Long v = ttls.get(name);         // ① 精确匹配
    if (v != null && v > 0) return v;
    if (defaultTtlSeconds > 0) return defaultTtlSeconds;   // ② 默认值
    return 600;                                              // ③ 兜底
}
```

**TTL 为什么按 name 而不是按 key**：
缓存名的语义是"这类数据多久能接受一次陈旧"，是业务决策；key 是数据实例，让它决定 TTL 只会让配置爆炸。

### 4.6 两条铁律 + 一条推论（背下来）

| 规则 | 代码位置 | 为什么 |
| --- | --- | --- |
| **① loader 返回 null 不写缓存** | `TwoLevelCacheManager:104` | 不能把"临时查不到"锁成"不存在"（现场事故） |
| **② 写路径必须直读库，不能读缓存** | `lab-auth` 的 `OrgService` 写操作后 `evictAll(cacheOrgTree)` / `evictAll(cacheUserBundle)`，写时不读自己的缓存 | 写的时候如果读到旧缓存，会把错的 ORGID / 权限落库 |
| **③ 批量处理统一失效一次** | `OrgService.update` 等：先改库、最后统一 `evictAll`（逐条调 `evict` 的成本 = 每条一次 Redis 广播） | 逐条失效 = 每条一次 Redis 广播，几百条会打爆 Redis |

**推论**：`evictAll` 里用了 `redis.keys(pattern)`，在数据量大时是慢操作（O(N)）。
生产环境应该换成 `SCAN` 或维护一个 key 集合。这里因为机构/权限数据量有限暂时可接受——
**但改造成 `SCAN` 是很好的第一个练手任务**（见第 19 章练习 2）。

### 4.7 怎么证明缓存真的生效（可证伪的验证法）

不要只看"接口返回对了"——缓存没命中接口也会返回对。要看**计数器**。
minimal 分支里没有专门的 `/cache` 统计端点（原 app-yqt 才有），所以用 **日志 + Redis key 存活** 两条证据来验，
在 `lab-auth` 上做（它是唯一真正用它做业务缓存的 lab）：

```bash
# 0) 启动 lab-auth（run.bat auth 或 java -jar lab/lab-auth/target/lab-auth.jar）
#    日志里应出现：两级缓存初始化：Caffeine(L1, maxSize=10000) + Redis(L2, ...)
#                  缓存失效广播已订阅（topic 见 CacheProperties.evictTopic）。

# 1) L2 里出现 key：第一次访问单位树后
curl "http://localhost:8088/auth/orgs/tree" -H "Authorization: Bearer <token>"
redis-cli KEYS "integrated:cache:auth-org-tree:*"          # → 非空（L2 已写入）

# 2) 失效广播生效：改一次单位，再查 KEYS 应为空
curl -X PUT "http://localhost:8088/auth/orgs/1" -H "..." -d '{...}'
redis-cli KEYS "integrated:cache:auth-org-tree:*"          # → empty

# 3) 失效不误删：别的 key 空间不受影响
redis-cli KEYS "integrated:auth:token:*"                   # → 仍在（token 不被 evictAll 波及）

# 4) 失效广播有订阅者
redis-cli PUBSUB NUMSUB integrated:cache:evict             # → 1（一个 JVM 订阅了）
```

补充一个反例（原 app 的 `TwoLevelCacheManager` 统计接口做法，仍有参考价值）：如果 `integrated.cache.enabled=false`，
L2 一个 key 都不会出现，接口照样 200——说明"接口对"不等于"缓存对"。

### 4.8 ★★ Redis 挂掉时会发生什么（两个真实缺陷）

Redis 在本项目里只是**分布式缓存**。按设计它挂了应该退化成"只有本地缓存 + TTL 过期 + 直查数据库"——这条"优雅降级"曾经是假的。修它的过程踩了两个坑，第二个比第一个更隐蔽。

#### 4.8.1 缺陷一：Redis 连不上，服务全都起不来

早期 `CacheAutoConfiguration` 直接把 `RedisMessageListenerContainer` 作为 bean 返回，注释里想当然地写着"对连接失败是后台重试的、不会阻断启动"。实测恰恰相反：

```
WARN [main] o.s.b.w.s.c.AnnotationConfigServletWebServerApplicationContext
  - Exception encountered during context initialization - cancelling refresh attempt:
  org.springframework.context.ApplicationContextException: Failed to start bean 'cacheEvictListenerContainer';
  nested exception is org.springframework.data.redis.listener.adapter.RedisListenerExecutionFailedException:
  org.springframework.data.redis.RedisConnectionFailureException: Unable to connect to Redis;
  ... io.lettuce.core.RedisConnectionException: Unable to connect to 127.0.0.1:6399
ERROR [main] o.s.boot.SpringApplication - Application run failed
```

机制：`RedisMessageListenerContainer` 是 **`SmartLifecycle`**。Spring 在容器 refresh 的**最后一步**调所有生命周期 bean 的 `start()`，而它的 `start()` 会**同步**去连 Redis 并创建 `Subscriber`。连不上就抛异常 → `DefaultLifecycleProcessor` 让整个 refresh 失败 → 进程退出。这里没有"容错启动"开关，只能由调用方保证不抛。

**这个缺陷最坑的地方在验证方式**：启动瞬间端口确实监听上了、请求也 200，十几秒后进程才自杀。我第一轮测试就是"启动 → 立刻探一次 → 看到 200 → 判定没问题"，结论完全反了。改成**启动后 sleep 25 秒再探**（查进程是否还活着 + 端口是否还在监听），才暴露真相。

> 推广的教训：验证"某依赖缺失时服务能否启动"，探针时刻必须晚于**所有生命周期回调与后台重试**完成之后。测"能不能启动"和测"启动后能不能用"是两个不同的信号。

#### 4.8.2 缺陷二：第一版修法把跨实例失效广播彻底弄坏了

修缺陷一的方向是"让 `start()` 的异常不往上抛"。第一版做法是把容器包了一层 `SmartLifecycle` 外壳（bean 返回 guard 对象、由 guard 去 start 容器）。服务确实起来了，但 Redis **正常**的时候日志反而变成：

```
WARN [main] c.e.c.c.CacheAutoConfiguration$RedisListenerStartupGuard
  - 缓存失效广播订阅失败，本实例降级为仅本地缓存 + TTL 过期；Redis 恢复后需重启本服务才能重新订阅。
  topic=integrated:cache:evict, 原因=java.lang.IllegalStateException:
  Subscriber not created. Configure RedisConnectionFactory to create a Subscriber.
```

原因：容器实现了 `InitializingBean`，而 Spring 只在**bean 本身**是 `InitializingBean` 时才调它的 `afterPropertiesSet()`——创建 `Subscriber`、登记频道映射正好就在这一步。bean 被换成 guard 后，`afterPropertiesSet()` 再也不会被调用，于是 `subscriber == null`，`start()` 抛 `Subscriber not created`。

**后果比缺陷一更糟**：服务能启动、接口全 200、日志里只有一条 WARN 很容易被"启动成功"的喜悦忽略掉。但多实例部署时，A 实例 evict 掉的键，B 实例的 Caffeine 里永远是旧值，只能等 TTL 过期——**功能在单机测试下完全正常，上生产多实例才坏**。

这个坑的通用形态值得记住：**用"包装一个 Spring 生命周期 bean"的方式去改变它的启动行为，会同时丢掉它作为 `InitializingBean` / `DisposableBean` / `BeanNameAware` 等回调的身份**。只要容器/框架是通过这些接口回调来初始化的，"换成外壳"就是错的解法。

#### 4.8.3 最终修法：子类化，只重写 `start()`

`platform/platform-common/src/main/java/com/example/cloud/common/cache/CacheAutoConfiguration.java`：

```java
@Bean
@ConditionalOnMissingBean(name = "cacheEvictListenerContainer")
public RedisMessageListenerContainer cacheEvictListenerContainer(RedisConnectionFactory factory,
                                                                CacheProperties props,
                                                                final TwoLevelCacheManager manager) {
    // 关键：仍是 RedisMessageListenerContainer 类型（子类），不是包装对象
    RedisMessageListenerContainer container = new FailTolerantRedisMessageListenerContainer();
    container.setConnectionFactory(factory);
    container.addMessageListener((message, pattern) -> {
        String body = new String(message.getBody(), "UTF-8");
        int idx = body.indexOf('\u0001');
        if (idx > 0) {
            manager.invalidateLocalOnly(body.substring(0, idx), body.substring(idx + 1));
        }
    }, new ChannelTopic(props.getEvictTopic()));
    container.setRecoveryInterval(5000L);
    return container;
}

static class FailTolerantRedisMessageListenerContainer extends RedisMessageListenerContainer {
    @Override
    public void start() {
        try {
            super.start();
            log.info("缓存失效广播已订阅（topic 见 CacheProperties.evictTopic）。");
        } catch (Exception e) {
            // 关键：不往上抛。Redis 不可用只应降级，不该拦住整个应用启动。
            log.warn("缓存失效广播订阅失败，本实例降级为仅本地缓存 + TTL 过期；"
                    + "Redis 恢复后需重启本服务才能重新订阅。原因={}", e.toString());
        }
    }
}
```

子类方案同时满足两个约束：
1. bean 仍然是 `RedisMessageListenerContainer` 类型 → Spring 照常调 `afterPropertiesSet()` → `Subscriber` 正常创建 → 失效广播正常；
2. `start()` 的异常被吞掉 → refresh 不会失败 → 服务能启动。

**一条走不通的死路**（也实测过）：`RedisMessageListenerContainer` 在 spring-data-redis **2.7.18** 上**没有** `setAutoStartup(boolean)` 方法（`javap` 确认，报了"找不到符号 方法 setAutoStartup(boolean)"）。所以"容器 bean 保持原样 + 另一个 bean 负责 start"也做不到，只能是继承。

> 顺带一个找 jar 的坑：从本地仓库找 `spring-data-redis` 时 `Get-ChildItem -Recurse` 第一个命中的是 `1.6.6.RELEASE`（另一条依赖链带进来的），API 完全不同。`javap` 分析签名前先确认版本——真正用的是 `spring-data-redis\2.7.18\`。

#### 4.8.4 修完后的实测矩阵（双向验证）

每个服务用空闲高位端口另起 jar，`redis-ok` 连真 Redis、`redis-dead` 用 `--spring.redis.port=6399` 指向死端口，**启动后等 24 秒再探**（下表的 `ai` 指 lab-ai，`auth` 指 lab-auth）：

| 服务 | redis-ok | redis-dead |
| --- | --- | --- |
| ai（lab-ai） | alive / listen / 日志 `SUBSCRIBED` / ERROR=0 / HTTP 200 | alive / listen / 日志 `DEGRADED` / ERROR=0 / HTTP 200 |
| auth（lab-auth） | 同上 | 同上（另测登录 200、token 32 位、`perms=["*"]`，会话走 `localSessions` 兜底） |
| gateway（platform-gateway） | 完全不涉及（pom 里没有 `spring-boot-starter-data-redis`，日志里连"两级缓存初始化"都不出现） | 同左 |

实测只跑了这三行（`ai` / `auth` / `gateway`）。另外 8 个 lab **都依赖 `platform-common`、且 yml 里都把 `integrated.cache.enabled` 设为 `true`**，
所以它们共享同一个 `CacheAutoConfiguration`：修复前同样会踩 4.8.1 的坑，修复后走的是同一套子类化容器逻辑。
（`lab-netty` 是唯一不依赖 `platform-common` 的 lab —— 故意不引，所以没有两级缓存自动装配，也就不受 4.8 的影响；
`platform-gateway` 同样不依赖 `platform-common`。）
至于各自实验用到的 Redis 客户端（如 `StringRedisTemplate`），挂掉时的表现取决于各自的降级设计——
lab-mq 的 `/mq/state` 甚至在 Redis 挂了时仍返回 200，把错误放进 `data.redisError`。

两个方向的证据都有才算修好：**Redis 正常时必须出现"已订阅"**（证明缺陷二没回归），**Redis 挂了必须还能启动且 ERROR=0**（证明缺陷一没回归）。

---

## 第 5 章 platform-gateway：入口与一个框架级坑

3 个文件 251 行，但藏着全项目最"框架级"的一个坑。

```
platform/platform-gateway/src/main/java/com/example/cloud/platform/gateway/
├── GatewayApplication.java              启动类（@EnableDiscoveryClient）
├── HomeController.java                  / 、/rbac、/netty、/redis 与白名单短路径 → 302 跳转
└── config/LoadBalancerWarmup.java       98 行 ★ 启动时预热 lb 子上下文
```

### 5.1 路由表与"路径对齐"原则

网关 9 条路由 ↔ 下游控制器前缀，**必须严格对齐**（全部是 `lb://` 路由，没有静态 uri）：

| 路由 id | Path 谓词 | 下游服务 | 下游控制器 |
| --- | --- | --- | --- |
| `lab-auth` | `/auth/**` | lab-auth:8181 | 6 个控制器，前缀都在 `/auth` 下（清单见 7.9） |
| `lab-ai` | `/ai/**` | lab-ai:8182 | `AiController` `@RequestMapping("/ai")`（per-route 超时见 5.4） |
| `lab-netty` | `/netty/**` | lab-netty:8183 | `NettyController` `@RequestMapping("/netty")`（**只转发 HTTP 控制面；9198/9199 是裸 TCP，网关转不了**，见 8.2） |
| `lab-redis` | `/redis/**` | lab-redis:8184 | 多个 lab 控制器，前缀 `/redis` |
| `lab-mq` | `/mq/**` | lab-mq:8185 | 多个 lab 控制器，前缀 `/mq` |
| `lab-distributed` | `/dist/**` | lab-distributed:8186 | 多个 lab 控制器，前缀 `/dist` |
| `lab-web` | `/web/**` | lab-web:8187 | 多个 lab 控制器，前缀 `/web` |
| `lab-spring` | `/spring/**` | lab-spring:8188 | 多个 lab 控制器，前缀 `/spring` |
| `lab-ops` | `/ops/**` | lab-ops:8189 | 多个 lab 控制器，前缀 `/ops` |

**学到的通用规则**：网关不做 `StripPrefix` 时，"路由 Path" 与 "控制器 @RequestMapping" 是**两处必须同步维护的配置**。
新增一个服务时漏改任一处 → 404。这也是为什么 18.4 的"加一个新服务"清单第一步就是改网关 yml、最后才写控制器。

**加上 `HomeController` 的静态页**：网关 `static/` 下有 9 张页面（home / rbac / netty / redis / mq / dist / web / spring / ops），
`HomeController` 对 `/`、`/rbac`、`/netty`、`/redis` 显式 `302`，其余 5 个短路径（`/mq`、`/dist`、`/web`、`/spring`、`/ops`）和一个兜底
`@GetMapping("/{page:[a-z]+}")` 白名单匹配后 `302` 到 `/{page}.html`；**不在白名单 → 404**（例如 `/nope`）。
`/home` 也走白名单 → `/home.html`。

### 5.2 为什么短路径重定向放在网关

单体时代由 `PageController` 做 `GET /demo → redirect:/index.html`。拆分后静态资源统一搬到网关 `static/`（它要直接由网关对外提供），
所以重定向也一起搬进 `HomeController`。minimal 分支删掉了 `index.html` 与 `/demo` 这一对（演示台随 app 层一起走了），
现在只剩 9 张某模块的实验台页面 + `/` 首页，重定向逻辑反而更清楚了：

```java
// HomeController.java（节选）
private static final Set<String> PAGES = Set.of("home", "rbac", "netty", "redis", "mq", "dist", "web", "spring", "ops");

@GetMapping("/")
public ResponseEntity<Void> root() {
    return redirect("/home.html");
}

@GetMapping("/{page:[a-z]+}")
public ResponseEntity<Void> page(@PathVariable String page) {
    if (!PAGES.contains(page)) { throw new ResponseStatusException(HttpStatus.NOT_FOUND); }
    return redirect("/" + page + ".html");
}
```

**为什么用白名单而不是直接 `return redirect("/" + page + ".html")`**：后者等于把路径拼进 `Location`，
`page` 参数若允许任意字符串会变成开放重定向；白名单 + 正则只放 9 个小写单词，把注入面收窄到零。
这也是"短路径表就是白名单表"的原因——`tools/accept-final.js` 的 A 段逐个验证 10 个短路径 302 + `/nope` 404。

### 5.3 ★ 坑：网关重启后首批请求偶发 500

#### 现象

```
21:10:25.190 ERROR [reactor-http-nio-2] o.s.b.a.w.r.e.AbstractErrorWebExceptionHandler
  - [15f7693a-1]  500 Server Error for HTTP GET "/auth/state"
java.lang.IllegalStateException: block()/blockFirst()/blockLast() are blocking,
    which is not supported in thread reactor-http-nio-2
    at reactor.core.publisher.BlockingSingleSubscriber.blockingGet(BlockingSingleSubscriber.java:83)
    at org.springframework.cloud.gateway.filter.WeightCalculatorWebFilter.lambda$onApplicationEvent$0(WeightCalculatorWebFilter.java:133)
    at org.springframework.cloud.context.named.NamedContextFactory.createContext(NamedContextFactory.java:155)
    at org.springframework.cloud.gateway.filter.ReactiveLoadBalancerClientFilter.filter(ReactiveLoadBalancerClientFilter.java:114)
```

#### 定位过程（这段方法比结论更有价值）

1. 连续打 5 次 `/auth/state` 全部 200，ERROR 数量不再增长 → **不是每次都坏**。
2. 单独重启网关，立刻打第一次请求 → 200，**没复现**。
3. 换个思路：不猜，直接**抓时间线**。再重启一次，对比日志时间戳：

```
21:12:02.754  Netty started on port 8088            ← 端口已监听
21:12:05.153  ERROR ... 500 for GET "/auth/state"  ← 失败请求在这里
21:12:08.940  Started GatewayApplication in 20.227 seconds  ← 应用才刚启动完
```

**关键发现**：失败请求落在"Netty 已监听、Application 尚未 Started"的窗口里。
任何在启动窗口里打网关的客户端（脚本、监控、浏览器自动刷新）都会撞上这个窗口。

#### 根因

`lb://` 服务的负载均衡子上下文是 **`NamedContextFactory` 懒创建**的（第一次转发时才建）。
创建完会发布 `ContextRefreshedEvent` → `WeightCalculatorWebFilter.onApplicationEvent` 在事件回调里调 `Flux.blockLast()`。
如果这次创建发生在 **Netty 的 `reactor-http-nio-*` 线程**上，Reactor 禁止在事件循环线程里阻塞 → 抛 `IllegalStateException` → 500。

**这是 Spring Cloud Gateway 3.1.x 的框架内部顺序问题，不是本项目配置错。**

#### 修法：进程内预热，把"懒创建"提前到启动阶段

```java
// LoadBalancerWarmup.java（98 行，节选）
@Component
public class LoadBalancerWarmup implements SmartLifecycle {

    private static final int PHASE = Integer.MAX_VALUE - 2;   // ← 关键

    @Override public int getPhase() { return PHASE; }
    @Override public boolean isAutoStartup() { return true; }

    @Override
    public void start() {
        running = true;
        LoadBalancerClientFactory factory = loadBalancerClientFactory.getIfAvailable();
        if (factory == null) { log.warn("…跳过预热"); return; }
        for (RouteDefinition def : gatewayProperties.getRoutes()) {
            String serviceId = serviceIdOf(def.getUri());      // 只处理 lb:// scheme
            if (serviceId == null) continue;
            factory.getInstances(serviceId, ReactorServiceInstanceLoadBalancer.class);  // ← 强制建上下文
        }
    }
}
```

三个设计点：

1. **`getInstances(serviceId, ReactorServiceInstanceLoadBalancer.class)`** 会把子上下文创建出来，
   于是 `ContextRefreshedEvent` 在**启动线程**上发布，不在 NIO 线程上 → 不违反 Reactor 规则。
2. **`getPhase() = Integer.MAX_VALUE - 2`**：
   `WebServerStartStopLifecycle`（真正开始监听端口的那个）是 `Integer.MAX_VALUE - 1`。
   数字越小越先执行 → 预热**早于**端口监听 → 端口一开就再没有懒创建了。
   **这个 phase 值如果写错（比如用默认的 0），端口会先开，坑依然存在** —— 是最容易犯的错。
3. 任何异常只 warn 不抛：预热失败最多回到原来的偶发 500，不该让网关起不来。

#### 为什么不在 `run.bat` 里 curl 预热

那只是把 500 提前到脚本里、打到脚本自己身上。手工 `java -jar` 启动、或外部监控抢先请求，照样露 500。
**进程内解决才能覆盖所有启动方式。**

#### 可证伪的验证

```powershell
# 清日志 → 重启网关 → 端口一就绪立刻并发打 6 个请求
for ($i=1; $i -le 6; $i++) { Start-Job { Invoke-WebRequest http://127.0.0.1:8088/auth/state -UseBasicParsing } }
# 期望：6 个全 200，gateway.out.log 里 ERROR 计数 = 0
# 期望日志：9 条 "[GW-WARMUP] 已预热负载均衡上下文：route=…" + "预热结束：成功 9 个，失败 0 个。"
```

### 5.4 per-route 超时：为什么 AI 路由要单独放宽

```yaml
# application.yml（lab-ai 路由段）
# 大模型是秒级到十几秒的负载，首次调用还要等模型加载权重（实测 qwen2.5:1.5b 冷启动 29 秒）。
# 全局 response-timeout 是 300 秒；这里给 AI 单独收紧到 180 秒，也是 per-route metadata 的唯一用法示例。
- id: lab-ai
  uri: lb://lab-ai
  predicates:
    - Path=/ai/**
  metadata:
    connect-timeout: 5000
    response-timeout: 180000     # ← 单位毫秒，且只认 metadata
```

**两个容易踩的点**：

1. `per-route` 超时**只认 `metadata`**，写成 `filters` 或直接写在 route 下都无效。
2. **不能用命令行参数覆盖**：`--spring.cloud.gateway.routes[6].metadata.response-timeout=3000` 会启动失败，
   报 `Failed to bind properties under 'spring.cloud.gateway.routes' … were left unbound`。
   因为 `metadata` 是松散类型的 Map，Spring 无法从命令行做部分绑定。**只能改 yml**。

**怎么证明它真的生效**（可证伪验证，比"看起来正常"强得多）：
把 `response-timeout` 临时改成 `100` 重新打包重启 → `POST /ai/chat` 立即 504；
**同一时刻直连 `http://127.0.0.1:8182/ai/chat` 返回 200** → 证明是网关把它掐掉的，且配置生效。
验证完改回 `180000`。

---

## 第 6 章 lab-ai：langchain4j 智能助手

10 个 main 文件 1675 行 + 5 个测试类 678 行（共 20 个文件 2353 行，39 个用例）。**这是全项目技术含量最高、坑也最多的模块。**

### 6.1 为什么要引入 langchain4j（而不是手写 HTTP 调模型）

手写一次"带工具调用"的对话，最容易漏掉的一件事是：

> 模型返回 `tool_calls` → 你执行工具 → **必须把工具结果作为一条独立消息放回消息列表**，再问一次模型。

漏了这一步，表现就是：模型一直重复发起同一个工具调用，直到框架抛
`IllegalStateException: Something is wrong, exceeded 100 sequential tool executions`。

`AiServices` 把这个循环（以及 `@Tool` 注解解析、`ToolSpecification` 生成、`ChatMemory` 读写）都封装了。
代价是要理解它的约定——见 6.5 的四个坑。

### 6.2 四层装饰链：项目最有设计感的代码

```java
// AiConfig.java:57
@Bean
public ChatLanguageModel chatLanguageModel(AiProperties props) {
    return new ToolCallNudgeModel(new ToolCallTextRecoveryModel(buildDelegate(props)));
}

private ChatLanguageModel buildDelegate(AiProperties props) {
    // provider = mock  → MockChatModel（不联网，可测试）
    // provider = local → OpenAiChatModel(baseUrl=11434/v1, qwen2.5:1.5b, temperature=0)
    // provider = cloud → OpenAiChatModel(dashscope兼容模式, qwen-plus)
}
```

```
                 ┌──────────────────────────────────────┐
   用户提问  ───▶ │  ToolCallNudgeModel                  │  ← 外层：该查没查 → 强制重试1次 → 兜底文案
                 │   ┌──────────────────────────────────┐│
                 │   │  ToolCallTextRecoveryModel       ││  ← 内层：把写成文本的工具调用还原成真调用
                 │   │   ┌──────────────────────────┐   ││
                 │   │   │  MockChatModel           │   ││  ← 真实模型/Mock
                 │   │   │  或 OpenAiChatModel      │   ││
                 │   │   └──────────────────────────┘   ││
                 │   └──────────────────────────────────┘│
                 └──────────────────────────────────────┘
                            │
                            ▼
                   AiServices（工具循环 / ChatMemory / @Tool 解析）
                            │
                            ├──▶ MasterDataTools  ──▶ 进程内样例数据（单位/员工/任职，不连其它服务）
                            └──▶ RedisChatMemoryStore ──▶ Redis integrated:ai:memory:*
```

**为什么 Nudge 在外层、Recovery 在内层**：

Recovery 的职责是"模型**调了**工具但写成了文本"，它修好后返回的 `AiMessage` 里**有** `toolExecutionRequests`。
Nudge 的判定是"这次**有没有**发起工具调用"。如果 Nudge 在内层，它看到的还是"没调用"，会白重试一次。
放外层，它看到的是 Recovery 修好后的结果 → 已经调用了就不再干预。**顺序错了就是双重开销。**

### 6.3 `MockChatModel`：一个能测试的假模型

`provider=mock` 时用，特点：

1. **不联网**，所以 CI 里能跑、断网也能演示。
2. **`implements ChatLanguageModel` 且重写了带工具的重载**（见 6.6）。
3. 意图识别（`pickTool`，按"由具体到宽泛"排序）：

```java
// MockChatModel.java:127
private static String pickTool(String question) {
    // ① "多少/统计/几个"                      → summary
    // ② "员工/工号/在职/人员/哪些人/名单"      → findEmployee   ← 必须早于"单位"
    // ③ "单位/部门/机构/组织"                  → findOrg
}
```

**第 ② 条必须早于第 ③ 条**：问「财务部下面有哪些人」关键词里同时有"部门"和"有哪些人"，
主诉求是**人**。顺序错了会调 `findOrg` 然后答非所问。

4. **`toolResultAfter(messages, lastUserIndex)`**：只在"最后一条 UserMessage 之后"找工具结果。
   早期版本在整个消息列表里找，导致**把上一轮的工具结果当成这一轮的答案**（会话记忆里还留着上一轮的结果）。

### 6.4 `RedisChatMemoryStore`：会话记忆为什么放 Redis

`ChatMemoryStore` 是 langchain4j 的三个方法接口：

```java
List<ChatMessage> getMessages(Object memoryId);
void updateMessages(Object memoryId, List<ChatMessage> messages);
void deleteMessages(Object memoryId);
```

放 Redis 的理由：多实例共享同一会话（用户在哪个实例上继续对话都能接上），且 key 天然可 TTL。

| 项 | 值 |
| --- | --- |
| key 格式 | `integrated:ai:memory:{sessionId}` |
| TTL | 1800 秒 |
| 窗口大小 | `memory-max-messages: 20`（`MessageWindowChatMemory` 只留最近 20 条） |

序列化格式（`toJson` / `toMessage`，包内可见以便测试）：

```json
{"type":"user","text":"…"}
{"type":"ai","text":"…","toolRequests":[{"id":"call_xxx","name":"summary","arguments":"{}"}]}
{"type":"tool","id":"call_xxx","toolName":"summary","text":"当前主数据：…"}
{"type":"system","text":"…"}
```

### 6.5 ★★ 四个必须踩过的坑（这一段是本文最值钱的部分）

#### 坑 A：工具消息必须一起持久化，否则 100 次死循环

**现象**：

```json
{"code":500,"msg":"调用模型失败：Something is wrong, exceeded 100 sequential tool executions"}
```

**诊断方法**（值得学）：给 MockChatModel 的带工具重载加 debug 日志，打印消息类型序列：

```
[AI-MOCK] 第2参重载入参: tools=3 msgs=[SYSTEM USER]     ← 反复都是这个
[AI-MOCK] 第2参重载入参: tools=3 msgs=[SYSTEM USER]
… 15 次以上
```

**根因**：第一版 `RedisChatMemoryStore` 把 `ToolExecutionResultMessage` 和带 `toolExecutionRequests` 的 `AiMessage`
**过滤掉了**（当时注释写着"它们只是单轮中间态，回放反而会让模型误以为工具结果还在"）。

而 AiServices 的循环是：

```
模型返回 toolExecutionRequests
  → 框架执行工具
  → 把 ToolExecutionResultMessage 写进 ChatMemory   ← 这里被过滤掉了！
  → 再次调用模型（期望它看到工具结果后收尾）
  → 模型看不到结果 → 又发起同一个调用 → 循环 100 次 → 抛异常
```

**修法**：完整序列化四种消息类型（见 6.4）。
另外，真实 OpenAI 协议还要求 **tool 结果前面必须有对应的 assistant tool_calls 消息**，缺了会被服务端拒掉——
所以这两条必须**成对**存在。

#### 坑 B：`AiMessage.text()` 为 null 时读回崩溃，导致"每轮静默丢上下文"

**现象**：单元测试报 `java.lang.IllegalArgumentException: text cannot be null or blank`，
位置在 `AiMessage.from(text, list)`。

**这不是测试问题，是真实缺陷**：模型只回 `tool_calls` 不回文字时，`text()` 就是 `null`
（OpenAI 的 tool_calls 形态）。从 Redis 读回时 `AiMessage.from(null, list)` 直接抛异常，
被 `getMessages` 的 `catch` 吞成"空历史"→ **每轮对话都从零开始，而且日志只有一条 WARN**。

**运行期证据**（证明它当时正在静默触发）：

```
WARN … [AI] 读取会话记忆失败，本轮按空历史处理。key=integrated:ai:memory:t4，原因=text cannot be null or blank
```

**修法**：

```java
// RedisChatMemoryStore.toMessage()
if (hasToolRequests) {
    return isBlank(text) ? AiMessage.from(list)               // 只有工具请求
                         : AiMessage.from(text, list);        // 文字 + 工具请求
}
```

同时：user/system/无工具的 ai 消息在 text 为空时**返回 null 跳过该条**，而不是造一条空消息。

#### 坑 C：小参数模型把工具调用写成文本

**现象**（`temperature=0.3` 时，5 次里 4 次）：

```json
{"name": "findOrg", "arguments": {"codeOrName": "A2"}}
```

这段 JSON 直接出现在 `answer` 里，`messages=3`（没有工具结果）→ **工具根本没执行**。
HTTP 200、无异常日志、极难发现。

**三层修法**：

| 层 | 措施 | 效果 |
| --- | --- | --- |
| 采样参数 | `local.temperature: 0.3 → 0.0`（贪心解码） | 5/5 全部走工具 |
| 提示词 | system-prompt 硬性要求"必须先调工具、禁止编造" | 降低概率但不保证 |
| **代码兜底** | `ToolCallTextRecoveryModel` | 即使退化了也能救回来 |

`ToolCallTextRecoveryModel.recover()` 的三道门（每道都有明确理由）：

```java
// ① specs 为空 或 已有 toolExecutionRequests → 原样返回
// ② 最后一轮 UserMessage 之后已有 ToolExecutionResultMessage → 原样返回
//    （否则会和 AiServices 的工具循环叠成 100 次死循环）
// ③ parse(content.text(), specs) 成功 → 替换成真实调用
```

`parse()` 的安全设计：

- `firstJsonObject` 从每个 `{` 起用**带字符串/转义感知的括号配平**（`matchingBrace`）取片段，不靠正则。
- `name` 必须命中 `isKnownTool(name, specs)` —— **只还原本次真实下发过的工具名**，防幻觉出 `dropDatabase`。
- 整段 try/catch，失败只 warn 并原样放行。**兜底层绝不能把对话打成 500。**

#### 坑 D：多轮会话里"压根不调工具"，直接编数据

**现象**（同一会话第 2 轮）：

| 问题 | 首轮 | 第 2 轮 |
| --- | --- | --- |
| 「财务中心下面有哪些人？」 | ✅ 调工具，答"有 1 人赵六" | ❌ **不调工具**，答"有 3 人：工号 100001 张三、100002 李四、100003 王五" |

而库里真的只有赵六一人。**它编造了三名不存在的员工。**
同一句话在**隔离会话**里问，就能正常调工具 → 是历史消息诱导模型"照抄上一轮的答法"。
系统提示词追加"每轮必须重新调工具"也压不住（仍 4 轮只 2 轮调工具）。

**修法演进（这段"反直觉取舍"值得反复读）**：

| 版本 | `shouldNudge` 判定 | 结果 |
| --- | --- | --- |
| v1 | 没调工具 **且** 回答里带"找不到/无法" | ❌ 放过了**编造员工名单**（编造的回答看着更像真的，不含否认措辞） |
| v2 | 没调工具 **且** 是业务问题（不再要求否认措辞） | ✅ 抓住编造，但首次实测踩到下一个坑 |
| v3 | v2 + 两次都不调时**用固定兜底文案** | ✅ 最终方案 |

v2 实测出现的新问题：模型返回

```
"对不起，我刚才没有调用工具。我需要先调用 findOrg 查看单位信息。"
```

→ **模型的自言自语被当成回答返回给用户，把内部校验指令泄漏出去了。**

v3 的修法（`ToolCallNudgeModel`）：

```java
private static final String NUDGE = "【系统校验】你刚才没有调用任何工具就直接回答了。…只发起工具调用，不要输出任何文字解释。";
private static final String FALLBACK = "抱歉，我暂时没能查到相关的主数据，请稍后重试或换一种问法。";
private static final long RETRY_BUDGET_MS = 30000L;

// generate(messages, specs)：
//   first = delegate.generate(...)
//   if (!shouldNudge(...))            return first;
//   if (spent > RETRY_BUDGET_MS)      return fallback(first);        ← 冷启动保护
//   second = delegate.generate(retry with NUDGE)
//   if (second 有 toolExecutionRequests) return second;
//   return fallback(first);                                          ← 两次都不调 → 固定文案
// catch (Exception e) → log.warn + return fallback(first);           ← 兜底层不许 500
```

**为什么兜底文案不能是"重试的回答"也不能是"首次的回答"**：

- 返回重试的回答 → 会泄漏"我需要先调用 findOrg"这类内部机制。
- 返回首次的回答 → 可能是编造的（实测编出三名员工）。
- → **主数据系统宁可说"查不到"，也不给看着像真的假答案。**

`shouldNudge` 的四道门（`ToolCallNudgeModel.java:159`）：

```java
static boolean shouldNudge(messages, specs, resp) {
    // ① specs 非空 && resp/content 非空 && !content().hasToolExecutionRequests()
    // ② !hasToolResultAfterLastUser(messages)      ← 已查完在总结，别再逼它查
    // ③ looksLikeDataQuestion(lastUserText(messages))
    // ④ （v2 起删除了"必须带否认措辞"这道门）
}
```

`looksLikeDataQuestion`：

```java
// 关键词：单位/部门/机构/组织/员工/工号/人员/哪些人/什么人/名单/姓名/名字/任职/在职/登录名/多少/几个/统计
// 或 编码模式：C2 / E10 / A1 —— s.matches(".*(?<![A-Za-z0-9])[A-Za-z]{1,4}\\d{1,6}(?![A-Za-z0-9]).*")
```

**闲聊是被刻意保护的**：「你好」不含任何关键词、不含编码 → 不介入，正常寒暄。

#### 配套的配置调整

```yaml
# lab/lab-ai/src/main/resources/application.yml
integrated:
  ai:
    timeout-seconds: 180        # 与网关 per-route 180000 对齐（冷启动实测 29+ 秒）
    max-retries: 0              # ★ 框架层重试会和 Nudge 重试叠加成 3 倍耗时
    local:
      temperature: 0.0          # ★ 贪心解码，缓解坑 C
```

`max-retries: 0` 的推理：一次冷启动 29 秒 + Nudge 重试再来一次 ≈ 60 秒，如果框架层还重试 1 次 → 90 秒以上 → 必然超时。
**"重试"这件事只能有一个地方做**，否则指数放大。这里把重试收归到 Nudge（明确知道重试目的、只重试 1 次、有预算保护）。

### 6.6 自定义模型必须重写"带工具"的那个重载

`ChatLanguageModel` 接口里：

```java
Response<AiMessage> generate(List<ChatMessage> messages);                    // abstract
default Response<AiMessage> generate(List<ChatMessage> m, List<ToolSpecification> s) {
    throw new UnsupportedOperationException("Tools are currently not supported by this model");
}
```

**带工具的版本是 default 方法，默认就抛异常。**
所以自定义 `ChatLanguageModel` 实现（这里是 `MockChatModel`）如果不重写它，
**编译通过、启动正常、只有真正聊天时才失败**——是最难查的一类问题。

`MockChatModel.generate(messages, toolSpecifications)` 的逻辑：

```
① toolResultAfter(messages, lastUserIndex) 有结果 → 收尾返回
      "[mock:xxx] 已调用工具 <name>，结果是：<text>"
② 否则 pickTool 做意图识别 → availableToolName 校验（必须是本次下发清单里的）
③ 命中 → ToolExecutionRequest.builder().id("mock-xxxxxxxx").name(t).arguments(json).build()
         → AiMessage.from(requests)
④ 未命中 → 普通文本回答
```

### 6.7 5 个接口

| 方法 | 路径 | 作用 | 备注 |
| --- | --- | --- | --- |
| POST | `/ai/chat` | 对话 | body `{sessionId, question}` |
| POST | `/ai/tool` | **直连工具** | body `{tool, arg}`；不经模型 |
| GET | `/ai/session` | 查会话 | `sessionId`、`redisKey`、`messages`、`ttlSeconds`、`preview` |
| POST | `/ai/session/clear` | 清会话 | — |
| GET | `/ai/state` | 运行态 | `provider`、systemPrompt、超时、各 provider 配置（apiKey 只回 `apiKeySet`） |

**为什么把"验证链路"和"验证模型"拆成两个接口**（`/ai/tool` vs `/ai/chat`）：

> 模型不可用（关机、没网、限流）时，`/ai/tool` 仍能证明"服务是活的、工具本身是可用的"。
> 排查时能立刻分辨是**模型的问题**还是**服务的问题**。当然，在 minimal 分支里工具数据是进程内的，
> 所以 `/ai/tool` 连 Redis 都不依赖（除了 `/ai/session` 和 `/ai/chat` 的记忆要 Redis）。

### 6.8 5 个测试类 / 39 个用例：哪些规则被锁住了

| 测试类 | 用例数 | 锁住的规则 |
| --- | --- | --- |
| `RedisChatMemoryStoreSerializationTest` | 3 | 四种消息 JSON 往返不丢；`keyOf` 前缀；未知 type 跳过 |
| `MockChatModelTest` | 5 | 意图识别；本轮结果收尾；**上一轮结果不能当本轮答案**；意图优先级；闲聊不调工具 |
| `ToolCallNudgeModelTest` | 13 | shouldNudge 四道门；**编造数据必须介入**；两次不调 → 兜底文案；重试异常 → 兜底；闲聊不介入 |
| `ToolCallTextRecoveryModelTest` | 8 | 纯 JSON / markdown 围栏 / 字符串 arguments / 未下发工具名不还原 / 非法 JSON 不抛异常 |
| `MasterDataToolsTest` | 10 | 空入参列举全部；编码/名称/整句命中；**单字符不误命中**；tenures 是 Map 要按键累加；数据损坏/空态返回可读句子 |

```bash
mvn -pl lab-ai -am test
# Tests run: 39, Failures: 0, Errors: 0
```

**为什么这些必须有测试**：坑 A 的表现是运行期 100 次死循环，坑 B 的表现是"每轮静默丢上下文"，
坑 D 的表现是"编造员工名单"——三者都不会编译失败、不会启动失败，**只能靠测试和可证伪的验证锁住**。

### 6.9 另外两个"不报错但会坏"的坑

这两个坑的共同点：**编译通过、启动成功、日志无异常**，只有真正发一次请求才暴露。

#### 坑 E（历史，但仍值得背）：服务发现不生效 → `UnknownHostException`

> 这一条的代码在 minimal 分支里已经不存在了——`MasterDataTools` 改成进程内样例数据、`@LoadBalanced RestTemplate` 和
> `spring-cloud-starter-loadbalancer` 都从 `lab-ai` 的 pom 里删掉了。但**这个坑本身对任何 `@LoadBalanced RestTemplate` 服务都成立**，
> 特别是 `lab-distributed` 的 `DiscoveryLab`：它显式引了 `spring-cloud-starter-loadbalancer`，就为了 `LoadBalancerClient.choose()`。

当时第一次跑 `/ai/tool` 时返回：

```
统计主数据时出错：I/O error on GET request for
"http://app/app-masterdata/api/masterdata/orgs":
app-masterdata;
nested exception is java.net.UnknownHostException: app-masterdata
```

根因不是服务没注册（Nacos 里 `count` 是好的），而是 `lab/lab-ai/pom.xml` **漏了
`spring-cloud-starter-loadbalancer`**。缺它不会报"少 Bean"，而是运行期根本没有
`LoadBalancerInterceptor` 去把 `http://app/app-masterdata/...` 里的服务名换成实例地址，
于是 `RestTemplate` 拿服务名当域名做 DNS 查询，直接 `UnknownHostException`。

修法就是补依赖（`@LoadBalanced RestTemplate` 这时才真的有意义）：

```xml
<dependency>
    <groupId>org.springframework.cloud</groupId>
    <artifactId>spring-cloud-starter-loadbalancer</artifactId>
</dependency>
```

> **怎么快速分辨**：看到 `UnknownHostException: <服务名>` 就先去查这一条。
> 如果服务名在 Nacos 里能查到，那问题一定在调用方（依赖 / `@LoadBalanced` / 名字拼写），不在被调用方。

#### 坑 F：`tenures` 返回的是 Map，不是数组

`MasterDataTools.summary()` 第一版对 tenures 直接 `JSON.parseArray(...)`，报：

```
com.alibaba.fastjson.JSONObject cannot be cast to com.alibaba.fastjson.JSONArray
```

因为 tenures 的约定是**按员工工号为键**返回的 Map：

```json
{"E10": [{"rzCode":"R10", ...}], "E11": [{...}]}
```

修法是先 `parseObject` 再遍历 keySet 累加每组数组长度：

```java
JSONObject tenureMap = JSON.parseObject(json);
int total = 0;
for (String empCode : tenureMap.keySet()) {
    total += size(tenureMap.getJSONArray(empCode));   // size 内部判 null
}
```

这条已经写进 `MasterDataToolsTest` 的用例（10 个用例里有一个专门断言
`{"E10":[{...},{...}],"E11":[{...}]}` → "任职记录 3 条"），改了就要跑测试。
minimal 分支里 tenures 数据是 `SAMPLE_TENURES`（进程内字符串），但"Map 不是数组"这个数据结构本身没变。

---

## 第 7 章 lab-auth：登录与 RBAC

前 6 章讲的都是"怎么把一堆知识点按模块摆开"。这一章不一样：**这是一个完整的业务能力**——
原单体里根本没有"用户/单位/权限"这套东西（它假设调用方已经知道自己是谁）。

### 7.1 为什么需要一个独立的权限服务

本工程的对外入口有三类（学习台 9 张实验台页面、AI 对话、权限台），
一旦要做鉴权，它们都需要回答三个问题：

1. **你是谁**（认证）
2. **你能调哪些接口**（功能权限）
3. **你能看到哪些数据**（数据权限）

散落在每个服务里实现会立刻出问题：每个 lab 各写一套登录（lab-auth 一套、AI 对话又一套），
同一个登录态在别的服务里认不出来。所以抽成独立服务，其它服务将来通过
`Authorization: Bearer <token>` 统一认。

| 维度 | 值 |
| --- | --- |
| 模块 | `lab-auth`（第 3 个模块，lab 层第 1 个） |
| 端口 | **8181** |
| 库 | `integrated_cloud`（11 个模块里**唯一**带 datasource 的） |
| Java 文件 | 31 个 / 4006 行（含 1 个测试类 3 用例） |
| 依赖 | `platform-common`（两级缓存）、`spring-boot-starter-web`、`spring-boot-starter-jdbc`、`spring-security-crypto` |
| 网关路由 | `Path=/auth/**` → `lb://lab-auth` |
| 页面 | 网关静态资源 `static/rbac.html`，`/rbac` → 302 `/rbac.html` |

### 7.2 两个"不用什么"的决定

#### 决定 1：只引 `spring-security-crypto`，**不引** `spring-boot-starter-security`

这两个依赖只差一个单词，行为差一个数量级。

```xml
<!-- lab/lab-auth/pom.xml -->
<!-- 只取 BCryptPasswordEncoder。不引 spring-boot-starter-security：
     starter 会自动装配整条 Servlet 过滤器链（默认表单登录 / HTTP Basic / CSRF /
     requireAll），而本服务用的是自定义 AuthInterceptor。
     引进来必须再写一个 SecurityFilterChain 把它整条关掉，纯负收益。 -->
<dependency>
    <groupId>org.springframework.security</groupId>
    <artifactId>spring-security-crypto</artifactId>
</dependency>
```

判断依据很朴素：**你要的是它里面的一个工具类，还是它整套框架？**
只想要 `BCryptPasswordEncoder.matches(raw, hash)` 的话，`spring-security-crypto`
是独立的、无 servlet 依赖的纯算法包（只有 bcrypt/scrypt/argon2 的实现）。

引 spring-boot-starter-security 的后果是：所有 `/auth/**` 接口突然都要求登录，
且默认禁止 POST/PUT/DELETE（CSRF），必须写：

```java
// 引了 starter-security 才需要写这段——本项目不需要
@Bean
public SecurityFilterChain chain(HttpSecurity http) throws Exception {
    http.csrf().disable().formLogin().disable().httpBasic().disable()...;
    return http.build();
}
```

多写 20 行去关掉一个你本来就不想要的东西。

#### 决定 2：**不用 JWT**，用 Redis 随机会话串

```
integrated:auth:token:<32 位 hex>          -> SessionUser 的 JSON（TTL 7200 秒）
integrated:auth:token:user:<userId>        -> 反向索引，指向最近一次登录的 token
```

| | JWT | Redis 会话（本项目） |
| --- | --- | --- |
| 登出到底生效吗 | 不能——服务端不存状态，只能等过期 | **能**，`DEL` 立即失效 |
| 管理员改密码/停用 | 不能立即生效，要等自然过期 | **能**，删掉会话即可 |
| 密钥轮换 | 要设计多套密钥共存 | 不需要，根本没有签名密钥 |
| token 里有内容吗 | 有（payload 可解码，容易泄露信息） | 没有，就是个不透明随机串 |
| 水平扩展 | 天然无状态 | 需要共享 Redis（本项目本来就有） |

**这个账很好算**：JWT 的唯一优势是"无状态、不用查存储"，
而本项目已经有 Redis 了，查一次 4ms。用 4ms 换"能立刻踢人"是划算的。

具体实现见 `service/SessionService.java`（240 行）：

```java
public String create(SessionUser user) {
    String token = UUID.randomUUID().toString().replace("-", "");
    redis.opsForValue().set(keyOf(token), JSON.toJSONString(user),
            props.getTokenTtlSeconds(), TimeUnit.SECONDS);
    redis.opsForValue().set(reverseKey(user.userId), token,
            props.getTokenTtlSeconds(), TimeUnit.SECONDS);
    return token;   // Redis 不可用时降级到进程内 Map，见 localSessions
}
```

**`touch()` 有个细节**：不是每个请求都续期，而是剩余不足 TTL 一半才续。

```java
public void touch(String token, SessionUser user) {
    // 每个请求都写一次 Redis 就是给自己制造写热点：100 QPS 会变成 100 次写。
    // 只在剩余不足一半时才续期 —— 最坏情况是过期提前 TTL/2，代价可接受。
    long remain = ...;
    if (remain > props.getTokenTtlSeconds() * 1000L / 2) return;
    redis.expire(keyOf(token), props.getTokenTtlSeconds(), TimeUnit.SECONDS);
}
```

### 7.3 六张表与种子策略

```
auth_org          单位（树，冗余 ORG_PATH + ORG_LEVEL）
auth_user         用户（BCrypt 密码、失败计数、锁定时间）
auth_role         角色（含 DATA_SCOPE 四档）
auth_perm         权限点（MENU / BUTTON / API 三类，配置即代码）
auth_user_role    用户↔角色
auth_role_perm    角色↔权限
```

**种子的写法是三张表三种，各有原因**：

| 表 | 写法 | 为什么 |
| --- | --- | --- |
| `auth_perm` / `auth_role` / `auth_role_perm` | `ON DUPLICATE KEY UPDATE` | 权限点是**配置即代码**，改 schema 文件就该生效 |
| `auth_user` | **`INSERT IGNORE`** | 用户改过密码、被停用过的状态，**绝不能**被重启冲掉 |
| `auth_org` | `ON DUPLICATE KEY UPDATE` | 单位是基础数据，允许随部署修正 |

这条差异是踩过的：`ON DUPLICATE KEY UPDATE` 会把用户的 `PASSWORD` 覆盖回种子里的
BCrypt 串——运维改了密码，重启一次服务就变回去了。改成 `INSERT IGNORE` 后
"已存在就不动"。

**种子账号**（密码都是 BCrypt 落库，明文见 README）：

| 账号 | 角色 | 数据范围 | 能干什么 |
| --- | --- | --- | --- |
| `admin` | SUPER_ADMIN | ALL | 全部数据、全部功能 |
| `hequn` | ORG_ADMIN | ORG_TREE | 本单位及下级 |
| `zhangsan` | ORG_ADMIN | ORG_TREE | 同上 |
| `wangwu` | AUDITOR | ALL | 全部数据只读（能看不能改） |
| `zhaoliu` / `lisi` | USER | SELF | 仅本人 |

### 7.4 权限判定的三层

```
① 认证       AuthInterceptor：解析 token → 查 Redis → 得到 SessionUser
② 功能权限   @RequiresPerm({"user:add"})：any-of 匹配，命中一个即放行
③ 数据权限   UserService.visibleOrgIds(viewer)：把范围翻译成 orgId 列表，拼进 SQL
```

#### ② 功能权限：注解式 any-of

```java
// web/UserController.java
@PostMapping
@RequiresPerm({"user:add"})
public ApiResult<Object> create(@RequestBody(required = false) String body) { ... }
```

**为什么是 any-of 而不是 all-of**：一个接口可能被多种角色使用
（`GET /auth/perms` 就同时被"角色管理"和"给用户分配角色"两个场景需要）：

```java
@GetMapping
@RequiresPerm({"role:list", "role:assignPerm", "user:list"})   // 命中任一即可
public ApiResult<Object> all() { ... }
```

`check()` 的日志是排查权限问题最快的入口：

```
[AUTH] 权限不足：userId=2, username=hequn, path=/auth/roles, 需要=role:list
```

#### ③ 数据权限：把范围翻译成 SQL 条件

`PermissionService.load(userId)` 把角色的 `DATA_SCOPE` 摊平成具体的 `orgScopeIds`：

| DATA_SCOPE | 含义 | 摊平成什么 |
| --- | --- | --- |
| `ALL` | 全部数据 | `allIds()`（当前所有单位） |
| `ORG_TREE` | 本单位及下级 | `subtreeIds(org.orgPath)` —— 用 `ORG_PATH` 前缀匹配，**不是递归** |
| `ORG` | 仅本单位 | 单元素列表 |
| `SELF` | 仅本人 | 空列表 + `selfOnly=true` |

多角色时**取最宽**的（`SCOPE_ORDER = {ALL, ORG_TREE, ORG, SELF}` 里取 index 最小的）。

**这里有一条必须记住的防御**：

```java
// service/PermissionService.java:load()
if ("ORG_TREE".equals(scope) || "ORG".equals(scope)) {
    if (org == null) {
        // 声明了"本单位"却没分配单位 —— 退化成"仅本人"，绝不放开成"全部"。
        // 反过来写（默认全部）就是一个静默的越权：数据配错了反而看得更多。
        set.selfOnly = true;
        set.orgScopeIds = new ArrayList<Long>();
    }
}
```

对应的 SQL 层防御在 `store/AuthStore.java` 的 `userWhere`：

```java
private String userWhere(String keyword, List<Long> orgIds, List<Object> args) {
    // ...
    if (orgIds != null) {
        if (orgIds.isEmpty()) {
            sb.append(" AND 1 = 0 ");   // 空列表 = 什么都看不到
            // 绝不能退化成"不限制"，那是典型的数据越权
        } else {
            sb.append(" AND u.ORG_ID IN (").append(placeholders(orgIds.size())).append(") ");
        }
    }
}
```

**为什么 `orgIds == null` 和 `orgIds.isEmpty()` 语义不同**：
`null` 是"我是超管，不加限制"；空列表是"我的范围里一个单位都没有"。
两者写反 → 要么超管看不到数据，要么普通用户看到全库。

### 7.5 ★ 权限变更怎么做到"立即生效但不踢人"

这是本项目**最值得讲的一个缺陷**，因为它一开始写对了需求、写错了实现。

#### 错误的写法（第一版）

`SessionUser` 里带着完整的权限包（`perms` / `dataScope` / `orgScopeIds`），
所以"改权限后怎么让新权限生效"的第一反应是：**把会话清掉，让他重新登录**。

```java
// 第一版 RoleService.assignPerms（已删除）
store.replaceRolePerms(roleId, valid);
permissionService.evictAll();
kickAllHolders(roleId, "角色权限变更");     // ← 把持有该角色的用户全部踢下线

private void kickAllHolders(long roleId, String reason) {
    for (Long uid : store.userIdsOfRole(roleId)) {
        sessionService.removeAllOf(uid.longValue());
    }
}
```

**实测后果**（这是真跑出来的，不是推演）：

```
管理员 PUT /auth/roles/1000/perms {permIds:[11,1]}   -> 200
该角色下的用户用【旧 token】立刻访问 GET /auth/me   -> 401 未登录或会话已过期，请重新登录
```

一个单位管理员一天改十次权限，就等于把部门里的人踢下线十次。
更糟的是**踢不干净**：`removeAllOf` 靠反向索引只记得"最近一次登录"的 token，
用户在手机 + 电脑 + 两个浏览器标签页上登录时，只能踢掉最后登录的那一个，
其余会话带着旧权限继续跑——**既不彻底又很粗暴**。

#### 正确的写法（现在的实现）

关键洞察：**会话里不该存权威权限，只存身份**。

```java
// support/AuthInterceptor.java:preHandle()  —— 每个请求都拿最新权限包
sessionService.touch(token, user);
try {
    PermissionSet fresh = permissionService.resolve(user.userId);   // L1 命中 = 一次内存查表
    if (fresh != null) {
        user.perm = fresh;    // 用最新覆盖会话里的快照
    }
} catch (RuntimeException e) {
    // 降级：解析失败时退回会话快照，总比 500 好
    log.warn("[AUTH] 权限包解析失败，本次请求退化为使用会话快照：userId={}, 原因={}",
            user.userId, e.getMessage());
}
```

`RoleService` 侧只做一件事：**失效缓存，不碰会话**。

```java
// 现在的 RoleService.assignPerms
store.replaceRolePerms(roleId, valid);
permissionService.evictAll();     // 只清缓存。下一个请求会自动 resolve 出新的权限包
return detail(roleId);
```

`kickAllHolders` 方法整个删掉了，`RoleService` 连 `SessionService` 依赖都不需要了。

#### 改完的实测对比

| 场景 | 第一版 | 现在 |
| --- | --- | --- |
| 给角色加权限后，持旧 token 访问 | **401**（被踢） | **200** 且立刻有新权限 |
| 收回权限后，持旧 token 访问 | 401 | **403**（权限不足，会话还在） |
| `GET /auth/me` 全过程 | 401 | 全程 **200** |
| 多标签页 | 只踢得掉最近一个 | 全部立即生效，一个都不用踢 |

**这条经验可以推广**：会话里该存的是"你是谁"（身份，变化慢），
不该存"你能干什么"（权限，变化快）。权限判定每次都去权威来源查，
而权威来源外面套着两级缓存——**"每次查"和"性能"并不冲突**。

#### 什么时候才应该真踢人

只有**凭证失效**这一类，才必须删会话：

| 动作 | 踢不踢 | 理由 |
| --- | --- | --- |
| 改自己的密码 | 踢（含当前会话） | 密码变了，旧会话的合法性存疑 |
| 管理员重置他人密码 | 踢 | 同上 |
| 停用账号 | 踢 | 拦截器每次也要检查 `status`，但删了更干净 |
| 删除账号 | 踢 | 会话指向的用户已经不存在 |
| **改角色 / 改权限 / 改单位** | **不踢** | 权限在下一个请求就算出来了 |

### 7.6 ★★ 一个"从来没生效过"的防护：登录失败计数被事务回滚

这个缺陷比 9.5 更隐蔽，因为**代码看起来完全正确**。

#### 现象

连续 3 次错误密码登录 `wangwu`：

```
HTTP 401  用户名或密码错误（还可尝试 4 次）
HTTP 401  用户名或密码错误（还可尝试 4 次）    ← 注意：还是 4 次
HTTP 401  用户名或密码错误（还可尝试 4 次）
```

提示永远是"还可尝试 4 次"。查库：

```sql
SELECT username, LOGIN_FAIL_COUNT, LOCK_UNTIL FROM auth_user WHERE username='wangwu';
-- wangwu | 0 | NULL        ← 一次都没涨
```

→ **"连续输错 5 次锁定 15 分钟"这道暴力破解防护，从来没生效过。**

#### 根因

```java
// 第一版 AuthService.login（错误写法）
@Transactional(rollbackFor = Exception.class)     // ← 这一行是元凶
public Map<String, Object> login(JSONObject body, String ip) {
    // ...
    if (!passwordEncoder.matches(raw, user.password)) {
        int fails = user.loginFailCount + 1;
        if (fails >= props.getMaxFailCount()) {
            store.lockUser(user.userId, until);       // 写库
            throw ApiException.forbidden("密码错误次数过多，账号已锁定");
        }
        store.increaseFailCount(user.userId);         // 写库
        throw ApiException.unauthorized("用户名或密码错误（还可尝试 N 次）");
        //    ↑ 抛的是 RuntimeException
    }
}
```

`@Transactional(rollbackFor = Exception.class)` 的语义是"出现任何异常就回滚整笔事务"。
而"密码错误"这条路径**必然抛异常**（`ApiException extends RuntimeException`）——
于是事务管理器看到异常，把刚才那次 `increaseFailCount` 的 UPDATE **回滚掉了**。

**这是一个通用的陷阱**：在事务里"先写审计/计数、再抛业务异常"，
如果要靠这个计数做限流/锁定，它永远涨不上去。同类还会出现在
"记录登录失败次数""记录接口调用次数""写操作日志后校验失败"等场景。

#### 修法

`login` 上的 `@Transactional` **直接删掉**：

```java
// 现在的 AuthService.login
// 不加 @Transactional：失败计数/锁定必须落库，而密码错误分支是"写完再抛异常"，
// 事务会把计数回滚掉（实测连续错 3 次，LOGIN_FAIL_COUNT 一直是 0）。
// 本方法的每条写路径都是单条 SQL，自动提交即可，本来也不需要事务。
public Map<String, Object> login(JSONObject body, String ip) { ... }
```

判断标准：**这个方法里的多条写操作是否必须同生共死？**
- 是（比如"扣库存 + 记订单"）→ 要事务，但要把"抛异常前必须保留的写"挪到事务外或 `REQUIRES_NEW`
- 否（本项目每条都是单条 SQL）→ 不要事务

#### 改完的实测（完整锁定流程）

| 第几次 | HTTP | 提示 | 库里状态 |
| --- | --- | --- | --- |
| 1 | 401 | 还可尝试 4 次 | `1 \| NULL` |
| 2 | 401 | 还可尝试 3 次 | `2 \| NULL` |
| 3 | 401 | 还可尝试 2 次 | `3 \| NULL` |
| 4 | 401 | 还可尝试 1 次 | `4 \| NULL` |
| 5 | **403** | 密码错误次数过多，账号已锁定 15 分钟 | `0 \| 2026-11-16 19:03:19` |
| 6 | **403** | 账号因多次密码错误已被锁定，15 分钟后再试 | 不变 |
| 5 之后用**正确**密码 | **403** | 账号因多次密码错误已被锁定，15 分钟后再试 | ← 锁定期内正确密码也拒绝，符合预期 |

`LOCK_UNTIL` 到期后自动恢复（不需要定时任务，每次登录比较当前时间即可）。
锁定成功时 `LOGIN_FAIL_COUNT` 归零、只留 `LOCK_UNTIL`，这样"解锁后从 0 开始再数"。

### 7.7 组织树：为什么冗余 ORG_PATH，以及环检测

`auth_org` 有两个冗余字段：

```sql
ORG_PATH  VARCHAR(500) DEFAULT '.'     -- 形如 .1.5.6.（根到自己，含两端点）
ORG_LEVEL INT DEFAULT 1                -- 1 = 根
```

**好处**：查"本单位及下级"不需要递归 CTE，一条前缀匹配就够：

```java
// service/OrgService.java
public List<Long> subtreeIds(String orgPath) {
    // 用 ORG_PATH 前缀匹配代替递归：一个单位的所有下级，其 ORG_PATH 都以它的路径开头
    for (OrgNode n : flat()) {
        if (n.orgPath != null && n.orgPath.startsWith(orgPath)) ids.add(n.orgId);
    }
    return ids;
}
```

**代价**：移动单位时必须重建整棵子树的路径。

```java
private int recomputeSubtree(String oldPrefix, String newPrefix, int newSelfLevel) {
    for (OrgNode n : store.allOrgs()) {
        if (n.orgPath != null && n.orgPath.startsWith(oldPrefix)) {
            String np = newPrefix + n.orgPath.substring(oldPrefix.length());
            int nl = Math.max(1, n.orgLevel + (newSelfLevel - selfLevel));
            store.updateOrgPath(n.orgId, np, nl);
        }
    }
}
```

#### ★ 环检测：不做这一步树会变环

把"A 挂到 A 自己的子孙下面"会让路径自指，之后所有前缀匹配都变成死循环。

```java
// service/OrgService.java:update()
String childPath  = old.orgPath == null ? "" : old.orgPath;
String parentPath = newParent.orgPath == null ? "" : newParent.orgPath;
if (parentPath.startsWith(childPath)) {
    throw ApiException.badRequest("不能把单位[" + old.orgName + "]移动到它自己的下级["
            + newParent.orgName + "]");
}
```

实测：

```
PUT /auth/orgs/1 {parentId: 5}
-> HTTP 400  不能把单位[一轻控股集团有限公司]移动到它自己的下级[数字科技公司]
```

同时 `porgCode == code`（自己指向自己）会被当成"顶级单位"，`parentOrgId` 置 null——
自环输入在"当成顶级"与"直接 400"之间做了区分：存量脏数据容错，新移动拒绝。

#### 删除保护

```
DELETE /auth/orgs/5   -> 409  该单位下还有 2 个下级单位
DELETE /auth/orgs/1   -> 409  该单位下还有 4 个下级单位
```

**不级联删**是刻意的：单位下有用户时级联删会把用户变成孤岛，
而"孤儿用户"在一次数据订正之后就再也找不回来了。让运维先手工处理。

#### ★★ 缓存里的对象不能直接改写：一个"跑一次就变味"的缺陷

这是验收阶段抓到的最后一个缺陷，也是最隐蔽的一个：**它不抛异常、日志干净、
单看任何一个接口的响应都完全正确**，只有"先调 A 再调 B"才暴露。

现象：

```
① GET /auth/orgs        -> 6 条扁平记录，children 全是 null   ✓
② GET /auth/orgs/tree   -> 1 个根 + 4 个子节点                 ✓
③ GET /auth/orgs        -> 6 条，但根节点带着 children 数组    ✗ 变味了
```

而且第 ③ 步的"变味"会一直持续到缓存过期（`auth-org-tree` 的 TTL 是 3600 秒）
或发生任何单位写操作触发失效，中间每一次前端下拉框都会拿到带 `children` 的节点。

**根因**：`OrgService.flat()` 的返回值来自两级缓存，L1（Caffeine）返回的是
**同一批对象实例**，不是每次新造的。而早期的 `nestedTree()` 直接在这些实例上挂子节点：

```java
// 早期实现（错误）
public List<OrgNode> nestedTree() {
    List<OrgNode> all = flat();          // ← 这些 OrgNode 就是缓存里持有的实例
    for (OrgNode n : all) {
        n.children = null;               // ← 直接改缓存对象
        byId.put(n.orgId, n);
    }
    ...
    parent.childrenOrEmpty().add(n);     // ← 把子节点挂到了缓存对象上
}
```

**修法**：先在缓存对象上做浅拷贝，再在副本之间连父子关系，缓存里的原对象一个都不碰。

```java
// model/OrgNode.java —— 只复制业务字段，children 恒为 null
public OrgNode copyWithoutChildren() {
    OrgNode n = new OrgNode();
    n.orgId = orgId; n.orgCode = orgCode; n.orgName = orgName;
    n.parentId = parentId; n.orgPath = orgPath; n.orgLevel = orgLevel;
    n.orgType = orgType; n.leaderUserId = leaderUserId;
    n.sortNo = sortNo; n.status = status; n.remark = remark;
    n.children = null;
    return n;
}

// service/OrgService.java
public List<OrgNode> nestedTree() {
    List<OrgNode> all = flat();
    Map<Long, OrgNode> byId = new LinkedHashMap<Long, OrgNode>();
    List<OrgNode> roots = new ArrayList<OrgNode>();
    for (OrgNode src : all) {                        // 第一遍：全部复制
        OrgNode n = src.copyWithoutChildren();
        byId.put(Long.valueOf(n.orgId), n);
    }
    for (OrgNode n : byId.values()) {                 // 第二遍：在副本之间连
        if (n.parentId == null) { roots.add(n); continue; }
        OrgNode parent = byId.get(n.parentId);
        if (parent == null) { roots.add(n); }         // 脏数据当根显示
        else { parent.childrenOrEmpty().add(n); }
    }
    return roots;
}
```

**为什么一定要写成单元测试**：这类缺陷在手工点页面时，"先看单位树、再看用户列表"
的顺序恰恰是正常操作流程，很容易被当成"页面缓存"或"浏览器行为"糊过去。
测试把 `store.allOrgs()` 用 Mockito 固定返回**同一个 List 实例**——这正是缓存命中时的真实语义——
于是"扁平接口在树形调用后仍必须扁平"就成了一条可断言的不变量。

```java
// src/test/java/com/example/cloud/auth/service/OrgServiceTreeIsolationTest.java
List<OrgNode> shared = sampleOrgs();
when(store.allOrgs()).thenReturn(shared);     // 每次都返回同一批对象，模拟缓存
OrgService service = new OrgService(store, new AuthProperties());

service.nestedTree();                          // 先调树形
for (OrgNode n : service.flat()) {
    assertNull(n.children, "树形调用不应污染缓存里的节点");   // 再验扁平
}
```

**可证伪性**：把 `nestedTree()` 临时改回旧写法重跑，测试准确失败 2 个：

```
[ERROR] Tests run: 3, Failures: 2
  树形调用不应污染缓存里的节点，orgId=1 却带了 children
      ==> expected: <null> but was: <[OrgNode@460ebd80, OrgNode@6f3c660a]>
  树形接口必须返回副本，不能直接返回缓存里的实例，orgId=1
      ==> expected: <true> but was: <false>
```

改回修复版后 3 个用例全绿。**先把测试写成"在缺陷存在时会红"的状态**，
这条规则才算真的被锁住，否则测试只是给现有实现背书。

**可推广的规则**：**从缓存里取出来的对象，要么当只读用，要么先复制。**
两级缓存（Caffeine L1 + Redis L2）尤其危险——L1 存的是堆内引用，
任何"我在返回值上顺手改个字段"的写法都会静默改写缓存；
而 Redis L2 存的是 JSON 字符串，每次反序列化都是新对象，
所以同一个方法在 L1 命中时出问题、L2 命中时不出问题——
这类"看命中层级决定行为"的缺陷，日志和监控都发现不了。

### 7.8 前端契约：rbac.html 怎么跟后端对齐

页面是网关的静态资源（`platform/platform-gateway/src/main/resources/static/rbac.html`），
接口走 `/auth/**` 转到 8181。**页面本身不含任何业务逻辑**，只做两件事：

1. 调接口、渲染
2. **按 perms 控制按钮显隐（仅界面友好）**

```javascript
// rbac.html 内联脚本
function hasPerm(code) {
    if (!code) return true;
    var perms = (state.user && state.user.perms) || [];
    for (var i = 0; i < perms.length; i++) {
        if (perms[i] === '*' || perms[i] === code) return true;   // 超管通配符
    }
    return false;
}
// 注释原文：前端隐藏只是界面友好，真正的权限校验在服务端拦截器里，不要把它当成安全边界
```

**按钮用的权限码必须与后端 `@RequiresPerm` 逐字一致**，这是最容易出错的对齐点：

| 按钮 | 前端 `data-perm` | 后端注解 |
| --- | --- | --- |
| 新增用户 | `user:add` | `@RequiresPerm({"user:add"})` |
| 重置密码 | `user:resetPwd` | `@RequiresPerm({"user:resetPwd"})` |
| 分配角色 | `user:assignRole` | `@RequiresPerm({"user:assignRole"})` |
| 分配权限 | `role:assignPerm` | `@RequiresPerm({"role:assignPerm"})` |

**坑**：这里曾经出过一次"看起来能用但部分按钮消失"的问题——
页面按"资源:动作"推断编码，给同一动作写了候选数组
（`['user:assign-role','user:assignRole','user:roles']` 之类），
结果后端的真实码是驼峰 `user:assignRole`，候选里恰好没有它，
于是**非超管用户（perms 里没有 `*`）看不到"分配角色"按钮，而超管一切正常**。
超管因为 `perms` 是 `["*"]`，无论写什么码都通过，把问题完全掩盖了。

→ **验证前端权限映射时，必须用非超管账号登录**，这是唯一能暴露问题的方式。

#### 页面与服务端的字段契约（75 项逐条核对通过）

| 接口 | 页面读取的关键字段 |
| --- | --- |
| `POST /auth/login` | `data.token`、`data.expireAt`、`data.user.{userId,username,realName,orgId,orgName,email,mobile,status,roles,perms,dataScope,dataScopeDesc,orgScopeIds}` |
| `GET /auth/state` | `service,port,userCount,orgCount,roleCount,permCount,redisEnabled,now` |
| `GET /auth/users` | `data.total`、`data.rows[].{userId,username,realName,orgId,orgName,mobile,roles,status,statusDesc,lastLoginTime,email,loginFailCount,locked}` |
| `GET /auth/orgs/tree` | `[].{orgId,orgCode,orgName,parentId,orgPath,orgLevel,orgType,leaderUserId,sortNo,status,remark,children}` |
| `GET /auth/roles` | `[].{roleId,roleCode,roleName,dataScope,dataScopeDesc,status,sortNo,remark,permCount}` |
| `GET /auth/roles/{id}` | 额外 `permIds`（权限分配弹窗回填用） |
| `GET /auth/perms` | `[].{permId,permCode,permName,permType,sortNo}` |

**`GET /auth/roles` 不带 `permIds` 是有意为之**：角色列表页只需要 `permCount`，
把每个角色的完整权限 ID 数组塞进列表响应，在角色多的时候会让响应体涨好几倍。
点"分配权限"时才 `GET /auth/roles/{id}` 拿 `permIds`。

### 7.9 接口清单

| 方法 | 路径 | 权限码 | 说明 |
| --- | --- | --- | --- |
| POST | `/auth/login` | 免登录 | 登录，返回 token |
| POST | `/auth/logout` | 已登录 | 退出 |
| GET | `/auth/me` | 已登录 | 当前用户 + 实时权限包 |
| POST | `/auth/password` | 已登录 | 改自己的密码 |
| GET | `/auth/users` | `user:list` | 用户分页（受数据权限约束） |
| POST | `/auth/users` | `user:add` | 新增用户 |
| PUT | `/auth/users/{id}` | `user:edit` | 编辑用户 |
| DELETE | `/auth/users/{id}` | `user:delete` | 删除用户 |
| POST | `/auth/users/{id}/password` | `user:resetPwd` | 重置他人密码 |
| POST | `/auth/users/{id}/status` | `user:status` | 启用/停用 |
| PUT | `/auth/users/{id}/roles` | `user:assignRole` | 分配角色 |
| GET | `/auth/orgs/tree` | `org:list` | 单位树 |
| GET | `/auth/orgs` | `org:list` | 单位扁平列表 |
| POST/PUT/DELETE | `/auth/orgs[/{id}]` | `org:add/edit/delete` | 单位增删改 |
| GET | `/auth/roles` | `role:list` | 角色列表 |
| POST/PUT/DELETE | `/auth/roles[/{id}]` | `role:add/edit/delete` | 角色增删改 |
| PUT | `/auth/roles/{id}/perms` | `role:assignPerm` | 分配权限（**空数组=收回全部**） |
| GET | `/auth/perms` | `role:list` / `role:assignPerm` / `user:list` 任一 | 权限点列表（只读，配置即代码） |
| GET | `/auth/state` | 免登录 | 健康检查，只回计数不回明细 |

**两个接口设计的细节**：

1. **`/auth/state` 免登录且只回计数**。它要能被 curl / 监控 / 演示页直接打，
   所以不能要 token；但也不能回用户名/单位名——那等于给未授权的人一份组织架构。
2. **`/auth/perms` 没有增删改**。权限点是代码里 `@RequiresPerm` 的字符串，
   在数据库里加一条权限、代码里没有对应注解，是没意义的死数据。
   所以权限表只由 `schema-mysql.sql` 的种子维护。

### 7.10 已经实测通过的场景

这些不是"应该能行"，是脚本跑出来的（`logs/test-auth-*.ps1`）：

| 场景 | 结果 |
| --- | --- |
| 数据权限：`hequn`（ORG_TREE）查用户列表 | `total=1`，只看到自己（SQL 层过滤） |
| 越权读：`hequn` 读 admin 详情 | **403** 无权操作该用户（不在你的数据范围内） |
| 越权提权：`hequn` 给别人分配 SUPER_ADMIN | **403** 只有超级管理员才能分配角色[超级管理员] |
| 功能权限：`hequn` 读角色列表 | **403** 没有权限访问该功能（需要权限码：role:list） |
| 未登录访问 | **401** 未登录或会话已过期，请重新登录 |
| 用户名重复 | **409** 登录名已存在：testdev |
| 弱密码 | **400** 密码必须同时包含字母和数字 |
| 账号锁定 | 第 5 次 **403** 锁定 15 分钟，锁定期内正确密码也拒绝 |
| 组织环检测 | **400** 不能把单位[X]移动到它自己的下级[Y] |
| 组织删除保护 | **409** 该单位下还有 2 个下级单位 |
| 权限热生效 | 收回权限后旧 token **立刻 403**，`/auth/me` 全程 **200** |
| 停用立刻失效 | 停用后旧 token **401**，且无法再登录（403） |
| 内置保护 | 不能删自己 / 不能停用自己 / SUPER_ADMIN 不许删不许停用 |
| 经网关全流程 | 20 项断言全通过（`logs/test-auth-e2e.ps1`） |
| 页面字段契约 | 75 项断言全通过（`logs/test-auth-contract.ps1`） |

---


---

## 第 8 章 lab-netty：一个专门用来学 Netty 的服务

前九章讲的是"把单体拆成微服务"。这一章是另一种用途：**同一个工程里，单开一个服务做 Netty 实验台**。

它跟业务没关系，不碰任何现有服务，也**不依赖 `platform-common`**——
理由在 10.1 里说清楚。它的全部价值是：把 Netty 里最容易停留在"看懂了但没感觉"的三件事
做成可量化、可复现的观测。

### 8.1 为什么单开一个服务，而不是塞进现有服务

三个理由，一个技术性的、一个学习性的、一个工程性的：

**技术性**：Netty 服务要**直接监听裸 TCP 端口**。如果塞进 lab-auth 或别的 HTTP 服务里，
那些服务的 `application.yml`、健康检查、Nacos 注册都会混进"这不是业务端口"的东西，
排查真实问题时多一层噪音。单开一个服务，端口边界是干净的：8183 是它的 HTTP 控制面，
9198/9199 是它的实验对象。

**学习性**：实验台需要"故意设成不正常"的配置。`workerThreads=2` 就是典型——
如果 EventLoop 有 16 条，8 个并发请求根本排不上队，"阻塞 EventLoop 会拖慢别人"
这个现象被稀释掉了，实验就失去意义。这种配置放业务服务里是错的，放实验台里是对的。

**工程性**：它不引 `platform-common`。`common` 里有 `CacheAutoConfiguration`，
引进来就会连带拉起 Caffeine + Redis 两级缓存的自动装配、`spring.factories`、
以及"Redis 挂了怎么办"的一整套（见 4.8）。对学 Netty 来说这些全是干扰。
所以它是本工程里**唯一一个不用 `ApiResult` 的模块**，控制器里手写了一个 `ok(data)`：

```java
// web/NettyController.java —— 故意不用 common 的 ApiResult
private static Map<String, Object> ok(Object data) {
    Map<String, Object> body = new LinkedHashMap<String, Object>();
    body.put("code", Integer.valueOf(200));
    body.put("msg", "ok");
    body.put("data", data);
    body.put("service", "lab-netty");
    body.put("timestamp", Long.valueOf(System.currentTimeMillis()));
    return body;
}
```

> **可推广的判断**：一个模块"要不要依赖公共库"，答案是看公共库的自动装配
> 对这个模块是资产还是负担。不是为了统一就硬套。

### 8.2 一个 Spring Boot 服务里同时跑 HTTP 和两条裸 TCP

```
                浏览器
                  │  HTTP
                  ▼
        整合网关 platform-gateway :8088
                  │  lb://  Path=/netty/**
                  ▼
   lab-netty :8183  ← Spring Boot / Tomcat（控制面）
                  │
                  ├── 内部自连 ─────────────┐
                  ▼                          ▼
        :9199 blocking TCP          :9198 offloaded TCP
        （裸 TCP，NioEventLoopGroup）  （裸 TCP，NioEventLoopGroup + 线程池）
```

三条端口的分工：

| 端口 | 协议 | 谁在监听 | 能否经网关 |
|---|---|---|---|
| **8183** | HTTP | Tomcat（Spring Boot 内嵌） | **能**（路由 `Path=/netty/**`） |
| **9199** | 裸 TCP | `NioEventLoopGroup` + ServerBootstrap | **不能** |
| **9198** | 裸 TCP | `NioEventLoopGroup` + ServerBootstrap | **不能** |

这是本工程里**唯一一个"网关不是唯一入口"的服务**。原因不是设计失误，是协议决定的：
网关是 HTTP 反向代理，它没办法把裸 TCP 连接"转发"给后端——那不是代理，是四层转发（需要另外的组件）。

**那页面上怎么做对比实验？** 由服务内部用 Netty 客户端去连自己的 9198/9199：

```
浏览器 ──POST /netty/lab/latency──▶ 8183 控制器
                                       │
                                       └─ LatencyLabService 起 N 个线程
                                            └─ NettyProbeClient.send(9199 或 9198, "SLOW 300")
                                                 └─ 新建 NioSocketChannel 连接 → 写命令 → 读响应 → 关连接
```

`NettyProbeClient` 自己就是一个完整的 Netty 客户端最小样例（`Bootstrap` +
`NioSocketChannel` + 三个解码器 + `SimpleChannelInboundHandler` + `CountDownLatch`），
想学"客户端怎么写"直接读它，137 行。

> **它故意不复用连接**：每次 probe 新建一条连接。理由是省掉"请求-响应配对"的复杂度
> （复用连接时要自己做 id 关联）。代价是测不到连接复用带来的收益——这个取舍写在类注释里。

### 8.3 HTTP 和 TCP 的启动时机不一样（一个很容易误判的坑）

Spring Boot 的 Web 服务器在 refresh 的最后阶段启动，而 Netty 的 TCP 服务如果用
`@PostConstruct` 启动，会在**Nacos 注册之前**——端口先占了，服务却发现不了自己，
后面还会因为注册失败把进程带下去（见 11.7 的 fail-fast 那类问题）。

所以这里用的是 `ApplicationReadyEvent`：

```java
// service/NettyServerRegistry.java
@EventListener(ApplicationReadyEvent.class)
public void startServers() {
    startOne(blocking);
    startOne(offloaded);
}

private void startOne(NettyServer server) {
    try {
        server.start();
    } catch (Exception e) {
        // 端口被占用不该拖死整个 HTTP 服务：mark running=false，让 /netty/state 显示出来
        log.error("[netty] TCP 服务启动失败：name={}, port={}", server.getName(),
                Integer.valueOf(server.getPort()), e);
    }
}
```

**后果**：8085 会先 LISTEN，9198/9199 要晚几秒才绑端口。日志顺序是

```
Started NettyServiceApplication in 20.373 seconds
[blocking] Netty TCP 服务已启动：port=9199, boss=1 线程, worker=2 线程, 业务线程=无（业务在 EventLoop 上执行）
[offloaded] Netty TCP 服务已启动：port=9198, boss=1 线程, worker=2 线程, 业务线程=4
```

所以**判断这个服务是否就绪，要探 9199，不能探 8183**。
用 8183 做判据会在脚本里稳定地"看起来启动成功、实际 TCP 还没好"。

> 这里还有一个值得记住的设计取舍：`startOne` 把异常吞掉了（只 log.error）。
> 理由是"实验台的 TCP 端口被占用"和"整个 HTTP 控制面不可用"是两件事严重程度不同的故障，
> 不该让前者杀掉后者。对照 `NettyServerRegistry` 里的 `running` 字段——
> `/netty/state` 会把 `running:false` 如实报出来，用户能看见问题。

### 8.4 管线：5 个 handler 以及"少了它会怎样"

```java
// core/NettyServer.java  initChannel
ChannelPipeline p = ch.pipeline();
p.addLast(new IdleStateHandler(props.getIdleSeconds(), 0, 0, TimeUnit.SECONDS));
p.addLast(new LineBasedFrameDecoder(props.getMaxFrameLength(), true, true));
p.addLast(new StringDecoder(CharsetUtil.UTF_8));
p.addLast(new StringEncoder(CharsetUtil.UTF_8));
p.addLast(commandHandler);
```

| # | handler | 作用 | 去掉它会怎样 |
|---|---|---|---|
| 1 | `IdleStateHandler(60,0,0,SECONDS)` | 读空闲 60 秒触发事件 | 半开连接永远不回收，`connections` 只增不减 |
| 2 | `LineBasedFrameDecoder(8192,true,true)` | 按 `\r\n` 切帧 | **粘包/半包**：一次 `read` 拿到半条命令，或两条命令粘在一起 |
| 3 | `StringDecoder(UTF_8)` | 字节 → 字符串 | 业务层只能处理 `ByteBuf`，要自己做解码 |
| 4 | `StringEncoder(UTF_8)` | 字符串 → 字节 | 回 `ctx.writeAndFlush("PONG")` 时抛类型不匹配 |
| 5 | `CommandHandler` | 业务 | — |

两个最容易被忽略的位置，注释里都写了"没有它会怎样"：

**`IdleStateHandler` 放最前面**，因为它只看"有没有数据流过"，不关心数据是什么类型，
放在解码器后面反而收不到原始的读取事件。

**`LineBasedFrameDecoder` 与 `StringDecoder` 的分工**经常被混淆：
`LineBasedFrameDecoder` 解决的是"**帧边界**"问题（`PING\r\nTIME\r\n` 是一条还是两条），
`StringDecoder` 解决的是"**字符边界**"问题（一个中文 3 个字节，被切在两个 TCP 包里）。
这两个层次不同，缺任何一个都出问题，但出问题的现象不一样：

- 缺帧解码 → 命令被截断或粘连，日志里看到 `ERR:unknown command [PIN]` 之类；
- 缺字符解码 → 中文乱码，且**只在中文刚好跨包时乱**，偶发、极难复现。

### 8.5 ★★ blocking vs offloaded：一行代码的差别，2 倍的差距

这是整个实验台的核心。两条 TCP 服务除了端口和线程模型，**其他代码完全共享**：

```java
// core/CommandHandler.java  channelRead0
final String command = stripBom(line).trim();
if (businessExecutor == null) {
    handle(ctx, command);                                  // 9199：在 EventLoop 线程上直接跑
} else {
    businessExecutor.execute(new Runnable() {              // 9198：丢进业务线程池
        public void run() { handle(ctx, command); }
    });
}
```

`SLOW <毫秒>` 命令的实现是 `Thread.sleep(n)`——**它不占 CPU，但独占线程**。
这正是 Netty 里最典型也最容易被忽视的阻塞形式：开发者常以为"我没做 CPU 密集计算就没问题"，
实际上 `sleep`、同步 JDBC、同步 HTTP 调用，都会把一条 EventLoop 卡住，
而一条 EventLoop 背后是**成百上千条连接**。

#### 实测数据（`workerThreads=2` / `businessThreads=4` / 命令 `SLOW 300`）

| 并发 | blocking 总耗时 | blocking min | offloaded 总耗时 | offloaded min | 比值 |
|---|---|---|---|---|---|
| 8 | 1297 ms | 394 ms | 617 ms | 315 ms | **2.1×** |
| 16 | 2418 ms | 308 ms | 1217 ms | 309 ms | **2.0×** |

**比值稳定在 2× 而不是 4×，这不是 bug**：`businessThreads / workerThreads = 4 / 2 = 2`。
把 `workerThreads` 改成 4，比值就会掉到 1× 左右——这正好是最好的练习（见第 19 章练习）。

#### ★ 这里有一个"数字对、结论错"的坑（真实缺陷）

第一版结论文案是拿 **`max`** 当单条耗时的基准：

```java
// 错误写法
long perTask = max;                              // max 是"最后回来的那个请求"，
long expected = perTask * rounds;                // 它本身已经包含了排队时间
```

实测 blocking、并发 8 时 `max=1214`、`min=311`，用 `max × 4` 算出 4856 ms，
而实际 `totalMs` 只有 1215 ms——**差了 4 倍**，于是文案说"比串行预期快得多"，
把"2 条 EventLoop 在分担"讲成了"比完全串行还快"，完全是错的结论。

正确基准是 **`min`**：它是"没排队的那个请求"，等于单条命令的真实处理耗时。

```java
// 正确写法（LatencyLabService.explain）
// min 才是"没排队"的单条真实耗时；max 已经含排队，拿它乘轮次会算出几倍于实测的数字
int limit = blocking ? props.getWorkerThreads() : props.getBusinessThreads();
int rounds = (concurrency + limit - 1) / limit;
long expected = min * rounds;
long tolerance = Math.max(250L, expected / 3);
```

修正后的文案（页面直接显示）：

> blocking、并发 8：总耗时 1297 ms，其中最短一条 394 ms，按 2 条 EventLoop 分成 4 轮 →
> 预期约 1576 ms，实测接近，说明**业务确实被限制在 2 条线程上串行执行**。

> **可推广的规则**：做排队/并发类实验时，"单条基线"必须取**没被排队污染**的样本（min 或 p50），
> 绝不能取 max。max 是"最倒霉的那个"，它本身就是结论的一部分，不能当基准。

### 8.6 ByteBuf：双指针与引用计数

`/netty/lab/bytebuf` 真跑一遍 7 步操作，每步的 `readIndex` / `writeIndex` / `refCnt` 都返回给页面：

```java
ByteBuf buffer = Unpooled.buffer(8);                       // 1. 分配：cap=8, r=0, w=0, refCnt=1
buffer.writeBytes("hello".getBytes(CharsetUtil.UTF_8));    // 2. 写 5 字节：r=0, w=5, readable=5
buffer.readByte();                                         // 3. 读 1 字节：r=1, w=5, readable=4
ByteBuf slice = buffer.slice(1, 3);                        // 4. 零拷贝视图，共享底层数组
buffer.retain();                                           // 5. refCnt=2
buffer.release();                                          // 6. refCnt=1
buffer.release();                                          // 7. refCnt=0 → 已释放
```

实测每一步的数字：

| 步 | 操作 | readIndex | writeIndex | readableBytes | refCnt |
|---|---|---|---|---|---|
| 1 | 分配 `Unpooled.buffer(8)` | 0 | 0 | 0 | 1 |
| 2 | `writeBytes("hello")` | 0 | 5 | 5 | 1 |
| 3 | `readByte()` → 104 (`'h'`) | 1 | 5 | 4 | 1 |
| 4 | `slice(1,3)` | 1 | 5 | 3 | 1 |
| 5 | `retain()` | 1 | 5 | 3 | **2** |
| 6 | `release()` | 1 | 5 | 3 | 1 |
| 7 | `release()` | 1 | 5 | 3 | **0（已释放）** |

两个必须亲眼看过才相信的点：

1. **读不是删除，只是移动指针**。第 3 步 `readByte()` 之后 `capacity` 还是 8，
   底层数组一个字节没动，只是 `readIndex` 从 0 变成 1。想"重置"就 `discardReadBytes()`
   或 `clear()`（后者连 writeIndex 一起归零）。
2. **`slice` / `duplicate` 是零拷贝视图**。第 4 步没有新的字节数组产生，
   `slice` 与 `buffer` 共享同一块内存，只是有自己的两个指针。

引用计数的经典泄漏：handler 里把 `msg` 存进队列"稍后处理"却忘了 `retain()`，
真正的释放发生在 handler 返回时 → 队列里拿到的是已回收的内存。
反过来，`retain()` 了没配对 `release()`，就是泄漏。**谁 retain 谁 release**。

### 8.7 ★★ 这个服务里踩出来的 4 个真实缺陷

四个都不是"写错了编译不过"，而是**跑起来看着正常、实际不对**。这类缺陷最有教学价值。

#### 缺陷 1：`ChannelGroup` 从来没 `add` 过，广播永远发给 0 个连接

**现象自相矛盾**：`GET /netty/state` 显示 `blocking connections=1`，
但紧接着 `POST /netty/broadcast` 返回 `sent=0`，socket 上收不到任何广播行。

**根因**：`grep 'channels\.(add|size|close|writeAndFlush)'` 只在 `NettyServer.java`
找到三处（close / writeAndFlush / size），**没有任何 `channels.add(...)`**。
`ChannelGroup` 一直是空集合，而 `/netty/state` 里的连接数是 `ServerStats` 另算的
（`channelActive` 里 `stats.onConnected()`），两套计数完全独立，所以 state 看着一切正常。

```java
// core/CommandHandler.java  channelActive（修复后）
@Override
public void channelActive(ChannelHandlerContext ctx) throws Exception {
    stats.onConnected();
    // 必须手动把 channel 加入 ChannelGroup，否则 channels.size() 永远是 0、
    // writeAndFlush 广播给 0 个连接 —— 而 stats 里的连接数是另算的，
    // 于是会出现"state 里 connections=1、broadcast 却 sent=0"这种自相矛盾的现象。
    // ChannelGroup 自己会在 channel 关闭时移除它，不需要手工 remove。
    channels.add(ctx.channel());
    ctx.writeAndFlush("WELCOME " + serverName + "\r\n");
    super.channelActive(ctx);
}
```

**修后实测**：连上后 `connections=1 peak=1`，`broadcast sent=1`，socket 收到 `[广播] live-test`。

> **可推广的规则**：两套独立维护的计数，只要有一处忘了同步，就会得到"两个数字都对、
> 但互相矛盾"的状态。发现矛盾时不要先怀疑其中一个坏了，要去找**第三个**可能不同步的地方。

#### 缺陷 2：UTF-8 BOM 让第一条 TCP 命令必然失败

**现象像随机失败**：用 .NET `StreamWriter` 连 9199，第一条 `PING` 返回
`ERR:unknown command [﻿PING]`（方括号里有个看不见的字符），
而后续 `WHO` / `TIME` / `ECHO` / `SLOW` **全部正常**。

**根因**：`StreamWriter` 默认在流开头写 UTF-8 BOM（`EF BB BF`），
`String.trim()` 只处理 ≤ 0x20 的字符，去不掉 `U+FEFF`。
所以只有"第一次写入"那条命令带着 BOM，后面的没有——看起来就像随机失败。

**修法**：在协议层清洗，而不是要求所有客户端都别写 BOM（那不现实，.NET 的默认行为就是这样）：

```java
// core/CommandHandler.java
private static String stripBom(String line) {
    if (line != null && !line.isEmpty() && line.charAt(0) == '\uFEFF') {
        return line.substring(1);
    }
    return line;
}
```

**修后实测**：首条命令返回 `PONG`。

#### 缺陷 3：结论文案用错基准（见 8.5，数字对、解释错）

#### 缺陷 4：`System.getProperty("server.port")` 拿不到 yml 里的端口

**现象**：页面显示的 `httpPort` 与实际不符（返回默认值）。

**根因**：端口写在 `application.yml` 里时，`server.port` 不是 JVM 系统属性，
`System.getProperty("server.port")` 返回 `null`，代码里 `== null ? 8085 : parse(...)`
就悄悄退回了默认值。只有用 `--server.port=xxx` 命令行传参时系统属性才存在。

**修法**：

```java
// 端口可能来自 application.yml（Spring 属性），不一定是 JVM 系统属性
@Value("${server.port:8183}")
private int httpPort;
```

> **可推广的规则**：Spring 的配置有多个来源（yml / 命令行 / 环境变量 / 系统属性），
> `System.getProperty` 只覆盖其中一部分。在 Spring 应用里读配置，优先用 `@Value` 或
> `Environment`，而不是直接读系统属性。

### 8.8 8 个 HTTP 接口

全部在 8085，经网关就是 `/netty/**`（`metadata.response-timeout: 60000`，
因为延迟实验可能跑几十秒，全局 30 秒会 504——见 5.4）。

| 方法 | 路径 | 关键返回字段 |
|---|---|---|
| GET | `/netty/state` | `servers[{name,port,threadModel,running,connections,peakConnections,commands,bytesIn,bytesOut}]` + `workerThreads`/`businessThreads`/`idleSeconds`/`maxFrameLength` |
| GET | `/netty/metrics` | 同上 + `jvm{heapUsedMb,heapMaxMb,threads,uptimeSeconds}` |
| GET | `/netty/commands` | 6 条命令的 `name` / `syntax` / `desc` |
| POST | `/netty/probe` | `{server,command,timeoutMs}` → `response` / `connectMs` / `responseMs` / `elapsedMs` |
| POST | `/netty/broadcast` | `{server,message}` → `sent` + `hint` |
| POST | `/netty/lab/latency` | `{server,command,concurrency}` → `totalMs`/`avgMs`/`minMs`/`maxMs`/`responses[]`/`explain` |
| POST | `/netty/lab/bytebuf` | `steps[{step,op,readIndex,writeIndex,readableBytes,refCnt,note}]` + `summary` |
| GET | `/netty/lab/pipeline` | `servers[{name,port,handlers[{name,type,note}]}]` |

`/netty/broadcast` 的 `hint` 字段是个小设计：`sent=0` 时它不是报错，而是解释
"广播是写给**已存在**的连接，不会缓存给未来的连接——先用 telnet 连上再看"。
因为"广播返回 0"对新手来说太像 bug 了，直接把原因写在响应里比写在文档里有效。

### 8.9 页面与上手路径

页面 `http://localhost:8088/netty`（`platform/platform-gateway/src/main/resources/static/netty.html`，
73649 字节、单文件、100% 离线：`https?://` 出现 **0** 次，无 `<link>` / `<img>` / `<script src>`）。

五个视图就是一条学习路径：

| 视图 | 学什么 |
|---|---|
| **概览** | 两条 TCP 服务的连接数 / 峰值 / 命令数 / 进出流量；3 秒轮询看 `peakConnections` 怎么涨 |
| **命令台** | 先手工发 `PING` / `TIME` / `ECHO 中文`，建立"TCP 上就是一行一行文本"的直觉 |
| **延迟实验** | 核心。滑块选并发 1–32，先跑 blocking 再跑 offloaded，看**大号加速比**和下面的人话结论 |
| **ByteBuf 实验室** | 7 步逐步播放，双色 readIndex/writeIndex 进度条，`refCnt` 归 0 变红显示"已释放" |
| **管线图** | 竖向 handler 链，inbound 蓝色向下、outbound 琥珀向上 |

**建议的练习顺序**：

1. 并发设 **1**，两条路径各跑一次 → 耗时接近，说明"串行与并行没区别"；
2. 并发设 **2**、**4**，看 blocking 开始排队而 offloaded 还是平的 → 两条 EventLoop 的上限在哪；
3. 并发设 **8**，看加速比稳定在 **2×** → 对应 `4/2` 的线程比；
4. 改 `integrated.netty.worker-threads=4` 重启，再跑一次 → 加速比掉到 1×，**亲手证明"是被线程数限制，不是被 sleep 限制"**；
5. 打开终端 `telnet 127.0.0.1 9199`，在页面命令台里点"广播"，看终端里那行文字冒出来。

第 4 步是这个服务存在的最大理由：**把"配置改一个数字，现象就变"这件事变成可亲手验证的**。

---

## 第 9 章 lab-redis：Redis 的四个"必须亲眼看见"

`lab-redis`（:8184）不讲 Redis 的命令清单——`SET`/`GET` 谁都会。它只讲**四个用错就不报错、出事才知道**的地方。
每个实验都返回两组对照数据，页面把差异画成数字。

### 9.1 key 设计：`{}` 是 hash tag，不是装饰

三个方案并排跑，`POST` 一次全返回：

| 方案 | key 形态 | 问题 |
| --- | --- | --- |
| 反例 A | `lab:keydesign:bad:user:1001:1796094454327:0` | 时间戳拼进 key → 每毫秒一个新 key，`DBSIZE` 无限涨，`SCAN` 永远扫不完 |
| 反例 B | `lab:keydesign:bad:cart:1001:items` | 同一业务对象的多个 key 落在不同 slot，**Cluster 下跨 slot 的 `MGET`/Lua 直接报 CROSSSLOT** |
| 正例 | `lab:keydesign:good:cart:{1001}:items` | 花括号里的 `1001` 参与 CRC16 → 同用户全部 key 必同 slot |

**只有 `{}` 里的内容算 slot**，花括号外的东西只影响可读性。这条规则在单机 Redis 上完全看不出问题，
一上 Cluster 就炸——所以学习时就必须记住。

代码里顺带演示了 `SCAN` 的正确用法：

```java
ScanOptions options = ScanOptions.scanOptions().match("lab:*").count(500).build();
// 游标必须循环到 "0" 才算遍历完；cursor 在 finally 里 close
```

> `SCAN` 是**增量游标**，每批只阻塞很短时间；`KEYS *` 是 O(N) 全量遍历，在单线程 Redis 上等于把整个服务卡死。
> 页面每 5 秒调一次状态接口，如果那里用 `KEYS`，就是每 5 秒人为制造一次卡顿。

### 9.2 Lua 原子性：超卖是怎么发生的

这是本模块最有说服力的一组数字。库存 100，8 个线程并发抢，各抢若干次：

| 版本 | 卖出 | 剩余 | 超卖 |
| --- | --- | --- | --- |
| 不用 Lua（`GET` → 判断 → `DECRBY` 三次往返） | **103** | **-3** | 是 |
| 用 Lua（判断和扣减在脚本里一次执行） | 100 | 0 | 否 |

不用 Lua 的写法在 Java 里看着毫无问题：

```java
Integer stock = Integer.valueOf(String.valueOf(redis.opsForValue().get(KEY)));
if (stock != null && stock > 0) {
    redis.opsForValue().decrement(KEY, 1);   // ← 这三个操作之间，别人也能进来
}
```

**三次网络往返之间就是窗口**。两个线程同时读到 `stock=1`，都会判断通过，都执行 `DECRBY`，最后 `-1`。

用 Lua 时整个判断+扣减在 Redis 单线程上连续执行，中间不可能插进别的命令：

```lua
local stock = tonumber(redis.call('GET', KEYS[1]))
if stock == nil or stock <= 0 then return -1 end
redis.call('DECRBY', KEYS[1], 1)
redis.call('INCRBY', KEYS[2], 1)
return stock - 1
```

Java 侧用 `DefaultRedisScript<Long>`：

```java
DefaultRedisScript<Long> script = new DefaultRedisScript<Long>(DEDUCT_LUA, Long.class);
Long left = redis.execute(script, Arrays.asList(STOCK_KEY, SOLD_KEY));
```

`DefaultRedisScript` 内部**先试 `EVALSHA`，遇到 `NOSCRIPT` 自动回退到 `EVAL`**，不用自己管脚本缓存。

> 一个容易踩的坑：`redis.expire(key, 600, TimeUnit.SECONDS)` 编译不过——`RedisTemplate.expire` 的签名是
> `expire(K key, long timeout, TimeUnit unit)`，**超时值在时间单位之前**。

### 9.3 pipeline：抛异常 ≠ 没执行

三种批量写的实测（500 条）：

| 方式 | 耗时 | 说明 |
| --- | --- | --- |
| 逐条 `set` | 113 ms | 500 次往返 |
| `executePipelined` 分批 200 | 48 ms | 一次发一批，只等一次往返 |
| `multiGet` 读 500 | 6 ms | 单命令批量读，最快 |

真正的教学点在 `errorIsolation()`：往 pipeline 里塞 `SET a 1` / `INCR 不是数字的key` / `SET b 2`。

**现象**：Spring Data Redis 抛

```
RedisPipelineException: Pipeline contained one or more invalid commands;
nested exception is io.lettuce.core.RedisCommandExecutionException: ERR value is not an integer or out of range
```

但回查发现 **`a` 和 `b` 都写成功了**。

**结论**：pipeline 只是"把多条命令打包发送"，服务端是逐条执行的，**不是要么全成功要么全失败**。
所以：

- HTTP 500 不代表数据没变；
- 看到异常就重试，会导致前面成功的命令**重复执行**；
- 真需要原子性请用 `MULTI/EXEC` 或 Lua。

这个接口的第一版直接返回 500，就是被这个"异常"误导的——修法是把 `executePipelined` 包进 try/catch，
再回查 `hasKey` 证明数据落下了，并把 `exceptionThrown` 和 `gotcha` 一起返回给页面。

### 9.4 延迟队列：`ZREM` 返回 1 才是抢到

用 ZSET 做延迟队列，score = 到期时间戳：

```java
// 投递
redis.opsForZSet().add(QUEUE_KEY, taskId, System.currentTimeMillis() + delayMs);

// 消费：取到期的，然后 ZREM 抢占
Set<String> due = redis.opsForZSet().rangeByScore(QUEUE_KEY, 0, now);
for (String taskId : due) {
    Long removed = redis.opsForZSet().remove(QUEUE_KEY, taskId);
    if (removed != null && removed.longValue() == 1L) {   // ← 关键
        // 我抢到了，别人抢不到
        fire(taskId);
    }
}
```

**`remove` 返回 1 表示这次删除是我做的**。两个消费者同时 `rangeByScore` 会拿到同一条，
但只有一个的 `ZREM` 返回 1，另一个返回 0，于是不会重复执行。

实测：`burst` 投递 100 个"同一毫秒到期"的任务，2 秒内全部消费，**无重复、无遗漏**。

三个必须知道的取舍：

1. **别用 `SET EX` + 过期通知（keyspace notification）**。过期删除是"惰性删除 + 定期抽样"，
   通知不准时；而且 pub/sub 不持久化，订阅者掉线期间的通知直接丢失。
2. **轮询间隔就是精度上限**。代码里 500 ms 扫一次，所以页面上会显示"晚 X ms"——那不是 bug，是设计。
3. 单机版够用；要水平扩展得考虑"谁来扫"（可以用租约，见 11.2）。

### 9.5 这一章对应 JD 的哪条

第 ⑤ 条："熟练掌握 MySQL、Redis 等存储与缓存组件，包括 **Redis Cluster 下的 key 设计**、**Lua** 和 **Stream**"。
`Lua` 和 `key 设计` 在本章，`Stream` 在下一章。

---

## 第 10 章 lab-mq：用 Redis Stream 把消息队列的六个问题讲透

本机没装 RabbitMQ / Kafka（`D:\env\rabbitmq` 里只有文档），所以用 **Redis Stream** 当 MQ。
Stream 的语义足够讲清核心问题，而且不用额外进程。

### 10.1 六个实验的结论表

| 实验 | 演示什么 | 关键结论 |
| --- | --- | --- |
| **Stream 基础** | `XADD` / `XLEN` / `XRANGE` | 消息 ID 是 `毫秒-序号`，**单调递增**，可以当时间轴用 |
| **消费组** | `XGROUP` / `XREADGROUP` / `XACK` / `XPENDING` | `>` 读"从没投递过的"，`0` 读"我的未确认的"——**搞混就是重复消费或丢消息** |
| **积压与 `XREAD BLOCK`** | 慢消费者 + 阻塞读 | **`BLOCK` 不能放在 Tomcat 线程上**，会占死线程池 |
| **重试与死信** | `XPENDING` + `XCLAIM` | **死信不是 Redis 内置的**，得自己搬到另一个 stream |
| **幂等消费** | `SETNX` 去重 | MQ 是"至少一次"投递，**消费者必须自己保证幂等** |
| **延迟队列** | ZSET + `ZREM` 抢占 | 同 9.4，但这次从"消息"视角讲 |

### 10.2 消费组：`>` 和 `0` 的区别

这是最容易搞混的一对参数：

```java
// > ：只投递"从没给过任何消费者"的消息（新消息）
redis.opsForStream().read(Consumer.from("g1", "c1"),
        StreamReadOptions.empty().count(10), StreamOffset.create(KEY, ReadOffset.lastConsumed()));

// 0 ：投递"已经给过我、但我还没 ACK"的消息（重新处理）
redis.opsForStream().read(Consumer.from("g1", "c1"),
        StreamReadOptions.empty().count(10), StreamOffset.create(KEY, ReadOffset.from("0")));
```

- 只用 `>`：消费者崩溃后，它手上未 ACK 的消息**永远没人处理**（因为已经"投递过"了）。
- 只用 `0`：新消息永远读不到。

正确做法：**启动时先读 `0` 把上次的欠账处理完，然后循环读 `>`**。

### 10.3 一个反直觉的事实：`XACK` 不删消息

`XACK` 只是把消息从"待确认列表（PEL）"里划掉，**消息本身还在 stream 里**，`XLEN` 一条不少。
所以：

- 消费成功后 `XLEN` 不降，不要以为 ACK 失败了；
- 要清理 stream 用 `XTRIM` 或 `XDEL`，这是两件独立的事；
- `XPENDING` 是排查"消息去哪了"的第一入口。

### 10.4 `XREAD BLOCK` 为什么不能放 Tomcat 线程

`XREAD ... BLOCK 3000` 在没有新消息时会**阻塞满 3 秒**才返回。
如果直接在 `@GetMapping` 里调，就是占住一个 Tomcat 工作线程 3 秒。默认 200 个线程，
只要 200 个并发长轮询，整个服务就没有线程处理别的请求了。

实测对照（页面上能直接看到）：

| 状态 | 响应时间 |
| --- | --- |
| 有积压消息 | 几十毫秒 |
| 读光了 | **3000 ms**（等满超时） |

正确做法是把阻塞读放在独立的消费者线程里（`ScheduledExecutorService` / 专门的 `Thread`），
HTTP 接口只读内存里的结果。**这和 lab-web 里 SSE 的道理是同一个**：不要用业务线程等 I/O。

### 10.5 死信队列要自己搬

Redis 没有 RabbitMQ 的 DLX。做法是自己维护重试次数：

```
1. XPENDING 拿到"投递超过 N 秒还没 ACK"的消息
2. 读它的重试次数（放在消息体的 retryCount 字段里，或单独一个 HASH）
3. 没到上限 → XCLAIM 把 owner 改成自己，重新处理
4. 到了上限 → XADD 到 dead-letter stream，再 XACK 原消息
```

实测时间线：第 1 轮失败 → 第 2 轮 `XCLAIM` 换消费者 → 第 3 轮达到 3 次 → 搬进死信 stream，
原 stream 的 `XPENDING` 归 0、死信 `XLEN` +1。

### 10.6 幂等消费的两种坑

用 `SET NX` 去重：

```java
Boolean first = redis.opsForValue().setIfAbsent("consumed:" + bizId, "1", 24, TimeUnit.HOURS);
if (!Boolean.TRUE.equals(first)) { return; }   // 重复消息，跳过
doBusiness(bizId);
```

两个坑：

1. **`SET NX` 成功但业务失败**：等于把这条消息标记成"处理过了"，后面重投会被跳过 → 数据丢了。
   要么在 catch 里 `DELETE` 掉这个 key，要么把"去重标记"改成"状态机"（PENDING → DONE）。
2. **`SET NX` 之后进程崩溃**：同上，消息再也不会被处理。所以去重 key 的 TTL 要小于消息的最长重投周期。

页面上的 `fail-` 开头 bizId 会多出一行 `rolledBack`，就是演示第一个坑的正确处理。

### 10.7 Redis 5.0.14 的版本差异（本机实测）

代码里用到的三个命令本机版本没有，都换成了等价写法并在 Javadoc 标注：

| 命令 | 需要版本 | 替代方案 |
| --- | --- | --- |
| `XADD ... NOMKSTREAM` | 6.2+ | 直接 `XADD` 让它自建 stream（生产上用 `NOMKSTREAM` 是为了防止拼错 key 造垃圾 stream） |
| `XINFO STREAM FULL` | 6.0+ | 改用 `XPENDING` 拿消费组明细 |
| `XAUTOCLAIM` | 6.2+ | 改用 `XCLAIM` 逐条抢 |

`XGROUP CREATE ... MKSTREAM` 在 5.0 已有，可以放心用。

### 10.8 这一章对应 JD 的哪条

第 ⑤ 条的后半句："熟悉**消息队列或延迟队列**"。

---

## 第 11 章 lab-distributed：分布式系统的六个老问题

`lab-distributed`（:8186）每个实验都是"错误做法 vs 正确做法"的真跑对照，不是画图。

### 11.1 幂等：三种做法的账本对比

同一个 `requestId` 打 5 次，扣款 100 元：

| 做法 | 余额变化 | 实际扣款次数 |
| --- | --- | --- |
| **无幂等** | 250 → 150 → 50 → 余额不足 | 2 次（再多就扣崩了） |
| **`SETNX` 去重** | 250 → 150 | 1 次，跳过 4 次 |
| **状态机 + 结果缓存** | 250 → 150 | 1 次，另 4 次 `resultCacheHit=4` 且都返回**同一份结果** |

第三种最容易被忽略：**幂等不只是"别重复执行"，还要"重复请求要拿到一致的结果"**。
客户端重试是为了拿到结果，你返回"已处理"但它不知道扣了多少，它还是会继续重试。

### 11.2 租约与归属：fencing token 是必须的

分布式锁的经典错误是"锁过期了，但持有者还活着"：

```
t=0    instance-1 拿到锁（ttl 10s）
t=10   锁过期（instance-1 的 GC 停了 12 秒，它自己不知道）
t=10   instance-2 拿到锁
t=11   instance-1 醒了，以为自己还持有锁，继续写存储   ← 数据被两个实例同时改
```

**fencing token** 的解法：每次发锁时递增一个单调数，写存储时带上它，存储端拒绝比当前值小的写入。

```java
// 抢锁：owner 里带 fencing 序号
Boolean ok = redis.opsForValue().setIfAbsent(
        "lease:" + resource,
        owner + ":" + fencing,
        ttl, TimeUnit.MILLISECONDS);

// 写存储：存储端记 storeToken，只接受更大的
if (fencing <= storeToken) { throw new LeaseLostException(); }
```

实测：3 个实例抢锁，`instance-1` 拿到 `fencing=1`；租约过期后 `instance-2` 拿到 `fencing=4`；
"苏醒"的 `instance-1` 续租失败、释放失败、**写存储被拒绝 1 次**，`storeToken` 没被旧值污染。

> 租约过期不代表旧的停了。**能拒绝旧持有者写入的，只有单调递增的 fencing token。**

### 11.3 最终一致：跨库没有回滚，只有补偿

Saga 式补偿的实测时间线：扣库存 → 扣余额（失败）→ 反向补偿把库存加回去 → 进 ZSET 重试队列。

三个必须接受的现实：

- **补偿不是回滚**：库存被加回去的那一刻，可能有别人刚买走，补偿会失败。所以要重试 + 人工兜底。
- **补偿操作本身也必须幂等**（用同一个 `txId`）。
- 页面上的 `replayed=true` 表示同一 `txId` 再请求不会重复扣——这就是 13.1 的幂等在这里的复用。

### 11.4 超时与重试：为什么必须抖动

三种策略在"下游 30% 失败"下的实测：

| 策略 | 成功率 | 总尝试次数 |
| --- | --- | --- |
| 不重试 | 69.6% | 500 |
| 固定间隔重试 | 96.4% | **698**（故障时是重试风暴） |
| **指数退避 + 抖动** | 97.0% | 694，但**延迟被打散** |

固定间隔的问题：下游刚恢复的瞬间，所有客户端**同时**重试，把它再打垮一次。
抖动（jitter）把一个集中的波峰摊平成斜坡。

熔断三态实测（`mode=down`）：

| 状态 | 行为 |
| --- | --- |
| `CLOSED` | 正常放行，统计失败率 |
| `OPEN` | 失败率超阈值 → **直接快速失败，不再请求下游**（14 次请求里 9 次被快速失败） |
| `HALF_OPEN` | 冷却期后放一个探针请求，成功则回 `CLOSED`，失败则回 `OPEN` |

### 11.5 服务发现：心跳 15s / 不健康 30s / 摘除 60s

`DiscoveryClient` + `LoadBalancerClient` 在页面上真实列出 Nacos 里注册了哪些服务、每个几个实例、`host:port`、healthy 徽标。

三个容易忽略的点：

1. **负载均衡在客户端做**。网关拿到实例列表后自己选一个，不经过额外的 LB 进程。
2. **客户端有本地缓存**。Nacos 挂了，已有实例列表还能用一会儿（这是可用性设计，不是 bug）。
3. **摘除有延迟**。服务被 `kill -9` 后，要等心跳超时（默认 15s）+ 不健康判定（30s）+ 摘除（约 60s），
   这期间网关可能还会把请求转发过去 → 所以必须**优雅停机**（`kill -15`，见 14.6）。

### 11.6 分布式 ID：雪花的三个要点

| 方案 | 特点 |
| --- | --- |
| `UUID` | 无序，128 位，做主键会让 B+ 树随机插入 |
| Redis `INCR` | 严格递增，但**每次都要一次网络往返**，且 Redis 挂了发不出号 |
| **雪花** | 41 位时间 + 10 位机器 + 12 位序列，本地生成无网络开销 |

雪花的两个必做项：

1. **时钟回拨检测**。本机实测：回拨 ≤5ms 就自旋等待，超过就抛异常拒绝发号——**宁可短暂不可用，也不能发重复 ID**。
2. **别把理论上限当实测值**。50000 个 ID 压测曾被算出"500 万/秒"，超过了 12 位序列的物理上限
   （409.6 万/秒）——那是毫秒计时器分辨率不够导致的虚高。现在越过上限时页面显示"理论上限"并标灰。

### 11.7 一个真实的配置坑：`fail-fast` 默认 true

`spring.cloud.nacos.discovery.fail-fast` 默认 `true`：注册失败会**带崩整个应用**。
`lab-distributed` 已设为 `false`，理由：

> 注册中心是**可用性依赖**，不是**启动依赖**。注册不上应该降级（自己跑着，别被发现），
> 而不是整个进程退出。

注意 `platform-gateway` 保持默认 `true`——因为网关没有下游可用时完全没意义，早失败反而正确。
**这个选择要按服务角色分别判断，不能一刀切。**

### 11.8 这一章对应 JD 的哪条

第 ⑥ 条："熟悉分布式系统的常见问题：**幂等、租约与归属、最终一致、超时与重试、服务注册与发现**"。

---

## 第 12 章 lab-web：HTTP 与 SSE 的六个真问题

`lab-web`（:8187）里的 SSE 是**真的 `SseEmitter`**，页面用的是原生 `new EventSource(...)`，不是轮询模拟。

### 12.1 同步 vs 长轮询 vs SSE

| 方式 | 首字节时间 | 连接数 | 服务端成本 |
| --- | --- | --- | --- |
| 同步请求 | 立即（但要等全部算完） | 每次一个 | 低 |
| 长轮询 | 立即（但拿不到后续更新，要再发一次） | 频繁重建 | 中 |
| **SSE** | 立即，之后**服务端主动推多条** | 一条长连接 | 低（但占住连接） |

SSE 的本质是"一个不结束的 HTTP 响应体"，格式是纯文本：

```
data: {"n":1}\n\n
data: {"n":2}\n\n
```

### 12.2 SSE 的三个必配项

```java
@GetMapping(value = "/web/sse", produces = MediaType.TEXT_EVENT_STREAM_VALUE)
public SseEmitter sse() { ... }
```

| 配什么 | 不配会怎样 |
| --- | --- |
| `produces = text/event-stream` | 浏览器不认，`EventSource` 直接报错 |
| `Cache-Control: no-cache` | 中间层缓存住响应，你看不到后续消息 |
| **`X-Accel-Buffering: no`** | **nginx 会缓冲住整个响应**，直到连接关闭才一次性吐出来——**这是排查 SSE "不推送"最多的原因** |

另外网关那条路由要 `response-timeout: 300000`（本工程已配）。Spring Cloud Gateway 默认 30 秒会把长连接掐断，
现象是"刚连上 30 秒就断"。这个值和 SSE 的生命周期直接相关，见 5.4 的 per-route metadata。

`setTimeout`（SseEmitter 超时）也要设，否则连接永远不释放。

### 12.3 背压：SSE 没有原生背压

客户端消费慢 → 服务端还在往里写 → 内存里的缓冲区无限涨 → OOM。

**SSE 的协议层没有背压机制**（不像 TCP 有滑动窗口）。必须自己兜：

```java
// 有界队列 + 满了丢最旧
if (!queue.offer(event)) { queue.poll(); queue.offer(event); dropped++; }
```

页面上的"慢消费者"实验能看到 `dropped` 计数上升。**丢数据是可接受的，OOM 不是。**

### 12.4 超时链路：谁先触发

三层超时同时存在：

| 层 | 参数 | 作用 |
| --- | --- | --- |
| 连接 | `connectTimeout` | TCP 握手阶段 |
| 读 | `readTimeout` | 等对方第一个字节 |
| 异步 | `asyncTimeout` | Servlet 异步请求的总时长 |

**原则：内层必须比外层短**。否则外层先超时，你根本看不到内层真实的错误信息，
日志里全是"gateway timeout"而不是"下游 DB 慢"。这也是 5.4 里给 AI 单独配 180 秒而全局 300 秒的原因。

### 12.5 Keep-Alive 与"按连接限流"

用 `getRemotePort()` 去重可以数出真实连接数。实测：连续 10 次请求只用了 1 个 TCP 连接。

**副作用**：如果你按"连接数"做限流，Keep-Alive 会让它完全失效——一个连接可以打无限次请求。
按连接限流只适合"防资源耗尽"，防刷必须按 IP / token / 接口计数。

### 12.6 线程池参数：`commonPool` 是陷阱

| 配置 | 现象 |
| --- | --- |
| 4 线程 | 8 个并发请求，后 4 个明显排队 |
| 32 线程 | 全部并进，但线程数超过数据库连接池，迟早卡在拿连接 |
| **有界队列 + `CallerRunsPolicy`** | 队列满时由调用线程自己执行 → **自动降速**，不会无限堆积 |
| **`CompletableFuture` 不传 Executor** | 用 `ForkJoinPool.commonPool()`，**被别的任务拖慢**（并行度默认 CPU-1） |

最后一条最隐蔽：整个 JVM 只有一个 `commonPool`，你的业务和别人的流处理抢同一批线程。

### 12.7 HTTP 细节

- **charset 决定 body 怎么解码**。`Content-Type: application/json` 不带 charset 时按 UTF-8，
  但 `text/plain` 不带 charset 在部分客户端按 ISO-8859-1 —— 这就是本工程踩过的 PowerShell
  `Invoke-WebRequest` 把中文发成 `?????` 的原因（见 17.8）。
- **`X-Forwarded-For` 可以伪造**，只能用于打日志排查，**不能用来做安全判断**。
  要拿真实 IP 得靠反向代理的 `set_real_ip_from` + 可信代理链。

### 12.8 这一章对应 JD 的哪条

第 ⑥ 条："熟悉 **HTTP / SSE** 等网络编程，熟练使用 **Java 并发包**下的常用基础设施"
（并发部分见 12.6）。

---

## 第 13 章 lab-spring：Spring 的六个"用错不报错"

`lab-spring`（:8188）不抄文档。它把每个结论都在运行期**实测出来**，页面显示真实数字和真实异常报文。

### 13.1 生命周期：`BeanPostProcessor` 把初始化回调夹在中间

12 步时间轴（页面按真实调用顺序画，蓝 = Spring 调的，琥珀 = 你的代码）：

```
BeanNameAware
BeanFactoryAware
ApplicationContextAware
BeanPostProcessor.postProcessBeforeInitialization   ← 第一夹
@PostConstruct
InitializingBean.afterPropertiesSet
initMethod（@Bean(initMethod=...)）
BeanPostProcessor.postProcessAfterInitialization    ← 第二夹
SmartInitializingSingleton
ContextRefreshedEvent
ApplicationRunner
```

实现方式是自己写一个 `BeanPostProcessor` 记录时间戳，**夹住三个初始化回调**：

```java
public Object postProcessBeforeInitialization(Object bean, String name) {
    recorder.mark(name, "postProcessBeforeInitialization");
    return bean;
}
```

**为什么这个顺序重要**：`@PostConstruct` 里拿不到被后置处理器增强过的对象（那是第二夹之后的事），
所以在 `@PostConstruct` 里调本类的 `@Transactional` 方法**一定不走代理**。

### 13.2 依赖注入：同类型多个 Bean 的五种处理

| 方式 | 结果 |
| --- | --- |
| 字段名兜底（`paymentGateway paymentGateway` + Bean 名 `paymentGateway`） | 按名字匹配 |
| `@Qualifier("alipayGateway")` | 显式指定 |
| `List<PaymentGateway>` | **全部注入**，顺序是 Bean 定义顺序 |
| **`Map<String, PaymentGateway>`** | **key = Bean 名，value = 实例** ← 策略模式的标准写法 |
| `ObjectProvider<PaymentGateway>` | 延迟解析，可遍历，可给默认值 |

按类型直接取 `PaymentGateway` 会抛：

```
NoUniqueBeanDefinitionException: expected single matching bean but found 4:
  alipayGateway, mockGateway, paymentGateway, wechatGateway
```

页面上显示的就是这条真实报文。

> `Map<String, T>` 是 Spring 里实现策略模式的**最简方式**：新增一个策略只需加一个 `@Component`，
> 注册表自动更新，一行 `if/else` 都不用写。

### 13.3 自动装配：自己写一个 starter

`META-INF/spring.factories`：

```properties
org.springframework.boot.autoconfigure.EnableAutoConfiguration=\
com.example.cloud.lab.spring.config.MaybeAutoConfiguration
```

`MaybeAutoConfiguration` 里两个关键注解：

```java
@Configuration
@ConditionalOnProperty(name = "integrated.spring.greeting.mode", havingValue = "custom")
public class MaybeAutoConfiguration {
    @Bean
    @ConditionalOnMissingBean(GreetingService.class)     // ← 灵魂
    public GreetingService customGreeting() { ... }
}
```

**`@ConditionalOnMissingBean` 是整个自动装配体系的灵魂**：它让用户的定义优先于框架的默认值。
所有官方 starter 都靠这一条保证"可覆盖"。页面上能看到：

- 当前生效的是 `default` 还是 `custom`（由 yml 切换）；
- `spring.factories` 里**全部** `EnableAutoConfiguration` 条目（本模块那条高亮 `▶`）；
- 每个 `@Conditional*` 的判定结果。

### 13.4 设计模式在本工程里的真实位置

不举"动物叫"的例子，全部指向本项目真实代码：

| 模式 | 位置 |
| --- | --- |
| **策略** | `TwoLevelCacheManager.get(name, key, type, Supplier<V> loader)` —— 装载策略由调用方传入 |
| **模板方法** | `CommandHandler extends SimpleChannelInboundHandler<String>` —— 父类定骨架，子类填 `channelRead0` |
| **装饰器** | `ToolCallNudgeModel` 包 `ToolCallTextRecoveryModel` 包真模型 |
| **责任链** | Netty `ChannelPipeline` 的 5 个 handler |
| **工厂** | `AiConfig.buildDelegate(props)` 按 `provider` 造模型 |
| **建造者** | `ServerBootstrap.group(...).channel(...).option(...).childOption(...)` 链式 |
| **单例** | Spring 默认作用域（本项目所有 `@Component`/`@Service`） |
| **观察者** | `RedisMessageListenerContainer` 订阅 `integrated:cache:evict` |
| **代理** | AOP 与 `@Transactional` 的 CGLIB 代理 |
| **享元** | `Netty` 的 `ByteBuf` 池化分配器（`PooledByteBufAllocator` 默认开启） |

页面每张卡可点开，给"不用它会怎样" + 文字版 UML。

### 13.5 AOP 与代理：两种代理的实测差别

页面上 `proxyClass` 字段直接显示：

```
com.example.cloud.lab.spring.service.aop.BusinessService$EnhancerBySpringCGLIB$8f3c1a2e
```

- **有接口时默认 JDK 动态代理**，无接口时用 CGLIB（Spring Boot 2.x 默认 `proxyTargetClass=true`，一律 CGLIB）。
- **`private` 方法不能代理**：子类无法覆写 `private`，所以切面永远不触发。
- **`this` 自调用绕过代理**：`a();` 在类内部直接调用，不走代理对象，**`@Transactional` 因此失效**。

修法两种：把方法挪到另一个 Bean，或者注入自己（`@Lazy` 自注入）/ `AopContext.currentProxy()`。

### 13.6 `@Transactional` 的六种失效（页面每张卡都有 before/after 数字）

| 失效原因 | 现象 |
| --- | --- |
| **自调用**（`this.method()`） | 异常抛了但数据已提交 |
| **`private` / `final` 方法** | 切面没进去，等于没加注解 |
| **异常被 catch 吞掉** | 方法正常返回 → 提交 |
| **checked 异常** | 默认只回滚 `RuntimeException` 和 `Error`，`IOException` 不回滚 |
| **加在接口上** | CGLIB 代理不读接口注解 → 失效 |
| **跨线程** | 事务绑定在 `ThreadLocal` 上，子线程是另一个事务 |

```java
@Transactional(rollbackFor = Exception.class)   // ← 要覆盖 checked 异常必须显式写
```

本模块的 `TxDemoService`（714 行）用"手动 begin/commit/rollback + ThreadLocal 挂起账本"
等价模拟了六种场景，每张卡的 `result`/`badge` 都是运行期真算出来的（`rolled = before == after`），
不是写死的文案。

> **本工程真实踩过这条**：`AuthService.login` 曾经加了
> `@Transactional(rollbackFor = Exception.class)`，导致"先写失败计数再抛 `ApiException`"被回滚，
> **账号锁定功能从来没生效过**（详见 7.6）。

### 13.7 这一章对应 JD 的哪条

第 ② 条："代码功底扎实，熟悉 Java 与 **Spring Boot / Spring Cloud**，熟练掌握**面向对象设计和常用设计模式**，
**源码阅读能力强**"。

---

## 第 14 章 lab-ops：不用 actuator，手写一遍可观测

本机本地仓库**没有** `spring-boot-starter-actuator:2.7.18`、没有 `micrometer-registry-prometheus`、
没有 SkyWalking。所以这一层全部手写——**反而更容易看清原理**。

### 14.1 指标：四种类型的语义

| 类型 | 语义 | 例子 |
| --- | --- | --- |
| **Counter** | 只增不减 | `http_requests_total` |
| **Gauge** | 可增可减的瞬时值 | `queue_size`、`heap_used` |
| **Timer** | 记录耗时分布，能算 P50/P90/P99 | 接口耗时（实测 26 条序列） |
| **Histogram** | 固定桶计数 | 按 10ms/50ms/100ms/500ms/1s 分桶 |

`/ops/metrics/prometheus` 输出的是**标准 Prometheus exposition 文本格式**：

```
# HELP http_requests_total Total HTTP requests
# TYPE http_requests_total counter
http_requests_total{path="/ops/state",status="200"} 4
```

看过一次就明白那个格式多简单：`# HELP` / `# TYPE` + 一行一个样本。

**高基数是 Prometheus 的头号杀手**：如果把 `userId` 放进标签，几万个用户就是几万条时间序列，
Prometheus 直接被打死。标签只能是**有限枚举**（path、status、method）。

### 14.2 链路追踪：`ThreadLocal` 不会自动跨线程

```java
private static final ThreadLocal<Trace> CURRENT = new ThreadLocal<Trace>();
```

`TraceFilter` 从请求头读 `X-Trace-Id`（没有就生成），放进 `ThreadLocal`，响应时写回。

**两个必须知道的坑**：

1. **`ThreadLocal` 不跨线程**。页面上的 `/ops/trace/async` 实测对照：
   - 不传递：子线程里 `traceId = "-"`（断链）
   - 传递：`Tracer.wrap(Runnable)` 手动把 `Trace` 塞进子线程
2. **`finally` 必须 `remove()`**。Tomcat 线程池复用，不 remove 的话下一个请求会读到上一个请求的 traceId
   → **日志串号，排查时看到的是别人的链路**。

### 14.3 结构化日志：MDC 也是 `ThreadLocal`

单行 JSON 日志：

```json
{"ts":"2026-12-01T11:20:01.234","level":"INFO","traceId":"a1b2...","spanId":"c3d4","logger":"...","msg":"...","kv":{}}
```

MDC（Mapped Diagnostic Context）底层同样是 `ThreadLocal`，所以**一样有跨线程和泄漏问题**。
页面上 `/ops/log/mdc` 切到子线程后 MDC 是空的，现场把这件事演示出来了。

### 14.4 健康检查：liveness 与 readiness 必须分开

| 端点 | 语义 | 依赖挂了怎么办 |
| --- | --- | --- |
| `/ops/health/live` | **进程还活着吗** | **必须保持 200** |
| `/ops/health/ready` | **能接流量吗** | 返回 503 |

实测：停掉 Nacos 时 `/ops/health/ready` → **503**，而 `/ops/health/live` 仍然 **200**。

**为什么这个区分是生死攸关的**：如果只有一个健康端点且依赖挂了它返回失败，K8s 会认为容器挂了 →
**不停地重启容器** → 依赖恢复后你的服务还在重启循环里。正确做法是 readiness 摘流量、liveness 保持存活。

页面上 disk / nacos / redis 三个探针各显示耗时与红绿徽标（实测 26ms / 1ms / 3ms）。

### 14.5 JVM 自查：不用 arthas 也能看

| 接口 | 内容 |
| --- | --- |
| `/ops/runtime` | 堆 22.9M/244M(9.4%)、非堆 88.1M、GC 25 次累计 381ms(0.16%)、16 核 |
| `/ops/runtime/threads` | 175 线程按 `RUNNABLE`/`WAITING`/`TIMED_WAITING` 分组，死锁数 0 |
| `/ops/runtime/thread-dump` | 5 万字符纯文本线程栈，等价于 `jstack` |

死锁检测就是一行：

```java
long[] deadlocked = ManagementFactory.getThreadMXBean().findDeadlockedThreads();
```

### 14.6 部署脚本：为什么必须 `kill -15` 不能 `kill -9`

`deploy/` 下 7 个真实文件（不是伪代码）：`start-service.sh`、`stop-service.sh`、`healthcheck.sh`、
`log-rotate.sh`、`Dockerfile`、`docker-compose.yml`、`README.md`。

**`kill -9`（SIGKILL）的后果**：进程立刻死，`@PreDestroy` 不执行、Nacos 的注销请求发不出去 →
注册中心里留下一个**幽灵实例**，网关还会往它转发请求，要等约 60 秒才被摘除。
**这 60 秒里用户看到的是随机的 502。**

```bash
# 正确
kill -15 $PID
for i in $(seq 1 30); do kill -0 $PID 2>/dev/null || break; sleep 1; done
kill -9 $PID 2>/dev/null   # 只在 30 秒还没退时才强杀
```

### 14.7 目录穿越：白名单不是可选项

`/ops/deploy/scripts/{name}` 读文件，白名单挡掉 `evil.sh` 和 `../pom.xml`，都返回 **400 且不回显路径**：

```java
if (!ALLOWED.contains(name)) { throw ApiException.badRequest("不允许读取该文件"); }
```

**把用户输入拼进文件路径 = 目录穿越**。哪怕只是"读个脚本"，`../../etc/passwd` 也能读。

### 14.8 这一章对应 JD 的哪条

第 ⑦ 条："熟悉 **Linux 与 Shell 脚本**，熟悉 Git 工作流和 CI/CD，能独立完成服务部署，
并借助**日志和 APM**（如 SkyWalking）排查问题"。

---

## 第 15 章 数据层全景：MySQL / Redis / Caffeine 各管什么

### 15.1 三层职责划分

| 存储 | 存什么 | 断电会怎样 | 谁在用 |
| --- | --- | --- | --- |
| **MySQL 8** | 唯一事实源：用户/单位/角色/权限（`auth_*` 6 张表） | **不可丢** | 只有 auth（lab-auth，6 表）；其余 9 个 lab 与网关**不用库** |
| **Redis** | ① 缓存 L2 ② AI 会话记忆 ③ 登录会话 ④ 缓存失效广播 ⑤ 各 lab 的实验数据（`lab:*`、Stream） | 可丢（业务变慢/要重新鉴权/会话丢失/被强制重登，但不掉数据） | common 被 8 个 lab 使用（除 lab-netty）；各 lab 也直接用自己的 `StringRedisTemplate` |
| **Caffeine** | 缓存 L1（进程内，纳秒级） | 无所谓 | 同 Redis ① |

**判断一条数据该放哪里，问三个问题**：

1. 丢了会不会掉业务数据？→ 会 → MySQL。
2. 需要跨实例共享吗？→ 需要 → Redis（或 MySQL）；不需要 → Caffeine 就够。
3. 能接受多旧？→ 决定 TTL。

### 15.2 database-per-service

| 服务 | 库 | 表 |
| --- | --- | --- |
| lab-auth | `integrated_cloud` | `auth_user`、`auth_org`、`auth_role`、`auth_perm`、`auth_user_role`、`auth_role_perm` |
| lab-netty | **无** | 故意的：Netty 实验台不接数据库，免得"连不上库起不来"干扰实验（见第 8 章） |
| lab-ai / lab-redis / lab-mq / lab-distributed / lab-web / lab-spring / lab-ops | **无** | 学习台只用 Redis 或纯内存，不引 datasource——少一个依赖就少一类启动失败 |

**没有跨库 JOIN、没有分布式事务**——这是 11 个模块能保持简单的关键。
真正需要读库的只有 `lab-auth`；其余模块的数据要么在 Redis，要么在进程内（lab-ai 的样例数据、lab-spring 的内存账本）。
如果将来两个服务要互相读数据，走 HTTP 接口，而不是直接读对方库。

`integrated_cloud` 在 `schema.sql` 里用 `CREATE TABLE IF NOT EXISTS` + 幂等种子，配合：

```yaml
spring:
  sql:
    init:
      mode: always
      schema-locations: classpath:db/schema-mysql.sql
```

→ **服务启动自动建表/补种子，且可重复执行**。这让"换台机器拉起整套系统"变成一次 `run.bat`。

### 15.3 Redis 的 key 空间

| key / 频道 | 类型 | 用途 | TTL |
| --- | --- | --- | --- |
| `integrated:cache:{name}:{key}` | String(JSON) | 两级缓存的 L2 | 按 name（auth-user-bundle 600 / auth-org-tree 3600 …） |
| `integrated:cache:evict` | Pub/Sub 频道 | 缓存失效广播 | — |
| `integrated:ai:memory:{sessionId}` | String(JSON 数组) | AI 会话记忆 | 1800 秒 |
| `integrated:auth:token:{32位hex}` | String(JSON) | 登录会话（整个 SessionUser） | 7200 秒 |
| `integrated:auth:token:user:{userId}` | String | 反向索引：该用户最近一次登录的 token | 7200 秒 |

**命名规范**：`integrated:` 前缀 + 服务名 + 语义 + ID。
好处是运维可以直接 `redis-cli --scan --pattern 'integrated:ai:*'` 只看某个服务的键。

**lab 层自己的 key 空间**（全部以 `lab:` 开头，和业务 keyspace 完全分开）：

| key pattern | 由谁用 | 用途 |
| --- | --- | --- |
| `lab:keydesign:*` | lab-redis | 9.1 的 key 设计对照（good / bad 两组） |
| `lab:lua:*` | lab-redis | 9.2 的库存与销量计数 |
| `lab:pipeline:*` | lab-redis | 9.3 的批量写入样本 |
| `lab:delay:queue` / `lab:delay:fired` | lab-redis | 9.4 的 ZSET 延迟队列 |
| `integrated:mq:*` | lab-mq | 10.x 的六个实验（stream / group / dead-letter / idempotent） |

> 分成两段前缀的好处：`redis-cli --scan --pattern 'lab:*'` 一次清掉所有学习数据，
> 不会误删 `integrated:auth:token:*` 这种登录会话数据。lab-redis 的 `/redis/admin/reset` 就只删 `lab:*`。

### 15.4 Nacos 注册中心

```yaml
spring:
  cloud:
    nacos:
      discovery:
        server-addr: 127.0.0.1:8848
        namespace: public
```

**10 个可运行服务全部注册**（网关 + 9 个 lab，都能被网关 `lb://服务名` 找到），实际同时启动数受内存限制——见 17.3 的分组启动。

```bash
curl "http://127.0.0.1:8848/nacos/v1/ns/service/list?pageNo=1&pageSize=20&namespaceId=public"
# {"count":10,"doms":["lab-ai","lab-auth","lab-distributed","lab-mq","lab-netty",
#                      "lab-ops","lab-redis","lab-spring","lab-web","platform-gateway"]}
```

**一个容易忽略的对齐**：`spring.application.name` 必须与网关 `uri: lb://<name>` 里的名字**逐字一致**。
写错的表现是网关报 `503 Service Unavailable` + 日志 `Unable to find instance for xxx`。

### 15.5 每个服务需要什么环境（依赖矩阵）

这一节的内容**全部是实测出来的**，不是看 pom 推的。方法：给每个服务用空闲高位端口另起一个 jar，把目标中间件指向一个死端口（`--spring.redis.port=6399`、`--spring.cloud.nacos.discovery.server-addr=127.0.0.1:18848`、把 datasource url 改成不存在的库），**启动后等 20 秒以上**再判断"进程是否还活着 / 端口是否还在监听 / 健康检查是否 200"。

> 为什么非得等 20 秒：缺陷一的那个 bug，启动瞬间端口是监听的、请求还 200，十几秒后进程才自杀。只探一次会得到假绿——这个教训本身比结论更值钱。

| 服务 | 端口 | Nacos | MySQL | Redis | 其它 | 一句话 |
|---|---|---|---|---|---|---|
| platform-gateway | 8088 | **必需** | 不需要 | **不需要** | JDK 1.8 | pom 里就没有 `spring-boot-starter-data-redis`，日志里连"两级缓存初始化"都不出现 |
| lab-ai | 8182 | **必需** | 不需要 | 需要（软） | Ollama 11434（仅 `provider=local`） | 会话记忆 `RedisChatMemoryStore` 在 Redis；工具数据是进程内样例，不连别的服务；yml 里没有 datasource |
| lab-auth | 8181 | **必需** | **必需** `integrated_cloud` | 需要（软） | JDK 1.8 | 唯一带 datasource 的服务，六张 `auth_*` 表 |
| lab-netty | 8183 + TCP 9198/9199 | **必需** | 不需要 | 不需要 | JDK 1.8 | 不引 common，所以也没有 Caffeine/Redis；用 `ApplicationReadyEvent` 起两条 TCP 服务 |
| lab-redis | 8184 | **必需** | 不需要 | **必需** | JDK 1.8 | 整个模块就是 Redis 实验；Redis 挂了实验全部无意义 |
| lab-mq | 8185 | **必需** | 不需要 | **必需** | JDK 1.8 | 用 Redis Stream 当 MQ；`/mq/state` 例外地**在 Redis 挂了时仍返回 200**，错误原文放 `data.redisError` |
| lab-distributed | 8186 | 需要（已设 `fail-fast: false`） | 不需要 | **必需** | JDK 1.8 | 幂等/租约/Saga/雪花 ID 全用 Redis；注册失败不影响启动 |
| lab-web | 8187 | **必需** | 不需要 | 不需要 | JDK 1.8 | 纯内存 + `SseEmitter`，不碰任何外部存储 |
| lab-spring | 8188 | **必需** | 不需要 | 不需要 | JDK 1.8 | 纯内存；事务实验用"内存账本"模拟，正是为了能演示失效场景 |
| lab-ops | 8189 | **必需** | 不需要 | 不需要 | JDK 1.8 | 手写指标/链路；健康检查会探 Nacos 与磁盘，探针失败只影响 `/ops/health/ready` |

`platform-common` 是 jar 库，**不单独启动**，被 8 个 lab 依赖（lab-netty 与 platform-gateway 故意不依赖）。

#### 三个中间件的"硬度"不一样，这个区别很重要

| 中间件 | 硬度 | 挂了会怎样 | 现场证据 |
|---|---|---|---|
| **Nacos** 8848+9848 | 硬依赖，**10 个服务全中**（`lab-distributed` 被单独设成 `fail-fast: false` 的例外） | 全部起不来；gateway 更迷惑——端口监听约 30 秒后才退出 | `NacosServiceRegistry.register` 抛 `NacosException: Client not connected, current status:STARTING` |
| **MySQL** 3306 | 硬依赖，**1 个**带 datasource 的服务（lab-auth） | 2 秒内退出 | `spring.sql.init.mode=always` 在启动期建表 → 连不上库 → `HikariPool - Exception during pool initialization` → `Failed to execute database script` → `Application run failed` |
| **Redis** 6379 | **软依赖** | 进程照常起、接口照常 200，退化成本地缓存 + 直查库；只有跨实例失效广播失效 | 见 4.8「Redis 挂掉时会发生什么」 |
| **Ollama** 11434 | 软依赖，且只在 lab-ai 且 `provider=local` 时 | 进程不受影响、`/ai/state` 仍 200，只有发对话返回 `ConnectException: Failed to connect to /127.0.0.1:11434` | `provider=mock` 时完全不需要 Ollama |

这个"硬度分层"其实是设计的意图：**注册中心与数据库是启动必需品，缓存不是**。所以 Redis 那一层的所有代码路径（`TwoLevelCacheManager` 的读写、`SessionService` 的本机兜底、失效广播）都必须能吞掉连接异常——这也是 4.x 那两个缺陷值得写进总账的原因：它们把这个意图破坏了。

#### 不想起 Nacos 也能单机调试

```
--spring.cloud.nacos.discovery.enabled=false
```

实测所有服务都 alive / listen / HTTP 200。代价是没有服务发现，网关的 `lb://` 路由会失败，只能直连各服务端口调单个服务。

另一种写法（保留注册代码路径但指向不存在的地址）也实测有效：

```
--spring.cloud.nacos.discovery.server-addr=127.0.0.1:18848 --spring.cloud.nacos.discovery.register-enabled=false
```

#### 配置前缀：2.7 是 `spring.redis.*`，不是 `spring.data.redis.*`

本项目用 Spring Boot 2.7.18，Redis 配置前缀是 **`spring.redis.*`**；`spring.data.redis.*` 是 Boot 3 才改的。写成后者时 2.7 **静默忽略**，参数不生效、连的还是 6379。

第一次测 Redis 依赖就是被这个坑骗了：几个服务"在 Redis 死端口下全部启动成功、登录还能 200"，看起来像 Redis 可有可无，实际是参数根本没进去。**验证配置是否生效，不能只看行为符合预期，还要看反例是否真的打破了预期**——这也是为什么后来测每一个中间件都用了"死端口 + 等 20 秒"这种能证伪的设计。

---

## 第 16 章 踩坑总账（按现象索引）

排查时按"看到什么"查这张表，再去对应章节看详情。

| # | 现象（你会看到什么） | 根因 | 修法 | 详见 |
| --- | --- | --- | --- | --- |
| 1 | 网关重启后首批请求 500 | `NamedContextFactory` 在 NIO 线程懒创建 lb 上下文 | `LoadBalancerWarmup` 预热 + phase `MAX_VALUE-2` | 5.3 |
| 2 | `/ai/chat` 冷启动 504 | 全局 30s 超时 < 模型加载 29s | per-route `metadata.response-timeout: 180000` | 5.4 |
| 3 | 命令行覆盖 route metadata 启动失败 | `metadata` 松散绑定不支持部分覆盖 | 只能改 yml | 5.4 |
| 4 | `exceeded 100 sequential tool executions` | 记忆里丢了 tool 消息 | 完整序列化四种消息 | 6.5A |
| 5 | `text cannot be null or blank` + 每轮丢上下文 | `AiMessage.from(null, list)` | `isBlank(text) ? from(list) : from(text, list)` | 6.5B |
| 6 | `answer` 里直接出现工具调用 JSON | 小模型把 tool_call 写成文本 | temperature=0 + 提示词 + `ToolCallTextRecoveryModel` | 6.5C |
| 7 | 多轮会话里编造不存在的员工 | 历史消息诱导跳过工具 | `ToolCallNudgeModel` 强制重试 + 固定兜底文案 | 6.5D |
| 8 | 回答里出现"我需要先调用 findOrg" | 把重试结果当回答返回 | 两次都不调 → 固定兜底文案 | 6.5D |
| 9 | 工具重载报 `Tools are currently not supported` | 自定义模型没重写 default 的带工具重载 | 重写 `generate(messages, specs)` | 6.6 |
| 10 | 调 `lb://` 服务报 `UnknownHostException` | 缺 `spring-cloud-starter-loadbalancer`（缺它**不报错**，运行时才找不到服务名） | 补依赖（lab-distributed 显式用 `LoadBalancerClient` 时同样要引） | 6.9E |
| 11 | `JSONObject cannot be cast to JSONArray` | tenures 数据是 Map（按工号为键），不是数组 | `parseObject` 后遍历 keySet | 6.9F |
| 12 | `-pl` 单模块构建找不到 `platform-common` | 公共库没 install | 加 `-am` | 3.3 |
| 13 | 别的模块拿不到 `@Configuration` | Spring Boot 不扫描其它 jar | `META-INF/spring.factories` | 3.4 |
| 14 | 网关起不来 / 容器被顶掉 | 网关（WebFlux）依赖了带 servlet-web 的 common | 网关不依赖 common | 2.2 |
| 15 | 日志中文乱码 | `-Dfile.encoding=UTF-8` 写在 `-jar` 之后 | 放到 `-jar` 之前 | 17.8 |
| 16 | `.bat` 里 `cd /d %~dp0` 失效、报 `'/' is not recognized` | `chcp 65001` + UTF-8 中文导致字节偏移错乱 | `.bat` 一律纯 ASCII | 17.8 |
| 17 | 用 PowerShell 改 java/yml 后中文全成乱码 / 带 BOM | PS 5.1 按 GBK 读 UTF-8，`Set-Content -Encoding UTF8` 又加 BOM | 用编辑器工具改；BOM 用 `WriteAllBytes($f,$b[3..])` 剥 | 17.8 |
| 18 | `timeout` 在批处理里报 `Input redirection is not supported` | stdin 被重定向 | 用 `ping -n N 127.0.0.1 >nul` 等待 | 17.8 |
| 19 | `mvn` 打包报 `Unable to rename '…jar' to '…jar.original'` | 旧进程还占用着 jar | 先 `stop.bat` 再打包 | 17.8 |
| 20 | 改角色权限后，在线用户全部 401 | 用"踢会话"实现权限生效，多标签页还踢不干净 | 拦截器每请求 `resolve` 权限包，只失效缓存不删会话 | 7.5 |
| 21 | 密码连续错 5 次也不锁账号 | `@Transactional` + "先写计数再抛异常" → 计数被回滚 | 去掉该方法的事务注解 | 7.6 |
| 22 | jar 里的 `rbac.html` 一直是旧版 | Maven 资源插件按时间戳判断，源文件比 target 副本旧就跳过复制 | 删 `target/classes/static/rbac.html` 再 package | 7.8 |
| 23 | 调过一次单位树接口后，扁平单位接口返回嵌套结构 | `nestedTree()` 直接在缓存持有的 `OrgNode` 实例上挂 `children` | 先在缓存对象上浅拷贝，再在副本之间组树（`copyWithoutChildren()`） | 7.7 |
| 24 | Redis 连不上，带 `platform-common` 的服务全部起不来（`Failed to start bean 'cacheEvictListenerContainer'`） | `RedisMessageListenerContainer` 是 `SmartLifecycle`，refresh 末尾 `start()` 同步连 Redis，异常让整个 refresh 失败；且失败发生在端口监听之后，只探一次会得到假绿 | 子类化容器、只重写 `start()` 并吞掉异常 | 4.8.1 |
| 25 | Redis 明明正常，日志却说"缓存失效广播订阅失败：`Subscriber not created`"，跨实例 evict 失效 | 第一版修法把容器 bean 换成了 `SmartLifecycle` 包装对象，Spring 就不再调容器的 `afterPropertiesSet()`（创建 `Subscriber` 的地方） | bean 必须仍是容器类型（子类），不能换成包装 | 4.8.2 |
| 26 | `state` 里 `connections=1`，但 `broadcast` 返回 `sent=0`、socket 收不到广播 | `ChannelGroup` 从来没 `add` 过（一直是空集合），连接数是 `ServerStats` 另算的，两套计数互相矛盾 | `channelActive` 里 `channels.add(ctx.channel())`（关闭时 ChannelGroup 自己会移除） | 8.7 |
| 27 | 第一条 TCP 命令必失败（`ERR:unknown command [\uFEFFPING]`），后续都正常 | .NET `StreamWriter` 在流开头写 UTF-8 BOM（`EF BB BF`），`String.trim()` 只处理 ≤0x20，去不掉 `U+FEFF` | 协议层加 `stripBom(line)`，首字符是 `\uFEFF` 就 `substring(1)` | 8.7 |
| 28 | 并发实验数字对、但结论文案胡说（把 2 线程分担讲成"比串行快"） | 用 `max`（已含排队时间）当单条基准，`max × 轮次` 比实测大好几倍 | 基准改用 `min`（没排队的那个样本） | 8.5 |
| 29 | 页面显示的 `httpPort` 与实际不符 | `System.getProperty("server.port")` 在端口来自 `application.yml` 时返回 `null`，代码悄悄退回默认值 | 改 `@Value("${server.port:8183}")` | 8.7 |
| 30 | 判断 Netty 服务就绪时"看起来启动成功、实际 TCP 没起" | HTTP 8085 先 LISTEN，9198/9199 要等 `ApplicationReadyEvent` 才绑端口 | 就绪判据探 **9199**，不要探 8183 | 8.3 |
| 31 | pipeline 抛 `RedisPipelineException`，但数据已经写进去了 | pipeline 只是"打包发送"，服务端逐条执行，**不是原子操作** | 当成"可能部分成功"处理；要原子性用 Lua / MULTI-EXEC | 9.3 |
| 32 | 不用 Lua 扣库存，100 件卖出了 103 件 | `GET` → 判断 → `DECRBY` 三次往返之间有窗口 | 判断+扣减放进 Lua（Redis 单线程，脚本内不插命令） | 9.2 |
| 33 | Cluster 下同一用户的多个 key 报 `CROSSSLOT` | key 里没写 hash tag，CRC16 算出不同 slot | `business:entity:{1001}:field`——**只有花括号里的内容参与 CRC16** | 9.1 |
| 34 | 服务被 `kill -9` 后约 60 秒内用户看到随机 502 | 没走优雅停机，`@PreDestroy` 与 Nacos 注销都没执行，注册中心留幽灵实例 | `kill -15` + 轮询等待，30 秒还不退才 `kill -9` | 14.6 |
| 35 | 依赖挂了 K8s 不停重启容器，恢复了还在重启循环 | 只有一个健康端点，依赖失败时它返回失败，被当成"进程挂了" | **liveness 与 readiness 分开**：`live` 恒 200，`ready` 在依赖失败时 503 | 14.4 |

---

## 第 17 章 怎么验证一套微服务真的通了

"接口返回 200"是不够的。下面这套顺序是**从基础设施往业务递进**，任何一层不过，后面的都不用看。

### 17.1 中间件（4 个）

| 检查 | 命令 | 期望 |
| --- | --- | --- |
| MySQL | `mysql -uintegrated -pIntegrated@2026 --protocol=tcp -h 127.0.0.1 -P 3306 -e "SELECT 1"` | 1 |
| Redis | `redis-cli ping` | `PONG` |
| Nacos | `curl http://127.0.0.1:8848/nacos/v1/console/health/readiness` | `200 OK` |
| Ollama（可选） | `curl http://127.0.0.1:11434/api/tags` | 含 `qwen2.5:1.5b` |

### 17.2 构建（一条命令）

```bash
mvn -B -f D:\code\init-code\pom.xml -o clean package
# 期望：12 个 reactor 条目（microservice-lab 父 + 11 个模块）全 SUCCESS；Tests run: 42, Failures: 0, Errors: 0
```

### 17.3 启动与注册

**10 个可运行服务建议按组起**：本机 15.9 GB 内存，每个 Spring Boot 服务常驻 180–240 MB；10 个全起实测约 2.1 GB（加 Nacos 约 2.5 GB），能起来，但留给 MySQL / Redis / IDE 的余量会很小。
所以 `run.bat` 按组启动，网关永远第一个起；全量验证时再用 `run.bat all`：

```bash
run.bat auth    :: gateway + lab-auth                        （2 个，默认组，约 0.6 GB）
run.bat netty   :: gateway + lab-netty                       （2 个）
run.bat ai      :: gateway + lab-ai                          （2 个；工具数据是进程内样例）
run.bat data    :: gateway + lab-redis + lab-mq + lab-distributed
run.bat http    :: gateway + lab-web + lab-spring + lab-ops
run.bat lab     :: gateway + 9 个学习台                      （10 个，最重）
run.bat all     :: 与 lab 相同，全部 10 个可运行服务         （要 3 GB 以上空闲内存）
stop.bat        :: 停掉 8088 + 8181-8189 + 9198/9199 上所有监听进程
```

`run.bat` 三个细节：

| 细节 | 为什么 |
| --- | --- |
| 每个 JVM 带 `-Xmx256m -XX:+UseSerialGC` | 10 个服务若用默认堆，常驻会翻倍；学习台的负载完全不需要大堆 |
| `:start_one` 先 `netstat` 判端口 | 已监听的直接 `[skip]`，重复执行 `run.bat` 不会起两套 JVM 抢端口 |
| 首次判据看 `lab/lab-ops/target/lab-ops.jar` | lab-ops 在 reactor 最后，它存在 ≈ 11 个模块都打好了 |

| 检查 | 期望 |
| --- | --- |
| 8088 LISTENING（网关先起） | ✅ |
| 按组起的那些端口全 LISTENING | ✅ |
| 8183 起来了不代表 Netty 就绪 | **要探 9198/9199**——HTTP 先监听，TCP 要等 `ApplicationReadyEvent`（见 8.3） |
| Nacos `service/list` | `count` 等于本组起的服务数（`run.bat all` 时是 10；gateway 也在内） |
| **本组每个 out.log 里 `ERROR\|Exception` 计数** | **全部 0** ← 这条最重要 |
| 带 Redis 的服务日志里有"缓存失效广播已订阅" | ✅ 有 = 订阅成功；没有这条说明 `start()` 抛过异常（见 4.8.2） |

### 17.4 十个短路径与对外地址

**短路径统一 302**（`HomeController` 白名单映射，只匹配单段小写路径，所以不会抢走 `/redis/state` 这类接口）：

| 短路径 | → | 说明 |
| --- | --- | --- |
| `/` | `/home.html` | **统一导航首页**：11 张模块卡（platform 2 + lab 9） + 端口 + 在线状态 + JD 映射 |
| `/rbac` | `/rbac.html` | 权限管理台（lab-auth） |
| `/netty` | `/netty.html` | Netty 学习控制台 |
| `/redis` | `/redis.html` | Redis 四实验 |
| `/mq` | `/mq.html` | 消息队列六实验 |
| `/dist` | `/dist.html` | 分布式六实验 |
| `/web` | `/web.html` | HTTP/SSE 六实验 |
| `/spring` | `/spring.html` | Spring 深水区六实验 |
| `/ops` | `/ops.html` | 可观测六实验 |
| `/home` | `/home.html` | 首页的别名（走白名单兜底） |
| 其它任意名（如 `/nope`） | **404** | 白名单之外一律 404，不做"任意名 + .html"拼接 |

**接口类地址**（经网关，`/redis/state` 这类不会被短路径抢走）：

| 地址 | 期望 |
| --- | --- |
| `GET /home.html` | 200，约 30 KB |
| `GET /ai/state` | `provider=mock`（或 local/cloud） |
| `GET /auth/state` | `userCount=6, orgCount=6, roleCount=4, permCount=21`（免登录） |
| `GET /netty/state` | 两条 TCP 的 `running=true`、`connections`、`bytesIn/bytesOut` |
| `GET /redis/state` | `service=lab-redis`、Redis 版本/mode/clusterEnabled、`labKeyCount` |
| `GET /mq/state` | Redis 挂了也返回 200，错误放 `data.redisError` |
| `GET /dist/state` / `/web/state` / `/spring/state` / `/ops/state` | 各自 `service` 字段正确 |

### 17.5 缓存三层证据（见 4.7）

minimal 分支里没有 `/cache` 统计端点（原 app-yqt 的演示台随 app 层一起剥离了），所以缓存证据改为 **日志 + Redis key 存活 + 失效广播订阅数** 三条，在 `lab-auth` 上做（它是唯一真的用两级缓存做业务缓存的 lab）：

1. `redis-cli --scan --pattern "integrated:cache:auth-org-tree:*"` 第一次查树之后非空（L2 已写入）；
2. 改一次单位后再查为空（`evictAll` 生效），同时 `integrated:auth:token:*` 仍在（不误删）；
3. `redis-cli PUBSUB NUMSUB integrated:cache:evict` 等于在跑的 lab 实例数（每个 JVM 一个订阅）。

失败不缓存那条（`loader` 返回 null 不写 L2）靠的是代码里那一行判断 + `TwoLevelCacheManager` 的 `misses` 计数，minimal 分支没有 HTTP 入口能直接看到它——要看数就自己加一个只读端点（练习见第 19 章，方向同 4.7 的四步验证）。

### 17.6 AI 服务

```bash
# 不经模型，先证明工具本身可用
curl -X POST http://localhost:8088/ai/tool -d '{"tool":"summary"}'
# → "当前主数据：单位 3 个，员工 2 人，任职记录 3 条。"

# 真实对话
curl -X POST http://localhost:8088/ai/chat -d '{"sessionId":"s1","question":"主数据里有多少个单位和员工？"}'

# 会话记忆
curl "http://localhost:8088/ai/session?sessionId=s1"
# → messages 增长、ttlSeconds 接近 1800
```

**四层防护的运行期证据**（日志里能搜到）：

```
[AI-GUARD] 模型把工具调用写成了文本，已还原为真实调用：name=… arguments=…
[AI-NUDGE] 业务问题未调用工具，强制重试一次。类型=…
[AI-NUDGE] 模型首次未调工具，已强制重试并成功发起工具调用。…
[AI-NUDGE] 模型两次都未调工具，改用确定性兜底回答。…
```

### 17.7 Netty 服务（这个服务的"通了"要看三样）

HTTP 接口 200 只能算"控制面活了"，TCP 那两条要单独验：

| # | 检查 | 命令 / 做法 | 期望 |
| --- | --- | --- | --- |
| 1 | 两条 TCP 都绑上端口 | `Get-NetTCPConnection -LocalPort 9198,9199 -State Listen` | 各一条 |
| 2 | 裸协议往返 | `telnet 127.0.0.1 9199` 后依次敲 `PING` / `TIME` / `ECHO 中文` / `SLOW 250` / `WHO` / `BYE` | `WELCOME blocking` → `PONG` → `TIME:…` → `ECHO:中文` → `SLOW:DONE:250` → `WHO:1` → `BYE:closing` |
| 3 | **广播真的发出去**（这是缺陷 1 的回归点） | 终端保持连着 9199，另开一个 `POST /netty/broadcast {"server":"blocking","message":"hi"}` | 返回 `sent=1`，**终端里冒出 `[广播] hi` 这一行**。`sent=0` 就是 ChannelGroup 没 add（见 8.7） |
| 4 | 延迟实验能测出差距 | `POST /netty/lab/latency {"server":"blocking","command":"SLOW 300","concurrency":8}` 与 `server=offloaded` 各一次 | blocking ≈ `min×4`、offloaded ≈ `min×2`，比值 **≈2×**（`businessThreads/workerThreads = 4/2`） |
| 5 | ByteBuf 7 步数字自洽 | `POST /netty/lab/bytebuf` | `readableBytes` 5 → 4；`retain` 后 `refCnt=2`；最后一次 `release` 后 `refCnt=0` |
| 6 | 管线顺序 | `GET /netty/lab/pipeline` | 每条 5 个 handler，顺序 idle → frame → decoder → encoder → handler |

> **第 3 项是唯一必须"两个终端同时动"的检查**，也最容易被漏掉：
> 只看 `broadcast` 返回 200 是不够的——缺陷 1 时代它一直返回 200，只是 `sent=0`。

### 17.8 环境坑（Windows 专项）

| 坑 | 现象 | 解决 |
| --- | --- | --- |
| `-Dfile.encoding=UTF-8` 位置 | 日志中文乱码 | 必须写 `java -Dfile.encoding=UTF-8 -jar x.jar`（**在 `-jar` 之前**） |
| `.bat` 编码 | `cd /d %~dp0` 失效、`'/' is not recognized` | **`.bat` 写纯 ASCII**，不要 `chcp 65001`+中文 |
| `timeout` 命令 | `ERROR: Input redirection is not supported` | 用 `ping -n 36 127.0.0.1 >nul` |
| PS 5.1 改文件 | 中文变乱码 / 多出 BOM（239,187,191） | 用编辑器工具改；剥 BOM：`[IO.File]::WriteAllBytes($f,$b[3..($b.Length-1)])` |
| 打包时 jar 被占用 | `Unable to rename '…jar' to '…jar.original'` | 先 `stop.bat` |
| `mysql.exe -h127.0.0.1` | `Unknown MySQL server host '127'` | 写 `-h "127.0.0.1"` |
| `my.ini` 加 `skip-name-resolve` | root 从 127.0.0.1 报 `ERROR 1130` | 去掉该行 |
| `mysql.exe -p` | stderr 有 `[Warning] Using a password…`，PS 报 NativeCommandError 但 exit=0 | SQL 实际成功，不要误判 |
| `Start-Process` | `找不到与参数名称"Workdir"匹配的参数` | 参数是 `-WorkingDirectory` |
| `[System.Net.Http.HttpClient]::new()` | 找不到类型 | 用 `[System.Net.HttpWebRequest]::Create($u)` |

---

## 第 18 章 代码地图：按学习优先级排序

### 18.1 第一优先级（必读）

**平台 + 入口**（读完能维护 80% 的公共逻辑）：

| 文件 | 行数 | 为什么排第一 |
| --- | --- | --- |
| `platform/platform-common/…/cache/TwoLevelCacheManager.java` | 229 | 全项目唯一共享技术资产；三条铁律都在这里 |
| `platform/platform-gateway/…/config/LoadBalancerWarmup.java` | 112 | 启动时序坑（5.3）的现场：为什么首批请求会 500 |
| `lab/lab-ai/…/config/AiConfig.java` | 148 | 四层装饰链的装配，一句话看懂整个 AI 模块 |
| `lab/lab-auth/…/support/AuthInterceptor.java` | 207 | 认证 + 功能权限 + 每请求刷新权限包（7.5 的修法现场） |
| `lab/lab-netty/…/core/NettyServer.java` | 220 | 一个类看完 Netty 服务端五步：boss/worker、管线 5 个 handler、bind().sync()、优雅关闭、ChannelGroup 广播 |

**每个 lab 模块的"唯一入口"**（想理解某一章，从这一个文件读起）：

| 文件 | 行数 | 一句话 |
| --- | --- | --- |
| `lab/lab-redis/…/service/LuaLab.java` | 284 | 超卖对照的完整实现（9.2），两个版本并排跑 |
| `lab/lab-mq/…/service/ConsumerGroupLab.java` | 332 | `>` 与 `0` 的区别、`XACK` 不删消息（10.2 / 10.3） |
| `lab/lab-distributed/…/service/LeaseLab.java` | 432 | 租约 + fencing token 拒绝旧持有者写入（11.2） |
| `lab/lab-web/…/web/*Controller.java` | — | `SseEmitter` 的三个必配项与背压兜底（12.2 / 12.3） |
| `lab/lab-spring/…/config/TimingBeanPostProcessor.java` | 85 | 把 `@PostConstruct → afterPropertiesSet → initMethod` 夹在中间的探针（13.1） |
| `lab/lab-ops/…/metrics/MetricsRegistry.java` | 575 | 手写四种指标类型 + Prometheus 文本输出（14.1） |

### 18.2 第二优先级（改需求必然要看）

| 文件 | 行数 | 关注点 |
| --- | --- | --- |
| `lab/lab-ai/…/model/ToolCallNudgeModel.java` | 239 | 兜底层的完整推理过程（注释写得最细） |
| `lab/lab-ai/…/memory/RedisChatMemoryStore.java` | 232 | 坑 A / 坑 B 的现场 |
| `lab/lab-ai/…/tool/MasterDataTools.java` | 276 | 三个 `@Tool` + 样例数据 + 三级宽松匹配；`summary()` 的 tenures Map 解析（6.9F） |
| `lab/lab-auth/…/service/PermissionService.java` | 187 | 数据权限四档摊平 + "范围配不全就退化成仅本人" |
| `lab/lab-auth/…/service/SessionService.java` | 240 | Redis 会话 + 反向索引 + 降级本地 |
| `lab/lab-auth/…/service/OrgService.java` | 383 | ORG_PATH 前缀匹配 + 环检测 + 子树重算 + **树形接口必须在副本上组装**（7.7） |
| `lab/lab-auth/…/store/AuthStore.java` | 578 | RBAC 全部 SQL，含 `AND 1 = 0` 这条越权防御 |
| `lab/lab-netty/…/core/CommandHandler.java` | 241 | `Sharable` handler + "业务在 EventLoop 还是独立线程池"的那一行分支（8.5） |
| `lab/lab-netty/…/service/LatencyLabService.java` | 235 | 并发压测的正确做法：固定线程池 + `CountDownLatch` 同时放行（顺序发测不出差别） |
| `lab/lab-netty/…/service/ByteBufLabService.java` | 139 | 双指针 + 引用计数的 7 步实拍，比任何文档都直观 |

### 18.3 第三优先级（了解即可）

`platform/platform-gateway/**`（除 `LoadBalancerWarmup` 外是配置 + `HomeController` 短路径白名单），
`lab/lab-netty/**` 余下的 `NettyProbeClient`（每次新建连接的探针客户端）、`NettyServerRegistry`、`ServerStats`、`model/*`（纯数据类）。

lab 层余下的类（每个模块除入口外通常还有 5–25 个配套类，按需查）：
`lab-redis` 的 `KeyDesignLab` / `PipelineLab` / `DelayQueueLab`；
`lab-mq` 的 `StreamBasicsLab` / `BacklogLab` / `RetryDeadLetterLab` / `IdempotentLab` / `DelayQueueLab`；
`lab-distributed` 的 `IdempotencyLab` / `EventualConsistencyLab` / `RetryLab` / `DiscoveryLab` / `DistributedIdLab`；
`lab-spring` 的 `LifecycleLab` / `DiLab` / `AutoConfigLab` / `PatternLab` / `AopLab` / `TxLab`（+ `tx/TxDemoService` 642 行）；
`lab-ops` 的 `Timer` / `Histogram` / `MetricsFilter` / `Tracer` / `TraceFilter` / `SpanCollector` / `StructuredLogger` / `HealthAggregator` / `NacosHealthIndicator` / `DiskHealthIndicator` / `RuntimeLab` / `DeployDocService`。
`lab-auth` 的 `AuthController` / `OrgController` / `RoleController` / `UserController` / `StateController` + `AuthStore` 之外的 `store/*` 查询类；
`lab-ai` 的 `MockChatModel` / `ToolCallTextRecoveryModel` / `AiProperties` / `AiController`。

> 读 lab 层的顺序建议：**先看 Controller 的接口清单 → 再看入口 Service 的一个方法 → 最后才看配置类**。
> 反过来（先读 500 行的 `MetricsRegistry`）会被淹没在细节里。

### 18.4 按问题找文件

| 我想改… | 去看 |
| --- | --- |
| 表结构 | 只有一处：`lab/lab-auth/src/main/resources/db/schema-mysql.sql` |
| 缓存 TTL / 开关 | `lab/lab-auth/src/main/resources/application.yml` 的 `integrated.cache` |
| 网关路由 / 超时 | `platform/platform-gateway/src/main/resources/application.yml` |
| 网关短路径白名单 | `platform/platform-gateway/…/HomeController.java` 的 `PAGES` |
| 换大模型 | `lab/lab-ai/src/main/resources/application.yml` 的 `integrated.ai.provider` + `local/cloud` 段 |
| AI 的行为约束 | `system-prompt`（提示词）+ `ToolCallNudgeModel`（代码兜底） |
| AI 工具的数据 | `MasterDataTools` 的 `SAMPLE_ORGS` / `SAMPLE_EMPLOYEES` / `SAMPLE_TENURES` |
| 登录 / 权限判定 | `AuthInterceptor`（认证 + 功能权限）+ `PermissionService`（数据权限） |
| 权限点清单 | `lab/lab-auth/src/main/resources/db/schema-mysql.sql`（种子即配置） |
| 单位接口返回结构（扁平 vs 嵌套） | `OrgService.nestedTree()` —— 树形结果必须在副本上组装，不能改缓存对象 |
| Netty 的管线 / 命令 | `NettyServer.initChannel`（管线顺序）+ `CommandHandler`（命令分支） |
| Netty 的线程模型对比实验 | `NettyServer` 的 `offloaded` 布尔 + `LatencyLabService.explain`（结论文案怎么算出来的） |
| 加一个新服务 | 网关 yml 加路由 → 新模块 pom/yml/启动类 → `run.bat`/`stop.bat` 加端口 |

---

## 第 19 章 练习题与自测题

### 19.1 动手练习（从易到难）

| # | 难度 | 题目 | 提示 |
| --- | --- | --- | --- |
| 1 | ⭐⭐ | 新增一个"离职员工查询"工具 `findResignedEmployee` 给 AI 服务 | 仿 `MasterDataTools.findEmployee`；`@Tool` 注解；记得写测试 |
| 2 | ⭐⭐ | 把 `TwoLevelCacheManager.evictAll` 里的 `redis.keys()` 换成 `SCAN` | 用 `RedisTemplate.execute(RedisCallback)` + `ScanOptions`；注意 `cursor` 迭代 |
| 3 | ⭐⭐⭐ | 让 AI 服务支持"流式输出"（SSE） | langchain4j 0.35.0 有 `StreamingChatLanguageModel`；网关需要配 `response-timeout` 且不能用 `Spring` 的缓冲 |
| 4 | ⭐⭐⭐ | 给 `LoadBalancerWarmup` 写一个单元测试，验证 phase 值小于 `WebServerStartStopLifecycle` | 注意 `getPhase()` 返回值断言 `Integer.MAX_VALUE - 2` |
| 5 | ⭐⭐⭐⭐ | 把 Redis 缓存失效广播改用 Redis Stream（持久化，避免订阅者掉线丢消息） | 需要处理重复消费 + 顺序 |
| 6 | ⭐⭐ | 让权限服务支持"一个用户归多个单位" | 现在是 `auth_user.ORG_ID` 单值；改关联表后 `visibleOrgIds` 要跟着改 |
| 7 | ⭐⭐⭐ | 把 `/auth/**` 的鉴权收到网关统一做，下游服务不再各自校验 | 网关要读 Redis 会话；注意网关不能依赖 common（见 2.2 决策 3） |
| 8 | ⭐⭐ | 找出项目里**所有**"从缓存取出对象后又修改它"的地方，逐个判断会不会污染缓存 | 已知一处已修（`OrgService.nestedTree`，见 7.7）；`PermissionService.resolve` 也值得看一眼 |
| 9 | ⭐⭐⭐ | 给 `OrgServiceTreeIsolationTest` 再加一个用例：先调树形 → 再改单位名（触发失效）→ 再调树形，验证树里是新数据 | 要 Mockito 桩 `updateOrg` + 覆盖缓存失效路径；重点是"失效路径"本身也要被测到 |
| 10 | ⭐⭐ | 把 `worker-threads` 改成 4、`business-threads` 改成 2，重跑延迟实验，**先预测比值再实测** | 预测：offloaded 变慢、blocking 变快，比值从 ≈2× 掉到 ≈0.5×。这条练习的目的是练"从线程模型推数字" |
| 11 | ⭐⭐ | 给协议加一条新命令 `COUNT`，返回该服务的累计命令数 | 改 `CommandHandler` 的命令分支 + `ServerStats.commands`；顺便想想为什么不用加锁（`AtomicLong`） |
| 12 | ⭐⭐⭐ | 把 `LineBasedFrameDecoder` 换成 `LengthFieldBasedFrameDecoder`（长度字段协议），客户端也要改 | 注意 `maxFrameLength`、长度字段偏移/长度；这是从"文本行协议"走到"二进制协议"的第一步 |
| 13 | ⭐⭐⭐⭐ | 给 Netty 服务加一个 UDP 端口，做同一套命令 | `Bootstrap.channel(NioDatagramChannel.class)` + `DatagramPacket`；对比 UDP 与 TCP 的"没有连接"意味着什么 |
| 14 | ⭐⭐ | 把 `lab-redis` 的库存实验并发从 8 拉到 32，**先预测超卖数量再实测** | 预测超卖 ≥ 并发数 - 1（窗口足够大）。这条练"用模型推数字" |
| 15 | ⭐⭐⭐ | 把 `lab-redis` 的 Lua 版本改成"允许超卖到 -5 才报警" | Lua 里加 `if stock < -5 then return -2 end`；想想为什么某些业务里"允许少量超卖"是对的（预占库存） |
| 16 | ⭐⭐ | 不用消费组，自己用 `XRANGE` + 游标实现一个"消费组" | 做完就明白消费组帮你维护了"谁读到哪"——以及为什么 10.2 里 `>` / `0` 的区别是必要的 |
| 17 | ⭐⭐⭐ | 给 `lab-mq` 的死信 stream 加一个"人工重放"接口 | 从死信 `XRANGE` → `XADD` 回原 stream → `XDEL` 死信；重放也必须幂等（用 10.6 的 SETNX） |
| 18 | ⭐⭐⭐ | 把 `lab-distributed` 的固定间隔重试换成"令牌桶限流 + 重试" | 先限流再重试才能避免重试风暴（见 11.4）；对比成功率与总尝试次数 |
| 19 | ⭐⭐⭐ | 给 `lab-distributed` 的雪花 ID 加"多机器号"支持（现在只有一台） | 用 Redis `INCR` 分配 `workerId`（0–1023），或从环境变量读；注意 `datacenterId` 也占 5 位 |
| 20 | ⭐⭐⭐ | 给 `lab-web` 的 SSE 加"断线自动重连且不丢消息" | SSE 有 `Last-Event-ID` 请求头，服务端据此决定从哪条开始推——这正是 SSE 比 WebSocket 省事的地方之一 |
| 21 | ⭐⭐ | 把 `lab-web` 的线程池从"有界队列 + CallerRunsPolicy"改成"无界队列"，制造一次 OOM | 用足够大的并发灌进去；**这条练习的目的是亲手见一次 OOM**，比背结论有用 |
| 22 | ⭐⭐⭐ | 给 `lab-spring` 加自定义 `@LogExecution` 注解 + 切面，要求能记录**嵌套调用** | 嵌套调用就是自调用绕过代理（13.5）；要么注入自己，要么拆成两个 Bean |
| 23 | ⭐⭐⭐ | 让 `lab-spring` 的事务实验真的连上 MySQL | 加 datasource + 一张 `account` 表，六种失效场景就能用真实事务验证（现在 `TxDemoService` 是内存模拟） |
| 24 | ⭐⭐⭐ | 给 `lab-ops` 的 `/ops/metrics/prometheus` 加 `# TYPE … histogram` 的桶输出 | 参考 exposition 格式的 `_bucket{le="…"}`；这是直方图唯一正确的表达方式 |
| 25 | ⭐⭐⭐⭐ | 把 `lab-ops` 的链路追踪改成"上下文透传 + 异步 Span 队列" | 生产级 tracing（SkyWalking / Zipkin）都这么做：`ThreadLocal` 只负责"取"，上报走独立线程 + 有界队列 |

### 19.2 自测题（能答出来说明真懂了）

**架构与决策**

1. 为什么不按 `controller/service/dao` 分层拆微服务？说出一个具体的反例。
2. 网关为什么不能依赖 `platform-common`？如果一定要复用其中的代码，应该怎么改？

**缓存**

3. `TwoLevelCacheManager.get()` 里"`loader` 返回 null 不写缓存"这一行，不写会出什么事故？描述故障链。
4. 为什么 `evictAll` 用 `\u0001` 而不是 `:` 做分隔符？
5. 缓存失效广播里，收到广播的实例为什么"只清本地、不再广播"？
6. 写路径为什么必须直读库、写完再清缓存，而不是"读缓存 → 改 → 写回缓存"？举一个会出错的具体场景。
7. 如果 Redis 整个挂掉，这套系统还能工作吗？逐个服务说会发生什么。

**AI 与兜底**

8. 为什么"工具消息必须和普通消息一起持久化"？丢掉会发生什么？异常原文是什么？
9. `AiMessage.text()` 为 null 时，为什么必须走 `AiMessage.from(list)` 而不是 `from(text, list)`？
10. `ToolCallNudgeModel` 为什么在 `ToolCallTextRecoveryModel` **外层**？换过来会怎样？
11. 两次都没调工具时，为什么既不返回首次回答、也不返回重试回答，而是给固定文案？
12. `max-retries` 为什么设成 0？
13. 如果让你把这个 AI 服务搬到真实云模型，需要改哪些配置、需要新加什么保护？

**认证与权限**

14. 为什么只引 `spring-security-crypto` 而不引 `spring-boot-starter-security`？后者会偷偷装上什么？
15. 这个项目为什么不用 JWT？说出三个 JWT 做不到、而这套方案做得到的事。
16. 改角色权限后，怎么做到"下一个请求立即生效"却"不把人踢下线"？如果只在会话里存权限快照，会退化成什么？
17. `orgIds == null` 和 `orgIds.isEmpty()` 为什么要区别对待？写反了分别会怎样？
18. 为什么 `AuthService.login` 上不能加 `@Transactional`？举一个"加了才出 bug"的场景。
19. `OrgService.flat()` 的返回值能不能直接挂 `children`？为什么同一个方法会"L1 命中时坏、L2 命中时好"？

**Netty**

20. `worker-threads=2` + `business-threads=4` 时，8 并发 `SLOW 300` 的理论耗时分别是多少？为什么实测 blocking:offloaded ≈ 2:1？
21. `ChannelGroup` 忘了 `add` 时，`/netty/state` 的 `connections` 为什么还是对的？这个缺陷为什么"接口全 200"却依然严重？
22. 管线里 `IdleStateHandler` 为什么放在 `LineBasedFrameDecoder` 前面？换过来会怎样？
23. `LineBasedFrameDecoder` 和 `StringDecoder` 分别在解决什么问题？（提示：一个是帧边界，一个是字符边界）
24. ByteBuf 的 `readByte()` 之后为什么 `capacity` 不变、`readableBytes` 减 1？`slice()` 为什么不复制内存？
25. 为什么 `System.getProperty("server.port")` 拿不到 yml 里的端口？这类"悄悄退回默认值"的写法还有什么别的例子？

**Redis 深水区（第 9 章）**

26. 同一用户的购物车有 5 个 key。在 Cluster 下怎么写 key 才能保证 `MGET` 不报 `CROSSSLOT`？
27. 为什么 `GET` → 判断 → `DECRBY` 会超卖？把它改写成 Lua 之后，超卖消失的**根本原因**是什么（不是"用了 Lua"）？
28. `executePipelined` 抛 `RedisPipelineException` 之后，能不能直接重试整批？为什么？
29. 延迟队列为什么不用 `SET EX` + keyspace notification？说出两个独立的原因。
30. 两个消费者同时 `rangeByScore` 拿到同一条延迟任务，怎么保证只执行一次？"先 ZREM 再执行"安全吗？执行失败了呢？

**消息队列（第 10 章）**

31. `XREADGROUP` 的 `>` 和 `0` 分别读什么？只用 `>` 会有什么问题？正确的顺序是什么？
32. `XACK` 之后为什么 `XLEN` 不减少？要清理消息该用什么命令？
33. 为什么 `XREAD ... BLOCK 3000` 不能放在 `@GetMapping` 里？这和 SSE 占用线程有什么共同点？
34. Redis 没有内置死信队列，自己实现需要哪几步？重试次数记在哪里最合适？
35. 用 `SETNX` 做消费幂等，两个坑分别是什么？各自的修法？

**分布式（第 11 章）**

36. 幂等只做"防重复执行"够吗？为什么还需要"重复请求返回一致结果"？
37. 租约过期了但持有者还活着，不用 fencing token 会发生什么？用了之后，存储端要怎么配合？
38. Saga 的补偿为什么可能失败？失败了之后靠什么兜底？
39. 固定间隔重试在"下游刚恢复"时会引发什么？抖动（jitter）解决的是什么问题？
40. 熔断三个状态各自的职责是什么？`HALF_OPEN` 为什么要"只放一个探针"？
41. 服务被 `kill -9` 之后，为什么约 60 秒内网关还会把请求转给它？
42. 雪花 ID 为什么必须做时钟回拨检测？宁可短暂不可用也不能发重复 ID 的理由是什么？

**HTTP / SSE（第 12 章）**

43. 不配 `X-Accel-Buffering: no` 会怎样？这条配置是给谁看的？
44. SSE 为什么没有原生背压？服务端要怎么兜？（说出至少两种策略及其代价）
45. 三层超时（connect / read / async）为什么必须"内层比外层短"？
46. Keep-Alive 对"按连接数限流"有什么影响？
47. `CompletableFuture` 不传 Executor 会用哪个池？为什么它会拖慢业务？

**Spring 内部（第 13 章）**

48. `@PostConstruct` 里能拿到被 AOP 增强过的 `this` 吗？为什么？
49. `Map<String, T>` 注入是 Spring 的什么特性？为什么它天然适合实现策略模式？
50. `@ConditionalOnMissingBean` 为什么被称为自动装配的灵魂？去掉它会发生什么？
51. 本项目里"责任链"和"装饰器"分别落在哪个类上？两者的区别是什么？
52. `@Transactional` 的六种失效，哪些是"根本不会生成代理"，哪些是"代理生成了但没生效"？

**可观测（第 14 章）**

53. Counter 和 Gauge 的区别？为什么 `queue_size` 绝不能用 Counter 表达？
54. 为什么把 `userId` 放进 Prometheus 标签是灾难？标签应该满足什么条件？
55. `ThreadLocal` 存 traceId 的两个坑分别是什么？`Tracer.wrap()` 解决哪一个？
56. 只有一个健康端点时，依赖挂了 K8s 会怎么做？为什么 liveness 必须恒 200？
57. `kill -9` 之后注册中心里的幽灵实例会带来什么用户可见问题？

### 19.3 参考答案位置

| 题号 | 看哪一节 |
| --- | --- |
| 1–2 | 第 2 章 |
| 3–7 | 4.2 / 4.3 / 4.3 / 4.6 / 4.8 |
| 8–13 | 6.5A / 6.5B / 6.2 / 6.5D / 6.5 / 6.7 |
| 14–19 | 7.2 / 7.2 / 7.5 / 7.4 / 7.6 / 7.7 |
| 20–25 | 8.5 / 8.7 / 8.4 / 8.4 / 8.6 / 8.7 |
| 26–30 | 9.1 / 9.2 / 9.3 / 9.4 / 9.4 |
| 31–35 | 10.2 / 10.3 / 10.4 / 10.5、10.6 / 10.6 |
| 36–42 | 11.1 / 11.2 / 11.3 / 11.4 / 11.4 / 11.5 / 11.6 |
| 43–47 | 12.2 / 12.3 / 12.4 / 12.5 / 12.6 |
| 48–52 | 13.1 / 13.2 / 13.3 / 13.4 / 13.6 |
| 53–57 | 14.1 / 14.1 / 14.2 / 14.4 / 14.6 |

---

## 第 20 章 术语表

| 术语 | 在本项目里的含义 |
| --- | --- |
| **两级缓存** | L1 = Caffeine（进程内），L2 = Redis（跨进程），失效靠 Pub/Sub 广播 |
| **lab 层** | 9 个互相独立的实验模块，每个只讲一个技术主题，不共享数据库、互不调用 |
| **platform 层** | 2 个公共模块：`platform-common`（缓存/ApiResult 等共享代码）与 `platform-gateway`（Spring Cloud Gateway，唯一对外入口 8088） |
| **lb://** | Spring Cloud LoadBalancer 的 URI scheme，按服务名做客户端负载均衡 |
| **StripPrefix** | 网关过滤器，路由时剥掉路径前缀。本项目**不用**它（见 2.2 决策 2） |
| **langchain4j** | Java 的 LLM 应用框架。本项目用 0.35.0（最后一个支持 Java 8 的版本） |
| **AiServices** | langchain4j 的动态代理入口，自动处理工具调用循环 + ChatMemory |
| **ChatMemory / ChatMemoryStore** | 会话记忆接口 / 它的持久化后端（这里是 Redis） |
| **@Tool** | 标注可被模型调用的方法，框架据此生成 `ToolSpecification` |
| **ToolExecutionRequest / ToolExecutionResultMessage** | 模型发起的工具调用 / 工具执行结果消息。**两者必须成对进记忆** |
| **装饰器（本项目语境）** | 实现 `ChatLanguageModel` 并包住另一个 `ChatLanguageModel`，用于注入兜底行为 |
| **temperature** | 采样温度。0 = 贪心（确定性强），本地小模型必须用 0 |
| **provider** | 本项目自造的开关：`mock` / `local`（Ollama）/ `cloud`（DashScope 兼容模式） |
| **RBAC** | 基于角色的访问控制：用户 → 角色 → 权限。本项目在它上面再加一层"数据范围" |
| **功能权限 / 数据权限** | 前者决定"能调哪个接口"（`@RequiresPerm`），后者决定"能看到哪些行"（`DATA_SCOPE`） |
| **DATA_SCOPE** | 角色上的数据范围四档：`ALL` / `ORG_TREE` / `ORG` / `SELF`，多角色取最宽 |
| **ORG_PATH** | 单位树冗余路径 `.1.5.6.`，用前缀匹配查"本单位及下级"，避免递归 |
| **会话 / token** | Redis 里的随机串（不是 JWT）：`integrated:auth:token:<32 位 hex>`，能立刻踢人 |
| **BCrypt** | 密码哈希算法，由 `spring-security-crypto` 提供；种子密码落库的就是 BCrypt 串 |
| **Netty** | 异步事件驱动的 NIO 网络框架。Spring Boot 的 WebFlux/网关底层就是它（本项目 4.1.101.Final，由 Boot 托管） |
| **EventLoop / EventLoopGroup** | 一个 EventLoop = 1 个线程 + 1 个 Selector，绑定的 Channel 全生命周期只由它处理；Group 是它们的池（`boss` 管 accept，`worker` 管读写） |
| **ChannelPipeline / ChannelHandler** | 一条 Channel 上的处理器链；inbound 从 head 到 tail，outbound 反向 |
| **`@Sharable`** | 标注 handler 可被多个 Channel 共用（必须无状态）；本项目 `CommandHandler` 靠它只 new 一次 |
| **ChannelGroup** | 一组 Channel 的集合，`writeAndFlush` 即广播；Channel 关闭时自动移除（**但要先 `add`**，见 8.7） |
| **ByteBuf 双指针** | `readIndex` / `writeIndex`：读不是删除，只是移动读指针；容量与内存都不变 |
| **refCnt / retain / release** | ByteBuf 的引用计数；`slice`/`duplicate`/`retainedSlice` 是零拷贝视图；**谁 retain 谁 release**，归 0 才真正释放 |
| **粘包 / 半包** | TCP 是字节流，没有消息边界。粘包=两条消息一次读到，半包=一条消息分两次读到；靠**帧解码器**（这里是 `LineBasedFrameDecoder`）解决 |
| **`bind().sync()`** | `bind()` 是异步的，不 `sync()` 就会出现"日志说启动成功、其实还没 listen" |
| **`ApplicationReadyEvent`** | Spring 容器完全就绪（含 Nacos 注册）之后的事件；本项目用它来起两条 TCP 服务（见 8.3） |
| **hash tag** | Redis Cluster 只按 key 里 `{...}` 的内容算 CRC16 分槽。`cart:{1001}:items` 与 `cart:{1001}:total` 必在同一 slot，`MGET` 才不会 `CROSSSLOT`（见 9.1） |
| **SCAN / KEYS** | `SCAN` 是增量游标、每批 `COUNT` 条、不阻塞；`KEYS` 是 O(N) 全量扫描，会卡死 Redis 单线程。**线上只用 SCAN** |
| **EVALSHA / NOSCRIPT** | `DefaultRedisScript` 先按脚本 SHA 发 `EVALSHA`，服务端没缓存过才回退 `EVAL` 走全量脚本 |
| **pipeline（伪批量）** | 把多条命令一次发出、一次收齐，省 RTT；**不是事务**——中途失败前面的已生效且不回滚（见 9.3） |
| **Stream / XADD / XLEN** | Redis 5.0 的消息队列结构；`XADD` 生产（ID 形如 `时间戳-序号`），`XLEN` 是总长度 |
| **消费组 / XGROUP / XREADGROUP** | 一组消费者共同消费一个 Stream，服务端维护"谁读到哪"；`>` 读新消息、`0` 重读自己的 PENDING（见 10.2） |
| **XPENDING / XCLAIM / XACK** | `XPENDING` 查未确认消息（含 idle 时长与投递次数）；`XCLAIM` 把超时未确认的消息转移给别的消费者；`XACK` 只是"划账"，**不删消息** |
| **死信队列（DLQ）** | 重试超过上限后把消息搬到另一个队列人工处理。**Redis 没有内置 DLQ，要自己实现**（见 10.5） |
| **幂等** | 同一请求重复执行多次，结果与执行一次相同。三档做法：不做 / `SETNX` 去重 / 状态机 + 结果缓存（见 11.1） |
| **租约 / lease** | 带 TTL 的归属声明（`SET lease:{res} {owner}:{fencing} NX PX ttl`）。TTL 到期即可被别人接管，所以要配合续租 |
| **fencing token** | 单调递增的租约版本号。存储端拒绝"版本号比已见过的小"的写入，用来挡住"租约过期但旧持有者还活着"（见 11.2） |
| **Saga / 补偿事务** | 长事务拆成一串本地事务，失败时反向执行补偿动作。补偿本身也可能失败，所以还要"重放"兜底（见 11.3） |
| **指数退避 + 抖动** | 重试间隔按 `base * 2^n` 增长并叠加随机抖动，避免大量客户端在同一时刻同时重试（见 11.4） |
| **熔断三态** | `CLOSED`（正常）/ `OPEN`（快速失败）/ `HALF_OPEN`（放一个探针试水）。`HALF_OPEN` 只放一个探针是为了不把刚恢复的下游再打垮 |
| **SSE（Server-Sent Events）** | 服务端单向推送，`Content-Type: text/event-stream`，浏览器端 `new EventSource(url)`。比 WebSocket 简单、自带重连与 `Last-Event-ID`（见 12.1） |
| **背压 / backpressure** | 消费端处理不过来时反向给生产端施加压力。**SSE 没有原生背压**，只能服务端自己用有界队列 + 丢弃策略兜（见 12.3） |
| **`X-Accel-Buffering: no`** | 告诉 nginx 不要缓冲这个响应。不配的话 SSE 的增量推送会被 nginx 攒成一整块，页面看着像"卡住不动" |
| **BeanPostProcessor** | 初始化回调前后的拦截点（`postProcessBeforeInitialization` / `postProcessAfterInitialization`）；AOP 代理就在 `After` 里生成（见 13.1） |
| **`Map<String, T>` 注入** | Spring 会把所有 `T` 类型的 Bean 按"bean 名 → 实例"装成 Map，是策略模式的标准落地方式（见 13.2） |
| **`@ConditionalOnMissingBean`** | "容器里没有这个 Bean 我才注册"。所有 starter 能被人覆盖的根基，去掉它就没法做二次定制（见 13.3） |
| **自调用绕过代理** | 同类内部 `this.method()` 不经过代理对象，所以 `@Transactional` / AOP 全部失效（见 13.5、13.6） |
| **Counter / Gauge** | Counter 只增不减（累计计数）；Gauge 可增可减（当前值）。`queue_size` 只能用 Gauge 表达（见 14.1） |
| **Timer / Histogram** | Timer 记"次数 + 耗时分布"；Histogram 记"值的分布"。分位数不能靠平均算，所以必须保留桶（见 14.1） |
| **高基数标签** | 标签取值太多（如 `userId`、`traceId`）会让 Prometheus 的序列数爆炸，是监控系统头号杀手。标签只放有限枚举 |
| **MDC** | SLF4J 的 Mapped Diagnostic Context，底层也是 `ThreadLocal`，所以和 traceId 一样**不跨线程**（见 14.2、14.3） |
| **liveness / readiness** | 前者回答"要不要重启我"（**必须恒 200**，否则依赖抖动会引发重启循环），后者回答"能不能接流量"（依赖挂了就 DOWN）（见 14.4） |
| **fencing 与 kill -15** | 部署脚本必须 `kill -15`（SIGTERM）让服务注销注册中心；`kill -9` 会留下幽灵实例，约 60 秒内随机 502（见 14.6） |
| **legacy EOS / 单体归档** | `docs/legacy-eos/` 与 `docs/legacy-monolith/` 是更早的原始实现归档，只作历史参考，不参与构建（见第 1 章） |

---

## 附录 A：一次完整的"从零启动"时间线

给第一次接手的人。

```text
1. 起中间件（一条命令搞定）
   start-middleware.bat            # MySQL + Redis + Nacos
   start-middleware.bat with-ollama   # 再带上 Ollama（只有 lab-ai 的 provider=local 才需要）

2. 等中间件就绪（约 30 秒）
   curl http://127.0.0.1:8848/nacos/v1/console/health/readiness   # 200 OK
   redis-cli ping                                                 # PONG

3. 构建（首次约 3–6 分钟，要拉依赖）
   mvn -B -f D:\code\init-code\pom.xml -o clean package

4. 启动（10 个可运行服务不能一次全起，按组来；run.bat 内部已含等待 45 秒）
   run.bat auth    # gateway + lab-auth                  ← 默认组，约 0.6GB
   run.bat data    # gateway + lab-redis + lab-mq + lab-distributed
   run.bat lab     # gateway + 9 个 lab（约 2.0GB）       ← 学 lab
   run.bat all     # 同 lab（10 个服务），需要 ≥3GB 空闲内存
   → 自动打开 http://localhost:8088/  （统一导航首页）

5. 验收（按第 17 章顺序）
   本组日志 ERROR=0 → Nacos count=本组服务数 → 十个短路径 302 / 九张页 200
   → 各 lab 的 /state 接口 → 9198/9199 两条 TCP 通 → 缓存三层证据（见 4.7）

6. 停服务（8088 + 8181–8189 + 9198/9199 一次停干净）
   stop.bat
```

## 附录 B：这份文档与其它文档的分工

| 文档 | 回答什么问题 | 什么时候看 |
| --- | --- | --- |
| `docs/LEARNING.md`（本文） | **为什么是这样**：设计决策、坑的成因、学习路径 | 接手初期、复盘、面试准备 |
| [`README.md`](../README.md) | **怎么做**：装什么、怎么起、怎么调、表结构、接口清单 | 每天都要看 |
| `docs/legacy-monolith/` | **原来是什么样** | 想知道"改之前"长什么样时 |
| `docs/legacy-eos/masterdata/` | **更早是什么样**（EOS 平台） | 想追字段名的历史来源时 |
| `pom.xml` 注释 | **两层模块清单、端口分段、分组启动** | 加模块时 |
| `run.bat` / `stop.bat` / `start-middleware.bat` | **怎么起、怎么停**（按组启动 + `-Xmx256m`） | 每次开始干活时 |

---

> **最后一条建议**：这套项目里真正值钱的东西不是"用了 Spring Cloud"，
> 而是**每一个坑都留下了可复现的证据和可证伪的验证方法**。
> 读的时候多问一句"这条规则不遵守会怎样"，比记住代码结构有用得多。
