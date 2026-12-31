package com.musebridge.noroot;
import android.content.*;
import android.os.*;
import org.json.*;
import java.io.*;
import java.lang.reflect.*;
import java.net.*;
import java.util.*;
import java.util.concurrent.*;

/** App-side manager for the privileged helper process.
 *  Route 1 (ADB edition): Shizuku UserService, shell uid 2000 when
 *  Shizuku was ADB-started, uid 0 when root-started.
 *  Route 2 (root edition fallback): app_process HelperMain via su,
 *  same HelperCore over a token-guarded localhost socket.
 *  Binder death / disconnect clears state; next call rebinds. */
public class ShizukuHelper {
  public static final String[] OPS = {
      "user_service_status", "helper_ping", "helper_exec",
      "sys_probe",
      "ui_auto_tree", "ui_auto_screenshot", "ui_auto_tap",
      "ui_auto_long_press", "ui_auto_swipe", "ui_auto_key",
      "ui_auto_input", "ui_auto_find", "ui_auto_click_text",
      "ui_auto_wait_text", "ui_auto_global",
      "vd_create", "vd_launch", "vd_nodes", "vd_shot", "vd_input",
      "vd_finish", "vd_status"};
  static final Set<String> OP_SET = new HashSet<>(Arrays.asList(OPS));
  public static boolean isOp(String t) { return OP_SET.contains(t); }

  static IBinder binder;
  static String route = "none"; // shizuku | root_app_process | none
  static String lastError = "";
  static int helperUid = -1;
  static java.lang.Process rootProc;
  static int rootPort = -1;
  static String rootToken = "";
  static JSONObject lastProbe;
  static long lastProbeAt;
  static final Object LOCK = new Object();

  static void clear(String why) {
    binder = null;
    route = "none";
    helperUid = -1;
    rootPort = -1;
    rootToken = "";
    if (rootProc != null) {
      try { rootProc.destroyForcibly(); } catch (Throwable ignored) {}
      rootProc = null;
    }
    if (why != null && !why.isEmpty()) lastError = why;
  }

  public static JSONObject stateJson(Context c) throws Exception {
    JSONObject o = new JSONObject();
    boolean granted = Shell.adbReady(c);
    o.put("available", granted || Shell.rootReadyCached());
    o.put("bound", binder != null || rootPort > 0);
    o.put("route", route);
    o.put("uid", helperUid);
    o.put("mode", helperUid == 2000 ? "adb"
        : helperUid == 0 ? "root" : "unknown");
    o.put("shizukuGranted", granted);
    o.put("shizukuUid", Shell.shizukuUid());
    o.put("shizukuMode", Shell.shizukuMode());
    o.put("lastError", lastError);
    if (lastProbe != null) {
      o.put("probe", lastProbe);
      o.put("probeAgeMs", System.currentTimeMillis() - lastProbeAt);
    }
    return o;
  }

  static boolean bindShizuku(Context c) {
    try {
      Class<?> k = Class.forName("rikka.shizuku.Shizuku");
      Class<?> argsCls = Class.forName("rikka.shizuku.Shizuku$UserServiceArgs");
      Object args = argsCls.getConstructor(ComponentName.class)
          .newInstance(new ComponentName(c, HelperService.class));
      argsCls.getMethod("daemon", boolean.class).invoke(args, false);
      argsCls.getMethod("version", int.class)
          .invoke(args, HelperCore.VERSION);
      argsCls.getMethod("processNameSuffix", String.class)
          .invoke(args, "helper");
      CountDownLatch latch = new CountDownLatch(1);
      ServiceConnection conn = new ServiceConnection() {
        public void onServiceConnected(ComponentName n, IBinder b) {
          binder = b;
          route = "shizuku";
          try {
            b.linkToDeath(() -> {
              synchronized (LOCK) { clear("binder_dead"); }
            }, 0);
          } catch (Throwable ignored) {}
          latch.countDown();
        }
        public void onServiceDisconnected(ComponentName n) {
          synchronized (LOCK) { clear("service_disconnected"); }
          latch.countDown();
        }
      };
      k.getMethod("bindUserService", argsCls, ServiceConnection.class)
          .invoke(null, args, conn);
      boolean ok = latch.await(20, TimeUnit.SECONDS)
          && binder != null;
      if (!ok) lastError = "user_service_bind_timeout";
      return ok;
    } catch (Throwable t) {
      lastError = "user_service_bind_failed: " + HelperCore.err(t);
      return false;
    }
  }

  static boolean launchRoot(Context c) {
    try {
      String apk = c.getPackageCodePath();
      String cmd = "CLASSPATH='" + apk.replace("'", "'\\''")
          + "' app_process /system/bin "
          + "com.musebridge.noroot.HelperMain";
      java.lang.Process p = new ProcessBuilder("su", "-c", cmd)
          .redirectErrorStream(true).start();
      BufferedReader in = new BufferedReader(
          new InputStreamReader(p.getInputStream(), "UTF-8"));
      ExecutorService ex = Executors.newSingleThreadExecutor();
      Future<String> f = ex.submit(() -> {
        String line;
        long deadline = System.currentTimeMillis() + 20000;
        while (System.currentTimeMillis() < deadline
            && (line = in.readLine()) != null) {
          if (line.startsWith("READY ")) return line;
        }
        return null;
      });
      String ready;
      try { ready = f.get(22, TimeUnit.SECONDS); }
      catch (Exception e) { ready = null; }
      ex.shutdownNow();
      if (ready == null) {
        lastError = "root_helper_start_timeout";
        try { p.destroyForcibly(); } catch (Throwable ignored) {}
        return false;
      }
      String[] parts = ready.split(" ");
      rootPort = Integer.parseInt(parts[1]);
      rootToken = parts[2];
      helperUid = parts.length > 3 ? Integer.parseInt(parts[3]) : 0;
      rootProc = p;
      route = "root_app_process";
      return true;
    } catch (Throwable t) {
      lastError = "root_helper_failed: " + HelperCore.err(t);
      return false;
    }
  }

  /** Ensure a live helper; Shizuku route first when granted. */
  static boolean ensure(Context c) {
    synchronized (LOCK) {
      if (binder != null || rootPort > 0) {
        try {
          JSONObject r = callLocked("ping", new JSONObject());
          if (r.optBoolean("ok")) {
            helperUid = r.optInt("uid", helperUid);
            return true;
          }
        } catch (Throwable t) {
          clear("helper_ping_failed: " + HelperCore.err(t));
        }
      }
      if (Shell.adbReady(c) && bindShizuku(c)) {
        try {
          JSONObject r = callLocked("ping", new JSONObject());
          if (r.optBoolean("ok")) {
            helperUid = r.optInt("uid", -1);
            lastError = "";
            return true;
          }
          lastError = "user_service_ping_failed: "
              + r.optString("error");
        } catch (Throwable t) {
          lastError = "user_service_ping_failed: "
              + HelperCore.err(t);
        }
        clear(lastError);
      }
      if (Shell.rootReady() && launchRoot(c)) {
        try {
          JSONObject r = callLocked("ping", new JSONObject());
          if (r.optBoolean("ok")) {
            helperUid = r.optInt("uid", 0);
            lastError = "";
            return true;
          }
          lastError = "root_helper_ping_failed: "
              + r.optString("error");
        } catch (Throwable t) {
          lastError = "root_helper_ping_failed: "
              + HelperCore.err(t);
        }
        clear(lastError);
      }
      if (lastError.isEmpty())
        lastError = Shell.shizukuInstalled(c)
            ? "shizuku_not_granted_or_root_unavailable"
            : "shizuku_not_installed_and_root_unavailable";
      return false;
    }
  }

  static JSONObject callLocked(String op, JSONObject params)
      throws Exception {
    JSONObject req = new JSONObject();
    req.put("op", op);
    req.put("params", params);
    if (binder != null) {
      Parcel data = Parcel.obtain();
      Parcel reply = Parcel.obtain();
      try {
        data.writeInterfaceToken(HelperService.DESCRIPTOR);
        data.writeString(req.toString());
        binder.transact(HelperService.CODE_CALL, data, reply, 0);
        reply.readException();
        return new JSONObject(reply.readString());
      } finally {
        data.recycle(); reply.recycle();
      }
    }
    if (rootPort > 0) {
      req.put("token", rootToken);
      try (Socket s = new Socket()) {
        s.connect(new InetSocketAddress("127.0.0.1", rootPort), 5000);
        s.setSoTimeout(180000);
        BufferedWriter out = new BufferedWriter(
            new OutputStreamWriter(s.getOutputStream(), "UTF-8"));
        BufferedReader in = new BufferedReader(
            new InputStreamReader(s.getInputStream(), "UTF-8"));
        out.write(req.toString());
        out.write("\n");
        out.flush();
        String line = in.readLine();
        if (line == null)
          throw new IOException("root helper closed connection");
        return new JSONObject(line);
      }
    }
    throw new IllegalStateException("helper_not_bound");
  }

  public static JSONObject call(Context c, String op, JSONObject p)
      throws Exception {
    if (!ensure(c))
      throw new IllegalStateException(
          "capability_missing:helper " + lastError
          + " 请在 App 的 ADB 页完成 Shizuku 授权，或确认 root 已授权");
    synchronized (LOCK) {
      JSONObject r = callLocked(op, p);
      r.put("route", route);
      return r;
    }
  }

  /** Active probe: bind + ping + ui tree + vd status, cached. */
  public static JSONObject probe(Context c) throws Exception {
    JSONObject o = stateJson(c);
    if (!ensure(c)) {
      o.put("available", false);
      o.put("error", lastError);
      lastProbe = o; lastProbeAt = System.currentTimeMillis();
      return o;
    }
    synchronized (LOCK) {
      JSONObject ping = callLocked("ping", new JSONObject());
      o.put("ping", ping);
      o.put("bound", true);
      o.put("route", route);
      o.put("uid", ping.optInt("uid", -1));
      o.put("mode", ping.optString("mode", "unknown"));
      JSONObject ua = new JSONObject();
      try {
        JSONObject tree = callLocked("ui_auto_tree",
            new JSONObject().put("displayId", -1));
        ua.put("available", tree.optBoolean("ok"));
        ua.put("nodes", tree.optJSONArray("nodes") == null ? 0
            : tree.optJSONArray("nodes").length());
        ua.put("package", tree.optString("package"));
        if (!tree.optBoolean("ok"))
          ua.put("error", tree.optString("error"));
      } catch (Throwable t) {
        ua.put("available", false);
        ua.put("error", HelperCore.err(t));
      }
      o.put("uiAutomation", ua);
      JSONObject vd = new JSONObject();
      try {
        JSONObject st = callLocked("vd_status", new JSONObject());
        vd.put("available", st.optBoolean("ok"));
        vd.put("active", st.optBoolean("active"));
        vd.put("displayId", st.optInt("displayId", -1));
        vd.put("trusted", st.optBoolean("trusted"));
        vd.put("lastError", st.optString("lastError"));
      } catch (Throwable t) {
        vd.put("available", false);
        vd.put("error", HelperCore.err(t));
      }
      o.put("virtualDisplay", vd);
      o.put("available", true);
    }
    lastProbe = o; lastProbeAt = System.currentTimeMillis();
    return o;
  }

  public static JSONObject handle(Context c, String type,
      JSONObject p) throws Exception {
    if ("user_service_status".equals(type)) {
      JSONObject d = new JSONObject();
      d.put("type", type);
      d.put("helper", probe(c));
      return d;
    }
    String op = "helper_ping".equals(type) ? "ping"
        : "helper_exec".equals(type) ? "exec" : type;
    JSONObject r = call(c, op, p);
    if (!r.optBoolean("ok"))
      throw new IllegalStateException(r.optString("error",
          "helper_failed"));
    r.put("type", type);
    r.put("via", "helper_" + route);
    return r;
  }
}
