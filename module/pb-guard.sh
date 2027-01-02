#!/system/bin/sh
# pb-guard: route guard + clash-direct guard, ONE process.
# Merged 阶段3 (2026-12-30): one file, subcommand dispatch;
# old filenames remain as thin shims for runtime compat.
# Unified single process (2027-01-02): route sentinel and clash
# config/selector checks share one 10s loop, still independent of
# pbdaemon/pbroute. Clash repair work (sleep 3 + fix + reload, up
# to ~30s worst case) runs in a transient child so it can never
# delay the route sentinel tick; backoff is a next-retry timestamp
# in the parent, not a blocking sleep.


guard_route() {
PB_CONSTANTS=/data/adb/modules/phonebridge/pb-constants.sh
if [ -f "$PB_CONSTANTS" ] && sh -n "$PB_CONSTANTS" 2>/dev/null; then
  . "$PB_CONSTANTS"
fi
command -v pb_clash_armed >/dev/null 2>&1 || {
  PB_CONSTANTS_FALLBACK=1
  pb_clash_armed() {
    if [ -n "$PB_CONSTANTS_FALLBACK" ]; then
      PB_CONSTANTS_FALLBACK=
      rlog "pb-constants missing/broken: clash_armed fallback=not_armed, guard keeps running"
    fi
    return 1
  }
}
# TL exit peer comes from bridge.conf via pb-constants.sh
# (PB_TL_PEER_HOST/PORT); empty = tailscaled socks direct.
PB_VM_EXIT_IP=${PB_TL_PEER_HOST:-}
PB_VM_EXIT_PORT=${PB_TL_PEER_PORT:-18082}
case "$PB_VM_EXIT_PORT" in ''|*[!0-9]*) PB_VM_EXIT_PORT=18082 ;; esac
# pb-route-guard: Aura/FCM routing only (GPT/Google dropped 2026-12-28,
# bridge no longer captures them; clash-on they ride core proxy).
# 定版 2026-12-29: 开核心不用自动改道,只有用不了才改道走核心.
# Guard stays ARMED whether clash core is on or off: Aura CF->TL and
# FCM v6/v4->TL strategy unchanged, clash is only pbroute's last
# fallback (dialClash after CF/TL fail). No disarm-on-clash. Capture
# is uid-scoped (Aura 80/443, GMS 5228-5230) so other apps keep
# riding clash core when it is on; BOX_LOCAL head exemptions keep
# Aura/FCM/root out of clash capture. Root bypasses (bridge safe).
PB=/data/adb/phonebridge
BIN=$PB/pbroute
MODBIN=/data/adb/modules/phonebridge/pbroute
R_LOG=$PB/pb-route-guard.log
BYPASS=67108864
PORT=18083
IPT="iptables -w 5"
IP6T="ip6tables -w 5"

rlog() { echo "$(date '+%m-%d %H:%M:%S') $*" >> "$R_LOG"; }


DAEMON_SIG=""
ensure_daemon() {
  if [ -f "$MODBIN" ]; then
    # Poll every 10s: stat signature (size+mtime of both binaries)
    # first; full md5 of two binaries only when the signature moved.
    _sig="$(stat -c '%s:%Y' "$MODBIN" 2>/dev/null)/$(stat -c '%s:%Y' "$BIN" 2>/dev/null)"
    if [ "$_sig" != "$DAEMON_SIG" ]; then
    mod_md5=$(md5sum "$MODBIN" 2>/dev/null | cut -d' ' -f1)
    bin_md5=$(md5sum "$BIN" 2>/dev/null | cut -d' ' -f1)
    if [ -z "$mod_md5" ]; then
      rlog "pbroute sync skipped: module md5 unreadable"
    elif [ "$mod_md5" != "$bin_md5" ]; then
      if cp -f "$MODBIN" "$BIN.tmp" && chmod 700 "$BIN.tmp" \
         && [ "$(md5sum "$BIN.tmp" 2>/dev/null | cut -d' ' -f1)" = "$mod_md5" ] \
         && mv -f "$BIN.tmp" "$BIN"; then
        bin_md5=$mod_md5
        rlog "pbroute binary synced from module (md5 verified)"
        oldpid=$(cat "$PB/pbroute.pid" 2>/dev/null)
        case "$oldpid" in ''|*[!0-9]*) oldpid="" ;; esac
        if [ -n "$oldpid" ] && kill -0 "$oldpid" 2>/dev/null \
           && grep -qa pbroute "/proc/$oldpid/cmdline" 2>/dev/null; then
          kill "$oldpid" 2>/dev/null
          n=0; while kill -0 "$oldpid" 2>/dev/null && [ $n -lt 3 ]; do sleep 1; n=$((n+1)); done
          if kill -0 "$oldpid" 2>/dev/null \
             && grep -qa pbroute "/proc/$oldpid/cmdline" 2>/dev/null; then
            kill -9 "$oldpid" 2>/dev/null; sleep 1
          fi
          kill -0 "$oldpid" 2>/dev/null && rlog "pbroute old pid=$oldpid still alive after kill"
        fi
      else
        rm -f "$BIN.tmp"; rlog "pbroute sync FAILED (cp/md5/mv), keeping old binary"
      fi
    fi
    # Re-stat after any sync so the cached signature matches disk;
    # on sync failure keep old signature so next poll retries md5.
    if [ -n "$mod_md5" ] && [ "$mod_md5" = "$bin_md5" ]; then
      DAEMON_SIG="$(stat -c '%s:%Y' "$MODBIN" 2>/dev/null)/$(stat -c '%s:%Y' "$BIN" 2>/dev/null)"
    fi
    fi
  fi
  [ -x "$BIN" ] || return 1
  pid=$(cat "$PB/pbroute.pid" 2>/dev/null)
  case "$pid" in ''|*[!0-9]*) pid="" ;; esac
  if [ -n "$pid" ] && kill -0 "$pid" 2>/dev/null \
     && grep -qa pbroute "/proc/$pid/cmdline" 2>/dev/null; then return 0; fi
  nohup "$BIN" >/dev/null 2>&1 &
  newpid=$!
  echo "$newpid" > "$PB/pbroute.pid"
  # toybox renice -n is relative: apply delta to reach -10, not -10 again
  cur=$(awk '{print $19}' "/proc/$newpid/stat" 2>/dev/null)
  case "$cur" in ''|*[!0-9-]*) ;; *) renice -n $((-10 - cur)) -p "$newpid" 2>/dev/null ;; esac
  sleep 1
  if kill -0 "$newpid" 2>/dev/null; then
    rlog "pbroute started pid=$newpid"
  else
    rlog "pbroute FAILED to stay up pid=$newpid"; return 1
  fi
}


disarm_one() {
  IPTC=$1
  while $IPTC -t mangle -C OUTPUT -j PBROUTE_OUT 2>/dev/null; do
    $IPTC -t mangle -D OUTPUT -j PBROUTE_OUT 2>/dev/null || break
  done
  while $IPTC -t mangle -C PREROUTING -j PBROUTE_PRE 2>/dev/null; do
    $IPTC -t mangle -D PREROUTING -j PBROUTE_PRE 2>/dev/null || break
  done
  $IPTC -t mangle -F PBROUTE_OUT 2>/dev/null
  $IPTC -t mangle -F PBROUTE_PRE 2>/dev/null
}
arm_v4() {
  $IPT -t nat -N PBROUTE_OUT 2>/dev/null
  $IPT -t nat -F PBROUTE_OUT 2>/dev/null
  $IPT -t nat -A PBROUTE_OUT -m mark --mark $BYPASS/$BYPASS -j RETURN
  $IPT -t nat -A PBROUTE_OUT -m owner --uid-owner 0 -j RETURN
  for net in 0.0.0.0/8 10.0.0.0/8 100.64.0.0/10 127.0.0.0/8 169.254.0.0/16 172.16.0.0/12 192.168.0.0/16 198.18.0.0/15 224.0.0.0/4 240.0.0.0/4; do
    $IPT -t nat -A PBROUTE_OUT -d $net -j RETURN
  done
  # uid-scoped capture (2026-12-29): only Aura 80/443 + GMS
  # 5228-5230 enter pbroute; every other app is untouched, so
  # clash-on GPT/Google/etc still ride the core proxy groups.
  for uid in $(aura_uids); do
    for p in 80 443; do
      $IPT -t nat -A PBROUTE_OUT -p tcp --dport $p -m owner --uid-owner $uid -j REDIRECT --to-ports $PORT
    done
  done
  for uid in $(gms_uids); do
    for p in 5228 5229 5230; do
      $IPT -t nat -A PBROUTE_OUT -p tcp --dport $p -m owner --uid-owner $uid -j REDIRECT --to-ports $PORT
    done
  done
  $IPT -t nat -C OUTPUT -j PBROUTE_OUT 2>/dev/null || $IPT -t nat -I OUTPUT 1 -j PBROUTE_OUT
}

aura_uids() {
  uids=""
  for d in /data/data/com.facebook.aura /data/user/999/com.facebook.aura; do
    u=$(stat -c %u "$d" 2>/dev/null)
    case "$u" in ''|0|*[!0-9]*) ;; *) uids="$uids $u" ;; esac
  done
  echo $uids | tr ' ' '\n' | sort -u | tr '\n' ' '
}
gms_uids() {
  uids=""
  for d in /data/data/com.google.android.gms /data/user/999/com.google.android.gms; do
    u=$(stat -c %u "$d" 2>/dev/null)
    case "$u" in ''|0|*[!0-9]*) ;; *) uids="$uids $u" ;; esac
  done
  echo $uids | tr ' ' '\n' | sort -u | tr '\n' ' '
}

# Clash-on exemptions (2026-12-29): insert RETURN rules at the head
# of clash's BOX_LOCAL (v4+v6) so Aura/FCM/root never get the clash
# fwmark; pbroute strategy then applies unchanged with core on, and
# pbroute dials clash socks only as last fallback. Surfing/box may
# recreate BOX_LOCAL on core start, so the loop re-ensures this;
# sentinel = root rule (inserted last, at head): gone => reinsert all.
EXEMPT_PID=""; EXEMPT_LAST=0
# Position sentinel (2026-12-30, #1050/#1051): existence of the uid0
# RETURN is NOT enough -- box.iptables' atomic root bypass sits AFTER
# SURF_GATE, so a recreated chain can hold a uid0 rule while root
# traffic is already captured. Our set is inserted at the head with
# uid0 first, so the first BOX_LOCAL rule must be exactly that rule;
# anything else first (gate/capture jump, empty chain) means the head
# set is gone or displaced and the full re-ensure must run now.
# Missing chain = nothing to fix yet (no capture via BOX_LOCAL), pass.
exempt_head_ok() {
  _out=$($1 -t mangle -S BOX_LOCAL 2>/dev/null) || return 0
  _first=$(printf '%s\n' "$_out" | grep '^-A BOX_LOCAL' | head -n 1)
  [ "$_first" = "-A BOX_LOCAL -m owner --uid-owner 0 -j RETURN" ]
}
ensure_clash_exempt() {
  _cpid=$(pidof clash 2>/dev/null | awk '{print $1}')
  [ -n "$_cpid" ] || { EXEMPT_PID=""; return 0; }
  # Full check is ~22 iptables -C per family; only re-run when clash
  # restarted (pid changed, BOX_LOCAL may be recreated) or every 60s.
  # Between full checks, every 10s poll runs the cheap position
  # sentinel (one -S per family): head displaced => full re-ensure
  # immediately, so a same-pid chain rebuild window is ~10s, not 60s.
  _now=$(date +%s)
  if [ "$_cpid" = "$EXEMPT_PID" ] && [ $((_now - EXEMPT_LAST)) -lt 60 ]; then
    if exempt_head_ok "$IPT" && exempt_head_ok "$IP6T"; then
      return 0
    fi
    rlog "clash exempt sentinel: BOX_LOCAL head displaced (uid0 not first), full re-ensure now"
  fi
  EXEMPT_PID=$_cpid; EXEMPT_LAST=$_now
  for IPTC in "$IPT" "$IP6T"; do
    $IPTC -t mangle -S BOX_LOCAL >/dev/null 2>&1 || continue
    # Sentinel is the WHOLE set (root + Aura 80/443 + GMS 5228-5230)
    # at the head, not just existence: a partial flush or a displaced
    # head (uid0 present but after the gate) must reinsert the rest.
    ok=1
    exempt_head_ok "$IPTC" || ok=0
    $IPTC -t mangle -C BOX_LOCAL -m owner --uid-owner 0 -j RETURN 2>/dev/null || ok=0
    if [ $ok = 1 ]; then
      for uid in $(aura_uids); do for p in 80 443; do
        $IPTC -t mangle -C BOX_LOCAL -p tcp --dport $p -m owner --uid-owner $uid -j RETURN 2>/dev/null || ok=0
      done; done
      for uid in $(gms_uids); do for p in 5228 5229 5230; do
        $IPTC -t mangle -C BOX_LOCAL -p tcp --dport $p -m owner --uid-owner $uid -j RETURN 2>/dev/null || ok=0
      done; done
    fi
    [ $ok = 1 ] && continue
    # Clear any partial set first so reinsert never stacks duplicates.
    while $IPTC -t mangle -D BOX_LOCAL -m owner --uid-owner 0 -j RETURN 2>/dev/null; do :; done
    for uid in $(aura_uids); do for p in 80 443; do
      while $IPTC -t mangle -D BOX_LOCAL -p tcp --dport $p -m owner --uid-owner $uid -j RETURN 2>/dev/null; do :; done
    done; done
    for uid in $(gms_uids); do for p in 5228 5229 5230; do
      while $IPTC -t mangle -D BOX_LOCAL -p tcp --dport $p -m owner --uid-owner $uid -j RETURN 2>/dev/null; do :; done
    done; done
    for uid in $(gms_uids); do
      for p in 5228 5229 5230; do
        $IPTC -t mangle -I BOX_LOCAL 1 -p tcp --dport $p -m owner --uid-owner $uid -j RETURN 2>/dev/null
      done
    done
    for uid in $(aura_uids); do
      for p in 80 443; do
        $IPTC -t mangle -I BOX_LOCAL 1 -p tcp --dport $p -m owner --uid-owner $uid -j RETURN 2>/dev/null
      done
    done
    $IPTC -t mangle -I BOX_LOCAL 1 -m owner --uid-owner 0 -j RETURN 2>/dev/null
    rlog "clash exempt ensured ($IPTC BOX_LOCAL head: root/Aura/FCM)"
  done
}

disarm_v4() {
  while $IPT -t nat -C OUTPUT -j PBROUTE_OUT 2>/dev/null; do
    $IPT -t nat -D OUTPUT -j PBROUTE_OUT 2>/dev/null || break
  done
  $IPT -t nat -F PBROUTE_OUT 2>/dev/null
}

uid_warn_check() {
  _au=$(aura_uids); _gu=$(gms_uids); _uw=""
  [ -z "$_au" ] && _uw="$_uw aura"
  [ -z "$_gu" ] && _uw="$_uw gms"
  if [ -n "$_uw" ]; then
    echo "missing:$_uw" > "$PB/pbroute.capture-state" 2>/dev/null
    if [ "$UID_WARN_STATE" != "$_uw" ]; then
      rlog "WARN capture not effective: uid not found for$_uw (app not installed/first-open pending?); armed but those apps are NOT captured"
      UID_WARN_STATE=$_uw
    fi
  else
    echo ok > "$PB/pbroute.capture-state" 2>/dev/null
    [ -n "$UID_WARN_STATE" ] && rlog "capture uid recovered (aura=$_au gms=$_gu)"
    UID_WARN_STATE=""
  fi
}
UID_WARN_STATE=""
arm() {
  ensure_daemon || { rlog "arm: no daemon"; return 1; }
  # Core dead but capture/DNS-hijack jumps may remain (kill -9, crash):
  # traffic/DNS would enter dead clash ports. Remove jumps only;
  # box.service start re-creates them via box.iptables enable.
  if ! pidof clash >/dev/null 2>&1; then
    while timeout 5 $IPT -t mangle -C OUTPUT -j BOX_LOCAL 2>/dev/null; do
      timeout 5 $IPT -t mangle -D OUTPUT -j BOX_LOCAL 2>/dev/null || break
      rlog "removed stale BOX_LOCAL jump (clash dead)"
    done
    while timeout 5 $IPT -t nat -C OUTPUT -j CLASH_DNS_LOCAL 2>/dev/null; do
      timeout 5 $IPT -t nat -D OUTPUT -j CLASH_DNS_LOCAL 2>/dev/null || break
      rlog "removed stale CLASH_DNS_LOCAL jump (clash dead)"
    done
  fi
  arm_v4
  arm_fcm6
  ensure_clash_exempt
  uid_warn_check
  echo armed > "$PB/pbroute.state"
  # QUIC drop removed 2026-12-28: GPT/Google no longer captured, udp/443 left alone.
}

# Legacy PBROUTE6_OUT chain (arm side removed 1.2.84, v6 direct
# allowed): disarm still clears stock jumps/chains on uninstall.
disarm_v6_reject() {
  while $IP6T -C OUTPUT -j PBROUTE6_OUT 2>/dev/null; do
    $IP6T -D OUTPUT -j PBROUTE6_OUT 2>/dev/null || break
  done
  $IP6T -F PBROUTE6_OUT 2>/dev/null
  disarm_one "$IP6T"
}
# FCM IPv6 first (三条腿 d, 2026-12-28): GMS MCS uses a dual-stack
# socket and picks v4-mapped or v6 nondeterministically per reconnect
# (03:39 v4 via pbroute/TL, ~04:00 v6 direct, same process). Reject
# NEW v4 5228-5230 from GMS uids fast so MCS falls to the v6 address
# (direct, PBROUTE6_OUT empty). Established conns untouched (ctstate
# NEW only). Filter OUTPUT runs after nat REDIRECT, so the captured
# form arrives as dport 18083 with ctorigdstport 5228-5230; the direct
# form (pbroute jump momentarily missing) is dport 5228-5230 itself.
# Fallback: fcm_watchdog lifts this block if no ESTAB (60s lift,
# 240s probe),
# restoring v4 -> pbroute TL -> clash-socks(last). Same clash on/off.
FCM6_LIFT_FILE="$PB/fcm6-lift-until"
fcm6_lifted() {
  u=$(cat "$FCM6_LIFT_FILE" 2>/dev/null)
  [ -n "$u" ] && [ "$(date +%s)" -lt "$u" ] 2>/dev/null
}
arm_fcm6() {
  if fcm6_lifted; then
    rlog "fcm6: lift window active, v4 block not armed"
    return 0
  fi
  $IPT -N PBFCM6_OUT 2>/dev/null
  $IPT -F PBFCM6_OUT 2>/dev/null
  uids=""
  for d in /data/data/com.google.android.gms /data/user/999/com.google.android.gms; do
    u=$(stat -c %u "$d" 2>/dev/null)
    case "$u" in ''|0|*[!0-9]*) ;; *) uids="$uids $u" ;; esac
  done
  for uid in $uids; do
    for p in 5228 5229 5230; do
      $IPT -A PBFCM6_OUT -p tcp --dport $p -m owner --uid-owner $uid \
        -m conntrack --ctstate NEW -j REJECT --reject-with tcp-reset 2>/dev/null
      $IPT -A PBFCM6_OUT -p tcp --dport $PORT -m owner --uid-owner $uid \
        -m conntrack --ctstate NEW --ctorigdstport $p \
        -j REJECT --reject-with tcp-reset 2>/dev/null
    done
  done
  $IPT -C OUTPUT -j PBFCM6_OUT 2>/dev/null || $IPT -I OUTPUT 1 -j PBFCM6_OUT
}
disarm_fcm6() {
  while $IPT -C OUTPUT -j PBFCM6_OUT 2>/dev/null; do
    $IPT -D OUTPUT -j PBFCM6_OUT 2>/dev/null || break
  done
  $IPT -F PBFCM6_OUT 2>/dev/null
}

disarm() {
  disarm_fcm6
  disarm_v4
  disarm_one "$IPT"
  disarm_v6_reject
  while $IPT -C OUTPUT -p udp --dport 443 -m owner ! --uid-owner 0 -j DROP 2>/dev/null; do
    $IPT -D OUTPUT -p udp --dport 443 -m owner ! --uid-owner 0 -j DROP 2>/dev/null || break
  done
  while $IP6T -C OUTPUT -p udp --dport 443 -m owner ! --uid-owner 0 -j DROP 2>/dev/null; do
    $IP6T -D OUTPUT -p udp --dport 443 -m owner ! --uid-owner 0 -j DROP 2>/dev/null || break
  done
  echo disarmed > "$PB/pbroute.state"
}

route_oneshot() {
case "${1:-}" in
  arm)
    if [ -f /data/adb/modules/phonebridge/disable ]; then
      echo "module disabled: arm refused (disarm/status still allowed)"; return 1
    fi
    arm; rlog "manual arm"; return 0 ;;
  disarm) disarm; rlog "manual disarm"; return 0 ;;
  status) cat "$PB/pbroute.state" 2>/dev/null; pb_clash_armed && echo clash_armed || echo clash_not_armed
    [ -z "$(aura_uids)" ] && echo "WARN capture not effective: Aura uid not found"
    [ -z "$(gms_uids)" ] && echo "WARN capture not effective: GMS uid not found"
    return 0 ;;
  "") ;;
  *) echo "usage: $0 [arm|disarm|status]" >&2; return 2 ;;
esac
}

# --- FCM 5228 watchdog (2026-12-26) ---
# GMS MCS backoff after TL outage can leave 5228 down 30min+ even
# after TL recovers (rep=1 era). If armed and no ESTAB :5228 for
# >240s, probe TL double-socks to mtalk; only if probe TLS ok,
# kill u0 GMS main (system respawns, MCS reconnects at once,
# verified 2026-12-26). Rate-limit 900s, boot grace 300s.
FCM_GUARD_START=$(date +%s)
FCM_MISSING_SINCE=0
FCM_LAST_TRIGGER=0
fcm_watchdog() {
  now=$(date +%s)
  if ss -tn state established 2>/dev/null | grep -Eq ':(5228|5229|5230)([[:space:]]|$)'; then
    FCM_MISSING_SINCE=0
    FCM_TRIGGER_GAP=900
    # lift window over and block jump gone: re-arm v6-first
    # (NEW only, an established v4/TL conn is not cut).
    if ! fcm6_lifted && ! $IPT -C OUTPUT -j PBFCM6_OUT 2>/dev/null; then
      arm_fcm6
      rlog "fcm6: v4 block re-armed (lift expired, 5228-5230 ESTAB)"
    fi
    return 0
  fi
  [ "$FCM_MISSING_SINCE" = 0 ] && FCM_MISSING_SINCE=$now
  [ $((now - FCM_GUARD_START)) -lt 300 ] && return 0
  # 策略(2026-12-29): FCM v6->v4->TL, 不踢已建立连接;
  # 断开分级退避: 缺失60s先放行v4(->pbroute TL), 240s才探活/
  # 触发重连, 触发间隔900s起倍增上限3600s.
  if [ $((now - FCM_MISSING_SINCE)) -ge 60 ] && $IPT -C OUTPUT -j PBFCM6_OUT 2>/dev/null; then
    echo $((now + 900)) > "$FCM6_LIFT_FILE"
    disarm_fcm6
    rlog "fcm6: no 5228-5230 ESTAB >60s, v4 block lifted 900s (v6->v4->TL)"
  fi
  [ $((now - FCM_MISSING_SINCE)) -lt 240 ] && return 0
  [ $((now - FCM_LAST_TRIGGER)) -lt ${FCM_TRIGGER_GAP:-900} ] && return 0
  if [ -n "$PB_VM_EXIT_IP" ]; then
    tls=$(timeout 20 curl -sk -o /dev/null -w '%{time_appconnect}' \
      --preproxy socks5://127.0.0.1:1055 \
      --proxy socks5h://$PB_VM_EXIT_IP:$PB_VM_EXIT_PORT \
      https://mtalk.google.com:5228/ 2>/dev/null)
  else
    tls=$(timeout 20 curl -sk -o /dev/null -w '%{time_appconnect}' \
      --proxy socks5h://127.0.0.1:1055 \
      https://mtalk.google.com:5228/ 2>/dev/null)
  fi
  case "$tls" in
    ''|0|0.000000)
      rlog "fcm-watchdog: 5228-5230 missing, TL probe fail tls=$tls, wait"
      FCM_MISSING_SINCE=$now
      return 0 ;;
  esac
  # ARGS, not NAME: toybox ps NAME is kernel comm truncated to 15
  # chars (com.google.andr), so NAME matching was always-false and
  # the watchdog kill never fired.
  gpid=$(ps -A -o PID,USER,ARGS 2>/dev/null | \
    awk '$2 ~ /^u0_/ && $3 == "com.google.android.gms" {print $1; exit}')
  if [ -n "$gpid" ]; then
    kill "$gpid" 2>/dev/null
    rlog "fcm-watchdog: 5228-5230 missing >240s, TL probe tls=$tls ok, killed GMS pid=$gpid to trigger MCS reconnect"
  else
    rlog "fcm-watchdog: 5228-5230 missing, TL ok, GMS pid not found"
  fi
  FCM_LAST_TRIGGER=$now
  FCM_MISSING_SINCE=$now
  FCM_TRIGGER_GAP=$(( ${FCM_TRIGGER_GAP:-900} * 2 ))
  [ "$FCM_TRIGGER_GAP" -gt 3600 ] && FCM_TRIGGER_GAP=3600
}

R_STATE=""
route_tick() {
  # 定版 2026-12-29: always armed, clash on or off; clash is
  # pbroute's last fallback only, never auto-carries Aura/FCM.
  want=armed
  if [ "$want" != "$R_STATE" ]; then
    arm
    rlog "state -> $want (clash_last)"
    R_STATE=$want
  elif [ "$want" = armed ]; then
    ensure_clash_exempt
    ensure_daemon
    # Guard must NOT keep the clash core alive (2026-12-25): core
    # running is the user's choice. The old stale-copy grep/replace
    # anti-regression block was removed 2027-01-01 (audit: 0 triggers
    # ever; service.sh atomically reinstalls this file from the
    # module copy every boot, so a stale service.d copy cannot
    # survive a reboot and hot deploys replace all copies).
    # chains may be flushed by netd/box; re-check jump presence
    $IPT -t nat -C OUTPUT -j PBROUTE_OUT 2>/dev/null || { arm; rlog "re-arm (jump missing)"; }
    if ! fcm6_lifted && ! $IPT -C OUTPUT -j PBFCM6_OUT 2>/dev/null; then
      arm_fcm6; rlog "fcm6: re-arm (jump missing)"
    fi
    fcm_watchdog
    uid_warn_check
  fi
}

}



guard_clash() {
# disable blocks automatic work (start/daemon/once/apply-routes);
# check/status/stop stay usable so a disabled module can be inspected
# and its daemon actually stopped.
case "${1:-start}" in
  check|status|stop) ;;
  *) [ -f /data/adb/modules/phonebridge/disable ] && exit 0 ;;
esac
PB_CONSTANTS=/data/adb/modules/phonebridge/pb-constants.sh
if [ -f "$PB_CONSTANTS" ] && sh -n "$PB_CONSTANTS" 2>/dev/null; then
  . "$PB_CONSTANTS"
fi
# clash-direct guard: after a clash subscription/config overwrite,
# re-assert the bridge red lines and hot-reload. Everything
# user-specific comes from bridge.conf (see pb-constants.sh):
#   rules: PROCESS-NAME,tailscaled,DIRECT
#          PROCESS-NAME,pbdaemon,DIRECT
#          DOMAIN-SUFFIX,<PB_CF_DOMAIN>,DIRECT        (if set)
#          DOMAIN-SUFFIX,<each PB_DIRECT_SUFFIXES>,<PB_CLASH_DIRECT_GROUP>
#          DOMAIN,mtalk.google.com,<PB_CLASH_FCM_GROUP> (if TL peer set)
#   dns.fake-ip-filter: +.workers.dev / +.tailscale.com / +.ts.net
#                       / +.<PB_CF_DOMAIN> (if set)
#   log-level: <PB_CLASH_LOG_LEVEL>
#   TL exit chain (if PB_TL_PEER set):
#     <PB_CLASH_DIALER_NAME> (socks5 127.0.0.1:1055)
#       -> <PB_CLASH_EXIT_NAME> (socks5 peer, dialer-proxy)
#     + <PB_CLASH_FCM_GROUP> select group [exit, fallback?]
#   Reject-first groups (if PB_CLASH_REJECT_GROUPS/NAME set):
#     those groups keep the reject entry first in proxies.
# Mechanism: daemon loop checks read-only every 10s; on missing
# items it waits 3s, re-checks, then awk-generates a repaired file
# -> full re-check + clash -t -> backup -> atomic mv -> PUT
# /configs hot reload. All-present = no write, no reload, no loop.
# The clash API secret is read in-process only, never logged.
# Usage: pb-guard.sh clash [start|daemon|once|check|status|stop|apply-routes]

CFG=${PB_CLASH_CFG:-/data/adb/box_bll/clash/config.yaml}
CLASH_DIR=${PB_CLASH_DIR:-/data/adb/box_bll/clash}
CLASH_BIN=${PB_CLASH_BIN:-/data/adb/box_bll/bin/clash}
PB_HOME=${PB_HOME:-/data/adb/phonebridge}
C_LOG=$PB_HOME/clash-direct-guard.log
C_PIDFILE=$PB_HOME/clash-direct-guard.pid
C_STATE=$PB_HOME/clash-direct-guard.state
C_FIXLOCK=$PB_HOME/.clash-guard-fix.lock
POLL=10
# TL-dependent items only exist when an exit peer is configured.
TL_ON=0; [ -n "$PB_TL_PEER_HOST" ] && TL_ON=1
# Empty fallback = DIRECT member: panel FCM off switches the clash
# group to DIRECT (direct/system-default semantics), on switches
# back to the TL exit. Never a no-op.
FCM_FALLBACK_EFF=${PB_CLASH_FCM_FALLBACK:-DIRECT}
FCM_PROXIES="[$PB_CLASH_EXIT_NAME, $FCM_FALLBACK_EFF]"

clog() {
  mkdir -p "$PB_HOME" 2>/dev/null
  echo "$(date '+%F %T') $*" >> "$C_LOG"
  echo "$*"
}


# Reject-first auto-detect (only fills what bridge.conf left empty):
# groups whose name contains 特殊/广告/拦截/reject and whose proxies
# contain a REJECT-class item (REJECT/REJECT-DROP/拒绝/禁止), or the
# configured reject name. Nothing detected = maintain nothing.
# Sets REJ_G_EFF / REJ_N_EFF. $1 = config file.
detect_reject_file() {
  REJ_G_EFF=$PB_CLASH_REJECT_GROUPS; REJ_N_EFF=$PB_CLASH_REJECT_NAME
  [ -n "$REJ_G_EFF" ] && [ -n "$REJ_N_EFF" ] && return 0
  [ -f "$1" ] || return 0
  _det=$(awk -v cfg_g="$PB_CLASH_REJECT_GROUPS" -v cfg_n="$PB_CLASH_REJECT_NAME" '
    function trim(s,   q) { gsub(/^[[:space:]]+|[[:space:]]+$/, "", s);
      q = sprintf("%c", 39)
      if (substr(s,1,1)=="\"" || substr(s,1,1)==q) s=substr(s,2)
      if (substr(s,length(s),1)=="\"" || substr(s,length(s),1)==q) s=substr(s,1,length(s)-1)
      return s }
    function name_of(line,   s) {
      if (!match(line, /name:[[:space:]]*/)) return ""
      s = substr(line, RSTART + RLENGTH)
      sub(/[,}].*$/, "", s); return trim(s) }
    function add_items(str,   n, a, i, it) {
      n = split(str, a, ",")
      for (i=1;i<=n;i++) { it = trim(a[i]); if (it != "")
        items[cur] = items[cur] "|" it } }
    /^[A-Za-z][A-Za-z0-9_-]*:/ { in_g = ($0 ~ /^proxy-groups:/); cur=""; in_list=0; next }
    !in_g { next }
    /^[[:space:]]*-[[:space:]]*\{?[[:space:]]*name:/ {
      cur = name_of($0); in_list=0
      if (!(cur in seen)) { seen[cur]=1; names[++nn]=cur }
      if (match($0, /proxies:[[:space:]]*\[/)) {
        s = substr($0, RSTART + RLENGTH); sub(/\].*$/, "", s); add_items(s) }
      next }
    cur != "" && /proxies:[[:space:]]*\[/ {
      s = $0; sub(/^.*proxies:[[:space:]]*\[/, "", s); sub(/\].*$/, "", s)
      add_items(s); in_list=0; next }
    cur != "" && /proxies:[[:space:]]*$/ { in_list=1; next }
    cur != "" && in_list && /^[[:space:]]*-[[:space:]]/ {
      s = $0; sub(/^[[:space:]]*-[[:space:]]*/, "", s); sub(/[[:space:]]*#.*$/, "", s)
      it = trim(s); if (it != "") items[cur] = items[cur] "|" it
      next }
    cur != "" && in_list && !/^[[:space:]]*$/ { in_list=0 }
    END {
      ng = split(cfg_g, cg, ",")
      for (k=1;k<=nn;k++) {
        g = names[k]
        if (g ~ /[ ,]/) continue
        if (cfg_g != "") { ok=0; for (i=1;i<=ng;i++) if (cg[i]==g) ok=1; if (!ok) continue }
        else if (g !~ /(特殊|广告|拦截|[Rr]eject)/) continue
        m = split(items[g], a, "|"); hit=""
        for (i=1;i<=m;i++) {
          if (cfg_n != "") { if (a[i]==cfg_n) hit=a[i] }
          else if (a[i]=="REJECT" || a[i]=="REJECT-DROP" || a[i] ~ /(拒绝|禁止)/ || a[i] ~ /^[Rr]eject/) hit=a[i]
          if (hit=="REJECT") break }
        if (hit == "") continue
        if (chosen == "") chosen = hit
        if (hit != chosen) continue
        out = out (out==""?"":",") g
      }
      if (out != "") printf "%s\t%s", out, (cfg_n!=""?cfg_n:chosen)
    }' "$1" 2>/dev/null)
  if [ -n "$_det" ]; then
    REJ_G_EFF=${_det%%	*}; REJ_N_EFF=${_det##*	}
  fi
}

# Missing-item tokens (space separated), empty = all present. $1=file
check_missing() {
  [ -f "$1" ] || { echo "config-missing"; return 0; }
  detect_reject_file "$1"
  awk -v cfdom="$PB_CF_DOMAIN" -v direct_suffixes="$PB_DIRECT_SUFFIXES" \
      -v direct_group="$PB_CLASH_DIRECT_GROUP" \
      -v exit_name="$PB_CLASH_EXIT_NAME" -v dialer_name="$PB_CLASH_DIALER_NAME" \
      -v fcm_group="$PB_CLASH_FCM_GROUP" -v fcm_fallback="$FCM_FALLBACK_EFF" \
      -v fcm_ruleset="$PB_CLASH_FCM_RULESET" -v tl_on="$TL_ON" \
      -v peer_port="$PB_TL_PEER_PORT" -v log_level="$PB_CLASH_LOG_LEVEL" \
      -v reject_groups="$REJ_G_EFF" \
      -v reject_name="$REJ_N_EFF" '
    BEGIN {
      in_webui=0; in_fake=0; in_rules=0; fake_ind=-1
      nds = split(direct_suffixes, ds, ",")
      nrg = split(reject_groups, rg, ",")
      for (i=1;i<=nrg;i++) if (rg[i] != "") rej[rg[i]]=0
    }
    function ind(s) { match(s, /^ */); return RLENGTH }
    function trim(s,   q) { gsub(/^[[:space:]]+|[[:space:]]+$/, "", s);
      q = sprintf("%c", 39)
      if (substr(s,1,1)=="\"" || substr(s,1,1)==q) s=substr(s,2)
      if (substr(s,length(s),1)=="\"" || substr(s,length(s),1)==q) s=substr(s,1,length(s)-1)
      return s }
    function name_of(line,   s) {
      if (!match(line, /name:[[:space:]]*/)) return ""
      s = substr(line, RSTART + RLENGTH); sub(/[,}].*$/, "", s)
      return trim(s) }
    function first_item(line,   s, a) {
      s = line; sub(/^.*proxies:[[:space:]]*\[/, "", s)
      sub(/\].*$/, "", s); split(s, a, ","); return trim(a[1]) }
    /# >>> SurfingWebUI:rules/ { in_webui=1; next }
    /# <<< SurfingWebUI:rules/ { in_webui=0; next }
    /^[[:space:]]*(-[[:space:]]*)?#/ { next }
    /^rules:/ { in_rules=1; next }
    /^[A-Za-z][A-Za-z0-9_-]*:/ { in_rules=0 }
    # Any quiet-enough level is合格 (phone build 2026-12-30); fix
    # writes the configured level (default warning) only when the
    # present level is missing/debug or otherwise not in this set.
    /^log-level:[[:space:]]*[^A-Za-z]*(info|warning|error|silent)[^A-Za-z]*$/ { logok=1 }
    /fake-ip-filter:/ { in_fake=1; fake_ind=ind($0)
      if (index($0, "+.workers.dev")) fw=1
      if (index($0, "+.tailscale.com")) ft=1
      if (index($0, "+.ts.net")) fn=1
      if (cfdom != "" && index($0, "+." cfdom)) fc=1
      next }
    in_fake && !/^[[:space:]]*$/ && ind($0) < fake_ind { in_fake=0 }
    in_fake && ind($0) == fake_ind && /^[[:space:]]*[A-Za-z][A-Za-z0-9_-]*:/ { in_fake=0 }
    in_fake && index($0, "+.workers.dev") { fw=1 }
    in_fake && index($0, "+.tailscale.com") { ft=1 }
    in_fake && index($0, "+.ts.net") { fn=1 }
    in_fake && cfdom != "" && index($0, "+." cfdom) { fc=1 }
    in_rules && !in_webui && index($0, "PROCESS-NAME,tailscaled,DIRECT") { rt=1 }
    in_rules && !in_webui && index($0, "PROCESS-NAME,pbdaemon,DIRECT") { rp=1 }
    in_rules && !in_webui && cfdom != "" && \
      index($0, "DOMAIN-SUFFIX," cfdom ",DIRECT") { rc=1 }
    in_rules && !in_webui {
      for (i=1;i<=nds;i++)
        if (ds[i] != "" && index($0, "DOMAIN-SUFFIX," ds[i] "," direct_group))
          dhit[ds[i]]=1
    }
    in_rules && !in_webui && tl_on && \
      index($0, "DOMAIN,mtalk.google.com," fcm_group) { gm=1 }
    tl_on && index($0, dialer_name) && index($0, "1055") { tp=1 }
    tl_on && index($0, exit_name) && index($0, peer_port) { te=1 }
    tl_on && index($0, "name: " fcm_group) { gf=1 }
    tl_on && fcm_ruleset != "" && in_rules && \
      index($0, "RULE-SET," fcm_ruleset "," fcm_group) { rf=1 }
    tl_on && index($0, "url: https://mtalk.google.com") { badfu=1 }
    tl_on && index($0, "proxies: [" fcm_fallback ", " exit_name "]") { badfo=1 }
    tl_on && /proxies:[[:space:]]*\[/ {
      _n=$0; gsub(/[[:space:]]/, "", _n)
      if (index(_n, "proxies:[" exit_name "]")) badfo=1 }
    # Stale bridge GPT/Google groups from older builds (generic
    # suffix pattern, no personal prefix): self-clean on upgrade.
    /(出口|Tailnet)[^,]*[-_](GPT|Google)([[:space:],}]|$)/ { stale=1 }
    { _gn = name_of($0)
      if (tl_on && _gn == fcm_group) { tlgrp=1; tlind=ind($0) }
      else if (_gn != "" && ind($0) <= tlind) tlgrp=0
      else if (tlgrp && !/^[[:space:]]*$/ && ind($0) == 0) tlgrp=0 }
    tlgrp && /type:[[:space:]]*fallback[[:space:]]*([,}]|$)/ { badtype=1 }
    tlgrp && /interval:[[:space:]]*60[[:space:]]*([,}]|$)/ { badti=1 }
    tlgrp && /timeout:[[:space:]]*(5000|20000)[[:space:]]*([,}]|$)/ { badtt=1 }
    # Reject-first groups (configured or auto-detected): exact
    # group-name match (no substring false hits), block and flow.
    reject_name != "" {
      _gn = name_of($0)
      if (_gn != "") {
        grp = (_gn in rej) ? _gn : ""; in_list=0; grp_ind=ind($0)
        if (grp != "" && $0 ~ /proxies:[[:space:]]*\[/) {
          if (first_item($0) == reject_name) rej[grp]=1
          grp=""
        }
        next
      }
      if (grp != "" && !/^[[:space:]]*$/ && ind($0) <= grp_ind && \
          $0 !~ /^[[:space:]]*-[[:space:]]/) { grp=""; in_list=0 }
      if (grp != "" && /proxies:[[:space:]]*\[/) {
        if (first_item($0) == reject_name) rej[grp]=1
        grp=""; next
      }
      if (grp != "" && /proxies:[[:space:]]*$/) {
        in_list=1; first=1; next
      }
      if (grp != "" && in_list && /^[[:space:]]*-[[:space:]]/) {
        if (first) {
          _it=$0; sub(/^[[:space:]]*-[[:space:]]*/, "", _it)
          sub(/[[:space:]]*#.*$/, "", _it)
          if (trim(_it) == reject_name) rej[grp]=1
          first=0
        }
        next
      }
      if (grp != "" && in_list && \
          !/^[[:space:]]*-[[:space:]]/ && !/^[[:space:]]*$/) {
        in_list=0; grp=""
      }
    }
    END {
      out=""
      if (!logok) out=out" log-level"
      if (!fw) out=out" fake-workers"
      if (!ft) out=out" fake-tailscale"
      if (!fn) out=out" fake-tsnet"
      if (cfdom != "" && !fc) out=out" fake-cfdomain"
      if (!rt) out=out" rule-tailscaled"
      if (!rp) out=out" rule-pbdaemon"
      if (cfdom != "" && !rc) out=out" rule-cfdomain"
      for (i=1;i<=nds;i++)
        if (ds[i] != "" && !dhit[ds[i]]) out=out" rule-direct-" ds[i]
      if (tl_on && !gm) out=out" rule-google-mtalk"
      if (tl_on && !tp) out=out" tl-dialer"
      if (tl_on && !te) out=out" tl-exit"
      if (tl_on && !gf) out=out" tl-group-fcm"
      if (tl_on && fcm_ruleset != "" && !rf) out=out" tl-rule-fcm"
      if (badfu) out=out" tl-fcm-url"
      if (badfo) out=out" tl-fcm-order"
      if (badtype) out=out" tl-type-select"
      if (badti) out=out" tl-interval"
      if (badtt) out=out" tl-timeout"
      if (stale) out=out" tl-stale-gpt-google"
      if (reject_name != "")
        for (g in rej) if (!rej[g]) out=out" reject-first-" g
      sub(/^ /, "", out); print out
    }' "$1" 2>/dev/null
}

has() { case " $1 " in *" $2 "*) return 0;; *) return 1;; esac; }

# clash API helpers. Secret goes through curl stdin config (-K -),
# never argv (visible in ps) and never the log.
clash_port() {
  _p=$(sed -n 's/^external-controller:.*:\([0-9][0-9]*\).*/\1/p' "$CFG" 2>/dev/null | head -n 1)
  case "$_p" in ''|*[!0-9]*) _p=9090 ;; esac
  echo "$_p"
}
clash_secret() {
  sed -n 's/^secret:[[:space:]]*//p' "$CFG" 2>/dev/null | head -n 1 \
    | sed 's/[[:space:]]*$//; s/^"\(.*\)"$/\1/; s/^'\''\(.*\)'\''$/\1/'
}
clash_curl() { # extra curl args... ; secret from $CLASH_SECRET
  if [ -n "$CLASH_SECRET" ]; then
    _esc=$(printf '%s' "$CLASH_SECRET" | sed 's/\\/\\\\/g; s/"/\\"/g')
    printf 'header = "Authorization: Bearer %s"\n' "$_esc" | curl -s -K - "$@"
  else
    curl -s "$@"
  fi
}
url_enc() { # minimal percent-encoding for group names in API paths
  printf '%s' "$1" | od -An -tx1 | tr -d ' \n' | sed 's/../%&/g'
}
reload_clash() {
  port=$(clash_port); CLASH_SECRET=$(clash_secret)
  code=$(clash_curl -m 10 -o /dev/null -w '%{http_code}' -X PUT \
    -H 'Content-Type: application/json' \
    --data "{\"path\":\"$CFG\"}" \
    "http://127.0.0.1:$port/configs?force=true" 2>/dev/null)
  CLASH_SECRET=""
  [ "$code" = "204" ] || [ "$code" = "200" ]
}

set_pending() { echo "reload_pending=$1" > "$C_STATE"; }
get_pending() { sed -n 's/^reload_pending=//p' "$C_STATE" 2>/dev/null | head -n 1; }

# Panel FCM switch -> clash group selection: FCM is pbroute's job
# (v6 direct > TL > clash, 2026-12-31), the clash group is only
# the last fallback leg. On = fixed TL exit, off = fallback member.
# No TL-alive probing: alive flapping once flipped the selector
# every minute (375 flips, each an FCM reconnect).
# No-op without clash or without a TL peer.
ROUTE_SWITCHES=${PB_ROUTE_SWITCHES:-$PB_HOME/route-switches.json}
apply_routes() {
  [ "$TL_ON" = 1 ] || return 0
  pidof clash >/dev/null 2>&1 || return 0
  [ -f "$CFG" ] || return 0
  fail_file=$PB_HOME/.clash-apply-fail
  if [ "$1" != force ] && [ -f "$fail_file" ]; then
    last=$(cat "$fail_file" 2>/dev/null); case "$last" in ''|*[!0-9]*) last=0 ;; esac
    [ $(( $(date +%s) - last )) -lt 60 ] && return 0
  fi
  port=$(clash_port); CLASH_SECRET=$(clash_secret)
  sw=$(cat "$ROUTE_SWITCHES" 2>/dev/null)
  grp_enc=$(url_enc "$PB_CLASH_FCM_GROUP")
  if printf '%s' "$sw" | grep -Eq '"fcm"[[:space:]]*:[[:space:]]*false'; then
    want=$FCM_FALLBACK_EFF
  else want=$PB_CLASH_EXIT_NAME; fi
  now=$(clash_curl -m 3 "http://127.0.0.1:$port/proxies/$grp_enc" 2>/dev/null | sed -n 's/.*"now":"\([^"]*\)".*/\1/p')
  if [ -z "$now" ]; then
    date +%s > "$fail_file" 2>/dev/null
    clog "route-switch fcm: group query failed, backing off 60s"
    CLASH_SECRET=""
    return 0
  fi
  if [ "$now" != "$want" ]; then
    code=$(clash_curl -m 5 -o /dev/null -w '%{http_code}' -X PUT \
      -H 'Content-Type: application/json' \
      --data "{\"name\":\"$want\"}" \
      "http://127.0.0.1:$port/proxies/$grp_enc" 2>/dev/null)
    if [ "$code" = 204 ] || [ "$code" = 200 ]; then
      rm -f "$fail_file"
      clog "route-switch fcm -> $want (was $now, http $code)"
    else
      date +%s > "$fail_file" 2>/dev/null
      clog "route-switch fcm -> $want FAILED (was $now, http ${code:-none}), backing off 60s"
    fi
  else
    rm -f "$fail_file"
  fi
  CLASH_SECRET=""
}

# Check+repair once. Returns: 0=all present/repaired, 1=failed,
# 2=config absent.
fix_once() {
  [ -f "$CFG" ] || return 2
  missing=$(check_missing "$CFG")
  if [ -z "$missing" ]; then
    if [ "$(get_pending)" = "1" ]; then
      if reload_clash; then
        set_pending 0; clog "pending reload ok"
      else
        return 1
      fi
    fi
    return 0
  fi
  clog "missing: $missing -- repairing"

  log_absent=0; grep -q '^log-level:' "$CFG" || log_absent=1
  fake_anchor=none
  uncommented() { grep -v '^[[:space:]]*#' "$CFG" 2>/dev/null | grep -q "$1"; }
  if uncommented 'fake-ip-filter:'; then fake_anchor=filter
  elif uncommented '^[[:space:]]*enhanced-mode:'; then fake_anchor=enhanced
  elif grep -q '^dns:' "$CFG"; then fake_anchor=dns; fi
  rules_absent=0; grep -q '^rules:' "$CFG" || rules_absent=1
  webui_end=0; grep -q '# <<< SurfingWebUI:rules' "$CFG" && webui_end=1
  proxies_anchor=0; grep -q '^proxies:' "$CFG" && proxies_anchor=1
  groups_anchor=0; grep -q '^proxy-groups:' "$CFG" && groups_anchor=1

  need_fw=0; has "$missing" fake-workers && need_fw=1
  need_ft=0; has "$missing" fake-tailscale && need_ft=1
  need_fn=0; has "$missing" fake-tsnet && need_fn=1
  need_fc=0; has "$missing" fake-cfdomain && need_fc=1
  need_rt=0; has "$missing" rule-tailscaled && need_rt=1
  need_rp=0; has "$missing" rule-pbdaemon && need_rp=1
  need_rc=0; has "$missing" rule-cfdomain && need_rc=1
  need_gm=0; has "$missing" rule-google-mtalk && need_gm=1
  need_tp=0; has "$missing" tl-dialer && need_tp=1
  need_te=0; has "$missing" tl-exit && need_te=1
  need_gf=0; has "$missing" tl-group-fcm && need_gf=1
  need_log=0; has "$missing" log-level && need_log=1
  need_rf=0; has "$missing" tl-rule-fcm && need_rf=1
  need_badfu=0; has "$missing" tl-fcm-url && need_badfu=1
  need_badfo=0; has "$missing" tl-fcm-order && need_badfo=1
  need_badtype=0; has "$missing" tl-type-select && need_badtype=1
  need_badti=0; has "$missing" tl-interval && need_badti=1
  need_badtt=0; has "$missing" tl-timeout && need_badtt=1
  need_direct=""
  for _d in $(printf '%s' "$PB_DIRECT_SUFFIXES" | tr ',' ' '); do
    has "$missing" "rule-direct-$_d" && need_direct="$need_direct $_d"
  done
  detect_reject_file "$CFG"
  need_reject=""
  for _g in $(printf '%s' "$REJ_G_EFF" | tr ',' ' '); do
    has "$missing" "reject-first-$_g" && need_reject="$need_reject $_g"
  done
  need_stale=0; has "$missing" tl-stale-gpt-google && need_stale=1
  # Flow-style sections: inserting block entries would corrupt YAML.
  proxies_flow=0; grep -Eq '^proxies:[[:space:]]*[^[:space:]#]' "$CFG" && proxies_flow=1
  groups_flow=0; grep -Eq '^proxy-groups:[[:space:]]*[^[:space:]#]' "$CFG" && groups_flow=1
  [ "$proxies_flow" = 1 ] && [ $((need_tp + need_te)) -gt 0 ] && \
    clog "flow-style proxies: section: skipping block insertion (add $PB_CLASH_DIALER_NAME/$PB_CLASH_EXIT_NAME manually), other repairs continue"
  fake_flow=0; grep -Eq 'fake-ip-filter:[[:space:]]*\[' "$CFG" && fake_flow=1
  [ "$fake_flow" = 1 ] && [ $((need_fw + need_ft + need_fn + need_fc)) -gt 0 ] && \
    clog "flow-style fake-ip-filter: skipping block insertion (add fake-ip entries manually), other repairs continue"
  [ "$groups_flow" = 1 ] && [ "$need_gf" = 1 ] && \
    clog "flow-style proxy-groups: section: skipping block insertion (add $PB_CLASH_FCM_GROUP manually), other repairs continue"

  tmp="$CLASH_DIR/config.yaml.guard-tmp.$$"
  awk -v log_absent="$log_absent" -v fake_anchor="$fake_anchor" \
      -v rules_absent="$rules_absent" -v webui_end="$webui_end" \
      -v proxies_anchor="$proxies_anchor" -v groups_anchor="$groups_anchor" \
      -v need_fw="$need_fw" -v need_ft="$need_ft" -v need_fn="$need_fn" \
      -v need_fc="$need_fc" -v need_rt="$need_rt" -v need_rp="$need_rp" \
      -v need_rc="$need_rc" -v need_gm="$need_gm" \
      -v need_tp="$need_tp" -v need_te="$need_te" -v need_gf="$need_gf" \
      -v need_log="$need_log" -v need_rf="$need_rf" \
      -v need_badfu="$need_badfu" -v need_badfo="$need_badfo" \
      -v need_badtype="$need_badtype" -v need_badti="$need_badti" \
      -v need_badtt="$need_badtt" \
      -v cfdom="$PB_CF_DOMAIN" -v need_direct="$need_direct" \
      -v direct_group="$PB_CLASH_DIRECT_GROUP" \
      -v exit_name="$PB_CLASH_EXIT_NAME" -v dialer_name="$PB_CLASH_DIALER_NAME" \
      -v fcm_group="$PB_CLASH_FCM_GROUP" -v fcm_fallback="$FCM_FALLBACK_EFF" \
      -v fcm_proxies="$FCM_PROXIES" -v fcm_ruleset="$PB_CLASH_FCM_RULESET" \
      -v proxies_flow="$proxies_flow" -v groups_flow="$groups_flow" \
      -v fake_flow="$fake_flow" \
      -v need_stale="$need_stale" \
      -v peer_host="$PB_TL_PEER_HOST" -v peer_port="$PB_TL_PEER_PORT" \
      -v log_level="$PB_CLASH_LOG_LEVEL" \
      -v need_reject="$need_reject" -v reject_name="$REJ_N_EFF" '
    function indent_of(s,   t) { t=s; sub(/[^ ].*$/, "", t); return t }
    function ind_len(s) { match(s, /^ */); return RLENGTH }
    function fake_entries(ind) {
      if (need_fw) print ind "- \"+.workers.dev\""
      if (need_ft) print ind "- \"+.tailscale.com\""
      if (need_fn) print ind "- \"+.ts.net\""
      if (need_fc) print ind "- \"+." cfdom "\""
    }
    function rule_entries(   n, a, i) {
      n = split(need_direct, a, " ")
      for (i=1;i<=n;i++) if (a[i] != "")
        print "  - DOMAIN-SUFFIX," a[i] "," direct_group
      if (need_rc) print "  - DOMAIN-SUFFIX," cfdom ",DIRECT"
      if (need_rt) print "  - PROCESS-NAME,tailscaled,DIRECT"
      if (need_rp) print "  - PROCESS-NAME,pbdaemon,DIRECT"
      if (need_gm) print "  - DOMAIN,mtalk.google.com," fcm_group
    }
    function proxy_entries() {
      if (need_tp) print "  - {name: " dialer_name ", type: socks5, server: 127.0.0.1, port: 1055, udp: true}"
      if (need_te) print "  - {name: " exit_name ", type: socks5, server: " peer_host ", port: " peer_port ", udp: true, dialer-proxy: " dialer_name "}"
    }
    function group_entries() {
      if (need_gf) {
        print "  - name: " fcm_group
        print "    type: select"
        print "    proxies: " fcm_proxies
        print "    url: http://connectivitycheck.gstatic.com/generate_204"
        print "    interval: 61"
        print "    timeout: 10000"
        print "    lazy: false"
      }
    }
    function trim(s,   q) { gsub(/^[[:space:]]+|[[:space:]]+$/, "", s);
      q = sprintf("%c", 39)
      if (substr(s,1,1)=="\"" || substr(s,1,1)==q) s=substr(s,2)
      if (substr(s,length(s),1)=="\"" || substr(s,length(s),1)==q) s=substr(s,1,length(s)-1)
      return s }
    function name_of(line,   s) {
      if (!match(line, /name:[[:space:]]*/)) return ""
      s = substr(line, RSTART + RLENGTH); sub(/[,}].*$/, "", s)
      return trim(s) }
    function is_stale_name(n) {
      return (n ~ /(出口|Tailnet)/ && n ~ /[-_](GPT|Google)$/) }
    function flow_first_reject(line,   pre, rest, inside, suf, n, a, i, it, out) {
      if (!match(line, /proxies:[[:space:]]*\[/)) return line
      pre = substr(line, 1, RSTART + RLENGTH - 1)
      rest = substr(line, RSTART + RLENGTH)
      if (!match(rest, /\]/)) return line
      inside = substr(rest, 1, RSTART - 1); suf = substr(rest, RSTART)
      n = split(inside, a, ","); out = reject_name
      for (i=1;i<=n;i++) { it = trim(a[i]);
        if (it != "" && it != reject_name) out = out ", " it }
      return pre out suf
    }
    function flow_drop_stale(line,   pre, rest, inside, suf, n, a, i, it, out) {
      if (!match(line, /proxies:[[:space:]]*\[/)) return line
      pre = substr(line, 1, RSTART + RLENGTH - 1)
      rest = substr(line, RSTART + RLENGTH)
      if (!match(rest, /\]/)) return line
      inside = substr(rest, 1, RSTART - 1); suf = substr(rest, RSTART)
      n = split(inside, a, ","); out = ""
      for (i=1;i<=n;i++) { it = trim(a[i]);
        if (it != "" && !is_stale_name(it))
          out = out (out==""?"":", ") it }
      return pre out suf
    }
    BEGIN {
      nr = split(need_reject, ra, " ")
      for (i=1;i<=nr;i++) if (ra[i] != "") rej[ra[i]]=1
    }
    /# <<< SurfingWebUI:rules/ && webui_end && !rules_done {
      print; rule_entries(); rules_done=1; next }
    /^[[:space:]]*(-[[:space:]]*)?#/ { print; next }
    /^proxies:/ && !proxies_done {
      print; if (!proxies_flow) proxy_entries(); proxies_done=1; next }
    /^proxy-groups:/ && !groups_done {
      print; if (!groups_flow) group_entries(); groups_done=1; next }
    # Stale GPT/Google self-clean (upgrade path; fresh installs have
    # none and this is a no-op): drop group block/flow line, member
    # references and DOMAIN rules; RULE-SET OpenAI/Google retarget
    # to the core OpenAI/Google groups.
    need_stale && skipgrp {
      _gn = name_of($0)
      if ((_gn != "" && ind_len($0) <= skip_ind) || /^[A-Za-z][A-Za-z0-9_-]*:/)
        skipgrp=0
      else next
    }
    need_stale && is_stale_name(name_of($0)) {
      if ($0 ~ /proxies:[[:space:]]*\[/ || $0 ~ /\{/) next
      skipgrp=1; skip_ind=ind_len($0); next
    }
    need_stale && /RULE-SET,/ && /(出口|Tailnet)[^,]*[-_](GPT|Google)(,|$)/ {
      _s=$0; sub(/^[[:space:]]*-[[:space:]]*/, "", _s)
      _n=split(_s, _a, ",")
      _tgt = (_a[2] ~ /OpenAI/) ? "OpenAI" : ((_a[2] ~ /Google/) ? "Google" : "")
      if (_tgt != "") {
        _out = indent_of($0) "- RULE-SET," _a[2] "," _tgt
        if (_n >= 4 && _a[4] ~ /no-resolve/) _out = _out ",no-resolve"
        print _out
      }
      next
    }
    need_stale && /DOMAIN(-SUFFIX)?,/ && /(出口|Tailnet)[^,]*[-_](GPT|Google)(,|$)/ { next }
    need_stale && /^[[:space:]]*-[[:space:]]/ && \
      is_stale_name(trim(substr($0, index($0, "-") + 1))) { next }
    need_stale && /proxies:[[:space:]]*\[/ && /(出口|Tailnet)[^,]*[-_](GPT|Google)/ {
      print flow_drop_stale($0); next }
    need_badfu && /url: https:\/\/mtalk\.google\.com/ {
      print indent_of($0) "url: http://connectivitycheck.gstatic.com/generate_204"; next }
    need_badfo && /proxies:[[:space:]]*\[/ && \
      (index($0, "proxies: [" fcm_fallback ", " exit_name "]") || \
       index($0, "proxies: [" exit_name "]")) {
      print indent_of($0) "proxies: [" exit_name ", " fcm_fallback "]"; next }
    { _gn = name_of($0)
      if (_gn == fcm_group) { tlgrp=1; tlind=ind_len($0) }
      else if (_gn != "" && ind_len($0) <= tlind) tlgrp=0
      else if (tlgrp && !/^[[:space:]]*$/ && ind_len($0) == 0) tlgrp=0 }
    need_badtype && tlgrp && /type:[[:space:]]*fallback/ {
      t=$0; sub(/type:[[:space:]]*fallback/, "type: select", t); print t; next }
    need_badti && tlgrp && /interval:[[:space:]]*60([,}]|$)/ {
      t=$0; sub(/interval:[[:space:]]*60/, "interval: 61", t); print t; next }
    need_badtt && tlgrp && /timeout:[[:space:]]*(5000|20000)([,}]|$)/ {
      t=$0; sub(/timeout:[[:space:]]*(5000|20000)/, "timeout: 10000", t); print t; next }
    reject_name != "" && name_of($0) != "" {
      _gn = name_of($0); grp = (_gn in rej) ? _gn : ""; in_list=0
      if (grp != "" && $0 ~ /proxies:[[:space:]]*\[/) {
        print flow_first_reject($0); grp=""
      } else print
      next
    }
    reject_name != "" && grp != "" && /proxies:[[:space:]]*\[/ {
      print flow_first_reject($0); grp=""; next }
    reject_name != "" && grp != "" && /proxies:[[:space:]]*$/ {
      print; print indent_of($0) "  - " reject_name; in_list=1; next }
    reject_name != "" && grp != "" && in_list && \
      /^[[:space:]]*-[[:space:]]/ {
      _it=$0; sub(/^[[:space:]]*-[[:space:]]*/, "", _it)
      sub(/[[:space:]]*#.*$/, "", _it)
      if (trim(_it) == reject_name) next
    }
    reject_name != "" && grp != "" && in_list && \
      !/^[[:space:]]*-[[:space:]]/ && !/^[[:space:]]*$/ { in_list=0; grp="" }
    need_rf && index($0, "RULE-SET," fcm_ruleset ",") {
      print "  - RULE-SET," fcm_ruleset "," fcm_group; next }
    need_rt && /PROCESS-NAME,tailscaled,/ && !/PROCESS-NAME,tailscaled,DIRECT/ {
      print indent_of($0) "- PROCESS-NAME,tailscaled,DIRECT"; next }
    need_rp && /PROCESS-NAME,pbdaemon,/ && !/PROCESS-NAME,pbdaemon,DIRECT/ {
      print indent_of($0) "- PROCESS-NAME,pbdaemon,DIRECT"; next }
    need_rc && cfdom != "" && index($0, "DOMAIN-SUFFIX," cfdom ",") && \
      !index($0, "DOMAIN-SUFFIX," cfdom ",DIRECT") {
      print indent_of($0) "- DOMAIN-SUFFIX," cfdom ",DIRECT"; next }
    need_gm && /DOMAIN,mtalk\.google\.com,/ && \
      !index($0, "DOMAIN,mtalk.google.com," fcm_group) {
      print indent_of($0) "- DOMAIN,mtalk.google.com," fcm_group; next }
    need_log && /^log-level:/ { print "log-level: " log_level; next }
    /^mode:/ { print; if (log_absent && !log_done) {
      print "log-level: " log_level; log_done=1 } next }
    fake_anchor=="filter" && /fake-ip-filter:/ && !fake_done {
      print; if (!fake_flow) fake_entries(indent_of($0) "  ")
      fake_done=1; next }
    fake_anchor=="enhanced" && /^[[:space:]]*enhanced-mode:/ && !fake_done {
      print; print indent_of($0) "fake-ip-filter:"
      fake_entries(indent_of($0) "  "); fake_done=1; next }
    fake_anchor=="dns" && /^dns:/ && !fake_done {
      print; print "  fake-ip-filter:"; fake_entries("    ")
      fake_done=1; next }
    !webui_end && !rules_absent && /^rules:/ && !rules_done {
      print; rule_entries(); rules_done=1; next }
    { print }
    END {
      if (log_absent && !log_done) print "log-level: " log_level
      if (!proxies_anchor && (need_tp || need_te)) {
        print "proxies:"; proxy_entries()
      }
      if (!groups_anchor && need_gf) {
        print "proxy-groups:"; group_entries()
      }
      if (rules_absent && !rules_done) { print "rules:"; rule_entries() }
    }' "$CFG" > "$tmp" 2>/dev/null

  still=$(check_missing "$tmp")
  flow_blocked=0
  if [ -n "$still" ]; then
    _filt=""
    for _tok in $still; do
      case "$_tok" in
        tl-dialer|tl-exit) [ "$proxies_flow" = 1 ] && { flow_blocked=1; continue; } ;;
        tl-group-fcm) [ "$groups_flow" = 1 ] && { flow_blocked=1; continue; } ;;
        fake-*) [ "$fake_flow" = 1 ] && { flow_blocked=1; continue; } ;;
      esac
      _filt="$_filt $_tok"
    done
    still=$(printf '%s' "$_filt" | sed 's/^ //')
  fi
  if [ -n "$still" ]; then
    clog "repair aborted: still missing [$still] (fake_anchor=$fake_anchor), config untouched"
    rm -f "$tmp"; return 1
  fi
  if [ "$flow_blocked" = 1 ] && cmp -s "$tmp" "$CFG" 2>/dev/null; then
    clog "repair skipped: only flow-style section items missing, config untouched (manual edit needed)"
    rm -f "$tmp"; return 1
  fi
  if [ -x "$CLASH_BIN" ]; then
    if ! timeout 20 "$CLASH_BIN" -t -d "$CLASH_DIR" -f "$tmp" >/dev/null 2>&1; then
      clog "repair aborted: clash -t failed, config untouched"
      rm -f "$tmp"; return 1
    fi
  fi
  cp -f "$CFG" "$CLASH_DIR/config.yaml.bak-clash-guard" 2>/dev/null
  chmod 644 "$tmp" 2>/dev/null
  chown root:net_admin "$tmp" 2>/dev/null
  mv -f "$tmp" "$CFG" || { clog "repair failed: mv"; rm -f "$tmp"; return 1; }
  clog "repaired [$missing], backup=config.yaml.bak-clash-guard"
  sleep 1
  if reload_clash; then
    set_pending 0; clog "reload ok"
  else
    set_pending 1; clog "reload failed (clash down?), will retry with backoff"
    return 1
  fi
  if [ "$flow_blocked" = 1 ]; then
    clog "flow-style section items still missing (manual edit needed), backing off"
    return 1
  fi
  return 0
}

fix_locked() {
  if ! mkdir "$C_FIXLOCK" 2>/dev/null; then
    owner=$(cat "$C_FIXLOCK/pid" 2>/dev/null)
    case "$owner" in ''|*[!0-9]*) owner="" ;; esac
    # cmdline is NUL-separated: tr first, a space pattern never
    # matches (2027-01-01 double-guard bug).
    if [ -n "$owner" ] && kill -0 "$owner" 2>/dev/null \
       && tr '\0' ' ' < "/proc/$owner/cmdline" 2>/dev/null \
          | grep -qE 'pb-guard.sh (daemon|clash)|clash-direct-guard'; then return 0; fi
    if [ -z "$owner" ] && [ -z "$(find "$C_FIXLOCK" -maxdepth 0 -mmin +2 2>/dev/null)" ]; then
      return 0
    fi
    mv "$C_FIXLOCK" "$C_FIXLOCK.stale.$$" 2>/dev/null || return 0
    rm -rf "$C_FIXLOCK.stale.$$" 2>/dev/null
    mkdir "$C_FIXLOCK" 2>/dev/null || return 0
  fi
  echo $$ > "$C_FIXLOCK/pid"
  fix_once; rc=$?
  rm -f "$C_FIXLOCK/pid" 2>/dev/null; rmdir "$C_FIXLOCK" 2>/dev/null
  return $rc
}

daemon_running() {
  for _pf in "$PB_HOME/pb-guard.pid" "$C_PIDFILE"; do
    [ -f "$_pf" ] || continue
    pid=$(cat "$_pf" 2>/dev/null)
    case "$pid" in ''|*[!0-9]*) continue;; esac
    kill -0 "$pid" 2>/dev/null || continue
    if tr '\0' ' ' < "/proc/$pid/cmdline" 2>/dev/null \
       | grep -qE 'pb-guard.sh (daemon|route|clash)|clash-direct-guard|pb-route-guard'; then
      echo "$pid"; return 0
    fi
  done
  return 1
}

# --- unified-loop clash tick (2027-01-02) ---
# Parent only stats signatures and schedules; the work itself
# (apply_routes curl, sleep 3, fix_locked with clash -t/reload)
# runs in a transient child so route_tick keeps its 10s cadence
# even while a repair is in flight. Repair failure backoff is
# C_NEXT_RETRY (exponential 10..300s), never a blocking sleep.
C_LAST_CFG_SIG=""; C_LAST_ROUTE_SIG=""; C_LAST_FULL=0; C_LAST_APPLY=0
C_BACKOFF=$POLL; C_NEXT_RETRY=0; C_CHILD_PID=""; C_CHILD_FIX=0
C_CHILD_RC=$PB_HOME/.clash-work.rc
clash_work() { # $1=do_apply $2=do_fix ; rc 1 only on repair failure
  [ "$1" = 1 ] && apply_routes
  [ "$2" = 1 ] || return 0
  m=$(check_missing "$CFG")
  if [ -n "$m" ] || [ "$(get_pending)" = "1" ]; then
    [ -n "$m" ] && sleep 3
    fix_locked
    return $?
  fi
  return 0
}
clash_tick() {
  now_s=$(date +%s)
  if [ -n "$C_CHILD_PID" ]; then
    # Zombie child still answers kill -0 until wait; the rc file
    # (written last by the child) is the completion signal.
    if kill -0 "$C_CHILD_PID" 2>/dev/null && [ ! -f "$C_CHILD_RC" ]; then
      return 0
    fi
    wait "$C_CHILD_PID" 2>/dev/null; crc=$?
    [ -f "$C_CHILD_RC" ] && crc=$(cat "$C_CHILD_RC" 2>/dev/null)
    case "$crc" in ''|*[!0-9]*) crc=1 ;; esac
    C_CHILD_PID=""
    if [ "$C_CHILD_FIX" = 1 ]; then
      if [ "$crc" = 0 ]; then
        C_BACKOFF=$POLL; C_NEXT_RETRY=0
        C_LAST_CFG_SIG=$(stat -c '%s:%Y' "$CFG" 2>/dev/null)
        C_LAST_FULL=$now_s
      else
        C_NEXT_RETRY=$((now_s + C_BACKOFF))
        clog "repair failed, next retry in ${C_BACKOFF}s (route sentinel unaffected)"
        C_BACKOFF=$((C_BACKOFF * 2)); [ "$C_BACKOFF" -gt 300 ] && C_BACKOFF=300
      fi
    fi
    return 0
  fi
  [ "$now_s" -lt "$C_NEXT_RETRY" ] && return 0
  route_sig="$(pidof clash 2>/dev/null | awk '{print $1}')/$(stat -c '%s:%Y' "$ROUTE_SWITCHES" 2>/dev/null)"
  cfg_sig=$(stat -c '%s:%Y' "$CFG" 2>/dev/null)
  do_apply=0; do_fix=0
  if [ "$route_sig" != "$C_LAST_ROUTE_SIG" ] || [ $((now_s - C_LAST_APPLY)) -ge 300 ]; then
    do_apply=1
  fi
  # Signature gating (2027-01-01 audit): full check_missing awk +
  # apply_routes API curl every 10s cost ~5s CPU/78min for zero
  # state change. Panel toggles call apply-routes directly; config
  # repair only matters when config.yaml actually changed
  # (subscription/WebUI overwrite) and selector reset only when
  # clash restarted or the switch file changed. Gate both on
  # signatures, with a 5min unconditional safety pass.
  if [ -f "$CFG" ] && { [ "$cfg_sig" != "$C_LAST_CFG_SIG" ] \
      || [ "$(get_pending)" = "1" ] || [ $((now_s - C_LAST_FULL)) -ge 300 ]; }; then
    do_fix=1
  fi
  [ "$do_apply" = 0 ] && [ "$do_fix" = 0 ] && return 0
  if [ "$do_apply" = 1 ]; then
    C_LAST_ROUTE_SIG=$route_sig; C_LAST_APPLY=$now_s
  fi
  C_CHILD_FIX=$do_fix
  rm -f "$C_CHILD_RC" 2>/dev/null
  ( trap - EXIT TERM INT; clash_work "$do_apply" "$do_fix"; echo $? > "$C_CHILD_RC" ) >/dev/null 2>&1 &
  C_CHILD_PID=$!
}
}

# --- unified daemon / start / stop / status ---
guard_daemon() {
  [ -f /data/adb/modules/phonebridge/disable ] && exit 0
  guard_route
  guard_clash daemon
  PB_HOME=${PB_HOME:-/data/adb/phonebridge}
  mkdir -p "$PB_HOME" 2>/dev/null
  LOCKDIR=$PB_HOME/pb-guard.lockdir
  if ! mkdir "$LOCKDIR" 2>/dev/null; then
    OLDPID=$(cat "$LOCKDIR/pid" 2>/dev/null)
    # cmdline is NUL-separated: tr first (2027-01-01 double-guard bug).
    if [ -n "$OLDPID" ] && kill -0 "$OLDPID" 2>/dev/null \
       && tr '\0' ' ' < "/proc/$OLDPID/cmdline" 2>/dev/null \
          | grep -qE 'pb-guard.sh (daemon|route|clash)|pb-route-guard|clash-direct-guard'; then
      rlog "guard already running pid=$OLDPID, exiting duplicate"
      exit 0
    fi
    mv "$LOCKDIR" "$LOCKDIR.stale.$$" 2>/dev/null || exit 0
    rm -rf "$LOCKDIR.stale.$$" 2>/dev/null
    mkdir "$LOCKDIR" 2>/dev/null || exit 0
    rlog "stale guard lock stolen (old pid=${OLDPID:-none})"
  fi
  echo $$ > "$LOCKDIR/pid"
  echo $$ > "$PB_HOME/pb-guard.pid"
  echo $$ > "$C_PIDFILE"
  # Stale pre-merge lockdirs: owners are gone once unified runs.
  rm -rf "$PB_HOME/pb-route-guard.lockdir" 2>/dev/null
  trap 'kill "$C_CHILD_PID" 2>/dev/null; rm -f "$LOCKDIR/pid" "$PB_HOME/pb-guard.pid" "$C_PIDFILE" 2>/dev/null; rmdir "$LOCKDIR" 2>/dev/null' EXIT
  trap 'exit 0' TERM INT
  rlog "guard start (unified route+clash single process pid=$$)"
  clog "daemon started pid=$$ poll=${POLL}s (unified single process)"
  while true; do
    if [ -f /data/adb/modules/phonebridge/disable ]; then
      rlog "module disabled: disarming and exiting guard loop"
      clog "module disabled: daemon exiting"
      disarm; exit 0
    fi
    route_tick
    clash_tick
    sleep 10
  done
}
guard_start() {
  PB_HOME=${PB_HOME:-/data/adb/phonebridge}
  STARTLOCK=$PB_HOME/.pb-guard-start.lock
  mkdir -p "$PB_HOME" 2>/dev/null
  if ! mkdir "$STARTLOCK" 2>/dev/null; then
    if [ -n "$(find "$STARTLOCK" -maxdepth 0 -mmin +1 2>/dev/null)" ]; then
      mv "$STARTLOCK" "$STARTLOCK.stale.$$" 2>/dev/null && rm -rf "$STARTLOCK.stale.$$"
      mkdir "$STARTLOCK" 2>/dev/null || { echo "start in progress"; exit 0; }
    else
      echo "start in progress"; exit 0
    fi
  fi
  if _pid=$(daemon_running); then echo "already running pid=$_pid"
  else
    nohup sh "$0" daemon >/dev/null 2>&1 &
    echo "started"
  fi
  rmdir "$STARTLOCK" 2>/dev/null
}
guard_stop() {
  PB_HOME=${PB_HOME:-/data/adb/phonebridge}
  if _pid=$(daemon_running); then
    kill "$_pid" 2>/dev/null
    # TERM trap may be deferred until the loop's sleep 10 returns
    # on some sh: wait past one full tick before declaring failure.
    n=0; while kill -0 "$_pid" 2>/dev/null && [ $n -lt 12 ]; do sleep 1; n=$((n+1)); done
    if kill -0 "$_pid" 2>/dev/null; then echo "stop FAILED pid=$_pid still alive"; exit 1; fi
    rm -f "$PB_HOME/pb-guard.pid" "$C_PIDFILE"; echo stopped
  else echo "not running"; fi
}
guard_status() {
  if _pid=$(daemon_running); then echo "running pid=$_pid"; else echo "not running"; fi
  m=$(check_missing "$CFG")
  if [ -z "$m" ]; then echo "config OK"; else echo "config MISSING: $m"; fi
  echo "reload_pending=$(get_pending)"
  tail -n 5 "$C_LOG" 2>/dev/null
}

case "${1:-}" in
  daemon) guard_daemon ;;
  start|"") guard_clash start; guard_start ;;
  stop) guard_clash stop; guard_stop ;;
  status) guard_clash status; guard_status ;;
  route)
    shift
    case "${1:-}" in
      arm|disarm|status) guard_route; route_oneshot "$@" ;;
      "") guard_daemon ;;
      *) echo "usage: $0 route [arm|disarm|status]" >&2; exit 2 ;;
    esac ;;
  clash)
    shift
    case "${1:-start}" in
      daemon) guard_daemon ;;
      start) guard_clash start; guard_start ;;
      stop) guard_clash stop; guard_stop ;;
      status) guard_clash status; guard_status ;;
      check)
        guard_clash check
        m=$(check_missing "$CFG")
        if [ -z "$m" ]; then echo "OK all present"; else echo "MISSING: $m"; exit 1; fi ;;
      once) guard_clash once; fix_locked ;;
      apply-routes) guard_clash apply-routes; apply_routes force ;;
      *) echo "usage: $0 clash [start|daemon|once|check|status|stop|apply-routes]" >&2; exit 2 ;;
    esac ;;
  *) echo "usage: $0 [daemon|start|stop|status] | route [arm|disarm|status] | clash [start|daemon|once|check|status|stop|apply-routes]" >&2; exit 2 ;;
esac
