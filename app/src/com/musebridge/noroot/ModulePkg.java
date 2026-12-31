package com.musebridge.noroot;
import android.content.*;
import org.json.*;
import java.io.*;
import java.security.MessageDigest;

/** Built-in phonebridge clean module package (v1.9.13).
 *  The original zip is stored verbatim in assets (no unpack, no
 *  repack, no modification); build.sh copies it in at build time
 *  from the delivery path so the source tree does not duplicate
 *  the 41 MB file. After root upgrade the user's Muse takes the
 *  built-in package via shell_root and installs it directly --
 *  no download, no MD5 step for the user (the MD5 below is the
 *  package identity, reported for audit). */
public class ModulePkg {
  public static final String VERSION = "1.2.100-clean";
  public static final String ASSET = "phonebridge-v1.2.100-clean.zip";
  public static final long SIZE = 42152720L;
  public static final String MD5 = "52fc787319870a91d10faba7b4fe7a31";

  public static final String HOT_LOAD =
      "装模块是 root 之后单独的事（不是配对、不是升档）：Muse 取内置包直装后，先不重启热加载能热加载的部分完成配置"
      + "（热加载未真机实测，失败就重启续配，不冒充成功）："
      + "可尝试热加载——pb-configure.sh 配置三条腿（CF/TL/日历，"
      + "init/tl/cf/calendar/ca/apply/status/pairing/selftest/--from-json，"
      + "PB_MODDIR 可指向 modules_update 或 modules 下的 phonebridge）、"
      + "把 pbdaemon/pbroute/TL 二进制与脚本 staging 到 "
      + "/data/adb/phonebridge 后直接拉起 daemon（18711/CF relay）与 "
      + "pbroute（iptables 捕获规则运行时下发）、TL 脚本拉起 "
      + "TL 守护、hosts 同步脚本运行时执行、cacert bind 脚本 --force "
      + "运行时 bind、aura-notify.apk 用 pm 热装（无障碍需用户开启）。"
      + "不能热加载、需重启才能继续/生效——Magisk/KSU/APatch 模块挂载"
      + "（modules_update 生效、system/ overlay、cacerts 全生效）、"
      + "service.sh 开机链与 service.d 守护、LSPosed hook 注入 Aura"
      + "（CalBridge 日历腿 Aura 侧/超级岛/审批/改道 hook，至少重启 Aura）、"
      + "hosts systemless 挂载。配置完成后提示用户哪些需重启，重启后"
      + "用户的 Muse 经桥续配。包内 customize.sh 明说无热装、运行时"
      + "重启后原子安装，热加载是 Muse 手动 staging 的等价尝试。";
  public static final String BRIDGE_DONE =
      "收尾判据：桥模块的桥通了（Muse 经桥模块通道 ping/命令往返真通）"
      + "即可提醒关闭桥 App 配对、可卸载桥 App 不影响使用，其他配置"
      + "后续通过桥配置/修复；桥未通不许提醒卸载。";
  public static final String LEGS =
      "三条腿 CF/TL/日历免中转，配好任意一条即可用：bridge.conf 为唯一"
      + "真源，用 pb-configure.sh（tl/cf/calendar/init/ca/apply/status/"
      + "pairing/selftest/--from-json）一条命令配置，客户端 pbc/pbz/"
      + "pbagent。未实测真机刷入/陌生三腿/CalBridge 往返，不宣称真机通过。";

  public static JSONObject builtinJson() throws Exception {
    JSONObject o = new JSONObject();
    o.put("version", VERSION);
    o.put("asset", ASSET);
    o.put("size", SIZE);
    o.put("md5", MD5);
    o.put("note", "原 zip 内置 App assets 原样存放，不解压不重封装不改包；"
        + "root 后 Muse 经 shell_root 直接取内置包安装，"
        + "省去下载与 MD5 校验。APK 体积因此增长约 41 MB。");
    return o;
  }

  /** Export the built-in zip verbatim to a root/adb-reachable path. */
  public static JSONObject export(Context c) throws Exception {
    File dir = c.getExternalFilesDir(null);
    if (dir == null) dir = c.getFilesDir();
    if (!dir.exists()) dir.mkdirs();
    File out = new File(dir, ASSET);
    if (!(out.isFile() && out.length() == SIZE)) {
      File tmp = new File(dir, ASSET + ".tmp");
      MessageDigest md = MessageDigest.getInstance("MD5");
      long total = 0;
      try (InputStream in = c.getAssets().open(ASSET);
           OutputStream os = new BufferedOutputStream(
               new FileOutputStream(tmp))) {
        byte[] buf = new byte[65536];
        int n;
        while ((n = in.read(buf)) > 0) {
          os.write(buf, 0, n);
          md.update(buf, 0, n);
          total += n;
        }
      }
      StringBuilder hex = new StringBuilder();
      for (byte b : md.digest()) hex.append(String.format("%02x", b));
      if (total != SIZE || !MD5.equals(hex.toString())) {
        tmp.delete();
        throw new IllegalStateException("builtin_module_mismatch size="
            + total + " md5=" + hex);
      }
      if (!tmp.renameTo(out)) {
        tmp.delete();
        throw new IllegalStateException("builtin_module_export_failed");
      }
    }
    JSONObject o = builtinJson();
    o.put("path", out.getAbsolutePath());
    o.put("exported", true);
    return o;
  }

  /** Module state truth. Without root authorization the state is
   *  explicitly unknown -- never guessed, and merely rendering UI
   *  never runs su (cached probe only). */
  public static JSONObject status(Context c) throws Exception {
    JSONObject o = new JSONObject();
    o.put("builtin", builtinJson());
    o.put("legs", LEGS);
    o.put("hotLoad", HOT_LOAD);
    o.put("bridgeDoneCriterion", BRIDGE_DONE);
    if (!Shell.rootReadyCached()) {
      o.put("state", "unknown_no_root_auth");
      o.put("note", "还没给本应用 root 授权，模块已刷入/已启用/daemon "
          + "状态查不到（如实报未知）；root 授权后 Muse 经 shell_root "
          + "取内置包直装并回报真值。桥通判据由 Muse 经桥模块通道 "
          + "ping/命令往返确认，App 本地不冒充桥通。");
      return o;
    }
    String script =
        "for d in /data/adb/modules/phonebridge "
        + "/data/adb/modules_update/phonebridge; do "
        + "if [ -f $d/module.prop ]; then echo dir=$d; "
        + "grep -E '^(version|versionCode)=' $d/module.prop; "
        + "[ -f $d/disable ] && echo disabled=1 || echo disabled=0; "
        + "[ -f $d/remove ] && echo remove=1 || echo remove=0; fi; done; "
        + "pidof pbdaemon >/dev/null && echo daemon=1 || echo daemon=0; "
        + "pidof pbroute >/dev/null && echo pbroute=1 || echo pbroute=0; "
        + "[ -f /data/adb/phonebridge/bridge.conf ] && echo conf=1 || echo conf=0";
    JSONObject r = Shell.run(c, "root", script, 30000);
    String out = r.optString("stdout");
    o.put("raw", out.trim());
    boolean installed = out.contains("dir=/data/adb/modules/phonebridge");
    boolean pending = out.contains("modules_update/phonebridge");
    boolean disabled = out.contains("disabled=1");
    boolean daemon = out.contains("daemon=1");
    o.put("installed", installed);
    o.put("pendingReboot", pending);
    o.put("enabled", installed && !disabled);
    o.put("daemonRunning", daemon);
    o.put("pbrouteRunning", out.contains("pbroute=1"));
    o.put("configured", out.contains("conf=1"));
    o.put("state", pending ? "flashed_pending_reboot_or_hotload"
        : !installed ? "not_installed"
        : disabled ? "installed_disabled"
        : daemon ? "installed_daemon_running" : "installed_daemon_down");
    o.put("note", "桥通判据由 Muse 经桥模块通道 ping/命令往返确认，"
        + "daemon 在跑不等于桥通，App 本地不冒充。");
    return o;
  }

  /** Install the built-in package via the root manager CLI.
   *  Does not reboot; hot-load / restart guidance is returned. */
  public static JSONObject installBuiltin(Context c) throws Exception {
    if (!Shell.rootReady())
      throw new IllegalStateException(
          "capability_missing:root 请在 App 内确认 root 已授权本应用");
    JSONObject exp = export(c);
    String path = exp.optString("path");
    String script =
        "p='" + path.replace("'", "'\\''") + "'; "
        + "if command -v magisk >/dev/null 2>&1; then magisk --install-module \"$p\"; "
        + "elif command -v ksud >/dev/null 2>&1; then ksud module install \"$p\"; "
        + "elif [ -x /data/adb/ksud ]; then /data/adb/ksud module install \"$p\"; "
        + "elif command -v apd >/dev/null 2>&1; then apd module install \"$p\"; "
        + "else echo no_module_cli; exit 127; fi";
    JSONObject r = Shell.run(c, "root", script, 180000);
    JSONObject o = new JSONObject();
    o.put("builtin", exp);
    o.put("exit", r.optInt("exit", -1));
    o.put("stdout", r.optString("stdout"));
    o.put("stderr", r.optString("stderr"));
    o.put("installed", r.optInt("exit", -1) == 0);
    o.put("next", HOT_LOAD + " " + LEGS + " " + BRIDGE_DONE);
    Store.audit(c, "内置桥模块直装 exit=" + r.optInt("exit", -1));
    return o;
  }
}
