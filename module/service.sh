#!/system/bin/sh
# phonebridge late_start: watchdog + daemon, DSH-Go-style pid/cmdline
# checks and setsid starts (no duplicate watchdogs/daemons after reboot).
MODDIR=${0%/*}
[ -f "$MODDIR/module.prop" ] || MODDIR=/data/adb/modules/phonebridge
[ -f "$MODDIR/disable" ] && exit 0
mkdir -p /data/adb/phonebridge 2>/dev/null
# Shared constants (nice target + pb_apply_nice); stub first so a
# missing/broken constants file can never break the watchdog.
pb_apply_nice() { :; }
[ -f "$MODDIR/pb-constants.sh" ] && sh -n "$MODDIR/pb-constants.sh" 2>/dev/null && . "$MODDIR/pb-constants.sh" 2>/dev/null

# wait for boot completed (bounded, never block forever)
i=0
until [ "$(getprop sys.boot_completed)" = "1" ] || [ $i -ge 60 ]; do
  sleep 2
  i=$((i+1))
done

# install/refresh daemon binary atomically
install_file() { # src dst mode : atomic tmp+mv, md5-verified, skip if same
  [ -f "$1" ] || return 1
  _sm=$(md5sum "$1" 2>/dev/null | cut -d' ' -f1)
  _dm=$(md5sum "$2" 2>/dev/null | cut -d' ' -f1)
  [ -n "$_sm" ] && [ "$_sm" = "$_dm" ] && { chmod "$3" "$2" 2>/dev/null; return 0; }
  mkdir -p "${2%/*}" 2>/dev/null
  cp -f "$1" "$2.new.$$" 2>/dev/null && chmod "$3" "$2.new.$$" 2>/dev/null \
    && [ "$(md5sum "$2.new.$$" 2>/dev/null | cut -d' ' -f1)" = "$_sm" ] \
    && mv -f "$2.new.$$" "$2" && return 0
  rm -f "$2.new.$$"
  echo "$(date '+%F %T') service: install FAILED $1 -> $2" >> /data/adb/phonebridge/daemon.log
  return 1
}
install_file "$MODDIR/pbdaemon" /data/adb/phonebridge/pbdaemon 700
install_file "$MODDIR/cliphelper.dex" /data/adb/phonebridge/cliphelper.dex 644
install_file "$MODDIR/vdhelper.dex" /data/adb/phonebridge/vdhelper.dex 644
# Runtime/service.d staging moved here from customize.sh: flashing must
# not push into the live runtime (running sh reads its script file
# incrementally; a truncating cp can corrupt a live guard). At boot,
# before any guard/daemon starts, install atomically + md5-verified.
mkdir -p /data/adb/service.d /data/adb/phonebridge/tailscale/state \
  /data/adb/phonebridge/tailscale/ledger 2>/dev/null
chmod 700 /data/adb/phonebridge/tailscale /data/adb/phonebridge/tailscale/state \
  /data/adb/phonebridge/tailscale/ledger 2>/dev/null
# 阶段3 merged guards/housekeeping/tailscale; old names = shims.
install_file "$MODDIR/pb-guard.sh" /data/adb/service.d/pb-guard.sh 755
install_file "$MODDIR/pb-guard.sh" /data/adb/phonebridge/pb-guard.sh 755
install_file "$MODDIR/housekeeping.sh" /data/adb/service.d/housekeeping.sh 755
install_file "$MODDIR/housekeeping.sh" /data/adb/phonebridge/housekeeping.sh 755
install_file "$MODDIR/pb-tailscale.sh" /data/adb/phonebridge/tailscale/pb-tailscale.sh 700
install_file "$MODDIR/clash-direct-guard.sh" /data/adb/service.d/clash-direct-guard.sh 755
install_file "$MODDIR/clash-direct-guard.sh" /data/adb/phonebridge/clash-direct-guard.sh 755
install_file "$MODDIR/unlock-verify.sh" /data/adb/service.d/phonebridge-unlock-verify.sh 755
install_file "$MODDIR/pb-route-guard.sh" /data/adb/service.d/pb-route-guard.sh 755
install_file "$MODDIR/pbroute" /data/adb/phonebridge/pbroute 700
install_file "$MODDIR/pb-configure.sh" /data/adb/phonebridge/pb-configure.sh 700
install_file "$MODDIR/pb-constants.sh" /data/adb/phonebridge/pb-constants.sh 644
mkdir -p /data/adb/phonebridge/config /data/adb/phonebridge/cf-relay 2>/dev/null
install_file "$MODDIR/config/bridge.conf.example" /data/adb/phonebridge/config/bridge.conf.example 644
install_file "$MODDIR/README-CONFIGURE.md" /data/adb/phonebridge/README-CONFIGURE.md 644
install_file "$MODDIR/cf-relay/worker.js" /data/adb/phonebridge/cf-relay/worker.js 644
install_file "$MODDIR/cf-relay/alias-proxy-worker.js" /data/adb/phonebridge/cf-relay/alias-proxy-worker.js 644
mkdir -p /data/adb/phonebridge/client 2>/dev/null
install_file "$MODDIR/client/pbc.py" /data/adb/phonebridge/client/pbc.py 644
install_file "$MODDIR/client/pbz.py" /data/adb/phonebridge/client/pbz.py 644
install_file "$MODDIR/client/pbagent.py" /data/adb/phonebridge/client/pbagent.py 644
install_file "$MODDIR/client/phonebridge-client.example.json" /data/adb/phonebridge/client/phonebridge-client.example.json 644
# First boot on a clean install: mint the pairing secret and the
# runtime configs so the daemon/panel come up in a clean
# "pending configuration" state instead of error-looping.
# Idempotent: existing bridge.conf is never touched here.
if [ ! -f /data/adb/phonebridge/bridge.conf ] && [ -x "$MODDIR/pb-configure.sh" ]; then
  PB_MODDIR="$MODDIR" sh "$MODDIR/pb-configure.sh" init --no-restart >/dev/null 2>&1
fi
# Mirror non-secret route.conf + hook tokens into app files dirs
# (hook/CapsuleService cannot read /data/adb). First boot the token
# files do not exist yet (daemon derives them on start), so the
# watchdog re-mirrors periodically whenever they appear/change --
# a fresh install gets island/capsule tokens without a reboot.
MIRROR_SIG=""
mirror_app_files() {
  _sig=""
  for _f in route.conf hook-token vd-token; do
    _sig="$_sig $(md5sum "/data/adb/phonebridge/$_f" 2>/dev/null | cut -d' ' -f1)"
  done
  [ "$_sig" = "$MIRROR_SIG" ] && return 0
  for _app in /data/user/0/com.facebook.aura/files /data/user/0/com.phonebridge.auranotify/files; do
    [ -d "$_app" ] || continue
    mkdir -p "$_app/phonebridge" 2>/dev/null
    for _f in route.conf hook-token vd-token; do
      [ -f "/data/adb/phonebridge/$_f" ] && \
        install_file "/data/adb/phonebridge/$_f" "$_app/phonebridge/$_f" 600
    done
    _au=$(stat -c %u "$_app" 2>/dev/null)
    [ -n "$_au" ] && chown -R "$_au:$_au" "$_app/phonebridge" 2>/dev/null
    chcon -R --reference="$_app" "$_app/phonebridge" 2>/dev/null
  done
  MIRROR_SIG=$_sig
}
mirror_app_files
for _f in hosts-sync-ggat-surfing.sh ggat-hosts-update.sh phonebridge-tailscale.sh phonebridge-cacert-bind.sh rotation-guard.sh keepalive.sh log-rotate.sh; do
  install_file "$MODDIR/$_f" "/data/adb/service.d/$_f" 755
done
for _ca in "$MODDIR"/system/etc/security/cacerts/*.0; do
  [ -f "$_ca" ] && install_file "$_ca" "/data/adb/phonebridge/${_ca##*/}" 644
done
rm -f /data/adb/service.d/phonebridge.sh /data/adb/service.d/pb-direct-guard.sh
# Old duplicate residue: unlock-verify.sh ran alongside the renamed
# phonebridge-unlock-verify.sh every boot (two copies, diff md5).
rm -f /data/adb/service.d/unlock-verify.sh
# Tailscale binaries + starters track the package (state/token/ledger
# preserved). direct-handler/direct-start are ALWAYS updated now
# (previously runtime copies never updated and fixes never landed).
install_file "$MODDIR/tailscale/tailscale" /data/adb/phonebridge/tailscale/tailscale 700
install_file "$MODDIR/tailscale/tailscaled" /data/adb/phonebridge/tailscale/tailscaled 700
for _pair in "tailscale-start.sh start.sh" "tailscale-config.sh config.sh" \
    "direct-handler.sh direct-handler.sh" "direct-start.sh direct-start.sh"; do
  set -- $_pair
  [ -f "/data/adb/phonebridge/tailscale/$2" ] && \
    cp -f "/data/adb/phonebridge/tailscale/$2" "/data/adb/phonebridge/tailscale/$2.prev" 2>/dev/null
  install_file "$MODDIR/$1" "/data/adb/phonebridge/tailscale/$2" 700
done
[ -f /data/adb/phonebridge/tailscale/direct.token ] && \
  chmod 600 /data/adb/phonebridge/tailscale/direct.token 2>/dev/null
if [ ! -f /data/adb/phonebridge/tailscale/resolv.conf ]; then
  printf 'nameserver 223.5.5.5\nnameserver 119.29.29.29\nnameserver 8.8.8.8\n' \
    > /data/adb/phonebridge/tailscale/resolv.conf
  chmod 644 /data/adb/phonebridge/tailscale/resolv.conf
fi
install_file "$MODDIR/avatar.jpg" /data/adb/phonebridge/avatar.jpg 644
if [ -d /data/user/0/com.facebook.aura/files ]; then
  mkdir -p /data/user/0/com.facebook.aura/files/phonebridge 2>/dev/null
  install_file "$MODDIR/avatar.jpg" \
    /data/user/0/com.facebook.aura/files/phonebridge/avatar.jpg 644
  _au=$(stat -c %u /data/user/0/com.facebook.aura/files 2>/dev/null)
  [ -n "$_au" ] && chown "$_au:$_au" \
    /data/user/0/com.facebook.aura/files/phonebridge/avatar.jpg 2>/dev/null
  chcon --reference=/data/user/0/com.facebook.aura/files \
    /data/user/0/com.facebook.aura/files/phonebridge/avatar.jpg 2>/dev/null
fi
# Done-store quarantine + queue dirs (moved from customize: doing this
# at flash time raced the running daemon).
PB_DONE=/data/adb/phonebridge/queue-done.json
# Tail-char check: half-written JSON containing "ids" and some }
# must not pass; a complete file ends with } (optional newline).
if [ -f "$PB_DONE" ] && ! { grep -q '"ids"' "$PB_DONE" 2>/dev/null \
     && [ "$(tail -c 2 "$PB_DONE" 2>/dev/null | tr -d '\n')" = "}" ]; }; then
  mv -f "$PB_DONE" "$PB_DONE.corrupt-$(date +%Y%m%d%H%M%S).bak" 2>/dev/null
  echo "$(date '+%F %T') service: corrupt queue-done.json quarantined" >> /data/adb/phonebridge/daemon.log
fi
mkdir -p /data/adb/phonebridge/queue/req /data/adb/phonebridge/queue/res 2>/dev/null
chown 0:0 /data/adb/phonebridge/queue /data/adb/phonebridge/queue/req \
  /data/adb/phonebridge/queue/res 2>/dev/null
chmod 700 /data/adb/phonebridge/queue /data/adb/phonebridge/queue/req \
  /data/adb/phonebridge/queue/res 2>/dev/null
chcon --reference=/data/adb/phonebridge /data/adb/phonebridge/queue \
  /data/adb/phonebridge/queue/req /data/adb/phonebridge/queue/res 2>/dev/null
AURA_FILES=/data/user/0/com.facebook.aura/files
if [ -d "$AURA_FILES" ]; then
  AURA_UID=$(stat -c %u "$AURA_FILES" 2>/dev/null)
  AURA_GID=$(stat -c %g "$AURA_FILES" 2>/dev/null)
  mkdir -p "$AURA_FILES/phonebridge/queue/req" "$AURA_FILES/phonebridge/queue/res" 2>/dev/null
  [ -n "$AURA_UID" ] && [ -n "$AURA_GID" ] && \
    chown -R "$AURA_UID:$AURA_GID" "$AURA_FILES/phonebridge" 2>/dev/null
  chmod 700 "$AURA_FILES/phonebridge" "$AURA_FILES/phonebridge/queue" \
    "$AURA_FILES/phonebridge/queue/req" "$AURA_FILES/phonebridge/queue/res" 2>/dev/null
  chcon -R --reference="$AURA_FILES" "$AURA_FILES/phonebridge" 2>/dev/null
fi
rm -f /data/local/tmp/pb-status.json
# Start guards now (first boot after flash they were not in service.d
# yet when Magisk ran it; every boot this is idempotent via their
# own locks/pidfiles). Background: never delay the watchdog.
# Unified guard: one process for route+clash (2027-01-02).
( sh /data/adb/service.d/pb-guard.sh start >/dev/null 2>&1
  sh /data/adb/service.d/phonebridge-cacert-bind.sh >/dev/null 2>&1
  sh /data/adb/service.d/hosts-sync-ggat-surfing.sh >/dev/null 2>&1
  sh /data/adb/service.d/ggat-hosts-update.sh auto >/dev/null 2>&1
  sh /data/adb/service.d/phonebridge-unlock-verify.sh >/dev/null 2>&1
  sh /data/adb/service.d/housekeeping.sh rotation-guard >/dev/null 2>&1 &
) &

# single watchdog instance: lock pid must be alive AND really our script
# (pid reuse after reboot previously made service.sh exit, no watchdog)
LOCK=/data/adb/phonebridge/.watchdog.lock
if ! mkdir "$LOCK" 2>/dev/null; then
  OLDPID=$(cat "$LOCK/pid" 2>/dev/null)
  if [ -n "$OLDPID" ] && kill -0 "$OLDPID" 2>/dev/null; then
    # grep the cmdline file directly (no tr pipe: a stray tr '\0'
    # was seen spinning at 100% CPU after reboot, draining battery)
    if grep -qa 'phonebridge' "/proc/$OLDPID/cmdline" 2>/dev/null; then
      exit 0
    fi
  fi
  mv "$LOCK" "$LOCK.stale.$$" 2>/dev/null || exit 0
  rm -rf "$LOCK.stale.$$"
  mkdir "$LOCK" 2>/dev/null || exit 0
fi
echo $$ > "$LOCK/pid"

# APK install/self-heal: customize no longer installs at flash
# time (no hot-install); after boot install-apk.sh verifies the
# installed md5 and (re)installs only on mismatch, with retries
# and a log. Background so it never delays the watchdog.
if [ -f "$MODDIR/aura-notify.apk" ] && [ -f "$MODDIR/install-apk.sh" ]; then
  install_file "$MODDIR/aura-notify.apk" /data/adb/phonebridge/aura-notify.apk 644
  install_file "$MODDIR/aura-notify.version" /data/adb/phonebridge/aura-notify.version 644
  install_file "$MODDIR/install-apk.sh" /data/adb/phonebridge/install-apk.sh 700
  if [ -f /data/adb/phonebridge/apk-install.pending ]; then
    echo "$(date '+%F %T') service: apk install pending from last boot: $(cat /data/adb/phonebridge/apk-install.pending 2>/dev/null)" >> /data/adb/phonebridge/apk-install.log
  fi
  ( sh "$MODDIR/install-apk.sh" "$MODDIR/aura-notify.apk" \
      >> /data/adb/phonebridge/apk-install.log 2>&1 ) &
fi

# Keepalive self-heal: re-apply anti-kill combo every boot
# (deviceidle whitelist, background appops, MIUI autostart op,
# standby bucket active) for Aura + aura-notify. Background.
if [ -f "$MODDIR/keepalive.sh" ]; then
  install_file "$MODDIR/keepalive.sh" /data/adb/phonebridge/keepalive.sh 700
  ( sleep 20; sh /data/adb/phonebridge/housekeeping.sh keepalive >/dev/null 2>&1 ) &
fi
# Log rotation (固化 2026-12-23): log-rotate.sh caps daemon/vdhelper
# logs >1MiB to 256KiB (copytruncate); keepalive triggers it at boot
# and the watchdog loop re-triggers it periodically below.
if [ -f "$MODDIR/log-rotate.sh" ]; then
  install_file "$MODDIR/log-rotate.sh" /data/adb/phonebridge/log-rotate.sh 700
fi

# Tailscale + direct sidecar (1.2.51 base, preserved on upgrade):
# prefer the installed runtime start scripts; fall back to the
# package copies customize.sh staged as module-*.sh. vd_* direct
# listener 18711 is inside pbdaemon itself.
start_tailscale() {
  if [ -x /data/adb/phonebridge/tailscale/pb-tailscale.sh ]; then
    sh /data/adb/phonebridge/tailscale/pb-tailscale.sh start >/dev/null 2>&1
  elif [ -x "$MODDIR/pb-tailscale.sh" ]; then
    sh "$MODDIR/pb-tailscale.sh" start >/dev/null 2>&1
  fi
}
start_direct() {
  if [ -x /data/adb/phonebridge/tailscale/direct-start.sh ]; then
    /data/adb/phonebridge/tailscale/direct-start.sh >/dev/null 2>&1
  elif [ -x "$MODDIR/direct-start.sh" ]; then
    sh "$MODDIR/direct-start.sh" >/dev/null 2>&1
  fi
}
( sleep 15; start_tailscale; start_direct ) &

start_daemon() {
  # Grace: fresh daemon gets a full stale window before any
  # watchdog kill can fire (2026-12-24 queue-kill churn had no
  # touch/grace and re-killed every ~22s).
  touch /data/adb/phonebridge/cf-status.txt /data/adb/phonebridge/queue-status.txt 2>/dev/null
  # Start at nice -10 so every thread the Go runtime spawns inherits
  # it; pb_apply_nice (per-TID) in the loop corrects drift/respawns
  # by other starters. Watchdog itself runs at nice 0, so -10 here
  # is absolute, not relative to an already-raised parent.
  if [ -x /system/bin/setsid ]; then
    /system/bin/setsid nice -n -10 busybox setuidgid 0:3005 /data/adb/phonebridge/pbdaemon >> /data/adb/phonebridge/daemon.log 2>&1 &
  else
    nohup nice -n -10 busybox setuidgid 0:3005 /data/adb/phonebridge/pbdaemon >> /data/adb/phonebridge/daemon.log 2>&1 &
  fi
}

# True liveness probe: pidof/ss only prove the process exists and
# the kernel completes handshakes into the listen backlog -- a
# wedged daemon (假死) passes both forever. Send a real ping op to
# the 18711 listener and require a pong within the timeout.
# Unique id per probe: a fixed id would hit the at-most-once ledger
# and write a duplicate-audit line every probe; unique ids cost one
# ledger fsync per probe (probed every ~60s, entries pruned by age).
# Return: 0 alive, 1 probe failed, 2 cannot probe (no token/nc --
# never counted against the daemon).
PB_BB=$(command -v busybox 2>/dev/null || echo /data/adb/phonebridge/tailscale/busybox)
PB_PROBE_OK=0
[ -x "$PB_BB" ] && "$PB_BB" --list 2>/dev/null | grep -qx nc && PB_PROBE_OK=1
probe_daemon() {
  [ "$PB_PROBE_OK" = 1 ] || return 2
  _tok=$(tr -d ' \n\r' 2>/dev/null < /data/adb/phonebridge/tailscale/direct.token)
  [ -n "$_tok" ] || return 2
  _now=$(date +%s)
  _out=$(printf '{"token":"%s","id":"watchdog-ping-%s-%s","ts":%s,"op":"ping"}\n' \
      "$_tok" "$_now" "$$" "$_now" \
    | timeout 5 "$PB_BB" nc -w 3 127.0.0.1 18711 2>/dev/null | head -c 512)
  case "$_out" in *'"ok":true'*pong*) return 0 ;; *) return 1 ;; esac
}

# NOTE: vdhelper (virtual display) is NOT started at boot; pbdaemon
# launches it on demand. Watchdog loop in background, script exits.
(
  LOOP=0
  DAEMON_NEXT=0; DAEMON_DELAY=20; DAEMON_SINCE=0; DAEMON_PID=""
  TS_NEXT=0; TS_DELAY=20; TS_SINCE=0
  DIRECT_NEXT=0; DIRECT_DELAY=20; DIRECT_SINCE=0
  LASTKILL=0
  KILLS=0
  KILLWIN=0
  CFLOG=0
  PROBE_FAIL=0; PROBELOG=0
  while true; do
    if [ -f "$MODDIR/disable" ]; then
      echo "$(date '+%F %T') watchdog: module disabled, exiting" >> /data/adb/phonebridge/daemon.log
      rm -rf "$LOCK"; exit 0
    fi
    LOOP=$((LOOP+1))
    mirror_app_files
    # Periodic log rotation: every 30 loops (~10 min at 20s/loop).
    if [ $((LOOP % 30)) -eq 0 ] && [ -x /data/adb/phonebridge/housekeeping.sh ]; then
      sh /data/adb/phonebridge/housekeeping.sh log-rotate >/dev/null 2>&1
    fi
    # Log rotation: log-rotate.sh owns append-only logs only;
    # audit.log/pbroute.log belong to their writers' rotatingWriter
    # (see log-rotate.sh header). No second truncator here.
    # Watchdog kill policy (2026-12-24 restart-storm fix):
    # Direct 18711 is the primary transport; CF poll and the
    # calendar queue are fallbacks. A stale fallback must NEVER
    # kill the daemon serving direct: on 2026-12-24 a phone DNS
    # outage made cf-status.txt stale and this watchdog killall'd
    # pbdaemon every ~102s (46x), taking direct down with it.
    # CF staleness is now log-only (throttled). Queue staleness
    # kills only when direct is ALSO not listening, with a
    # post-kill grace touch, a 300s minimum kill interval and a
    # cap of 3 kills per 30min (then 10min cool-down).
    NOWS=$(date +%s)
    if pidof pbdaemon >/dev/null 2>&1 && [ -f /data/adb/phonebridge/cf-last-success.txt ]; then
      CFAGE=$(( NOWS - $(stat -c %Y /data/adb/phonebridge/cf-last-success.txt 2>/dev/null || echo 0) ))
      if [ "$CFAGE" -gt 600 ] && [ $((NOWS-CFLOG)) -gt 600 ]; then
        CFLOG=$NOWS
        echo "$(date '+%F %T') watchdog: CF last success stale ${CFAGE}s (fallback down, direct unaffected, NOT restarting)" >> /data/adb/phonebridge/daemon.log
      fi
    fi
    if pidof pbdaemon >/dev/null 2>&1 && [ -f /data/adb/phonebridge/queue-status.txt ]; then
      AGE=$(( NOWS - $(stat -c %Y /data/adb/phonebridge/queue-status.txt 2>/dev/null || echo 0) ))
      if [ "$AGE" -gt 180 ]; then
        if ss -tln 2>/dev/null | grep -q ':18711 '; then
          : # direct serving; queue wedge surfaces via health only
        elif [ $((NOWS-LASTKILL)) -lt 300 ]; then
          : # kill backoff: never churn faster than 300s
        elif [ "$KILLS" -ge 3 ] && [ $((NOWS-KILLWIN)) -lt 1800 ]; then
          : # kill cap: 3 per 30min, then cool down
        else
          if [ $((NOWS-KILLWIN)) -ge 1800 ]; then KILLWIN=$NOWS; KILLS=0; fi
          KILLS=$((KILLS+1)); LASTKILL=$NOWS
          echo "$(date '+%F %T') watchdog: queue heartbeat stale ${AGE}s and direct down, restarting daemon (kill $KILLS/3)" >> /data/adb/phonebridge/daemon.log
          killall pbdaemon 2>/dev/null
          sleep 2
          touch /data/adb/phonebridge/queue-status.txt /data/adb/phonebridge/cf-status.txt 2>/dev/null
        fi
      fi
    fi
    # True-liveness probe (假死 detection): process alive but the
    # 18711 listener/exec core wedged passes pidof+ss forever.
    # Probe every 3 loops (~60s); a fresh pid gets 90s grace before
    # failures count; 3 consecutive probe timeouts (~3min wedged)
    # restart the daemon, under the same kill budget as the queue
    # path (300s min interval, 3 kills/30min) so a probe-kill loop
    # can never storm. Cannot-probe (rc 2) never counts.
    NOWS=$(date +%s)
    DPID=$(pidof pbdaemon 2>/dev/null | cut -d' ' -f1)
    if [ -n "$DPID" ] && [ "$DPID" != "$DAEMON_PID" ]; then
      DAEMON_PID=$DPID; DAEMON_SINCE=$NOWS; PROBE_FAIL=0
    fi
    if [ -n "$DPID" ] && [ $((LOOP % 3)) -eq 0 ] \
       && [ $((NOWS - DAEMON_SINCE)) -ge 90 ]; then
      probe_daemon; PRC=$?
      if [ "$PRC" -eq 0 ]; then
        [ "$PROBE_FAIL" -gt 0 ] && echo "$(date '+%F %T') watchdog: daemon probe recovered after $PROBE_FAIL failures" >> /data/adb/phonebridge/daemon.log
        PROBE_FAIL=0
      elif [ "$PRC" -eq 1 ]; then
        PROBE_FAIL=$((PROBE_FAIL + 1))
        echo "$(date '+%F %T') watchdog: daemon probe FAILED ($PROBE_FAIL/3, pid $DPID alive but 18711 ping unanswered)" >> /data/adb/phonebridge/daemon.log
        if [ "$PROBE_FAIL" -ge 3 ]; then
          if [ $((NOWS-LASTKILL)) -lt 300 ]; then
            : # kill backoff: never churn faster than 300s
          elif [ "$KILLS" -ge 3 ] && [ $((NOWS-KILLWIN)) -lt 1800 ]; then
            if [ $((NOWS-PROBELOG)) -gt 600 ]; then
              PROBELOG=$NOWS
              echo "$(date '+%F %T') watchdog: daemon wedged but kill cap reached (3/30min), cooling down" >> /data/adb/phonebridge/daemon.log
            fi
          else
            if [ $((NOWS-KILLWIN)) -ge 1800 ]; then KILLWIN=$NOWS; KILLS=0; fi
            KILLS=$((KILLS+1)); LASTKILL=$NOWS; PROBE_FAIL=0
            echo "$(date '+%F %T') watchdog: daemon wedged (3 probe timeouts), restarting (kill $KILLS/3)" >> /data/adb/phonebridge/daemon.log
            killall pbdaemon 2>/dev/null
            sleep 2
            killall -9 pbdaemon 2>/dev/null
            touch /data/adb/phonebridge/queue-status.txt /data/adb/phonebridge/cf-status.txt 2>/dev/null
          fi
        fi
      fi
    fi
    # Restart backoff: a crash-looping component is retried with
    # exponential delay (20s -> 300s cap). Delay resets only after
    # 120s CONTINUOUS uptime: resetting on any pidof sighting let a
    # flap-loop (up 1s, die, up 1s) restart every 20s forever and
    # the cap never engaged.
    NOWS=$(date +%s)
    if pidof pbdaemon >/dev/null 2>&1; then
      [ "$DAEMON_SINCE" -eq 0 ] && DAEMON_SINCE=$NOWS
      [ $((NOWS - DAEMON_SINCE)) -ge 120 ] && DAEMON_DELAY=20
    elif [ "$NOWS" -ge "$DAEMON_NEXT" ]; then
      DAEMON_SINCE=0; DAEMON_PID=""
      start_daemon; DAEMON_NEXT=$((NOWS + DAEMON_DELAY))
      DAEMON_DELAY=$((DAEMON_DELAY * 2)); [ "$DAEMON_DELAY" -gt 300 ] && DAEMON_DELAY=300
    else
      DAEMON_SINCE=0; DAEMON_PID=""
    fi
    if pidof tailscaled >/dev/null 2>&1; then
      [ "$TS_SINCE" -eq 0 ] && TS_SINCE=$NOWS
      [ $((NOWS - TS_SINCE)) -ge 120 ] && TS_DELAY=20
    elif [ "$NOWS" -ge "$TS_NEXT" ]; then
      TS_SINCE=0
      start_tailscale; TS_NEXT=$((NOWS + TS_DELAY))
      TS_DELAY=$((TS_DELAY * 2)); [ "$TS_DELAY" -gt 300 ] && TS_DELAY=300
    else
      TS_SINCE=0
    fi
    if ss -tln 2>/dev/null | grep -q '127\.0\.0\.1:18710 '; then
      [ "$DIRECT_SINCE" -eq 0 ] && DIRECT_SINCE=$NOWS
      [ $((NOWS - DIRECT_SINCE)) -ge 120 ] && DIRECT_DELAY=20
    elif [ "$NOWS" -ge "$DIRECT_NEXT" ]; then
      DIRECT_SINCE=0
      start_direct; DIRECT_NEXT=$((NOWS + DIRECT_DELAY))
      DIRECT_DELAY=$((DIRECT_DELAY * 2)); [ "$DIRECT_DELAY" -gt 300 ] && DIRECT_DELAY=300
    else
      DIRECT_SINCE=0
    fi
    # Bridge priority: keep pbdaemon/pbroute/tailscaled at nice -10
    # (定版 2026-12-28), ALL threads: pb_apply_nice renices per
    # TID idempotently; daemon also starts at -10 (start_daemon),
    # pbroute/tailscaled respawns are corrected within one loop.
    pb_apply_nice
    # Bridge independence: clash core
    # death leaves BOX TPROXY capture rules dragging TL direct down
    # (实测停核心 TL 断). Watchdog disarms capture gate when clash
    # is dead so tailscaled traffic flows direct; re-arms when clash
    # returns. User disabling the clash module already cleans rules; disarm
    # is then a no-op. State file avoids repeated calls.
    if pidof clash >/dev/null 2>&1; then
      # Never re-arm capture against user setting: manual marker or
      # proxy_mode=off means capture stays off even if core runs.
      if [ -f /data/adb/phonebridge/.clash-disarmed ] && [ ! -f /data/adb/box_bll/manual ] && ! grep -Eq '^proxy_mode=[[:space:]]*"?off"?[[:space:]]*$' /data/adb/box_bll/scripts/box.config 2>/dev/null; then
        # Marker removed only AFTER arm succeeds, else retry next loop.
        if /data/adb/box_bll/scripts/box.iptables arm >/dev/null 2>&1; then
          rm -f /data/adb/phonebridge/.clash-disarmed
          echo "$(date '+%F %T') watchdog: clash back, capture gate re-armed" >> /data/adb/phonebridge/daemon.log
        else
          echo "$(date '+%F %T') watchdog: capture re-arm FAILED, will retry" >> /data/adb/phonebridge/daemon.log
        fi
      fi
    else
      if [ ! -f /data/adb/phonebridge/.clash-disarmed ] && [ -x /data/adb/box_bll/scripts/box.iptables ]; then
        # Marker written only AFTER disarm succeeds, else retry.
        if /data/adb/box_bll/scripts/box.iptables disarm >/dev/null 2>&1; then
          touch /data/adb/phonebridge/.clash-disarmed
          echo "$(date '+%F %T') watchdog: clash dead, capture gate disarmed to keep TL direct alive" >> /data/adb/phonebridge/daemon.log
        else
          echo "$(date '+%F %T') watchdog: capture disarm FAILED, will retry" >> /data/adb/phonebridge/daemon.log
        fi
      fi
    fi
    # Hook keepalive: CalBridge/island hook live inside Aura; if
    # Aura was killed, relaunch it only while screen is off (never
    # steal foreground), at most once per 10 min. Accessibility
    # service (VD big window) re-enabled if dropped, preserving
    # other services.
    NOW=$(date +%s)
    if ! pidof com.facebook.aura >/dev/null 2>&1; then
      LAST=$(cat /data/adb/phonebridge/.aura-relaunch 2>/dev/null || echo 0)
      case "$LAST" in ''|*[!0-9]*) LAST=0 ;; esac
      WAKE=$(dumpsys power 2>/dev/null | grep -m1 'mWakefulness=')
      case "$WAKE" in
        *Asleep*|*Dozing*)
          if [ $((NOW-LAST)) -gt 600 ]; then
            echo "$(date '+%F %T') watchdog: Aura dead, screen off, relaunching" >> /data/adb/phonebridge/daemon.log
            if am start -a android.intent.action.MAIN -c android.intent.category.LAUNCHER -p com.facebook.aura >/dev/null 2>&1; then
              echo "$NOW" > /data/adb/phonebridge/.aura-relaunch
            fi
          fi ;;
      esac
    fi
    # A11y re-enable check throttled to ~5min: every-loop settings
    # calls hammer system_server's shell-command binder interface.
    if [ $((LOOP % 15)) -eq 1 ]; then
      A11Y=$(settings get secure enabled_accessibility_services 2>/dev/null)
      case "$A11Y" in
        *com.phonebridge.auranotify*) ;;
        "") echo "$(date '+%F %T') watchdog: a11y read empty (ambiguous), not overwriting" >> /data/adb/phonebridge/daemon.log ;;
        null)
          settings put secure enabled_accessibility_services "com.phonebridge.auranotify/com.phonebridge.auranotify.CapsuleService" 2>/dev/null
          settings put secure accessibility_enabled 1 2>/dev/null ;;
        *)
          settings put secure enabled_accessibility_services "$A11Y:com.phonebridge.auranotify/com.phonebridge.auranotify.CapsuleService" 2>/dev/null
          settings put secure accessibility_enabled 1 2>/dev/null ;;
      esac
    fi
    sleep 20
  done
) &
exit 0
