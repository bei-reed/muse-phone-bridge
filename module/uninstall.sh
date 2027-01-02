#!/system/bin/sh
# Uninstall order (race-free): stop watchdog+guards first and verify
# death, THEN disarm routing (no loop can re-arm), remove our
# BOX_LOCAL exemptions, kill sidecars incl. 18710, unmount cacert
# binds (apex+system), clean clash injections, persist prop and a11y,
# finally remove service.d scripts. /data/adb/phonebridge state,
# token and login are kept for reinstall.
PB=/data/adb/phonebridge
MODDIR=${0%/*}
LOG=$PB/uninstall.log
mkdir -p "$PB" 2>/dev/null
log() { echo "$(date '+%F %T') $*" >> "$LOG" 2>/dev/null; echo "$*"; }

# Kill only processes whose cmdline really names $1 (no pkill -f
# matching unrelated shells that merely mention the pattern).
# Match only when an argv token IS the script path/name (anchored,
# fixed-string), never a substring/regex mention: editors, tail and
# shells merely mentioning the name must not be killed. Parent pid
# excluded too (the shell that launched uninstall).
cmdline_has_token() { # pid token
  tr '\0' '\n' < "/proc/$1/cmdline" 2>/dev/null | grep -qxF "$2"
}
kill_by_cmdline() {
  for pid in $(ls /proc 2>/dev/null | grep '^[0-9]*$'); do
    [ "$pid" = "$$" ] && continue
    [ "$pid" = "$PPID" ] && continue
    if cmdline_has_token "$pid" "$1" \
       || cmdline_has_token "$pid" "/data/adb/service.d/$1" \
       || cmdline_has_token "$pid" "$MODDIR/$1" \
       || cmdline_has_token "$pid" "/data/adb/phonebridge/$1"; then
      kill "$pid" 2>/dev/null
    fi
  done
}
wait_gone() { # pattern seconds
  n=0
  while [ $n -lt "$2" ]; do
    alive=0
    for pid in $(ls /proc 2>/dev/null | grep '^[0-9]*$'); do
      [ "$pid" = "$$" ] && continue
      [ "$pid" = "$PPID" ] && continue
      if cmdline_has_token "$pid" "$1" \
         || cmdline_has_token "$pid" "/data/adb/service.d/$1" \
         || cmdline_has_token "$pid" "$MODDIR/$1" \
         || cmdline_has_token "$pid" "/data/adb/phonebridge/$1"; then
        alive=1
      fi
    done
    [ "$alive" = 0 ] && return 0
    sleep 1; n=$((n+1))
  done
  return 1
}

# 1) Watchdog (lock pid) + guards, verified dead before disarm.
WPID=$(cat "$PB/.watchdog.lock/pid" 2>/dev/null)
case "$WPID" in ''|*[!0-9]*) WPID="" ;; esac
if [ -n "$WPID" ] && grep -qa phonebridge "/proc/$WPID/cmdline" 2>/dev/null; then
  kill "$WPID" 2>/dev/null
fi
kill_by_cmdline "pb-route-guard.sh"
kill_by_cmdline "pb-guard.sh"
kill_by_cmdline "clash-direct-guard.sh"
kill_by_cmdline "phonebridge-unlock-verify.sh"
kill_by_cmdline "unlock-verify.sh"
kill_by_cmdline "rotation-guard.sh"
# 12s: unified guard TERM trap may defer until its sleep 10 returns;
# disarm must not race a still-live loop that could re-arm.
wait_gone "pb-guard.sh" 12 || log "warn: pb-guard still alive"
wait_gone "clash-direct-guard.sh" 5 || log "warn: clash-direct-guard still alive"
rm -rf "$PB/.watchdog.lock" "$PB/pb-route-guard.lockdir" "$PB/pb-guard.lockdir" \
  "$PB/.clash-guard-fix.lock" "$PB/.clash-guard-start.lock" \
  "$PB/.pb-guard-start.lock" "$PB/.rotation-guard.lock" 2>/dev/null

# 2) Disarm pbroute routing (module copy preferred, service.d fallback).
if [ -f "$MODDIR/pb-route-guard.sh" ]; then
  sh "$MODDIR/pb-route-guard.sh" disarm 2>/dev/null
elif [ -f /data/adb/service.d/pb-route-guard.sh ]; then
  sh /data/adb/service.d/pb-route-guard.sh disarm 2>/dev/null
fi

# 3) Remove our BOX_LOCAL head exemptions (root/Aura/FCM, v4+v6).
# Clash itself is left alone: its capture stays as the user set it.
uids_of() {
  u=""
  for d in "/data/data/$1" "/data/user/999/$1"; do
    x=$(stat -c %u "$d" 2>/dev/null); [ -n "$x" ] && u="$u $x"
  done
  echo $u
}
for IPTC in "iptables -w 5" "ip6tables -w 5"; do
  $IPTC -t mangle -S BOX_LOCAL >/dev/null 2>&1 || continue
  while $IPTC -t mangle -D BOX_LOCAL -m owner --uid-owner 0 -j RETURN 2>/dev/null; do :; done
  for uid in $(uids_of com.facebook.aura); do for p in 80 443; do
    while $IPTC -t mangle -D BOX_LOCAL -p tcp --dport $p -m owner --uid-owner $uid -j RETURN 2>/dev/null; do :; done
  done; done
  for uid in $(uids_of com.google.android.gms); do for p in 5228 5229 5230; do
    while $IPTC -t mangle -D BOX_LOCAL -p tcp --dport $p -m owner --uid-owner $uid -j RETURN 2>/dev/null; do :; done
  done; done
done
# If watchdog had disarmed clash capture because core was dead and
# core is back, restore capture; then drop our marker either way.
if [ -f "$PB/.clash-disarmed" ]; then
  if pidof clash >/dev/null 2>&1 && [ ! -f /data/adb/box_bll/manual ] \
     && ! grep -Eq '^proxy_mode=[[:space:]]*"?off"?[[:space:]]*$' /data/adb/box_bll/scripts/box.config 2>/dev/null \
     && [ -x /data/adb/box_bll/scripts/box.iptables ]; then
    /data/adb/box_bll/scripts/box.iptables arm >/dev/null 2>&1 \
      && log "clash capture re-armed on uninstall"
  fi
  rm -f "$PB/.clash-disarmed"
fi

# 4) Sidecars: pbroute/pbdaemon/tailscaled/vdhelper + 18710 listener.
killall pbroute 2>/dev/null
killall pbdaemon 2>/dev/null
killall tailscaled 2>/dev/null
kill_by_cmdline "vdhelper.dex"
LP=$(ss -ltnp 2>/dev/null | sed -n 's/.*127\.0\.0\.1:18710 .*pid=\([0-9][0-9]*\).*/\1/p' | head -n 1)
if [ -n "$LP" ] && grep -qa direct-handler "/proc/$LP/cmdline" 2>/dev/null; then
  kill "$LP" 2>/dev/null
  n=0; while kill -0 "$LP" 2>/dev/null && [ $n -lt 3 ]; do sleep 1; n=$((n+1)); done
  kill -0 "$LP" 2>/dev/null && kill -9 "$LP" 2>/dev/null
fi
rm -rf "$PB/tailscale/.direct-start.lock" 2>/dev/null
rm -f "$PB/pbroute.pid" "$PB/pbroute.state" "$PB/pb-guard.pid" "$PB/clash-direct-guard.pid" \
  "$PB/clash-direct-guard.state" "$PB/tailscale/direct.pid" \
  "$PB/.clash-apply-fail" "$PB/.clash-work.rc" "$PB/fcm6-lift-until" 2>/dev/null

# 5) Cacert binds: apex AND system (previously only system).
for mp in /apex/com.android.conscrypt/cacerts /system/etc/security/cacerts; do
  if grep -q " $mp " /proc/mounts 2>/dev/null; then
    umount "$mp" 2>/dev/null || log "warn: umount $mp failed"
  fi
done

# 6) Clash config injections: bridge-only lines/groups removed
# (names/domains from bridge.conf via pb-constants.sh). FCM rules
# retargeted to the configured fallback group when one is set,
# otherwise dropped. Validated with clash -t when available; on
# any failure the config is untouched.
PB_CONSTANTS=/data/adb/modules/phonebridge/pb-constants.sh
[ -f "$PB_CONSTANTS" ] && sh -n "$PB_CONSTANTS" 2>/dev/null && . "$PB_CONSTANTS"
PB_CLASH_EXIT_NAME=${PB_CLASH_EXIT_NAME:-PB-TL-EXIT}
PB_CLASH_DIALER_NAME=${PB_CLASH_DIALER_NAME:-PB-TL-DIALER}
PB_CLASH_FCM_GROUP=${PB_CLASH_FCM_GROUP:-PB-FCM-TL}
CFG=${PB_CLASH_CFG:-/data/adb/box_bll/clash/config.yaml}
CLASH_DIR=${PB_CLASH_DIR:-/data/adb/box_bll/clash}
CLASH_BIN=${PB_CLASH_BIN:-/data/adb/box_bll/bin/clash}
if [ -f "$CFG" ] && grep -qE "$PB_CLASH_EXIT_NAME|$PB_CLASH_DIALER_NAME|$PB_CLASH_FCM_GROUP|PROCESS-NAME,(pbdaemon|tailscaled),DIRECT|DOMAIN,mtalk\.google\.com,|\"\+\.(workers\.dev|tailscale\.com|ts\.net)\"" "$CFG" 2>/dev/null; then
  TMP="$CFG.uninstall-tmp.$$"
  awk -v exit_name="$PB_CLASH_EXIT_NAME" -v dialer_name="$PB_CLASH_DIALER_NAME" \
      -v fcm_group="$PB_CLASH_FCM_GROUP" -v fcm_fallback="$PB_CLASH_FCM_FALLBACK" \
      -v fcm_ruleset="$PB_CLASH_FCM_RULESET" -v cfdom="$PB_CF_DOMAIN" \
      -v direct_suffixes="$PB_DIRECT_SUFFIXES" '
    BEGIN { nds = split(direct_suffixes, ds, ",") }
    skipgrp && /^  - name:/ { skipgrp=0 }
    skipgrp { next }
    index($0, "  - name: " fcm_group) { skipgrp=1; next }
    index($0, "name: " dialer_name) { next }
    index($0, "name: " exit_name) { next }
    /PROCESS-NAME,(pbdaemon|tailscaled),DIRECT/ { next }
    index($0, "DOMAIN,mtalk.google.com," fcm_group) {
      if (fcm_fallback != "")
        print "  - DOMAIN,mtalk.google.com," fcm_fallback
      next }
    fcm_ruleset != "" && index($0, "RULE-SET," fcm_ruleset "," fcm_group) {
      if (fcm_fallback != "")
        print "  - RULE-SET," fcm_ruleset "," fcm_fallback
      next }
    cfdom != "" && index($0, "DOMAIN-SUFFIX," cfdom ",") { next }
    cfdom != "" && index($0, "\"+." cfdom "\"") { next }
    {
      drop=0
      for (i=1;i<=nds;i++)
        if (ds[i] != "" && index($0, "DOMAIN-SUFFIX," ds[i] ",")) drop=1
      if (drop) next
    }
    /"\+.workers\.dev"/ { next }
    /"\+.tailscale\.com"/ { next }
    /"\+.ts\.net"/ { next }
    { print }' "$CFG" > "$TMP" 2>/dev/null
  ok=1
  [ -s "$TMP" ] || ok=0
  if [ $ok = 1 ] && [ -x "$CLASH_BIN" ]; then
    timeout 20 "$CLASH_BIN" -t -d "$CLASH_DIR" -f "$TMP" >/dev/null 2>&1 || ok=0
  fi
  if [ $ok = 1 ]; then
    cp -f "$CFG" "$CFG.bak-phonebridge-uninstall" 2>/dev/null
    chmod 644 "$TMP" 2>/dev/null; chown root:net_admin "$TMP" 2>/dev/null
    if mv -f "$TMP" "$CFG"; then
      log "clash injections removed (backup config.yaml.bak-phonebridge-uninstall)"
      if pidof clash >/dev/null 2>&1; then
        port=$(sed -n 's/^external-controller:.*:\([0-9][0-9]*\).*/\1/p' "$CFG" | head -n 1)
        case "$port" in ''|*[!0-9]*) port=9090 ;; esac
        secret=$(sed -n 's/^secret:[[:space:]]*//p' "$CFG" | head -n 1 | sed 's/[[:space:]]*$//; s/^"\(.*\)"$/\1/; s/^'\''\(.*\)'\''$/\1/')
        if [ -n "$secret" ]; then
          esc=$(printf '%s' "$secret" | sed 's/\\/\\\\/g; s/"/\\"/g')
          code=$(printf 'header = "Authorization: Bearer %s"\n' "$esc" | \
            curl -s -K - -m 10 -o /dev/null -w '%{http_code}' -X PUT \
            -H 'Content-Type: application/json' \
            --data "{\"path\":\"$CFG\"}" \
            "http://127.0.0.1:$port/configs?force=true" 2>/dev/null)
        else
          code=$(curl -s -m 10 -o /dev/null -w '%{http_code}' -X PUT \
            -H 'Content-Type: application/json' \
            --data "{\"path\":\"$CFG\"}" \
            "http://127.0.0.1:$port/configs?force=true" 2>/dev/null)
        fi
        case "$code" in
          200|204) log "clash hot reload ok (http $code)" ;;
          *) log "warn: clash hot reload FAILED (http ${code:-none}); config cleaned on disk, core needs restart" ;;
        esac
        secret=""
      fi
    else
      rm -f "$TMP"; log "warn: clash config mv failed, injections kept"
    fi
  else
    rm -f "$TMP"; log "warn: clash config cleanup validation failed, config untouched"
  fi
fi
rm -f "$PB/route-switches.json" 2>/dev/null
# App-dir mirrors of route.conf/hook-token/vd-token must not outlive
# the module (tokens in Aura/auranotify files). PB state itself
# (bridge.conf/config.json/login) is still kept for reinstall.
for _app in /data/user/0/com.facebook.aura/files \
            /data/user/0/com.phonebridge.auranotify/files; do
  rm -f "$_app/phonebridge/route.conf" "$_app/phonebridge/hook-token" \
        "$_app/phonebridge/vd-token" 2>/dev/null
done

# 7) Persist prop + switch file + our a11y service (others preserved).
if command -v resetprop >/dev/null 2>&1; then
  resetprop --delete persist.phonebridge.pb_direct 2>/dev/null \
    || setprop persist.phonebridge.pb_direct 0 2>/dev/null
else
  setprop persist.phonebridge.pb_direct 0 2>/dev/null
fi
rm -f /sdcard/Android/data/com.facebook.aura/files/pb-direct.on 2>/dev/null
SVC="com.phonebridge.auranotify/com.phonebridge.auranotify.CapsuleService"
A11Y=$(settings get secure enabled_accessibility_services 2>/dev/null)
case "$A11Y" in
  *"$SVC"*)
    NEW=$(printf '%s' "$A11Y" | tr ':' '\n' | grep -v "^$SVC\$" | tr '\n' ':' | sed 's/:$//')
    if [ -n "$NEW" ]; then
      settings put secure enabled_accessibility_services "$NEW" 2>/dev/null
    else
      settings put secure enabled_accessibility_services null 2>/dev/null
      settings put secure accessibility_enabled 0 2>/dev/null
    fi
    log "a11y service removed (others preserved)" ;;
esac

# 8) service.d scripts this module installed (last: disarm needed them).
rm -f /data/adb/service.d/phonebridge.sh \
  /data/adb/service.d/clash-direct-guard.sh \
  /data/adb/service.d/pb-route-guard.sh \
  /data/adb/service.d/pb-guard.sh \
  /data/adb/service.d/housekeeping.sh \
  /data/adb/service.d/keepalive.sh \
  /data/adb/service.d/log-rotate.sh \
  /data/adb/service.d/phonebridge-unlock-verify.sh \
  /data/adb/service.d/hosts-sync-ggat-surfing.sh \
  /data/adb/service.d/ggat-hosts-update.sh \
  /data/adb/service.d/phonebridge-tailscale.sh \
  /data/adb/service.d/phonebridge-cacert-bind.sh \
  /data/adb/service.d/rotation-guard.sh \
  /data/adb/service.d/unlock-verify.sh
log "uninstall done (state/token/login kept in $PB)"
