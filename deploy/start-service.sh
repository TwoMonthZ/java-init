#!/usr/bin/env bash
# =============================================================================
# start-service.sh —— 后台启动一个 Spring Boot 服务，并且「等到它真的健康」才返回 0
#
# 为什么要把启动写成一个脚本，而不是在流水线里直接写 nohup java -jar：
#   1. PID 文件。没有 PID 文件，stop 脚本就只能 pkill -f java —— 那条命令会
#      干掉机器上所有 java 进程（Jenkins、Nacos、ZooKeeper 全没），是真实事故。
#   2. 健康等待。`java -jar ... &` 之后进程立刻存在，但 Spring 还要 20 秒才起来。
#      流水线里紧接着跑接口测试必然失败，然后大家开始加 sleep 60 —— 于是发布变慢。
#      正确做法是轮询 /ops/health/ready，起来就走，没起来就报错。
#   3. 启动失败要留下证据。启动脚本负责把前 50 行日志打出来，否则
#      「服务没起来」这句话对排查毫无帮助。
#
# 用法：
#   ./start-service.sh                                  # 用默认参数启动 lab-ops
#   ./start-service.sh lab-gateway prod                 # 指定应用名与 profile
#   APP_NAME=lab-ops PROFILE=dev ./start-service.sh
# =============================================================================

set -euo pipefail
# -e 有错就退出；-u 用未定义变量就报错（防止拼错变量名却静默为空）；
# -o pipefail 管道里任一环节失败都算失败（否则 `java ... | tee` 的失败会被 tee 吃掉）

# ---------- 可通过环境变量覆盖的配置 ----------
APP_NAME="${1:-${APP_NAME:-lab-ops}}"
PROFILE="${2:-${PROFILE:-dev}}"

# 部署根目录：脚本放在 <APP_HOME>/deploy/ 下，所以默认取上一级
APP_HOME="${APP_HOME:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)}"
JAR_PATH="${JAR_PATH:-${APP_HOME}/lib/${APP_NAME}.jar}"
LOG_DIR="${LOG_DIR:-${APP_HOME}/logs}"
PID_DIR="${PID_DIR:-${APP_HOME}/run}"
PID_FILE="${PID_DIR}/${APP_NAME}.pid"
LOG_FILE="${LOG_DIR}/${APP_NAME}.log"

# -Xmx256m：本机 16GB 要跑 10 个微服务，每个 256m 是上限（真实占用约 400~500MB）。
# 注意：堆只是进程内存的一部分，容器的 memory limit 必须给到 -Xmx 的 1.5 倍左右，
# 否则 JVM 还没 OOM，容器先 OOMKilled 了。
JAVA_OPTS="${JAVA_OPTS:--Xms128m -Xmx256m -XX:+UseG1GC -XX:MaxGCPauseMillis=200}"
# MetaspaceSize 默认无上限会一直涨；MaxMetaspaceSize 设了才有上限，建议 256m。
JAVA_OPTS="${JAVA_OPTS} -XX:MetaspaceSize=96m -XX:MaxMetaspaceSize=256m"
# OOM 时自动 dump 堆，不然事后只能靠猜
JAVA_OPTS="${JAVA_OPTS} -XX:+HeapDumpOnOutOfMemoryError -XX:HeapDumpPath=${LOG_DIR}"
# 统一时区与编码：容器里默认 UTC + POSIX，日志时间会对不上北京时间
JAVA_OPTS="${JAVA_OPTS} -Duser.timezone=Asia/Shanghai -Dfile.encoding=UTF-8"

JAVA_BIN="${JAVA_BIN:-java}"
SPRING_ARGS="--spring.profiles.active=${PROFILE}"

HEALTH_URL="${HEALTH_URL:-http://127.0.0.1:8189/ops/health/ready}"
WAIT_SECONDS="${WAIT_SECONDS:-90}"

log() { echo "[$(date '+%Y-%m-%d %H:%M:%S')] $*"; }
die() { log "ERROR: $*" >&2; exit 1; }

# ---------- 前置检查 ----------
[ -f "$JAR_PATH" ] || die "jar 不存在: $JAR_PATH（先跑 mvn package）"
command -v "$JAVA_BIN" >/dev/null 2>&1 || die "找不到 java: $JAVA_BIN（检查 JAVA_HOME / PATH）"

mkdir -p "$LOG_DIR" "$PID_DIR"

# ---------- 幂等：已经在跑就别再起第二个 ----------
# 为什么必须做：重复发布同一个服务是最高频的运维误操作。
# 两个进程抢同一个端口，第二个起不来还留一堆日志，人以为是「启动失败」，
# 实际是「已经在跑」。这里先探测 PID 文件 + 进程是否真活着。
if [ -f "$PID_FILE" ]; then
  OLD_PID="$(cat "$PID_FILE" 2>/dev/null || true)"
  if [ -n "${OLD_PID}" ] && kill -0 "$OLD_PID" 2>/dev/null; then
    die "${APP_NAME} 已在运行 (pid=${OLD_PID})，如需重启请先执行 ./stop-service.sh"
  else
    # PID 文件存在但进程已死 = 上次非正常退出留下的僵尸 PID 文件，直接清理
    log "清理残留 PID 文件 (pid=${OLD_PID:-empty} 已不存在)"
    rm -f "$PID_FILE"
  fi
fi

# ---------- 启动 ----------
log "启动 ${APP_NAME} profile=${PROFILE}"
log "  jar    : ${JAR_PATH}"
log "  日志   : ${LOG_FILE}"
log "  JVM    : ${JAVA_OPTS}"

# nohup：忽略 SIGHUP，这样 SSH 断开不会带走进程。
# > log 2>&1：stdout 与 stderr 合并进同一个文件（顺序才不乱）。
# < /dev/null：把 stdin 接到 /dev/null，否则后台进程可能一直挂着终端，
#              用 & 后台化时这会让人误以为「命令没返回」。
# $! 是最后启动的后台进程 PID —— 这就是 PID 文件的来源。
nohup "$JAVA_BIN" $JAVA_OPTS -jar "$JAR_PATH" $SPRING_ARGS \
  > "$LOG_FILE" 2>&1 < /dev/null &

NEW_PID=$!
echo "$NEW_PID" > "$PID_FILE"
log "已拉起进程 pid=${NEW_PID}，写入 ${PID_FILE}"

# ---------- 等健康 ----------
# 轮询 ready 探针而不是 sleep：起来了就走（通常 15~25s），没起来就带着日志失败。
START_TS=$(date +%s)
while true; do
  # 先确认进程还活着：JVM 启动参数写错会立刻退出，
  # 这时候干等 90 秒健康检查毫无意义，应该马上报错。
  if ! kill -0 "$NEW_PID" 2>/dev/null; then
    log "进程已退出，最近 50 行日志：" >&2
    tail -n 50 "$LOG_FILE" >&2 || true
    rm -f "$PID_FILE"
    die "启动失败（进程退出）。常见原因：端口被占、profile 配置缺项、jar 与 JDK 版本不匹配"
  fi

  if command -v curl >/dev/null 2>&1; then
    # -s 静默 -f HTTP 错误返回非 0 -m 5 最多 5 秒
    if curl -sf -m 5 "$HEALTH_URL" > /dev/null 2>&1; then
      ELAPSED=$(( $(date +%s) - START_TS ))
      log "✅ ${APP_NAME} 就绪 (pid=${NEW_PID}, 耗时 ${ELAPSED}s)"
      exit 0
    fi
  else
    # 没 curl 时退化为「端口探测」，精度差但至少能等到
    if (exec 3<>"/dev/tcp/127.0.0.1/8189") 2>/dev/null; then
      log "✅ 端口已监听（无 curl，未校验健康状态）"
      exit 0
    fi
  fi

  if [ $(( $(date +%s) - START_TS )) -ge "$WAIT_SECONDS" ]; then
    log "❌ ${WAIT_SECONDS}s 内未就绪，最近 80 行日志：" >&2
    tail -n 80 "$LOG_FILE" >&2 || true
    log "进程仍在运行 (pid=${NEW_PID})，请人工确认后执行 ./stop-service.sh" >&2
    exit 1
  fi
  sleep 2
done
