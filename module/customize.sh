#!/system/bin/sh
# Flash-time only: preserve config, set permissions. Runtime and
# service.d files are installed by service.sh at boot (atomically,
# md5-verified) -- pushing into the live runtime here raced running
# guards/daemon (sh reads its script incrementally; truncating cp
# can corrupt a live guard) and hot-swapped binaries under live pids.
command -v abort >/dev/null 2>&1 || abort() { ui_print "$*"; exit 1; }
if [ -z "$MODPATH" ] || [ ! -f "$MODPATH/module.prop" ]; then
  ui_print "! MODPATH 无效，安装中止"
  abort "! MODPATH invalid"
fi
VER=$(sed -n 's/^version=//p' "$MODPATH/module.prop" 2>/dev/null | head -n 1)
ui_print "- 安装Muse 桥接 ${VER:-未知版本}（TL+CF 双直连，刷完重启手机）"
FAIL=0
mkdir -p /data/adb/phonebridge || FAIL=1
[ -f /data/adb/phonebridge/vd-config.json ] || \
  echo '{"notify":true}' > /data/adb/phonebridge/vd-config.json || FAIL=1
# Preserve an existing config as-is (secret/cf_url/cf_key live there).
if [ ! -f /data/adb/phonebridge/config.json ]; then
  echo '{}' > /data/adb/phonebridge/config.json || FAIL=1
fi
chmod 600 /data/adb/phonebridge/config.json 2>/dev/null || FAIL=1
if [ "$FAIL" != 0 ]; then
  ui_print "! 配置目录写入失败，安装中止（旧版保持不变）"
  abort "! config staging failed"
fi
ui_print "- 已有配置保留不变；新装待配置：重启后让 Muse 运行 pb-configure.sh tl 或 cf（见 README-CONFIGURE.md）"
ui_print "- 运行时/守护脚本将在重启后由 service 原子安装并回读验证（无热装）"

set_perm_recursive "$MODPATH" 0 0 0755 0644 || FAIL=1
for f in pbdaemon pbroute service.sh install-apk.sh log-rotate.sh \
    clash-direct-guard.sh unlock-verify.sh hosts-sync-ggat-surfing.sh \
    ggat-hosts-update.sh phonebridge-tailscale.sh \
    phonebridge-cacert-bind.sh pb-route-guard.sh keepalive.sh \
    uninstall.sh tailscale-start.sh tailscale-config.sh \
    direct-handler.sh direct-start.sh pb-constants.sh rotation-guard.sh \
    housekeeping.sh pb-tailscale.sh pb-guard.sh pb-configure.sh \
    tailscale/tailscale tailscale/tailscaled; do
  if [ -f "$MODPATH/$f" ]; then
    set_perm "$MODPATH/$f" 0 0 0700 || { ui_print "! set_perm 失败: $f"; FAIL=1; }
  fi
done
if [ "$FAIL" != 0 ]; then
  ui_print "! 权限设置失败，安装中止"
  abort "! set_perm failed"
fi
ui_print "- root 桥（18710/18711 直连 + CF 兜底）+ 虚拟屏大窗 + 超级岛动态图标"
ui_print "- 若超级岛未上岛：到设置里给 Muse(Aura) 开通知与小米超级岛/焦点通知开关"
ui_print "- 刷完请重启手机：守护进程/dex/APK 重启后自动安装生效（无热装）"
