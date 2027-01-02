#!/system/bin/sh
# housekeeping: keepalive + log-rotate + rotation-guard
# Merged 阶段3 (2026-12-30): one file, subcommand dispatch;
# old filenames remain as thin shims for runtime compat.


hk_keepalive() {
# phonebridge keepalive: anti-kill combo for Aura + aura-notify.
# Runs at boot from service.sh (background) and is idempotent.
# HyperOS: priv-app identity alone does not stop powerkeeper kills;
# this sets every layer root can reach and logs readbacks.
[ "$1" = "--force" ] || [ ! -f /data/adb/modules/phonebridge/disable ] || exit 0
case "${1:-}" in ''|--force) ;; *) echo "usage: $0 [--force]" >&2; exit 2 ;; esac
LOG=/data/adb/phonebridge/keepalive.log
mkdir -p /data/adb/phonebridge 2>/dev/null
LOCK=/data/adb/phonebridge/.keepalive.lock
if ! mkdir "$LOCK" 2>/dev/null; then
  OWNER=$(cat "$LOCK/pid" 2>/dev/null)
  case "$OWNER" in ''|*[!0-9]*) OWNER="" ;; esac
  if [ -n "$OWNER" ] && kill -0 "$OWNER" 2>/dev/null \
     && grep -qaE 'housekeeping.sh keepalive|keepalive.sh' "/proc/$OWNER/cmdline" 2>/dev/null; then exit 0; fi
  mv "$LOCK" "$LOCK.stale.$$" 2>/dev/null || exit 0
  rm -rf "$LOCK.stale.$$"; mkdir "$LOCK" 2>/dev/null || exit 0
fi
echo $$ > "$LOCK/pid"
trap 'rm -rf "$LOCK"' EXIT
{
echo "== keepalive $(date '+%F %T')"
for p in com.facebook.aura com.phonebridge.auranotify; do
  if ! pm path "$p" >/dev/null 2>&1; then
    echo "-- $p NOT INSTALLED, skipped"; continue
  fi
  # Doze / battery-optimization whitelist (ignore battery optimizations)
  timeout 10 dumpsys deviceidle whitelist +$p >/dev/null 2>&1
  # Background run appops
  timeout 10 appops set $p RUN_IN_BACKGROUND allow 2>/dev/null
  timeout 10 appops set $p RUN_ANY_IN_BACKGROUND allow 2>/dev/null
  timeout 10 appops set $p WAKE_LOCK allow 2>/dev/null
  # MIUI/HyperOS custom ops: 10008 autostart, 10017/10018 background-start family
  timeout 10 appops set $p 10008 allow 2>/dev/null
  timeout 10 appops set $p 10017 allow 2>/dev/null
  timeout 10 appops set $p 10018 allow 2>/dev/null
  # App standby bucket -> active (5)
  timeout 10 am set-standby-bucket $p active 2>/dev/null
  # Readback
  echo "-- $p"
  timeout 10 dumpsys deviceidle whitelist | grep "$p" || echo "idle:NOT-WHITELISTED"
  echo "bucket=$(timeout 10 am get-standby-bucket $p 2>/dev/null)"
  timeout 10 appops get $p RUN_IN_BACKGROUND 2>&1 | head -1
  timeout 10 appops get $p RUN_ANY_IN_BACKGROUND 2>&1 | head -1
  timeout 10 appops get $p 2>&1 | grep -E "MIUIOP\(10008\)|MIUIOP\(10017\)|MIUIOP\(10018\)"
done
echo "== keepalive done"
} >> "$LOG" 2>&1
# Log bounding is log-rotate.sh only (watchdog-triggered).
tail -30 "$LOG"
}


hk_log_rotate() {
# Log rotator for append-only shell/daemon logs (service watchdog
# triggers it). copytruncate: writers hold O_APPEND fds, mv would
# strand them on the old inode.
# Single responsibility per log -- do NOT add back:
#   audit.log   -> pbdaemon rotatingWriter (4MiB, keeps .1)
#   pbroute.log -> pbroute rotatingWriter (1MiB, keeps .1)
# Those writers rename+reopen themselves; copytruncating under them
# raced their size accounting and double-rotated (lost lines /
# .1 overwritten early). Everything listed below has no writer-side
# rotation, so this script is its only rotator.
LOCK=/data/adb/phonebridge/.log-rotate.lock
mkdir -p /data/adb/phonebridge 2>/dev/null
if ! mkdir "$LOCK" 2>/dev/null; then
  OWNER=$(cat "$LOCK/pid" 2>/dev/null)
  case "$OWNER" in ''|*[!0-9]*) OWNER="" ;; esac
  # Owner alive AND really log-rotate: skip. Dead/recycled owner or
  # legacy pid-less lock older than 120s: steal, else rotation would
  # be disabled forever by one SIGKILL/power loss.
  if [ -n "$OWNER" ] && kill -0 "$OWNER" 2>/dev/null \
     && grep -qaE 'housekeeping.sh log-rotate|log-rotate' "/proc/$OWNER/cmdline" 2>/dev/null; then exit 0; fi
  if [ -z "$OWNER" ] && [ -z "$(find "$LOCK" -maxdepth 0 -mmin +2 2>/dev/null)" ]; then exit 0; fi
  mv "$LOCK" "$LOCK.stale.$$" 2>/dev/null || exit 0
  rm -rf "$LOCK.stale.$$"; mkdir "$LOCK" 2>/dev/null || exit 0
fi
echo $$ > "$LOCK/pid"
trap 'rm -rf "$LOCK"' EXIT
rotate() { # file cap keep
  [ -f "$1" ] || return 0
  S=$(stat -c %s "$1" 2>/dev/null || echo 0)
  case "$S" in ''|*[!0-9]*) return 0 ;; esac
  if [ "$S" -gt "$2" ]; then
    # tail -n +2 drops the partial first line/UTF-8 sequence.
    tail -c "$3" "$1" 2>/dev/null | tail -n +2 > "$1.rt.$$" \
      && cat "$1.rt.$$" > "$1"
    rm -f "$1.rt.$$"
  fi
}
for L in vdhelper.log daemon.log; do
  rotate "/data/adb/phonebridge/$L" 1048576 262144
done
for L in tailscale/tailscaled.log tailscale/direct.log \
    pb-route-guard.log clash-direct-guard.log \
    ggat-update.log apk-install.log keepalive.log uninstall.log; do
  rotate "/data/adb/phonebridge/$L" 2097152 524288
done
}


hk_rotation_guard() {
# rotation-guard.sh - 2026-12-29 定版
# 现象: 重启后自动旋转被自动打开 (accelerometer_rotation 变 1), 原因未定
# 嫌疑: HyperOS4 开机重置旋转策略 / CustoMIUIzer allrotations hook (署名同为 android)
# 守卫: service.d 开机后监控 RG_SECONDS 秒 (默认 900), 每 2 秒读一次;
#       发现变 1 先记录证据 (时间/uptime/写入署名/logcat 旋转行/最近启动进程),
#       再强制写回 0 (含 _inner)。窗口外不再干预, 手动开启不受影响。
# 日志: /data/adb/rotation-guard.log
# 挂载: phonebridge 模块包内, service.sh 开机原子安装到
#       /data/adb/service.d/rotation-guard.sh 并拉起; uninstall 删除。
[ -f /data/adb/modules/phonebridge/disable ] && exit 0

LOG=/data/adb/rotation-guard.log
WINDOW=${RG_SECONDS:-900}
# Single instance (2027-01-01 audit): service.d shim + service.sh
# each launch one per boot, so two guards polled settings every 2s
# for the whole 15min window (log shows paired starts/ends every
# boot). Same lock pattern as the guard; steal only stale locks.
# cmdline is NUL-separated: tr first, a space pattern never matches.
RG_LOCK=/data/adb/phonebridge/.rotation-guard.lock
mkdir -p /data/adb/phonebridge 2>/dev/null
if ! mkdir "$RG_LOCK" 2>/dev/null; then
  RG_OWNER=$(cat "$RG_LOCK/pid" 2>/dev/null)
  case "$RG_OWNER" in ''|*[!0-9]*) RG_OWNER="" ;; esac
  if [ -n "$RG_OWNER" ] && kill -0 "$RG_OWNER" 2>/dev/null \
     && tr '\0' ' ' < "/proc/$RG_OWNER/cmdline" 2>/dev/null \
        | grep -qE 'housekeeping.sh rotation-guard|rotation-guard'; then
    exit 0
  fi
  mv "$RG_LOCK" "$RG_LOCK.stale.$$" 2>/dev/null || exit 0
  rm -rf "$RG_LOCK.stale.$$"; mkdir "$RG_LOCK" 2>/dev/null || exit 0
fi
echo $$ > "$RG_LOCK/pid"
trap 'rm -rf "$RG_LOCK"' EXIT

log() {
    echo "$(date '+%Y-%m-%d %H:%M:%S') uptime=$(cut -d. -f1 /proc/uptime)s $*" >> "$LOG"
}

# 日志超 256KB 清空重记, 防无限长
if [ -f "$LOG" ]; then
    SZ=$(stat -c %s "$LOG" 2>/dev/null || echo 0)
    [ "$SZ" -gt 262144 ] 2>/dev/null && : > "$LOG"
fi

log "guard start pid=$$ window=${WINDOW}s boot_completed=$(getprop sys.boot_completed) accel=$(settings get system accelerometer_rotation 2>/dev/null) inner=$(settings get system accelerometer_rotation_inner 2>/dev/null)"

ELAPSED=0
FLIPS=0
while [ "$ELAPSED" -lt "$WINDOW" ]; do
    V=$(settings get system accelerometer_rotation 2>/dev/null)
    if [ "$V" = "1" ]; then
        FLIPS=$((FLIPS + 1))
        log "FLIP #$FLIPS accel=1 inner=$(settings get system accelerometer_rotation_inner 2>/dev/null) boot_completed=$(getprop sys.boot_completed)"
        # 写入署名: settings_system.xml 里键名下一条字符串即写入包名
        # 必须在强制写回前抓, 否则署名会被自己的写入覆盖
        strings /data/system/users/0/settings_system.xml 2>/dev/null \
            | grep -A1 '^accelerometer_rotation/$' >> "$LOG" 2>/dev/null
        settings put system accelerometer_rotation 0
        settings put system accelerometer_rotation_inner 0
        log "forced back accel=$(settings get system accelerometer_rotation 2>/dev/null) inner=$(settings get system accelerometer_rotation_inner 2>/dev/null)"
        # 当时日志里的旋转相关行 (logcat 慢, 放强制写回之后抓)
        logcat -d -v time 2>/dev/null \
            | grep -iE 'accelerometer_rotation|AonRotation|RotationPolicy|hide_rotation' \
            | tail -n 20 >> "$LOG" 2>/dev/null
        # 最近启动的进程, 看是不是某个自启应用干的
        logcat -d -v time 2>/dev/null \
            | grep 'Start proc' | tail -n 30 >> "$LOG" 2>/dev/null
    fi
    sleep 2
    ELAPSED=$((ELAPSED + 2))
done

log "guard end flips=$FLIPS accel=$(settings get system accelerometer_rotation 2>/dev/null)"
}


case "${1:-}" in
  keepalive) shift; ( hk_keepalive "$@" ) ;;
  log-rotate) shift; ( hk_log_rotate "$@" ) ;;
  rotation-guard) shift; ( hk_rotation_guard "$@" ) ;;
  *) echo "usage: $0 keepalive|log-rotate|rotation-guard [args]" >&2; exit 2 ;;
esac
