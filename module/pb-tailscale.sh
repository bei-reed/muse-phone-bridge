#!/system/bin/sh
# pb-tailscale: start + config + boot
# Merged 阶段3 (2026-12-30): one file, subcommand dispatch;
# old filenames remain as thin shims for runtime compat.


ts_start() {
# Start tailscaled in userspace-networking mode (no Android VPN
# slot, no TUN fight with other proxy modules). Runtime state and
# binaries live in /data/adb/phonebridge/tailscale and survive
# module upgrades; this script is the fallback starter used when
# no runtime start.sh from a previous install is present.
# --statedir gives serve certs a var root (without it: TLS
# handshake error no TailscaleVarRoot).
# Exit-node DNS: Android has no /etc/resolv.conf and /system is
# erofs ro, so tailscaled DNS forwarding fails (stat
# /etc/resolv.conf). Fix: run tailscaled in a private mount
# namespace where /system/etc is tmpfs with symlinks back to the
# original entries plus a real resolv.conf. Only tailscaled sees
# it; the rest of the system is untouched. Overlay mount on
# /system/etc is rejected (Invalid argument), do not retry it.
DIR=/data/adb/phonebridge/tailscale
[ -x "$DIR/tailscaled" ] || exit 0
[ -f /data/adb/modules/phonebridge/disable ] && [ "$1" != "--force" ] && exit 0
mkdir -p "$DIR" 2>/dev/null
LOCK="$DIR/.tailscale-start.lock"
if ! mkdir "$LOCK" 2>/dev/null; then
  OWNER=$(cat "$LOCK/pid" 2>/dev/null)
  case "$OWNER" in ''|*[!0-9]*) OWNER="" ;; esac
  if [ -n "$OWNER" ] && kill -0 "$OWNER" 2>/dev/null \
     && grep -qaE 'pb-tailscale.sh start|tailscale-start|tailscale/start\.sh' "/proc/$OWNER/cmdline" 2>/dev/null; then exit 0; fi
  mv "$LOCK" "$LOCK.stale.$$" 2>/dev/null || exit 0
  rm -rf "$LOCK.stale.$$"; mkdir "$LOCK" 2>/dev/null || exit 0
fi
echo $$ > "$LOCK/pid"
trap 'rm -rf "$LOCK"' EXIT
PB_CONSTANTS=/data/adb/modules/phonebridge/pb-constants.sh
[ -f "$PB_CONSTANTS" ] && sh -n "$PB_CONSTANTS" 2>/dev/null && . "$PB_CONSTANTS"
command -v pb_lan_cidr >/dev/null 2>&1 || pb_lan_cidr() { echo "$PB_ADVERTISE_ROUTES"; }
mkdir -p "$DIR/state" "$DIR/etc-orig"
chmod 700 "$DIR" "$DIR/state" 2>/dev/null
sysctl -w net.ipv4.ip_forward=1 net.ipv6.conf.all.forwarding=1 >/dev/null 2>&1
if [ ! -f "$DIR/resolv.conf" ]; then
  printf 'nameserver 223.5.5.5\nnameserver 119.29.29.29\nnameserver 8.8.8.8\n' > "$DIR/resolv.conf.tmp.$$"
  chmod 644 "$DIR/resolv.conf.tmp.$$" && mv -f "$DIR/resolv.conf.tmp.$$" "$DIR/resolv.conf"
fi
pidof tailscaled >/dev/null 2>&1 && exit 0
BB=/data/adb/ksu/bin/busybox
if [ -x "$BB" ]; then
  nohup "$BB" unshare -m sh -c '
    BB=/data/adb/ksu/bin/busybox; DIR=/data/adb/phonebridge/tailscale
    $BB mount --make-rprivate / 2>/dev/null
    if $BB mount --bind /system/etc "$DIR/etc-orig" 2>/dev/null && \
       $BB mount -t tmpfs tmpfs /system/etc 2>/dev/null; then
      for e in "$DIR"/etc-orig/* "$DIR"/etc-orig/.[!.]*; do
        [ -e "$e" ] || continue
        ln -s "$e" "/system/etc/$(basename "$e")" 2>/dev/null
      done
      cp "$DIR/resolv.conf" /system/etc/resolv.conf 2>/dev/null
    fi
    exec "$DIR/tailscaled" \
      --tun=userspace-networking \
      --state="$DIR/state/tailscaled.state" --statedir="$DIR/state" \
      --socket="$DIR/tailscaled.sock" \
      --socks5-server=127.0.0.1:1055
  ' >> "$DIR/tailscaled.log" 2>&1 &
else
  nohup "$DIR/tailscaled" \
    --tun=userspace-networking \
    --state="$DIR/state/tailscaled.state" --statedir="$DIR/state" \
    --socket="$DIR/tailscaled.sock" \
    --socks5-server=127.0.0.1:1055 \
    >> "$DIR/tailscaled.log" 2>&1 &
fi
# Verify the daemon actually came up (socket present), bounded.
i=0
while [ $i -lt 15 ]; do
  [ -S "$DIR/tailscaled.sock" ] && pidof tailscaled >/dev/null 2>&1 && break
  i=$((i+1)); sleep 1
done
if ! pidof tailscaled >/dev/null 2>&1; then
  echo "$(date '+%F %T') tailscale-start: tailscaled failed to stay up" >> "$DIR/tailscaled.log"
  exit 1
fi
LAN=$(pb_lan_cidr)
(
  i=0
  while [ $i -lt 15 ]; do
    if [ -n "$LAN" ]; then
      timeout 5 "$DIR/tailscale" --socket="$DIR/tailscaled.sock" set \
        --advertise-exit-node=true \
        --advertise-routes="$LAN" >/dev/null 2>&1 && break
    else
      timeout 5 "$DIR/tailscale" --socket="$DIR/tailscaled.sock" set \
        --advertise-exit-node=true >/dev/null 2>&1 && break
    fi
    i=$((i+1)); sleep 2
  done
) >/dev/null 2>&1 &
exit 0
}


ts_config() {
# Owner-run Tailscale login for the phonebridge node. Prints the
# login URL; state persists in /data/adb/phonebridge/tailscale/state
# across module upgrades.
DIR=/data/adb/phonebridge/tailscale
if [ ! -x "$DIR/tailscale" ]; then
  echo "tailscale binary not installed yet (module without bundled binaries, fresh install)"
  exit 1
fi
sh "$DIR/pb-tailscale.sh" start --force 2>/dev/null || \
  sh /data/adb/modules/phonebridge/pb-tailscale.sh start --force 2>/dev/null || true
PB_CONSTANTS=/data/adb/modules/phonebridge/pb-constants.sh
[ -f "$PB_CONSTANTS" ] && sh -n "$PB_CONSTANTS" 2>/dev/null && . "$PB_CONSTANTS"
command -v pb_lan_cidr >/dev/null 2>&1 || pb_lan_cidr() { echo "$PB_ADVERTISE_ROUTES"; }
LAN=$(pb_lan_cidr)
sleep 2
HOSTNAME=${PB_TL_HOSTNAME:-phonebridge}
echo "Open the URL below to log this phone (hostname: $HOSTNAME) into your tailnet:"
if [ -n "$LAN" ]; then
  timeout 120 "$DIR/tailscale" --socket="$DIR/tailscaled.sock" up \
    --hostname="$HOSTNAME" --ssh --accept-routes=false --advertise-routes="$LAN" --advertise-exit-node
else
  timeout 120 "$DIR/tailscale" --socket="$DIR/tailscaled.sock" up \
    --hostname="$HOSTNAME" --ssh --accept-routes=false --advertise-exit-node
fi
# Optional: serve clash API over tailnet HTTPS (PB_TL_SERVE_CLASH=1;
# needs Serve enabled in admin console once, best-effort here).
if [ "$PB_TL_SERVE_CLASH" = "1" ]; then
  timeout 10 "$DIR/tailscale" --socket="$DIR/tailscaled.sock" serve --bg --https=443 http://127.0.0.1:9090 2>/dev/null || true
else
  # Off must also cancel a previously served config (best-effort,
  # quiet: no serve configured / old CLI just no-ops here).
  timeout 10 "$DIR/tailscale" --socket="$DIR/tailscaled.sock" serve --https=443 off >/dev/null 2>&1 || true
fi
echo "--- status ---"
timeout 10 "$DIR/tailscale" --socket="$DIR/tailscaled.sock" status
timeout 10 "$DIR/tailscale" --socket="$DIR/tailscaled.sock" ip
}


ts_boot() {
[ -f /data/adb/modules/phonebridge/disable ] && exit 0
i=0
while [ "$(getprop sys.boot_completed)" != "1" ] && [ $i -lt 120 ]; do
  sleep 5; i=$((i+1))
done
sleep 10
if [ -x /data/adb/phonebridge/tailscale/pb-tailscale.sh ]; then
  /data/adb/phonebridge/tailscale/pb-tailscale.sh start
elif [ -x /data/adb/modules/phonebridge/pb-tailscale.sh ]; then
  sh /data/adb/modules/phonebridge/pb-tailscale.sh start
else
  echo "$(date '+%F %T') phonebridge-tailscale: no start script found" \
    >> /data/adb/phonebridge/daemon.log
  exit 1
fi
}


case "${1:-start}" in
  start) shift; ( ts_start "$@" ) ;;
  config) shift; ( ts_config "$@" ) ;;
  boot) shift; ( ts_boot "$@" ) ;;
  --force) ( ts_start "$@" ) ;;
  *) echo "usage: $0 start|config|boot [--force]" >&2; exit 2 ;;
esac
