#!/system/bin/sh
# Shim (阶段3 merge): real body in pb-tailscale.sh "boot".
for _d in "${0%/*}" /data/adb/modules/phonebridge \
    /data/adb/service.d /data/adb/phonebridge \
    /data/adb/phonebridge/tailscale; do
  [ -f "$_d/pb-tailscale.sh" ] && exec sh "$_d/pb-tailscale.sh" boot "$@"
done
echo "module/phonebridge-tailscale.sh: pb-tailscale.sh not found" >&2; exit 1
