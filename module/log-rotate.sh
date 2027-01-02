#!/system/bin/sh
# Shim (阶段3 merge): real body in housekeeping.sh "log-rotate".
for _d in "${0%/*}" /data/adb/modules/phonebridge \
    /data/adb/service.d /data/adb/phonebridge \
    /data/adb/phonebridge/tailscale; do
  [ -f "$_d/housekeeping.sh" ] && exec sh "$_d/housekeeping.sh" log-rotate "$@"
done
echo "module/log-rotate.sh: housekeeping.sh not found" >&2; exit 1
