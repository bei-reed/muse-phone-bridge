package com.musebridge.noroot;
import android.os.Looper;
import org.json.JSONObject;
import java.io.*;
import java.net.*;
import java.security.SecureRandom;

/** Root fallback entry: launched via
 *  `su -c CLASSPATH=<apk> app_process /system/bin
 *   com.musebridge.noroot.HelperMain`
 *  when Shizuku is not granted but root is. Serves the same
 *  HelperCore over a localhost socket; prints
 *  "READY <port> <token>" on stdout for the app to pick up.
 *  One JSON request per line, token required on every line:
 *  {"token":"...","op":"ping","params":{}} */
public class HelperMain {
  static JSONObject call(HelperCore core, String op, JSONObject p)
      throws Exception {
    JSONObject req = new JSONObject();
    req.put("op", op); req.put("params", p);
    return core.handle(req);
  }
  static void selftest(HelperCore core) throws Exception {
    JSONObject out = new JSONObject();
    out.put("ping", call(core, "ping", new JSONObject()));
    out.put("sys_probe", call(core, "sys_probe", new JSONObject()));
    JSONObject tree = call(core, "ui_auto_tree",
        new JSONObject().put("displayId", -1));
    JSONObject treeSum = new JSONObject();
    treeSum.put("ok", tree.optBoolean("ok"));
    treeSum.put("package", tree.optString("package"));
    treeSum.put("nodes", tree.optJSONArray("nodes") == null ? 0
        : tree.optJSONArray("nodes").length());
    treeSum.put("error", tree.optString("error"));
    out.put("ui_auto_tree", treeSum);
    JSONObject shot = call(core, "ui_auto_screenshot",
        new JSONObject());
    JSONObject shotSum = new JSONObject();
    shotSum.put("ok", shot.optBoolean("ok"));
    shotSum.put("bytes", shot.optInt("bytes"));
    shotSum.put("via", shot.optString("via"));
    shotSum.put("error", shot.optString("error"));
    out.put("ui_auto_screenshot", shotSum);
    JSONObject vd = call(core, "vd_create", new JSONObject()
        .put("width", 1080).put("height", 2400).put("dpi", 420)
        .put("force", true));
    out.put("vd_create", vd);
    if (vd.optBoolean("active")) {
      out.put("vd_launch", call(core, "vd_launch",
          new JSONObject().put("package", "com.android.settings")
              .put("waitMs", 2500)));
      JSONObject nodes = call(core, "vd_nodes", new JSONObject());
      JSONObject nSum = new JSONObject();
      nSum.put("ok", nodes.optBoolean("ok"));
      nSum.put("package", nodes.optString("package"));
      nSum.put("nodes", nodes.optJSONArray("nodes") == null ? 0
          : nodes.optJSONArray("nodes").length());
      nSum.put("error", nodes.optString("error"));
      nSum.put("windows", nodes.optJSONArray("windows"));
      out.put("vd_nodes", nSum);
      JSONObject dbg = call(core, "exec", new JSONObject()
          .put("cmd", "dumpsys activity activities | grep -iE "
              + "'displayId|mResumedActivity|topResumed' | head -n 30")
          .put("timeoutMs", 20000));
      out.put("vd_debug", dbg.optString("stdout"));
      JSONObject vshot = call(core, "vd_shot", new JSONObject());
      JSONObject vsSum = new JSONObject();
      vsSum.put("ok", vshot.optBoolean("ok"));
      vsSum.put("bytes", vshot.optInt("bytes"));
      vsSum.put("error", vshot.optString("error"));
      out.put("vd_shot", vsSum);
      out.put("vd_input", call(core, "vd_input",
          new JSONObject().put("action", "tap")
              .put("x", 540).put("y", 1200)));
      out.put("vd_finish", call(core, "vd_finish",
          new JSONObject()));
    }
    core.shutdown();
    System.out.println("SELFTEST " + out.toString());
    System.out.flush();
    System.exit(0);
  }
  public static void main(String[] args) throws Exception {
    Looper.prepareMainLooper();
    HelperCore core = new HelperCore(null);
    if (args.length > 0 && "--selftest".equals(args[0])) {
      selftest(core);
      return;
    }
    byte[] tb = new byte[18];
    new SecureRandom().nextBytes(tb);
    StringBuilder ts = new StringBuilder();
    for (byte b : tb) ts.append(String.format("%02x", b));
    String token = ts.toString();
    ServerSocket server = new ServerSocket(0, 8,
        InetAddress.getByName("127.0.0.1"));
    System.out.println("READY " + server.getLocalPort() + " "
        + token + " " + android.os.Process.myUid());
    System.out.flush();
    // Exit when the parent app process goes away / socket idle 30min
    // is handled app-side by killing the su process; here just serve.
    while (true) {
      Socket s = server.accept();
      new Thread(() -> {
        try (BufferedReader in = new BufferedReader(
                new InputStreamReader(s.getInputStream(), "UTF-8"));
             BufferedWriter out = new BufferedWriter(
                new OutputStreamWriter(s.getOutputStream(), "UTF-8"))) {
          String line;
          while ((line = in.readLine()) != null) {
            JSONObject res;
            try {
              JSONObject req = new JSONObject(line);
              if (!token.equals(req.optString("token"))) {
                res = new JSONObject().put("ok", false)
                    .put("error", "bad_token");
              } else if ("shutdown".equals(req.optString("op"))) {
                core.shutdown();
                out.write("{\"ok\":true,\"shutdown\":true}\n");
                out.flush();
                System.exit(0);
                return;
              } else {
                res = core.handle(req);
              }
            } catch (Throwable t) {
              res = new JSONObject().put("ok", false)
                  .put("error", HelperCore.err(t));
            }
            out.write(res.toString());
            out.write("\n");
            out.flush();
          }
        } catch (Throwable ignored) {
        } finally {
          try { s.close(); } catch (Throwable ignored) {}
        }
      }).start();
    }
  }
}
