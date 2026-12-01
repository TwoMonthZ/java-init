#!/usr/bin/env bash
# =============================================================================
# healthcheck.sh —— 一次巡检三个探针，全部 UP 才 exit 0
#
# 【为什么这个脚本要区分 live 和 ready】
#   K8s 有三种探针，搞错任何一种都会出事：
#
#   livenessProbe（存活）
#     问的是「进程还活着吗」。失败 → kubelet 重启容器。
#     ★ 绝不能把依赖（Redis/MySQL/Nacos）的健康放进 liveness！★
#       否则 Redis 抖动 10 秒 → 13 个服务同时被重启 → Redis 压力更大 → 雪崩。
#       这就是所谓的「级联重启」，是 K8s 上最经典的自伤。
#
#   readinessProbe（就绪）
#     问的是「现在能接流量吗」。失败 → 从 Service 的 Endpoints 里摘掉，
#     但不重启。依赖挂了放这里才对：摘掉流量，等依赖恢复，容器还在。
#
#   startupProbe（启动）
#     问的是「启动完了吗」。在它成功之前，liveness/readiness 都不生效。
#     解决「慢启动应用被 liveness 杀掉」的问题（Spring 冷启动 60s +
#     liveness initialDelaySeconds 30s = 永远起不来，无限重启）。
#
#   ★ 时间参数关系：timeoutSeconds 必须 < periodSeconds，
#     否则这一次探测还没超时，下一次已经开始了，行为会变得不可预测。
#     例：timeoutSeconds=3, periodSeconds=10, failureThreshold=3
#         → 最长 30 秒判定失败，这个窗口要大于 GC 停顿和应用的最长卡顿。
#
# 用法：
#    ./healthcheck.sh                 # 检查本机 lab-ops
#    ./healthcheck.sh 10.1.2.3:8189   # 检查远端
#    退出码：0 全部 UP / 1 有 DOWN / 2 连不上
# =============================================================================

set -uo pipefail

TARGET="${1:-${TARGET:-127.0.0.1:8189}}"
BASE="http://${TARGET}"
TIMEOUT="${TIMEOUT:-5}"     # 单次 curl 超时，对应 k8s 的 timeoutSeconds
RETRIES="${RETRIES:-2}"     # 失败重试次数：偶发网络抖动不该触发告警

log() { echo "[$(date '+%Y-%m-%d %H:%M:%S')] $*"; }

# 取一个探测点，返回 0=UP / 1=DOWN / 2=连不上
# 这里刻意不依赖 jq：服务器上不一定装了，用 grep 判断 "status":"UP" 足够
probe() {
  local path="$1"
  local label="$2"
  local out http

  for attempt in $(seq 1 "$RETRIES"); do
    # -w 输出 HTTP 状态码，用它区分「服务答了但说 DOWN」和「压根连不上」
    out="$(curl -s -m "$TIMEOUT" -w '\n%{http_code}' "${BASE}${path}" 2>/dev/null)"
    http="$(echo "$out" | tail -n 1)"
    body="$(echo "$out" | sed '$d')"

    if [ "$http" = "000" ] || [ -z "$http" ]; then
      # 000 是 curl 连不上的约定返回值
      [ "$attempt" -lt "$RETRIES" ] && { sleep 1; continue; }
      log "✗ ${label} 连接失败 (${BASE}${path})"
      return 2
    fi

    # 503 是 readiness DOWN 时的正确响应码（见 HealthController），
    # 所以不能只看状态码，还要看 body 里的 status 字段
    if echo "$body" | grep -q '"status":"UP"'; then
      log "✓ ${label} UP (http=${http})"
      return 0
    else
      log "✗ ${label} NOT UP (http=${http}) body=${body:0:200}"
      return 1
    fi
  done
  return 2
}

log "巡检 ${BASE}"
RC=0

probe "/ops/health/live"  "liveness " || RC=1
probe "/ops/health/ready" "readiness" || RC=1
probe "/ops/health"       "full     " || RC=1

if [ "$RC" -eq 0 ]; then
  log "✅ 全部探针 UP"
  exit 0
else
  log "❌ 有探针未通过，退出码 1"
  exit 1
fi
