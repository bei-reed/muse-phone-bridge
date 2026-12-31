package com.musebridge.noroot;
import android.content.*;
import android.provider.Settings;
import org.json.*;
import java.util.*;
import java.util.regex.*;

/** Structured ADB/root shell operations (v1.9.39).
 *
 *  Before this layer the ADB edition was one raw `sh -c` channel: every
 *  Muse had to invent pm/am/settings commands itself and parse text.
 *  These ops wrap the shell surface a paired Muse actually needs --
 *  app management, settings, power, files, diagnostics, intent launch,
 *  find/wait/macro and one-shot bootstrap -- with parameter validation,
 *  structured results and honest errors (capability_missing /
 *  shell_failed with the raw stderr, never a fake success). Freeze /
 *  uninstall style ops carry the recovery command in the result.
 *
 *  Execution still goes through Shell (Shizuku uid 2000, Shizuku root
 *  uid 0, or su); the edition actually used is reported as `via`.
 *  UserService / UiAutomation / virtual display are a later stage and
 *  are NOT claimed here. */
public class AdbOps {
  public static final String[] OPS = {
      "adb_status", "adb_bootstrap",
      "app_list", "app_info", "app_force_stop", "app_clear",
      "app_enable", "app_disable", "app_uninstall_user",
      "app_permission", "appops",
      "settings_get", "settings_put", "display", "animation",
      "brightness", "volume", "svc", "dnd", "power",
      "key", "long_press", "find_text", "wait_text", "macro",
      "file_ls", "file_stat", "file_read", "file_write",
      "file_delete", "file_move", "file_mkdir", "file_hash",
      "diag", "logcat", "getprop", "ps", "intent"};
  static final Set<String> OP_SET = new HashSet<>(Arrays.asList(OPS));
  public static boolean isOp(String t) { return OP_SET.contains(t); }

  static String q(String s) { return "'" + s.replace("'", "'\\''") + "'"; }
  static IllegalStateException bad(String m) {
    return new IllegalStateException("bad_param:" + m);
  }
  static String req(JSONObject p, String k) {
    String v = p.optString(k, "").trim();
    if (v.isEmpty()) throw bad(k + " required");
    return v;
  }
  static final Pattern PKG = Pattern.compile(
      "^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z][A-Za-z0-9_]*)+$");
  static String pkg(JSONObject p) {
    String v = req(p, "package");
    if (!PKG.matcher(v).matches()) throw bad("package " + v);
    return v;
  }
  static String component(JSONObject p, String k) {
    String v = req(p, k);
    if (!v.matches("^[A-Za-z0-9_.$/]+$") || !v.contains("/"))
      throw bad(k + " must be package/class");
    return v;
  }
  static int user(JSONObject p) {
    int u = p.optInt("user", 0);
    if (u < 0 || u > 999) throw bad("user " + u);
    return u;
  }
  static long timeout(JSONObject p, long dflt) {
    return Math.max(1000, Math.min(p.optLong("timeoutMs", dflt), 300000));
  }
  static String path(JSONObject p, String k) {
    String v = req(p, k);
    if (v.indexOf('\0') >= 0 || v.length() > 1024) throw bad(k);
    return v;
  }

  static JSONObject sh(Context c, String ed, String cmd, long ms,
      String id) throws Exception {
    JSONObject r = Shell.run(c, ed, cmd, ms, null, id);
    r.put("via", "shell_" + ed);
    if (r.optInt("exit", -1) != 0)
      throw new IllegalStateException("shell_failed:exit="
          + r.optInt("exit", -1) + " " + r.optString("stderr").trim()
          + " " + r.optString("stdout").trim());
    return r;
  }
  static JSONObject shStdin(Context c, String ed, String cmd, long ms,
      String stdin, String id) throws Exception {
    JSONObject r = Shell.run(c, ed, cmd, ms, stdin, id);
    r.put("via", "shell_" + ed);
    if (r.optInt("exit", -1) != 0)
      throw new IllegalStateException("shell_failed:exit="
          + r.optInt("exit", -1) + " " + r.optString("stderr").trim());
    return r;
  }
  static JSONArray lines(String s, int cap) {
    JSONArray a = new JSONArray();
    for (String l : s.split("\n")) {
      l = l.trim();
      if (!l.isEmpty()) a.put(l);
      if (a.length() >= cap) break;
    }
    return a;
  }

  public static JSONObject handle(Context c, String ed, String type,
      JSONObject p, String id) throws Exception {
    JSONObject d = new JSONObject();
    d.put("type", type);
    if ("adb_status".equals(type)) {
      d.put("adb", Caps.adbJson(c));
      JSONArray ops = new JSONArray();
      for (String o : OPS) ops.put(o);
      d.put("ops", ops);
      return d;
    }
    if (ed == null)
      throw new IllegalStateException("capability_missing:shell "
          + "Shizuku 未就绪（" + Shell.shizukuState(c)
          + "）且 root 未授权，请在 App 的 ADB 页按引导开通");
    long ms = timeout(p, 30000);
    switch (type) {
      case "adb_bootstrap": return bootstrap(c, ed, p, id);
      // ---------------- apps ----------------
      case "app_list": {
        StringBuilder cmd = new StringBuilder("pm list packages");
        if (p.optBoolean("thirdParty")) cmd.append(" -3");
        if (p.optBoolean("system")) cmd.append(" -s");
        if (p.optBoolean("disabled")) cmd.append(" -d");
        if (p.optBoolean("enabled")) cmd.append(" -e");
        cmd.append(" --user ").append(user(p));
        String f = p.optString("filter", "").trim();
        if (!f.isEmpty()) {
          if (!f.matches("^[A-Za-z0-9_.]+$")) throw bad("filter");
          cmd.append(" ").append(q(f));
        }
        JSONObject r = sh(c, ed, cmd.toString(), ms, id);
        JSONArray pkgs = new JSONArray();
        int cap = Math.max(1, Math.min(p.optInt("limit", 2000), 5000));
        for (String l : r.optString("stdout").split("\n")) {
          l = l.trim();
          if (l.startsWith("package:")) pkgs.put(l.substring(8));
          if (pkgs.length() >= cap) break;
        }
        d.put("packages", pkgs); d.put("count", pkgs.length());
        d.put("via", r.optString("via"));
        break;
      }
      case "app_info": {
        String pk = pkg(p);
        JSONObject r = sh(c, ed,
            "echo __PATH__; pm path --user " + user(p) + " " + q(pk)
            + "; echo __DUMP__; dumpsys package " + q(pk)
            + " | grep -E 'versionCode|versionName|firstInstallTime"
            + "|lastUpdateTime|codePath|dataDir|userId=|installerPackageName"
            + "|enabled=|suspended=|hidden=' | head -n 40", ms, id);
        String out = r.optString("stdout");
        JSONArray paths = new JSONArray();
        JSONObject info = new JSONObject();
        boolean inDump = false;
        for (String l : out.split("\n")) {
          l = l.trim();
          if (l.equals("__PATH__")) continue;
          if (l.equals("__DUMP__")) { inDump = true; continue; }
          if (!inDump && l.startsWith("package:"))
            paths.put(l.substring(8));
          if (inDump && l.contains("=")) {
            String[] kv = l.split("=", 2);
            info.put(kv[0].trim(), kv[1].trim());
          }
        }
        if (paths.length() == 0 && info.length() == 0)
          throw new IllegalStateException(
              "shell_failed:package_not_found " + pk);
        d.put("package", pk); d.put("paths", paths); d.put("info", info);
        d.put("via", r.optString("via"));
        break;
      }
      case "app_force_stop": {
        String pk = pkg(p);
        JSONObject r = sh(c, ed, "am force-stop --user " + user(p)
            + " " + q(pk), ms, id);
        d.put("package", pk); d.put("stopped", true);
        d.put("via", r.optString("via"));
        break;
      }
      case "app_clear": {
        String pk = pkg(p);
        JSONObject r = sh(c, ed, "pm clear --user " + user(p)
            + " " + q(pk), ms, id);
        if (!r.optString("stdout").contains("Success"))
          throw new IllegalStateException("shell_failed:pm_clear "
              + r.optString("stdout").trim());
        d.put("package", pk); d.put("cleared", true);
        d.put("via", r.optString("via"));
        break;
      }
      case "app_disable": case "app_enable": {
        boolean dis = "app_disable".equals(type);
        String mode = p.optString("mode", "freeze");
        String target = p.has("component")
            ? component(p, "component") : pkg(p);
        int u = user(p);
        String cmd, recovery;
        if (dis) {
          if ("freeze".equals(mode) || "disable-user".equals(mode)) {
            cmd = "pm disable-user --user " + u + " " + q(target);
            recovery = "pm enable --user " + u + " " + target;
          } else if ("disable".equals(mode)) {
            cmd = "pm disable --user " + u + " " + q(target);
            recovery = "pm enable --user " + u + " " + target;
          } else if ("suspend".equals(mode)) {
            cmd = "pm suspend --user " + u + " " + q(target);
            recovery = "pm unsuspend --user " + u + " " + target;
          } else if ("hide".equals(mode)) {
            cmd = "pm hide --user " + u + " " + q(target);
            recovery = "pm unhide --user " + u + " " + target;
          } else throw bad("mode " + mode);
        } else {
          if ("suspend".equals(mode)) {
            cmd = "pm unsuspend --user " + u + " " + q(target);
            recovery = "pm suspend --user " + u + " " + target;
          } else if ("hide".equals(mode)) {
            cmd = "pm unhide --user " + u + " " + q(target);
            recovery = "pm hide --user " + u + " " + target;
          } else {
            cmd = "pm enable --user " + u + " " + q(target);
            recovery = "pm disable-user --user " + u + " " + target;
          }
        }
        JSONObject r = sh(c, ed, cmd, ms, id);
        d.put("target", target); d.put("mode", mode);
        d.put(dis ? "disabled" : "enabled", true);
        d.put("output", r.optString("stdout").trim());
        d.put("recovery", recovery);
        d.put("note", "freeze=disable-user：应用保留数据但不能运行，"
            + "用 recovery 命令恢复；系统关键组件冻结可能影响开机，"
            + "恢复路径已给出");
        d.put("via", r.optString("via"));
        break;
      }
      case "app_uninstall_user": {
        String pk = pkg(p); int u = user(p);
        JSONObject r = sh(c, ed, "pm uninstall --user " + u
            + " " + q(pk), ms, id);
        if (!r.optString("stdout").contains("Success"))
          throw new IllegalStateException("shell_failed:pm_uninstall "
              + r.optString("stdout").trim());
        d.put("package", pk); d.put("uninstalled", true);
        d.put("recovery", "cmd package install-existing --user " + u
            + " " + pk);
        d.put("note", "仅为当前用户卸载；预装应用可用 recovery 装回，"
            + "第三方应用需重新安装 APK");
        d.put("via", r.optString("via"));
        break;
      }
      case "app_permission": {
        String pk = pkg(p);
        String act = p.optString("action", "list");
        if ("list".equals(act)) {
          JSONObject r = sh(c, ed, "dumpsys package " + q(pk)
              + " | sed -n '/requested permissions:/,/^$/p;"
              + "/grantedPermissions:/,/^$/p' | head -n 120", ms, id);
          d.put("package", pk);
          d.put("lines", lines(r.optString("stdout"), 120));
          d.put("via", r.optString("via"));
        } else if ("grant".equals(act) || "revoke".equals(act)) {
          String perm = req(p, "permission");
          if (!perm.matches("^[A-Za-z0-9_.]+$")) throw bad("permission");
          JSONObject r = sh(c, ed, "pm " + act + " --user " + user(p)
              + " " + q(pk) + " " + q(perm), ms, id);
          d.put("package", pk); d.put("permission", perm);
          d.put("action", act); d.put("done", true);
          d.put("via", r.optString("via"));
        } else throw bad("action " + act);
        break;
      }
      case "appops": {
        String pk = pkg(p);
        String act = p.optString("action", "get");
        String op = p.optString("op", "").trim();
        if (!op.isEmpty() && !op.matches("^[A-Za-z0-9_]+$"))
          throw bad("op");
        String cmd;
        if ("get".equals(act))
          cmd = "cmd appops get --user " + user(p) + " " + q(pk)
              + (op.isEmpty() ? "" : " " + q(op));
        else if ("set".equals(act)) {
          if (op.isEmpty()) throw bad("op required for set");
          String mode = req(p, "mode");
          if (!Arrays.asList("allow", "ignore", "deny", "default",
              "foreground").contains(mode)) throw bad("mode " + mode);
          cmd = "cmd appops set --user " + user(p) + " " + q(pk)
              + " " + q(op) + " " + mode;
        } else if ("reset".equals(act))
          cmd = "cmd appops reset --user " + user(p) + " " + q(pk);
        else throw bad("action " + act);
        JSONObject r = sh(c, ed, cmd, ms, id);
        d.put("package", pk); d.put("action", act);
        d.put("lines", lines(r.optString("stdout"), 200));
        d.put("via", r.optString("via"));
        break;
      }
      // ---------------- settings / display / switches ----------------
      case "settings_get": case "settings_put": {
        String ns = req(p, "namespace");
        if (!Arrays.asList("global", "secure", "system").contains(ns))
          throw bad("namespace " + ns);
        String key = req(p, "key");
        if (!key.matches("^[A-Za-z0-9_]+$")) throw bad("key");
        String userArg = p.has("user") ? " --user " + user(p) : "";
        if ("settings_get".equals(type)) {
          JSONObject r = sh(c, ed, "settings get" + userArg + " "
              + ns + " " + q(key), ms, id);
          String v = r.optString("stdout").trim();
          d.put("namespace", ns); d.put("key", key);
          d.put("value", "null".equals(v) ? JSONObject.NULL : v);
          d.put("via", r.optString("via"));
        } else {
          String val = p.optString("value", "");
          if (val.length() > 4096) throw bad("value too long");
          JSONObject r = sh(c, ed, "settings put" + userArg + " "
              + ns + " " + q(key) + " " + q(val)
              + " && settings get" + userArg + " " + ns + " " + q(key),
              ms, id);
          d.put("namespace", ns); d.put("key", key);
          d.put("value", r.optString("stdout").trim());
          d.put("via", r.optString("via"));
        }
        break;
      }
      case "display": {
        String act = p.optString("action", "get");
        String cmd;
        if ("get".equals(act)) cmd = "wm size; wm density";
        else if ("set_size".equals(act)) {
          int w = p.optInt("width", 0), h = p.optInt("height", 0);
          if (w < 200 || w > 10000 || h < 200 || h > 10000)
            throw bad("width/height");
          cmd = "wm size " + w + "x" + h + "; wm size";
        } else if ("set_density".equals(act)) {
          int dpi = p.optInt("density", 0);
          if (dpi < 72 || dpi > 1000) throw bad("density");
          cmd = "wm density " + dpi + "; wm density";
        } else if ("reset".equals(act))
          cmd = "wm size reset; wm density reset; wm size; wm density";
        else throw bad("action " + act);
        JSONObject r = sh(c, ed, cmd, ms, id);
        d.put("action", act);
        d.put("lines", lines(r.optString("stdout"), 10));
        d.put("recovery", "wm size reset; wm density reset");
        d.put("via", r.optString("via"));
        break;
      }
      case "animation": {
        String act = p.optString("action", "get");
        String keys = "window_animation_scale transition_animation_scale"
            + " animator_duration_scale";
        String cmd;
        if ("get".equals(act))
          cmd = "for k in " + keys + "; do echo $k=$(settings get global $k); done";
        else if ("set".equals(act)) {
          double s = p.optDouble("scale", -1);
          if (s < 0 || s > 10) throw bad("scale");
          cmd = "for k in " + keys + "; do settings put global $k "
              + s + "; echo $k=$(settings get global $k); done";
        } else throw bad("action " + act);
        JSONObject r = sh(c, ed, cmd, ms, id);
        d.put("action", act);
        d.put("lines", lines(r.optString("stdout"), 10));
        d.put("recovery", "animation set scale=1");
        d.put("via", r.optString("via"));
        break;
      }
      case "brightness": {
        String act = p.optString("action", "get");
        String cmd;
        if ("get".equals(act))
          cmd = "echo value=$(settings get system screen_brightness);"
              + " echo mode=$(settings get system screen_brightness_mode)";
        else if ("set".equals(act)) {
          int v = p.optInt("value", -1);
          if (v < 0 || v > 255) throw bad("value 0-255");
          cmd = "settings put system screen_brightness_mode 0;"
              + " settings put system screen_brightness " + v
              + "; echo value=$(settings get system screen_brightness)";
        } else if ("auto".equals(act))
          cmd = "settings put system screen_brightness_mode 1;"
              + " echo mode=$(settings get system screen_brightness_mode)";
        else throw bad("action " + act);
        JSONObject r = sh(c, ed, cmd, ms, id);
        d.put("action", act);
        d.put("lines", lines(r.optString("stdout"), 10));
        d.put("via", r.optString("via"));
        break;
      }
      case "volume": {
        String act = p.optString("action", "get");
        int stream = p.optInt("stream", 3);
        if (stream < 0 || stream > 10) throw bad("stream");
        String cmd;
        if ("get".equals(act))
          cmd = "cmd media_session volume --stream " + stream
              + " --get 2>&1; dumpsys audio | grep -A2 'STREAM_MUSIC'"
              + " | head -n 12";
        else if ("set".equals(act)) {
          int v = p.optInt("value", -1);
          if (v < 0 || v > 200) throw bad("value");
          cmd = "cmd media_session volume --stream " + stream
              + " --set " + v;
        } else if ("adjust".equals(act)) {
          String dir = req(p, "direction");
          if (!Arrays.asList("raise", "lower", "same").contains(dir))
            throw bad("direction");
          cmd = "cmd media_session volume --stream " + stream
              + " --adj " + dir;
        } else throw bad("action " + act);
        JSONObject r = sh(c, ed, cmd, ms, id);
        d.put("action", act); d.put("stream", stream);
        d.put("lines", lines(r.optString("stdout"), 30));
        d.put("via", r.optString("via"));
        break;
      }
      case "svc": {
        String target = req(p, "target");
        String state = req(p, "state");
        if (!Arrays.asList("on", "off").contains(state))
          throw bad("state");
        boolean on = "on".equals(state);
        String cmd;
        switch (target) {
          case "wifi": cmd = "svc wifi " + (on ? "enable" : "disable"); break;
          case "bluetooth":
            cmd = "svc bluetooth " + (on ? "enable" : "disable"); break;
          case "data": cmd = "svc data " + (on ? "enable" : "disable"); break;
          case "nfc": cmd = "svc nfc " + (on ? "enable" : "disable"); break;
          case "airplane":
            cmd = "settings put global airplane_mode_on " + (on ? 1 : 0)
                + "; am broadcast -a android.intent.action.AIRPLANE_MODE"
                + " --ez state " + on + " >/dev/null; echo ok";
            break;
          case "location":
            cmd = "cmd location set-location-enabled " + on
                + " 2>/dev/null || settings put secure location_mode "
                + (on ? 3 : 0) + "; echo ok";
            break;
          default: throw bad("target " + target);
        }
        JSONObject r = sh(c, ed, cmd, ms, id);
        d.put("target", target); d.put("state", state); d.put("done", true);
        d.put("output", r.optString("stdout").trim());
        d.put("via", r.optString("via"));
        break;
      }
      case "dnd": {
        String act = p.optString("action", "get");
        String cmd;
        if ("get".equals(act))
          cmd = "echo zen_mode=$(settings get global zen_mode);"
              + " cmd notification get_dnd 2>&1 | head -n 5";
        else if ("set".equals(act)) {
          String mode = req(p, "mode");
          if (!Arrays.asList("off", "priority", "none", "alarms")
              .contains(mode)) throw bad("mode " + mode);
          cmd = "cmd notification set_dnd " + mode
              + "; echo zen_mode=$(settings get global zen_mode)";
        } else throw bad("action " + act);
        JSONObject r = sh(c, ed, cmd, ms, id);
        d.put("action", act);
        d.put("lines", lines(r.optString("stdout"), 10));
        d.put("via", r.optString("via"));
        break;
      }
      case "power": {
        String act = req(p, "action");
        String cmd;
        if ("whitelist_add".equals(act) || "whitelist_remove".equals(act)) {
          String pk = pkg(p);
          cmd = "dumpsys deviceidle whitelist "
              + ("whitelist_add".equals(act) ? "+" : "-") + q(pk);
          d.put("package", pk);
        } else if ("whitelist_list".equals(act))
          cmd = "dumpsys deviceidle whitelist";
        else if ("wake".equals(act)) cmd = "input keyevent 224; echo ok";
        else if ("lock".equals(act)) cmd = "input keyevent 223; echo ok";
        else if ("stay_on_get".equals(act))
          cmd = "settings get global stay_on_while_plugged_in";
        else if ("stay_on_set".equals(act)) {
          int v = p.optInt("value", -1);
          if (v < 0 || v > 7) throw bad("value 0-7");
          cmd = "settings put global stay_on_while_plugged_in " + v
              + "; settings get global stay_on_while_plugged_in";
        } else throw bad("action " + act);
        JSONObject r = sh(c, ed, cmd, ms, id);
        d.put("action", act);
        d.put("lines", lines(r.optString("stdout"), 200));
        d.put("via", r.optString("via"));
        break;
      }
      // ---------------- input ----------------
      case "key": {
        String cmd;
        if (p.has("codes")) {
          JSONArray cs = p.getJSONArray("codes");
          if (cs.length() == 0 || cs.length() > 6) throw bad("codes");
          StringBuilder sb = new StringBuilder("input keycombination");
          for (int i = 0; i < cs.length(); i++) {
            int code = cs.getInt(i);
            if (code < 0 || code > 1000) throw bad("code");
            sb.append(" ").append(code);
          }
          cmd = sb.toString();
        } else {
          int code = p.has("code") ? p.getInt("code")
              : keyCode(req(p, "name"));
          if (code < 0 || code > 1000) throw bad("code");
          cmd = "input keyevent"
              + (p.optBoolean("longPress") ? " --longpress" : "")
              + " " + code;
          d.put("code", code);
        }
        JSONObject r = sh(c, ed, cmd, ms, id);
        d.put("done", true); d.put("via", r.optString("via"));
        break;
      }
      case "long_press": {
        double x = p.getDouble("x"), y = p.getDouble("y");
        long hold = Math.max(100, Math.min(p.optLong("ms", 800), 10000));
        JSONObject r = sh(c, ed, "input swipe " + x + " " + y + " "
            + x + " " + y + " " + hold, ms, id);
        d.put("done", true); d.put("ms", hold);
        d.put("via", r.optString("via"));
        break;
      }
      case "find_text": case "wait_text": {
        String text = req(p, "text");
        long waitMs = "wait_text".equals(type)
            ? Math.max(0, Math.min(p.optLong("timeoutMs", 10000), 120000))
            : 0;
        long deadline = System.currentTimeMillis() + waitMs;
        JSONArray found = new JSONArray();
        String via = "";
        do {
          JSONObject r = uiNodes(c, ed, ms, id);
          via = r.optString("via");
          found = matchNodes(r.getJSONArray("nodes"), text,
              p.optBoolean("exact"));
          if (found.length() > 0) break;
          if (System.currentTimeMillis() >= deadline) break;
          Thread.sleep(500);
        } while (true);
        d.put("text", text); d.put("found", found.length() > 0);
        d.put("matches", found); d.put("via", via);
        if ("wait_text".equals(type) && found.length() == 0)
          throw new IllegalStateException(
              "wait_timeout:text_not_found " + text);
        break;
      }
      case "macro": {
        JSONArray steps = p.getJSONArray("steps");
        if (steps.length() == 0 || steps.length() > 100)
          throw bad("steps 1-100");
        boolean stop = p.optBoolean("stopOnError", true);
        JSONArray results = new JSONArray();
        for (int i = 0; i < steps.length(); i++) {
          JSONObject s = steps.getJSONObject(i);
          JSONObject one = new JSONObject();
          one.put("index", i); one.put("action", s.optString("action"));
          try {
            one.put("result", macroStep(c, ed, s, ms, id));
            one.put("ok", true);
          } catch (Exception e) {
            one.put("ok", false);
            one.put("error", String.valueOf(e.getMessage()));
            results.put(one);
            if (stop) {
              d.put("steps", results); d.put("done", false);
              d.put("failedIndex", i);
              return d;
            }
            continue;
          }
          results.put(one);
        }
        d.put("steps", results); d.put("done", true);
        break;
      }
      // ---------------- files ----------------
      case "file_ls": {
        String dir = path(p, "path");
        JSONObject r = sh(c, ed,
            "cd " + q(dir) + " 2>/dev/null || exit 3; "
            + "for f in * .[!.]*; do [ -e \"$f\" ] || continue; "
            + "stat -c '%F|%s|%Y|%n' \"$f\" 2>/dev/null "
            + "|| ls -ld \"$f\"; done", ms, id);
        JSONArray entries = new JSONArray();
        int cap = Math.max(1, Math.min(p.optInt("limit", 1000), 5000));
        for (String l : r.optString("stdout").split("\n")) {
          if (l.trim().isEmpty()) continue;
          String[] f = l.split("\\|", 4);
          JSONObject e = new JSONObject();
          if (f.length == 4) {
            e.put("type", f[0]); e.put("bytes", Long.parseLong(f[1]));
            e.put("mtime", Long.parseLong(f[2])); e.put("name", f[3]);
          } else e.put("raw", l.trim());
          entries.put(e);
          if (entries.length() >= cap) break;
        }
        d.put("path", dir); d.put("entries", entries);
        d.put("count", entries.length());
        d.put("via", r.optString("via"));
        break;
      }
      case "file_stat": {
        String fp = path(p, "path");
        JSONObject r = sh(c, ed, "stat -c '%s|%Y|%F|%a' " + q(fp)
            + " 2>/dev/null || wc -c < " + q(fp), ms, id);
        String out = r.optString("stdout").trim();
        String[] f = out.split("\\|", 4);
        d.put("path", fp);
        d.put("bytes", Long.parseLong(f[0].trim()));
        if (f.length == 4) {
          d.put("mtime", Long.parseLong(f[1].trim()));
          d.put("type", f[2].trim()); d.put("mode", f[3].trim());
        }
        d.put("via", r.optString("via"));
        break;
      }
      case "file_read": {
        String fp = path(p, "path");
        long off = Math.max(0, p.optLong("offset", 0));
        long len = Math.max(1, Math.min(p.optLong("length", 250000),
            300000));
        JSONObject r = sh(c, ed, "tail -c +" + (off + 1) + " " + q(fp)
            + " | head -c " + len + " | base64 -w 0", ms, id);
        String b64 = r.optString("stdout").trim();
        byte[] raw = android.util.Base64.decode(b64,
            android.util.Base64.DEFAULT);
        d.put("path", fp); d.put("data", b64); d.put("offset", off);
        d.put("bytes", raw.length);
        d.put("sha256", Crypto.hex(Crypto.sha256(raw)));
        d.put("via", r.optString("via"));
        break;
      }
      case "file_write": {
        String fp = path(p, "path");
        String data = p.optString("data", "");
        boolean append = p.optBoolean("append");
        JSONObject r = shStdin(c, ed, "base64 -d "
            + (append ? ">> " : "> ") + q(fp)
            + " && wc -c < " + q(fp), ms, data, id);
        byte[] raw = android.util.Base64.decode(data,
            android.util.Base64.DEFAULT);
        String sha = Crypto.hex(Crypto.sha256(raw));
        if (p.has("sha256") && !sha.equals(p.optString("sha256")))
          throw new IllegalStateException(
              "shell_failed:chunk_sha256_mismatch");
        d.put("path", fp); d.put("written", true);
        d.put("chunkBytes", raw.length); d.put("sha256", sha);
        d.put("totalBytes",
            Long.parseLong(r.optString("stdout").trim()));
        d.put("via", r.optString("via"));
        break;
      }
      case "file_delete": {
        String fp = path(p, "path");
        if ("/".equals(fp) || fp.length() < 2) throw bad("path");
        String cmd = p.optBoolean("recursive")
            ? "rm -rf " + q(fp) : "rm " + q(fp);
        JSONObject r = sh(c, ed, cmd + " && echo ok", ms, id);
        d.put("path", fp); d.put("deleted", true);
        d.put("via", r.optString("via"));
        break;
      }
      case "file_move": {
        String from = path(p, "from"), to = path(p, "to");
        JSONObject r = sh(c, ed, "mv " + q(from) + " " + q(to)
            + " && echo ok", ms, id);
        d.put("from", from); d.put("to", to); d.put("moved", true);
        d.put("via", r.optString("via"));
        break;
      }
      case "file_mkdir": {
        String fp = path(p, "path");
        JSONObject r = sh(c, ed, "mkdir -p " + q(fp) + " && echo ok",
            ms, id);
        d.put("path", fp); d.put("created", true);
        d.put("via", r.optString("via"));
        break;
      }
      case "file_hash": {
        String fp = path(p, "path");
        String algo = p.optString("algo", "sha256");
        String tool = "md5".equals(algo) ? "md5sum"
            : "sha1".equals(algo) ? "sha1sum" : "sha256sum";
        JSONObject r = sh(c, ed, tool + " " + q(fp), ms, id);
        d.put("path", fp); d.put("algo", algo);
        d.put("hash", r.optString("stdout").trim().split("\\s+")[0]);
        d.put("via", r.optString("via"));
        break;
      }
      // ---------------- diagnostics ----------------
      case "diag": {
        String kind = req(p, "kind");
        String cmd;
        switch (kind) {
          case "battery": cmd = "dumpsys battery"; break;
          case "activity_top":
            cmd = "dumpsys activity top | head -n 80"; break;
          case "window":
            cmd = "dumpsys window windows | grep -E 'mCurrentFocus"
                + "|mFocusedApp|Window #' | head -n 40"; break;
          case "package":
            cmd = "dumpsys package " + q(pkg(p)) + " | head -n 120";
            break;
          case "meminfo": cmd = "dumpsys meminfo | head -n 60"; break;
          case "cpuinfo": cmd = "dumpsys cpuinfo | head -n 40"; break;
          default: throw bad("kind " + kind);
        }
        JSONObject r = sh(c, ed, cmd, ms, id);
        d.put("kind", kind);
        d.put("lines", lines(r.optString("stdout"), 200));
        if ("battery".equals(kind)) {
          JSONObject b = new JSONObject();
          for (String l : r.optString("stdout").split("\n")) {
            String[] kv = l.trim().split(":", 2);
            if (kv.length == 2) b.put(kv[0].trim(), kv[1].trim());
          }
          d.put("battery", b);
        }
        d.put("truncated", r.optBoolean("stdoutTruncated"));
        d.put("via", r.optString("via"));
        break;
      }
      case "logcat": {
        int n = Math.max(1, Math.min(p.optInt("lines", 200), 2000));
        StringBuilder cmd = new StringBuilder("logcat -d -t " + n);
        String tag = p.optString("tag", "").trim();
        String pri = p.optString("priority", "").trim();
        if (!tag.isEmpty()) {
          if (!tag.matches("^[A-Za-z0-9_.-]+$")) throw bad("tag");
          cmd.append(" ").append(q(tag + ":"
              + (pri.isEmpty() ? "V" : pri))).append(" '*:S'");
        }
        JSONObject r = sh(c, ed, cmd.toString(), ms, id);
        String filter = p.optString("filter", "");
        JSONArray ls = new JSONArray();
        for (String l : r.optString("stdout").split("\n")) {
          if (!filter.isEmpty() && !l.contains(filter)) continue;
          ls.put(l);
          if (ls.length() >= n) break;
        }
        d.put("lines", ls); d.put("count", ls.length());
        d.put("truncated", r.optBoolean("stdoutTruncated"));
        d.put("via", r.optString("via"));
        break;
      }
      case "getprop": {
        String key = p.optString("key", "").trim();
        String cmd;
        if (key.isEmpty()) cmd = "getprop | head -n 200";
        else {
          if (!key.matches("^[A-Za-z0-9_.-]+$")) throw bad("key");
          cmd = "getprop " + q(key);
        }
        JSONObject r = sh(c, ed, cmd, ms, id);
        if (key.isEmpty()) d.put("lines", lines(r.optString("stdout"), 200));
        else { d.put("key", key); d.put("value", r.optString("stdout").trim()); }
        d.put("via", r.optString("via"));
        break;
      }
      case "ps": {
        int n = Math.max(1, Math.min(p.optInt("limit", 100), 1000));
        String filter = p.optString("filter", "").trim();
        String cmd = "ps -A" + (filter.isEmpty() ? ""
            : " | grep -i " + q(filter)) + " | head -n " + (n + 1);
        JSONObject r = sh(c, ed, cmd, ms, id);
        d.put("lines", lines(r.optString("stdout"), n + 1));
        d.put("via", r.optString("via"));
        break;
      }
      case "intent": {
        StringBuilder cmd = new StringBuilder("am start");
        if (p.has("user")) cmd.append(" --user ").append(user(p));
        if (p.has("component"))
          cmd.append(" -n ").append(q(component(p, "component")));
        if (p.has("package")) cmd.append(" -p ").append(q(pkg(p)));
        if (p.has("action")) {
          String a = req(p, "action");
          if (!a.matches("^[A-Za-z0-9_.-]+$")) throw bad("action");
          cmd.append(" -a ").append(q(a));
        }
        if (p.has("data")) cmd.append(" -d ").append(q(req(p, "data")));
        if (p.has("type")) {
          String t = req(p, "type");
          if (!t.matches("^[A-Za-z0-9_+./*-]+$")) throw bad("type");
          cmd.append(" -t ").append(q(t));
        }
        if (p.has("flags")) {
          JSONArray fl = p.getJSONArray("flags");
          for (int i = 0; i < fl.length(); i++) {
            String f = fl.getString(i);
            if (!f.matches("^0x[0-9A-Fa-f]+$|^[0-9]+$")) throw bad("flags");
            cmd.append(" -f ").append(f);
          }
        }
        JSONObject ex = p.optJSONObject("extras");
        if (ex != null) {
          Iterator<String> it = ex.keys();
          while (it.hasNext()) {
            String k = it.next();
            if (!k.matches("^[A-Za-z0-9_.-]+$")) throw bad("extra key");
            Object v = ex.get(k);
            if (v instanceof Boolean)
              cmd.append(" --ez ").append(q(k)).append(" ").append(v);
            else if (v instanceof Number)
              cmd.append(" --ei ").append(q(k)).append(" ")
                  .append(((Number) v).longValue());
            else
              cmd.append(" --es ").append(q(k)).append(" ")
                  .append(q(String.valueOf(v)));
          }
        }
        if (!p.has("component") && !p.has("action") && !p.has("data"))
          throw bad("component/action/data required");
        JSONObject r = sh(c, ed, cmd.toString(), ms, id);
        String out = r.optString("stdout") + r.optString("stderr");
        if (out.contains("Error") || out.contains("Exception"))
          throw new IllegalStateException("shell_failed:am_start "
              + out.trim());
        d.put("started", true);
        d.put("output", out.trim());
        d.put("via", r.optString("via"));
        break;
      }
      default:
        throw new IllegalStateException("unsupported_type:" + type);
    }
    return d;
  }

  static int keyCode(String name) {
    switch (name.toLowerCase(Locale.US)) {
      case "back": return 4; case "home": return 3;
      case "recents": case "app_switch": return 187;
      case "menu": return 82; case "power": return 26;
      case "wake": case "wakeup": return 224;
      case "sleep": case "lock": return 223;
      case "volume_up": return 24; case "volume_down": return 25;
      case "volume_mute": return 164;
      case "enter": return 66; case "del": case "backspace": return 67;
      case "tab": return 61; case "space": return 62;
      case "escape": case "esc": return 111;
      case "camera": return 27; case "search": return 84;
      case "media_play_pause": return 85;
      case "media_next": return 87; case "media_previous": return 88;
      case "dpad_up": return 19; case "dpad_down": return 20;
      case "dpad_left": return 21; case "dpad_right": return 22;
      case "dpad_center": return 23;
      default: throw bad("key name " + name);
    }
  }

  /** UI nodes from accessibility when on, else uiautomator dump XML. */
  static JSONObject uiNodes(Context c, String ed, long ms, String id)
      throws Exception {
    JSONObject out = new JSONObject();
    BridgeAccessibilityService a = BridgeAccessibilityService.instance;
    if (a != null) {
      JSONObject tree = a.tree();
      out.put("nodes", tree.optJSONArray("nodes"));
      out.put("via", "accessibility");
      return out;
    }
    JSONObject r = sh(c, ed, "uiautomator dump /data/local/tmp/mb-ui.xml"
        + " >/dev/null 2>&1; cat /data/local/tmp/mb-ui.xml", ms, id);
    JSONArray nodes = new JSONArray();
    Matcher m = Pattern.compile("<node ([^>]+)/?>")
        .matcher(r.optString("stdout"));
    while (m.find() && nodes.length() < 1000) {
      String attrs = m.group(1);
      JSONObject n = new JSONObject();
      n.put("text", attr(attrs, "text"));
      n.put("desc", attr(attrs, "content-desc"));
      n.put("id", attr(attrs, "resource-id"));
      n.put("class", attr(attrs, "class"));
      n.put("clickable", "true".equals(attr(attrs, "clickable")));
      String b = attr(attrs, "bounds");
      Matcher bm = Pattern.compile("\\[(\\d+),(\\d+)\\]\\[(\\d+),(\\d+)\\]")
          .matcher(b);
      if (bm.find())
        n.put("bounds", new JSONArray()
            .put(Integer.parseInt(bm.group(1)))
            .put(Integer.parseInt(bm.group(2)))
            .put(Integer.parseInt(bm.group(3)))
            .put(Integer.parseInt(bm.group(4))));
      if (!n.optString("text").isEmpty() || !n.optString("desc").isEmpty()
          || !n.optString("id").isEmpty()) nodes.put(n);
    }
    out.put("nodes", nodes);
    out.put("via", r.optString("via"));
    return out;
  }
  static String attr(String attrs, String name) {
    Matcher m = Pattern.compile(Pattern.quote(name) + "=\"([^\"]*)\"")
        .matcher(attrs);
    return m.find() ? m.group(1)
        .replace("&quot;", "\"").replace("&amp;", "&")
        .replace("&lt;", "<").replace("&gt;", ">") : "";
  }
  static JSONArray matchNodes(JSONArray nodes, String text, boolean exact)
      throws Exception {
    JSONArray found = new JSONArray();
    if (nodes == null) return found;
    for (int i = 0; i < nodes.length(); i++) {
      JSONObject n = nodes.getJSONObject(i);
      String t = n.optString("text"), ds = n.optString("desc"),
          rid = n.optString("id");
      boolean hit = exact
          ? (t.equals(text) || ds.equals(text) || rid.equals(text))
          : (t.contains(text) || ds.contains(text) || rid.contains(text));
      if (hit) found.put(n);
    }
    return found;
  }

  static JSONObject macroStep(Context c, String ed, JSONObject s, long ms,
      String id) throws Exception {
    String act = s.optString("action");
    JSONObject d = new JSONObject();
    switch (act) {
      case "tap": {
        if (s.has("text")) {
          JSONObject f = handle(c, ed, "find_text",
              new JSONObject().put("text", s.getString("text")), id);
          JSONArray m = f.getJSONArray("matches");
          if (m.length() == 0)
            throw new IllegalStateException("text_not_found:"
                + s.getString("text"));
          JSONArray b = m.getJSONObject(0).getJSONArray("bounds");
          double x = (b.getInt(0) + b.getInt(2)) / 2.0;
          double y = (b.getInt(1) + b.getInt(3)) / 2.0;
          sh(c, ed, "input tap " + x + " " + y, ms, id);
          d.put("tappedText", s.getString("text"));
        } else {
          sh(c, ed, "input tap " + s.getDouble("x") + " "
              + s.getDouble("y"), ms, id);
          d.put("tapped", true);
        }
        break;
      }
      case "swipe":
        sh(c, ed, "input swipe " + s.getDouble("x1") + " "
            + s.getDouble("y1") + " " + s.getDouble("x2") + " "
            + s.getDouble("y2") + " " + s.optLong("ms", 300), ms, id);
        d.put("swiped", true);
        break;
      case "long_press":
        return handle(c, ed, "long_press", s, id);
      case "key":
        return handle(c, ed, "key", s, id);
      case "input": {
        String text = s.getString("text");
        BridgeAccessibilityService a = BridgeAccessibilityService.instance;
        if (a != null && a.inputText(text)) d.put("via", "accessibility");
        else {
          sh(c, ed, "input text " + q(text.replace(" ", "%s")), ms, id);
          d.put("via", "shell_" + ed);
        }
        d.put("input", true);
        break;
      }
      case "wait":
        Thread.sleep(Math.max(0, Math.min(s.optLong("ms", 500), 30000)));
        d.put("waited", true);
        break;
      case "wait_text":
        return handle(c, ed, "wait_text", s, id);
      case "open_app": {
        String pk = pkg(s);
        JSONObject r = sh(c, ed, "monkey -p " + q(pk)
            + " -c android.intent.category.LAUNCHER 1", ms, id);
        d.put("opened", pk); d.put("via", r.optString("via"));
        break;
      }
      case "global": {
        String g = s.getString("globalAction");
        String cmd = "back".equals(g) ? "input keyevent 4"
            : "home".equals(g) ? "input keyevent 3"
            : "recents".equals(g) ? "input keyevent 187"
            : "notifications".equals(g)
                ? "cmd statusbar expand-notifications"
            : "quick-settings".equals(g) ? "cmd statusbar expand-settings"
            : "lock".equals(g) ? "input keyevent 223" : null;
        if (cmd == null) throw bad("globalAction " + g);
        sh(c, ed, cmd, ms, id);
        d.put("done", true);
        break;
      }
      default: throw bad("macro action " + act);
    }
    return d;
  }

  /** One-shot bootstrap: grant ourselves what ADB can grant and switch
   *  on the services the bridge needs, preserving existing entries.
   *  Idempotent; every step reports ok/error; undo paths included. */
  public static JSONObject bootstrap(Context c, String ed, JSONObject p,
      String id) throws Exception {
    String self = c.getPackageName();
    String a11yComp = self + "/.BridgeAccessibilityService";
    String notifComp = self + "/.BridgeNotificationListener";
    JSONObject before = Caps.adbJson(c);
    JSONArray steps = new JSONArray();
    // Preserve other apps' accessibility / notification entries.
    String curA11y = Settings.Secure.getString(c.getContentResolver(),
        "enabled_accessibility_services");
    String newA11y = mergeComponent(curA11y, a11yComp);
    String curNotif = Settings.Secure.getString(c.getContentResolver(),
        "enabled_notification_listeners");
    String newNotif = mergeComponent(curNotif, notifComp);
    String[][] plan = {
        {"grant_write_secure_settings",
            "pm grant " + q(self)
                + " android.permission.WRITE_SECURE_SETTINGS"},
        {"grant_dump",
            "pm grant " + q(self) + " android.permission.DUMP"},
        {"grant_usage_stats",
            "pm grant " + q(self)
                + " android.permission.PACKAGE_USAGE_STATS"},
        {"grant_post_notifications",
            "pm grant " + q(self)
                + " android.permission.POST_NOTIFICATIONS"},
        {"appop_overlay",
            "cmd appops set " + q(self) + " SYSTEM_ALERT_WINDOW allow"},
        {"appop_usage_stats",
            "cmd appops set " + q(self) + " GET_USAGE_STATS allow"},
        {"appop_run_in_background",
            "cmd appops set " + q(self) + " RUN_IN_BACKGROUND allow"},
        {"enable_accessibility",
            "settings put secure enabled_accessibility_services "
                + q(newA11y)
                + "; settings put secure accessibility_enabled 1"},
        {"enable_notification_listener",
            "cmd notification allow_listener " + q(notifComp)
                + " 2>/dev/null; settings put secure"
                + " enabled_notification_listeners " + q(newNotif)},
        {"battery_whitelist_self",
            "dumpsys deviceidle whitelist +" + q(self)},
        {"battery_whitelist_shizuku",
            "dumpsys deviceidle whitelist +" + q(Shell.SHIZUKU_PKG)},
        {"grant_shizuku_write_secure_settings",
            "pm grant " + q(Shell.SHIZUKU_PKG)
                + " android.permission.WRITE_SECURE_SETTINGS"},
    };
    int okCount = 0;
    for (String[] step : plan) {
      JSONObject s = new JSONObject();
      s.put("step", step[0]);
      try {
        JSONObject r = sh(c, ed, step[1], 30000, id);
        s.put("ok", true);
        s.put("output", r.optString("stdout").trim());
        okCount++;
      } catch (Exception e) {
        s.put("ok", false);
        s.put("error", String.valueOf(e.getMessage()));
      }
      steps.put(s);
    }
    JSONObject d = new JSONObject();
    d.put("type", "adb_bootstrap");
    d.put("edition", ed);
    d.put("via", "shell_" + ed);
    d.put("steps", steps);
    d.put("okCount", okCount);
    d.put("total", plan.length);
    d.put("before", before);
    d.put("after", Caps.adbJson(c));
    d.put("undo", new JSONArray()
        .put("pm revoke " + self
            + " android.permission.WRITE_SECURE_SETTINGS")
        .put("cmd appops set " + self + " SYSTEM_ALERT_WINDOW default")
        .put("settings put secure enabled_accessibility_services"
            + " <remove " + a11yComp + ">")
        .put("cmd notification disallow_listener " + notifComp)
        .put("dumpsys deviceidle whitelist -" + self));
    return d;
  }
  static String mergeComponent(String cur, String comp) {
    if (cur == null || cur.isEmpty() || "null".equals(cur)) return comp;
    for (String part : cur.split(":"))
      if (part.equals(comp)) return cur;
    return cur + ":" + comp;
  }
}
