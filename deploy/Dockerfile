# =============================================================================
# Dockerfile —— 多阶段构建（multi-stage build）
#
# 【为什么要多阶段，不能一步到位】
#   单阶段写法（FROM maven → mvn package → java -jar）的问题是：镜像里同时有
#   Maven、完整的 JDK、本地仓库缓存（~/.m2）。一个 Spring Boot 应用的镜像能到
#   700MB~1.2GB。而真正运行只需要 JRE + 一个 40MB 的 jar。
#
#   多阶段把「构建环境」和「运行环境」彻底分开：
#     stage 1 (builder): maven:3.8-jdk-8   —— 有编译器等一切，最后整个丢弃
#     stage 2 (runtime): openjdk:8-jre-slim —— 只 COPY 一个 jar，最终 ~90MB
#   ★ 关键：只有 COPY --from=builder 声明的文件会进最终镜像，
#     Maven 和 .m2 缓存天然不会带进去。这就是多阶段最大的价值。
#
#   附带好处：
#     - 攻击面小（没有编译器、没有包管理器缓存）
#     - 拉取快（800MB → 90MB，发布从 3 分钟变 20 秒）
#     - 层缓存友好（源码变了才重跑编译，依赖层可复用）
#
# 【为什么要非 root 用户】
#   容器默认 root。一旦应用被 RCE（比如某个反序列化漏洞），攻击者就是容器里的 root；
#   虽然还有 namespace 隔离，但配合内核漏洞就能逃逸到宿主机。
#   建个普通用户是成本最低的一道防线。K8s 的 PodSecurityStandard 现在直接要求
#   runAsNonRoot: true，不符合的 Pod 会被拒绝创建。
#
# 【为什么 jar 解压后再启动（可选，这里没做）】
#   把 jar 用 layertools 解成 4 层（dependencies / snapshot / resources / application）
#   可以让「只改业务代码」的发布复用依赖层，镜像推送从 40MB 降到 2MB。
#   命令：java -Djarmode=layertools -jar app.jar extract
#   本实验为保持可读性没有做，但要知道这是生产标配。
# =============================================================================

# --------------------------- 阶段 1：构建 ---------------------------
FROM maven:3.8-jdk-8 AS builder

WORKDIR /build

# ★ 先只复制 pom，再下载依赖 —— 这是最重要的一行「缓存优化」。
#   Docker 按层缓存，只要 pom.xml 没变，这一层就直接命中缓存，
#   改代码时不用重新拉几百兆依赖。实测能把重复构建从 3 分钟降到 20 秒。
COPY pom.xml .
COPY platform/platform-common/pom.xml platform/platform-common/
COPY lab/lab-ops/pom.xml lab/lab-ops/
RUN mvn -B -q dependency:go-offline -pl lab/lab-ops -am || true
# `|| true`：go-offline 对某些插件会失败（它不认所有生命周期），
# 失败不影响后续构建（下一步会补齐），所以不让它中断镜像构建。

# 再复制源码。源码一变这一层就失效，但上面的依赖层还在缓存里。
COPY platform platform
COPY lab lab

# -DskipTests：测试在 CI 的「测试阶段」跑，不该占用镜像构建时间。
#   注意这是「分开跑」而不是「不跑」，别把两者混淆。
# -o 离线？构建镜像时联网可用，这里不强制离线；
#   如果 CI 环境无外网，需要配置 settings.xml 指向私服并加 -o。
RUN mvn -B -DskipTests -pl lab/lab-ops -am package

# --------------------------- 阶段 2：运行 ---------------------------
FROM openjdk:8-jre-slim

# 时区与编码：容器默认 UTC，日志时间会比北京时间差 8 小时，
# 排查时「日志时间和监控时间对不上」就是这么来的。
ENV TZ=Asia/Shanghai \
    LANG=C.UTF-8 \
    JAVA_OPTS="-Xms128m -Xmx256m -XX:+UseG1GC -XX:MaxGCPauseMillis=200 -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=/app/logs" \
    APP_HOME=/app

# curl 是 HEALTHCHECK 依赖的；tini 是 1 号进程（见 ENTRYPOINT 说明）
RUN apt-get update \
 && apt-get install -y --no-install-recommends curl tini \
 && rm -rf /var/lib/apt/lists/*
#  ★ rm -rf /var/lib/apt/lists/* 必须和 apt-get install 在同一条 RUN 里：
#  分开写会留下一个包含索引的层，镜像白胖 30MB。

WORKDIR ${APP_HOME}

# 建非 root 用户。UID/GID 固定，避免不同构建机上权限不一致。
RUN groupadd -g 1001 app \
 && useradd -u 1001 -g app -s /sbin/nologin -M app \
 && mkdir -p ${APP_HOME}/logs ${APP_HOME}/run \
 && chown -R app:app ${APP_HOME}

# 只从 builder 拿这一个 jar。★ 这一行就是「多阶段」的全部魔法：
# 其它东西（Maven、源码、.m2）都留在 stage 1，不会进最终镜像。
COPY --from=builder --chown=app:app /build/lab/lab-ops/target/lab-ops.jar ${APP_HOME}/app.jar

USER app

EXPOSE 8189

# HEALTHCHECK：docker ps 里会显示 (healthy)/(unhealthy)，
# docker-compose 的 depends_on: condition: service_healthy 也依赖它。
# ★ start-period 是给 Spring 冷启动留的宽限（30 秒内失败不计入 retries），
#   没有它的话「应用还在启动」会被误判成 unhealthy 然后被重启 —— 死循环。
# ★ timeout 必须小于 interval（见 healthcheck.sh 里的说明）。
HEALTHCHECK --interval=15s --timeout=5s --start-period=40s --retries=3 \
    CMD curl -sf -m 4 http://127.0.0.1:8189/ops/health/ready || exit 1
# 注意这里用 ready 而不是 live：容器「健康」应该表示「能接流量」。
# K8s 里则要分开配：livenessProbe→/ops/health/live，readinessProbe→/ops/health/ready。

# ★ 为什么用 tini 做 1 号进程：
#   java 进程作为 PID 1 时不注册 SIGTERM handler 到「转发给子进程」的角色，
#   而且不回收僵尸进程。用 tini 后 `docker stop` 发的 SIGTERM 能正确到达 JVM，
#   优雅停机才真的生效（否则 docker stop 等 10 秒后 SIGKILL，等于白配）。
#   exec 形式（JSON 数组）必须用，shell 形式会被 /bin/sh -c 包一层，信号到不了 java。
ENTRYPOINT ["/usr/bin/tini", "--"]

# 用 exec 形式 + sh -c 是为了让 $JAVA_OPTS 能展开（ENTRYPOINT 的 exec 形式不经过 shell）。
CMD ["sh", "-c", "exec java $JAVA_OPTS -Duser.timezone=$TZ -Dfile.encoding=UTF-8 -jar ${APP_HOME}/app.jar --spring.profiles.active=${SPRING_PROFILES_ACTIVE:-prod}"]
