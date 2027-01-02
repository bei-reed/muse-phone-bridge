#!/system/bin/sh
# disable blocks boot-time bind; explicit --force stays usable.
[ "$1" = "--force" ] || [ ! -f /data/adb/modules/phonebridge/disable ] || exit 0
# Optional user CA trust: bind a cacerts dir (stock apex certs +
# the user CA) over BOTH apex and system stores, verified after
# mounting. No CA ships in the package; configure one with
# `pb-configure.sh ca --file <hash>.0` (PB_CA_FILE in bridge.conf,
# staged into /data/adb/phonebridge/). Unconfigured = clean no-op.
PB_CONSTANTS=/data/adb/modules/phonebridge/pb-constants.sh
[ -f "$PB_CONSTANTS" ] && sh -n "$PB_CONSTANTS" 2>/dev/null && . "$PB_CONSTANTS"
CA=""
if [ -n "$PB_CA_FILE" ] && [ -f "$PB_CA_FILE" ]; then
  CA=$PB_CA_FILE
elif [ -n "$PB_CA_FILE" ] && [ -f "/data/adb/phonebridge/${PB_CA_FILE##*/}" ]; then
  CA=/data/adb/phonebridge/${PB_CA_FILE##*/}
fi
# Only the explicit PB_CA_FILE counts: never glob PB_HOME/*.0, a
# stale CA left by an old install must not become trusted silently.
[ -n "$CA" ] && [ -f "$CA" ] || exit 0
CANAME=${CA##*/}
LIVE=/data/adb/phonebridge/cacerts-live
mkdir -p /data/adb/phonebridge 2>/dev/null
LOCK=/data/adb/phonebridge/.cacert-bind.lock
if ! mkdir "$LOCK" 2>/dev/null; then
  OWNER=$(cat "$LOCK/pid" 2>/dev/null)
  case "$OWNER" in ''|*[!0-9]*) OWNER="" ;; esac
  if [ -n "$OWNER" ] && kill -0 "$OWNER" 2>/dev/null \
     && grep -qa cacert-bind "/proc/$OWNER/cmdline" 2>/dev/null; then exit 0; fi
  mv "$LOCK" "$LOCK.stale.$$" 2>/dev/null || exit 0
  rm -rf "$LOCK.stale.$$"; mkdir "$LOCK" 2>/dev/null || exit 0
fi
echo $$ > "$LOCK/pid"
trap 'rm -rf "$LOCK"' EXIT
log() { echo "$(date '+%F %T') cacert-bind $*" >> /data/adb/phonebridge/daemon.log; }
mounted() { grep -q " $1 " /proc/mounts 2>/dev/null; }
if mounted /apex/com.android.conscrypt/cacerts \
   && mounted /system/etc/security/cacerts \
   && [ -f "/apex/com.android.conscrypt/cacerts/$CANAME" ] \
   && [ -f "/system/etc/security/cacerts/$CANAME" ]; then
  exit 0
fi
# Build a fresh live dir beside the old one, verify, then swap+bind.
NEW="$LIVE.new.$$"
rm -rf "$NEW"; mkdir -p "$NEW" || { log "FAILED mkdir $NEW"; exit 1; }
cp -a /apex/com.android.conscrypt/cacerts/. "$NEW/" 2>/dev/null
cp -f "$CA" "$NEW/$CANAME" || { log "FAILED copy CA"; rm -rf "$NEW"; exit 1; }
COUNT=$(ls "$NEW" 2>/dev/null | wc -l)
APEX_COUNT=$(ls /apex/com.android.conscrypt/cacerts 2>/dev/null | wc -l)
if [ ! -f "$NEW/$CANAME" ] || [ "$COUNT" -lt "$APEX_COUNT" ]; then
  log "FAILED verify count=$COUNT apex=$APEX_COUNT"; rm -rf "$NEW"; exit 1
fi
chmod 644 "$NEW"/* 2>/dev/null
chown -R root:root "$NEW" 2>/dev/null
chcon -R u:object_r:system_file:s0 "$NEW" 2>/dev/null
# Unmount stale binds before swapping the source dir under them.
mounted /apex/com.android.conscrypt/cacerts && umount /apex/com.android.conscrypt/cacerts 2>/dev/null
mounted /system/etc/security/cacerts && umount /system/etc/security/cacerts 2>/dev/null
rm -rf "$LIVE.old.$$" 2>/dev/null
[ -d "$LIVE" ] && mv "$LIVE" "$LIVE.old.$$" 2>/dev/null
mv "$NEW" "$LIVE" || { log "FAILED mv live dir"; exit 1; }
rm -rf "$LIVE.old.$$" 2>/dev/null
FAIL=0
mount --bind "$LIVE" /apex/com.android.conscrypt/cacerts 2>/dev/null || FAIL=1
mount --bind "$LIVE" /system/etc/security/cacerts 2>/dev/null || FAIL=1
[ -f "/apex/com.android.conscrypt/cacerts/$CANAME" ] || FAIL=1
[ -f "/system/etc/security/cacerts/$CANAME" ] || FAIL=1
if [ "$FAIL" != 0 ]; then log "FAILED bind/verify"; exit 1; fi
log "done ($CANAME, $COUNT certs, apex+system)"
