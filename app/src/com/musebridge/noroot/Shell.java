package com.musebridge.noroot;
import android.content.*;
import android.content.pm.*;
import android.provider.Settings;
import org.json.*;
import java.io.*;
import java.util.*;
import java.util.concurrent.*;

/** Three editions in one app, capability by live probe, never claimed:
 *  - noroot: accessibility / notification only (no shell).
 *  - adb: shell uid 2000 via Shizuku (user installs + activates Shizuku
 *    by wireless debugging or computer ADB, then grants this app).
 *    Execution goes through the Shizuku API class when present in the
 *    process; without it the probe reports unavailable and commands
 *    return capability_missing instead of pretending.
 *  - root: shell uid 0 via su (user's root manager prompts on first use).
 *  Shell scopes: shell_adb / shell_root, granted by the pairing mode. */
public class Shell {
  public static final String SHIZUKU_PKG = "moe.shizuku.privileged.api";
  static final int OUT_CAP = 512 * 1024;
  static final long TIMEOUT_MS = 30_000;

  public static boolean shizukuInstalled(Context c) {
    try {
      c.getPackageManager().getPackageInfo(SHIZUKU_PKG, 0);
      return true;
    } catch (Exception e) { return false; }
  }
  /** Shizuku API present in-process (bundled API + binder delivered). */
  public static boolean shizukuApiPresent() {
    try {
      Class<?> k = Class.forName("rikka.shizuku.Shizuku");
      Object ping = k.getMethod("pingBinder").invoke(null);
      return Boolean.TRUE.equals(ping);
    } catch (Throwable t) { return false; }
  }
  public static boolean shizukuGranted() {
    try {
      Class<?> k = Class.forName("rikka.shizuku.Shizuku");
      int r = (Integer) k.getMethod("checkSelfPermission").invoke(null);
      return r == PackageManager.PERMISSION_GRANTED;
    } catch (Throwable t) { return false; }
  }
  /** Ask Shizuku for permission (its own dialog). Result arrives via
   *  the OnRequestPermissionResultListener the activity registers. */
  public static boolean shizukuRequestPermission(int requestCode) {
    try {
      Class<?> k = Class.forName("rikka.shizuku.Shizuku");
      k.getMethod("requestPermission", int.class).invoke(null, requestCode);
      return true;
    } catch (Throwable t) { return false; }
  }
  // ---- Root presence vs authorization (never conflated in UI) ----
  static final String[] ROOT_MANAGERS = {
      "com.sukisu.nova", "me.weishu.kernelsu", "com.rifsxd.ksunext",
      "com.topjohnwu.magisk", "io.github.huskydg.magisk",
      "me.bmax.apatch", "com.bmax.apatch"};
  /** Installed root manager package, or "" when none found. */
  public static String rootManagerPkg(Context c) {
    for (String pkg : ROOT_MANAGERS) {
      try { c.getPackageManager().getPackageInfo(pkg, 0); return pkg; }
      catch (Exception ignored) {}
    }
    return "";
  }
  public static String rootManagerName(Context c) {
    String pkg = rootManagerPkg(c);
    if (pkg.contains("sukisu")) return "SukiSU";
    if (pkg.contains("kernelsu") || pkg.contains("ksunext")) return "KernelSU";
    if (pkg.contains("magisk")) return "Magisk";
    if (pkg.contains("apatch")) return "APatch";
    return "root 管理器";
  }
  public static boolean suBinaryPresent() {
    String[] paths = {"/system/bin/su", "/system/xbin/su", "/sbin/su",
        "/debug_ramdisk/su", "/data/adb/ksu/bin/su"};
    for (String path : paths) if (new java.io.File(path).exists()) return true;
    return false;
  }
  /** Device is rooted (manager or su present), regardless of whether
   *  this app is authorized yet. */
  public static boolean deviceRooted(Context c) {
    return !rootManagerPkg(c).isEmpty() || suBinaryPresent();
  }
  // ---- ADB / wireless-ADB detection (read-only settings probes) ----
  static int globalInt(Context c, String key) {
    try { return Settings.Global.getInt(c.getContentResolver(), key, 0); }
    catch (Exception e) { return 0; }
  }
  public static boolean devOptionsOn(Context c) {
    return globalInt(c, Settings.Global.DEVELOPMENT_SETTINGS_ENABLED) == 1;
  }
  public static boolean adbEnabled(Context c) {
    return globalInt(c, Settings.Global.ADB_ENABLED) == 1;
  }
  /** Wireless debugging toggle (Android 11+); key absent on old versions. */
  public static boolean wirelessAdbOn(Context c) {
    return globalInt(c, "adb_wifi_enabled") == 1;
  }
  static String sysProp(String key) {
    try {
      Class<?> sp = Class.forName("android.os.SystemProperties");
      return String.valueOf(sp.getMethod("get", String.class, String.class)
          .invoke(null, key, ""));
    } catch (Throwable t) { return ""; }
  }
  public static String adbTcpPort() {
    String p = sysProp("service.adb.tcp.port");
    if (p.isEmpty() || "-1".equals(p)) p = sysProp("persist.adb.tcp.port");
    return ("-1".equals(p) ? "" : p);
  }
  /** Bridge module (root edition) installed? Checked via su only, because
   *  /data/adb is not readable without root. Module package itself is a
   *  later deliverable; this probe + in-app guide are ready for it. */
  public static boolean bridgeModuleInstalled() {
    if (!rootReady()) return false;
    try {
      JSONObject r = execRaw(new String[]{"su", "-c",
          "test -f /data/adb/modules/phonebridge/module.prop && echo yes"}, 8000);
      return r.optString("stdout").contains("yes");
    } catch (Exception e) { return false; }
  }
  /** adb edition ready only when Shizuku is installed, running and granted. */
  public static boolean adbReady(Context c) {
    return shizukuInstalled(c) && shizukuApiPresent() && shizukuGranted();
  }
  /** Three-state truth for guidance: exactly one next action per state. */
  public static String shizukuState(Context c) {
    if (!shizukuInstalled(c)) return "not_installed";
    if (!shizukuApiPresent()) return "not_running";
    if (!shizukuGranted()) return "not_granted";
    return "ready";
  }
  static int shizukuInt(String method) {
    try {
      Class<?> k = Class.forName("rikka.shizuku.Shizuku");
      return (Integer) k.getMethod(method).invoke(null);
    } catch (Throwable t) { return -1; }
  }
  /** Shell uid Shizuku runs as (2000 = adb shell, 0 = root mode), -1 unknown. */
  public static int shizukuUid() { return shizukuApiPresent() ? shizukuInt("getUid") : -1; }
  public static int shizukuVersion() { return shizukuApiPresent() ? shizukuInt("getVersion") : -1; }
  public static int shizukuServerPatch() {
    return shizukuApiPresent() ? shizukuInt("getServerPatchVersion") : -1;
  }
  /** Truthful Shizuku identity: uid 2000 = ADB-started, uid 0 =
   *  root-started (never reported as ADB), anything else unknown. */
  public static String shizukuMode() {
    int uid = shizukuUid();
    return uid == 2000 ? "adb" : uid == 0 ? "shizuku_root" : "unknown";
  }
  /** Bootstrap truth: the switches/permissions adb_bootstrap sets,
   *  each read back live so the ADB page and capabilities never claim
   *  a state the phone is not in. */
  public static JSONObject bootstrapJson(Context c) throws Exception {
    JSONObject b = new JSONObject();
    b.put("accessibility",
        BridgeAccessibilityService.instance != null);
    String a11y = Settings.Secure.getString(c.getContentResolver(),
        "enabled_accessibility_services");
    b.put("accessibilityListed",
        a11y != null && a11y.contains(c.getPackageName()));
    String notif = Settings.Secure.getString(c.getContentResolver(),
        "enabled_notification_listeners");
    b.put("notificationListener",
        notif != null && notif.contains(c.getPackageName()));
    b.put("overlay", Settings.canDrawOverlays(c));
    android.os.PowerManager pm = (android.os.PowerManager)
        c.getSystemService(Context.POWER_SERVICE);
    b.put("batteryWhitelistSelf", pm != null
        && pm.isIgnoringBatteryOptimizations(c.getPackageName()));
    b.put("batteryWhitelistShizuku", pm != null
        && pm.isIgnoringBatteryOptimizations(SHIZUKU_PKG));
    b.put("writeSecureSettings", c.checkSelfPermission(
        "android.permission.WRITE_SECURE_SETTINGS")
        == PackageManager.PERMISSION_GRANTED);
    b.put("dump", c.checkSelfPermission("android.permission.DUMP")
        == PackageManager.PERMISSION_GRANTED);
    b.put("usageStatsPermission", c.checkSelfPermission(
        "android.permission.PACKAGE_USAGE_STATS")
        == PackageManager.PERMISSION_GRANTED);
    boolean usageOp = false;
    try {
      android.app.AppOpsManager ao = (android.app.AppOpsManager)
          c.getSystemService(Context.APP_OPS_SERVICE);
      usageOp = ao != null && ao.checkOpNoThrow(
          android.app.AppOpsManager.OPSTR_GET_USAGE_STATS,
          android.os.Process.myUid(), c.getPackageName())
          == android.app.AppOpsManager.MODE_ALLOWED;
    } catch (Exception ignored) {}
    b.put("usageStatsAppOp", usageOp);
    return b;
  }

  static volatile Boolean rootCache;
  static volatile long rootCacheAt;
  static final Object SU_LOCK = new Object();
  /** Cached probe only, never runs su. UI rendering uses this so merely
   *  opening/rebuilding a page never spams the root manager (repeated
   *  background su attempts get silently denied/throttled and can bury
   *  the one real authorization prompt). */
  public static boolean rootReadyCached() {
    return Boolean.TRUE.equals(rootCache);
  }
  /** Live root probe: `su -c id` must report uid=0. Positive cached
   *  60 s, negative cached 5 min so status polling cannot spam su.
   *  Serialized: only one su attempt at a time, ever. */
  public static boolean rootReady() {
    long now = System.currentTimeMillis();
    if (rootCache != null
        && now - rootCacheAt < (rootCache ? 60_000 : 300_000)) return rootCache;
    synchronized (SU_LOCK) {
      now = System.currentTimeMillis();
      if (rootCache != null
          && now - rootCacheAt < (rootCache ? 60_000 : 300_000)) return rootCache;
      boolean ok = probeSu(8000);
      rootCache = ok;
      rootCacheAt = System.currentTimeMillis();
      return ok;
    }
  }
  static boolean probeSu(long timeoutMs) {
    try {
      JSONObject r = execRaw(new String[]{"su", "-c", "id"}, timeoutMs);
      return r.optInt("exit", -1) == 0
          && r.optString("stdout").contains("uid=0");
    } catch (Exception e) { return false; }
  }
  /** The one explicit authorization attempt, triggered by the user's
   *  tap in the foreground activity: single su invocation, 60 s for
   *  the manager dialog (the old 8 s probe could kill the prompt),
   *  no parallel probes while it waits. */
  public static boolean requestRoot() {
    synchronized (SU_LOCK) {
      boolean ok = probeSu(60_000);
      rootCache = ok;
      rootCacheAt = System.currentTimeMillis();
      return ok;
    }
  }
  /** Highest edition actually available right now. */
  public static String edition(Context c) {
    if (rootReadyCached()) return "root";
    if (adbReady(c)) return "adb";
    return "noroot";
  }
  public static JSONObject probeJson(Context c) throws Exception {
    JSONObject o = new JSONObject();
    o.put("edition", edition(c));
    JSONObject adb = new JSONObject();
    adb.put("shizukuInstalled", shizukuInstalled(c));
    adb.put("shizukuRunning", shizukuApiPresent());
    adb.put("shizukuGranted", shizukuGranted());
    adb.put("ready", adbReady(c));
    adb.put("state", shizukuState(c));
    adb.put("uid", shizukuUid());
    adb.put("mode", shizukuMode());
    adb.put("binderAlive", shizukuApiPresent());
    adb.put("shizukuVersion", shizukuVersion());
    adb.put("serverPatchVersion", shizukuServerPatch());
    adb.put("devOptions", devOptionsOn(c));
    adb.put("adbEnabled", adbEnabled(c));
    adb.put("wirelessAdb", wirelessAdbOn(c));
    adb.put("adbTcpPort", adbTcpPort());
    adb.put("bootstrap", bootstrapJson(c));
    o.put("adb", adb);
    JSONObject root = new JSONObject();
    root.put("ready", rootReadyCached());
    root.put("deviceRooted", deviceRooted(c));
    root.put("rootManager", rootManagerName(c));
    root.put("bridgeModule", bridgeModuleInstalled());
    o.put("root", root);
    return o;
  }

  // ---- Running-process registry: cancel really kills the process ----
  static final Map<String, Object> RUNNING =
      new ConcurrentHashMap<>();
  /** Kill the shell process running for this command id, if any.
   *  Returns true when a live process was destroyed. */
  public static boolean cancelRunning(String commandId) {
    if (commandId == null || commandId.isEmpty()) return false;
    Object proc = RUNNING.remove(commandId);
    if (proc == null) return false;
    try {
      if (proc instanceof Process) {
        ((Process) proc).destroyForcibly();
      } else {
        proc.getClass().getMethod("destroy").invoke(proc);
      }
      return true;
    } catch (Exception e) { return false; }
  }
  public static int runningCount() { return RUNNING.size(); }

  static class ReadResult {
    String text = ""; boolean truncated = false; long bytes = 0;
  }
  static ReadResult readCap(InputStream in) {
    ReadResult rr = new ReadResult();
    try {
      ByteArrayOutputStream o = new ByteArrayOutputStream();
      byte[] buf = new byte[8192];
      int n;
      while ((n = in.read(buf)) > 0) {
        rr.bytes += n;
        if (o.size() < OUT_CAP)
          o.write(buf, 0, Math.min(n, OUT_CAP - o.size()));
        if (rr.bytes > OUT_CAP) rr.truncated = true;
      }
      rr.text = o.toString("UTF-8");
    } catch (Exception e) { /* keep what we have */ }
    return rr;
  }
  static ReadResult getQuiet(Future<ReadResult> f) {
    try { return f.get(2, TimeUnit.SECONDS); }
    catch (Exception e) { return new ReadResult(); }
  }
  static void putStreams(JSONObject o, ReadResult out, ReadResult err)
      throws Exception {
    o.put("stdout", out.text);
    o.put("stderr", err.text);
    o.put("stdoutTruncated", out.truncated);
    o.put("stderrTruncated", err.truncated);
    o.put("truncated", out.truncated || err.truncated);
    o.put("stdoutBytes", out.bytes);
    o.put("stderrBytes", err.bytes);
  }

  static JSONObject execRaw(String[] argv, long timeoutMs) throws Exception {
    return execRawStdin(argv, timeoutMs, null, null);
  }
  static JSONObject execRawStdin(String[] argv, long timeoutMs,
      String stdin) throws Exception {
    return execRawStdin(argv, timeoutMs, stdin, null);
  }
  static JSONObject execRawStdin(String[] argv, long timeoutMs,
      String stdin, String commandId) throws Exception {
    Process p = new ProcessBuilder(argv).redirectErrorStream(false).start();
    if (commandId != null && !commandId.isEmpty())
      RUNNING.put(commandId, p);
    try {
      ExecutorService ex = Executors.newFixedThreadPool(3);
      Future<ReadResult> outF = ex.submit(() -> readCap(p.getInputStream()));
      Future<ReadResult> errF = ex.submit(() -> readCap(p.getErrorStream()));
      ex.submit(() -> {
        try (OutputStream os = p.getOutputStream()) {
          if (stdin != null) os.write(stdin.getBytes("UTF-8"));
        } catch (Exception ignored) {}
        return null;
      });
      boolean done = p.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
      if (!done) p.destroyForcibly();
      JSONObject o = new JSONObject();
      o.put("exit", done ? p.exitValue() : -1);
      o.put("timeout", !done);
      putStreams(o, getQuiet(outF), getQuiet(errF));
      ex.shutdownNow();
      return o;
    } finally {
      if (commandId != null) RUNNING.remove(commandId, p);
    }
  }

  /** Run one shell command for an authorized edition. */
  public static JSONObject run(Context c, String edition, String cmd)
      throws Exception { return run(c, edition, cmd, TIMEOUT_MS); }
  public static JSONObject run(Context c, String edition, String cmd,
      long timeoutMs) throws Exception {
    return run(c, edition, cmd, timeoutMs, null, null);
  }
  public static JSONObject run(Context c, String edition, String cmd,
      long timeoutMs, String stdin) throws Exception {
    return run(c, edition, cmd, timeoutMs, stdin, null);
  }
  public static JSONObject run(Context c, String edition, String cmd,
      long timeoutMs, String stdin, String commandId) throws Exception {
    timeoutMs = Math.max(1000, Math.min(timeoutMs, 300_000));
    if (cmd == null || cmd.trim().isEmpty())
      throw new IllegalStateException("shell_empty_command");
    if (cmd.length() > 65536)
      throw new IllegalStateException("shell_command_too_long");
    JSONObject o;
    if ("root".equals(edition)) {
      if (!rootReady())
        throw new IllegalStateException(
            "capability_missing:root 请在 App 内确认 root 已授权本应用");
      o = execRawStdin(new String[]{"su", "-c", cmd}, timeoutMs, stdin,
          commandId);
    } else if ("adb".equals(edition)) {
      o = runShizuku(c, cmd, timeoutMs, stdin, commandId);
    } else {
      throw new IllegalStateException("unsupported_edition:" + edition);
    }
    o.put("edition", edition);
    if ("adb".equals(edition)) {
      o.put("shizukuUid", shizukuUid());
      o.put("shizukuMode", shizukuMode());
    }
    return o;
  }

  static JSONObject runShizuku(Context c, String cmd, long timeoutMs,
      String stdin, String commandId) throws Exception {
    if (!shizukuInstalled(c))
      throw new IllegalStateException("capability_missing:shizuku_not_installed"
          + " 请按 App 内 ADB 版指引安装并激活 Shizuku");
    if (!shizukuApiPresent())
      throw new IllegalStateException("capability_missing:shizuku_not_running"
          + " 请打开 Shizuku 并用无线调试/电脑 ADB 激活后再试");
    if (!shizukuGranted())
      throw new IllegalStateException("capability_missing:shizuku_not_granted"
          + " 请在 Shizuku 里授权 Muse Phone Bridge");
    // API 13 removed Shizuku.newProcess from the client class; the
    // server interface IShizukuService.newProcess still exists and is
    // bundled in the jar. Go through its Stub with Shizuku.getBinder().
    Class<?> k = Class.forName("rikka.shizuku.Shizuku");
    Object binder = k.getMethod("getBinder").invoke(null);
    Class<?> stub = Class.forName("moe.shizuku.server.IShizukuService$Stub");
    Object svc = stub.getMethod("asInterface",
        Class.forName("android.os.IBinder")).invoke(null, binder);
    Object proc = svc.getClass().getMethod("newProcess", String[].class,
        String[].class, String.class).invoke(svc,
        new String[]{"sh", "-c", cmd}, null, null);
    if (commandId != null && !commandId.isEmpty())
      RUNNING.put(commandId, proc);
    try {
      Class<?> pc = proc.getClass();
      if (stdin != null) {
        try (OutputStream os = (OutputStream) pc.getMethod("getOutputStream")
            .invoke(proc)) {
          os.write(stdin.getBytes("UTF-8"));
        } catch (Exception ignored) {}
      } else {
        try { ((OutputStream) pc.getMethod("getOutputStream").invoke(proc)).close(); }
        catch (Exception ignored) {}
      }
      ExecutorService ex = Executors.newFixedThreadPool(2);
      Future<ReadResult> outF = ex.submit(
          () -> readCap((InputStream) pc.getMethod("getInputStream").invoke(proc)));
      Future<ReadResult> errF = ex.submit(
          () -> readCap((InputStream) pc.getMethod("getErrorStream").invoke(proc)));
      long deadline = System.currentTimeMillis() + timeoutMs;
      int exit = -1;
      boolean done = false;
      boolean binderDead = false;
      while (System.currentTimeMillis() < deadline) {
        try {
          exit = (Integer) pc.getMethod("exitValue").invoke(proc);
          done = true;
          break;
        } catch (Exception e) {
          // Binder died mid-command: fail explicitly, never hang.
          if (!shizukuApiPresent()) { binderDead = true; break; }
          Thread.sleep(100);
        }
      }
      if (!done) {
        try { pc.getMethod("destroy").invoke(proc); } catch (Exception ignored) {}
      }
      JSONObject o = new JSONObject();
      o.put("exit", exit);
      o.put("timeout", !done && !binderDead);
      ReadResult out = getQuiet(outF), err = getQuiet(errF);
      if (binderDead) {
        err.text = "shizuku_binder_dead: Shizuku 进程已退出，命令中断，"
            + "请重新激活 Shizuku 后重试";
        o.put("binderDead", true);
      }
      putStreams(o, out, err);
      ex.shutdownNow();
      return o;
    } finally {
      if (commandId != null) RUNNING.remove(commandId, proc);
    }
  }
}
