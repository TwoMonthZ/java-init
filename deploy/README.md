# deploy —— 部署与运维脚本

> 本目录是 `microservice-lab` 的**部署资产**，与代码同仓库、同版本号提交。
>
> 「文档和代码分开维护」的下场是文档永远滞后。所以这里的原则是：
> **每个脚本自己就是文档**（头部注释写清「为什么这么写」），README 只做索引和踩坑汇总。

---

## 一、文件清单

| 文件 | 干什么 | 关键点 |
|---|---|---|
| `start-service.sh` | 后台启动服务并等待健康检查通过 | PID 文件 + 轮询 `/ops/health/ready`，起来就走，失败打印日志 |
| `stop-service.sh` | 优雅停机 | `kill -15` → 等 30s → 才 `kill -9`（降级时退出码 2） |
| `healthcheck.sh` | 三探针巡检 | live / ready / full 全 UP 才 `exit 0` |
| `log-rotate.sh` | 按天切分日志、保留 7 天 | `cp` + `: >` 原地截断，**绝不 `rm`** |
| `Dockerfile` | 多阶段构建镜像 | builder(jdk) → runtime(jre)，非 root，HEALTHCHECK，tini |
| `docker-compose.yml` | 一键起 mysql/redis/nacos + 2 个服务 | `depends_on: condition: service_healthy` |
| `README.md` | 本文件 | 踩坑汇总 |

---

## 二、目录约定

脚本默认从「自己所在目录的上一级」推导 `APP_HOME`，所以部署后的标准结构是：

```
/opt/app/
├── deploy/                 # 本目录（脚本）
│   ├── start-service.sh
│   ├── stop-service.sh
│   ├── healthcheck.sh
│   └── log-rotate.sh
├── lib/
│   └── lab-ops.jar         # mvn package 产物（finalName=lab-ops）
├── logs/                   # 日志 + heap dump，log-rotate.sh 的目标目录
│   ├── lab-ops.log
│   └── *.hprof
└── run/
    └── lab-ops.pid         # PID 文件
```

`logs/` 与 `run/` 不需要手工创建，`start-service.sh` 会 `mkdir -p`。

---

## 三、怎么用

### 3.1 裸机 / 虚拟机部署

```bash
# 1. 构建（在项目根）
mvn -DskipTests -pl lab/lab-ops -am package
# 产物：lab/lab-ops/target/lab-ops.jar

# 2. 摆放（假设发布到 /opt/app）
sudo mkdir -p /opt/app/{lib,deploy}
sudo cp lab/lab-ops/target/lab-ops.jar      /opt/app/lib/
sudo cp deploy/*.sh                          /opt/app/deploy/
sudo chmod +x /opt/app/deploy/*.sh

# 3. 启动（会自动等健康检查）
/opt/app/deploy/start-service.sh lab-ops prod

# 4. 巡检
/opt/app/deploy/healthcheck.sh 127.0.0.1:8189

# 5. 停止（优雅）
/opt/app/deploy/stop-service.sh lab-ops
```

**可覆盖的环境变量**（不设就用默认）：

| 变量 | 默认 | 说明 |
|---|---|---|
| `APP_HOME` | 脚本的上一级 | 部署根目录 |
| `JAR_PATH` | `$APP_HOME/lib/$APP_NAME.jar` | jar 位置 |
| `JAVA_OPTS` | `-Xms128m -Xmx256m -XX:+UseG1GC …` | JVM 参数 |
| `WAIT_SECONDS` | `90` | 启动最长等待 |
| `TIMEOUT` | `30` | 停机最长等待 |
| `KEEP_DAYS` | `7` | 日志保留天数 |
| `HEALTH_URL` | `http://127.0.0.1:8189/ops/health/ready` | 健康地址 |

### 3.2 crontab 定时任务

```cron
# 每天 0 点切日志
0 0 * * * /opt/app/deploy/log-rotate.sh >> /var/log/rotate.log 2>&1
# 每 5 分钟巡检一次，失败才输出（cron 只在有输出时发邮件）
*/5 * * * * /opt/app/deploy/healthcheck.sh > /dev/null || echo "lab-ops unhealthy at $(date)" | mail -s ALERT ops@example.com
```

### 3.3 Docker

```bash
cd deploy

# 只起依赖（开发时最常用：本地 IDE 跑业务代码，依赖用容器）
docker compose up -d mysql redis nacos

# 起全套
docker compose up -d

# 看状态（healthy 才是真的好了，Up 不代表能用）
docker compose ps

# 看日志
docker compose logs -f --tail=100 lab-ops

# 停机（数据保留）
docker compose down

# ★ 停机并删数据卷（MySQL/Redis/Nacos 数据全没，谨慎）
docker compose down -v
```

单独构建镜像：

```bash
# 注意上下文是项目根（Dockerfile 需要 COPY pom.xml 和两个模块）
cd ..
docker build -f deploy/Dockerfile -t microservice-lab/lab-ops:2.0.0 .

# 看镜像大小（对比单阶段构建）
docker images | grep lab-ops
```

---

## 四、踩坑汇总（都是真实会遇到的）

### 坑 1：`kill -9` 会让 Nacos 留下幽灵实例

`kill -9` 不给 JVM 任何清理机会，Nacos 客户端来不及发「注销」请求。
注册中心仍然认为该实例健康，网关继续把流量路由过来 → **502 / 连接超时**，
最长要等一个心跳周期（默认 15~30 秒）才被剔除。

**结论**：永远先 `kill -15`。本仓库的 `stop-service.sh` 就是这么写的，且把
「升级到 -9」当成异常情况（退出码 2）以便告警。

**配套建议**：生产开启 Spring Boot 的优雅停机

```yaml
server:
  shutdown: graceful
spring:
  lifecycle:
    timeout-per-shutdown-phase: 30s
```

### 坑 2：`rm` 日志文件，磁盘空间不释放

Linux 的 `rm` 只删目录项；只要还有进程持有 inode 句柄，空间就不回收。
典型现象：`df -h` 显示 100%，`du -sh` 加起来却很小，`lsof | grep deleted` 才看得到。

**结论**：用 `cp` + `: > file` 原地截断（本仓库 `log-rotate.sh` 的做法），
或者干脆用 logback 的 `SizeAndTimeBasedRollingPolicy` 让进程自己滚。

### 坑 3：`-Xmx256m` ≠ 进程只占 256MB

进程真实内存 = 堆(`-Xmx`) + Metaspace + 线程栈(每线程约 1MB) + 直接内存(NIO) + CodeCache + GC 结构。
256m 堆的应用，`docker stats` 里常见 450~550MB。

**结论**：容器 `memory limit` 要给到 `-Xmx` 的 **1.3~1.5 倍**。
按 256m 设 limit 必然被 OOMKilled（Java 进程被内核杀，堆 dump 都没有）。

10 个微服务 × 256m 堆 ≈ 4~5GB 真实占用，16GB 机器才够，还要留 OS/MySQL/Redis/Nacos。

### 坑 4：容器里的 `127.0.0.1` 不是宿主机

`application.yml` 里写 `127.0.0.1:6379`，本地跑没问题，一进容器就连不上——
容器有独立的 network namespace，`localhost` 指容器自己。

**结论**：容器环境必须用 compose 服务名（`redis:6379`、`nacos:8848`），
用环境变量覆盖（本仓库 `docker-compose.yml` 里 `SPRING_REDIS_HOST: redis`）。
Spring Boot 的「环境变量 > yml」优先级正好可以用：`SPRING_REDIS_HOST` 会被
relaxed binding 映射到 `spring.redis.host`。

### 坑 5：只映射 Nacos 的 8848 端口，客户端连不上

Nacos 2.x 增加了 **9848/9849 两个 gRPC 端口**。只开 8848 时，HTTP 控制台能打开、
服务也能注册，但客户端长连接失败，报 `client not connected` 或
`server is DOWN`，非常难查。

**结论**：8848 + 9848（+9849）三个端口一起映射。

### 坑 6：`depends_on` 不保证「依赖可用」

普通 `depends_on` 只保证容器**启动**了，MySQL 首次初始化要 20~40 秒，
业务先起来就连不上库直接退出。

**结论**：用 `depends_on: { mysql: { condition: service_healthy } }` + 目标服务配 `healthcheck`。
注意 `start_period` 要给足（MySQL 40s、Nacos 60s），否则启动中的服务会被误判 unhealthy。

**再进一步**：`depends_on` 只管启动那一刻。运行期间依赖挂了它不会做任何事，
运行时韧性要靠连接池重连 + 熔断重试 + readiness 探针。

### 坑 7：探针参数配反，导致无限重启

- `livenessProbe` 里查依赖 → Redis 抖动 → 10 个服务同时重启 → 雪崩
- `timeoutSeconds ≥ periodSeconds` → 探测重叠，行为不可预测
- 慢启动应用没配 `startupProbe` → 还没起来就被 liveness 杀掉 → 循环重启

**结论**：
- liveness 只查「进程活着」（本仓库 `/ops/health/live` 恒 UP）
- readiness 查依赖（`/ops/health/ready`）
- `timeoutSeconds < periodSeconds`，`failureThreshold × periodSeconds` 要大于最长 GC 停顿

### 坑 8：Docker 里 java 是 PID 1，`docker stop` 杀不掉

PID 1 进程对信号处理有特殊语义，加上 shell 形式 ENTRYPOINT 会多一层 `sh -c`，
SIGTERM 到不了 JVM，于是 `docker stop` 等 10 秒后强制 SIGKILL——优雅停机白配。

**结论**：用 `tini` 做 1 号进程 + **exec 形式**的 ENTRYPOINT（JSON 数组）。
本仓库 Dockerfile 两者都做了。

### 坑 9：镜像 700MB 起步

单阶段 `FROM maven` 会把 Maven、JDK、`.m2` 缓存全打进镜像。

**结论**：多阶段构建。builder 阶段编译，运行阶段只 `COPY --from=builder` 一个 jar。
本仓库最终镜像约 90MB。进一步优化：`java -Djarmode=layertools` 解压分层，
只改业务代码时推送量从 40MB 降到 2MB。

### 坑 10：`logback` 的日志时间和监控时间差 8 小时

容器默认 `TZ=UTC`。日志里 03:00 的事件，在 Grafana（北京时间）上是 11:00。

**结论**：`ENV TZ=Asia/Shanghai` + `-Duser.timezone=Asia/Shanghai`，
并在 logback pattern 里用 `%d{yyyy-MM-dd HH:mm:ss.SSS, Asia/Shanghai}` 双保险。

---

## 五、生产环境必须补的东西（本实验没做，但要知道）

| 项 | 为什么 |
|---|---|
| `server.shutdown: graceful` + `timeout-per-shutdown-phase` | 让在途请求处理完，是「零停机发布」的前提 |
| 发布前从 Nacos 主动下线（调 `/ops/offline` 或 `nacos` OpenAPI） | 先摘流量再停进程，比等心跳剔除快 15 秒 |
| `-Djava.security.egd=file:/dev/./urandom` | 容器熵池小，`SecureRandom` 初始化会阻塞几十秒 |
| `-XX:+UseContainerSupport`（JDK 8u191+） | 让 JVM 认 cgroup 的内存/CPU 限制，否则它看到的是宿主机 16GB |
| 日志走 stdout 交给 docker/Filebeat | 容器里写文件=写进可写层，重启就丢，且撑大容器 |
| `/ops/**` 只绑内网 / 管理端口 | 线程 dump 里可能带 SQL、URL、token 片段 |

---

## 六、相关代码

- 脚本读取的接口全部由 `lab-ops` 提供：
  - `/ops/health/live`、`/ops/health/ready`、`/ops/health` → `health/HealthController.java`
  - `/ops/runtime/thread-dump` → `runtime/RuntimeController.java`
  - `/ops/deploy/scripts`（**本目录的在线浏览接口**）→ `deploy/DeployController.java`
- 本目录的文件清单与用途，就定义在
  `lab/lab-ops/src/main/java/com/example/cloud/lab/ops/deploy/DeployDocService.java`
  的 `PURPOSES` 常量里——**加脚本要同时加白名单**，否则接口读不到（这是刻意的设计：
  强迫你意识到「哪些文件允许被读出去」是一个安全决策）。
