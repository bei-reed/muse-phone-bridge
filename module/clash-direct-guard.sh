#!/system/bin/sh
# Shim (阶段3 merge): real body in pb-guard.sh "clash".
for _d in "${0%/*}" /data/adb/modules/phonebridge \
    /data/adb/service.d /data/adb/phonebridge \
    /data/adb/phonebridge/tailscale; do
  [ -f "$_d/pb-guard.sh" ] && exec sh "$_d/pb-guard.sh" clash "$@"
done
echo "module/clash-direct-guard.sh: pb-guard.sh not found" >&2; exit 1
