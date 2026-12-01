#!/usr/bin/env bash
# =============================================================================
# log-rotate.sh —— 按天切分日志，保留 7 天
#
# 【为什么必须切日志】不切的后果不是「文件变大」这么温和：
#   1. 磁盘写满 → 所有服务一起挂（日志把 /var 撑爆，MySQL 也写不进去）。
#      这是最常见的「一个人写错，全公司加班」事故。
#   2. cat/grep 一个 20GB 的文件要几分钟，排查时根本打不开。
#   3. 出事后想定位「昨天 14:00 那次」必须能按时间切，全在一个文件里没法切。
#
# 【为什么不用 `rm app.log` 而是 `: > app.log`（这一点 90% 的脚本写错了）】
#   Linux 的文件是「inode + 引用计数」：java 进程持有的是 inode 的句柄，
#   rm 只是删掉目录项，inode 仍然被进程引用，磁盘空间**不会释放**。
#   于是你会看到：日志文件删了、df 还是 100%、只有重启进程才恢复。
#   这叫 deleted-but-open 泄漏。
#
#   正确做法两种：
#     a) 复制走 → 原地截断：cp app.log app.log.2026-01-01 && : > app.log
#        `: > file` 是「以写方式打开并截断到 0 字节」，inode 不变，
#        java 的文件句柄仍然有效，只是 offset 归零（如果 java 用的是追加模式，会接着写）。
#        注意：如果 java 用的是非追加模式且自己维护 offset，可能出现「空洞文件」。
#        所以更稳的是 (b)。
#     b) 通知进程重新打开：(a) + kill -USR1 或调用 logback 的滚动（推荐用 logback 的
#        SizeAndTimeBasedRollingPolicy 在进程内切，logrotate 只负责删旧的）。
#     c) 生产首选：直接让 logback 自己滚（rollingPolicy + maxHistory=7），
#        根本不需要这个脚本。本脚本适用于「日志已经被 nohup 重定向到固定文件」的场景
#        （也就是 start-service.sh 的 `> app.log 2>&1` 那种）。
#
# 用法：
#   ./log-rotate.sh                 # 处理 $APP_HOME/logs 下所有 *.log
#   ./log-rotate.sh /opt/app/logs   # 指定目录
#   建议 crontab：0 0 * * * /opt/app/deploy/log-rotate.sh >> /var/log/rotate.log 2>&1
# =============================================================================

set -uo pipefail

APP_HOME="${APP_HOME:-$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)}"
LOG_DIR="${1:-${LOG_DIR:-${APP_HOME}/logs}}"
KEEP_DAYS="${KEEP_DAYS:-7}"
TODAY="$(date '+%Y-%m-%d')"
STAMP="$(date '+%Y-%m-%d %H:%M:%S')"

log() { echo "[${STAMP}] $*"; }

[ -d "$LOG_DIR" ] || { log "日志目录不存在: $LOG_DIR"; exit 0; }
# 防止 KEEP_DAYS 被误设成空/0 导致删光所有日志
case "$KEEP_DAYS" in
  ''|*[!0-9]*) log "KEEP_DAYS 非法: ${KEEP_DAYS}，回退为 7"; KEEP_DAYS=7 ;;
esac
[ "$KEEP_DAYS" -lt 1 ] && { log "KEEP_DAYS < 1，回退为 7"; KEEP_DAYS=7; }

log "开始切分 ${LOG_DIR}（保留 ${KEEP_DAYS} 天）"

# 用 glob 而不是 find -exec，因为要原地截断，需要知道确切文件名
shopt -s nullglob
for f in "$LOG_DIR"/*.log; do
  [ -f "$f" ] || continue

  SIZE="$(stat -c '%s' "$f" 2>/dev/null || echo 0)"
  # 小于 1KB 的空日志不切，否则会产生一堆没内容的归档文件
  if [ "$SIZE" -lt 1024 ]; then
    log "  跳过 $(basename "$f")（${SIZE}B < 1KB）"
    continue
  fi

  # 目标文件名带上日期。如果今天已经切过一次（比如手工跑了两次），
  # 用 -1 -2 后缀避免覆盖 —— 覆盖归档日志等于丢证据。
  DEST="${f}.${TODAY}"
  N=1
  while [ -e "$DEST" ]; do
    DEST="${f}.${TODAY}.${N}"
    N=$((N + 1))
  done

  # cp 而不是 mv：mv 会让 java 的句柄指向旧 inode，等于「进程继续写一个看不见的文件」。
  # cp 复制内容，原文件原地截断，句柄永远有效。
  if cp -p "$f" "$DEST" 2>/dev/null; then
    : > "$f"     # ★ 原地截断，不是 rm！见文件头注释
    log "  ✓ $(basename "$f") → $(basename "$DEST")（${SIZE}B）"
  else
    log "  ✗ $(basename "$f") 复制失败，跳过（不做截断，避免丢日志）"
  fi
done

# ---------- 清理过期 ----------
log "清理 ${KEEP_DAYS} 天前的归档"
DELETED=0
while IFS= read -r old; do
  [ -n "$old" ] || continue
  if rm -f "$old" 2>/dev/null; then
    log "  - 删除 $(basename "$old")"
    DELETED=$((DELETED + 1))
  fi
done < <(find "$LOG_DIR" -maxdepth 1 -type f -name '*.log.*' -mtime "+${KEEP_DAYS}" 2>/dev/null)

# 顺带清理 OOM 堆转储：hprof 动辄几百 MB，比日志危险得多。
# 注意：hprof 是排查 OOM 的关键证据，删之前应当先转存到对象存储。
# 这里保留 7 天，超过就删（不然一次事故能把磁盘塞满）。
for h in $(find "$LOG_DIR" -maxdepth 1 -type f -name '*.hprof' -mtime "+${KEEP_DAYS}" 2>/dev/null); do
  sz="$(du -h "$h" 2>/dev/null | cut -f1)"
  rm -f "$h" && log "  - 删除堆转储 $(basename "$h")（${sz}）"
  DELETED=$((DELETED + 1))
done

TOTAL="$(du -sh "$LOG_DIR" 2>/dev/null | cut -f1)"
log "✅ 完成：清理 ${DELETED} 个文件，当前日志目录占用 ${TOTAL}"
