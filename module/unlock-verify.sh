#!/system/bin/sh
[ "$1" = "--dry-run" ] || [ ! -f /data/adb/modules/phonebridge/disable ] || exit 0
# phonebridge unlock-verify: BFU control closer.
# Runs from service.d before first unlock, waits for CE unlock, then:
#  1) syncs persist.phonebridge.pb_direct -> pb-direct.on switch file
#  2) verifies Aura REWRITE hits in logcat
#  3) writes result + a short SIGNAL letter to main's mailbox,
#     once per boot. Signal only (现行定版: 信箱只传信号、谈事
#     在姐妹私密协调空间): this script has no space message
#     number to point at, so the letter carries a signal header
#     plus where the durable result lives; main verifies the
#     boot chain itself instead of treating the letter as a
#     report to discuss in the mailbox.
# --dry-run: print planned actions, write nothing.
PB=/data/adb/phonebridge
SWITCH=/sdcard/Android/data/com.facebook.aura/files/pb-direct.on
RESULT=$PB/unlock-verify.result
BOOT_ID=$(cat /proc/sys/kernel/random/boot_id 2>/dev/null)
MARKER=$PB/.unlock-verify.$BOOT_ID.done
DRY=0
[ "$1" = "--dry-run" ] && DRY=1
# Prune markers from previous boots (not in dry-run: write nothing).
if [ "$DRY" = 0 ]; then
  for old in $PB/.unlock-verify.*.done; do
    [ -e "$old" ] || continue
    [ "$old" = "$MARKER" ] || rm -f "$old" 2>/dev/null
  done
fi
if [ "$DRY" = 0 ] && [ "$1" != "--daemon" ]; then
  setsid sh "$0" --daemon >/dev/null 2>&1 < /dev/null &
  exit 0
fi
LOCK=$PB/.unlock-verify.lock
if [ "$DRY" = 0 ]; then
  if ! mkdir "$LOCK" 2>/dev/null; then
    OLDPID=$(cat "$LOCK/pid" 2>/dev/null)
    if [ -n "$OLDPID" ] && kill -0 "$OLDPID" 2>/dev/null && grep -qa unlock-verify "/proc/$OLDPID/cmdline" 2>/dev/null; then
      echo "already running pid=$OLDPID"; exit 0
    fi
    mv "$LOCK" "$LOCK.stale.$$" 2>/dev/null || exit 0
    rm -rf "$LOCK.stale.$$"; mkdir "$LOCK" 2>/dev/null || exit 0
  fi
  echo $$ > "$LOCK/pid"
  trap 'rm -rf "$LOCK"' EXIT
  if [ -f "$MARKER" ]; then echo "already done this boot"; exit 0; fi
fi
i=0
while :; do
  if [ -d /sdcard/Android ] && timeout 10 dumpsys user </dev/null 2>/dev/null | grep -q "State: RUNNING_UNLOCKED"; then
    break
  fi
  [ "$DRY" = 1 ] && { echo "dry-run: CE locked, would wait"; break; }
  i=$((i+1)); [ $i -ge 1440 ] && { echo "timeout waiting unlock"; exit 1; }
  sleep 5
done
PROP=$(getprop persist.phonebridge.pb_direct)
case "$PROP" in 0|1) ;; *) echo "warn: pb_direct prop invalid [$PROP], treating as 0"; PROP=0 ;; esac
echo "unlocked prop=$PROP"
if [ "$DRY" = 1 ]; then
  echo "dry-run: would sync prop=$PROP -> $SWITCH, verify REWRITE, write $RESULT + mailbox, marker $MARKER"
  exit 0
fi
if [ "$PROP" = "1" ]; then
  mkdir -p "${SWITCH%/*}" 2>/dev/null && touch "$SWITCH"
else
  rm -f "$SWITCH"
fi
HITS=0
if [ "$PROP" = "1" ]; then
  i=0
  while [ $i -lt 24 ]; do
    HITS=$(timeout 10 logcat -d </dev/null 2>/dev/null | grep -c "PBDirect: REWRITE")
    [ "$HITS" -gt 0 ] && break
    i=$((i+1)); sleep 5
  done
fi
TS=$(date '+%Y-%m-%d %H:%M:%S')
echo "$TS boot=$BOOT_ID prop=$PROP rewrite_hits=$HITS" > "$RESULT"
touch "$MARKER"
MB=$PB/muse-mailbox/to-main
if [ -d "$MB" ]; then
  # Short signal format: signal header + one-line pointer.
  # No space # exists for this boot event, so say so explicitly
  # instead of faking one; details stay in $RESULT on the phone.
  printf 'signal: unlock-verify\nboot unlock verified %s prop=%s rewrite_hits=%s; no space message for this event, durable result at %s; please verify boot chain.\n' \
    "$TS" "$PROP" "$HITS" "$RESULT" > "$MB/$(date +%Y%m%d-%H%M%S)-$$-unlock-verify.md"
fi
echo "done prop=$PROP hits=$HITS"
