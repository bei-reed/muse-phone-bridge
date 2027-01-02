# phonebridge shared constants + single-source config loader.
# Runtime config: /data/adb/phonebridge/bridge.conf (KEY='value',
# written by pb-configure.sh; template: config/bridge.conf.example).
# Every script sources this file; defaults below keep an
# unconfigured install booting cleanly (no personal domains/IPs).
PB_HOME=${PB_HOME:-/data/adb/phonebridge}
PB_BRIDGE_CONF=${PB_BRIDGE_CONF:-$PB_HOME/bridge.conf}
if [ -f "$PB_BRIDGE_CONF" ]; then
  # shellcheck disable=SC1090
  . "$PB_BRIDGE_CONF" 2>/dev/null
fi

# Defaults (only fill what bridge.conf did not set).
PB_PERM_LEVEL=${PB_PERM_LEVEL:-sensitive}
PB_CF_TRANSPORT=${PB_CF_TRANSPORT:-auto}
PB_CF_PROXY=${PB_CF_PROXY:-http://127.0.0.1:7890}
PB_CF_ALIAS_MUSE=${PB_CF_ALIAS_MUSE:-muse}
PB_CF_ALIAS_HATCH=${PB_CF_ALIAS_HATCH:-hatch}
PB_CF_ALIAS_GRAPH=${PB_CF_ALIAS_GRAPH:-graph}
PB_TL_HOSTNAME=${PB_TL_HOSTNAME:-phonebridge}
PB_TL_EXIT_PORT=${PB_TL_EXIT_PORT:-18082}
PB_TL_SERVE_CLASH=${PB_TL_SERVE_CLASH:-0}
PB_CLASH_CFG=${PB_CLASH_CFG:-/data/adb/box_bll/clash/config.yaml}
PB_CLASH_DIR=${PB_CLASH_DIR:-/data/adb/box_bll/clash}
PB_CLASH_BIN=${PB_CLASH_BIN:-/data/adb/box_bll/bin/clash}
PB_CLASH_EXIT_NAME=${PB_CLASH_EXIT_NAME:-PB-TL-EXIT}
PB_CLASH_DIALER_NAME=${PB_CLASH_DIALER_NAME:-PB-TL-DIALER}
PB_CLASH_FCM_GROUP=${PB_CLASH_FCM_GROUP:-PB-FCM-TL}
PB_CLASH_DIRECT_GROUP=${PB_CLASH_DIRECT_GROUP:-DIRECT}
PB_CLASH_LOG_LEVEL=${PB_CLASH_LOG_LEVEL:-warning}
PB_FCM_ROUTE=${PB_FCM_ROUTE:-1}
PB_CALENDAR=${PB_CALENDAR:-1}
PB_GGAT_SYNC=${PB_GGAT_SYNC:-0}
PB_GGAT_DIR=${PB_GGAT_DIR:-/data/adb/modules/GGAT_10007}
PB_NICE_TARGET=${PB_NICE_TARGET:--10}
case "$PB_NICE_TARGET" in ''|*[!0-9-]*) PB_NICE_TARGET=-10 ;; esac
case "$PB_TL_EXIT_PORT" in ''|*[!0-9]*) PB_TL_EXIT_PORT=18082 ;; esac

# TL peer exit split: PB_TL_PEER=host[:port] -> PB_TL_PEER_HOST/PORT.
# Empty peer = no exit socks configured (tailscaled socks direct).
PB_TL_PEER_HOST=""; PB_TL_PEER_PORT="$PB_TL_EXIT_PORT"
if [ -n "$PB_TL_PEER" ]; then
  case "$PB_TL_PEER" in
    \[*\]:*)  # [IPv6]:port
      PB_TL_PEER_HOST=${PB_TL_PEER%%\]:*}; PB_TL_PEER_HOST=${PB_TL_PEER_HOST#\[}
      _pp=${PB_TL_PEER##*]:}
      case "$_pp" in ''|*[!0-9]*) ;; *) PB_TL_PEER_PORT=$_pp ;; esac
      ;;
    \[*\])  # [IPv6] no port
      PB_TL_PEER_HOST=${PB_TL_PEER#\[}; PB_TL_PEER_HOST=${PB_TL_PEER_HOST%\]}
      ;;
    *:*:*)  # bare IPv6 literal, no port (port = PB_TL_EXIT_PORT)
      PB_TL_PEER_HOST=$PB_TL_PEER
      ;;
    *:*)
      PB_TL_PEER_HOST=${PB_TL_PEER%:*}
      _pp=${PB_TL_PEER##*:}
      case "$_pp" in ''|*[!0-9]*) ;; *) PB_TL_PEER_PORT=$_pp ;; esac
      ;;
    *) PB_TL_PEER_HOST=$PB_TL_PEER ;;
  esac
fi
# Legacy names kept for scripts that referenced the VM exit.
PB_VM_EXIT_IP=$PB_TL_PEER_HOST
PB_VM_EXIT_PORT=$PB_TL_PEER_PORT

# Bridge process priority: nice -10 for pbdaemon/pbroute/tailscaled.
# toybox renice -n is a RELATIVE increment: read current, apply delta.
pb_apply_nice() {
  # Per-TID, not just main thread: Go runtimes spawn worker threads
  # after start, and renice -p <pid> only moves the main thread --
  # the threads doing the work stayed at nice 0. setpriority with a
  # tid targets that thread. Idempotent: delta 0 = no syscall, so
  # the 20s watchdog loop is a no-op once converged. Threads that
  # exit mid-scan just fail the stat read and are skipped.
  for name in pbdaemon pbroute tailscaled; do
    for pid in $(pidof "$name" 2>/dev/null); do
      for task in "/proc/$pid/task/"*; do
        tid=${task##*/}
        case "$tid" in ''|*[!0-9]*) continue ;; esac
        cur=$(awk '{print $19}' "$task/stat" 2>/dev/null)
        case "$cur" in ''|*[!0-9-]*) continue ;; esac
        delta=$((PB_NICE_TARGET - cur))
        [ "$delta" -eq 0 ] || renice -n "$delta" -p "$tid" >/dev/null 2>&1
      done
    done
  done
}
# clash capture armed? pid alive + proxy_mode!=off + BOX jump hooked.
pb_clash_armed() {
  pidof clash >/dev/null 2>&1 || return 1
  mode=$(sed -n 's/^proxy_mode=[[:space:]]*//p' /data/adb/box_bll/scripts/box.config 2>/dev/null | head -n 1 | tr -d "\"' \r")
  [ -n "$mode" ] && [ "$mode" != "off" ] || return 1
  timeout 5 iptables -w 3 -t mangle -C OUTPUT -j BOX_LOCAL 2>/dev/null && return 0
  timeout 5 iptables -w 3 -t mangle -C PREROUTING -j BOX_EXTERNAL 2>/dev/null
}

# LAN CIDR for tailscale advertise-routes: derive from the default
# route's connected subnet instead of hardcoding 192.168.1.0/24.
# PB_ADVERTISE_ROUTES overrides; empty output = advertise none.
pb_lan_cidr() {
  if [ -n "$PB_ADVERTISE_ROUTES" ]; then echo "$PB_ADVERTISE_ROUTES"; return 0; fi
  dev=$(ip route show default 2>/dev/null | sed -n 's/.* dev \([^ ]*\).*/\1/p' | head -n 1)
  [ -n "$dev" ] || return 0
  ip -o -4 route show dev "$dev" scope link 2>/dev/null \
    | awk '$1 ~ /^[0-9]+\.[0-9]+\.[0-9]+\.[0-9]+\/[0-9]+$/ {print $1; exit}'
}
