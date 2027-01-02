#!/system/bin/sh
[ -f /data/adb/modules/phonebridge/disable ] && exit 0
# 2026-12-24 本端 Muse: GGAT/Surfing 任一更新覆盖 hosts 后, 开机自动恢复统一规则
# 源文件在 GGAT 模块外另存一份, GGAT 重装也不丢
SRC=/data/adb/phonebridge/hosts-ggat-merged
PB_CONSTANTS=/data/adb/modules/phonebridge/pb-constants.sh
[ -f "$PB_CONSTANTS" ] && sh -n "$PB_CONSTANTS" 2>/dev/null && . "$PB_CONSTANTS"
[ "$PB_GGAT_SYNC" = "1" ] || exit 0
GGAT=${PB_GGAT_DIR:-/data/adb/modules/GGAT_10007}/Host/all
mkdir -p /data/adb/phonebridge 2>/dev/null
# Share the ggat updater lock: never sync while an update is writing.
LOCK=/data/adb/phonebridge/.ggat-update.lock
if ! mkdir "$LOCK" 2>/dev/null; then
  OWNER=$(cat "$LOCK/pid" 2>/dev/null)
  case "$OWNER" in ''|*[!0-9]*) OWNER="" ;; esac
  if [ -n "$OWNER" ] && kill -0 "$OWNER" 2>/dev/null \
     && grep -qaE 'ggat-hosts-update|hosts-sync-ggat' "/proc/$OWNER/cmdline" 2>/dev/null; then exit 0; fi
  mv "$LOCK" "$LOCK.stale.$$" 2>/dev/null || exit 0
  rm -rf "$LOCK.stale.$$"; mkdir "$LOCK" 2>/dev/null || exit 0
fi
echo $$ > "$LOCK/pid"
trap 'rm -rf "$LOCK"' EXIT
# GGAT 规则比源文件新、行数正常且不明显缩水时, 以 GGAT 为准更新源文件
# (GGAT 重装旧版规则 mtime 更新但行数大减时不许覆盖源文件)
if [ -f "$GGAT" ]; then
  GL=$(wc -l < "$GGAT" 2>/dev/null); GL=${GL:-0}
  SL=0; [ -f "$SRC" ] && SL=$(wc -l < "$SRC" 2>/dev/null)
  if [ "$GL" -gt 1000 ] && [ "$GGAT" -nt "$SRC" ] && [ "$GL" -ge $((SL / 2)) ]; then
    # In-place cat write, NEVER tmp+mv: mv swaps the inode and any
    # bind mount of the old file (e.g. /system/etc/hosts) keeps
    # pointing at stale content (2026-12-31 stale-inode incident).
    cat "$GGAT" > "$SRC"
  fi
fi
[ -f "$SRC" ] || exit 0
for DST in "$GGAT" ${PB_GGAT_DIR:-/data/adb/modules/GGAT_10007}/system/etc/hosts ${PB_CLASH_DIR:-/data/adb/box_bll/clash}/etc/hosts; do
  if [ -d "${DST%/*}" ] && ! cmp -s "$SRC" "$DST" 2>/dev/null; then
    # In-place cat write, NEVER tmp+mv: mv swaps the inode and the
    # /system/etc/hosts bind mount keeps serving the old file
    # (2026-12-31 stale-inode incident).
    if cat "$SRC" > "$DST" 2>/dev/null && cmp -s "$SRC" "$DST"; then
      chmod 644 "$DST"; chown root:net_admin "$DST" 2>/dev/null
      chcon u:object_r:system_file:s0 "$DST" 2>/dev/null
    else
      echo "$(date '+%F %T') hosts-sync FAILED -> $DST" >> /data/adb/phonebridge/ggat-update.log
    fi
  fi
done
