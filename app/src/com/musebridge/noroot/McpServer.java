package com.musebridge.noroot;
import android.content.*;
import android.os.*;
import org.json.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.*;

/** Optional MCP server for other AIs (v1.9.47). Default OFF.
 *  When on, listens on LAN port 8765, token required
 *  (Authorization: Bearer). Tools: screen_text, tap, list_files,
 *  notifications. Banking/payment apps are always blocked, and a
 *  session switch must be manually opened; screen-off closes it.
 *  Turning the switch off closes the port immediately. */
public class McpServer {
  public static final int PORT = 8765;
  static volatile ServerSocket server;
  static volatile boolean sessionOpen;
  static Context ctx;
  static BroadcastReceiver screenOffReceiver;
  static final String[] BLOCKED = {
    "bank", "pay", "alipay", "wechatpay", "wallet", "icbc", "ccb",
    "abc", "boc", "cmb", "psbc", "unionpay", "paypal", "venmo"};
  public static boolean enabled(Context c) {
    return c.getSharedPreferences("bridge", 0)
        .getBoolean("mcp_enabled", false);
  }
  public static String token(Context c) {
    SharedPreferences p = c.getSharedPreferences("bridge", 0);
    String t = p.getString("mcp_token", "");
    if (t.isEmpty()) {
      byte[] b = new byte[18]; new SecureRandom().nextBytes(b);
      StringBuilder sb = new StringBuilder();
      for (byte x : b) sb.append(String.format("%02x", x));
      t = sb.toString();
      p.edit().putString("mcp_token", t).apply();
    }
    return t;
  }
  public static synchronized void setEnabled(Context c, boolean on) {
    ctx = c.getApplicationContext();
    c.getSharedPreferences("bridge", 0).edit()
        .putBoolean("mcp_enabled", on).apply();
    if (on && !Store.masterPaused(c)) start(); else stop();
  }
  /** Rotate the token: old token stops working immediately. */
  public static String rotateToken(Context c) {
    byte[] b = new byte[18]; new SecureRandom().nextBytes(b);
    StringBuilder sb = new StringBuilder();
    for (byte x : b) sb.append(String.format("%02x", x));
    String t = sb.toString();
    c.getSharedPreferences("bridge", 0).edit()
        .putString("mcp_token", t).apply();
    return t;
  }
  /** First LAN IPv4 of this phone, "" when none (Wi-Fi off etc). */
  public static String lanIp() {
    try {
      java.util.Enumeration<NetworkInterface> ifs =
          NetworkInterface.getNetworkInterfaces();
      String fallback = "";
      while (ifs.hasMoreElements()) {
        NetworkInterface ni = ifs.nextElement();
        if (!ni.isUp() || ni.isLoopback()) continue;
        java.util.Enumeration<InetAddress> addrs = ni.getInetAddresses();
        while (addrs.hasMoreElements()) {
          InetAddress a = addrs.nextElement();
          if (a instanceof Inet4Address && !a.isLoopbackAddress()) {
            String ip = a.getHostAddress();
            if (ip.startsWith("192.168.") || ip.startsWith("10.")
                || ip.startsWith("172.")) return ip;
            if (fallback.isEmpty()) fallback = ip;
          }
        }
      }
      return fallback;
    } catch (Exception e) { return ""; }
  }
  public static String endpoint(Context c) {
    String ip = lanIp();
    return "http://" + (ip.isEmpty() ? "<手机IP>" : ip) + ":" + PORT + "/";
  }
  /** Ready-to-paste MCP client config JSON for other AIs. */
  public static String configJson(Context c) {
    try {
      JSONObject headers = new JSONObject()
          .put("Authorization", "Bearer " + token(c));
      JSONObject srv = new JSONObject()
          .put("url", endpoint(c)).put("headers", headers);
      return new JSONObject().put("mcpServers",
          new JSONObject().put("muse-phone-bridge", srv))
          .toString(2);
    } catch (Exception e) { return "{}"; }
  }
  public static void setSession(boolean open) { sessionOpen = open; }
  public static boolean sessionOpen() { return sessionOpen; }
  static synchronized void start() {
    if (server != null) return;
    new Thread(() -> {
      try {
        server = new ServerSocket(PORT);
        while (server != null && !server.isClosed()) {
          Socket s = server.accept();
          new Thread(() -> handle(s)).start();
        }
      } catch (Exception ignored) {}
    }).start();
    // screen-off closes the session (registered once, unregistered
    // on stop so restarts never stack receivers)
    try {
      if (screenOffReceiver == null) {
        screenOffReceiver = new BroadcastReceiver() {
          public void onReceive(Context c, Intent i) {
            sessionOpen = false;
          }
        };
        ctx.registerReceiver(screenOffReceiver,
            new IntentFilter(Intent.ACTION_SCREEN_OFF));
      }
    } catch (Exception ignored) {}
  }
  public static synchronized void stop() {
    sessionOpen = false;
    try { if (server != null) server.close(); } catch (Exception ignored) {}
    server = null;
    if (screenOffReceiver != null && ctx != null) {
      try { ctx.unregisterReceiver(screenOffReceiver); }
      catch (Exception ignored) {}
      screenOffReceiver = null;
    }
  }
  static boolean blockedPkg(String pkg) {
    if (pkg == null) return false;
    String p = pkg.toLowerCase(Locale.US);
    for (String b : BLOCKED) if (p.contains(b)) return true;
    return false;
  }
  static void handle(Socket s) {
    try {
      s.setSoTimeout(15000);
      BufferedReader in = new BufferedReader(new InputStreamReader(
          s.getInputStream(), StandardCharsets.UTF_8));
      String line = in.readLine();
      if (line == null) { s.close(); return; }
      Map<String, String> h = new HashMap<>();
      int len = 0;
      while ((line = in.readLine()) != null && !line.isEmpty()) {
        int i = line.indexOf(':');
        if (i > 0) h.put(line.substring(0, i).trim().toLowerCase(Locale.US),
            line.substring(i + 1).trim());
      }
      try { len = Integer.parseInt(h.getOrDefault("content-length", "0")); }
      catch (Exception ignored) {}
      char[] buf = new char[Math.max(0, len)];
      int off = 0;
      while (off < len) {
        int n = in.read(buf, off, len - off);
        if (n < 0) break; off += n;
      }
      String auth = h.getOrDefault("authorization", "");
      JSONObject resp;
      if (!auth.equals("Bearer " + token(ctx))) {
        resp = err(-32001, "unauthorized");
      } else {
        resp = dispatch(new JSONObject(new String(buf, 0, off)));
      }
      if (resp == null) { // notification: 202, no body
        OutputStream os0 = s.getOutputStream();
        os0.write(("HTTP/1.1 202 Accepted\r\nContent-Length: 0\r\n\r\n")
            .getBytes(StandardCharsets.UTF_8));
        os0.flush(); s.close(); return;
      }
      byte[] out = resp.toString().getBytes(StandardCharsets.UTF_8);
      OutputStream os = s.getOutputStream();
      os.write(("HTTP/1.1 200 OK\r\nContent-Type: application/json\r\n"
          + "Content-Length: " + out.length + "\r\n\r\n")
          .getBytes(StandardCharsets.UTF_8));
      os.write(out); os.flush(); s.close();
    } catch (Exception ignored) {
      try { s.close(); } catch (Exception ignored2) {}
    }
  }
  static JSONObject err(int code, String msg) throws Exception {
    return new JSONObject().put("jsonrpc", "2.0").put("id", 0)
        .put("error", new JSONObject().put("code", code)
            .put("message", msg));
  }
  static JSONObject ok(Object id, JSONObject result) throws Exception {
    return new JSONObject().put("jsonrpc", "2.0").put("id", id)
        .put("result", result);
  }
  static JSONObject dispatch(JSONObject req) throws Exception {
    String method = req.optString("method");
    Object id = req.opt("id");
    if (method.startsWith("notifications/")) return null;
    if ("ping".equals(method)) return ok(id, new JSONObject());
    if (ctx != null && Store.masterPaused(ctx))
      return err(-32003, "paused_in_app");
    if ("initialize".equals(method)) {
      return ok(id, new JSONObject()
          .put("protocolVersion", "2024-11-05")
          .put("serverInfo", new JSONObject()
              .put("name", "muse-phone-bridge").put("version", Caps.VERSION))
          .put("capabilities", new JSONObject()
              .put("tools", new JSONObject())));
    }
    if ("tools/list".equals(method)) {
      JSONArray tools = new JSONArray();
      tools.put(tool("screen_text", "Read current screen text tree",
          new JSONObject()));
      JSONObject tapProps = new JSONObject()
          .put("x", new JSONObject().put("type", "number")
              .put("minimum", 0).put("maximum", 1)
              .put("description", "x fraction of screen width"))
          .put("y", new JSONObject().put("type", "number")
              .put("minimum", 0).put("maximum", 1)
              .put("description", "y fraction of screen height"));
      tools.put(tool("tap", "Tap at x,y (0-1 fractions)", tapProps,
          new JSONArray().put("x").put("y")));
      JSONObject lfProps = new JSONObject()
          .put("path", new JSONObject().put("type", "string")
              .put("description",
                  "Directory under /sdcard, default /sdcard"));
      tools.put(tool("list_files",
          "List files in a directory under /sdcard", lfProps));
      tools.put(tool("notifications", "Recent notifications",
          new JSONObject()));
      return ok(id, new JSONObject().put("tools", tools));
    }
    if ("tools/call".equals(method)) {
      if (!sessionOpen) return err(-32002, "session_closed_open_in_app");
      JSONObject p = req.optJSONObject("params");
      String name = p == null ? "" : p.optString("name");
      JSONObject args = p == null ? new JSONObject()
          : p.optJSONObject("arguments");
      if (args == null) args = new JSONObject();
      String text = callTool(name, args);
      return ok(id, new JSONObject().put("content", new JSONArray()
          .put(new JSONObject().put("type", "text").put("text", text))));
    }
    return err(-32601, "method_not_found");
  }
  static JSONObject tool(String name, String desc, JSONObject props)
      throws Exception { return tool(name, desc, props, null); }
  static JSONObject tool(String name, String desc, JSONObject props,
      JSONArray required) throws Exception {
    JSONObject schema = new JSONObject().put("type", "object")
        .put("properties", props)
        .put("additionalProperties", false);
    if (required != null) schema.put("required", required);
    return new JSONObject().put("name", name).put("description", desc)
        .put("inputSchema", schema);
  }
  static String callTool(String name, JSONObject args) {
    try {
      BridgeAccessibilityService a = BridgeAccessibilityService.instance;
      if ("screen_text".equals(name)) {
        if (a == null) return "accessibility_off";
        JSONObject t = a.tree();
        String pkg = t.optString("package");
        if (blockedPkg(pkg)) return "blocked_banking_or_payment_app";
        return t.toString();
      }
      if ("tap".equals(name)) {
        if (a == null) return "accessibility_off";
        JSONObject t = a.tree();
        if (blockedPkg(t.optString("package")))
          return "blocked_banking_or_payment_app";
        if (a.passwordAt((float) args.optDouble("x"),
            (float) args.optDouble("y"))) return "blocked_password_field";
        double tx = args.optDouble("x", -1), ty = args.optDouble("y", -1);
        if (tx < 0 || tx > 1 || ty < 0 || ty > 1)
          return "tap_xy_must_be_0_to_1";
        boolean okTap = a.tap((float) tx, (float) ty);
        return okTap ? "tapped" : "tap_failed";
      }
      if ("list_files".equals(name)) {
        String path = args.optString("path", "/sdcard");
        File dir = new File(path).getCanonicalFile();
        String rootPath = new File("/sdcard").getCanonicalPath();
        if (!dir.getPath().equals(rootPath)
            && !dir.getPath().startsWith(rootPath + "/"))
          return "path_outside_sdcard";
        File[] fs = dir.listFiles();
        if (fs == null) return "cannot_list";
        StringBuilder sb = new StringBuilder();
        for (File f : fs) sb.append(f.getName())
            .append(f.isDirectory() ? "/" : "").append("\n");
        return sb.toString();
      }
      if ("notifications".equals(name)) {
        return BridgeNotificationListener.recentText();
      }
      return "unknown_tool";
    } catch (Exception e) { return "error:" + e.getClass().getSimpleName(); }
  }
}
