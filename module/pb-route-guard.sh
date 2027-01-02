#!/system/bin/sh
# Shim: arm/disarm/status -> pb-guard.sh route; no-arg (service.d
# boot) -> unified guard start (single route+clash process).
for _d in "${0%/*}" /data/adb/modules/phonebridge \
    /data/adb/service.d /data/adb/phonebridge \
    /data/adb/phonebridge/tailscale; do
  [ -f "$_d/pb-guard.sh" ] || continue
  if [ $# -eq 0 ]; then exec sh "$_d/pb-guard.sh" start; fi
  exec sh "$_d/pb-guard.sh" route "$@"
done
echo "module/pb-route-guard.sh: pb-guard.sh not found" >&2; exit 1
