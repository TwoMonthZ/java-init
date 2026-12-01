# Microservice Lab

一个**给自己学技术用的微服务工程**。三层结构，13 个可运行单元，每个知识点一个独立服务，
起来就能跑、跑起来就能看到数字。

> 本文是**操作手册**：装什么、怎么起、每个模块演示什么、接口长什么样。
> 想理解**为什么这么设计 / 每个坑的成因 / 按学习优先级读代码的路线**，
> 看 [`docs/LEARNING.md`](docs/LEARNING.md)（贯穿式学习手册，16 章 + 2 附录）。

---

## 一、这套工程在解决什么问题

原先是按业务堆在一起的项目，越堆越乱。现在按**职责**切成三层：

```
┌──────────────────────────────────────────────────────────────────────────┐
│  platform/   基础设施层：别人依赖它，它不依赖业务                          │
│    platform-common   ┌─ 共享库（jar，不单独启动）：两级缓存、ApiResult       │
│    platform-gateway  └─ 唯一入口 :8088：18 条路由 + 10 个静态页面           │
├──────────────────────────────────────────────────────────────────────────┤
│  app/        业务层：模拟真实业务系统的两个集成方向                        │
│    app-yqt        :8081   一轻通 OA 推送（token、幂等键、BPS 回调）        │
│    app-masterdata :8082   主数据平台接收（单位/员工/任职落库）              │
├──────────────────────────────────────────────────────────────────────────┤
│  lab/        学习层：每个模块对应一类知识点，可以单独起、单独玩             │
│    lab-redis       :8184  Redis 深水区（key 设计 / Lua / pipeline / 延迟队列）│
│    lab-mq          :8185  消息队列（Stream / 消费组 / 积压 / 重试 / 死信）   │
│    lab-distributed :8186  分布式基本功（幂等 / 租约 / 最终一致 / 重试 / ID）  │
│    lab-web         :8187  HTTP 与 SSE（流式 / 背压 / 超时链 / 线程池）       │
│    lab-spring      :8188  Spring 深水区（生命周期 / DI / 自动装配 / AOP）     │
│    lab-ops         :8189  运维与可观测（指标 / 链路 / 健康 / 日志 / 部署）     │
│    lab-auth        :8181  RBAC 登录服务（用户 / 单位 / 角色 / 权限）         │
│    lab-ai          :8182  langchain4j 智能助手（工具调用 / 会话记忆）        │
│    lab-netty       :8183  Netty（:9199 blocking / :9198 offloaded 裸 TCP）  │
└──────────────────────────────────────────────────────────────────────────┘
```

**端口怎么记**：`808x` 是平台与业务（8081 yqt / 8082 masterdata / 8088 gateway），
`818x` 是学习台（8181 auth / 8182 ai / 8183 netty / 8184 redis / 8185 mq /
8186 distributed / 8187 web / 8188 spring / 8189 ops），`919x` 是 Netty 的裸 TCP。

**为什么 13 个服务不能一起起**：这台机器 15.9 GB 内存，每个 Spring Boot 服务常驻
150–300 MB。全起会直接换页到卡死。所以 `run.bat` **按组启动**，每组最多 4 个服务，
每个进程都带 `-Xmx256m`。

---

## 二、启动中间件

只有三个中间件，外加一个可选的模型服务。

### MySQL 8.0

已经装好的实例：`D:\env\mysql8`，服务名 `MySQL8`，端口 3306。

```sql
-- 账号（三个库都是这个账号）
CREATE USER IF NOT EXISTS 'integrated'@'%' IDENTIFIED BY 'Integrated@2026';
CREATE DATABASE IF NOT EXISTS integrated_cloud      DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
CREATE DATABASE IF NOT EXISTS integrated_yqt        DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
CREATE DATABASE IF NOT EXISTS integrated_masterdata DEFAULT CHARACTER SET utf8mb4 COLLATE utf8mb4_general_ci;
GRANT ALL PRIVILEGES ON integrated_cloud.*      TO 'integrated'@'%';
GRANT ALL PRIVILEGES ON integrated_yqt.*        TO 'integrated'@'%';
GRANT ALL PRIVILEGES ON integrated_masterdata.* TO 'integrated'@'%';
FLUSH PRIVILEGES;
```

- `integrated_yqt` → app-yqt（3 张表）
- `integrated_masterdata` → app-masterdata（4 张表 + 1 张号段表）
- `integrated_cloud` → lab-auth（6 张表）

**建库之后不用手工建表**：三个服务都配了 `spring.sql.init.mode: always` +
`schema-locations: classpath:db/schema-mysql.sql`，启动时自动建表并灌种子数据，
脚本是幂等的（`CREATE TABLE IF NOT EXISTS` + `ON DUPLICATE KEY UPDATE`）。

超级管理员（只在需要重置时用）：`root` / `Root@2026`，host 限定 `localhost`。

启动：`net start MySQL8`（需要管理员权限的 cmd）。

**两个坑**：①客户端连的时候必须写 `-h "127.0.0.1"`，写成 `-h127.0.0.1`
会被当主机名解析成 `127` 报 `ERROR 2005`；②不要在 my.ini 里配 `skip-name-resolve`，
否则 `root` 从 `127.0.0.1` 连会报 `ERROR 1130`。

### Redis

`D:\env\redis`，无密码，端口 6379，Redis 5.0.14。

```
D:\env\redis\redis-server.exe
D:\env\redis\redis-cli.exe ping      -- 应回 PONG
```

**它在本工程里的四个角色**：①两级缓存的 L2；②lab-redis / lab-mq 的实验对象；
③登录会话存储（`integrated:auth:token:*`）；④AI 会话记忆（`integrated:ai:memory:*`）。

### Nacos 2.3.2

`D:\env\nacos`，standalone 模式，9848 是 gRPC 端口（少它客户端会一直
`Client not connected, current status:STARTING`）。

```
set JAVA_HOME=D:\Jdk\jdk1.8
D:\env\nacos\bin\startup.cmd -m standalone
```

就绪判据：`GET http://127.0.0.1:8848/nacos/v1/console/health/readiness` → 200。

> **Nacos 没起 = 所有服务一个都起不来。** 每个服务都带 `@EnableDiscoveryClient`，
> 注册是强制的（`failFast=true`），连不上就抛
> `NacosException: Client not connected, current status:STARTING` 然后退出。
> 而且它**在 Tomcat 已经监听端口之后才炸**，日志里能看到 `Tomcat started on port(s)`
> 紧接 `Application run failed`，很容易误判成"起来了又被杀"。

不想起 Nacos 时怎么办：给任意服务的启动命令加
`--spring.cloud.nacos.discovery.enabled=false`，服务照样能跑（只是不注册，
网关也就找不到它，直连端口调试没问题）。

### Ollama（可选）

只有 `lab-ai` 在 `provider=local` 时需要。`D:\env\ollama\ollama.exe serve`，端口 11434。

```
D:\env\ollama\ollama.exe pull qwen2.5:1.5b     -- 986 MB
```

默认 `provider=mock`（假模型，完全离线，不需要 Ollama）。真实模型的坑见第六章。

### 一键起中间件

```
start-middleware.bat                 MySQL + Redis + Nacos
start-middleware.bat with-ollama    再加 Ollama
start-middleware.bat silent         不暂停（给脚本调用）
```

脚本会逐个 `:portcheck` / `:waitport`，最后打印端口状态表。Nacos 段用 `start /D`
指定工作目录，因为内嵌 Derby 会把 `derby.log` 和 `work\` 写到当前目录——不这么做
会污染项目根。

> `start-middleware.bat` / `run.bat` / `stop.bat` 三个脚本都是**纯 ASCII + CRLF**。
> 这是踩出来的规矩：`chcp 65001` 配 UTF-8 中文会让 cmd 在切码页后**字节偏移错乱**，
> 导致 `cd /d %~dp0` 和整个 for 循环失效。

---

## 三、构建与启动

### 构建

```powershell
$env:JAVA_HOME='D:\Jdk\jdk1.8'
& 'D:\env\apache-maven-3.6.3\bin\mvn.cmd' -B -o clean package
```

**必须带 `-o`（离线）**：这台机器到 Maven 中央仓库不通，全靠本地仓库 + 阿里云镜像。
少 `-o` 会卡在下载然后失败。

单模块构建要带 `-am`（同时构建它依赖的模块），并且路径带斜杠：

```powershell
& 'D:\env\apache-maven-3.6.3\bin\mvn.cmd' -B -o -pl lab/lab-redis -am -DskipTests package
```

不带 `-am` 会报 `Could not find artifact com.example.cloud:platform-common:jar:2.0.0`。

**子模块在 `platform/` `app/` `lab/` 子目录下，每个子 pom 都要有
`<relativePath>../../pom.xml</relativePath>`**，否则 Maven 默认找 `../pom.xml`
会报 `Non-resolvable parent POM ... 'parent.relativePath' points at wrong local POM`。

跑测试：`mvn -B -o test` → 8 个测试类 41 个用例。

### 启动（按组）

```
run.bat app       gateway + app-yqt + app-masterdata      业务演示，三窗口
run.bat auth      gateway + lab-auth                      RBAC 权限台
run.bat netty     gateway + lab-netty                     Netty 控制台 + 裸 TCP
run.bat ai        gateway + app-masterdata + lab-ai       AI 助手（需要 masterdata 提供数据）
run.bat data      gateway + lab-redis + lab-mq + lab-distributed   Redis 三件套
run.bat http      gateway + lab-web + lab-spring + lab-ops          HTTP/Spring/运维
run.bat lab       gateway + 6 个学习台                    7 个服务，偏重
run.bat all       全部 13 个服务                          太重，不推荐
run.bat           不带参数 = app
```

网关总是第一个起（它是入口，页面和接口都走它）。脚本会**跳过端口已在监听的服务**，
所以重复执行不会起出两套 JVM。

启动完自动打开 `http://localhost:8088/`（学习工程总入口，带模块状态探测）。

停止：`stop.bat`（按端口 kill，IDEA 里起的残留进程也会被清掉）。

### 在 IDEA 里启动（红色感叹号的真正原因）

打开工程后 Run 配置里能看到已有的几个 Spring Boot 配置。**点 Run 报红色感叹号，
99% 不是编译错误，是 Nacos 没起。**

`idea.log` 里的证据长这样：

```
WARN - JavaConsoleWithProfilerWidget - Cannot attach to process ... the application finished fast
```

"finished fast" = 进程启动后立刻退出。配合服务日志里的：

```
com.alibaba.nacos.api.exception.NacosException: Client not connected, current status:STARTING
ERROR [main] o.s.boot.SpringApplication - Application run failed
    at NacosServiceRegistry.register(NacosServiceRegistry.java:83)
    at NacosAutoServiceRegistration.start → WebServerStartStopLifecycle.start
```

**正确顺序**：`start-middleware.bat` → 等 readiness 200 → 再点 Run。
顺序上先起被依赖的（masterdata 在 yqt、ai 之前），最后起网关。

**兜底**：在 Run Configuration 的 Program arguments 里加
`--spring.cloud.nacos.discovery.enabled=false`，不需要 Nacos 也能调试单服务。

**残留模块清理**：IDEA 的外部构建模型里可能还留着已删除的旧模块，
表现为一个永远编译不过的空模块。`File → Invalidate Caches… → Invalidate and Restart`。

### 验证地址

| 地址 | 期望 |
|---|---|
| `http://localhost:8088/` | 302 → `/home.html`，学习工程导航首页 |
| `http://localhost:8088/demo` | 302 → `/index.html`，一轻通演示台 |
| `http://localhost:8088/rbac` | 302 → `/rbac.html`，权限管理台 |
| `http://localhost:8088/netty` | 302 → `/netty.html`，Netty 控制台 |
| `http://localhost:8088/redis` | 302 → `/redis.html`，Redis 实验台 |
| `http://localhost:8088/auth/state` | `userCount=6 / orgCount=6 / roleCount=4 / permCount=21`，免登录 |
| `http://localhost:8848/nacos` | 已注册的服务列表 |

10 个静态页面全部由网关提供（`platform-gateway/src/main/resources/static/`），
**零外链、零 CDN、完全离线可用**。页面在网关而不在各自的 lab 服务里，是为了
做到"服务没起来页面也能打开"（页面自己去探测接口，探测不到就显示灰点）。

### 账号

| 账号 | 密码 | 角色 | 数据范围 |
|---|---|---|---|
| admin | `Admin@2026` | 超级管理员 | 全部数据 |
| hequn | `Invest@2026` | 单位管理员 | 投资管理部及下级 |
| zhangsan | `Tech@2026` | 单位管理员 | 数字科技公司及下级 |
| wangwu | `Audit@2026` | 审计员 | 全部数据，只读 |
| zhaoliu / lisi | `Finance@2026` | 普通用户 | 仅本人 |

---

## 四、platform 层

### platform-common（共享库，不单独启动）

两个东西：`ApiResult<T>` 统一响应信封，以及**两级缓存**三件套
（`CacheProperties` / `TwoLevelCacheManager` / `CacheAutoConfiguration`）。

两级缓存的路由：**L1 Caffeine（堆内）→ L2 Redis（JSON）→ loader 回源**。
`evict` 走 Redis pub/sub 广播 `integrated:cache:evict`，各实例只清自己的 L1。

**三条铁律**（违反任何一条都会在生产上变成事故）：

1. **loader 返回 null 一律不写缓存。** 现场真实事故：DNS 抖动导致一次查询失败，
   把"查不到"缓存了 12 小时，用户投诉"数据凭空消失"。
2. **写路径直读库，不读缓存。** 缓存是读优化，不能拿来做写前的存在性判断。
3. **整批失效一次，不要逐条失效。** 逐条会让 Redis 命令数和广播量随批量线性增长。

可证伪的验证方法：`GET /demo/api/cache` 看 `l1Hits` / `l2Hits` / `loads` 三个计数。
L1 命中时 `loads` 不涨；重启服务后第一次请求 `l2Hits` 涨而 `loads=0`（证明数据来自 Redis）。

`META-INF/spring.factories` 里声明了 `CacheAutoConfiguration`——Spring Boot 2.7
不会自动扫描其它 jar 里的 `@Configuration`，没有这个文件别的模块拿不到这两个 bean。

### platform-gateway（唯一入口，:8088）

18 条路由，全部 `lb://`（服务名从 Nacos 解析）。**路由只做前缀透传，不做 StripPrefix**，
因为下游控制器的 `@RequestMapping` 前缀和路由 Path 谓词是逐字对齐的——这样同一个
控制器既能被网关转发，也能被运维直连端口调试。

| 路由 id | Path | 目标 |
|---|---|---|
| yqt-demo-api / yqt-callback / yqt-mock / yqt-portal | `/demo/api/**` `/yqt/**` `/mock/**` `/portal/**` | app-yqt |
| masterdata-receive / masterdata-debug | `/rest/services/masterdata/**` `/api/masterdata/**` | app-masterdata |
| auth-service | `/auth/**` | lab-auth |
| ai-service | `/ai/**` | lab-ai（`response-timeout: 180000`）|
| netty-service | `/netty/**` | lab-netty（`60000`）|
| redis / mq / dist | `/redis/**` `/mq/**` `/dist/**` | lab-redis / lab-mq / lab-distributed |
| web | `/web/**` | lab-web（`response-timeout: 300000`，SSE 长连接）|
| spring / ops | `/spring/**` `/ops/**` | lab-spring / lab-ops |

全局 `httpclient.response-timeout: 300s`（原来是 30s，会把 SSE 掐断）。单条路由的
超时**只能写在 `metadata` 里**（`connect-timeout` / `response-timeout`，单位**毫秒**），
想用命令行参数覆盖会启动失败——报 `Failed to bind properties under 'spring.cloud.gateway.routes'`。

**网关绝不依赖 platform-common**：网关是 WebFlux，common 带着
`spring-boot-starter-web`（Servlet），两者同时存在会把整个容器顶掉。

**启动预热**：`config/LoadBalancerWarmup.java` 是 `SmartLifecycle`，
`getPhase() = Integer.MAX_VALUE - 2`（早于 `WebServerStartStopLifecycle` 的 MAX_VALUE-1），
启动时对每条 `lb://` 路由调 `factory.getInstances(...)` 强制建出负载均衡子上下文。
不加这个，网关重启后的第一批请求会偶发 500（见第十章）。

`HomeController` 把短路径映射到静态页：`/`→home.html、`/demo`→index.html、
`/rbac`→rbac.html、`/netty`→netty.html、`/redis`→redis.html，其余
`/{page:[a-z]+}` 走白名单。**做成白名单而不是"任意名 + .html"拼接**，
后者等于把静态目录变成开放的文件代理；只匹配单段小写路径，所以 `/redis/state`
这类接口请求不会被页面映射抢走。

---

## 五、app 层（业务）

### app-yqt（一轻通 OA 推送，:8081）

向外推送待办、通知、预警三类消息。核心难点是**三动作幂等键**：

| 动作 | srcMsgId | businessKey |
|---|---|---|
| 推送 | `YQT:TODO:{workId}:{taskId}:PUSH` | `{workId}_{taskId}` |
| 完成 | `YQT:TODO:{workId}:{taskId}:DONE` | 同上 |
| 撤销 | `YQT:TODO:{workId}:{taskId}:REVOKE` | 同上 |

**三个动作的 srcMsgId 必须不同**（同一条待办的生命周期是三条独立消息），
**businessKey 必须相同**（对方靠它把三条消息串到同一个业务对象上）。搞反了就是
"撤销不生效"或者"同一条待办出现三份"。

其它关键点：
- **账号映射三级降级**：empcode → empname → email。本地 USERID 是登录名（hequn），
  一轻通 staff/list 的 code 是工号（106696），两边对不上，**唯一能对上的是姓名**。
- **token 跨实例共享**：Redis `integrated:yqt:token` 存 `"token|过期毫秒"`，
  换 token 时用 `SET NX` 抢锁（`integrated:yqt:token:lock`，TTL 10s，等待 3000ms），
  4 个实例同时启动只调一次鉴权接口。
- **回调防回环**：`ThreadLocal<Boolean> suppressed`，标记的是当前线程不是全局开关，
  避免误伤其它线程的正常推送。
- **失败绝不缓存**：账号映射查不到时 loader 返回 null，两级缓存都不写。

三个落库表：`yqt_employee_dir`（员工目录，5 条种子）、`yqt_notification`
（待阅状态，`AUTO_INCREMENT=1025` 对齐原来的 `AtomicLong(1024)`）、
`yqt_process_state`（流程状态）。演示台：`http://localhost:8088/demo`。

### app-masterdata（主数据平台接收，:8082）

接收对方推送的单位、员工、任职三类数据。四条对外规则（**报文格式必须原样保留**）：

1. 返回 `{"code":200,"msg":"接收成功","data":[{code,isSuccess,errorMsg}]}` 逐条反馈
2. `esnData` 必须是对象不是字符串
3. URL 里的 `&amp;` 要还原成 `&`
4. 单位解析不到时**不清空**已有 unitCode/unitName（COALESCE，不是覆盖）

落库设计上有个值得看的点：**达梦的 `CREATE SEQUENCE` 在 MySQL 没有对应物**。
这里用号段表 `INTEGRATED_SEQ` 模拟：

```sql
UPDATE INTEGRATED_SEQ SET SEQ_VAL = LAST_INSERT_ID(SEQ_VAL + 1) WHERE SEQ_NAME = ?
SELECT LAST_INSERT_ID()
```

自增和取值在**同一条语句**里完成，`LAST_INSERT_ID()` 是连接级的，所以不会串号。
**不能写成 `SELECT SEQ_VAL` + `UPDATE`**——那是读-改-写三步，并发下必重复。

四张业务表：`ORG_ORGANIZATION`（单位，含 `ORGSEQ` 层级路径 `.100001.100002.`）、
`ORG_EMPLOYEE`、`ORG_EMP_TENURE`、`ORG_EMPORG`。调试接口：`GET /api/masterdata/orgs`。

---

## 六、lab 层（学习台）

**每个模块的结构都一样**：`service/` 下每个实验一个类，`web/` 一个控制器，
网关里一张页面。每个实验都返回**两组对照数据**（错误做法 vs 正确做法），
页面把差异画成数字。

### lab-redis（Redis 深水区，:8184）

| 实验 | 演示什么 | 关键结论 |
|---|---|---|
| **key 设计** | 三种 key 写法对比 + `SCAN` 游标遍历 | 时间戳拼进 key 会无限膨胀；`{}` 是 hash tag，只有花括号里的内容参与 CRC16，同用户必须同 slot |
| **Lua 原子性** | 非原子版（GET→判断→DECR 三次往返）vs Lua 版 | 实测 stock=100 并发 8：**非原子版卖出 103 剩 -3（超卖），Lua 版卖出 100 剩 0** |
| **pipeline** | 逐条 / pipeline 分批 / `multiGet` | 500 条：113ms → 48ms → 6ms。**pipeline 抛异常≠没执行**，前面成功的命令不会回滚 |
| **延迟队列** | ZSET + 定时扫描 | **`ZREM` 返回 1 才算抢占成功**，多个消费者同时 range 只有一个拿到。别用 `SET EX` + 过期通知，那个不准时且通知不持久化 |

接口：`GET /redis/state`、`/redis/lab/key-design`、`POST /redis/lab/lua/compare`、
`/redis/lab/pipeline`、`/redis/lab/delay/{submit,poll,state,burst}`、`POST /redis/admin/reset`。
页面：`http://localhost:8088/redis`。

**这里踩过一个真坑**：`error-isolation` 一开始直接返回 500，因为 Spring Data Redis 的
`executePipelined` 在任一命令失败时抛 `RedisPipelineException`，但服务端**已经执行的
前面命令不会回滚**。现在接口 catch 住异常再回查 `hasKey` 证明前后两条 SET 都成功了
——"抛异常≠没执行，安心重试会重复写"。

### lab-mq（消息队列，:8185）

用 Redis Stream 当 MQ（本机没装 RabbitMQ/Kafka，而 Stream 的语义足够讲清核心问题）。

| 实验 | 演示什么 | 关键结论 |
|---|---|---|
| **Stream 基础** | `XADD` / `XLEN` / `XRANGE` | 消息 ID 是 `毫秒-序号`，单调递增 |
| **消费组** | `XGROUP` / `XREADGROUP` / `XACK` / `XPENDING` | `>` 是"从没投递过的"、`0` 是"我的未确认的"，搞混就是重复消费或丢消息 |
| **积压** | `XREAD BLOCK` + 慢消费者 | **`BLOCK` 不能放 Tomcat 线程**，会占死线程池 |
| **重试与死信** | `XPENDING` + `XCLAIM` | **死信不是 Redis 内置的**，得自己搬到另一个 stream |
| **幂等消费** | `SETNX` 去重 | MQ 是"至少一次"投递，消费者必须自己保证幂等 |
| **延迟队列** | ZSET + `ZREM` 抢占 | 同 lab-redis，但从"消息"视角讲 |

15 个接口挂 `/mq`，`GET /mq/state` **即使 Redis 不可用也返回 200**（错误放
`data.redisError`），这样页面能区分"服务在线但 Redis 不通"和"服务根本没起来"。

Redis 5.0.14 没有 `XADD ... NOMKSTREAM`(6.2+)、`XINFO STREAM FULL`(6.0+)、
`XAUTOCLAIM`(6.2+)，代码里都换成了等价写法并在注释里标注了版本差异。

### lab-distributed（分布式基本功，:8186）

| 实验 | 演示什么 | 关键结论 |
|---|---|---|
| **幂等** | 无幂等 / `SETNX` / 状态机+结果缓存 | 三对照，看同一个请求重复发 5 次时账上的钱 |
| **租约与归属** | `SET lease:{res} {owner}:{fencing} NX PX ttl` + Lua 续租 | **fencing token** 让旧持有者的写入被拒绝——租约过期不代表旧的停了 |
| **最终一致** | Saga 式补偿 | 中间步骤失败要反向补偿，不是回滚（跨库没有回滚） |
| **超时与重试** | 不重试 / 固定间隔 / **指数退避+抖动** | 固定间隔在服务恢复瞬间会打出一波雪崩；抖动是必需的 |
| **熔断** | CLOSED → OPEN → HALF_OPEN | 失败率超阈值直接不再请求，给下游恢复时间 |
| **服务发现** | `DiscoveryClient` + `LoadBalancerClient` | 心跳 15s、不健康 30s、摘除约 60s；客户端有本地缓存 |
| **分布式 ID** | UUID / Redis `INCR` / 雪花 | 雪花必须做**时钟回拨检测**，否则会出重复 ID |

接口挂 `/dist`，`/dist/lab/discovery/services` 能看到 Nacos 里真实注册了哪些服务。

### lab-web（HTTP 与 SSE，:8187）

| 实验 | 演示什么 | 关键结论 |
|---|---|---|
| **同步 vs 长轮询 vs SSE** | 三种方式对比首字节时间 | SSE 是"服务端一次响应、多条消息"，`Content-Type: text/event-stream` |
| **背压** | 慢消费者 + 写阻塞 | SSE **没有原生背压**，发送队列必须有界，满了只能丢最旧 |
| **超时链路** | connectTimeout / readTimeout / asyncTimeout | 三者谁先触发？**超时必须层层递减**，内层要比外层短 |
| **Keep-Alive** | 数 `getRemotePort()` 去重 | 连接复用省的是握手时间，但会让"按连接数限流"失效 |
| **线程池** | 4 线程 / 32 线程 / 有界队列+CallerRuns | `CompletableFuture` 不传 Executor 会用 commonPool，容易被别的任务拖慢 |
| **HTTP 细节** | charset / `X-Forwarded-For` | charset 决定 body 怎么解码；`X-Forwarded-For` 可以伪造，**不能用来做安全判断** |

SSE 的三个坑：`produces = text/event-stream`、响应头 `Cache-Control: no-cache`、
反向代理要 `X-Accel-Buffering: no`（否则 nginx 会缓冲住不往下发）。
接口挂 `/web`：`/web/state`、`/web/lab/{sync,poll,compare}`、`/web/lab/sse/{taskId}`（SSE）、
`/web/lab/backpressure/start`（SSE）、`/web/lab/{timeout,slow,keepalive,concurrency,http-details,form-charset}`。
页面 `http://localhost:8088/web`，用原生 `new EventSource(...)`。

### lab-spring（Spring 深水区，:8188）

| 实验 | 演示什么 | 关键结论 |
|---|---|---|
| **生命周期时序** | 用 `BeanPostProcessor` 记录 before/after，夹住初始化回调 | `BeanNameAware`→`BeanFactoryAware`→`ApplicationContextAware`→`@PostConstruct`→`afterPropertiesSet`→`initMethod`→`SmartInitializingSingleton`→`ContextRefreshedEvent`→`ApplicationRunner` |
| **DI 多 Bean** | 字段名兜底 / `@Qualifier` / `List<T>` / **`Map<String,T>`** / `ObjectProvider` | `Map<String,T>` 是策略模式的标准实现方式，注入即得"策略注册表" |
| **自动装配** | 自己写 `META-INF/spring.factories` 注册 `MaybeAutoConfiguration` | `@ConditionalOnMissingBean` 是灵魂——它让用户可以覆盖你的默认实现 |
| **设计模式实景** | 在本工程里找：策略 / 模板方法 / 装饰器 / 责任链 / 工厂 / 建造者 | 策略=`TwoLevelCacheManager` 的 Supplier loader、模板方法=`CommandHandler` 继承 `SimpleChannelInboundHandler`、装饰器=`ToolCallNudgeModel` 包 `ToolCallTextRecoveryModel`、责任链=`ChannelPipeline`、工厂=`AiConfig.buildDelegate`、建造者=`ServerBootstrap` 链式 |
| **AOP 与代理** | CGLIB vs JDK 动态代理 | `private` 方法不能代理；**自调用绕过代理**（现场演示 `@Transactional` 因此失效） |
| **`@Transactional` 六种失效** | 自调用 / private / 异常被吞 / checked 异常默认不回滚 / 加在接口上 / 跨线程 | 每种都是真实会遇到的 |

接口挂 `/spring`：`/spring/state`、`/spring/lab/{lifecycle,di,autoconfig,patterns,tx}`、`POST /spring/lab/aop`、`POST /spring/admin/reset`。
页面 `http://localhost:8088/spring`。**事务实验是纯内存模拟**（不连数据库），六种失效用
「手动 begin/commit/rollback + ThreadLocal 挂起账本」等价演示，每张卡的 `rolled` 都是运行期真算的。

### lab-ops（运维与可观测，:8189）

**本机没有 actuator / Prometheus / SkyWalking**，所以这一层全部手写——反而更容易看清原理。

| 实验 | 演示什么 | 关键结论 |
|---|---|---|
| **指标** | 手写 Counter / Gauge / Timer（分位数）/ Histogram（固定桶） | `/ops/metrics/prometheus` 输出的是 **Prometheus exposition 文本格式**，看过一次就明白那个格式多简单 |
| **链路追踪** | `ThreadLocal<Trace>` + `TraceFilter` 读写 `X-Trace-Id` | **ThreadLocal 不会自动跨线程**，`Tracer.wrap(Runnable)` 手动传递；`finally` 必须 `remove()`，否则 Tomcat 线程复用会串号 |
| **结构化日志** | 单行 JSON + MDC | MDC 也是 ThreadLocal，一样有跨线程和泄漏问题 |
| **健康检查** | Redis / Nacos / Disk 三个 Indicator | **liveness 和 readiness 必须分开**：依赖挂了 readiness 报 DOWN，但 liveness 必须保持 UP，否则 K8s 会不停重启你 |
| **JVM 自查** | `ThreadMXBean.findDeadlockedThreads()`、线程 dump、堆内存 | 不用连 arthas 也能看 |
| **部署脚本** | `deploy/` 下 7 个文件 | **必须 `kill -15` 不能 `-9`**，否则 Nacos 里留下幽灵实例（要等 60 秒才摘除） |

接口挂 `/ops`：`/ops/state`、`/ops/metrics`、`/ops/metrics/prometheus`、
`/ops/trace/demo?depth=3`、`/ops/trace/async`、`/ops/health/{live,ready}`、
`/ops/runtime`、`/ops/runtime/{threads,thread-dump}`、`/ops/deploy/scripts/{name}`。
页面 `http://localhost:8088/ops`。

`deploy/` 目录（真实可用的文件，不是伪代码）：
`start-service.sh`、`stop-service.sh`、`healthcheck.sh`、`log-rotate.sh`、
`Dockerfile`、`docker-compose.yml`、`README.md`。

### lab-auth（RBAC 登录服务，:8181）

**不用 Spring Security**，只引 `spring-security-crypto` 拿 `BCryptPasswordEncoder`。
原因：`spring-boot-starter-security` 会自动装配整条 Servlet 过滤器链（默认表单登录 /
HTTP Basic / CSRF / requireAll），和自写的 `AuthInterceptor` 抢同一层职责，
还得再写 `SecurityFilterChain` 把它整条关掉，纯负收益。

**不用 JWT**，token 是 Redis 里的随机串（`integrated:auth:token:<32位hex>`）：

| | JWT | Redis 会话 |
|---|---|---|
| 登出能否立即生效 | 不能（要等过期） | 能，删 key 即可 |
| 改密码能否踢人 | 不能 | 能 |
| 密钥轮换 | 要 | 不用 |
| 每次请求查存储 | 不用 | 查一次（约 4ms） |

六张表：`auth_org` / `auth_user` / `auth_role` / `auth_perm` /
`auth_user_role` / `auth_role_perm`。

**种子策略分三种**（这是有意的）：
- 权限、角色、角色权限：`ON DUPLICATE KEY UPDATE`（配置即代码，改了种子就跟着走）
- **用户：`INSERT IGNORE`**（运维改过的密码、停用的账号绝不能被重启冲掉）
- 单位：upsert

**权限判定三层**：

1. **认证**：`AuthInterceptor.preHandle` 校验 token
2. **功能权限**：`@RequiresPerm({"user:add"})`，多个码之间是 **any-of**
3. **数据权限**：`DATA_SCOPE` 四档 —— `ALL` / `ORG_TREE` / `ORG` / `SELF`，
   多角色取**最宽**的一档，靠 `ORG_PATH` 前缀匹配摊平成 `orgScopeIds`

数据权限最后落到 SQL 层：`orgIds == null` 表示不限制，`orgIds.isEmpty()` 会拼
`AND 1 = 0`（**绝不能退化成看到全部，那是典型的数据越权**）。

**三个修过的真实缺陷**（第十章有详细记录）：改角色权限把在线用户踢下线（401）、
`permCount` 恒为 0、**登录失败计数被事务回滚导致账号锁定从来没生效**。

接口挂 `/auth`，17 个。页面 `http://localhost:8088/rbac`。

### lab-ai（langchain4j 智能助手，:8182）

**langchain4j 0.35.0**——最后一个支持 Java 8 的版本（0.36.0 起编译出的是 Java 17
字节码，class major version 61）。不引 `langchain4j-spring-boot-starter`（它面向
Boot 3 / jakarta），改为手工 `AiServices.builder(...)` 装配。

**四层装饰链**（从外到内）：

```
ToolCallNudgeModel              该查库却没调工具 → 强制重试一次 → 还不调就给兜底文案
  └─ ToolCallTextRecoveryModel  模型把工具调用写成了文本 → 还原成真的 ToolExecutionRequest
       └─ MockChatModel（mock）或 OpenAiChatModel（local / cloud）
```

**为什么 Nudge 在最外层**：Recovery 先救"调用了但写成文本"，Nudge 判断"有没有发起
工具调用"时看到的是修好之后的结果，不会把已还原的成功调用再重试一遍。

**四个必须踩过的坑**：

1. **工具消息必须一起持久化**。`RedisChatMemoryStore` 如果只存 user/ai 不存
   `ToolExecutionResultMessage` 和带 `toolExecutionRequests` 的 `AiMessage`，
   工具循环看不到结果 → `IllegalStateException: Something is wrong,
   exceeded 100 sequential tool executions`。
2. **只回工具调用时 `AiMessage.text()` 是 null**。读回时 `AiMessage.from(null, list)`
   抛 `IllegalArgumentException: text cannot be null or blank`，被 catch 吞成空历史
   → **每轮都静默丢上下文**。要写 `isBlank(text) ? AiMessage.from(list) : AiMessage.from(text, list)`。
3. **小模型会把工具调用写成文本**。1.5B 模型 `temperature=0.3` 时 5 次里 4 次直接
   把 `{"name":"findOrg",...}` 当普通文本吐出来，`messages=3`、工具根本没执行、
   HTTP 200 无异常。修法：`temperature=0` + 强化提示词 + `ToolCallTextRecoveryModel`。
4. **多轮会话里压根不调工具，直接编数据**。实测编出三名根本不存在的员工（库里只有一人）。
   系统提示词压不住。修法：`ToolCallNudgeModel` 强制重试一次，两次都不调就返回固定
   兜底文案（既不返回首次的可能编造，也不返回重试的"我需要先调用 findOrg"——那会泄漏内部机制）。

`provider` 三档：`mock`（假模型，离线，默认）/ `local`（Ollama，`qwen2.5:1.5b`）/
`cloud`（任何 OpenAI 兼容端点，配 `INTEGRATED_AI_CLOUD_API_KEY`）。

接口挂 `/ai`：`POST /ai/chat`、`POST /ai/tool`（直连工具，模型不可用时仍能验证链路）、
`GET /ai/session`、`POST /ai/session/clear`、`GET /ai/state`。

### lab-netty（Netty，:8183）

一个 HTTP 控制面 + **两条裸 TCP 服务**：`:9199`（blocking，业务跑在 EventLoop 上）
和 `:9198`（offloaded，业务跑在 4 线程池上）。**两条服务的代码差别只有一行**
（`businessExecutor == null` 与否）。

管线五个 handler：`IdleStateHandler` → `LineBasedFrameDecoder` → `StringDecoder`
→ `StringEncoder` → `CommandHandler`。协议是行文本：`PING` / `ECHO <文本>` / `TIME` /
`SLOW <毫秒>` / `WHO` / `BYE`。

**实测延迟对比**（`POST /netty/lab/latency`，命令 `SLOW 300`）：

| 并发 | blocking | offloaded | 加速比 |
|---|---|---|---|
| 8 | ~1300 ms | ~620 ms | **2.1×** |
| 16 | ~2420 ms | ~1220 ms | **2.0×** |

加速比是 **2× 不是 4×**，因为 blocking 的并行度上限是 EventLoop 线程数（2），
offloaded 是业务线程池（4），4 ÷ 2 = 2。想看 4× 就把 `worker-threads` 改成 1。

**四个修过的真实缺陷**：`ChannelGroup` 从没 `add` 过（广播永远发给 0 个连接）、
首条命令带 UTF-8 BOM 导致必然失败、`explain()` 用 `max` 当基准算出与实测差 4 倍的数字、
`System.getProperty("server.port")` 读不到 yml 里的端口。

`ByteBuf` 实验室真操作一个 buffer 走 7 步，逐步展示 `readIndex` / `writeIndex` /
`readableBytes` / `refCnt` 怎么变。接口挂 `/netty`，页面 `http://localhost:8088/netty`。

---

## 七、数据层与缓存全景

### 分库：一个服务一个库

| 服务 | 库 | 表 |
|---|---|---|
| app-yqt | `integrated_yqt` | `yqt_employee_dir`、`yqt_notification`、`yqt_process_state` |
| app-masterdata | `integrated_masterdata` | `ORG_ORGANIZATION`、`ORG_EMPLOYEE`、`ORG_EMP_TENURE`、`ORG_EMPORG`、`INTEGRATED_SEQ` |
| lab-auth | `integrated_cloud` | `auth_org`、`auth_user`、`auth_role`、`auth_perm`、`auth_user_role`、`auth_role_perm` |
| 其余 lab | 无 | 故意的：学习台不接数据库，免得"连不上库起不来"干扰实验 |

没有跨库 JOIN，也没有分布式事务——需要组合数据时在各服务内部拼。

### Redis 的 key 空间

| key | 类型 | 用途 |
|---|---|---|
| `integrated:cache:{name}:{key}` | String(JSON) | 两级缓存的 L2 |
| `integrated:cache:evict` | pub/sub 频道 | 跨实例失效广播 |
| `integrated:yqt:token` | String `"token\|过期毫秒"` | 一轻通 access_token 共享 |
| `integrated:yqt:token:lock` | String | 换 token 的 `SET NX` 锁 |
| `integrated:auth:token:{hex}` | String(JSON) | 登录会话（整个 SessionUser） |
| `integrated:auth:token:user:{userId}` | String | 反向索引：该用户最近一次登录的 token |
| `integrated:ai:memory:{sessionId}` | String(JSON) | AI 会话记忆 |
| `lab:*` / `integrated:mq:*` | 各种 | 学习台的实验数据，`POST /{lab}/admin/reset` 可清 |

### 依赖矩阵（实测，不是猜的）

| 服务 | Nacos | MySQL | Redis | 其它 |
|---|---|---|---|---|
| platform-gateway | **必需** | — | — | — |
| app-yqt | **必需** | **必需** | 软依赖 | — |
| app-masterdata | **必需** | **必需** | 软依赖 | — |
| lab-auth | **必需** | **必需** | 软依赖 | — |
| lab-redis | **必需** | — | **必需** | — |
| lab-mq | **必需** | — | **必需** | — |
| lab-distributed | **必需** | — | **必需** | — |
| lab-web | **必需** | — | — | — |
| lab-spring | **必需** | — | — | — |
| lab-ops | **必需** | — | 软依赖 | — |
| lab-ai | **必需** | — | 软依赖 | Ollama（仅 provider=local）|
| lab-netty | **必需** | — | — | — |

**"必需"和"软依赖"的区别是实测出来的**：

- **MySQL 必需**：三个带 datasource 的服务，把 url 指到不存在的库 → 2 秒退出，
  `SQLSyntaxErrorException: Access denied ... to database` → `HikariPool - Exception
  during pool initialization` → `Application run failed`。因为 `spring.sql.init.mode: always`
  在启动期就要建表。
- **Nacos 必需**：注册失败直接抛异常退出。想关掉加
  `--spring.cloud.nacos.discovery.enabled=false`。
- **Redis 软依赖**：Redis 挂了服务照常起，只是两级缓存的 L2 失效（日志
  `WARN ... 读 Redis 缓存失败，降级到本地/装载`）、登录会话退化为本机内存
  （`SessionService` 的 `localSessions` 兜底）。**这条是修 bug 修出来的**——
  原来 Redis 挂了 4 个服务一个都起不来（见第十章）。
- **Ollama 软依赖**：没起时 `lab-ai` 照样启动、`/ai/state` 200，只是发对话时返回
  `500 调用模型失败：ConnectException: Failed to connect to /127.0.0.1:11434`。

---

## 八、目录结构

```
microservice-lab/
├── pom.xml                         aggregate POM, 13 modules
├── README.md                       本文（操作手册）
├── run.bat                         按组启动服务
├── stop.bat                        按端口停服务
├── start-middleware.bat            MySQL + Redis + Nacos (+ Ollama)
├── deploy/                         真实可用的部署脚本 + Dockerfile + compose
├── tools/                          验收脚本（可直接跑，只依赖 Node 内置模块）
│   ├── accept-final.js             36 项：短路径 / 页面 / 12 个状态接口 / 裸 TCP
│   ├── accept-labs{,2,3}.js        24 + 42 + 23 项：每个 lab 的实验接口
│   └── verify-{doc2,readme}.js     两份文档的结构校验（不需要起服务）
├── docs/
│   ├── LEARNING.md                 贯穿式学习手册（23 章 + 2 附录）
│   ├── legacy-monolith/            改造前的单体源码归档
│   ├── legacy-eos/                 EOS 时代的原始实现归档
│   └── demo-*.png
├── platform/
│   ├── platform-common/            共享库（jar，不启动）
│   │   └── src/main/java/com/example/cloud/platform/common/
│   │       ├── api/ApiResult.java
│   │       └── cache/{CacheAutoConfiguration,CacheProperties,TwoLevelCacheManager}.java
│   └── platform-gateway/           入口 :8088
│       ├── src/main/java/com/example/cloud/platform/gateway/
│       │   ├── GatewayApplication.java
│       │   ├── HomeController.java              短路径 → 静态页
│       │   └── config/LoadBalancerWarmup.java   启动预热 lb 子上下文
│       └── src/main/resources/
│           ├── application.yml                  18 条路由
│           └── static/{home,index,rbac,netty,redis,mq,dist,web,spring,ops}.html
├── app/
│   ├── app-yqt/                    :8081
│   └── app-masterdata/             :8082
└── lab/
    ├── lab-auth/                   :8181
    ├── lab-ai/                     :8182
    ├── lab-netty/                  :8183 + TCP 9199/9198
    ├── lab-redis/                  :8184
    ├── lab-mq/                     :8185
    ├── lab-distributed/            :8186
    ├── lab-web/                    :8187
    ├── lab-spring/                 :8188
    └── lab-ops/                    :8189
```

每个可启动模块的结构都一样：

```
lab-xxx/
├── pom.xml
└── src/
    ├── main/java/com/example/cloud/lab/xxx/
    │   ├── XxxLabApplication.java          启动类
    │   ├── config/XxxProperties.java       @ConfigurationProperties
    │   ├── service/*.java                  每个实验一个类
    │   └── web/XxxController.java          控制器
    ├── main/resources/application.yml
    └── test/java/...                       测试（6 个类 41 个用例）
```

---

## 九、已知边界

这些是**有意为之**的取舍，不是缺陷：

- **13 个服务不能同时跑**。内存不够。`run.bat` 按组启动就是这个原因。
- **`/portal/todo` 返回 404 是正常的**。它是演示台里推给一轻通的跳转地址，
  本工程没有实现那个页面。
- **lab 的页面在网关，不在各自的 lab 服务里**。所以只起 `lab-redis` 不起网关，
  页面打不开（但接口直连 `:8184` 是好用的）。
- **`lab-mq` 用 Redis Stream 不是真 MQ**。本机没装 RabbitMQ/Kafka。Stream 的
  消费组语义和 Kafka 很像，讲清幂等/积压/重试够了，但没有"分区再平衡"。
- **`lab-ops` 的三件套是手写的**。actuator / Prometheus / SkyWalking 本地仓库没有。
  手写反而更清楚原理，但别拿它当生产方案。
- **`lab-ai` 默认 `provider=mock`**。假模型返回的是格式化字符串，不是真推理。
  想看真模型切 `local`（需要 Ollama + 986 MB 模型）或 `cloud`（需要 API key）。
- **兜底层能救的是退化，救不了能力**。1.5B 模型对"P1 是谁？"这种问法会失败，
  `ToolCallNudgeModel` 只能保证它不编造数据，不能保证它答对。

### 已处理的历史问题

**网关重启后首批请求偶发 500**

```
java.lang.IllegalStateException: block()/blockFirst()/blockLast() are blocking,
which is not supported in thread reactor-http-nio-2
    at WeightCalculatorWebFilter.lambda$onApplicationEvent$0
    at NamedContextFactory.createContext
    at ReactiveLoadBalancerClientFilter.filter
```

Spring Cloud Gateway 3.1.x 的框架级问题：`lb://` 的负载均衡子上下文是**懒创建**的，
第一次转发才建，创建完发布 `ContextRefreshedEvent`，`WeightCalculatorWebFilter`
在事件回调里调 `Flux.blockLast()`。如果这次创建发生在 Netty 的 `reactor-http-nio-*`
线程上，Reactor 直接抛异常。

修法就是 `LoadBalancerWarmup`：启动时主动把每条 `lb://` 路由的子上下文建出来，
让那次创建发生在启动线程上而不是请求线程上。

验证方法（可证伪）：清空 `logs/runtime/gateway.out.log` → 重启网关 →
端口一就绪立刻并发打 6 个请求 → 全 200 且 ERROR 计数 0。

**Redis 挂掉导致所有服务起不来**

```
Failed to start bean 'cacheEvictListenerContainer'
nested exception is RedisConnectionFailureException: Unable to connect to Redis
```

`RedisMessageListenerContainer` 是 `SmartLifecycle`，Spring 在 refresh 最后一步调
`start()`，`start()` 同步连 Redis，连不上抛异常 → 整个 refresh 失败 → 进程退出。
注释里写的"连接失败会后台重试不会阻断启动"是错的假设。

修法：`FailTolerantRedisMessageListenerContainer` **继承**容器类并重写 `start()`
（catch 住异常只 warn）。为什么是继承不是包装：包装成另一个 bean 之后，Spring
不再调原容器的 `afterPropertiesSet()`，`Subscriber` 永远不被创建，订阅会永久失效
——报 `IllegalStateException: Subscriber not created`。

---

## 十、这套工程对应 JD 的哪些条

| JD 要求 | 在哪个模块看 |
|---|---|
| ② Java + Spring Boot/Cloud、设计模式、源码阅读 | 全部；设计模式实景在 `lab-spring` |
| ③ LLM 应用：Prompt、Tool Calling、结构化输出、多轮会话 | `lab-ai`（四层装饰链 + 四个坑） |
| ④ 用 AI 编程助手、写规则文件、甄别 AI 输出 | `lab-ai` 的兜底层设计 + `docs/LEARNING.md` 的踩坑总账 |
| ⑤ MySQL / Redis，含 Cluster key 设计、Lua、Stream | `lab-redis`（4 实验）、`lab-mq`（6 实验） |
| ⑥ 分布式：幂等、租约、最终一致、超时重试、注册发现 | `lab-distributed`（6 实验） |
| ⑥ HTTP / SSE、Java 并发包 | `lab-web`（6 实验） |
| ⑦ 可观测、日志、部署、Shell | `lab-ops`（6 实验 + `deploy/` 7 个真实脚本） |
| ⑧ 接口契约、部署步骤、踩坑结论写成文档 | `README.md`（本文）+ `docs/LEARNING.md`（16 章） |
| ① / ⑨ 基础素养 | — |

额外：`lab-netty` 对应"熟悉网络编程"；`platform-gateway` 对应"服务注册与发现"；
`app-yqt` / `app-masterdata` 是"真实业务集成"的样子。
