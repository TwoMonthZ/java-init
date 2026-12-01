# integrated-cloud

**原 `integrated-code` 单体的微服务版本**，两条集成线各自独立部署：

| 服务 | 端口 | 职责 |
|---|---|---|
| `integrated-gateway` | 8088 | 统一入口、按业务域路由、承载演示页与权限台静态资源 |
| `integrated-yqt-service` | 8081 | 一轻通（用友协同 OA）待办 / 通知 / 预警推送、回调处理、账号映射 |
| `integrated-masterdata-service` | 8082 | 集团主数据平台 → 投资系统的机构 / 员工 / 任职接收 |
| `integrated-ai-service` | 8083 | 智能助手：langchain4j 会话记忆 + 工具调用主数据接口 |
| `integrated-auth-service` | 8084 | 登录 / 用户 / 单位 / 角色 / 权限（RBAC），Redis 会话 + 两级缓存权限包 |
| `integrated-netty-service` | 8085 + TCP 9098/9099 | **Netty 学习服务**：两条裸 TCP 服务对比（EventLoop 阻塞 vs 业务线程池）+ 延迟/ByteBuf/管线实验室 |

技术栈：Java 8 / Spring Boot 2.7.18 / Spring Cloud 2021.0.5 / Spring Cloud Alibaba 2021.0.5.0
/ Nacos 2.3.2 / **MySQL 8.0（database-per-service）** / **Redis（分布式缓存）** / **Caffeine（本地缓存）**
/ **langchain4j 0.35.0**（最后一个支持 Java 8 的版本）/ **BCrypt**（`spring-security-crypto`，不引 starter-security）
/ **Netty 4.1.101.Final**（由 Spring Boot 托管版本，`netty-common/transport/codec/handler` 分构件，不用 `netty-all`）。

**对外入口仍是 `http://localhost:8088`，所有路径与原单体逐字一致**，所以前端页面和
主数据平台的对接方都不需要改一行配置。

> 本文是**操作手册**（装什么、怎么起、怎么调、表结构、接口清单）。
> 想理解**为什么这么设计**、每个坑的成因、按学习优先级读代码的路线，看
> [`docs/LEARNING.md`](docs/LEARNING.md)（贯穿式学习手册，16 章 + 2 附录）。

---

## 一、和原单体的对应关系

| 原单体 | 微服务版 | 说明 |
|---|---|---|
| `com.example.yqt.*` 全部 | `integrated-yqt-service` | 业务代码原样搬迁，只换了存储实现 |
| `com.example.yqt.masterdata.*` | `integrated-masterdata-service` | 同上 |
| `src/main/resources/static/index.html` | `integrated-gateway` 的静态资源 | 网关直接托管演示页 |
| `DemoBpsGateway` 的内存 `Map` | MySQL 表 `yqt_notification` / `yqt_process_state` | 见第 4 章 |
| `DemoEmployeeDirectory` 的内存 `Map` | MySQL 表 `yqt_employee_dir` | 见第 4 章 |
| `MasterDataStore` 的内存 `Map` | MySQL 四张 `ORG_*` 表 + `INTEGRATED_SEQ` | 见第 5 章 |
| `YqtApiClient` 的 `userCache` / `userCacheAt` | 两级缓存 `yqt-account` | Caffeine L1 + Redis L2 |
| `YqtTokenService` 的 `volatile` 字段 | Redis `integrated:yqt:token` + 本地快速路径 | 多实例共享，见第 6 章 |
| 达梦 DM8 的 `sql/dm-schema.sql` | 各服务的 `db/schema-mysql.sql` | 改写为 MySQL 8 语法 |
| （新增能力） | `integrated-ai-service` | langchain4j 智能助手，见第 7 章 |
| （新增能力） | `integrated-auth-service` | RBAC 登录服务，见第 8 章 |
| （新增能力） | `integrated-netty-service` | 学习 Netty 用的独立服务，见第 9 章 |

业务口径一条都没改：`srcMsgId` 三段不同值、`businessKey` 三动作一致、
`esnData` 必须是对象、`&amp;` 还原、**账号映射失败不缓存**、回调 `ThreadLocal` 防回环、
机构先存 `PORGCODE` 整批再回填 `PARENTORGID`/重建 `ORGSEQ`、`ORGID` 按 unitCode 查、
`USERID` 与 `LOGINNAME` 同值、任职全量覆盖、员工落库后同步 `ORG_EMPORG`。

---

## 二、启动中间件

三个中间件都必须先在跑，否则服务起不来（MySQL/Redis 是硬依赖，Nacos 是注册中心）。

### MySQL 8.0

本项目用的是绿色版，装在 `D:\env\mysql8`：

```bat
sc query MySQL8                      :: 确认服务存在
net start MySQL8                      :: 启动
D:\env\mysql8\bin\mysql.exe -uintegrated -pIntegrated@2026 --protocol=tcp -h 127.0.0.1 -P 3306 -e "SHOW DATABASES;"
```

**超级管理员账号**（做 DDL、建库建账号、备份恢复时用，应用不连接它）：

| 项 | 值 |
|---|---|
| 用户名 | `root` |
| 密码 | `Root@2026` |
| host | `localhost`（只允许本机登录） |
| 认证插件 | `mysql_native_password` |
| 权限 | `ALL PRIVILEGES ... WITH GRANT OPTION` + 全部动态权限（含 `SYSTEM_USER`、`BACKUP_ADMIN`、`CLONE_ADMIN`） |

```bat
D:\env\mysql8\bin\mysql.exe -uroot -pRoot@2026 --protocol=tcp -h 127.0.0.1 -P 3306
```

> `-h 127.0.0.1` 必须写成带引号的完整地址，`-h127.0.0.1` 会被客户端解析成主机名 `127` 而报
> `ERROR 2005 (HY000): Unknown MySQL server host '127'`。
> 另外 `mysqld.exe` 的 `my.ini` 里**不能加 `skip-name-resolve`**，否则 root 从 `127.0.0.1`
> 连会报 `ERROR 1130 (HY000): Host '127.0.0.1' is not allowed to connect`。

`root` 只在 `localhost` 有账号，远程连不上（这是有意的）。业务账号 `integrated` 只拿到
两个业务库的权限，`SHOW GRANTS` 里第一条是 `GRANT USAGE ON *.*`，那是"能登录但无全局权限"，
不是缺授权。

三个库（`database-per-service`，各服务只连自己的库）：

```sql
CREATE DATABASE integrated_yqt        DEFAULT CHARSET utf8mb4 COLLATE utf8mb4_general_ci;
CREATE DATABASE integrated_masterdata DEFAULT CHARSET utf8mb4 COLLATE utf8mb4_general_ci;
CREATE DATABASE integrated_cloud      DEFAULT CHARSET utf8mb4 COLLATE utf8mb4_general_ci;  -- 登录/权限（RBAC）
CREATE USER 'integrated'@'%' IDENTIFIED WITH mysql_native_password BY 'Integrated@2026';
GRANT ALL PRIVILEGES ON integrated_yqt.*        TO 'integrated'@'%';
GRANT ALL PRIVILEGES ON integrated_masterdata.* TO 'integrated'@'%';
GRANT ALL PRIVILEGES ON integrated_cloud.*      TO 'integrated'@'%';
FLUSH PRIVILEGES;
```

建表语句不需要手工执行：三个服务都配了 `spring.sql.init.mode=always`，
启动时自动跑各自的 `classpath:db/schema-mysql.sql`（全 `CREATE TABLE IF NOT EXISTS`，幂等）。

### Redis

```bat
D:\env\redis\redis-server.exe                   :: 已在跑就跳过
D:\env\redis\redis-cli.exe ping                 :: 期望 PONG
```

无密码，`database 0`。

### Nacos

```bat
set JAVA_HOME=D:\Jdk\jdk1.8
D:\env\nacos\bin\startup.cmd -m standalone
```

就绪判断：<http://127.0.0.1:8848/nacos/v1/console/health/readiness> 返回 `200 OK`。

> **Nacos 没起 = 六个服务一个都起不来。** 它们都带 `@EnableDiscoveryClient`，
> 注册失败会直接抛异常终止进程（见第三章「在 IDEA 里启动（红色感叹号的真正原因）」）。
> 三个中间件想一把起全，用 `start-middleware.bat`（下一节）。

### 一键起中间件：`start-middleware.bat`

```bat
start-middleware.bat                 :: MySQL + Redis + Nacos
start-middleware.bat with-ollama     :: 再带上 Ollama（AI provider = local 才需要）
start-middleware.bat silent          :: 不 pause，方便被别的脚本调用
```

脚本按端口判断"已经在跑就不重复起"，最后打印一张端口状态表。
MySQL 那步需要管理员权限（`net start MySQL8`），失败会提示。Nacos 实测 5–6 秒就绪。

`silent` 可以放在任意位置（`with-ollama silent` 也行）。

> **这三个 `.bat` 必须是纯 ASCII + CRLF 行尾。** 两条都踩过：
> - 写成中文（哪怕加了 `chcp 65001`）会让 cmd.exe 的字节偏移错乱，
>   `cd /d %~dp0` 和 `for` 循环直接失效；
> - 只写 LF 不让 `:label` 子程序被找到，实测报
>   `系统找不到指定的批标签 - portstate`，于是那张端口状态表整块打不出来。
>
> 用 `[System.IO.File]::WriteAllBytes()` 按字节写 CRLF 可以保证这两点。

---

### 每个服务需要什么环境（依赖矩阵）

下面的表是**逐个实测**出来的，不是按 pom 猜的：对每个服务都用空闲高位端口另起一个 jar，把目标中间件指向死端口，观察"进程是否还活着 / 端口是否还在监听 / 健康检查是否 200"。

| 服务 | 端口 | Nacos | MySQL | Redis | 其它 | 结论 |
|---|---|---|---|---|---|---|
| integrated-gateway | 8088 | **必需** | 不需要 | **不需要** | JDK 1.8 | 最轻，只有路由 + 静态页 |
| integrated-yqt-service | 8081 | **必需** | **必需**（`integrated_yqt`） | 需要（软） | JDK 1.8 | 一轻通集成，待办/通知落库 |
| integrated-masterdata-service | 8082 | **必需** | **必需**（`integrated_masterdata`） | 需要（软） | JDK 1.8 | 主数据接收，四表 + 号段表 |
| integrated-ai-service | 8083 | **必需** | 不需要 | 需要（软） | Ollama 11434（`provider=local` 时需要） | 会话记忆与工具缓存都在 Redis |
| integrated-auth-service | 8084 | **必需** | **必需**（`integrated_cloud`） | 需要（软） | JDK 1.8 | 账号/单位/角色/权限六表 |

`integrated-common` 是 jar 库，**不单独启动**，被上面四个业务服务依赖。

#### 三个中间件的"硬度"完全不同

| 中间件 | 硬度 | 挂了会怎样 | 依据 |
|---|---|---|---|
| **Nacos** 8848+9848 | 硬依赖 | 六个服务**全部起不来**（gateway 是端口监听约 30 秒后才失败退出） | `NacosServiceRegistry.register` 抛 `NacosException: Client not connected, current status:STARTING` |
| **MySQL** 3306 | 硬依赖（三个带 datasource 的服务） | 2 秒内退出，`Application run failed` | `spring.sql.init.mode=always` 在启动期建表，连不上库 → `HikariPool - Exception during pool initialization` → `Failed to execute database script` |
| **Redis** 6379 | **软依赖** | 进程照常启动、接口照常 200，只是退化成"仅本地缓存 + 直查库"，跨实例失效广播失效 | 见第六章"Redis 挂掉时会发生什么" |
| **Ollama** 11434 | 软依赖 | 只有 ai-service 且 `provider=local` 时相关：进程不受影响、`/ai/state` 仍 200，只是发对话返回 `ConnectException: Failed to connect to /127.0.0.1:11434` | `provider=mock` 时完全不需要 Ollama |

#### 想不起 Nacos 也能跑（单机调试）

给任意服务的启动命令加一个参数即可，六个服务都会正常起来、接口正常：

```
--spring.cloud.nacos.discovery.enabled=false
```

代价是没有服务发现——所以 gateway 的 `lb://` 路由会失败，只能直连各服务端口调试单个服务。

实测有效的另一种写法（保持注册代码路径，只是指向一个不存在的地址）：

```
--spring.cloud.nacos.discovery.server-addr=127.0.0.1:18848 --spring.cloud.nacos.discovery.register-enabled=false
```

#### 一个容易踩的配置前缀坑

Spring Boot 2.7 的 Redis 配置前缀是 **`spring.redis.*`**，`spring.data.redis.*` 是 Boot 3 才改的。本项目用的是 2.7.18，所以：

```
# 对：2.7 认这个
--spring.redis.port=6399
# 错：2.7 会静默忽略，参数不生效，实际连的还是 6379
--spring.data.redis.port=6399
```

第一次测 Redis 依赖时就是被这个坑骗了——四个服务"在 Redis 死端口下全部启动成功、登录还能 200"，看起来像 Redis 可有可无，其实是参数根本没生效。

## 三、构建与启动

```bat
run.bat        :: 首次会自动 package，然后起六个服务并打开权限台
stop.bat       :: 按端口杀掉六个服务（含 Netty 的 8085 / 9098 / 9099）
```

`run.bat` 顶部有一个 `set AI_PROVIDER=mock`，想直接体验真实模型把它改成 `local`
（需要 Ollama 已起且已 pull 模型），云端则改成 `cloud` 并设置 `INTEGRATED_AI_CLOUD_API_KEY`。

手工构建：

```bat
set JAVA_HOME=D:\Jdk\jdk1.8
D:\env\apache-maven-3.6.3\bin\mvn.cmd -B clean package -DskipTests
```

> 改了 `integrated-common` 之后只构建单个服务要用 `-am` 带上依赖模块，
> 否则会因为本地仓库里没有 `integrated-common` 而报 `Could not find artifact`：
> `mvn -pl integrated-yqt-service -am package`

### 在 IDEA 里启动（红色感叹号的真正原因）

IDEA 的 Run Dashboard 里前五个配置是现成的（工程里还留着一份），主类也对得上：

| 配置名 | 模块 | 主类 | 端口 |
|---|---|---|---|
| `MasterDataApplication` | `integrated-masterdata-service` | `com.example.yqt.masterdata.MasterDataApplication` | 8082 |
| `YqtServiceApplication` | `integrated-yqt-service` | `com.example.yqt.YqtServiceApplication` | 8081 |
| `AiServiceApplication` | `integrated-ai-service` | `com.example.cloud.ai.AiServiceApplication` | 8083 |
| `AuthServiceApplication` | `integrated-auth-service` | `com.example.cloud.auth.AuthServiceApplication` | 8084 |
| `GatewayApplication` | `integrated-gateway` | `com.example.cloud.gateway.GatewayApplication` | 8088 |

> 第六个服务 `integrated-netty-service`（主类 `com.example.cloud.netty.NettyServiceApplication`，
> HTTP 8085 + 裸 TCP 9098/9099）是后来加的，IDEA 里可能还没有对应的 Run Configuration，
> 需要自己新建一个 Spring Boot 配置指向该主类。它依赖 Nacos 吗？**依赖**（同样带
> `@EnableDiscoveryClient`），所以 `--spring.cloud.nacos.discovery.enabled=false` 对它同样适用。

**如果点 Run 之后图标变成红色感叹号，99% 是 Nacos 没起。** 不是编译错误
（IDEA 日志里 `COMPILATION FINISHED; Errors: 0`），也不是代码问题。六个服务都带
`@EnableDiscoveryClient` + `spring-cloud-starter-alibaba-nacos-discovery`，注册是**强制的**：
连不上 Nacos 时 `NacosServiceRegistry.register()` 抛 `NacosException: Client not connected,
current status:STARTING`，进程直接退出。日志里会先看到 `Tomcat started on port(s): 8082`
再看到 `Application run failed` —— 端口都监听成功了才炸，所以很容易误判成"能起来但被杀了"。

正确顺序：

1. `start-middleware.bat`（或手工 `net start MySQL8` + `redis-server` + `nacos startup.cmd -m standalone`）
2. 确认 <http://127.0.0.1:8848/nacos/v1/console/health/readiness> 返回 200
3. 回 IDEA 依次 Run：先 8082 / 8081 / 8083 / 8084 / 8085，最后 8088（网关最后起，避免首批请求找不到实例）

**只想单独调试一个服务、不想起 Nacos**：在该 Run Configuration 的
`Program arguments` 里加上这一条即可（实测 3.5 秒起来、接口正常返回 200，只是不注册、网关发现不到它）：

```
--spring.cloud.nacos.discovery.enabled=false
```

想让服务照常注册、只是连一个临时端口的 Nacos，则用这两条：

```
--spring.cloud.nacos.discovery.server-addr=127.0.0.1:18848 --spring.cloud.nacos.discovery.register-enabled=false
```

（`register-enabled=false` 关的是"注册自己"。若要连别的服务，还缺服务发现，所以完整联调仍然建议起 Nacos。）

**IDEA 里那个残留的 `integrated-code` 模块**：那是改造前的单体模块，源码已经归档到
`docs/legacy-monolith/src`、项目根也没有对应的 `integrated-code.iml` 了，但 IDEA 的外部构建
模型里还留着一条记录。它不影响服务启动，只是会在 Project 树里显示一个空模块；
清掉的办法是 `File → Invalidate Caches…` 重新导入，或手动删掉
`%LOCALAPPDATA%\JetBrains\IntelliJIdea2025.3\projects\init-code.*\external_build_system\` 后重开项目。

启动后的验证地址：

| 地址 | 期望 |
|---|---|
| <http://localhost:8088/rbac> | 302 → `/rbac.html`，RBAC 权限管理台 |
| <http://localhost:8088/demo> | 302 → `/index.html`，演示台 |
| <http://localhost:8088/demo/api/state> | `selfcheck.READY=true`，含 employees/notifications/processes |
| <http://localhost:8088/demo/api/cache> | 两级缓存命中统计 |
| <http://localhost:8088/rest/services/masterdata> | `{"code":200,"msg":"masterdata servlet ready"}` |
| <http://localhost:8088/api/masterdata/orgs> | 已落库的机构 JSON |
| <http://localhost:8088/ai/state> | 智能助手状态：`provider` 是 mock / local / cloud |
| <http://localhost:8088/ai/tool> | POST `{"tool":"summary"}`，验证工具到主数据的链路 |
| <http://localhost:8088/auth/state> | `userCount=6 / orgCount=6 / roleCount=4 / permCount=21`，免登录 |
| <http://localhost:8088/netty> | 302 → `/netty.html`，Netty 学习控制台 |
| <http://localhost:8088/netty/state> | 两条 TCP 服务的 running / connections / 字节数，免登录 |
| <http://localhost:8088/netty/commands> | 6 条 TCP 命令（PING / ECHO / TIME / SLOW / WHO / BYE） |
| <http://localhost:8848/nacos> | 六个服务都已注册 |

种子账号（库 `integrated_cloud`，密码均为 BCrypt 落库）：

| 账号 | 密码 | 角色 | 数据范围 |
|---|---|---|---|
| `admin` | `Admin@2026` | 超级管理员 | 全部数据 |
| `hequn` | `Invest@2026` | 单位管理员 | 本单位及下级（投资管理部） |
| `zhangsan` | `Tech@2026` | 单位管理员 | 本单位及下级（数字科技公司） |
| `zhaoliu` | `Finance@2026` | 普通用户 | 仅本人 |
| `lisi` | `Finance@2026` | 普通用户 | 仅本人 |
| `wangwu` | `Audit@2026` | 审计员 | 全部数据（只读） |

---

## 四、MySQL 落库设计（yqt 服务）

原 `DemoBpsGateway` 和 `DemoEmployeeDirectory` 是进程内 `Map`，重启即丢、多实例不共享。
现在换成三张表（库 `integrated_yqt`）：

| 表 | 替代 | 关键列 |
|---|---|---|
| `yqt_notification` | `Map<Long,String> notificationStates` + `AtomicLong(1024)` | `NOTIFICATION_ID` AUTO_INCREMENT 从 1025 起，`STATE` ∈ UNREAD/READ/DELETED |
| `yqt_process_state` | `Map<String,Integer> processStates` | `PROCESS_INST_ID` 主键，`STATE` int（7 完成 / 8 终止） |
| `yqt_employee_dir` | `Map<String,Map<String,String>> employees` | `ACCOUNT` 主键，`EMPCODE`/`EMPNAME`/`EMAIL`，`SORT_NO` 控制展示顺序 |

沿用原实现的细节：

- `newNotification()` 用 `GeneratedKeyHolder` 取 `AUTO_INCREMENT` 主键，等价于原 `incrementAndGet()`；
- `reset()` 除了清表，还执行 `ALTER TABLE yqt_notification AUTO_INCREMENT = 1025`
  把演示序号复位（失败只 warn，不影响功能）；
- `findField(account, field)` 的 `field` 先过**白名单**（`empcode`/`empname`/`email`）再拼列名，
  不把外部字符串直接拼进 SQL；
- 员工目录种子（hequn/lisi/zhangsan/wangwu/zhaoliu）写在 `schema-mysql.sql` 里，
  `ON DUPLICATE KEY UPDATE` 保证重复启动不报错。

---

## 五、MySQL 落库设计（masterdata 服务）

达梦的 4 张表 + 3 个序列改写成 MySQL 8（库 `integrated_masterdata`）：

| 原（DM8） | 现（MySQL 8） |
|---|---|
| `ORG_ORGANIZATION` | 同名，`ORGID` BIGINT 主键，`ORGCODE` 唯一键 |
| `ORG_EMPLOYEE` | 同名，`EMPID` BIGINT 主键，`EMPCODE` 唯一键 |
| `ORG_EMP_TENURE` | 同名，`RZID` BIGINT 主键，索引 `IDX_EMP_TENURE_EMP(EMPCODE)` |
| `ORG_EMPORG` | 同名，`EMPID` 主键，`ISMAIN='y'` |
| `CREATE SEQUENCE SEQ_ORG_*` | 单表 `INTEGRATED_SEQ(SEQ_NAME, SEQ_VAL)`，起点 100000 |

**序列怎么替代的（关键）**：MySQL 没有 `CREATE SEQUENCE`，也不方便像 Oracle 那样
`SELECT seq.NEXTVAL FROM DUAL`。这里用一张表 + `LAST_INSERT_ID()`：

```sql
UPDATE INTEGRATED_SEQ SET SEQ_VAL = LAST_INSERT_ID(SEQ_VAL + 1) WHERE SEQ_NAME = ?;
SELECT LAST_INSERT_ID();
```

`LAST_INSERT_ID()` 是**连接级**的，自增与取值在同一条语句上完成，并发下不会串号
（换成 `SELECT SEQ_VAL` 读回来就有窗口期了）。起点 100000、第一次取到 100001，
与原 `AtomicLong(100000).incrementAndGet()` 完全一致。

`clear()`（调试重置）只清四张业务表，**故意不重置 `INTEGRATED_SEQ`** ——
原实现清 `Map` 时也没有回退 `AtomicLong`，保持行为一致。

原 `refillOrgSeq()` 需要"遍历所有机构找父节点"，落库后改成一次主键查询
`store.findOrgById(parentOrgId)`，语义相同。

---

## 六、两级缓存

`integrated-common` 里的 `TwoLevelCacheManager`：**L1 Caffeine（进程内）+ L2 Redis（跨实例）**，
配置前缀 `integrated.cache`。

```yaml
integrated:
  cache:
    enabled: true
    redis-enabled: true
    key-prefix: "integrated:cache:"
    evict-topic: "integrated:cache:evict"
    local-max-size: 10000
    default-ttl-seconds: 600
    ttls:
      yqt-account: 43200      # 720 分钟 = 原来的 user-cache-ttl-min
```

读路径：`Caffeine.getIfPresent` → 未命中则 `Redis.get`（回填 L1）→ 仍未命中才回源 loader。

**三条不可动的规则**：

1. **loader 返回 null 时绝不写缓存。** 这是原 `YqtApiClient` 的现场事故教训：
   账号映射查不到时如果缓存了"空"，一次 DNS 抖动会把"查不到"锁定 12 小时。
2. **写路径（`save`/`refillParent`/`refillOrgSeq`）直接读库，不走缓存。**
   同一批报文里刚插入的机构必须立刻可见，从缓存读会拿到 null。
3. **整批处理完统一失效一次**（`MasterDataReceiver` 处理完单位后调 `evictOrgCache()`）。
   逐条失效会打出 N 次 Redis DEL + 广播。

失效传播：`evict` / `evictAll` 除清本地 Caffeine、删 Redis key 外，还会向
`integrated:cache:evict` 发广播，其它实例的 `RedisMessageListenerContainer` 收到后
清自己的 L1 —— 多实例下不会出现"一个实例更新了，另一个还拿着旧值"。

### 验证缓存真的生效

`GET /demo/api/cache`（经网关 <http://localhost:8088/demo/api/cache>）返回：

```json
{"stats":{"enabled":true,"redisEnabled":true,"l1Hits":4,"l2Hits":2,"misses":0,"loads":2,
          "localCaches":{"yqt-account":{"size":2,"ttlSeconds":43200}}}}
```

- 连续两次同一账号的推送：第二次 `l1Hits` 增长、`loads` 不变 → L1 生效；
- **重启 yqt 服务**（L1 清空）后再推一次：`l2Hits` 增长、`loads` 不变 → L2 生效。

### token 共享

`YqtTokenService` 把 token 写进 Redis `integrated:yqt:token`（值 `"token|过期毫秒时间戳"`），
多个 yqt 实例共享同一份，避免每个实例各换一次 token。换 token 时用
`SET NX` 抢锁 `integrated:yqt:token:lock`（10 秒过期），抢不到的实例最多等 3 秒读共享 token，
超时自己取 —— 一批实例同时启动只会打一次鉴权接口。Redis 不可用时自动退化回原单机行为
（本地 `volatile` 快速路径 + 30 秒失败重试间隔）。

---

### Redis 挂掉时会发生什么（两个真实缺陷）

Redis 在本项目里只是**分布式缓存**，按设计它挂了应该退化成"只有本地缓存 + TTL 过期 + 直查数据库"。但这条"优雅降级"曾经是假的，修的时候踩了两个坑，都值得记住。

#### 缺陷一：Redis 连不上，四个服务一个都起不来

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

原因：`RedisMessageListenerContainer` 是 `SmartLifecycle`，Spring 在容器 refresh 的最后一步调它的 `start()`，而 `start()` 会**同步**去连 Redis。连不上就抛异常 → `DefaultLifecycleProcessor` 让整个 refresh 失败 → 进程退出。

这个缺陷还有一个隐蔽之处：**只探一次是发现不了的**。启动瞬间端口确实监听上了、请求也 200，过十几秒进程才自杀。所以验证脚本必须"起来后等 20 秒以上再探"，否则测出来的是假绿。

#### 缺陷二：第一版修法把跨实例失效广播彻底弄坏了

修缺陷一的正确方向是"让 `start()` 的异常不往上抛"。第一版的做法是把容器包了一层 `SmartLifecycle` 外壳（返回 guard 对象、由 guard 去 start 容器）。服务确实能起来了，但 Redis **正常**的时候日志反而变成：

```
WARN [main] c.e.c.c.CacheAutoConfiguration$RedisListenerStartupGuard
  - 缓存失效广播订阅失败，本实例降级为仅本地缓存 + TTL 过期；Redis 恢复后需重启本服务才能重新订阅。
  topic=integrated:cache:evict, 原因=java.lang.IllegalStateException:
  Subscriber not created. Configure RedisConnectionFactory to create a Subscriber.
```

原因：容器实现了 `InitializingBean`，Spring 只在**bean 本身**是 `InitializingBean` 时才调 `afterPropertiesSet()`——而创建 `Subscriber`、登记频道映射正好就在这一步。bean 被换成 guard 后，`afterPropertiesSet()` 再也不会被调用，于是 `subscriber == null`，`start()` 抛 `Subscriber not created`。

后果比缺陷一更糟：服务能启动、接口全 200、日志里只有一条 WARN 很容易被忽略，但**多实例部署时 A 实例 evict 掉的键，B 实例的 Caffeine 里永远是旧值**，只能等 TTL 过期。

#### 最终修法：子类化，只重写 `start()`

`integrated-common/src/main/java/com/example/cloud/common/cache/CacheAutoConfiguration.java` 里：

```java
@Bean
@ConditionalOnMissingBean(name = "cacheEvictListenerContainer")
public RedisMessageListenerContainer cacheEvictListenerContainer(RedisConnectionFactory factory,
                                                                CacheProperties props,
                                                                final TwoLevelCacheManager manager) {
    RedisMessageListenerContainer container = new FailTolerantRedisMessageListenerContainer();
    container.setConnectionFactory(factory);
    container.addMessageListener(/* ...按 '\u0001' 拆 name/key，调 invalidateLocalOnly... */,
            new ChannelTopic(props.getEvictTopic()));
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

子类方案同时满足两个约束：bean 仍然是容器类型（`afterPropertiesSet()` 照常被 Spring 调用，`Subscriber` 正常创建），并且 `start()` 的异常被吞掉。

> 顺带记一个死路：`RedisMessageListenerContainer` 在 spring-data-redis 2.7.18 上**没有** `setAutoStartup(boolean)` 方法（`javap` 实测），所以"容器 bean 保持原样 + 另一个 bean 负责 start"的写法也走不通，只能是继承。

#### 修完后的实测矩阵

每个服务都用空闲高位端口另起 jar，`redis-ok` 连真 Redis、`redis-dead` 用 `--spring.redis.port=6399` 指向死端口，启动后等 24 秒再探：

| 服务 | redis-ok | redis-dead |
|---|---|---|
| yqt | alive / listen / `SUBSCRIBED` / ERROR=0 / HTTP 200 | alive / listen / `DEGRADED` / ERROR=0 / HTTP 200 |
| masterdata | 同上 | 同上 |
| ai | 同上 | 同上 |
| auth | 同上（另测登录 200、token 32 位、`perms=["*"]`） | 同上（登录仍 200，会话走本机 `localSessions` 兜底） |

gateway 因为 pom 里没有 `spring-boot-starter-data-redis`，实测日志里既没有"两级缓存初始化"也没有"缓存失效广播"，完全不受影响。

## 七、智能助手服务（integrated-ai-service）

### 为什么单独一个服务

大模型调用是**秒级到十几秒**的长耗时负载。一轻通推送是短报文要重试、主数据接收是批量写库要快，
三者混在一个进程里，一次模型超时就会把整条业务线程池拖住。所以它独立部署，也独立扩容。

```
浏览器 ──> gateway:8088 ──/ai/**──> ai-service:8083 ──lb──> masterdata:8082
                                        │
                                        ├──> Redis（会话记忆 integrated:ai:memory:*）
                                        └──> 大模型（provider = mock / local / cloud）
```

### 版本选择：langchain4j 0.35.0

`0.36.0` 起 langchain4j 的 class 文件是 major=61（Java 17），本项目是 Java 8 + Boot 2.7。
实测各版本 major：`1.23.0`→61、`0.36.2`→61、`0.36.0`→61、**`0.35.0`→52（Java 8）**。
所以**0.35.0 是最后一个能用在 Java 8 上的版本**，全项目因此无需升级 JDK。

同样原因**不能引 `langchain4j-spring-boot-starter`**：那是面向 Boot 3 的（jakarta + Java 17），
引入会在类加载阶段就炸。模型与工具全部在 `AiConfig` 里手工装配。

### 三种 provider

| provider | 说明 | 需要什么 |
|---|---|---|
| `mock`（默认） | 进程内假模型，不联网、不烧 token，响应确定可断言 | 无 |
| `local` | 本机 Ollama，走 `/v1` 的 OpenAI 兼容接口 | `ollama serve` + 已拉模型 |
| `cloud` | 任意 OpenAI 兼容云服务（DashScope / DeepSeek / vLLM / one-api 等） | base-url + api-key |

代码只认 OpenAI 协议（`/v1/chat/completions` 是事实公共方言），换供应商只改两个字符串：

```yaml
integrated:
  ai:
    provider: local          # mock / local / cloud
    local:
      base-url: http://127.0.0.1:11434/v1
      model-name: qwen2.5:1.5b
    cloud:
      base-url: https://dashscope.aliyuncs.com/compatible-mode/v1
      api-key: ${INTEGRATED_AI_CLOUD_API_KEY:}
      model-name: qwen-plus
```

用 local 之前先准备模型（默认 `qwen2.5:1.5b`，约 986 MB）：

```bat
D:\env\ollama\ollama.exe serve
D:\env\ollama\ollama.exe pull qwen2.5:1.5b
```

> **注意：本机这个模型目前是坏的。** `ollama list` / `/api/tags` 会正常显示
> `qwen2.5:1.5b  986 MB`，但权重 blob
> `C:\Users\Administrator\.ollama\models\blobs\sha256-183715c4...` 在磁盘上是 **0 字节**
> （2026-11-23 复核）。此时 `POST /api/generate` 返回 **500**，`ollama serve` 日志报：
>
> ```
> failed to load model metadata ... error="read GGUF metadata ...: EOF"
> ```
>
> 重新拉一次即可（会覆盖掉这个空文件）：
>
> ```bat
> D:\env\ollama\ollama.exe pull qwen2.5:1.5b
> ```
>
> 在此之前请让 `integrated.ai.provider=mock`（这也是默认值），否则 `/ai/chat` 会 500。
> mock provider 不依赖 Ollama，工具链路、会话记忆、权限校验都能正常验证。

两个和真实模型相关的调优（都已在配置里落定）：

- **`integrated.ai.local.temperature: 0.0`**。小模型带温度容易不调工具而"自由发挥"，见坑 3。
- **`integrated.ai.timeout-seconds: 180`、`max-retries: 0`**。超时与网关 per-route
  `response-timeout` 对齐；框架层重试关掉，因为它会和工具校正重试叠加成 3 倍耗时。见坑 4。
- **网关对 `/ai/**` 单独放宽了响应超时**。全局 `response-timeout` 是 30s，
  而 Ollama 首次冷启动要加载模型权重，实测一次「你好」用了 **29.4 秒**，正好被网关打成 504。
  路由级 `metadata` 覆盖成 180 秒：

  ```yaml
  - id: ai-service
    uri: lb://integrated-ai-service
    predicates:
      - Path=/ai/**
    metadata:
      connect-timeout: 5000
      response-timeout: 180000      # 毫秒；Spring Cloud Gateway 3.1 走 RouteMetadataUtils
  ```

  想验证这个 metadata 真的生效：把它临时改成 `100` 重新打包重启网关，
  `POST /ai/chat` 立刻 504，而直连 `http://127.0.0.1:8083/ai/chat` 同时刻 200。
  注意**不能用命令行参数覆盖** `--spring.cloud.gateway.routes[n].metadata.response-timeout`，
  会启动失败（`were left unbound`），只能改 yml。

### 接口

| 方法与路径 | 用途 |
|---|---|
| `POST /ai/chat` `{sessionId,question}` | 对话（带记忆与工具调用） |
| `POST /ai/tool` `{tool,arg}` | 直连工具、不经模型，用于排查"是模型坏了还是链路坏了" |
| `GET /ai/session?sessionId=` | 看该会话在 Redis 里存了几条消息、还剩多久过期 |
| `POST /ai/session/clear` `{sessionId}` | 清空会话记忆 |
| `GET /ai/state` | 当前 provider、模型地址、记忆窗口等运行时状态 |

把 `/ai/tool` 和 `/ai/chat` 分开是为了**把"验证链路"和"验证模型"解耦**：
模型不可用（关机、没网、限流）时，只要 `/ai/tool` 还能返回主数据，就能证明服务与下游是活的。

### 会话记忆为什么放 Redis，以及三个必须踩过的坑

记忆用 `RedisChatMemoryStore` 落到 `integrated:ai:memory:<sessionId>`，TTL 1800 秒。
不用内置的 `InMemoryChatMemoryStore` 是因为它是每 JVM 一份 Map，扩到 2 个实例后就变成
"同一用户在 A 实例说过的话，轮到 B 实例就忘了"，而且网关轮询派发时随机复现。

**坑 1：工具消息必须一起存。** AiServices 的工具循环是
「模型返回 `toolExecutionRequests` → 框架执行工具 → 把 `ToolExecutionResultMessage` 写进 `ChatMemory` → 再次调用模型」。
第一版把这些"中间态"过滤掉，结果第二次调用模型永远看不到工具结果，于是它继续发起同一个工具调用，
直到 `IllegalStateException: Something is wrong, exceeded 100 sequential tool executions`。
现象是"编译通过、启动正常、一聊天就 500"。

**坑 2：只回工具调用不返回文字的 `AiMessage`，它的 `text()` 是 `null`。**
还原时必须走 `AiMessage.from(list)` 而不是 `AiMessage.from(text, list)`，后者会抛
`IllegalArgumentException: text cannot be null or blank`。这个异常被 `getMessages` 的
catch 吞成"空历史"，表面上对话还正常，实际上**每一轮都在静默丢上下文**——
是这次联调时从日志里 `读取会话记忆失败…原因=text cannot be null or blank` 发现的。

**坑 3：小参数模型会把工具调用当成普通文本吐出来。**
qwen2.5:1.5b 在 `temperature=0.3` 时，问「查一下单位 A2 是什么部门」5 次里有 4 次，
`answer` 直接就是 `{"name": "findOrg", "arguments": {"codeOrName": "A2"}}` 这段 JSON 字符串，
**工具根本没执行**，而 HTTP 是 200、日志里没有任何异常 —— 这是最难发现的一种退化。

三层处理，缺一不可：

1. **`temperature` 调成 `0.0`**（贪心解码）。小模型的参数抽取本来是确定性的，给温度只会让它
   "自由发挥不调工具"。改后同一问题 5/5 全部走工具。
2. **系统提示词加硬约束**：明确要求"凡是涉及具体单位、员工、任职记录的问题，必须先调用工具
   `findOrg` / `findEmployee` / `summary`，拿到结果再回答；禁止凭印象编造"。
3. **`ToolCallTextRecoveryModel` 兜底装饰器**：包在最外层（mock / local / cloud 都生效），
   检测到"模型回了文字但其实是一次工具调用"时，把它还原成真实的 `ToolExecutionRequest`
   再交给框架执行。三道门保证不帮倒忙：
   - 本轮已有 `toolExecutionRequests`、或最后一轮用户消息之后已有工具结果 → 原样返回，
     否则会和 AiServices 的工具循环叠成 100 次死循环；
   - 工具名必须命中**本次真实下发的** `ToolSpecification` 清单（防止模型幻觉出一个
     `dropDatabase` 也被执行）；
   - 解析失败只 `warn` 并原样放行，兜底层绝不能把对话打成 500。

命中时日志是 `[AI-GUARD] 模型把工具调用写成了文本，已还原为真实调用：name=… arguments=…`。

**坑 4：小参数模型在多轮会话里会「压根不调工具」，直接编数据。**
这是比坑 3 更危险的一种退化，因为它看起来像正常回答。实测同一会话连问四轮，
第 2 轮「财务中心下面有哪些人？」模型没查库，直接列出**三名不存在的员工**
（工号 100001 张三、100002 李四…），而当时库里只有赵六一人。
换隔离会话问同一句就能正常调工具 —— 是历史消息里前面几轮"纯文本回答"诱导它照抄了答法。
系统提示词里再加"每轮都要重新调工具"也压不住（4 轮里仍有 2 轮跳过）。

用 `ToolCallNudgeModel` 兜底（包在 `ToolCallTextRecoveryModel` 外层），判定条件是：

1. 本次下发了工具清单，且模型一个工具请求都没发；
2. 本轮（最后一条用户消息之后）还没有工具结果 —— 排除"已经查完在总结"；
3. 用户问题里出现了业务词（单位/部门/员工/工号/任职/多少/统计/哪些人…）或 `C2`/`E10` 这类编码。

满足就追加一条 `【系统校验】` 指令强制重试**一次**（绝不循环）。

这里有一个**反直觉的取舍**：最初要求"模型回答里必须带『找不到/无法』才介入"，
理由是自信的回答可能是真从上下文里知道的。结果恰恰把上面那次**编造员工名单**放过去了。
现在只要"业务问题 + 本轮没调工具"就介入，代价是多一次推理（本地 1.5B 约 1 秒），
换的是不许编数据 —— 主数据系统里假数据比"查不到"危险得多。

两次都没调工具时，**既不返回首次回答（可能是编造的），也不返回重试回答**
（实测模型会回"对不起，我刚才没有调用工具。我需要先调用 findOrg 查看单位信息。"——
把内部校验指令泄漏给了用户），而是统一换成确定性文案：
`抱歉，我暂时没能查到相关的主数据，请稍后重试或换一种问法。`

另外两个配套细节：
- **重试预算 30 秒**。首次请求常赶上模型冷启动（实测 29 秒），再叠一次重试会顶到超时上限，
  把整轮对话打成 `InterruptedIOException`。超过预算就跳过重试，直接给兜底文案。
- **`integrated.ai.max-retries` 设为 `0`**，`timeout-seconds` 提到 180（与网关 per-route
  `response-timeout` 对齐）。框架层重试会和这层工具校正重试叠加，
  一次超时被放大成 3 倍耗时。

三处兜底都已用单元测试锁住：`RedisChatMemoryStoreSerializationTest`（序列化往返）、
`MockChatModelTest`（工具循环与意图优先级）、`ToolCallTextRecoveryModelTest`（8 个退化还原用例）、
`ToolCallNudgeModelTest`（13 个用例，含"编造数据也必须介入"与"绝不泄漏内部指令"）、
`MasterDataToolsTest`（9 个工具鲁棒性用例），合计 **38 个用例**；
权限服务另有 `OrgServiceTreeIsolationTest`（3 个用例，锁住"树形调用不得污染缓存里的扁平节点"），
全项目合计 **41 个用例**。

### 自定义模型必须重写带工具的重载

`ChatLanguageModel` 接口里 `generate(List<ChatMessage>, List<ToolSpecification>)` 是 **default 方法**，
默认抛 `UnsupportedOperationException("Tools are currently not supported by this model")`。
自定义模型不重写它，只要 `AiServices` 配了 `tools`，第一次真聊天就炸（编译和启动都不报错）。
`MockChatModel` 因此完整实现了工具调用的往返：先发起 `ToolExecutionRequest`，
下一轮检测到本轮的工具结果后再改写成自然语言答案。

### 跑测试

```bat
D:\env\apache-maven-3.6.3\bin\mvn.cmd -B -pl integrated-ai-service -am test
```

---

## 八、权限服务（integrated-auth-service）

原项目完全没有登录与权限，接口谁都能调。这个服务补上 **用户 / 单位 / 角色 / 权限** 四件事，
是整套系统里唯一"新增能力"而不是"搬迁"的部分。

### 为什么自己写而不引 Spring Security

`pom.xml` 里只有 `spring-security-crypto`（拿 `BCryptPasswordEncoder`），**没有** `spring-boot-starter-security`。
starter 会连带装配一整条 Servlet 过滤器链（表单登录、HTTP Basic、CSRF、默认全拒绝），
而我们真正需要的只有"拦截器校验 + 权限码注解"两件事，引进来还得再写一个 `SecurityFilterChain`
把它整条关掉——多出来的是纯负收益。现在的实现是 `AuthInterceptor`（约 200 行）+ `@RequiresPerm` 注解，
行为一眼可见。

同理 **不用 JWT**：token 是 Redis 里的随机会话串（`integrated:auth:token:<32位hex>`），
好处是登出/改密码/停用能立刻失效，不用管密钥轮换；代价是每请求一次 Redis 读（已经在 Redis 上，可接受）。

### 六张表（库 `integrated_cloud`）

`db/schema-mysql.sql` 全部幂等，每次启动由 `spring.sql.init` 执行。

| 表 | 说明 |
|---|---|
| `auth_org` | 单位树。冗余 `ORG_PATH`（`.1.5.6.`）+ `ORG_LEVEL`，数据权限"本单位及下级"一条 `LIKE '.1.5.%'` 就够，不用递归 CTE |
| `auth_user` | 用户。`PASSWORD` 存 BCrypt（60 字符），带 `LOGIN_FAIL_COUNT` / `LOCK_UNTIL` 做锁定 |
| `auth_role` | 角色。`DATA_SCOPE` ∈ `ALL` / `ORG_TREE` / `ORG` / `SELF` |
| `auth_perm` | 权限点。`PERM_TYPE` ∈ `MENU` / `BUTTON` / `API`，API 类型带 `PATH` + `HTTP_METHOD` |
| `auth_user_role` | 用户-角色（多对多） |
| `auth_role_perm` | 角色-权限（多对多） |

**种子策略**：表结构 `IF NOT EXISTS`；权限/角色/角色权限用 `ON DUPLICATE KEY UPDATE`（配置即代码，
改脚本就生效）；**用户用 `INSERT IGNORE`**——改过的密码、被停用的账号绝不能被一次重启冲掉。
超级管理员的权限**不落表**：`permCodesOfUser` 看到 `SUPER_ADMIN` 直接返回 `["*"]`，
这样以后新增权限点不用回头补授权。

### 权限判定的三层

1. **认证**：`AuthInterceptor.preHandle` 解析 `Authorization: Bearer <token>` → Redis 取会话
   （兼容 `X-Auth-Token` 头和 `?token=` 参数，方便 curl）；
2. **功能权限**：`@RequiresPerm({"user:add"})`，**any-of** 语义，命中任一即放行；
3. **数据权限**：`UserService.visibleOrgIds(viewer)` 把 `dataScope` 摊平成一组 `orgId`，
   拼进 SQL 的 `WHERE`。`ALL` → 不限制；`ORG_TREE` → 本单位及下级；`ORG` → 本单位；`SELF` → 仅自己。
   **`orgIds` 为空列表时拼 `AND 1 = 0`**，绝不能退化成"看到全部"——这是最典型的数据越权。

### 权限变更怎么做到"立即生效又不踢人"

这是本次实现里最容易写错的一处，实际踩了坑并改过：

- **错的写法**（第一版）：改角色/改角色权限后 `sessionService.removeAllOf(uid)` 把持有者全部踢下线。
  实测后果：管理员保存一次角色权限，在线用户下一个请求就 **401**，正在填的表单白填；
  而且多标签页场景下反向索引只记最近一个 token，根本踢不干净。
- **现在的写法**：只 `permissionService.evict/evictAll` 失效缓存，**会话保留**；
  `AuthInterceptor` 每个请求都 `permissionService.resolve(userId)` 重新取权限包
  （命中 L1 Caffeine 只是一次内存查表），所以新权限对**下一个请求**立刻生效。
  会话里的 `perm` 降级为"resolve 失败时的兜底快照"。

只在这四种"凭证失效"场景才真踢会话：**改密码、重置密码、停用账号、删除用户**。

### 两个必须知道的行为

- **登录失败计数不能被事务回滚掉**。第一版 `login` 上标了 `@Transactional(rollbackFor = Exception.class)`，
  而密码错误分支是"先 `increaseFailCount()` 再 `throw ApiException`"——异常把整笔事务回滚了，
  于是 `LOGIN_FAIL_COUNT` 永远是 0，**"连续错 5 次锁账号"从来没生效过**（实测连续错 3 次，
  提示一直是"还可尝试 4 次"）。现在 `login` 不加事务，每条写路径各自自动提交。
- **`PUT /auth/roles/{id}/perms` 传空数组是合法输入**，表示"收回该角色全部权限"，
  不是"没填就不改"。前端"全不选 + 保存"必须真的发 `{"permIds":[]}`。

### 接口清单

| 方法 | 路径 | 权限码 | 说明 |
|---|---|---|---|
| POST | `/auth/login` | 免登录 | `{username,password}` → `{token, expireAt, user}` |
| POST | `/auth/logout` | 登录即可 | 删会话 |
| GET | `/auth/me` | 登录即可 | 当前用户 + **重新解析**的权限包 |
| POST | `/auth/password` | 登录即可 | `{oldPassword,newPassword}`，成功后踢掉本人所有会话 |
| GET | `/auth/users` | `user:list` | 分页 + `keyword`，受数据权限过滤 |
| POST | `/auth/users` | `user:add` | 新建用户 |
| PUT | `/auth/users/{id}` | `user:edit` | 改资料/单位/角色 |
| DELETE | `/auth/users/{id}` | `user:delete` | 不能删自己、不能删 `admin` |
| POST | `/auth/users/{id}/password` | `user:resetPwd` | 管理员重置，不需要原密码 |
| POST | `/auth/users/{id}/status` | `user:status` | `{status:"01"\|"02"}`，01 正常 / 02 停用 |
| PUT | `/auth/users/{id}/roles` | `user:assignRole` | `{roleIds}` |
| GET | `/auth/orgs/tree` `/auth/orgs` | `org:list` | 树形 / 扁平 |
| POST PUT DELETE | `/auth/orgs[/{id}]` | `org:add/edit/delete` | 删除有下级或还有用户 → 409 |
| GET | `/auth/roles` `/auth/roles/{id}` | `role:list` | |
| POST PUT DELETE | `/auth/roles[/{id}]` | `role:add/edit/delete` | 编码不可改，`SUPER_ADMIN` 不许删/停用 |
| PUT | `/auth/roles/{id}/perms` | `role:assignPerm` | `{permIds}`，空数组合法 |
| GET | `/auth/perms` | `role:list` 等 | 权限点是配置即代码，**不提供增删改** |
| GET | `/auth/state` | 免登录 | 只回计数与布尔，不泄露用户名/单位名 |
统一响应 `{"code":200,"msg":"ok","data":...}`；失败用真实 HTTP 状态码（400/401/403/404/409/500）+ 同样结构，`msg` 是中文人话。

### 已经实测通过的场景

- 数据权限：`hequn` 登录后 `GET /auth/users` 只返回 1 个（自己），读 admin 详情 → 403 `无权操作该用户（不在你的数据范围内）`；
- 越权提权：`hequn` 分配 `SUPER_ADMIN` → 403 `只有超级管理员才能分配角色[超级管理员]`；
- 账号锁定：错 4 次提示"还可尝试 1 次"，第 5 次锁定并写 `LOCK_UNTIL`，**锁定期内正确密码也被拒**，解锁后恢复；
- 组织环检测：把根单位挂到自己下级 → 400 `不能把单位[一轻控股集团有限公司]移动到它自己的下级[数字科技公司]`；
- 权限热生效：角色加权限 → 旧 token 立刻 200；收回权限 → 旧 token 立刻 403，**全程没有 401**（会话不被踢）；
- 内置保护：不能删自己、不能停用自己、`admin` 不许删/停用、`SUPER_ADMIN` 角色不许删/停用。

---

## 九、Netty 学习服务（integrated-netty-service）

第 8 章那个权限服务是"业务需要"，这个服务是**为了学 Netty 特意单开的一份实验台**：
不碰任何现有服务，不依赖 `integrated-common`（那会连带拉起 Caffeine + Redis 两级缓存的自动装配，
对学 Netty 只是噪音），全部代码就是一台能跑、能看、能量化的 Netty 服务器。

### 为什么单独开一个服务

学 Netty 最怕"概念看懂了但看不见"。所以这个服务把三件最容易停留在纸面上的事做成了可观测的：

1. **EventLoop 阻塞的代价**——同一个 `SLOW 300` 命令，在 9099（业务直接跑在 EventLoop 上）和
   9098（业务丢进 4 线程池）两条路径上并发打，页面直接给出加速比；
2. **ByteBuf 的双指针**——`readIndex` / `writeIndex` / `refCnt` 在 7 步操作里逐步显示，能亲眼看到
   "读不是删除，只是移动指针"和 `slice` 是零拷贝视图；
3. **管线顺序**——`/netty/lab/pipeline` 把每条连接的 handler 链原样吐出来，配页面上的竖排链图。

### 端口与网络边界

| 端口 | 协议 | 用途 | 能否经网关 |
|---|---|---|---|
| **8085** | HTTP | 控制面：`/netty/**` 8 个接口 + 页面静态资源 | 能（`Path=/netty/**`，`response-timeout: 60000`） |
| **9099** | 裸 TCP | blocking 服务器：`businessExecutor == null`，命令**在 EventLoop 线程上直接执行** | **不能**，网关只做 HTTP |
| **9098** | 裸 TCP | offloaded 服务器：命令丢进 `fixedThreadPool(4)` | **不能** |

这是本项目里唯一一个"网关不是唯一入口"的服务——裸 TCP 没法被 HTTP 网关转发，
所以页面上对比实验走的是 `/netty/lab/latency`（由服务内部用 Netty 客户端去连自己的 9098/9099），
而不是浏览器直连。想手工连就用 `telnet 127.0.0.1 9099`。

### 两条 TCP 服务的差别只有一行

```java
// CommandHandler.channelRead0
if (businessExecutor == null) {
    handle(ctx, command);                       // 9099: 在 EventLoop 上跑
} else {
    businessExecutor.execute(() -> handle(ctx, command));   // 9098: 在业务线程池跑
}
```

`NettyServer` 里 `workerThreads=2`、`businessThreads=4` 都是 `NettyProperties` 里的配置默认值，
**故意把 worker 设成 2 而不是 16**：如果 EventLoop 有 16 条，8 个并发请求根本排不上队，
"阻塞 EventLoop 会拖慢别人"这个现象就被稀释掉了，实验失去意义。

### 管线顺序（5 个 handler）

```
IdleStateHandler(idleSeconds, 0, 0, SECONDS)   // 读空闲超时，放最前面，它只看"有没有数据"
LineBasedFrameDecoder(maxFrameLength, true, true)  // 用 \r\n 切帧，解决半包 / 粘包
StringDecoder(CharsetUtil.UTF_8)              // 字节 → 字符串，处理"一个中文字被切在两个包里"
StringEncoder(CharsetUtil.UTF_8)              // 字符串 → 字节
CommandHandler                                 // 业务：PING / ECHO / TIME / SLOW / WHO / BYE
```

`LineBasedFrameDecoder` 和 `StringDecoder` 的注释里都写了"没有它会怎样"，因为这两个位置
是初学者最容易漏掉、漏掉后又最难复现的地方。

### 支持的 6 条命令

| 命令 | 响应 | 用途 |
|---|---|---|
| `PING` | `PONG` | 确认连接活着，也是最小延迟测量 |
| `ECHO <文本>` | `ECHO:<文本>` | 验证编解码往返，测中文可验证 UTF-8 切帧 |
| `TIME` | `TIME:yyyy-MM-dd HH:mm:ss.SSS` | 服务端时间，验证"响应确实来自服务端" |
| `SLOW <毫秒>` | `SLOW:DONE:<毫秒>` | **实验主角**：`Thread.sleep` 不占 CPU，但依然独占线程 |
| `WHO` | `WHO:<当前连接数>` | 观察 `ChannelGroup` 与连接计数 |
| `BYE` | `BYE:closing` 后关闭 | 优雅收尾 |

未知命令返回 `ERR:unknown command [...]，支持 PING / ECHO <文本> / TIME / SLOW <毫秒> / WHO / BYE`。

### 8 个 HTTP 接口（都在 8085，经网关是 `/netty/**`）

| 方法 | 路径 | 说明 |
|---|---|---|
| GET | `/netty/state` | 两条服务器的 running / connections / peakConnections / commands / 字节数，加上 workerThreads、businessThreads、idleSeconds、maxFrameLength |
| GET | `/netty/metrics` | 同上 + JVM 堆用量与线程数，页面 3 秒轮询的就是它 |
| GET | `/netty/commands` | 6 条命令的语法与说明（页面下拉框的来源） |
| POST | `/netty/probe` | `{server, command, timeoutMs}`，单发一条命令并返回 `connectMs` / `responseMs` / `elapsedMs` |
| POST | `/netty/broadcast` | `{server, message}`，往该服务器上**所有已连接**的 channel 写一行，返回 `sent` |
| POST | `/netty/lab/latency` | `{server, command, concurrency}`，并发打同一条命令，返回 totalMs / avg / min / max + 一段人话结论 |
| POST | `/netty/lab/bytebuf` | 真跑一遍 `Unpooled.buffer(8)` 的 7 步操作，返回每步的 readIndex / writeIndex / readableBytes / refCnt |
| GET | `/netty/lab/pipeline` | 两条服务器各自的 5 个 handler |

统一响应 `{"code":200,"msg":"ok","data":...,"service":"integrated-netty-service","timestamp":...}`。
**这个模块不依赖 `integrated-common`，所以不用 `ApiResult`，用的是控制器里手写的 `ok(data)`**——
保持"看这个模块不用先理解公共库"的独立性。

### 页面：`http://localhost:8088/netty`

`integrated-gateway/src/main/resources/static/netty.html`，单文件、100% 离线可打开
（`73649` 字节，`https?://` 出现 **0** 次，无 `<link>` / `<img>` / `<script src>`）。5 个视图：

1. **概览**——两条服务的连接数/峰值/命令数/进出流量，JVM 堆进度条，3 秒轮询；
2. **命令台**——选服务器、选命令（自动填语法模板）、回车发送，看响应原文与耗时，最近 20 条历史；
3. **延迟实验（核心）**——滑块选并发 1–32，先跑 blocking 再跑 offloaded，双横向柱对比 `totalMs`，
   **大号加速比 `N×`**，下面给出 avg/min/max 表和"为什么是这个数字"的结论文案；
4. **ByteBuf 实验室**——7 步逐步播放，双色 readIndex/writeIndex 进度条，`refCnt` 归 0 变红显示"已释放"；
5. **管线图**——竖向 handler 链，inbound 蓝色向下、outbound 琥珀向上。

### 实测数据（`workerThreads=2` / `businessThreads=4` / 命令 `SLOW 300`）

| 并发 | blocking 总耗时 | offloaded 总耗时 | 比值 | 说明 |
|---|---|---|---|---|
| 8 | 1297 ms（min 394） | 617 ms（min 315） | **2.1×** | blocking 只有 2 条 EventLoop，8 个请求分 4 轮 |
| 16 | 2418 ms（min 308） | 1217 ms（min 309） | **2.0×** | blocking 分 8 轮、offloaded 分 4 轮 |

比值稳定在 2× 而不是 4×，这不是 bug：`businessThreads / workerThreads = 4 / 2 = 2`。
把 `workerThreads` 调成 4，比值就会掉到 1×——这正好是**最好的练习**（见 `docs/LEARNING.md` 10.9 与练习 15）。

### 已经踩过并修掉的 4 个坑（都留着代码注释）

| 现象 | 根因 | 修法 |
|---|---|---|
| `/netty/state` 显示 `connections=1`，但 `broadcast` 返回 `sent=0`，socket 上收不到广播 | `ChannelGroup` **从来没有 `add` 过**，一直是空的；`stats` 里的连接数是另一套计数，所以 state 看着正常 | `CommandHandler.channelActive` 里 `channels.add(ctx.channel())`（关闭时 ChannelGroup 自己会移除，不用手工 remove） |
| 第一条 TCP 命令必然失败（`ERR:unknown command [﻿PING]`），后续命令都正常 | .NET `StreamWriter` 在流开头写 UTF-8 BOM（`EF BB BF`），`String.trim()` 只处理 ≤0x20，去不掉 `U+FEFF` | 协议层加 `stripBom(line)`：首字符是 `\uFEFF` 就 `substring(1)`。要求所有客户端都别写 BOM 不现实 |
| 延迟实验的数字对，但结论文案胡说（把 2 条 EventLoop 分担讲成"比完全串行快"） | 用 `max`（最后回来的请求，已含排队时间）当单条基准，`max × 轮次` 与实测差 4 倍 | 基准改用 **`min`**（没排队的那个请求 = 真实单条耗时），并显式区分 blocking/offloaded 的并行度上限 |
| 页面显示 `httpPort=8085` 但实际端口不对 | `System.getProperty("server.port")` 在端口来自 `application.yml` 时返回 null | 改 `@Value("${server.port:8085}") private int httpPort` |

### 启动顺序的一个坑

8085 先 LISTEN，但 **9098/9099 要等 `ApplicationReadyEvent` 才绑端口**
（TCP 服务器在 `@EventListener(ApplicationReadyEvent.class) startServers()` 里启动，
不用 `@PostConstruct`——那时 Nacos 还没注册完）。日志里看到
`Started NettyServiceApplication in 20.373 seconds` 之后才会出现
`[blocking] Netty TCP 服务已启动：port=9099 ...` / `[offloaded] ... port=9098 ...`。
所以**判断 Netty 服务是否就绪要探 9099，不能探 8085**。

---

## 十、目录

```
pom.xml                                 聚合 POM（6 个模块 + 1 公共库）
integrated-common/                      公共库：ApiResult、两级缓存、spring.factories
integrated-gateway/                     网关 8088 + static/index.html + static/rbac.html
  src/main/java/com/example/cloud/gateway/
  ├── GatewayApplication.java
  ├── HomeController.java（/ 与 /demo → /index.html；/rbac → /rbac.html）
  └── config/LoadBalancerWarmup.java（启动时预热 lb 子上下文，见第十一章）
integrated-yqt-service/                 一轻通 8081
  src/main/java/com/example/yqt/
  ├── YqtServiceApplication.java
  ├── bps/         BpsGateway + DemoBpsGateway（JDBC 版）
  ├── client/      YqtApiClient（两级缓存）+ YqtTokenService（Redis 共享）
  ├── config/      YqtProperties
  ├── service/     YqtTodoSyncService / YqtMessageSyncService
  ├── staff/       EmployeeDirectory + DemoEmployeeDirectory（JDBC 版）
  ├── support/     YqtTrace / HttpsTrust
  └── web/         DemoController / MockYqtGatewayController / MockCallLog
                   PageController / YqtCallbackController
  src/main/resources/db/schema-mysql.sql
integrated-masterdata-service/          主数据 8082
  src/main/java/com/example/yqt/masterdata/
  ├── MasterDataApplication.java
  ├── MasterData{Controller,DebugController,EmpService,OrgService,Receiver,Util}.java
  ├── model/       OrgRecord / EmployeeRecord / TenureRecord / EmpOrgRecord
  └── store/       MasterDataStore（JDBC 版）
  src/main/resources/db/schema-mysql.sql
integrated-ai-service/                  智能助手 8083
  src/main/java/com/example/cloud/ai/
  ├── AiServiceApplication.java
  ├── assistant/   AiAssistant（AiServices 动态代理的接口）
  ├── config/      AiConfig（模型/记忆/工具的装配）+ AiProperties
  ├── memory/      RedisChatMemoryStore（会话记忆落 Redis）
  ├── model/       MockChatModel（无网络可断言的假模型）
  │                ToolCallTextRecoveryModel（把写成文本的工具调用还原成真实调用）
  │                ToolCallNudgeModel（该查没查时强制重试一次，两次都不查则给兜底文案）
  ├── tool/        MasterDataTools（@Tool：查单位/员工/统计）
  └── web/         AiController（/ai/chat、/ai/tool、/ai/session）
integrated-auth-service/                权限服务 8084
  ├── AuthServiceApplication.java
  ├── config/      AuthConfig（BCryptPasswordEncoder）+ AuthProperties + WebConfig（挂拦截器）
  ├── model/       SessionUser / PermissionSet / RoleView / UserRecord / OrgNode / OrgTree
  │                RoleRecord / PermRecord
  ├── service/     AuthService（登录三道闸/改密）
  │                SessionService（Redis 会话 + 本地兜底）
  │                PermissionService（权限包两级缓存 + dataScope 摊平）
  │                UserService（分页/CRUD/数据权限过滤）
  │                OrgService（单位树 + ORG_PATH 前缀 + 环检测）
  │                RoleService（角色 CRUD + 权限分配）
  ├── store/       AuthStore（全工程 SQL 集中在这里）
  ├── support/     AuthInterceptor（token → 会话 → 权限包 → 注解校验）
  │                AuthContext（ThreadLocal 当前用户）
  │                RequiresPerm（any-of 权限码注解）+ ApiException + GlobalExceptionHandler
  └── web/         AuthController / UserController / OrgController
                   RoleController / PermController / StateController
  src/main/resources/db/schema-mysql.sql
integrated-netty-service/               Netty 学习服务 8085 + TCP 9098/9099
  src/main/java/com/example/cloud/netty/
  ├── NettyServiceApplication.java
  ├── config/      NettyProperties（两个 TCP 端口 / workerThreads=2 / businessThreads=4）
  ├── core/        NettyServer（NioEventLoopGroup + ServerBootstrap，9099 blocking、9098 offloaded）
  │                CommandHandler（@Sharable；businessExecutor 为 null 就在 EventLoop 上跑）
  │                NettyProbeClient（服务内部用的 Netty 客户端，单发一条命令测耗时）
  │                ServerStats（连接数/峰值/命令数/进出字节，峰值用 CAS 循环更新）
  ├── service/     NettyServerRegistry（ApplicationReadyEvent 时启两条 TCP 服务）
  │                LatencyLabService（并发实验：startGate 让所有线程同时起跑）
  │                ByteBufLabService（真跑一遍 Unpooled.buffer(8) 的 7 步操作）
  └── web/         NettyController（/netty/** 8 个接口，手写 ok() 不依赖 common）
```

原来的单体代码已归档到 `docs/legacy-monolith/src`，仅作对照保留；`pom.xml` 不再编译它。

---

## 十一、已知边界

- **`/portal/todo` 是 404，这是正常的**：这个地址是推给一轻通 OA 的**演示跳转链接**，
  原单体的 yqt 服务也没有这个控制器。网关有 `/portal/**` 的路由（保留原路径语义），
  但下游没有实现。
- 网关的 `LoadBalancer` 启动时会打一条 WARN，建议生产用 Caffeine 缓存实例列表。
  这是 Spring Cloud 的提示，不影响功能；本项目要接 Caffeine 需要给网关单独加依赖，
  为免 WebFlux 容器被 Servlet 依赖顶掉，暂不处理。
- 演示页 `<title>` 里的中文如果直接在终端 `curl` 会显示成乱码，那是终端编码问题，
  文件本身是 UTF-8，浏览器正常。
- **智能助手默认 `provider=mock`**，它不调用真实大模型，只是为了让「提示词拼装 / 会话记忆 /
  工具调用编排」这三件事可以在离线环境里被确定性验证。要看真实模型效果需要
  `ollama pull` 一个模型后把 `provider` 改成 `local`，或配上云端 api-key 改成 `cloud`。
- 智能助手只做了**对话 + 工具查询**，没有做 RAG（向量库）、流式输出、多轮工具并行调用。
  这三项在 0.35.0 都能做，但不属于"接入微服务"的最小闭环，留待后续按需扩展。
- **小参数模型（1.5B 级）的语义理解有限**。同一个问题换个说法就可能不通：
  「查询员工 P1」「查员工P1」「员工工号 P1 的信息」都能正确调工具，
  而「员工 P1 叫什么名字，在哪个单位？」「P1 是谁？」这类问法会被 `ToolCallNudgeModel`
  强制重试一次，重试仍不调工具时返回统一兜底文案（"抱歉，我暂时没能查到…"），
  不会给出编造的数据。这不是代码缺陷 —— 换成 7B 以上或云端模型即可。
- **兜底层能救的是"退化"，救不了"能力"**：`ToolCallTextRecoveryModel` 救"调用了但写成文本"，
  `ToolCallNudgeModel` 救"该调却没调"，但如果模型重试后仍然无法理解问题，
  最终结果就是那句兜底文案。设计上是宁可说"查不到"也不给假数据。

### 已处理：网关重启后首批请求偶发 500

**现象**：网关刚重启、第一批请求打进来时，偶尔有请求返回 500，日志里是

```
ERROR [reactor-http-nio-2] 500 Server Error for HTTP GET "/demo/api/state"
java.lang.IllegalStateException: block()/blockFirst()/blockLast() are blocking,
  which is not supported in thread reactor-http-nio-2
  at ...WeightCalculatorWebFilter.lambda$onApplicationEvent$0(WeightCalculatorWebFilter.java:133)
  at ...NamedContextFactory.createContext(NamedContextFactory.java:155)
  at ...ReactiveLoadBalancerClientFilter.filter(ReactiveLoadBalancerClientFilter.java:114)
```

**原因**：Spring Cloud Gateway 3.1.x 里，某个 `lb://` 服务的负载均衡子上下文是**懒创建**的
（第一次转发到它时才建）。创建完要发布 `ContextRefreshedEvent`，而 `WeightCalculatorWebFilter`
收到事件后在 `onApplicationEvent` 里调了 `Flux.blockLast()`。如果这个创建动作恰好发生在
Netty 的 `reactor-http-nio-*` 线程上（也就是第一个真实用户请求），Reactor 就抛
`IllegalStateException`。这是框架内部的执行顺序问题，不是本项目配置错。
演示页每 5 秒轮询 `/demo/api/state`，所以一旦重启网关，浏览器上就会冒一次红叉。

**修法**：`integrated-gateway/.../config/LoadBalancerWarmup.java`，实现 `SmartLifecycle`，
`getPhase() = Integer.MAX_VALUE - 2`（比 Web 服务器启动的 phase 更早），在**主线程**上遍历
`GatewayProperties.getRoutes()`，对每个 `lb://` 路由调
`loadBalancerClientFactory.getInstances(serviceId, ReactorServiceInstanceLoadBalancer.class)`，
把子上下文先建出来。主线程不是 reactor 线程，`blockLast()` 在这里合法；等真来请求时
上下文已经存在，走的是缓存分支，不再触发事件发布。启动日志会打：

```
INFO [main] c.e.c.g.config.LoadBalancerWarmup - [GW-WARMUP] 已预热负载均衡上下文：route=..., service=...
INFO [main] c.e.c.g.config.LoadBalancerWarmup - [GW-WARMUP] 预热结束：成功 7 个，失败 0 个。
```

**为什么不在 run.bat 里启动后 curl 一下预热**：那只是把 500 提前到脚本里，手工 `java -jar`
启动、或者外部监控抢在前面时照样会露出 500，进程内解决更彻底。

**验证**：清空网关日志 → 重启网关 → 端口一就绪立刻并发打 6 个 `/demo/api/state` →
6 个全部 200，`ERROR` 计数 0（修复前同样的操作会出现 `500 Server Error`）。
