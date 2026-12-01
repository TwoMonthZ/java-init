# 从单体到微服务：integrated-cloud 全链路学习手册

> 这份文档是**贯穿式**的：从改造前的单体原貌开始，一路走到今天跑的 6 个服务 + 1 个公共库。
> 每一节都回答三个问题：**原来是什么样 → 为什么这样改 → 改完怎么验**。
>
> - 面向读者：接手这套代码的人、准备在面试里讲这套架构的人、想照着做一次单体拆微服务的人。
> - 配套文档：[README.md](../README.md) 是**操作手册**（怎么装、怎么起、怎么调），本文是**理解手册**（为什么是这样）。
> - 所有行号、类名、SQL 片段都来自当前工作区实物，可直接对照阅读。
> - 代码规模基线：**92 个 Java 文件 / 14482 行**，其中 6 个测试类 / **41 个用例**。

---

## 目录

- [第 0 章 三条阅读路线](#第-0-章-三条阅读路线)
- [第 1 章 起点：改造前的单体原貌](#第-1-章-起点改造前的单体原貌)
- [第 2 章 拆分决策：为什么是 6+1](#第-2-章-拆分决策为什么是-61)
- [第 3 章 工程底座：父 POM 与依赖治理](#第-3-章-工程底座父-pom-与依赖治理)
- [第 4 章 integrated-common：两级缓存是核心资产](#第-4-章-integrated-common两级缓存是核心资产)
- [第 5 章 integrated-gateway：入口与一个框架级坑](#第-5-章-integrated-gateway入口与一个框架级坑)
- [第 6 章 integrated-yqt-service：一轻通集成](#第-6-章-integrated-yqt-service一轻通集成)
- [第 7 章 integrated-masterdata-service：主数据落库](#第-7-章-integrated-masterdata-service主数据落库)
- [第 8 章 integrated-ai-service：langchain4j 智能助手](#第-8-章-integrated-ai-servicelangchain4j-智能助手)
- [第 9 章 integrated-auth-service：登录与 RBAC](#第-9-章-integrated-auth-service登录与-rbac)
- [第 10 章 integrated-netty-service：一个专门用来学 Netty 的服务](#第-10-章-integrated-netty-service一个专门用来学-netty-的服务)
- [第 11 章 数据层全景：MySQL / Redis / Caffeine 各管什么](#第-11-章-数据层全景mysql--redis--caffeine-各管什么)
- [第 12 章 踩坑总账（按现象索引）](#第-12-章-踩坑总账按现象索引)
- [第 13 章 怎么验证一套微服务真的通了](#第-13-章-怎么验证一套微服务真的通了)
- [第 14 章 代码地图：按学习优先级排序](#第-14-章-代码地图按学习优先级排序)
- [第 15 章 练习题与自测题](#第-15-章-练习题与自测题)
- [第 16 章 术语表](#第-16-章-术语表)
- [附录 A：一次完整的"从零启动"时间线](#附录-a一次完整的从零启动时间线)
- [附录 B：这份文档与其它文档的分工](#附录-b这份文档与其它文档的分工)

---

## 第 0 章 三条阅读路线

不同目的走不同路线，不要从头读到尾。

| 路线 | 顺序 | 耗时 | 适合谁 |
| --- | --- | --- | --- |
| **A. 快速上手** | 1 → 2 → 13 → 14 | 40 分钟 | 明天就要改一个接口的人 |
| **B. 系统学习** | 1 → 2 → 3 → 4 → 5 → 6 → 7 → 8 → 9 → 10 → 11 → 12 → 13 | 5–6 小时 | 要维护整套系统的人 |
| **C. 复盘/面试** | 2 → 4 → 8 → 9 → 12 → 15 | 2 小时 | 要讲清"为什么这么设计"的人 |
| **D. 只学 Netty** | 10 → 13.9 → 15（第 27–32 题）| 1 小时 | 只想看 Netty 那部分的人 |

读之前先建立一个全局印象：

```
                          浏览器
                            │  http://localhost:8088
                            ▼
      ┌──────────────────────────────────────────┐
      │  integrated-gateway               :8088  │
      │  Spring Cloud Gateway (WebFlux)           │
      │  ├─ 静态资源 /index.html、/rbac.html、      │
      │  │            /netty.html                  │
      │  ├─ / 、/demo、/rbac、/netty → 302 跳转     │
      │  └─ 9 条 lb:// 路由 + lb 上下文预热         │
      └──┬───────────┬───────────┬───────────┬────────────┐
         │/demo/api  │/rest/ser  │/ai/**     │/auth/**    │/netty/**
         │/yqt /mock │/api/mast  │           │            │
         ▼           ▼           ▼           ▼            ▼
  ┌────────────┐┌────────────┐┌──────────┐┌─────────────┐┌──────────────┐
  │ yqt        ││ masterdata ││ ai       ││ auth        ││ netty        │
  │ :8081      ││ :8082      ││ :8083    ││ :8084       ││ :8085        │
  │ 待办/通知  ││ 单位/员工  ││ 工具调用 ││ 登录/RBAC   ││ 学习实验台   │
  │ 预警/回调  ││ 任职接收   ││ 会话记忆 ││ 会话/权限   ││ :9099 :9098  │
  └─────┬──────┘└─────┬──────┘└────┬─────┘└──────┬──────┘└──────┬───────┘
        │             │            │             │              │
        └─────────────┴─────┬──────┴─────────────┴──────────────┘
                            ▼
       ┌──────────────┐ ┌──────────────┐ ┌───────────────┐
       │ MySQL 8.0    │ │ Redis 5      │ │ Nacos 2.3.2   │
       │ 分库三套      │ │ 缓存/token/  │ │ 注册中心 :8848 │
       │ 3+5+6 张表    │ │ 会话/广播     │ │               │
       └──────────────┘ └──────────────┘ └───────────────┘

  ai-service ──▶ Ollama qwen2.5:1.5b :11434（仅 provider=local 时需要）
  netty-service 的 :9098/:9099 是裸 TCP，网关转发不了，只能直连（见第 10 章）
```

---

## 第 1 章 起点：改造前的单体原貌

### 1.1 原项目是什么

改造前是 Spring Boot **2.7.18** 单体，坐标 `com.example:integrated-code:1.0.0`，端口 **8088**，Java **1.8**，
全部依赖只有两个：`spring-boot-starter-web` + `fastjson 1.2.83`。

它在实际业务里承担**两条互不相干的集成线**：

| 线 | 方向 | 说明 |
| --- | --- | --- |
| 一轻通（用友协同 OA） | 我方 → 一轻通 | 待办推送/转已办/撤回、通知推送、预警推送、账号映射；一轻通回调我方做已读/删除 |
| 主数据平台 | 主数据 → 我方 | 主数据平台把「内部单位 / 员工 / 任职」推给我方投资系统，我方落库 |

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

> **学习提示**：读第 6、7 章时，把每个方法都对照这张表问一句"它有没有破坏某条契约"。
> 微服务改造里真正容易出事的不是框架，而是这类隐式契约。

---

## 第 2 章 拆分决策：为什么是 6+1

### 2.1 拆分结果

| 模块 | 端口 | 职责 | Java 文件 | 行数 |
| --- | --- | --- | --- | --- |
| `integrated-common` | — | 统一响应、两级缓存（Caffeine+Redis）、自动装配 | 4 | 586 |
| `integrated-gateway` | **8088** | 统一入口、9 条路由、三张静态页 | 3 | 220 |
| `integrated-yqt-service` | **8081** | 待办/通知/预警、回调、账号映射、token | 17 | 3946 |
| `integrated-masterdata-service` | **8082** | 单位/员工/任职接收与落库 | 12 | 1532 |
| `integrated-ai-service` | **8083** | langchain4j 会话记忆 + 工具调用 | 15 | 2357 |
| `integrated-auth-service` | **8084** | 登录、用户/单位/角色/权限（RBAC） | 31 | 4006 |
| `integrated-netty-service` | **8085** + TCP 9098/9099 | **Netty 学习实验台**：blocking vs offloaded、ByteBuf、管线 | 10 | 1835 |

**合计 92 个 Java 文件 / 14482 行**（其中 6 个测试类 41 个用例）。

**对外入口仍是 `http://localhost:8088`**——这是刻意的：上游（一轻通回调、主数据平台、演示页）什么都不用改。

### 2.2 四个关键决策及其理由

#### 决策 1：按**业务域**拆，不按技术层拆

拆成 `controller / service / dao` 三个服务是反模式（每次改一个需求要动三个仓库）。
这里按"一轻通"和"主数据"两个天然业务域拆，判断依据很硬：

> **`integrated-yqt-service` 里 17 个 java 文件，没有一行引用 `com.example.yqt.masterdata.*`。**
> 反过来 masterdata 也只引用自己。→ 天然可拆，不需要任何代码重构。

这是拆微服务最理想的情况：**先证明耦合为零，再动手**。反例就是硬拆一个高度内聚的模块，最后靠分布式事务擦屁股。

#### 决策 2：网关只做前缀透传，**不做 StripPrefix**

```yaml
# integrated-gateway/src/main/resources/application.yml:13
# 不做全局 StripPrefix：下游服务自己带着前缀，路径与单体时代完全一致
```

原因：单体时代的对外路径是 `/demo/api/**`、`/yqt/**`、`/rest/services/masterdata/**` 等，
一轻通回调地址和主数据平台对接地址都已经**写死在对方系统里**。
如果网关剥掉前缀，下游就得改 `@RequestMapping`，等于把"对外契约不变"这条底线破坏掉。

代价是网关配置里 9 条路由的 `Path` 谓词必须和下游控制器前缀一一对齐——见第 5 章的对齐表。

#### 决策 3：**网关绝不依赖 integrated-common**

`integrated-common` 的 pom 里有 `spring-boot-starter-web`（Servlet 栈）。
Spring Cloud Gateway 是 **WebFlux（Reactive）** 栈。
两者同时出现在 classpath，Spring Boot 会判定为 Servlet 应用，网关直接起不来。

```xml
<!-- integrated-gateway/pom.xml 的注释（精简） -->
<!-- 绝不能依赖 integrated-common：网关是 WebFlux，公共库带 spring-boot-starter-web(Servlet)，
     同时出现会把容器顶掉 -->
```

**这就是"公共库"这类聚合模块的经典陷阱**：公共库一旦带了某个启动器，所有依赖它的模块都被污染。
正确做法是公共库只放**不绑栈**的东西（数据类、纯工具、Caffeine 这种纯函数库），
或者像这里一样——绑定栈的部分用 `@ConditionalOnClass` 做条件装配（见 4.4）。

#### 决策 4：AI 单独成服务，而不是塞进 yqt 或 masterdata

| 维度 | 一轻通推送 | 主数据接收 | AI 对话 |
| --- | --- | --- | --- |
| 单次耗时 | 100ms 级 | 100ms–数秒（批量） | **1–30 秒** |
| 超时策略 | 短超时 + 重试 | 中长超时 | **超长超时（180s）+ 不重试** |
| 线程池特征 | 数量多、单次短 | 数量少、单次重 | 数量少、单次极长 |
| 失败语义 | 重试即可 | 逐条报失败 | 会"胡说"，要兜底 |

把 1–30 秒的调用和 100ms 的调用放一个 Tomcat 线程池，最坏情况是：
AI 请求堆积占满 200 个线程 → 一轻通推送全部排队 → 上游判超时 → **一轻通侧把待办推送重试成幂等冲突**。

拆分之后，AI 的超时配置、重试配置、线程池、甚至 JVM 都能独立调，互不影响。

### 2.3 迁移映射表：原单体文件去哪了

读代码时最常问的问题。**"改了什么"这一列是学习重点**。

| 单体原文件 | 现在的位置 | 改了什么 |
| --- | --- | --- |
| `YqtApplication.java` | `integrated-yqt-service/…/YqtServiceApplication.java` | 加 `@EnableDiscoveryClient`，类名改 Service 后缀 |
| `bps/DemoBpsGateway.java`（104 行，内存 Map） | 同包同名（**184 行**） | **改为 JdbcTemplate 落 `yqt_notification` / `yqt_process_state`**；类名保持不变（`DemoController` 依赖它的具体类型与方法） |
| `staff/DemoEmployeeDirectory.java`（56 行，内存 Map） | 同包同名（**99 行**） | **改为 JdbcTemplate 查 `yqt_employee_dir`**；新增 `columnOf()` 字段白名单防注入 |
| `client/YqtApiClient.java`（716 行） | 同包同名（**745 行**） | 删掉 `userCache/userCacheAt` 两个 Map → 改注入 `TwoLevelCacheManager`；`mapYyUserId` 拆成"查缓存 + `lookupYyUserId` 装载"两段 |
| `client/YqtTokenService.java`（240 行） | 同包同名（**384 行**） | token 落到 Redis（`integrated:yqt:token`）+ SET NX 抢锁；本地 volatile 保留为快速路径 |
| `config/YqtProperties.java` | 原样搬（488 行） | **一行没改**（`dict()` 的 EOS 怪癖完整保留，见 6.2） |
| `service/YqtTodoSyncService.java` | 原样搬（524 行） | **一行没改**（幂等键/businessKey 逻辑一个字不动） |
| `service/YqtMessageSyncService.java` | 原样搬（308 行） | **一行没改** |
| `web/DemoController.java` | 同包（**452 行**） | ①`${server.port:8088}` → `:8081` ②新增 `demo.public-base`（浏览器可达的网关地址）③新增 `/cache` 端点 ④5 处 portal 链接改走 publicBase |
| `web/YqtCallbackController.java` | 原样搬（290 行） | 一行没改（ThreadLocal 抑制逻辑原样保留） |
| `web/MockYqtGatewayController.java` | 原样搬（150 行） | 一行没改（它模拟一轻通服务端，属"外部系统"） |
| `web/PageController.java` | 保留（16 行） | 已废弃但没删（`/demo` 重定向改由网关做） |
| `masterdata/store/MasterDataStore.java`（139 行，内存） | 同包同名（**400 行**） | **改为 JdbcTemplate + 号段表**；新增 `findOrgById`（替代遍历） |
| `masterdata/MasterDataOrgService.java` | 同包（**220 行**） | ①父节点查找改 `findOrgById` ②`findOrg` 接两级缓存 ③新增 `evictOrgCache()` |
| `masterdata/MasterDataEmpService.java` | 同包（**256 行**） | 两处 `store.findOrgByCodeOrName` → `orgService.findOrg`（走缓存） |
| `masterdata/MasterDataReceiver.java` | 同包（**171 行**） | 单位批次处理完后统一 `evictOrgCache()` |
| `masterdata/MasterDataDebugController.java` | 同包（**74 行**） | `reset()` 里加 `evictOrgCache()` |
| `masterdata/MasterDataUtil.java` | 原样搬（174 行） | 一行没改（字段映射规则全在这里） |
| `resources/sql/dm-schema.sql`（达梦） | `integrated-masterdata-service/…/db/schema-mysql.sql`（**134 行**） | **整体重写为 MySQL 8 语法** + 新增号段表 |
| `resources/application.yml` | 拆成 6 份 `application.yml` | 按服务切分；`yqt.*` 段整段搬到 yqt-service |
| `resources/static/index.html`（270 行） | `integrated-gateway/…/static/index.html` | **零改动**（前端全是相对路径 `/demo/api/...`） |
| （无） | `integrated-common/**`（4 文件 536 行） | 全新：统一响应 + 两级缓存 |
| （无） | `integrated-gateway/**`（3 文件 209 行） | 全新：启动类 + 跳转 + lb 预热 |
| （无） | `integrated-ai-service/**`（15 文件 2357 行） | 全新：langchain4j 智能助手 |
| （无） | `integrated-auth-service/**`（31 文件 4006 行） | 全新：登录与 RBAC，见第 9 章 |
| （无） | `integrated-netty-service/**`（10 文件 1835 行） | 全新：Netty 学习实验台，见第 10 章 |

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

**(2) 内部模块管理**：`integrated-common` 用 `${project.version}` 管理，子模块引用它也不写版本。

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
# ❌ 失败：Could not find artifact com.example.cloud:integrated-common:jar:2.0.0
mvn -pl integrated-yqt-service package

# ✅ 正确：-am 会把依赖的上游模块一起构建
mvn -pl integrated-yqt-service -am package
```

原因：`integrated-common` 从没被 `install` 到本地仓库，`-pl` 只构建指定模块，找不到依赖。
全量构建 `mvn clean package` 则不受影响（reactor 会自动排序）。

### 3.4 `spring.factories`：让别的模块拿到你的 `@Configuration`

Spring Boot **不会**自动扫描其它 jar 里的 `@Configuration`（扫描只针对启动类所在包及子包）。
`integrated-common` 里的 `CacheAutoConfiguration` 在 `com.example.cloud.common.cache` 包下，
而 yqt-service 的启动类在 `com.example.yqt` 包下——**扫不到**。

解决办法（`integrated-common/src/main/resources/META-INF/spring.factories`，2 行）：

```properties
org.springframework.boot.autoconfigure.EnableAutoConfiguration=\
com.example.cloud.common.cache.CacheAutoConfiguration
```

> **注意**：Boot 2.7 同时支持 `spring.factories` 和新的 `AutoConfiguration.imports`，
> 但本项目 Boot 2.7 + Cloud Alibaba 的组合下 `spring.factories` 稳定可用，就用了它。
> 升级到 Boot 3 时必须迁到 `META-INF/spring/org.springframework.boot.autoconfigure.AutoConfiguration.imports`。

---

## 第 4 章 integrated-common：两级缓存是核心资产

这个模块 4 个文件 536 行，但它是**全项目唯一被两个服务共用的技术资产**，也是面试最容易被追问的部分。

```
integrated-common/src/main/java/com/example/cloud/common/
├── api/ApiResult.java                    113 行  统一响应（只给内部接口用！）
└── cache/
    ├── CacheProperties.java              113 行  @ConfigurationProperties(prefix="integrated.cache")
    ├── TwoLevelCacheManager.java         229 行  ★ 核心：L1 Caffeine + L2 Redis
    └── CacheAutoConfiguration.java        81 行  条件装配 + 失效监听
```

### 4.1 `ApiResult`：为什么它不能用在对外接口上

`ApiResult<T>` 提供 `ok()/ok(T)/fail(String)/fail(int,String)`、`withService()`、`toMap()`（LinkedHashMap 保序）。

但类注释明确写了一条禁令：

> 一轻通对外固定报文格式（`{"code":200,"msg":"接收成功","data":[...]}`、`{"code":"200","data":{"flag":0}}`）**不能**替换成本类，
> 本类只用于**内部接口**。

原因：`ApiResult` 的 `code` 是 **int**，而一轻通要求 `"code":"200"`（字符串）；主数据要求 `code:200` + `data` 数组里逐条 `{code,isSuccess,errorMsg}`。
**"统一响应格式"在对外集成场景中是伪需求**——对方的契约不能改。

实际使用处只有一处：`AiController`（14 处引用）。因为 `/ai/**` 是我们自己新造的内部接口。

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
   一轻通账号映射查询失败（DNS 抖动）后把"查不到"缓存了 12 小时（TTL 720 分钟），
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

分隔符用的是 `\u0001`（控制字符）而不是 `:`，因为 `name` 和 `key` 里都可能出现 `:`（key 常是 URL 或 `YQT_NOTIFY:1025` 这种业务 ID）。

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

> **注意**：`RedisMessageListenerContainer` 在 Redis 连不上时是**后台重试**，不会阻断启动。
> 这一点很重要——否则 Redis 一挂，整个服务起不来，违背"缓存不是数据源"。

业务方注入用的是 `@Autowired(required = false)`：

```java
// YqtApiClient.java:188
@Autowired(required = false)
private TwoLevelCacheManager cacheManager;
```

→ `integrated.cache.enabled=false` 时容器里没有这个 Bean，注入到 `null`，代码退化为"每次实时查"，**不需要改代码、不需要重启配置**。

### 4.5 配置样例与 TTL 决策

```yaml
integrated:
  cache:
    enabled: true
    redis-enabled: true
    key-prefix: "integrated:cache:"
    evict-topic: "integrated:cache:evict"
    local-max-size: 10000          # 每个 cache name 的 Caffeine 上限
    default-ttl-seconds: 600       # 兜底 TTL
    ttls:
      yqt-account: 43200           # 720 分钟 = 一轻通账号映射（沿用原 user-cache-ttl-min=720）
      masterdata-org: 600          # 机构 10 分钟
      masterdata-orgdetail: 300    # 机构详情 5 分钟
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
| **② 写路径必须直读库，不能读缓存** | `MasterDataEmpService` 用 `store.findOrgByCodeOrName` 而非 `orgService.findOrg` | 写的时候如果读到旧缓存，会把错的 ORGID 落库 |
| **③ 批量处理统一失效一次** | `MasterDataReceiver` 在两个 for 之后才调 `evictOrgCache()` | 逐条失效 = 每条一次 Redis `KEYS` + 广播，几百条会打爆 Redis |

**推论**：`evictAll` 里用了 `redis.keys(pattern)`，在数据量大时是慢操作（O(N)）。
生产环境应该换成 `SCAN` 或维护一个 key 集合。这里因为机构数据量有限（千级）暂时可接受——
**但改造成 `SCAN` 是很好的第一个练手任务**（见第 15 章练习 4）。

### 4.7 怎么证明缓存真的生效（可证伪的验证法）

不要只看"接口返回对了"——缓存没命中接口也会返回对。要看**计数器**：

```bash
# 1) L1 生效：连续两次请求同一个 key，loads（回源次数）不增
curl "http://localhost:8088/demo/api/cache"
# {"stats":{"l1Hits":1,"l2Hits":0,"loads":2, ...}}
curl -X POST "http://localhost:8088/demo/api/todo/push?account=hequn"
curl "http://localhost:8088/demo/api/cache"
# {"stats":{"l1Hits":4,"l2Hits":0,"loads":2, ...}}   ← loads 没变 = 没有回源

# 2) L2 生效：杀掉 yqt 进程重启（L1 清空）→ 请求一次 → loads=0 说明数据来自 Redis
# {"stats":{"l1Hits":1,"l2Hits":2,"loads":0, ...}}

# 3) 失败不缓存：查一个不存在的账号，Redis 里不能有它
redis-cli EXISTS integrated:cache:yqt-account:ghost    # → 0（必须为 0）

# 4) 失效广播有订阅者
redis-cli PUBSUB NUMSUB integrated:cache:evict         # → 2（两个 JVM 都订阅了）
```

### 4.8 ★★ Redis 挂掉时会发生什么（两个真实缺陷）

Redis 在本项目里只是**分布式缓存**。按设计它挂了应该退化成"只有本地缓存 + TTL 过期 + 直查数据库"——这条"优雅降级"曾经是假的。修它的过程踩了两个坑，第二个比第一个更隐蔽。

#### 4.8.1 缺陷一：Redis 连不上，四个服务一个都起不来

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

`integrated-common/src/main/java/com/example/cloud/common/cache/CacheAutoConfiguration.java`：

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

每个服务用空闲高位端口另起 jar，`redis-ok` 连真 Redis、`redis-dead` 用 `--spring.redis.port=6399` 指向死端口，**启动后等 24 秒再探**：

| 服务 | redis-ok | redis-dead |
| --- | --- | --- |
| yqt | alive / listen / 日志 `SUBSCRIBED` / ERROR=0 / HTTP 200 | alive / listen / 日志 `DEGRADED` / ERROR=0 / HTTP 200 |
| masterdata | 同上 | 同上 |
| ai | 同上 | 同上 |
| auth | 同上 | 同上（另测登录 200、token 32 位、`perms=["*"]`，会话走 `localSessions` 兜底） |
| gateway | 完全不涉及（pom 里没有 `spring-boot-starter-data-redis`，日志里连"两级缓存初始化"都不出现） | 同左 |

两个方向的证据都有才算修好：**Redis 正常时必须出现"已订阅"**（证明缺陷二没回归），**Redis 挂了必须还能启动且 ERROR=0**（证明缺陷一没回归）。

---

## 第 5 章 integrated-gateway：入口与一个框架级坑

3 个文件 209 行，但藏着全项目最"框架级"的一个坑。

```
integrated-gateway/src/main/java/com/example/cloud/gateway/
├── GatewayApplication.java              启动类（@EnableDiscoveryClient）
├── HomeController.java                  / 、/demo、/rbac → 302 跳转
└── config/LoadBalancerWarmup.java       130 行 ★ 启动时预热 lb 子上下文
```

### 5.1 路由表与"路径对齐"原则

网关 9 条路由 ↔ 下游控制器前缀，**必须严格对齐**：

| 路由 id | Path 谓词 | 下游服务 | 下游控制器 |
| --- | --- | --- | --- |
| `yqt-demo-api` | `/demo/api/**` | yqt:8081 | `DemoController` `@RequestMapping("/demo/api")` |
| `yqt-callback` | `/yqt/**` | yqt:8081 | `YqtCallbackController` `@RequestMapping("/yqt")` |
| `yqt-mock` | `/mock/**` | yqt:8081 | `MockYqtGatewayController` `@RequestMapping("/mock")` |
| `yqt-portal` | `/portal/**` | yqt:8081 | （下游无实现 → 404 属预期，见 13.5） |
| `masterdata-receive` | `/rest/services/masterdata/**` | md:8082 | `MasterDataController` `@RequestMapping("/rest/services/masterdata")` |
| `masterdata-debug` | `/api/masterdata/**` | md:8082 | `MasterDataDebugController` `@RequestMapping("/api/masterdata")` |
| `ai-service` | `/ai/**` | ai:8083 | `AiController` `@RequestMapping("/ai")` |
| `auth-service` | `/auth/**` | auth:8084 | 6 个控制器，前缀都在 `/auth` 下（清单见 9.9） |
| `netty-service` | `/netty/**` | netty:8085 | `NettyController` `@RequestMapping("/netty")`（**只转发 HTTP 控制面；9098/9099 是裸 TCP，网关转不了**，见 10.2） |

**学到的通用规则**：网关不做 `StripPrefix` 时，"路由 Path" 与 "控制器 @RequestMapping" 是**两处必须同步维护的配置**。
新增一个服务时漏改任一处 → 404。这也是为什么第 14 章建议"新增服务时先写路由再写控制器"。

### 5.2 为什么 `/demo` 的重定向移到了网关

单体时代 `PageController` 做 `GET /demo → redirect:/index.html`，而 `index.html` 在 yqt 的 `static/` 下。

拆分后 `index.html` 搬到了网关的 `static/`（因为它要直接由网关对外提供），
yqt 里已经没有静态资源了。所以重定向必须跟着搬：

```java
// HomeController.java
@GetMapping({"/", "/demo"})
public ResponseEntity<Void> home() {
    return ResponseEntity.status(HttpStatus.FOUND)
            .location(URI.create("/index.html")).build();
}
```

`PageController`（16 行）虽然保留在 yqt 里，但网关已经先拦了 `/demo`，永远走不到它 —— **属技术债，可以删**（练习 5）。

### 5.3 ★ 坑：网关重启后首批请求偶发 500

#### 现象

```
21:10:25.190 ERROR [reactor-http-nio-2] o.s.b.a.w.r.e.AbstractErrorWebExceptionHandler
  - [15f7693a-1]  500 Server Error for HTTP GET "/demo/api/state"
java.lang.IllegalStateException: block()/blockFirst()/blockLast() are blocking,
    which is not supported in thread reactor-http-nio-2
    at reactor.core.publisher.BlockingSingleSubscriber.blockingGet(BlockingSingleSubscriber.java:83)
    at org.springframework.cloud.gateway.filter.WeightCalculatorWebFilter.lambda$onApplicationEvent$0(WeightCalculatorWebFilter.java:133)
    at org.springframework.cloud.context.named.NamedContextFactory.createContext(NamedContextFactory.java:155)
    at org.springframework.cloud.gateway.filter.ReactiveLoadBalancerClientFilter.filter(ReactiveLoadBalancerClientFilter.java:114)
```

#### 定位过程（这段方法比结论更有价值）

1. 连续打 5 次 `/demo/api/state` 全部 200，ERROR 数量不再增长 → **不是每次都坏**。
2. 单独重启网关，立刻打第一次请求 → 200，**没复现**。
3. 换个思路：不猜，直接**抓时间线**。再重启一次，对比日志时间戳：

```
21:12:02.754  Netty started on port 8088            ← 端口已监听
21:12:05.153  ERROR ... 500 for GET "/demo/api/state"  ← 失败请求在这里
21:12:08.940  Started GatewayApplication in 20.227 seconds  ← 应用才刚启动完
```

**关键发现**：失败请求落在"Netty 已监听、Application 尚未 Started"的窗口里。
而演示页每 5 秒轮询一次 `/demo/api/state` → 网关一重启必然撞上这个窗口。

#### 根因

`lb://` 服务的负载均衡子上下文是 **`NamedContextFactory` 懒创建**的（第一次转发时才建）。
创建完会发布 `ContextRefreshedEvent` → `WeightCalculatorWebFilter.onApplicationEvent` 在事件回调里调 `Flux.blockLast()`。
如果这次创建发生在 **Netty 的 `reactor-http-nio-*` 线程**上，Reactor 禁止在事件循环线程里阻塞 → 抛 `IllegalStateException` → 500。

**这是 Spring Cloud Gateway 3.1.x 的框架内部顺序问题，不是本项目配置错。**

#### 修法：进程内预热，把"懒创建"提前到启动阶段

```java
// LoadBalancerWarmup.java（130 行，节选）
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
for ($i=1; $i -le 6; $i++) { Start-Job { Invoke-WebRequest http://127.0.0.1:8088/demo/api/state -UseBasicParsing } }
# 期望：6 个全 200，gateway.out.log 里 ERROR 计数 = 0
# 期望日志：7 条 "[GW-WARMUP] 已预热负载均衡上下文：route=…" + "预热结束：成功 7 个，失败 0 个。"
```

### 5.4 per-route 超时：为什么 AI 路由要单独放宽

```yaml
# application.yml:41-52
# 大模型是秒级到十几秒的负载，首次调用还要等模型加载权重（实测 qwen2.5:1.5b 冷启动 29 秒）。
# 全局 response-timeout 是 30 秒，正好卡在边界上，会把 AI 请求打成 504。
- id: ai-service
  uri: lb://integrated-ai-service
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
**同一时刻直连 `http://127.0.0.1:8083/ai/chat` 返回 200** → 证明是网关把它掐掉的，且配置生效。
验证完改回 `180000`。

---

## 第 6 章 integrated-yqt-service：一轻通集成

17 个文件 3946 行，是全项目业务语义最密集的模块。

### 6.1 类清单与职责

```
com.example.yqt/
├── YqtServiceApplication.java       35 行  @SpringBootApplication @EnableDiscoveryClient
├── config/YqtProperties.java       488 行  EOS 字典风格配置（原样搬，一行没改）
├── client/
│   ├── YqtApiClient.java           745 行  ★ 一轻通 API 封装 + 账号映射（两级缓存）
│   └── YqtTokenService.java        384 行  ★ access_token 换取（Redis 共享 + SET NX 抢锁）
├── service/
│   ├── YqtTodoSyncService.java     524 行  ★ 待办 push/done/revoke（幂等键在这里）
│   └── YqtMessageSyncService.java  308 行  通知/预警 push + markRead
├── bps/
│   ├── BpsGateway.java              20 行  接口：queryProcessState / confirmNotification / deleteNotification
│   └── DemoBpsGateway.java         184 行  ★ JDBC 实现（原内存 Map）
├── staff/
│   ├── EmployeeDirectory.java       21 行  接口：findField(account, field)
│   └── DemoEmployeeDirectory.java   99 行  ★ JDBC 实现（原内存 Map）
├── support/
│   ├── HttpsTrust.java              66 行  信任所有证书（内网自签）
│   └── YqtTrace.java                91 行  文件 trace
└── web/
    ├── DemoController.java         452 行  ★ 演示台 API + /scenario/full 全链路
    ├── YqtCallbackController.java  290 行  ★ 一轻通回调（防回环在这里）
    ├── MockYqtGatewayController.java 150 行 模拟一轻通服务端（"外部系统"）
    ├── MockCallLog.java             73 行  最近 60 次 mock 调用记录
    └── PageController.java          16 行  已废弃（重定向改由网关做）
```

### 6.2 `YqtProperties`：为什么 `dict()` 这么怪

`dict(key)` 保留了 EOS 平台的三个怪癖，**这是刻意的**：

```java
// 伪代码，表达语义
String dict(String key) {
    String v = 从配置读(key);
    if (v != null && v.equals(key)) return null;   // 怪癖①：值等于键 = 未配置
    if (key.startsWith("MAP_"))      return userMap.get(key.substring(4));  // 怪癖②：MAP_ 前缀走 userMap
    if (isSwitchKey(key))            return isOn(v) ? "on" : "off";        // 怪癖③：开关项返回 on/off
    return v;
}
```

怪癖①来自 EOS：它的字典表会把 key 自己当成默认值填进去，所以"值 == 键"必须判为未配置。
改造时刻意保留，因为**现场配置就是按这个语义填的**——改了会导致大量配置突然"生效"，行为全变。

`REQUIRED_KEYS = {BASE_URL, APP_ID}` + token 两选一（`ACCESS_TOKEN` 或 `APP_KEY`+`APP_SECRET`），
由 `YqtApiClient.missingRequired()` 校验、`selfCheck()` 输出到 `/demo/api/state`。

### 6.3 幂等键与 businessKey：整个模块最不能错的地方

```java
// YqtTodoSyncService.java
private static String buildSrcMsgId(String workId, String taskId, String action) {
    String id = SRC_BIZ + ":TODO:" + workId + ":" + taskId + ":" + action;
    return id.length() > 200 ? id.substring(id.length() - 200) : id;    // 超长取尾部
}
private static String buildBusinessKey(String workId, String taskId) {
    String k = workId + "_" + taskId;
    return k.length() > 200 ? k.substring(k.length() - 200) : k;
}
```

三处调用（第 194/240/275 行，对应 `buildSrcMsgId` 定义在第 480 行、`buildBusinessKey` 定义在第 490 行）：

| 动作 | srcMsgId | businessKey |
| --- | --- | --- |
| 推送待办 | `YQT:TODO:900001:200001:PUSH` | `900001_200001` |
| 转已办 | `YQT:TODO:900001:200001:DONE` | `900001_200001` |
| 撤回 | `YQT:TODO:900001:200001:REVOKE` | `900001_200001` |

**为什么 srcMsgId 必须三个不同**：一轻通用它做幂等。三次动作如果共用一个 srcMsgId，
第 2、3 次会被当成重复消息**静默丢弃，接口仍然返回 200**——日志看不出任何异常，业务上就是"待办永远转不成已办"。

**为什么 businessKey 必须一致**：一轻通用它关联"同一条待办"。不一致就变成三条互不相干的待办。

> 验证方法：跑 `/demo/api/scenario/full` 后看 mock 调用记录里的报文，检查这两列。
> 这也是第 13 章验收清单里的一条硬指标。

### 6.4 账号映射：三级降级 + 失败不缓存

业务背景（来自代码注释）：

- 我方本地 `USERID` 是**登录名**（如 `hequn`），`EMPCODE` 当前也等于登录名。
- 一轻通 `staff/list` 的 `code` 是**工号**（如 `106696`）→ **两边对不上**。
- 唯一能对上的是**姓名 EMPNAME**。
- 所以查询顺序是：`code(工号)` → `name(姓名，要求唯一)` → `email(账号@suffix)`。

```java
// YqtApiClient.java:368
public String mapYyUserId(final String localAccount) {
    String mapped = dict("MAP_" + localAccount);           // ① 人工映射优先（省一次远程调用）
    if (mapped != null && !mapped.toUpperCase().startsWith("MAP_")) return mapped;

    int ttlMin = intDict(K_USER_CACHE_TTL_MIN, 720);
    if (ttlMin <= 0 || cacheManager == null) {             // ② 缓存关闭 → 直查
        return lookupYyUserId(localAccount);
    }
    return cacheManager.get(CACHE_ACCOUNT, localAccount, String.class,
            new Supplier<String>() {
                public String get() { return lookupYyUserId(localAccount); }
            });
}

// YqtApiClient.java:404  —— 装载函数：失败只 warn，返回 null
private String lookupYyUserId(String account) {
    // code → name(requireUnique) → email 三级降级；任何一级成功就返回
    // 全部失败：log.warn + trace，return null  ← 由 TwoLevelCacheManager 保证 null 不进缓存
}
```

**这个 `return null` 是全项目最关键的一行之一**：它触发 4.2 节那条"失败不缓存"铁律。

### 6.5 token 共享：Redis + SET NX 抢锁

单体时代的 `volatile cachedToken` 在 4 实例下会变成 4 次鉴权调用。现在：

```
getToken()
 ├─ ① 本地 volatile 快速路径（未过期直接返回，零网络）
 ├─ ② synchronized 双检
 ├─ ③ 失败退避：now - lastFailAt < 30s → 直接返回旧 token（防雪崩）
 ├─ ④ readSharedToken()：Redis GET integrated:yqt:token → 值格式 "token|过期毫秒"
 │      解析后若 now >= exp - 5min（REFRESH_AHEAD_MS）视为过期
 └─ ⑤ fetchWithLock(now)
        ├─ SET NX integrated:yqt:token:lock  (TTL 10s)
        │    ├─ 抢到 → 真正调鉴权接口 → writeSharedToken → finally DEL 锁
        │    └─ 抢不到 → 每 100ms 轮询 readSharedToken，最多 3s；超时自己 fetch
        └─ 写 Redis：TTL = max(60, ttlMs/1000)
```

| 常量 | 值 | 作用 |
| --- | --- | --- |
| `REFRESH_AHEAD_MS` | 5×60×1000 | 提前 5 分钟刷新 |
| `DEFAULT_EXPIRE_MS` | 7000×1000 | 对方不返回 expire 时的兜底 |
| `MIN_RETRY_INTERVAL_MS` | 30×1000 | 失败后最小重试间隔 |
| `LOCK_TTL_SECONDS` | 10 | 锁自动过期，防死锁 |
| `LOCK_WAIT_MS` | 3000 | 等锁上限 |

**抢锁的意义**：4 个实例同时启动，只有 1 个真正调鉴权，其余 3 个等到 token 后直接读 Redis。
**Redis 不可用时**（`redis == null`）退化为原单机行为，不影响功能。

验证：

```bash
redis-cli GET integrated:yqt:token     # → mock-access-token-1794309851847|1794317051856
```

### 6.6 回调防回环：ThreadLocal 而不是全局开关

场景：一轻通回调我方「已读」→ 我方回写 BPS 待阅状态 → BPS 又触发一次 `afterConfirm` → 死循环。

```java
// YqtCallbackController.java:160-173
api.beginSuppress();                       // 标住"当前线程正处于回调处理中"
try {
    bps.confirmNotification(notificationId);
} finally {
    api.endSuppress();                     // 必须 finally，否则线程池复用时永久抑制
}
```

`YqtApiClient` 里用 `ThreadLocal<Boolean> suppressed`（第 197 行），注释写明：

> 用 ThreadLocal 而不是全局开关，避免误伤其它线程的正常推送。

**这里是唯一能安全用 ThreadLocal 的场景**：抑制状态的生命周期 = 一次同步调用，正好等于一个线程的执行片段。
（注意：如果中间有 `@Async` 或线程池切换，ThreadLocal 会丢——本项目是同步调用，安全。）

### 6.7 三张表：内存状态怎么搬进 MySQL

`integrated-yqt-service/src/main/resources/db/schema-mysql.sql`（70 行）：

| 表 | 原内存结构 | 关键设计 |
| --- | --- | --- |
| `yqt_notification` | `Map<Long,String> notificationStates` + `AtomicLong(1024)` | `NOTIFICATION_ID BIGINT AUTO_INCREMENT`，**`AUTO_INCREMENT = 1025`** 对齐原起点；`STATE` 值域 `UNREAD/READ/DELETED` |
| `yqt_process_state` | `Map<String,Integer> processStates` | `PROCESS_INST_ID VARCHAR(64)` 主键，`STATE INT` |
| `yqt_employee_dir` | `LinkedHashMap` 里 5 条演示数据 | `ACCOUNT` 主键 + `SORT_NO` 保序；5 条种子 `ON DUPLICATE KEY UPDATE` 幂等 |

**两个迁移技巧**：

1. **`AUTO_INCREMENT = 1025` 对齐原 `AtomicLong(1024)` 的起点**：
   原来是 `notificationSeq.incrementAndGet()` 从 1024 起，第一次返回 1025。
   迁移时如果不设 `AUTO_INCREMENT` 起点，新通知会从 1 开始，与历史 ID 冲突。
   `reset()` 里也会执行 `ALTER TABLE yqt_notification AUTO_INCREMENT = 1025` 恢复起点（失败只 warn）。
2. **`GeneratedKeyHolder` 取自增主键**：

```java
// DemoBpsGateway.java:81
public long newNotification() {
    KeyHolder kh = new GeneratedKeyHolder();
    jdbc.update(conn -> {
        PreparedStatement ps = conn.prepareStatement(
            "INSERT INTO yqt_notification (STATE, TENANT_ID) VALUES ('UNREAD', ?)",
            Statement.RETURN_GENERATED_KEYS);
        ps.setString(1, TENANT);
        return ps;
    }, kh);
    return kh.getKey().longValue();
}
```

**为什么 `findField` 要做字段白名单**：

```java
// DemoEmployeeDirectory.java:83
private static String columnOf(String field) {
    if ("empcode".equalsIgnoreCase(field)) return "EMPCODE";
    if ("empname".equalsIgnoreCase(field)) return "EMPNAME";
    if ("email".equalsIgnoreCase(field))   return "EMAIL";
    return null;                       // 未知字段直接返回 null，不发 SQL
}
```

字段名来自调用方（`YqtApiClient` 传 `empcode`/`empname`），**不能拼进 SQL**——列名无法用 `?` 占位，只能白名单。

### 6.8 `DemoController` 与新配置 `demo.public-base`

拆分后 `DemoController` 有个新问题：它构造"推给一轻通的跳转链接"，链接要用户能在浏览器打开。
单体时代直接写 `"http://localhost:" + port + "/portal/todo..."`，但 `port` 现在是 **8081**（内网端口），
用户浏览器打不开 8081（网关才是 8088）。

```java
@Value("${server.port:8081}")                 private int port;
@Value("${demo.public-base:http://localhost:8088}") private String publicBase;
```

| 用途 | 用哪个 | 为什么 |
| --- | --- | --- |
| 推给一轻通的 portal 链接（5 处：177 / 194 / 285 / 296 / 359） | `publicBase` | 用户浏览器要能打开 → 必须走网关 8088 |
| 自己调自己的回调（247 行） | `"http://127.0.0.1:" + port` | 本机直连，绕开网关少一跳，且不受网关故障影响 |

**这是一个很典型的分层意识**：`publicBase`（对外）与 `port`（对内）是两个不同概念，不能共用一个变量。

### 6.9 `/scenario/full` 十步全链路：这个模块最好的入口

`POST /demo/api/scenario/full` 一次跑完 10 步，是理解整个模块最快的路径：

| 步 | 做什么 | 验证了什么 |
| --- | --- | --- |
| 1 | 待办新增 | `srcMsgId` 后缀 `PUSH` |
| 2 | 待办转已办 | 后缀 `DONE`，businessKey 与第 1 步相同 |
| 3 | 待办撤回 | 后缀 `REVOKE` |
| 4 | 通知推送 | `esnData` 是对象；`businessId = YQT_NOTIFY:1025` |
| 5 | 门户已读回调（通知） | `X-YQT-Token` 鉴权；**calls=0 属设计**（本地抑制，不发外部请求） |
| 6 | 预警推送 | `esnData` 不带（只有通知带） |
| 7 | 门户已读回调（预警） | `ALARM_READ_CONFIRM=false` → 不回写，1026 仍 `UNREAD` |
| 8 | 流程完成刷新我发起的 | `PROC_COMPLETED=7` |
| 9 | 同名账号降级邮箱定位 | name 命中两条 → 降级 email → 唯一命中 |
| 10 | 查无此人 | `ghost` 查不到 → **跳过且不缓存失败** |

> **读响应的坑**：`steps` / `notifications` / `processes` / `calls` 在**响应顶层**，不在 `data` 下；
> 单个 step 的字段是 `step` / `detail` / `calls`（**没有** `name` / `ok`）。
> 用 `$resp.data.steps` 取值会得到 0，容易误判成"功能坏了"。

---

## 第 7 章 integrated-masterdata-service：主数据落库

12 个文件 1532 行。业务规则密集但代码短，**难点全在"6 条落库规则"和"达梦→MySQL 迁移"**。

### 7.1 两条接口与返回契约

```
GET  /rest/services/masterdata              → {"code":200,"msg":"masterdata servlet ready"}
POST /rest/services/masterdata/org          → 单位批量
POST /rest/services/masterdata/employee     → 员工批量（含任职数组）
```

返回结构**必须逐字保持**：

```json
{"code":200,"msg":"接收成功","data":[{"code":"1000","isSuccess":true,"errorMsg":"操作成功"}]}
```

- 整批全成功 → `code=200`；有任何一条失败 → `code=500` + `msg="接收失败：N条处理失败"`。
- **单条失败不影响其它条**（逐条 try/catch）。
- 成功时 `errorMsg` 固定「操作成功」——对方的解析逻辑依赖它。

**注意 `MasterDataController` 的三个方法都返回 `String`，不是 `ApiResult`**（见 4.1 的禁令）。

### 7.2 接收主流程（`MasterDataReceiver` 171 行）

```
receive(body, expectModel)
 ├─ body 空                → failAll("报文为空")
 ├─ JSON 解析失败           → failAll("报文不是合法JSON：…")
 ├─ modelCode 不匹配        → failAll("modelCode不匹配，期望X，实际Y")
 │      MODEL_ORG = "NEIBUDANWEI"（内部单位）
 │      MODEL_EMP = "YUANGONG"（员工）
 ├─ data 空                → failAll("报文data为空")
 └─ 逐条处理（每条 try/catch，互不影响）
        item.put("timestamp", 外层timestamp)      ← 时间戳透传给每条
        ├─ 单位：orgService.save(item)
        └─ 员工：empService.save(item)（内部再处理 renzhi 任职数组）

    单位批次收尾（两段式，这是精妙处）：
      for 每个 code → orgService.refillParent(code)      ← 先全部回填上级
      Collections.sort(codes, LEVEL_ORDER);              ← 按 orgPath 层级升序
      for 每个 code → orgService.refillOrgSeq(code)      ← 再按父先子后重建 ORGSEQ
      orgService.evictOrgCache();                        ← 整批统一失效一次
```

**为什么必须两段式**：

- `refillParent` 只依赖父单位**存在**，与顺序无关 → 可以一批先做完。
- `refillOrgSeq` 需要**父单位的 seq 已经算好** → 必须严格"父先子后"。
  所以先按 `orgPath` 的层级（`MasterDataUtil.levelOf` = `/` 个数 + 1）排序，再逐个重建。
- 如果不排序，子单位先算 → 拿到父单位的旧 seq（或空）→ ORGSEQ 错乱 → 平台侧的机构树显示错层。

### 7.3 六条落库规则（业务核心，全部来自现场）

| # | 规则 | 代码位置 | 不遵守的后果 |
| --- | --- | --- | --- |
| 1 | 上级先落 `PORGCODE`，整批落库后再回填 `PARENTORGID` / 重建 `ORGSEQ` | `Receiver` 两段式 | 递归查不到父 → 树断 |
| 2 | `PORGCODE == ORGCODE` 视为顶级，`parentOrgId = null` | `MasterDataOrgService.refillParent` | 达梦 `CONNECT BY` 死循环 |
| 3 | `ORGID` 一律按 `unitCode` 查机构表（员工级优先，其次主任职单位代码） | `MasterDataEmpService` | 员工挂错单位 |
| 4 | `USERID` 与 `LOGINNAME` 同值（`USERID` 列宽 **30**） | `MasterDataEmpService` | 列宽超限 / 登录串号 |
| 5 | 任职按 `empCode` **全量覆盖**；不带 `renzhi` 与空数组**同义**都清空 | `saveTenures` | 兼职记录残留 |
| 6 | 员工落库后同步 `ORG_EMPORG`（`ISMAIN='y'`） | `syncEmpOrg` | **"列表有人、树里没人"** |

另外两条容易忽略的：

- **单位解析不到时保留原值**（COALESCE 语义）——`unitCode/unitName` 不清空。
  否则一次数据不全就把所有员工的归属抹了。
- **任职校验"全有或全无"**：`saveTenures` 先把所有任职校验一遍，任一条失败就整批不变更。
  注释写明理由：避免"删了却插不回去"。

失败文案是精确的（对方按文案排查问题）：

```
第{i+1}条任职代码[{renzhi.code}]为空
任职[{rzCode}]的单位编码[{orgFullName}]在内部单位中不存在
```

### 7.4 达梦 → MySQL 8：七类不兼容

`schema-mysql.sql`（134 行）头部注释逐条列出其中六类（`ALTER TABLE ... ADD (...)`、`VARCHAR2`、
`NUMBER`、`CREATE SEQUENCE`、`SYSDATE`、`COMMENT ON COLUMN`），表里补上第七类 `ALTER TABLE ... MODIFY`：

| 达梦写法 | MySQL 8 写法 | 说明 |
| --- | --- | --- |
| `ALTER TABLE X ADD (A INT, B VARCHAR2(10))` | 直接写完整 `CREATE TABLE` | MySQL 的 `ADD` 要逐列；且原脚本是"给已有平台表打补丁"，这里改成自建全量表 |
| `VARCHAR2(n)` | `VARCHAR(n)` | Oracle 系类型名 |
| `NUMBER(20)` | `BIGINT` | — |
| `CREATE SEQUENCE … START WITH 100001` | **号段表 `INTEGRATED_SEQ`** | MySQL 8 没有 sequence |
| `SYSDATE` | `CURRENT_TIMESTAMP`（`DATETIME DEFAULT`） | — |
| `COMMENT ON COLUMN …` | 列注释写进 `CREATE TABLE` 或省略 | — |
| `ALTER TABLE … MODIFY COL …` | 建表时直接给正确宽度 | — |

### 7.5 ★ 号段表：`LAST_INSERT_ID(expr)` 的真正用法

这是整个数据层最值得学的技巧。

```java
// MasterDataStore.java:69
private long nextVal(String seqName) {
    int updated = jdbc.update(
        "UPDATE INTEGRATED_SEQ SET SEQ_VAL = LAST_INSERT_ID(SEQ_VAL + 1) WHERE SEQ_NAME = ?", seqName);
    if (updated == 0) {                        // 行不存在则先建
        jdbc.update("INSERT INTO INTEGRATED_SEQ (SEQ_NAME, SEQ_VAL) VALUES (?, 100000)", seqName);
        jdbc.update("UPDATE INTEGRATED_SEQ SET SEQ_VAL = LAST_INSERT_ID(SEQ_VAL + 1) WHERE SEQ_NAME = ?", seqName);
    }
    return jdbc.queryForObject("SELECT LAST_INSERT_ID()", Long.class);
}
```

**为什么不能写成 `SELECT SEQ_VAL + 1` 再 `UPDATE`**：

```
实例A: SELECT SEQ_VAL → 100
实例B: SELECT SEQ_VAL → 100      ← 读到同一个值
实例A: UPDATE SET SEQ_VAL = 101
实例B: UPDATE SET SEQ_VAL = 101  ← 覆盖，A 和 B 拿到同一个 ID
```

分布式环境下必然重复。这就是经典的"读-改-写竞态"。

**正确姿势**：`LAST_INSERT_ID(expr)` 是 MySQL 的一个特殊函数——**求值 expr 并把结果记到"当前连接的" LAST_INSERT_ID 里**。
所以 `SET SEQ_VAL = LAST_INSERT_ID(SEQ_VAL + 1)` 在**一条语句里**完成"自增 + 把新值记到连接状态"，
随后 `SELECT LAST_INSERT_ID()` 读的是**本连接**刚记的值，不会串号。

起点仍是 100001（种子 `SEQ_VAL = 100000`，第一次 +1），与原 `AtomicLong(100000).incrementAndGet()` 完全一致。

**为什么 `clear()` 故意不重置序列**：

```java
// MasterDataStore.java:277
@Transactional
public void clear() {
    // DELETE 四张表，但**不**重置 INTEGRATED_SEQ
}
```

对齐原 `clear()` 不清 `AtomicLong` 的行为。而且重置序列会让"已删除的 ID"被新数据复用，
如果外部系统（主数据平台）按 ID 做过缓存，就会出现"ID 相同但对象不同"的脏读。

### 7.6 四张表 + 一张号段表

| 表 | 主键 | 关键字段 | 索引 |
| --- | --- | --- | --- |
| `ORG_ORGANIZATION` | `ORGID` | `ORGCODE`（唯一）、`ORGNAME`、`ORGSEQ`、`ORGLEVEL`、`ORGTYPE`、`ORGZTYPE`、`ISVIRTUALORG`、`STATUS`、`PORGCODE`/`PARENTMGMTORG`、`PARENTORGID` | `UK_ORG_ORGANIZATION_CODE`、`IDX_…_PARENT`、`IDX_…_NAME(ORGNAME(100))` |
| `ORG_EMPLOYEE` | `EMPID` | `EMPCODE`（唯一）、`EMPNAME`、`LOGINNAME`、`USERID`、`UNITCODE`、`ORGID`、`EMPSTATUS`、`STATUSCODE` | `UK_ORG_EMPLOYEE_CODE`、`IDX_…_ORG`、`IDX_…_LOGINNAME` |
| `ORG_EMP_TENURE` | `RZID` | `EMPCODE`、`RZCODE`、`EMPLOYMENTTYPE`、`ORGCODE`、`DEPTCODE`、`STARTDATE`/`ENDDATE` | `IDX_EMP_TENURE_EMP(EMPCODE)` |
| `ORG_EMPORG` | `EMPID` | `ORGID`、`ISMAIN`、`TENANT_ID` | `IDX_ORG_EMPORG_ORG` |
| `INTEGRATED_SEQ` | `SEQ_NAME` | `SEQ_VAL` | — |

字段值映射（全在 `MasterDataUtil`，174 行，一行没改）：

| 源字段 | 目标字段 | 映射 |
| --- | --- | --- |
| `dataStatus` | `STATUS`/`DATASTATUS` | `F` → `02`，其它 → `01` |
| `orgType` | `ORGTYPE` | `4`→`department`、`41`→`virtual_org`、其它→`company` |
| `orgType` | `ORGZTYPE` | `4`→`02`、`41`→`03`、其它→`01` |
| `orgType` | `ORGZDESC` | `4`→部门、`41`→其他、`1`→事业单位、其它→法人单位 |
| `isVirtualOrg` | `ISVIRTUALORG` | `Y`→`01`，否则 `02` |
| `employeeStatus` | `STATUSCODE`/`EMPSTATUS` | `2`→`02`/leave、`3`→`03`/off、`4`→`04`/off、其它→`01`/on |
| `renzhi[].orgFullName` | `ORG_EMP_TENURE.ORGCODE` | 原样（传的是组织编码） |
| `department` | `DEPTCODE` | 原样 |
| 外层 `timestamp` | `INVEST_PUSH_DATA_TIME` | 毫秒 Number → `Date`，否则 `new Date()` |

### 7.7 缓存接入的三个位置

| 位置 | 做了什么 | 为什么 |
| --- | --- | --- |
| `MasterDataOrgService.findOrg` | 包一层 `cacheManager.get(CACHE_ORG, codeOrName, OrgRecord.class, → store.findOrgByCodeOrName)` | 员工批量落库时每条都要查单位 → N 次重复查询 |
| `MasterDataOrgService.refillOrgSeq` | 父节点查找从"遍历 `store.allOrgs()`"改成 `store.findOrgById(parentOrgId)` | 遍历全表是 O(N)，回填一批就是 O(N²) |
| `MasterDataReceiver` 单位批次收尾 | `orgService.evictOrgCache()` **一次** | 逐条失效会打爆 Redis（见 4.6 铁律③） |

**注意 `MasterDataEmpService` 里两处用的是 `orgService.findOrg`（走缓存），`MasterDataOrgService` 自己内部用的是 `store.findOrgByCodeOrName`（直查）**——
这正是 4.6 的铁律②"写路径必须直读库"。因为在 `save()` 过程中刚写进去的数据，缓存里可能是旧的。

---

## 第 8 章 integrated-ai-service：langchain4j 智能助手

15 个文件 2357 行（含 5 个测试类 / 38 用例）。**这是全项目技术含量最高、坑也最多的模块。**

### 8.1 为什么要引入 langchain4j（而不是手写 HTTP 调模型）

手写一次"带工具调用"的对话，最容易漏掉的一件事是：

> 模型返回 `tool_calls` → 你执行工具 → **必须把工具结果作为一条独立消息放回消息列表**，再问一次模型。

漏了这一步，表现就是：模型一直重复发起同一个工具调用，直到框架抛
`IllegalStateException: Something is wrong, exceeded 100 sequential tool executions`。

`AiServices` 把这个循环（以及 `@Tool` 注解解析、`ToolSpecification` 生成、`ChatMemory` 读写）都封装了。
代价是要理解它的约定——见 8.5 的四个坑。

### 8.2 四层装饰链：项目最有设计感的代码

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
                            ├──▶ MasterDataTools  ──lb──▶ masterdata:8082
                            └──▶ RedisChatMemoryStore ──▶ Redis integrated:ai:memory:*
```

**为什么 Nudge 在外层、Recovery 在内层**：

Recovery 的职责是"模型**调了**工具但写成了文本"，它修好后返回的 `AiMessage` 里**有** `toolExecutionRequests`。
Nudge 的判定是"这次**有没有**发起工具调用"。如果 Nudge 在内层，它看到的还是"没调用"，会白重试一次。
放外层，它看到的是 Recovery 修好后的结果 → 已经调用了就不再干预。**顺序错了就是双重开销。**

### 8.3 `MockChatModel`：一个能测试的假模型

`provider=mock` 时用，特点：

1. **不联网**，所以 CI 里能跑、断网也能演示。
2. **`implements ChatLanguageModel` 且重写了带工具的重载**（见 8.6）。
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

### 8.4 `RedisChatMemoryStore`：会话记忆为什么放 Redis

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

### 8.5 ★★ 四个必须踩过的坑（这一段是本文最值钱的部分）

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

**修法**：完整序列化四种消息类型（见 8.4）。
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
# integrated-ai-service/src/main/resources/application.yml
integrated:
  ai:
    timeout-seconds: 180        # 与网关 per-route 180000 对齐（冷启动实测 29+ 秒）
    max-retries: 0              # ★ 框架层重试会和 Nudge 重试叠加成 3 倍耗时
    local:
      temperature: 0.0          # ★ 贪心解码，缓解坑 C
```

`max-retries: 0` 的推理：一次冷启动 29 秒 + Nudge 重试再来一次 ≈ 60 秒，如果框架层还重试 1 次 → 90 秒以上 → 必然超时。
**"重试"这件事只能有一个地方做**，否则指数放大。这里把重试收归到 Nudge（明确知道重试目的、只重试 1 次、有预算保护）。

### 8.6 自定义模型必须重写"带工具"的那个重载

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

### 8.7 5 个接口

| 方法 | 路径 | 作用 | 备注 |
| --- | --- | --- | --- |
| POST | `/ai/chat` | 对话 | body `{sessionId, question}` |
| POST | `/ai/tool` | **直连工具** | body `{tool, arg}`；不经模型 |
| GET | `/ai/session` | 查会话 | `sessionId`、`redisKey`、`messages`、`ttlSeconds`、`preview` |
| POST | `/ai/session/clear` | 清会话 | — |
| GET | `/ai/state` | 运行态 | `provider`、systemPrompt、超时、各 provider 配置（apiKey 只回 `apiKeySet`） |

**为什么把"验证链路"和"验证模型"拆成两个接口**（`/ai/tool` vs `/ai/chat`）：

> 模型不可用（关机、没网、限流）时，`/ai/tool` 仍能证明"服务是活的、服务发现是通的、主数据是可查的"。
> 排查时能立刻分辨是**模型的问题**还是**服务的问题**。

### 8.8 5 个测试类 / 38 个用例：哪些规则被锁住了

| 测试类 | 用例数 | 锁住的规则 |
| --- | --- | --- |
| `RedisChatMemoryStoreSerializationTest` | 3 | 四种消息 JSON 往返不丢；`keyOf` 前缀；未知 type 跳过 |
| `MockChatModelTest` | 5 | 意图识别；本轮结果收尾；**上一轮结果不能当本轮答案**；意图优先级；闲聊不调工具 |
| `ToolCallNudgeModelTest` | 13 | shouldNudge 四道门；**编造数据必须介入**；两次不调 → 兜底文案；重试异常 → 兜底；闲聊不介入 |
| `ToolCallTextRecoveryModelTest` | 8 | 纯 JSON / markdown 围栏 / 字符串 arguments / 未下发工具名不还原 / 非法 JSON 不抛异常 |
| `MasterDataToolsTest` | 9 | 空入参列举全部；编码/名称/整句命中；**单字符不误命中**；tenures 是 Map 要按键累加；下游异常返回可读句子 |

```bash
mvn -pl integrated-ai-service -am test
# Tests run: 38, Failures: 0, Errors: 0
```

**为什么这些必须有测试**：坑 A 的表现是运行期 100 次死循环，坑 B 的表现是"每轮静默丢上下文"，
坑 D 的表现是"编造员工名单"——三者都不会编译失败、不会启动失败，**只能靠测试和可证伪的验证锁住**。

### 8.9 另外两个"不报错但会坏"的坑

这两个坑的共同点：**编译通过、启动成功、日志无异常**，只有真正发一次请求才暴露。

#### 坑 E：服务发现不生效 → `UnknownHostException`

第一次跑 `/ai/tool` 时返回：

```
统计主数据时出错：I/O error on GET request for
"http://integrated-masterdata-service/api/masterdata/orgs":
integrated-masterdata-service;
nested exception is java.net.UnknownHostException: integrated-masterdata-service
```

根因不是服务没注册（Nacos 里 `count=4` 是好的），而是 `integrated-ai-service/pom.xml` **漏了
`spring-cloud-starter-loadbalancer`**。缺它不会报"少 Bean"，而是运行期根本没有
`LoadBalancerInterceptor` 去把 `http://integrated-masterdata-service/...` 里的服务名换成实例地址，
于是 `RestTemplate` 拿服务名当域名做 DNS 查询，直接 `UnknownHostException`。

修法就是补依赖（`AiConfig` 里的 `@LoadBalanced RestTemplate` 这时才真的有意义）：

```xml
<dependency>
    <groupId>org.springframework.cloud</groupId>
    <artifactId>spring-cloud-starter-loadbalancer</artifactId>
</dependency>
```

> **怎么快速分辨**：看到 `UnknownHostException: <服务名>` 就先去查这一条。
> 如果服务名在 Nacos 里能查到，那问题一定在调用方（依赖 / `@LoadBalanced` / 名字拼写），不在被调用方。

#### 坑 F：`/api/masterdata/tenures` 返回的是 Map，不是数组

`MasterDataTools.summary()` 第一版对 tenures 直接 `JSON.parseArray(...)`，报：

```
com.alibaba.fastjson.JSONObject cannot be cast to com.alibaba.fastjson.JSONArray
```

因为 `MasterDataDebugController` 的 `/tenures` 是**按员工工号为键**返回的：

```json
{"P1": [{"rzId":100003,"rzCode":"R1", ...}], "E10": [{...},{...}]}
```

修法是先 `parseObject` 再遍历 keySet 累加每组数组长度：

```java
JSONObject tenureMap = JSON.parseObject(json);
int total = 0;
for (String empCode : tenureMap.keySet()) {
    total += size(tenureMap.getJSONArray(empCode));   // size 内部判 null
}
```

这条已经写进 `MasterDataToolsTest` 的用例（9 个用例里有一个专门断言
`{"E10":[{...},{...}]}` → "任职记录 2 条"），改了就要跑测试。

---

## 第 9 章 integrated-auth-service：登录与 RBAC

前 8 章讲的都是"把原来的东西拆开并搬上 MySQL"。这一章不一样：**这是一个全新的业务能力**——
原单体里根本没有"用户/单位/权限"这套东西（它假设调用方已经知道自己是谁）。

### 9.1 为什么需要一个独立的权限服务

改造后的系统有 5 个入口（演示台、一轻通回调、主数据接收、AI 对话、权限台），
它们都需要回答三个问题：

1. **你是谁**（认证）
2. **你能调哪些接口**（功能权限）
3. **你能看到哪些数据**（数据权限）

散落在每个服务里实现会立刻出问题：yqt 用一套账号、masterdata 用另一套，
同一个登录态在 AI 服务里认不出来。所以抽成独立服务，其它服务将来通过
`Authorization: Bearer <token>` 统一认。

| 维度 | 值 |
| --- | --- |
| 模块 | `integrated-auth-service`（第 6 个模块） |
| 端口 | **8084** |
| 库 | `integrated_cloud`（这个库改造时就建好了，一直空着，正好给平台级数据用） |
| Java 文件 | 31 个 / 4006 行（含 1 个测试类 3 用例） |
| 依赖 | `integrated-common`（两级缓存）、`spring-boot-starter-web`、`spring-boot-starter-jdbc`、`spring-security-crypto` |
| 网关路由 | `Path=/auth/**` → `lb://integrated-auth-service` |
| 页面 | 网关静态资源 `static/rbac.html`，`/rbac` → 302 `/rbac.html` |

### 9.2 两个"不用什么"的决定

#### 决定 1：只引 `spring-security-crypto`，**不引** `spring-boot-starter-security`

这两个依赖只差一个单词，行为差一个数量级。

```xml
<!-- integrated-auth-service/pom.xml -->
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

### 9.3 六张表与种子策略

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

### 9.4 权限判定的三层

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

### 9.5 ★ 权限变更怎么做到"立即生效但不踢人"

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

### 9.6 ★★ 一个"从来没生效过"的防护：登录失败计数被事务回滚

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

### 9.7 组织树：为什么冗余 ORG_PATH，以及环检测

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
这跟第 7 章主数据那边的自环保护是同一个思路，只是发生在两张不同的表上。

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

### 9.8 前端契约：rbac.html 怎么跟后端对齐

页面是网关的静态资源（`integrated-gateway/src/main/resources/static/rbac.html`），
接口走 `/auth/**` 转到 8084。**页面本身不含任何业务逻辑**，只做两件事：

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

### 9.9 接口清单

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

### 9.10 已经实测通过的场景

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

## 第 10 章 integrated-netty-service：一个专门用来学 Netty 的服务

前九章讲的是"把单体拆成微服务"。这一章是另一种用途：**同一个工程里，单开一个服务做 Netty 实验台**。

它跟业务没关系，不碰任何现有服务，也**不依赖 `integrated-common`**——
理由在 10.1 里说清楚。它的全部价值是：把 Netty 里最容易停留在"看懂了但没感觉"的三件事
做成可量化、可复现的观测。

### 10.1 为什么单开一个服务，而不是塞进现有服务

三个理由，一个技术性的、一个学习性的、一个工程性的：

**技术性**：Netty 服务要**直接监听裸 TCP 端口**。如果塞进 yqt 或 auth 里，
那些服务的 `application.yml`、健康检查、Nacos 注册都会混进"这不是业务端口"的东西，
排查真实问题时多一层噪音。单开一个服务，端口边界是干净的：8085 是它的 HTTP 控制面，
9098/9099 是它的实验对象。

**学习性**：实验台需要"故意设成不正常"的配置。`workerThreads=2` 就是典型——
如果 EventLoop 有 16 条，8 个并发请求根本排不上队，"阻塞 EventLoop 会拖慢别人"
这个现象被稀释掉了，实验就失去意义。这种配置放业务服务里是错的，放实验台里是对的。

**工程性**：它不引 `integrated-common`。`common` 里有 `CacheAutoConfiguration`，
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
    body.put("service", "integrated-netty-service");
    body.put("timestamp", Long.valueOf(System.currentTimeMillis()));
    return body;
}
```

> **可推广的判断**：一个模块"要不要依赖公共库"，答案是看公共库的自动装配
> 对这个模块是资产还是负担。不是为了统一就硬套。

### 10.2 一个 Spring Boot 服务里同时跑 HTTP 和两条裸 TCP

```
                浏览器
                  │  HTTP
                  ▼
        整合网关 integrated-gateway :8088
                  │  lb://  Path=/netty/**
                  ▼
   integrated-netty-service :8085  ← Spring Boot / Tomcat（控制面）
                  │
                  ├── 内部自连 ─────────────┐
                  ▼                          ▼
        :9099 blocking TCP          :9098 offloaded TCP
        （裸 TCP，NioEventLoopGroup）  （裸 TCP，NioEventLoopGroup + 线程池）
```

三条端口的分工：

| 端口 | 协议 | 谁在监听 | 能否经网关 |
|---|---|---|---|
| **8085** | HTTP | Tomcat（Spring Boot 内嵌） | **能**（路由 `Path=/netty/**`） |
| **9099** | 裸 TCP | `NioEventLoopGroup` + ServerBootstrap | **不能** |
| **9098** | 裸 TCP | `NioEventLoopGroup` + ServerBootstrap | **不能** |

这是本工程里**唯一一个"网关不是唯一入口"的服务**。原因不是设计失误，是协议决定的：
网关是 HTTP 反向代理，它没办法把裸 TCP 连接"转发"给后端——那不是代理，是四层转发（需要另外的组件）。

**那页面上怎么做对比实验？** 由服务内部用 Netty 客户端去连自己的 9098/9099：

```
浏览器 ──POST /netty/lab/latency──▶ 8085 控制器
                                       │
                                       └─ LatencyLabService 起 N 个线程
                                            └─ NettyProbeClient.send(9099 或 9098, "SLOW 300")
                                                 └─ 新建 NioSocketChannel 连接 → 写命令 → 读响应 → 关连接
```

`NettyProbeClient` 自己就是一个完整的 Netty 客户端最小样例（`Bootstrap` +
`NioSocketChannel` + 三个解码器 + `SimpleChannelInboundHandler` + `CountDownLatch`），
想学"客户端怎么写"直接读它，137 行。

> **它故意不复用连接**：每次 probe 新建一条连接。理由是省掉"请求-响应配对"的复杂度
> （复用连接时要自己做 id 关联）。代价是测不到连接复用带来的收益——这个取舍写在类注释里。

### 10.3 HTTP 和 TCP 的启动时机不一样（一个很容易误判的坑）

Spring Boot 的 Web 服务器在 refresh 的最后阶段启动，而 Netty 的 TCP 服务如果用
`@PostConstruct` 启动，会在**Nacos 注册之前**——端口先占了，服务却发现不了自己，
后面还会因为注册失败把进程带下去（见 6.5 的那类问题）。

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

**后果**：8085 会先 LISTEN，9098/9099 要晚几秒才绑端口。日志顺序是

```
Started NettyServiceApplication in 20.373 seconds
[blocking] Netty TCP 服务已启动：port=9099, boss=1 线程, worker=2 线程, 业务线程=无（业务在 EventLoop 上执行）
[offloaded] Netty TCP 服务已启动：port=9098, boss=1 线程, worker=2 线程, 业务线程=4
```

所以**判断这个服务是否就绪，要探 9099，不能探 8085**。
用 8085 做判据会在脚本里稳定地"看起来启动成功、实际 TCP 还没好"。

> 这里还有一个值得记住的设计取舍：`startOne` 把异常吞掉了（只 log.error）。
> 理由是"实验台的 TCP 端口被占用"和"整个 HTTP 控制面不可用"是两件事严重程度不同的故障，
> 不该让前者杀掉后者。对照 `NettyServerRegistry` 里的 `running` 字段——
> `/netty/state` 会把 `running:false` 如实报出来，用户能看见问题。

### 10.4 管线：5 个 handler 以及"少了它会怎样"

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

### 10.5 ★★ blocking vs offloaded：一行代码的差别，2 倍的差距

这是整个实验台的核心。两条 TCP 服务除了端口和线程模型，**其他代码完全共享**：

```java
// core/CommandHandler.java  channelRead0
final String command = stripBom(line).trim();
if (businessExecutor == null) {
    handle(ctx, command);                                  // 9099：在 EventLoop 线程上直接跑
} else {
    businessExecutor.execute(new Runnable() {              // 9098：丢进业务线程池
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
把 `workerThreads` 改成 4，比值就会掉到 1× 左右——这正好是最好的练习（见第 15 章练习）。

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

### 10.6 ByteBuf：双指针与引用计数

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

### 10.7 ★★ 这个服务里踩出来的 4 个真实缺陷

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

**现象像随机失败**：用 .NET `StreamWriter` 连 9099，第一条 `PING` 返回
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

#### 缺陷 3：结论文案用错基准（见 10.5，数字对、解释错）

#### 缺陷 4：`System.getProperty("server.port")` 拿不到 yml 里的端口

**现象**：页面显示的 `httpPort` 与实际不符（返回默认值）。

**根因**：端口写在 `application.yml` 里时，`server.port` 不是 JVM 系统属性，
`System.getProperty("server.port")` 返回 `null`，代码里 `== null ? 8085 : parse(...)`
就悄悄退回了默认值。只有用 `--server.port=xxx` 命令行传参时系统属性才存在。

**修法**：

```java
// 端口可能来自 application.yml（Spring 属性），不一定是 JVM 系统属性
@Value("${server.port:8085}")
private int httpPort;
```

> **可推广的规则**：Spring 的配置有多个来源（yml / 命令行 / 环境变量 / 系统属性），
> `System.getProperty` 只覆盖其中一部分。在 Spring 应用里读配置，优先用 `@Value` 或
> `Environment`，而不是直接读系统属性。

### 10.8 8 个 HTTP 接口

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

### 10.9 页面与上手路径

页面 `http://localhost:8088/netty`（`integrated-gateway/src/main/resources/static/netty.html`，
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
5. 打开终端 `telnet 127.0.0.1 9099`，在页面命令台里点"广播"，看终端里那行文字冒出来。

第 4 步是这个服务存在的最大理由：**把"配置改一个数字，现象就变"这件事变成可亲手验证的**。

---

## 第 11 章 数据层全景：MySQL / Redis / Caffeine 各管什么

### 11.1 三层职责划分

| 存储 | 存什么 | 断电会怎样 | 谁在用 |
| --- | --- | --- | --- |
| **MySQL 8** | 唯一事实源：机构/员工/任职/待阅状态/流程状态/员工目录/用户角色权限 | **不可丢** | yqt（3 表）、masterdata（5 表）、auth（6 表）；netty **不用库** |
| **Redis** | ① 缓存 L2 ② access_token ③ AI 会话记忆 ④ 登录会话 ⑤ 缓存失效广播 | 可丢（业务变慢/要重新鉴权/会话丢失/被强制重登，但不掉数据） | common 被 yqt/ai/auth 使用；netty 不引 common，故完全不用 Redis |
| **Caffeine** | 缓存 L1（进程内，纳秒级） | 无所谓 | 同 Redis ① |

**判断一条数据该放哪里，问三个问题**：

1. 丢了会不会掉业务数据？→ 会 → MySQL。
2. 需要跨实例共享吗？→ 需要 → Redis（或 MySQL）；不需要 → Caffeine 就够。
3. 能接受多旧？→ 决定 TTL。

### 11.2 database-per-service

| 服务 | 库 | 表 |
| --- | --- | --- |
| yqt | `integrated_yqt` | `yqt_notification`、`yqt_process_state`、`yqt_employee_dir` |
| masterdata | `integrated_masterdata` | `ORG_ORGANIZATION`、`ORG_EMPLOYEE`、`ORG_EMP_TENURE`、`ORG_EMPORG`、`INTEGRATED_SEQ` |
| auth | `integrated_cloud` | `auth_user`、`auth_org`、`auth_role`、`auth_perm`、`auth_user_role`、`auth_role_perm` |
| netty | **无** | 故意的：这个服务是 Netty 实验台，不接数据库，免得"连不上库起不来"干扰实验（见第 10 章） |

**没有跨库 JOIN、没有分布式事务**——这是拆分后能保持简单的关键。
如果两个服务要互相读数据，走 HTTP 接口（AI 服务调 masterdata 的 `/api/masterdata/*` 就是例子），而不是直接读对方库。

三个库都在 `schema.sql` 里用 `CREATE TABLE IF NOT EXISTS` + 幂等种子，配合：

```yaml
spring:
  sql:
    init:
      mode: always
      schema-locations: classpath:db/schema-mysql.sql
```

→ **服务启动自动建表/补种子，且可重复执行**。这让"换台机器拉起整套系统"变成一次 `run.bat`。

### 11.3 Redis 的七个 key 空间

| key / 频道 | 类型 | 用途 | TTL |
| --- | --- | --- | --- |
| `integrated:cache:{name}:{key}` | String(JSON) | 两级缓存的 L2 | 按 name（600 / 43200 …） |
| `integrated:cache:evict` | Pub/Sub 频道 | 缓存失效广播 | — |
| `integrated:yqt:token` | String `token\|过期毫秒` | 共享 access_token | `max(60, ttl秒)` |
| `integrated:yqt:token:lock` | String | SET NX 抢锁 | 10 秒 |
| `integrated:ai:memory:{sessionId}` | String(JSON 数组) | AI 会话记忆 | 1800 秒 |
| `integrated:auth:token:{32位hex}` | String(JSON) | 登录会话（整个 SessionUser） | 7200 秒 |
| `integrated:auth:token:user:{userId}` | String | 反向索引：该用户最近一次登录的 token | 7200 秒 |

**命名规范**：`integrated:` 前缀 + 服务名 + 语义 + ID。
好处是运维可以直接 `redis-cli --scan --pattern 'integrated:ai:*'` 只看某个服务的键。

### 11.4 Nacos 注册中心

```yaml
spring:
  cloud:
    nacos:
      discovery:
        server-addr: 127.0.0.1:8848
        namespace: public
```

6 个服务全部注册，网关用 `lb://服务名` 做客户端负载均衡。

```bash
curl "http://127.0.0.1:8848/nacos/v1/ns/service/list?pageNo=1&pageSize=20&namespaceId=public"
# {"count":5,"doms":["integrated-ai-service","integrated-yqt-service","integrated-masterdata-service",
#                    "integrated-auth-service","integrated-gateway"]}
```

**一个容易忽略的对齐**：`spring.application.name` 必须与网关 `uri: lb://<name>` 里的名字**逐字一致**。
写错的表现是网关报 `503 Service Unavailable` + 日志 `Unable to find instance for xxx`。

### 11.5 每个服务需要什么环境（依赖矩阵）

这一节的内容**全部是实测出来的**，不是看 pom 推的。方法：给每个服务用空闲高位端口另起一个 jar，把目标中间件指向一个死端口（`--spring.redis.port=6399`、`--spring.cloud.nacos.discovery.server-addr=127.0.0.1:18848`、把 datasource url 改成不存在的库），**启动后等 20 秒以上**再判断"进程是否还活着 / 端口是否还在监听 / 健康检查是否 200"。

> 为什么非得等 20 秒：缺陷一的那个 bug，启动瞬间端口是监听的、请求还 200，十几秒后进程才自杀。只探一次会得到假绿——这个教训本身比结论更值钱。

| 服务 | 端口 | Nacos | MySQL | Redis | 其它 | 一句话 |
|---|---|---|---|---|---|---|
| integrated-gateway | 8088 | **必需** | 不需要 | **不需要** | JDK 1.8 | pom 里就没有 `spring-boot-starter-data-redis`，日志里连"两级缓存初始化"都不出现 |
| integrated-yqt-service | 8081 | **必需** | **必需** `integrated_yqt` | 需要（软） | JDK 1.8 | 待办/通知/员工目录都落库 |
| integrated-masterdata-service | 8082 | **必需** | **必需** `integrated_masterdata` | 需要（软） | JDK 1.8 | 四张 `ORG_*` + 号段表 |
| integrated-ai-service | 8083 | **必需** | 不需要 | 需要（软） | Ollama 11434（仅 `provider=local`） | 会话记忆 `RedisChatMemoryStore` 与工具缓存都在 Redis；yml 里没有 datasource |
| integrated-auth-service | 8084 | **必需** | **必需** `integrated_cloud` | 需要（软） | JDK 1.8 | 六张 `auth_*` 表 |
| integrated-netty-service | 8085 + TCP 9098/9099 | **必需** | 不需要 | 不需要 | JDK 1.8 | 不引 common，所以也没有 Caffeine/Redis；用 `ApplicationReadyEvent` 起两条 TCP 服务 |

`integrated-common` 是 jar 库，**不单独启动**，被四个业务服务依赖。

#### 三个中间件的"硬度"不一样，这个区别很重要

| 中间件 | 硬度 | 挂了会怎样 | 现场证据 |
|---|---|---|---|
| **Nacos** 8848+9848 | 硬依赖，6 个服务全中 | 六个服务**一个都起不来**；gateway 更迷惑——端口监听约 30 秒后才退出 | `NacosServiceRegistry.register` 抛 `NacosException: Client not connected, current status:STARTING` |
| **MySQL** 3306 | 硬依赖，3 个带 datasource 的服务 | 2 秒内退出 | `spring.sql.init.mode=always` 在启动期建表 → 连不上库 → `HikariPool - Exception during pool initialization` → `Failed to execute database script` → `Application run failed` |
| **Redis** 6379 | **软依赖** | 进程照常起、接口照常 200，退化成本地缓存 + 直查库；只有跨实例失效广播失效 | 见 4.8「Redis 挂掉时会发生什么」 |
| **Ollama** 11434 | 软依赖，且只在 ai-service 且 `provider=local` 时 | 进程不受影响、`/ai/state` 仍 200，只有发对话返回 `ConnectException: Failed to connect to /127.0.0.1:11434` | `provider=mock` 时完全不需要 Ollama |

这个"硬度分层"其实是设计的意图：**注册中心与数据库是启动必需品，缓存不是**。所以 Redis 那一层的所有代码路径（`TwoLevelCacheManager` 的读写、`SessionService` 的本机兜底、失效广播）都必须能吞掉连接异常——这也是 4.x 那两个缺陷值得写进总账的原因：它们把这个意图破坏了。

#### 不想起 Nacos 也能单机调试

```
--spring.cloud.nacos.discovery.enabled=false
```

实测六个服务都 alive / listen / HTTP 200。代价是没有服务发现，网关的 `lb://` 路由会失败，只能直连各服务端口调单个服务。

另一种写法（保留注册代码路径但指向不存在的地址）也实测有效：

```
--spring.cloud.nacos.discovery.server-addr=127.0.0.1:18848 --spring.cloud.nacos.discovery.register-enabled=false
```

#### 配置前缀：2.7 是 `spring.redis.*`，不是 `spring.data.redis.*`

本项目用 Spring Boot 2.7.18，Redis 配置前缀是 **`spring.redis.*`**；`spring.data.redis.*` 是 Boot 3 才改的。写成后者时 2.7 **静默忽略**，参数不生效、连的还是 6379。

第一次测 Redis 依赖就是被这个坑骗了：四个服务"在 Redis 死端口下全部启动成功、登录还能 200"，看起来像 Redis 可有可无，实际是参数根本没进去。**验证配置是否生效，不能只看行为符合预期，还要看反例是否真的打破了预期**——这也是为什么后来测每一个中间件都用了"死端口 + 等 20 秒"这种能证伪的设计。

---

## 第 12 章 踩坑总账（按现象索引）

排查时按"看到什么"查这张表，再去对应章节看详情。

| # | 现象（你会看到什么） | 根因 | 修法 | 详见 |
| --- | --- | --- | --- | --- |
| 1 | 待办转已办后一轻通侧没变化，接口却返回 200 | 三动作共用同一 `srcMsgId`，被当重复消息**静默丢弃** | push/done/revoke 用三个不同后缀 | 6.3 |
| 2 | 账号映射"查不到"要等 12 小时才恢复 | 失败结果被缓存（DNS 抖动一次锁死半天） | `loader` 返回 `null` 时两层都不写 | 4.2 / 6.4 |
| 3 | `310071` / 400 报错 | `esnData` 传成了数组 | 必须是对象 | 1.4 |
| 4 | 门户跳转 404 | OA 报文里的 `&amp;` 没还原 | `cleanUrl` | 1.4 |
| 5 | 无限回调 / 日志刷屏 | 回写 BPS 待阅又触发 `afterConfirm` | `beginSuppress/endSuppress` + ThreadLocal | 6.6 |
| 6 | 网关重启后首批请求 500 | `NamedContextFactory` 在 NIO 线程懒创建 lb 上下文 | `LoadBalancerWarmup` 预热 + phase `MAX_VALUE-2` | 5.3 |
| 7 | `/ai/chat` 冷启动 504 | 全局 30s 超时 < 模型加载 29s | per-route `metadata.response-timeout: 180000` | 5.4 |
| 8 | 命令行覆盖 route metadata 启动失败 | `metadata` 松散绑定不支持部分覆盖 | 只能改 yml | 5.4 |
| 9 | `exceeded 100 sequential tool executions` | 记忆里丢了 tool 消息 | 完整序列化四种消息 | 8.5A |
| 10 | `text cannot be null or blank` + 每轮丢上下文 | `AiMessage.from(null, list)` | `isBlank(text) ? from(list) : from(text, list)` | 8.5B |
| 11 | `answer` 里直接出现工具调用 JSON | 小模型把 tool_call 写成文本 | temperature=0 + 提示词 + `ToolCallTextRecoveryModel` | 8.5C |
| 12 | 多轮会话里编造不存在的员工 | 历史消息诱导跳过工具 | `ToolCallNudgeModel` 强制重试 + 固定兜底文案 | 8.5D |
| 13 | 回答里出现"我需要先调用 findOrg" | 把重试结果当回答返回 | 两次都不调 → 固定兜底文案 | 8.5D |
| 14 | 工具重载报 `Tools are currently not supported` | 自定义模型没重写 default 的带工具重载 | 重写 `generate(messages, specs)` | 8.6 |
| 15 | `UnknownHostException: integrated-masterdata-service` | 缺 `spring-cloud-starter-loadbalancer`（缺它**不报错**） | 补依赖 | 8.9E |
| 16 | `JSONObject cannot be cast to JSONArray` | `/api/masterdata/tenures` 返回的是 Map（按工号为键） | `parseObject` 后遍历 keySet | 8.9F |
| 17 | 序列号重复 | `SELECT SEQ_VAL` + `UPDATE` 有竞态 | `SET SEQ_VAL = LAST_INSERT_ID(SEQ_VAL+1)` | 7.5 |
| 18 | 机构树层级错乱 | 子单位先于父单位重建 ORGSEQ | 按 `levelOf(orgPath)` 升序 | 7.2 |
| 19 | 机构列表有人、树里没人 | 没同步 `ORG_EMPORG` | `syncEmpOrg(isMain='y')` | 7.3 |
| 20 | 一次数据不全把所有员工归属清空 | 单位解析不到时清了 `unitCode` | COALESCE 语义保留原值 | 7.3 |
| 21 | `-pl` 单模块构建找不到 `integrated-common` | 公共库没 install | 加 `-am` | 3.3 |
| 22 | 别的模块拿不到 `@Configuration` | Spring Boot 不扫描其它 jar | `META-INF/spring.factories` | 3.4 |
| 23 | 网关起不来 / 容器被顶掉 | 网关（WebFlux）依赖了带 servlet-web 的 common | 网关不依赖 common | 2.2 |
| 24 | 日志中文乱码 | `-Dfile.encoding=UTF-8` 写在 `-jar` 之后 | 放到 `-jar` 之前 | 13.4 |
| 25 | `.bat` 里 `cd /d %~dp0` 失效、报 `'/' is not recognized` | `chcp 65001` + UTF-8 中文导致字节偏移错乱 | `.bat` 一律纯 ASCII | 13.4 |
| 26 | 用 PowerShell 改 java/yml 后中文全成乱码 / 带 BOM | PS 5.1 按 GBK 读 UTF-8，`Set-Content -Encoding UTF8` 又加 BOM | 用编辑器工具改；BOM 用 `WriteAllBytes($f,$b[3..])` 剥 | 13.4 |
| 27 | `timeout` 在批处理里报 `Input redirection is not supported` | stdin 被重定向 | 用 `ping -n N 127.0.0.1 >nul` 等待 | 13.4 |
| 28 | `mvn` 打包报 `Unable to rename '…jar' to '…jar.original'` | 旧进程还占用着 jar | 先 `stop.bat` 再打包 | 13.4 |
| 29 | 改角色权限后，在线用户全部 401 | 用"踢会话"实现权限生效，多标签页还踢不干净 | 拦截器每请求 `resolve` 权限包，只失效缓存不删会话 | 9.5 |
| 30 | 密码连续错 5 次也不锁账号 | `@Transactional` + "先写计数再抛异常" → 计数被回滚 | 去掉该方法的事务注解 | 9.6 |
| 31 | jar 里的 `rbac.html` 一直是旧版 | Maven 资源插件按时间戳判断，源文件比 target 副本旧就跳过复制 | 删 `target/classes/static/rbac.html` 再 package | 9.8 |
| 32 | 调过一次单位树接口后，扁平单位接口返回嵌套结构 | `nestedTree()` 直接在缓存持有的 `OrgNode` 实例上挂 `children` | 先在缓存对象上浅拷贝，再在副本之间组树（`copyWithoutChildren()`） | 9.7 |
| 33 | Redis 连不上，四个服务全部起不来（`Failed to start bean 'cacheEvictListenerContainer'`） | `RedisMessageListenerContainer` 是 `SmartLifecycle`，refresh 末尾 `start()` 同步连 Redis，异常让整个 refresh 失败；且失败发生在端口监听之后，只探一次会得到假绿 | 子类化容器、只重写 `start()` 并吞掉异常 | 4.8.1 |
| 34 | Redis 明明正常，日志却说"缓存失效广播订阅失败：`Subscriber not created`"，跨实例 evict 失效 | 第一版修法把容器 bean 换成了 `SmartLifecycle` 包装对象，Spring 就不再调容器的 `afterPropertiesSet()`（创建 `Subscriber` 的地方） | bean 必须仍是容器类型（子类），不能换成包装 | 4.8.2 |
| 35 | `state` 里 `connections=1`，但 `broadcast` 返回 `sent=0`、socket 收不到广播 | `ChannelGroup` 从来没 `add` 过（一直是空集合），连接数是 `ServerStats` 另算的，两套计数互相矛盾 | `channelActive` 里 `channels.add(ctx.channel())`（关闭时 ChannelGroup 自己会移除） | 10.7 |
| 36 | 第一条 TCP 命令必失败（`ERR:unknown command [\uFEFFPING]`），后续都正常 | .NET `StreamWriter` 在流开头写 UTF-8 BOM（`EF BB BF`），`String.trim()` 只处理 ≤0x20，去不掉 `U+FEFF` | 协议层加 `stripBom(line)`，首字符是 `\uFEFF` 就 `substring(1)` | 10.7 |
| 37 | 并发实验数字对、但结论文案胡说（把 2 线程分担讲成"比串行快"） | 用 `max`（已含排队时间）当单条基准，`max × 轮次` 比实测大好几倍 | 基准改用 `min`（没排队的那个样本） | 10.5 |
| 38 | 页面显示的 `httpPort` 与实际不符 | `System.getProperty("server.port")` 在端口来自 `application.yml` 时返回 `null`，代码悄悄退回默认值 | 改 `@Value("${server.port:8085}")` | 10.7 |
| 39 | 判断 Netty 服务就绪时"看起来启动成功、实际 TCP 没起" | HTTP 8085 先 LISTEN，9098/9099 要等 `ApplicationReadyEvent` 才绑端口 | 就绪判据探 **9099**，不要探 8085 | 10.3 |

---

## 第 13 章 怎么验证一套微服务真的通了

"接口返回 200"是不够的。下面这套顺序是**从基础设施往业务递进**，任何一层不过，后面的都不用看。

### 13.1 中间件（4 个）

| 检查 | 命令 | 期望 |
| --- | --- | --- |
| MySQL | `mysql -uintegrated -pIntegrated@2026 --protocol=tcp -h 127.0.0.1 -P 3306 -e "SELECT 1"` | 1 |
| Redis | `redis-cli ping` | `PONG` |
| Nacos | `curl http://127.0.0.1:8848/nacos/v1/console/health/readiness` | `200 OK` |
| Ollama（可选） | `curl http://127.0.0.1:11434/api/tags` | 含 `qwen2.5:1.5b` |

### 13.2 构建（一条命令）

```bash
mvn -B -f D:\code\init-code\pom.xml clean package
# 期望：7 个模块全 SUCCESS；Tests run: 38, Failures: 0, Errors: 0
```

### 13.3 启动与注册

```bash
# 一键启动 6 个服务（首次会自动打包；netty 还会额外开 9098/9099 两条裸 TCP）
run.bat
# 单独停
stop.bat
```

| 检查 | 期望 |
| --- | --- |
| 8081/8082/8083/8084/8085/8088 全部 LISTENING | ✅ |
| 9098/9099 LISTENING（Netty 两条裸 TCP） | ✅ ← **要探这两个判断 Netty 是否就绪，探 8085 会假绿**（见 10.3） |
| Nacos `service/list` | `count=6` |
| **六个 out.log 里 `ERROR\|Exception` 计数** | **全部 0** ← 这条最重要 |

### 13.4 九个对外地址

| 地址 | 期望 |
| --- | --- |
| `GET /demo` | **302** → `/index.html`（用 `AllowAutoRedirect=false` 看，`Invoke-WebRequest` 会报"重定向过多"） |
| `GET /index.html` | 200，10999 字节，`<title>一轻通集成演示台</title>` |
| `GET /rest/services/masterdata` | `{"code":200,"msg":"masterdata servlet ready"}` |
| `GET /api/masterdata/orgs` | JSON 数组 |
| `GET /demo/api/cache` | `stats.enabled=true, redisEnabled=true` |
| `GET /ai/state` | `provider=mock`（或 local/cloud） |
| `GET /rbac` | **302** → `/rbac.html`（权限管理台） |
| `GET /auth/state` | `userCount=6, orgCount=6, roleCount=4, permCount=21`（免登录） |
| `GET /netty` | **302** → `/netty.html`（Netty 学习控制台） |
| `GET /netty/state` | 两条 TCP 服务的 `running=true`、`connections`、`bytesIn/bytesOut`（免登录） |

### 13.5 一轻通全链路（10 步）

```bash
curl -X POST "http://localhost:8088/demo/api/scenario/full"
```

**必须逐项核对**（只看"返回 10 步"不算通过）：

| 核对项 | 期望 |
| --- | --- |
| `steps` 长度 | 10 |
| `notifications` | `{"1025":"READ","1026":"UNREAD"}` ← 1026 保持 UNREAD 证明 `ALARM_READ_CONFIRM=false` |
| `processes` | `{"900001":7}` ← `PROC_COMPLETED=7` |
| srcMsgId 三动作 | 分别以 `:PUSH` `:DONE` `:REVOKE` 结尾 |
| businessKey | 三个动作**完全相同** |
| `access_token` | 日志里是 `****`（脱敏） |
| `esnData` | 通知有、预警没有；都是**对象** |

> `/portal/todo` 返回 404 是**正常的**：原单体也没有这个控制器，网关保留了 `/portal/**` 路由但下游无实现。
> 这条留着是为了演示"跳转链接长什么样"，不是缺陷。

### 13.6 主数据落库（要查库验证，不能只看接口返回）

```bash
# 1) 推两个机构（父 + 子）
curl -X POST http://localhost:8088/rest/services/masterdata/org -d '{"modelCode":"NEIBUDANWEI","data":[...]}'

# 2) 推一个员工 + 两条任职
curl -X POST http://localhost:8088/rest/services/masterdata/employee -d '{"modelCode":"YUANGONG","data":[...]}'

# 3) 查库核对
mysql -uintegrated -pIntegrated@2026 --protocol=tcp -h 127.0.0.1 -P 3306 -D integrated_masterdata \
  -e "SELECT ORGID,ORGCODE,ORGSEQ,PARENTORGID,LEVEL=ORGLEVEL FROM ORG_ORGANIZATION"
```

**必查的 6 个落库事实**：

| # | 检查 | 期望 |
| --- | --- | --- |
| 1 | 子单位 `ORGSEQ` | `.父ORGID.自己ORGID.` 格式 |
| 2 | 子单位 `PARENTORGID` | = 父的 ORGID |
| 3 | 员工 `USERID` vs `LOGINNAME` | **相等** |
| 4 | 员工 `ORGID` | 按 `unitCode` 查到的机构 ID，不是空 |
| 5 | 任职 | 全量覆盖：条数 = 报文里 `renzhi` 条数 |
| 6 | `ORG_EMPORG` | 有 `ISMAIN='y'` 的一行 |
| 7 | `INTEGRATED_SEQ` | `ORG/EMP/RZ` 的 `SEQ_VAL` 随推送增长 |

### 13.7 缓存三层证据（见 4.7）

L1 看 `loads` 不增；L2 看重启后 `l2Hits` 增而 `loads=0`；失败不缓存看 `EXISTS` 为 0；广播看 `PUBSUB NUMSUB` 为 2。

### 13.8 AI 服务

```bash
# 不经模型，先证明链路通
curl -X POST http://localhost:8088/ai/tool -d '{"tool":"summary"}'
# → "当前主数据：单位 N 个，员工 M 人，任职记录 K 条。"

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

### 13.9 Netty 服务（这个服务的"通了"要看三样）

HTTP 接口 200 只能算"控制面活了"，TCP 那两条要单独验：

| # | 检查 | 命令 / 做法 | 期望 |
| --- | --- | --- | --- |
| 1 | 两条 TCP 都绑上端口 | `Get-NetTCPConnection -LocalPort 9098,9099 -State Listen` | 各一条 |
| 2 | 裸协议往返 | `telnet 127.0.0.1 9099` 后依次敲 `PING` / `TIME` / `ECHO 中文` / `SLOW 250` / `WHO` / `BYE` | `WELCOME blocking` → `PONG` → `TIME:…` → `ECHO:中文` → `SLOW:DONE:250` → `WHO:1` → `BYE:closing` |
| 3 | **广播真的发出去**（这是缺陷 1 的回归点） | 终端保持连着 9099，另开一个 `POST /netty/broadcast {"server":"blocking","message":"hi"}` | 返回 `sent=1`，**终端里冒出 `[广播] hi` 这一行**。`sent=0` 就是 ChannelGroup 没 add（见 10.7） |
| 4 | 延迟实验能测出差距 | `POST /netty/lab/latency {"server":"blocking","command":"SLOW 300","concurrency":8}` 与 `server=offloaded` 各一次 | blocking ≈ `min×4`、offloaded ≈ `min×2`，比值 **≈2×**（`businessThreads/workerThreads = 4/2`） |
| 5 | ByteBuf 7 步数字自洽 | `POST /netty/lab/bytebuf` | `readableBytes` 5 → 4；`retain` 后 `refCnt=2`；最后一次 `release` 后 `refCnt=0` |
| 6 | 管线顺序 | `GET /netty/lab/pipeline` | 每条 5 个 handler，顺序 idle → frame → decoder → encoder → handler |

> **第 3 项是唯一必须"两个终端同时动"的检查**，也最容易被漏掉：
> 只看 `broadcast` 返回 200 是不够的——缺陷 1 时代它一直返回 200，只是 `sent=0`。

### 13.10 环境坑（Windows 专项）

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

## 第 14 章 代码地图：按学习优先级排序

### 14.1 第一优先级（必读，读完能维护 80% 的需求）

| 文件 | 行数 | 为什么排第一 |
| --- | --- | --- |
| `integrated-common/…/cache/TwoLevelCacheManager.java` | 229 | 全项目唯一共享技术资产；三条铁律都在这里 |
| `integrated-yqt-service/…/service/YqtTodoSyncService.java` | 524 | 幂等键 + businessKey，错一个字就静默失败 |
| `integrated-yqt-service/…/client/YqtApiClient.java` | 745 | 账号映射三级降级 + 失败不缓存 + ThreadLocal 抑制 |
| `integrated-masterdata-service/…/store/MasterDataStore.java` | 400 | `LAST_INSERT_ID` 号段方案 + 全部 SQL |
| `integrated-masterdata-service/…/MasterDataReceiver.java` | 171 | 两段式回填 + 逐条隔离 + 统一失效 |
| `integrated-ai-service/…/config/AiConfig.java` | 159 | 四层装饰链的装配，一句话看懂整个 AI 模块 |
| `integrated-auth-service/…/support/AuthInterceptor.java` | 207 | 认证 + 功能权限 + 每请求刷新权限包（9.5 的修法现场） |
| `integrated-netty-service/…/core/NettyServer.java` | 220 | 一个类看完 Netty 服务端五步：boss/worker、管线 5 个 handler、bind().sync()、优雅关闭、ChannelGroup 广播 |

### 14.2 第二优先级（改需求必然要看）

| 文件 | 行数 | 关注点 |
| --- | --- | --- |
| `integrated-masterdata-service/…/MasterDataEmpService.java` | 256 | 任职全量覆盖 + 校验全有或全无 |
| `integrated-masterdata-service/…/MasterDataOrgService.java` | 220 | refillParent 防自环 + refillOrgSeq |
| `integrated-masterdata-service/…/MasterDataUtil.java` | 174 | 全部字段映射规则 |
| `integrated-yqt-service/…/client/YqtTokenService.java` | 384 | Redis 共享 + SET NX |
| `integrated-yqt-service/…/web/YqtCallbackController.java` | 290 | 回调鉴权 + 防回环 |
| `integrated-yqt-service/…/bps/DemoBpsGateway.java` | 184 | GeneratedKeyHolder + upsert |
| `integrated-ai-service/…/model/ToolCallNudgeModel.java` | 239 | 兜底层的完整推理过程（注释写得最细） |
| `integrated-ai-service/…/memory/RedisChatMemoryStore.java` | 232 | 坑 A / 坑 B 的现场 |
| `integrated-auth-service/…/service/PermissionService.java` | 187 | 数据权限四档摊平 + "范围配不全就退化成仅本人" |
| `integrated-auth-service/…/service/SessionService.java` | 240 | Redis 会话 + 反向索引 + 降级本地 |
| `integrated-auth-service/…/service/OrgService.java` | 383 | ORG_PATH 前缀匹配 + 环检测 + 子树重算 + **树形接口必须在副本上组装**（9.7） |
| `integrated-auth-service/…/store/AuthStore.java` | 578 | RBAC 全部 SQL，含 `AND 1 = 0` 这条越权防御 |
| `integrated-netty-service/…/core/CommandHandler.java` | 240 | `Sharable` handler + "业务在 EventLoop 还是独立线程池"的那一行分支（10.5） |
| `integrated-netty-service/…/service/LatencyLabService.java` | 230 | 并发压测的正确做法：固定线程池 + `CountDownLatch` 同时放行（顺序发测不出差别） |
| `integrated-netty-service/…/service/ByteBufLabService.java` | 160 | 双指针 + 引用计数的 7 步实拍，比任何文档都直观 |

### 14.3 第三优先级（了解即可）

`integrated-gateway/**`（220 行，配置为主）、`MockYqtGatewayController`（模拟外部系统）、
`integrated-netty-service/**` 余下的 `NettyProbeClient`（每次新建连接的探针客户端）、`NettyServerRegistry`、`ServerStats`、
`HttpsTrust`、`YqtTrace`、`MockCallLog`、`PageController`（已废弃）、`model/*`（纯数据类）。

### 14.4 按问题找文件

| 我想改… | 去看 |
| --- | --- |
| 待办推送的字段 | `YqtTodoSyncService`（body 构造）+ `application.yml` 的 `yqt.*` |
| 通知/预警的字段 | `YqtMessageSyncService` |
| 对方接口地址 | `YqtApiClient.resolveUrl` + `application.yml` 的 `yqt.*-url` 覆盖项 |
| 主数据字段映射 | `MasterDataUtil` |
| 表结构 | 各模块 `resources/db/schema-mysql.sql` |
| 缓存 TTL / 开关 | `application.yml` 的 `integrated.cache` |
| 网关路由 / 超时 | `integrated-gateway/application.yml` |
| 换大模型 | `integrated-ai-service/application.yml` 的 `integrated.ai.provider` + `local/cloud` 段 |
| AI 的行为约束 | `system-prompt`（提示词）+ `ToolCallNudgeModel`（代码兜底） |
| 登录 / 权限判定 | `AuthInterceptor`（认证 + 功能权限）+ `PermissionService`（数据权限） |
| 权限点清单 | `integrated-auth-service/src/main/resources/db/schema-mysql.sql`（种子即配置） |
| 单位接口返回结构（扁平 vs 嵌套） | `OrgService.nestedTree()` —— 树形结果必须在副本上组装，不能改缓存对象 |
| Netty 的管线 / 命令 | `NettyServer.initChannel`（管线顺序）+ `CommandHandler`（命令分支） |
| Netty 的线程模型对比实验 | `NettyServer` 的 `offloaded` 布尔 + `LatencyLabService.explain`（结论文案怎么算出来的） |
| 加一个新服务 | 网关 yml 加路由 → 新模块 pom/yml/启动类 → `run.bat`/`stop.bat` 加端口 |

---

## 第 15 章 练习题与自测题

### 15.1 动手练习（从易到难）

| # | 难度 | 题目 | 提示 |
| --- | --- | --- | --- |
| 1 | ⭐ | 给 `DemoBpsGateway.reset()` 增加"重置序列到 1025"的验证：写个 curl 序列证明它真的生效 | 调 `reset` 后 `POST /demo/api/notify/push`，看新通知 ID 是否 1025 |
| 2 | ⭐ | 把 `integrated-yqt-service` 的 `/demo/api/cache` 响应加一个 `hitRate` 字段 | `stats()` 里已有 l1Hits/l2Hits/misses/loads |
| 3 | ⭐⭐ | 新增一个"离职员工查询"工具 `findResignedEmployee` 给 AI 服务 | 仿 `MasterDataTools.findEmployee`；`@Tool` 注解；记得写测试 |
| 4 | ⭐⭐ | 把 `TwoLevelCacheManager.evictAll` 里的 `redis.keys()` 换成 `SCAN` | 用 `RedisTemplate.execute(RedisCallback)` + `ScanOptions`；注意 `cursor` 迭代 |
| 5 | ⭐⭐ | 删掉已废弃的 `PageController`，并证明删了没影响 | 删前：网关 `/demo` 已拦截；删后跑 `scenario/full` |
| 6 | ⭐⭐ | 给 `masterdata` 加一个 `/api/masterdata/organizations/tree` 接口，返回树形结构 | 用 `ORGSEQ` 排序 + `PARENTORGID` 建树；注意别 N+1 查库 |
| 7 | ⭐⭐⭐ | 让 AI 服务支持"流式输出"（SSE） | langchain4j 0.35.0 有 `StreamingChatLanguageModel`；网关需要配 `response-timeout` 且不能用 `Spring` 的缓冲 |
| 8 | ⭐⭐⭐ | 加一个"批量导入 Excel 员工"的接口，要求单条失败不影响其它条 | 复用 `MasterDataReceiver` 的逐条 try/catch + 统一 `evictOrgCache` |
| 9 | ⭐⭐⭐ | 给 `LoadBalancerWarmup` 写一个单元测试，验证 phase 值小于 `WebServerStartStopLifecycle` | 注意 `getPhase()` 返回值断言 `Integer.MAX_VALUE - 2` |
| 10 | ⭐⭐⭐⭐ | 把 Redis 缓存失效广播改用 Redis Stream（持久化，避免订阅者掉线丢消息） | 需要处理重复消费 + 顺序 |
| 11 | ⭐⭐ | 让权限服务支持"一个用户归多个单位" | 现在是 `auth_user.ORG_ID` 单值；改关联表后 `visibleOrgIds` 要跟着改 |
| 12 | ⭐⭐⭐ | 把 `/auth/**` 的鉴权收到网关统一做，下游服务不再各自校验 | 网关要读 Redis 会话；注意网关不能依赖 common（见 2.2 决策 3） |
| 13 | ⭐⭐ | 找出项目里**所有**"从缓存取出对象后又修改它"的地方，逐个判断会不会污染缓存 | 已知一处已修（`OrgService.nestedTree`，见 9.7）；`MasterDataOrgService.findOrg`、`PermissionService.resolve` 都值得看一眼 |
| 14 | ⭐⭐⭐ | 给 `OrgServiceTreeIsolationTest` 再加一个用例：先调树形 → 再改单位名（触发失效）→ 再调树形，验证树里是新数据 | 要 Mockito 桩 `updateOrg` + 覆盖缓存失效路径；重点是"失效路径"本身也要被测到 |
| 15 | ⭐⭐ | 把 `worker-threads` 改成 4、`business-threads` 改成 2，重跑延迟实验，**先预测比值再实测** | 预测：offloaded 变慢、blocking 变快，比值从 ≈2× 掉到 ≈0.5×。这条练习的目的是练"从线程模型推数字" |
| 16 | ⭐⭐ | 给协议加一条新命令 `COUNT`，返回该服务的累计命令数 | 改 `CommandHandler` 的命令分支 + `ServerStats.commands`；顺便想想为什么不用加锁（`AtomicLong`） |
| 17 | ⭐⭐⭐ | 把 `LineBasedFrameDecoder` 换成 `LengthFieldBasedFrameDecoder`（长度字段协议），客户端也要改 | 注意 `maxFrameLength`、长度字段偏移/长度；这是从"文本行协议"走到"二进制协议"的第一步 |
| 18 | ⭐⭐⭐⭐ | 给 Netty 服务加一个 UDP 端口，做同一套命令 | `Bootstrap.channel(NioDatagramChannel.class)` + `DatagramPacket`；对比 UDP 与 TCP 的"没有连接"意味着什么 |

### 15.2 自测题（能答出来说明真懂了）

**架构与决策**

1. 为什么不按 `controller/service/dao` 分层拆微服务？说出一个具体的反例。
2. 网关为什么不能依赖 `integrated-common`？如果一定要复用其中的代码，应该怎么改？
3. "对外路径不变"这条底线，具体保护了什么？（提示：对方系统里有什么东西是写死的）
4. 如果 `integrated-yqt-service` 要部署 3 个实例，哪些代码必须改？（提示：数一下有几处内存状态 / 单机缓存）

**缓存**

5. `TwoLevelCacheManager.get()` 里"`loader` 返回 null 不写缓存"这一行，不写会出什么事故？描述故障链。
6. 为什么 `evictAll` 用 `\u0001` 而不是 `:` 做分隔符？
7. 缓存失效广播里，收到广播的实例为什么"只清本地、不再广播"？
8. 写路径（比如 `MasterDataEmpService.save`）为什么必须直读库而不是读缓存？举一个会出错的具体场景。
9. 如果 Redis 整个挂掉，这套系统还能工作吗？逐个服务说会发生什么。

**业务契约**

10. `srcMsgId` 三个动作必须不同，但 `businessKey` 三个动作必须相同——这两条规则各自保护什么？
11. 为什么账号映射失败绝对不能缓存？把一个"现场事故"讲成故事。
12. 主数据的"两段式回填"（先全部 refillParent，再排序后 refillOrgSeq）如果改成一段式循环里做，会怎样？
13. `INTEGRATED_SEQ` 为什么不能写成 `SELECT SEQ_VAL` 然后 `UPDATE ... SET SEQ_VAL = ?+1`？画个时序图。
14. `clear()` 为什么故意不重置序列？

**AI 与兜底**

15. 为什么"工具消息必须和普通消息一起持久化"？丢掉会发生什么？异常原文是什么？
16. `AiMessage.text()` 为 null 时，为什么必须走 `AiMessage.from(list)` 而不是 `from(text, list)`？
17. `ToolCallNudgeModel` 为什么在 `ToolCallTextRecoveryModel` **外层**？换过来会怎样？
18. 两次都没调工具时，为什么既不返回首次回答、也不返回重试回答，而是给固定文案？
19. `max-retries` 为什么设成 0？
20. 如果让你把这个 AI 服务搬到真实云模型，需要改哪些配置、需要新加什么保护？

**认证与权限**

21. 为什么只引 `spring-security-crypto` 而不引 `spring-boot-starter-security`？后者会偷偷装上什么？
22. 这个项目为什么不用 JWT？说出三个 JWT 做不到、而这套方案做得到的事。
23. 改角色权限后，怎么做到"下一个请求立即生效"却"不把人踢下线"？如果只在会话里存权限快照，会退化成什么？
24. `orgIds == null` 和 `orgIds.isEmpty()` 为什么要区别对待？写反了分别会怎样？
25. 为什么 `AuthService.login` 上不能加 `@Transactional`？举一个"加了才出 bug"的场景。
26. `OrgService.flat()` 的返回值能不能直接挂 `children`？为什么同一个方法会"L1 命中时坏、L2 命中时好"？

**Netty**

27. `worker-threads=2` + `business-threads=4` 时，8 并发 `SLOW 300` 的理论耗时分别是多少？为什么实测 blocking:offloaded ≈ 2:1？
28. `ChannelGroup` 忘了 `add` 时，`/netty/state` 的 `connections` 为什么还是对的？这个缺陷为什么"接口全 200"却依然严重？
29. 管线里 `IdleStateHandler` 为什么放在 `LineBasedFrameDecoder` 前面？换过来会怎样？
30. `LineBasedFrameDecoder` 和 `StringDecoder` 分别在解决什么问题？（提示：一个是帧边界，一个是字符边界）
31. ByteBuf 的 `readByte()` 之后为什么 `capacity` 不变、`readableBytes` 减 1？`slice()` 为什么不复制内存？
32. 为什么 `System.getProperty("server.port")` 拿不到 yml 里的端口？这类"悄悄退回默认值"的写法还有什么别的例子？

### 15.3 参考答案位置

| 题号 | 看哪一节 |
| --- | --- |
| 1–4 | 第 2 章 |
| 5–9 | 4.2 / 4.3 / 4.6 / 11.1 |
| 10–14 | 6.3 / 6.4 / 7.2 / 7.5 |
| 15–20 | 8.5 / 8.6 / 8.5D |
| 21–26 | 9.2 / 9.4 / 9.5 / 9.6 / 9.7 |
| 27–32 | 10.5 / 10.7 / 10.4 / 10.4 / 10.6 / 10.7 |

---

## 第 16 章 术语表

| 术语 | 在本项目里的含义 |
| --- | --- |
| **一轻通** | 用友协同 OA（YonBIP USpace）。本项目向它推送待办/通知/预警，并接收它的已读回调 |
| **srcMsgId** | 一轻通的**幂等键**。同一次业务动作只处理一次；push/done/revoke 必须是不同值 |
| **businessKey** | 一轻通的**业务关联键**，同一条待办的三次动作必须相同 |
| **esnData** | 一轻通报文里的扩展数据字段，**必须是对象** |
| **cleanUrl** | 把 OA 报文里 HTML 转义的 `&amp;` 还原成 `&` |
| **BPS** | 流程引擎（Business Process Service）。`PROC_COMPLETED=7`、`PROC_TERMINATED=8` |
| **待阅 / notify** | 通知类消息，有 `esnData` |
| **预警 / alarm** | 提醒类消息，无 `esnData`；已读默认不回写（`ALARM_READ_CONFIRM=false`） |
| **EOS** | 老平台（Primeton EOS）。`docs/legacy-eos/` 里有它的原始实现 |
| **dict()** | `YqtProperties` 里的字典读取方法，保留了 EOS 的三个怪癖 |
| **达梦 / DM8** | 国产数据库，原 `dm-schema.sql` 用的是它的语法 |
| **ORGSEQ** | 机构层级路径，格式 `.ORGID.` 或 `.父ORGID.自己ORGID.`，用于平台侧建树 |
| **PORGCODE / PARENTMGMTORG** | 报文里的"上级单位编码"；落库后回填成 `PARENTORGID`（数字 ID） |
| **任职 / renzhi / tenure** | 员工在某单位某部门的任职记录，`employmentType`：1 主任职、2 兼职、3 挂职、4 委派、5 借调 |
| **ORG_EMPORG** | 员工-机构关系表，`ISMAIN='y'` 表示主机构。不写这张表 → "列表有人、树里没人" |
| **号段表** | `INTEGRATED_SEQ`，用 `LAST_INSERT_ID(expr)` 实现分布式安全自增 |
| **两级缓存** | L1 = Caffeine（进程内），L2 = Redis（跨进程），失效靠 Pub/Sub 广播 |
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
| **ChannelGroup** | 一组 Channel 的集合，`writeAndFlush` 即广播；Channel 关闭时自动移除（**但要先 `add`**，见 10.7 缺陷 1） |
| **ByteBuf 双指针** | `readIndex` / `writeIndex`：读不是删除，只是移动读指针；容量与内存都不变 |
| **refCnt / retain / release** | ByteBuf 的引用计数；`slice`/`duplicate`/`retainedSlice` 是零拷贝视图；**谁 retain 谁 release**，归 0 才真正释放 |
| **粘包 / 半包** | TCP 是字节流，没有消息边界。粘包=两条消息一次读到，半包=一条消息分两次读到；靠**帧解码器**（这里是 `LineBasedFrameDecoder`）解决 |
| **`bind().sync()`** | `bind()` 是异步的，不 `sync()` 就会出现"日志说启动成功、其实还没 listen" |
| **`ApplicationReadyEvent`** | Spring 容器完全就绪（含 Nacos 注册）之后的事件；本项目用它来起两条 TCP 服务（见 10.3） |

---

## 附录 A：一次完整的"从零启动"时间线

给第一次接手的人。

```text
1. 起中间件
   net start MySQL8
   D:\env\redis\redis-server.exe
   set JAVA_HOME=D:\Jdk\jdk1.8 && D:\env\nacos\bin\startup.cmd -m standalone
   （可选）D:\env\ollama\ollama.exe serve

2. 等中间件就绪（约 30 秒）
   curl http://127.0.0.1:8848/nacos/v1/console/health/readiness   # 200 OK
   redis-cli ping                                                 # PONG

3. 构建（首次约 2–5 分钟，要拉依赖）
   mvn -B -f D:\code\init-code\pom.xml clean package

4. 启动 6 个服务（run.bat 内部已含等待 45 秒）
   run.bat
   → 自动打开 http://localhost:8088/rbac

5. 验收（按第 13 章顺序）
   日志 ERROR=0 → Nacos count=6 → 9 个地址 200 → 9098/9099 两条 TCP 通 → scenario/full 10 步 → 查库 7 项 → 缓存三层证据

6. 停服务
   stop.bat
```

## 附录 B：这份文档与其它文档的分工

| 文档 | 回答什么问题 | 什么时候看 |
| --- | --- | --- |
| `docs/LEARNING.md`（本文） | **为什么是这样**：设计决策、坑的成因、学习路径 | 接手初期、复盘、面试准备 |
| [`README.md`](../README.md) | **怎么做**：装什么、怎么起、怎么调、表结构、接口清单 | 每天都要看 |
| `docs/legacy-monolith/` | **原来是什么样** | 想知道"改之前"长什么样时 |
| `docs/legacy-eos/masterdata/` | **更早是什么样**（EOS 平台） | 想追字段名的历史来源时 |
| `pom.xml` 注释 | **模块清单与端口** | 加模块时 |

---

> **最后一条建议**：这套项目里真正值钱的东西不是"用了 Spring Cloud"，
> 而是**每一条业务契约都被完整保留、每一个坑都留下了可复现的证据和可证伪的验证方法**。
> 读的时候多问一句"这条规则不遵守会怎样"，比记住代码结构有用得多。
