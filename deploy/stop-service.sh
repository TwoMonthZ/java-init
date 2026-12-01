#!/usr/bin/env bash
# =============================================================================
# stop-service.sh —— 优雅停机：先 kill -15，等 30 秒，实在不退才 kill -9
#
# 【本脚本最重要的一个知识点】为什么必须是 -15（SIGTERM）而不是 -9（SIGKILL）？
#
#   SIGTERM 是「请你退出」，JVM 收到后会：
#     1. 触发 Spring 的 ContextClosedEvent
#     2. 调用所有 @PreDestroy / DisposableBean.destroy()
#     3. 关闭内嵌 Tomcat：停止接受新连接，等在途请求处理完（Graceful Shutdown）
#     4. 调用 Nacos 的 DeregisterInstance，把自己从注册中心摘掉
#     5. flush 日志缓冲、关闭连接池
#
#   SIGKILL 是「内核直接杀」，上面 5 步一步都不会执行。后果：
#     ✗ Nacos 里留下幽灵实例：服务明明死了，注册中心还以为它健康，
#       网关继续把流量路由过去 → 502/超时。Nacos 的临时实例靠心跳剔除，
#       最长要等 15~30 秒，这期间的请求全废。
#     ✗ 在途请求被硬切，客户端收到 connection reset（比 500 还糟，
#       因为 500 至少是完整响应，reset 会让上游的熔断器记一次失败）
#     ✗ 日志缓冲区丢数据 —— 恰恰是「为什么挂」的现场丢了
#     ✗ 连接池里的 TCP 连接没关，服务端要等 keepalive 超时才回收
#
#   所以：-9 只应该出现在「-15 不管用」之后的最后手段，而且必须留下告警。
#   本脚本把 -9 当作「发生了异常」来对待，退出码是 2 而不是 0。
#
# 用法：./stop-service.sh [appName]
#       TIMEOUT=60 ./stop-service.sh lab-ops     # 改等待秒数
# =============================================================================

set -uo pipefail
# 注意这里没有 set -e：停机流程里「进程已经不在了」是正常情况，
# 不应该让脚本中途退出。所有可能失败的命令都显式处理。

APP_NAME="${1:-${APP_NAME:-lab-ops}}"
APP_HOME="${APP_HOME:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)}"
PID_DIR="${PID_DIR:-${APP_HOME}/run}"
PID_FILE="${PID_DIR}/${APP_NAME}.pid"
TIMEOUT="${TIMEOUT:-30}"
HEALTH_URL="${HEALTH_URL:-http://127.0.0.1:8189/ops/health/ready}"

log() { echo "[$(date '+%Y-%m-%d %H:%M:%S')] $*"; }

if [ ! -f "$PID_FILE" ]; then
  # 没有 PID 文件不代表没在跑（可能被手工启动过）。这种情况不要 pkill -f java，
  # 那会误杀整机所有 java。只提示，让人自己确认。
  log "PID 文件不存在: $PID_FILE"
  log "如果服务确实在跑，说明它是手工启动的（没有 PID 文件），请用 ps -ef | grep ${APP_NAME} 确认后手工处理"
  exit 0
fi

PID="$(cat "$PID_FILE" 2>/dev/null || true)"
if [ -z "${PID}" ]; then
  log "PID 文件为空，直接清理"
  rm -f "$PID_FILE"
  exit 0
fi

if ! kill -0 "$PID" 2>/dev/null; then
  log "进程 ${PID} 已不存在，清理 PID 文件"
  rm -f "$PID_FILE"
  exit 0
fi

# ---------- 1. 从注册中心摘流量（可选，但推荐） ----------
# 更优雅的做法是调用一个 /ops/offline 接口主动把实例标记为不健康，
# 让网关先停止路由，等几秒再 kill。这里用健康探针无法反向操作，
# 所以跳过这步 —— 但要知道：真实项目应该做，这是「零停机发布」的关键。
log "停止 ${APP_NAME} (pid=${PID})，发送 SIGTERM ..."

# ---------- 2. 发 SIGTERM ----------
kill -15 "$PID" 2>/dev/null || {
  log "发送 SIGTERM 失败（进程可能刚退出）"
  rm -f "$PID_FILE"
  exit 0
}

# ---------- 3. 等待退出 ----------
WAITED=0
while kill -0 "$PID" 2>/dev/null; do
  if [ "$WAITED" -ge "$TIMEOUT" ]; then
    log "⚠️  ${TIMEOUT}s 内未退出，升级为 SIGKILL（这是异常情况，请检查是否有线程卡住/请求未完成）" >&2
    log "   升级前抓一份线程栈留证据：jstack ${PID} > /tmp/${APP_NAME}.jstack.$(date +%s).txt" >&2
    kill -9 "$PID" 2>/dev/null || true
    sleep 1
    rm -f "$PID_FILE"
    # 退出码 2 = 「降级停机」，监控可以据此告警
    exit 2
  fi
  sleep 1
  WAITED=$((WAITED + 1))
  # 每 5 秒打一次进度，避免长时间的静默让人以为脚本挂了
  if [ $((WAITED % 5)) -eq 0 ]; then
    log "  等待中 ... ${WAITED}s"
  fi
done

rm -f "$PID_FILE"
log "✅ ${APP_NAME} 已优雅退出（耗时 ${WAITED}s）"
exit 0
