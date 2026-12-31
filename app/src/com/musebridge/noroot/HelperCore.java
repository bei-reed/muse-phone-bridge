package com.musebridge.noroot;
import android.app.*;
import android.accessibilityservice.AccessibilityServiceInfo;
import android.content.*;
import android.graphics.*;
import android.hardware.display.*;
import android.media.*;
import android.os.*;
import android.view.*;
import android.view.accessibility.*;
import org.json.*;
import java.io.*;
import java.lang.reflect.*;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;

/** Core logic that runs inside the privileged helper process
 *  (Shizuku UserService uid 2000/0, or root app_process uid 0).
 *  No non-SDK restrictions apply there, so UiAutomation and trusted
 *  virtual displays are reachable by reflection. Every op returns
 *  structured JSON; failures carry the raw reason, never a fake ok. */
public class HelperCore {
  public static final int VERSION = 1;
  final Context ctx;
  final long startedAt = System.currentTimeMillis();

  public HelperCore(Context c) { ctx = c; }

  Context context() {
    if (ctx != null) return ctx;
    try {
      Class<?> at = Class.forName("android.app.ActivityThread");
      Object thread = at.getMethod("systemMain").invoke(null);
      return (Context) at.getMethod("getSystemContext").invoke(thread);
    } catch (Throwable t) { return null; }
  }
  static String err(Throwable t) {
    Throwable c = t;
    while (c instanceof InvocationTargetException
        && ((InvocationTargetException) c).getTargetException() != null)
      c = ((InvocationTargetException) c).getTargetException();
    String m = c.getMessage();
    return c.getClass().getSimpleName() + (m == null ? "" : ": " + m);
  }
  static JSONObject bad(String m) throws Exception {
    JSONObject o = new JSONObject();
    o.put("ok", false); o.put("error", "bad_param:" + m);
    return o;
  }

  public JSONObject handle(JSONObject req) {
    String op = req.optString("op");
    JSONObject p = req.optJSONObject("params");
    if (p == null) p = new JSONObject();
    try {
      JSONObject d;
      switch (op) {
        case "ping": d = ping(); break;
        case "exec": d = exec(p); break;
        case "sys_probe": d = sysProbe(); break;
        case "ui_auto_tree": d = uiTree(p); break;
        case "ui_auto_screenshot": d = uiShot(p); break;
        case "ui_auto_tap": d = uiTap(p, false); break;
        case "ui_auto_long_press": d = uiTap(p, true); break;
        case "ui_auto_swipe": d = uiSwipe(p); break;
        case "ui_auto_key": d = uiKey(p); break;
        case "ui_auto_input": d = uiInput(p); break;
        case "ui_auto_find": d = uiFind(p, false); break;
        case "ui_auto_click_text": d = uiFind(p, true); break;
        case "ui_auto_wait_text": d = uiWait(p); break;
        case "ui_auto_global": d = uiGlobal(p); break;
        case "vd_create": d = vdCreate(p); break;
        case "vd_launch": d = vdLaunch(p); break;
        case "vd_nodes": d = vdNodes(p); break;
        case "vd_shot": d = vdShot(p); break;
        case "vd_input": d = vdInput(p); break;
        case "vd_finish": d = vdFinish(p); break;
        case "vd_status": d = vdStatus(); break;
        default: return bad("unknown helper op " + op);
      }
      if (!d.has("ok")) d.put("ok", !d.has("error"));
      d.put("helperUid", android.os.Process.myUid());
      d.put("helperPid", android.os.Process.myPid());
      return d;
    } catch (Throwable t) {
      try {
        JSONObject o = new JSONObject();
        o.put("ok", false);
        o.put("error", err(t));
        o.put("helperUid", android.os.Process.myUid());
        return o;
      } catch (Exception e) { return new JSONObject(); }
    }
  }

  JSONObject ping() throws Exception {
    JSONObject d = new JSONObject();
    d.put("pong", true);
    d.put("uid", android.os.Process.myUid());
    d.put("pid", android.os.Process.myPid());
    d.put("version", VERSION);
    d.put("mode", android.os.Process.myUid() == 2000 ? "adb"
        : android.os.Process.myUid() == 0 ? "root" : "other");
    d.put("uptimeMs", System.currentTimeMillis() - startedAt);
    d.put("sdk", Build.VERSION.SDK_INT);
    d.put("contextPackage",
        context() == null ? "" : context().getPackageName());
    return d;
  }

  JSONObject exec(JSONObject p) throws Exception {
    String cmd = p.optString("cmd");
    if (cmd.trim().isEmpty()) return bad("cmd required");
    long ms = Math.max(1000, Math.min(p.optLong("timeoutMs", 30000),
        300000));
java.lang.Process proc = new ProcessBuilder("sh", "-c", cmd).start();
    try { proc.getOutputStream().close(); } catch (Exception ignored) {}
    ExecutorService ex = Executors.newFixedThreadPool(2);
    Future<Shell.ReadResult> outF =
        ex.submit(() -> Shell.readCap(proc.getInputStream()));
    Future<Shell.ReadResult> errF =
        ex.submit(() -> Shell.readCap(proc.getErrorStream()));
    boolean done = proc.waitFor(ms, TimeUnit.MILLISECONDS);
    if (!done) proc.destroyForcibly();
    JSONObject d = new JSONObject();
    d.put("exit", done ? proc.exitValue() : -1);
    d.put("timeout", !done);
    Shell.ReadResult out = Shell.getQuiet(outF);
    Shell.ReadResult err = Shell.getQuiet(errF);
    d.put("stdout", out.text); d.put("stderr", err.text);
    d.put("truncated", out.truncated || err.truncated);
    d.put("stdoutBytes", out.bytes); d.put("stderrBytes", err.bytes);
    ex.shutdownNow();
    return d;
  }

  // ---------- system service probes (real calls, honest errors) ----
  JSONObject probeItem(String name, Callable<Object> fn) {
    JSONObject o = new JSONObject();
    try {
      Object v = fn.call();
      o.put("ok", true);
      if (v instanceof JSONObject) o.put("detail", v);
      else o.put("detail", String.valueOf(v));
    } catch (Throwable t) {
      try { o.put("ok", false); o.put("error", err(t)); }
      catch (Exception ignored) {}
    }
    return o;
  }
  JSONObject sysProbe() throws Exception {
    Context c = context();
    JSONObject items = new JSONObject();
    items.put("package", probeItem("package", () -> {
      List<?> pkgs = c.getPackageManager().getInstalledPackages(0);
      JSONObject o = new JSONObject();
      o.put("installedCount", pkgs.size());
      return o;
    }));
    items.put("activity", probeItem("activity", () -> {
      ActivityManager am = (ActivityManager)
          c.getSystemService(Context.ACTIVITY_SERVICE);
      JSONObject o = new JSONObject();
      o.put("runningTasks", am.getRunningTasks(5).size());
      if (!am.getRunningTasks(1).isEmpty())
        o.put("top", String.valueOf(
            am.getRunningTasks(1).get(0).topActivity));
      return o;
    }));
    items.put("window", probeItem("window", () -> {
      WindowManager wm = (WindowManager)
          c.getSystemService(Context.WINDOW_SERVICE);
      Point s = new Point();
      wm.getDefaultDisplay().getRealSize(s);
      JSONObject o = new JSONObject();
      o.put("width", s.x); o.put("height", s.y);
      o.put("displayId", wm.getDefaultDisplay().getDisplayId());
      return o;
    }));
    items.put("input", probeItem("input", () -> {
      Object im = c.getSystemService(Context.INPUT_SERVICE);
      Method m = im.getClass().getMethod("injectInputEvent",
          InputEvent.class, int.class);
      return "injectInputEvent present: " + m.getName();
    }));
    items.put("notification", probeItem("notification", () -> {
      NotificationManager nm = (NotificationManager)
          c.getSystemService(Context.NOTIFICATION_SERVICE);
      JSONObject o = new JSONObject();
      o.put("activeCount", nm.getActiveNotifications().length);
      o.put("dnd", nm.getCurrentInterruptionFilter());
      return o;
    }));
    items.put("clipboard", probeItem("clipboard", () -> {
      ClipboardManager cm = (ClipboardManager)
          c.getSystemService(Context.CLIPBOARD_SERVICE);
      JSONObject o = new JSONObject();
      ClipData clip = cm.getPrimaryClip();
      boolean has = clip != null && clip.getItemCount() > 0;
      o.put("hasClip", has);
      if (has) {
        CharSequence t = clip.getItemAt(0).coerceToText(c);
        o.put("textLength", t == null ? 0 : t.length());
      }
      return o;
    }));
    items.put("display", probeItem("display", () -> {
      DisplayManager dm = (DisplayManager)
          c.getSystemService(Context.DISPLAY_SERVICE);
      JSONArray a = new JSONArray();
      for (Display disp : dm.getDisplays()) {
        JSONObject o = new JSONObject();
        o.put("id", disp.getDisplayId());
        o.put("name", disp.getName());
        o.put("state", disp.getState());
        a.put(o);
      }
      JSONObject o = new JSONObject(); o.put("displays", a);
      return o;
    }));
    items.put("power", probeItem("power", () -> {
      PowerManager pm = (PowerManager)
          c.getSystemService(Context.POWER_SERVICE);
      JSONObject o = new JSONObject();
      o.put("interactive", pm.isInteractive());
      o.put("powerSave", pm.isPowerSaveMode());
      return o;
    }));
    items.put("user", probeItem("user", () -> {
      UserManager um = (UserManager)
          c.getSystemService(Context.USER_SERVICE);
      JSONObject o = new JSONObject();
      o.put("profiles", um.getUserProfiles().size());
      o.put("myUserId", android.os.Process.myUid() / 100000);
      return o;
    }));
    JSONObject d = new JSONObject();
    d.put("items", items);
    d.put("uid", android.os.Process.myUid());
    return d;
  }

  // ---------- UiAutomation (reflection, hidden API) ------------------
  Object uiAuto;           // android.app.UiAutomation
  String uiAutoError = "";
  boolean uiAutoConnected = false;
  HandlerThread uiThread;

  synchronized Object uiAutomation() throws Exception {
    if (uiAuto != null && uiAutoConnected) return uiAuto;
    try {
      if (uiThread == null) {
        uiThread = new HandlerThread("mb-uiauto");
        uiThread.start();
      }
      Class<?> connCls =
          Class.forName("android.app.UiAutomationConnection");
      Object conn = connCls.getConstructor().newInstance();
      Class<?> uaCls = Class.forName("android.app.UiAutomation");
      Class<?> ifCls =
          Class.forName("android.app.IUiAutomationConnection");
      Object ua = uaCls.getConstructor(Looper.class, ifCls)
          .newInstance(uiThread.getLooper(), conn);
      // FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES = 1: keep the
      // owner's accessibility services running alongside.
      try {
        uaCls.getMethod("connect", int.class).invoke(ua, 1);
      } catch (NoSuchMethodException e) {
        uaCls.getMethod("connect").invoke(ua);
      }
      // Ask for interactive windows + view ids, else the tree
      // comes back empty on HyperOS/Android 16.
      try {
        Object info = uaCls.getMethod("getServiceInfo").invoke(ua);
        if (info != null) {
          java.lang.reflect.Field ff =
              info.getClass().getField("flags");
          ff.setInt(info, ff.getInt(info)
              | AccessibilityServiceInfo.FLAG_RETRIEVE_INTERACTIVE_WINDOWS
              | AccessibilityServiceInfo.FLAG_REPORT_VIEW_IDS
              | AccessibilityServiceInfo.FLAG_INCLUDE_NOT_IMPORTANT_VIEWS);
          java.lang.reflect.Field et =
              info.getClass().getField("eventTypes");
          et.setInt(info, AccessibilityEvent.TYPES_ALL_MASK);
          uaCls.getMethod("setServiceInfo",
              AccessibilityServiceInfo.class).invoke(ua, info);
        }
      } catch (Throwable ignored) {}
      uiAuto = ua;
      uiAutoConnected = true;
      uiAutoError = "";
      return ua;
    } catch (Throwable t) {
      uiAuto = null;
      uiAutoConnected = false;
      uiAutoError = err(t);
      throw new IllegalStateException(
          "capability_missing:ui_automation " + uiAutoError);
    }
  }
  public synchronized void disconnectUiAuto() {
    if (uiAuto != null) {
      try {
        uiAuto.getClass().getMethod("disconnect").invoke(uiAuto);
      } catch (Throwable ignored) {}
    }
    uiAuto = null;
    uiAutoConnected = false;
  }
  Object uaCall(String method, Class<?>[] sig, Object... args)
      throws Exception {
    Object ua = uiAutomation();
    try {
      return ua.getClass().getMethod(method, sig).invoke(ua, args);
    } catch (InvocationTargetException e) {
      throw new IllegalStateException(err(e));
    }
  }
  List<AccessibilityWindowInfo> allWindows() throws Exception {
    List<AccessibilityWindowInfo> out = new ArrayList<>();
    // getWindows() only covers the default display; virtual-display
    // windows need getWindowsOnAllDisplays (SparseArray by display).
    try {
      Object sparse = uaCall("getWindowsOnAllDisplays",
          new Class<?>[0]);
      if (sparse instanceof android.util.SparseArray) {
        android.util.SparseArray<?> sa =
            (android.util.SparseArray<?>) sparse;
        for (int i = 0; i < sa.size(); i++) {
          Object v = sa.valueAt(i);
          if (v instanceof List) for (Object w : (List<?>) v)
            out.add((AccessibilityWindowInfo) w);
        }
        if (!out.isEmpty()) return out;
      }
    } catch (Throwable ignored) {}
    List<?> wins = (List<?>) uaCall("getWindows", new Class<?>[0]);
    if (wins != null) for (Object w : wins)
      out.add((AccessibilityWindowInfo) w);
    return out;
  }
  AccessibilityNodeInfo rootNode(int displayId) throws Exception {
    if (displayId < 0) {
      Object r = uaCall("getRootInActiveWindow", new Class<?>[0]);
      return (AccessibilityNodeInfo) r;
    }
    for (AccessibilityWindowInfo wi : allWindows()) {
      if (wi.getDisplayId() == displayId && wi.getRoot() != null)
        return wi.getRoot();
    }
    return null;
  }
  void walk(AccessibilityNodeInfo n, JSONArray a, int depth,
      int displayId) throws Exception {
    if (n == null || a.length() >= 500 || depth > 30) return;
    Rect b = new Rect();
    n.getBoundsInScreen(b);
    JSONObject o = new JSONObject();
    o.put("text", n.getText() == null ? "" : n.getText().toString());
    o.put("desc", n.getContentDescription() == null ? ""
        : n.getContentDescription().toString());
    o.put("id", n.getViewIdResourceName() == null ? ""
        : n.getViewIdResourceName());
    o.put("class", n.getClassName() == null ? ""
        : n.getClassName().toString());
    o.put("package", n.getPackageName() == null ? ""
        : n.getPackageName().toString());
    o.put("clickable", n.isClickable());
    o.put("editable", n.isEditable());
    o.put("password", n.isPassword());
    o.put("focused", n.isFocused());
    o.put("bounds", new JSONArray().put(b.left).put(b.top)
        .put(b.right).put(b.bottom));
    o.put("displayId", displayId);
    if (o.getString("text").length() > 0
        || o.getString("desc").length() > 0
        || n.isClickable() || n.isEditable()) a.put(o);
    for (int i = 0; i < n.getChildCount(); i++) {
      AccessibilityNodeInfo ch = n.getChild(i);
      walk(ch, a, depth + 1, displayId);
      if (ch != null) ch.recycle();
    }
  }
  JSONObject treeJson(int displayId) throws Exception {
    AccessibilityNodeInfo r = rootNode(displayId);
    JSONObject o = new JSONObject();
    o.put("package", r == null || r.getPackageName() == null ? ""
        : r.getPackageName().toString());
    o.put("displayId", displayId);
    JSONArray a = new JSONArray();
    if (r != null) walk(r, a, 0, displayId);
    o.put("nodes", a);
    o.put("via", "ui_automation");
    return o;
  }
  JSONObject uiTree(JSONObject p) throws Exception {
    JSONObject d = treeJson(p.optInt("displayId", -1));
    // Window summary helps pick a display for vd_nodes.
    try {
      List<?> wins = (List<?>) uaCall("getWindows", new Class<?>[0]);
      JSONArray wa = new JSONArray();
      if (wins != null) for (Object w : wins) {
        AccessibilityWindowInfo wi = (AccessibilityWindowInfo) w;
        JSONObject o = new JSONObject();
        o.put("displayId", wi.getDisplayId());
        o.put("type", wi.getType());
        o.put("title", wi.getTitle() == null ? ""
            : wi.getTitle().toString());
        wa.put(o);
      }
      d.put("windows", wa);
    } catch (Throwable ignored) {}
    return d;
  }
  static JSONObject jpegChunks(Bitmap bmp, String via) throws Exception {
    int w = bmp.getWidth(), h = bmp.getHeight();
    float s = Math.min(1f, 720f / Math.max(w, h));
    Bitmap small = s < 1f ? Bitmap.createScaledBitmap(bmp,
        Math.max(1, (int) (w * s)), Math.max(1, (int) (h * s)), true)
        : bmp;
    ByteArrayOutputStream bos = new ByteArrayOutputStream();
    int q = 75;
    small.compress(Bitmap.CompressFormat.JPEG, q, bos);
    while (bos.size() > 180000 && q > 30) {
      q -= 15; bos.reset();
      small.compress(Bitmap.CompressFormat.JPEG, q, bos);
    }
    byte[] raw = bos.toByteArray();
    String b64 = android.util.Base64.encodeToString(raw,
        android.util.Base64.NO_WRAP);
    JSONObject d = new JSONObject();
    d.put("bytes", raw.length);
    d.put("width", w); d.put("height", h);
    d.put("sha256", hex(MessageDigest.getInstance("SHA-256")
        .digest(raw)));
    JSONArray chs = new JSONArray();
    for (int off = 0, seq = 0; off < b64.length();
        off += 180000, seq++) {
      JSONObject ch = new JSONObject();
      ch.put("seq", seq);
      ch.put("data", b64.substring(off,
          Math.min(b64.length(), off + 180000)));
      chs.put(ch);
    }
    d.put("chunks", chs);
    d.put("via", via);
    return d;
  }
  static String hex(byte[] b) {
    StringBuilder s = new StringBuilder();
    for (byte v : b) s.append(String.format("%02x", v));
    return s.toString();
  }
  JSONObject uiShot(JSONObject p) throws Exception {
    Object ua = uiAutomation();
    Bitmap bmp = null;
    String via = "ui_automation";
    try {
      bmp = (Bitmap) ua.getClass().getMethod("takeScreenshot")
          .invoke(ua);
    } catch (Throwable t1) {
      try {
        bmp = (Bitmap) ua.getClass()
            .getMethod("takeScreenshot", int.class, int.class)
            .invoke(ua, 0, 0);
      } catch (Throwable t2) {
        // SurfaceControl fallback (shell/root identity).
        Class<?> sc = Class.forName("android.view.SurfaceControl");
        try {
          bmp = (Bitmap) sc.getMethod("screenshot",
              Rect.class, int.class, int.class, int.class)
              .invoke(null, new Rect(), 0, 0, 0);
          via = "surface_control";
        } catch (Throwable t3) {
          throw new IllegalStateException(
              "screenshot_failed: " + err(t1) + " / " + err(t3));
        }
      }
    }
    if (bmp == null)
      throw new IllegalStateException("screenshot_failed: null bitmap");
    return jpegChunks(bmp, via);
  }
  boolean inject(InputEvent ev) throws Exception {
    Object r = uaCall("injectInputEvent",
        new Class<?>[]{InputEvent.class, boolean.class}, ev, true);
    return Boolean.TRUE.equals(r);
  }
  static MotionEvent motion(int action, float x, float y, long down,
      int displayId) {
    long now = SystemClock.uptimeMillis();
    MotionEvent ev = MotionEvent.obtain(down, now, action, x, y, 0);
    ev.setSource(InputDevice.SOURCE_TOUCHSCREEN);
    if (displayId >= 0) {
      try {
        MotionEvent.class.getMethod("setDisplayId", int.class)
            .invoke(ev, displayId);
      } catch (Throwable ignored) {}
    }
    return ev;
  }
  JSONObject tapAt(float x, float y, long holdMs, int displayId)
      throws Exception {
    long down = SystemClock.uptimeMillis();
    boolean ok = inject(motion(MotionEvent.ACTION_DOWN, x, y, down,
        displayId));
    if (holdMs > 0) Thread.sleep(holdMs);
    ok = inject(motion(MotionEvent.ACTION_UP, x, y, down, displayId))
        && ok;
    JSONObject d = new JSONObject();
    d.put("tapped", ok);
    d.put("via", "ui_automation");
    d.put("displayId", displayId);
    return d;
  }
  JSONObject uiTap(JSONObject p, boolean longPress) throws Exception {
    return tapAt((float) p.getDouble("x"), (float) p.getDouble("y"),
        longPress ? p.optLong("ms", 600) : 60,
        p.optInt("displayId", -1));
  }
  JSONObject swipeAt(float x1, float y1, float x2, float y2, long ms,
      int displayId) throws Exception {
    long down = SystemClock.uptimeMillis();
    boolean ok = inject(motion(MotionEvent.ACTION_DOWN, x1, y1, down,
        displayId));
    int steps = Math.max(2, (int) (ms / 16));
    for (int i = 1; i <= steps; i++) {
      float t = (float) i / steps;
      ok = inject(motion(MotionEvent.ACTION_MOVE,
          x1 + (x2 - x1) * t, y1 + (y2 - y1) * t, down, displayId))
          && ok;
      Thread.sleep(Math.max(1, ms / steps));
    }
    ok = inject(motion(MotionEvent.ACTION_UP, x2, y2, down,
        displayId)) && ok;
    JSONObject d = new JSONObject();
    d.put("swiped", ok);
    d.put("via", "ui_automation");
    d.put("displayId", displayId);
    return d;
  }
  JSONObject uiSwipe(JSONObject p) throws Exception {
    return swipeAt((float) p.getDouble("x1"),
        (float) p.getDouble("y1"), (float) p.getDouble("x2"),
        (float) p.getDouble("y2"), p.optLong("ms", 300),
        p.optInt("displayId", -1));
  }
  JSONObject uiKey(JSONObject p) throws Exception {
    int code = p.optInt("code", -1);
    if (code < 0) code = AdbOps.keyCode(p.optString("name"));
    if (code < 0) return bad("key name/code");
    int displayId = p.optInt("displayId", -1);
    long now = SystemClock.uptimeMillis();
    boolean ok = true;
    for (int action : new int[]{KeyEvent.ACTION_DOWN,
        KeyEvent.ACTION_UP}) {
      KeyEvent ev = new KeyEvent(now, now, action, code, 0);
      if (displayId >= 0) {
        try {
          KeyEvent.class.getMethod("setDisplayId", int.class)
              .invoke(ev, displayId);
        } catch (Throwable ignored) {}
      }
      ok = inject(ev) && ok;
    }
    JSONObject d = new JSONObject();
    d.put("done", ok); d.put("code", code);
    d.put("via", "ui_automation");
    return d;
  }
  AccessibilityNodeInfo findNode(AccessibilityNodeInfo n, String text,
      int depth) {
    if (n == null || depth > 30) return null;
    String t = n.getText() == null ? "" : n.getText().toString();
    String desc = n.getContentDescription() == null ? ""
        : n.getContentDescription().toString();
    if (t.contains(text) || desc.contains(text)) return n;
    for (int i = 0; i < n.getChildCount(); i++) {
      AccessibilityNodeInfo f = findNode(n.getChild(i), text,
          depth + 1);
      if (f != null) return f;
    }
    return null;
  }
  JSONObject uiFind(JSONObject p, boolean click) throws Exception {
    String text = p.optString("text");
    if (text.isEmpty()) return bad("text required");
    int displayId = p.optInt("displayId", -1);
    AccessibilityNodeInfo r = rootNode(displayId);
    AccessibilityNodeInfo n = r == null ? null
        : findNode(r, text, 0);
    JSONObject d = new JSONObject();
    d.put("found", n != null);
    d.put("via", "ui_automation");
    if (n != null) {
      Rect b = new Rect();
      n.getBoundsInScreen(b);
      d.put("bounds", new JSONArray().put(b.left).put(b.top)
          .put(b.right).put(b.bottom));
      d.put("text", n.getText() == null ? ""
          : n.getText().toString());
      if (click) {
        AccessibilityNodeInfo cur = n;
        while (cur != null && !cur.isClickable())
          cur = cur.getParent();
        boolean done = cur != null && cur.performAction(
            AccessibilityNodeInfo.ACTION_CLICK);
        if (!done) {
          JSONObject t = tapAt(b.centerX(), b.centerY(), 60,
              displayId);
          done = t.optBoolean("tapped");
        }
        d.put("clicked", done);
      }
    }
    return d;
  }
  JSONObject uiWait(JSONObject p) throws Exception {
    String text = p.optString("text");
    if (text.isEmpty()) return bad("text required");
    long ms = Math.max(500, Math.min(p.optLong("timeoutMs", 10000),
        120000));
    long deadline = System.currentTimeMillis() + ms;
    while (System.currentTimeMillis() < deadline) {
      JSONObject d = uiFind(p, false);
      if (d.optBoolean("found")) { d.put("waited", true); return d; }
      Thread.sleep(400);
    }
    JSONObject d = new JSONObject();
    d.put("found", false); d.put("waited", true);
    d.put("timeout", true); d.put("via", "ui_automation");
    return d;
  }
  JSONObject uiInput(JSONObject p) throws Exception {
    String text = p.optString("text");
    int displayId = p.optInt("displayId", -1);
    AccessibilityNodeInfo r = rootNode(displayId);
    AccessibilityNodeInfo f = r == null ? null
        : r.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
    if (f == null && r != null) f = findEditable(r, 0);
    JSONObject d = new JSONObject();
    d.put("via", "ui_automation");
    if (f != null) {
      Bundle b = new Bundle();
      b.putCharSequence(AccessibilityNodeInfo
          .ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, text);
      boolean done = f.performAction(
          AccessibilityNodeInfo.ACTION_SET_TEXT, b);
      d.put("input", done);
      d.put("method", "set_text");
      return d;
    }
    // No editable node: clipboard + paste key as honest fallback.
    Context c = context();
    ClipboardManager cm = (ClipboardManager)
        c.getSystemService(Context.CLIPBOARD_SERVICE);
    cm.setPrimaryClip(ClipData.newPlainText("muse-bridge", text));
    JSONObject k = new JSONObject();
    k.put("code", KeyEvent.KEYCODE_PASTE);
    k.put("displayId", displayId);
    JSONObject kr = uiKey(k);
    d.put("input", kr.optBoolean("done"));
    d.put("method", "clipboard_paste");
    return d;
  }
  AccessibilityNodeInfo findEditable(AccessibilityNodeInfo n, int depth) {
    if (n == null || depth > 30) return null;
    if (n.isEditable()) return n;
    for (int i = 0; i < n.getChildCount(); i++) {
      AccessibilityNodeInfo f = findEditable(n.getChild(i), depth + 1);
      if (f != null) return f;
    }
    return null;
  }
  JSONObject uiGlobal(JSONObject p) throws Exception {
    String act = p.optString("action");
    int code = "back".equals(act) ? 1
        : "home".equals(act) ? 2
        : "recents".equals(act) ? 3
        : "notifications".equals(act) ? 4
        : "quick-settings".equals(act) ? 5
        : "power-menu".equals(act) ? 6
        : "split-screen".equals(act) ? 7
        : "lock".equals(act) ? 8
        : "screenshot".equals(act) ? 9 : -1;
    if (code < 0) return bad("global action " + act);
    Object r = uaCall("performGlobalAction",
        new Class<?>[]{int.class}, code);
    JSONObject d = new JSONObject();
    d.put("done", Boolean.TRUE.equals(r));
    d.put("via", "ui_automation");
    return d;
  }

  // ---------- virtual display ---------------------------------------
  VirtualDisplay vd;
  ImageReader vdReader;
  int vdDisplayId = -1, vdW, vdH, vdDpi, vdFlags;
  boolean vdTrusted;
  long vdCreatedAt, vdLeaseMs;
  String vdLastError = "";
  final ScheduledExecutorService vdTimer =
      Executors.newSingleThreadScheduledExecutor();
  ScheduledFuture<?> vdExpiry;

  static Context shellContext(final Context base) {
    return new ContextWrapper(base) {
      public String getPackageName() { return "com.android.shell"; }
      public String getOpPackageName() { return "com.android.shell"; }
    };
  }
  synchronized JSONObject vdStatus() throws Exception {
    JSONObject d = new JSONObject();
    d.put("active", vd != null);
    d.put("displayId", vdDisplayId);
    d.put("width", vdW); d.put("height", vdH); d.put("dpi", vdDpi);
    d.put("flags", vdFlags); d.put("trusted", vdTrusted);
    d.put("uid", android.os.Process.myUid());
    d.put("lastError", vdLastError);
    if (vd != null) {
      d.put("ageMs", System.currentTimeMillis() - vdCreatedAt);
      d.put("leaseMs", vdLeaseMs);
    }
    return d;
  }
  synchronized JSONObject vdCreate(JSONObject p) throws Exception {
    if (vd != null && !p.optBoolean("force")) {
      JSONObject d = vdStatus();
      d.put("reused", true);
      return d;
    }
    if (vd != null) vdFinish(new JSONObject());
    int w = p.optInt("width", 1080);
    int h = p.optInt("height", 2400);
    int dpi = p.optInt("dpi", 420);
    w = Math.max(320, Math.min(w, 2160));
    h = Math.max(320, Math.min(h, 3840));
    dpi = Math.max(120, Math.min(dpi, 640));
    long lease = Math.max(30000,
        Math.min(p.optLong("leaseMs", 600000), 3600000));
    // Flag bits (DisplayManager hidden constants, root-bridge proven
    // set on this phone): PUBLIC|PRESENTATION|OWN_CONTENT_ONLY|
    // DESTROY_CONTENT_ON_REMOVAL|SUPPORTS_TOUCH|TRUSTED|
    // OWN_DISPLAY_GROUP|ALWAYS_UNLOCKED|TOUCH_FEEDBACK_DISABLED|
    // OWN_FOCUS|STEAL_TOP_FOCUS_DISABLED.
    int full = (1) | (1 << 1) | (1 << 3) | (1 << 6) | (1 << 8)
        | (1 << 10) | (1 << 11) | (1 << 12) | (1 << 13)
        | (1 << 14) | (1 << 16);
    int trusted = (1) | (1 << 1) | (1 << 3) | (1 << 8) | (1 << 10);
    int plain = (1) | (1 << 1) | (1 << 3);
    int[] flagSets = {full, trusted, plain};
    String[] flagNames = {"full_trusted", "trusted", "plain"};
    Context base = context();
    if (base == null)
      throw new IllegalStateException(
          "capability_missing:virtual_display no context");
    Context[] ctxs = {shellContext(base), base};
    String[] ctxNames = {"shell_package", "own_package"};
    JSONArray attempts = new JSONArray();
    for (int ci = 0; ci < ctxs.length; ci++) {
      for (int fi = 0; fi < flagSets.length; fi++) {
        ImageReader reader = ImageReader.newInstance(w, h,
            PixelFormat.RGBA_8888, 2);
        try {
          DisplayManager dm;
          try {
            dm = (DisplayManager) DisplayManager.class
                .getConstructor(Context.class).newInstance(ctxs[ci]);
          } catch (Throwable t) {
            dm = (DisplayManager) ctxs[ci].getSystemService(
                Context.DISPLAY_SERVICE);
          }
          VirtualDisplay disp = dm.createVirtualDisplay(
              "muse-bridge-vd", w, h, dpi, reader.getSurface(),
              flagSets[fi]);
          if (disp == null || disp.getDisplay() == null)
            throw new IllegalStateException("null virtual display");
          vd = disp; vdReader = reader;
          vdDisplayId = disp.getDisplay().getDisplayId();
          vdW = w; vdH = h; vdDpi = dpi;
          vdFlags = flagSets[fi];
          vdTrusted = fi < 2;
          vdCreatedAt = System.currentTimeMillis();
          vdLeaseMs = lease;
          vdLastError = "";
          if (vdExpiry != null) vdExpiry.cancel(false);
          vdExpiry = vdTimer.schedule(() -> {
            try { vdFinish(new JSONObject()); }
            catch (Throwable ignored) {}
          }, lease, TimeUnit.MILLISECONDS);
          JSONObject d = vdStatus();
          d.put("attempt", ctxNames[ci] + "/" + flagNames[fi]);
          d.put("attempts", attempts);
          return d;
        } catch (Throwable t) {
          JSONObject a = new JSONObject();
          a.put("context", ctxNames[ci]);
          a.put("flags", flagNames[fi]);
          a.put("error", err(t));
          attempts.put(a);
          try { reader.close(); } catch (Throwable ignored) {}
        }
      }
    }
    vdLastError = attempts.toString();
    JSONObject d = new JSONObject();
    d.put("active", false);
    d.put("displayId", -1);
    d.put("attempts", attempts);
    d.put("error", "capability_missing:virtual_display "
        + "all create attempts failed (uid=" + android.os.Process.myUid()
        + "); fall back to main display");
    d.put("fallback", "main_display");
    // Not an exception: caller reports honestly and falls back.
    return d;
  }
  synchronized JSONObject vdFinish(JSONObject p) throws Exception {
    boolean was = vd != null;
    int id = vdDisplayId;
    if (vdExpiry != null) { vdExpiry.cancel(false); vdExpiry = null; }
    if (vd != null) {
      try { vd.release(); } catch (Throwable ignored) {}
      vd = null;
    }
    if (vdReader != null) {
      try { vdReader.close(); } catch (Throwable ignored) {}
      vdReader = null;
    }
    vdDisplayId = -1;
    JSONObject d = new JSONObject();
    d.put("finished", was);
    d.put("displayId", id);
    return d;
  }
  void needVd() {
    if (vd == null)
      throw new IllegalStateException(
          "capability_missing:virtual_display not created; "
          + "call vd_create first");
  }
  JSONObject vdLaunch(JSONObject p) throws Exception {
    needVd();
    String pkg = p.optString("package");
    if (pkg.isEmpty()) pkg = p.optString("pkg");
    if (pkg.isEmpty()) return bad("package required");
    Context c = context();
    Intent it = c.getPackageManager().getLaunchIntentForPackage(pkg);
    String method = "intent";
    if (it != null) {
      it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK
          | Intent.FLAG_ACTIVITY_MULTIPLE_TASK);
      ActivityOptions opts = ActivityOptions.makeBasic();
      opts.setLaunchDisplayId(vdDisplayId);
      try {
        c.startActivity(it, opts.toBundle());
      } catch (Throwable t) {
        method = "am_start_fallback:" + err(t);
        it = null;
      }
    }
    if (it == null) {
      JSONObject r = exec(new JSONObject()
          .put("cmd", "cmd package resolve-activity --brief -a "
              + "android.intent.action.MAIN -c "
              + "android.intent.category.LAUNCHER " + pkg
              + " | tail -n 1")
          .put("timeoutMs", 15000));
      String comp = r.optString("stdout").trim();
      String cmd = comp.contains("/")
          ? "am start --display " + vdDisplayId + " -n " + comp
          : "monkey -p " + pkg
              + " -c android.intent.category.LAUNCHER 1";
      JSONObject r2 = exec(new JSONObject().put("cmd", cmd)
          .put("timeoutMs", 20000));
      if (r2.optInt("exit", -1) != 0)
        throw new IllegalStateException("vd_launch_failed: "
            + r2.optString("stderr") + r2.optString("stdout"));
      if ("intent".equals(method)) method = "am_start";
    }
    Thread.sleep(p.optLong("waitMs", 1200));
    JSONObject d = new JSONObject();
    d.put("launched", pkg);
    d.put("displayId", vdDisplayId);
    d.put("method", method);
    return d;
  }
  JSONObject vdNodes(JSONObject p) throws Exception {
    needVd();
    JSONObject d = treeJson(vdDisplayId);
    long deadline = System.currentTimeMillis()
        + p.optLong("waitMs", 4000);
    while (d.optJSONArray("nodes") != null
        && d.optJSONArray("nodes").length() == 0
        && System.currentTimeMillis() < deadline) {
      Thread.sleep(500);
      d = treeJson(vdDisplayId);
    }
    try {
      JSONArray wa = new JSONArray();
      for (AccessibilityWindowInfo wi : allWindows()) {
        JSONObject o = new JSONObject();
        o.put("displayId", wi.getDisplayId());
        o.put("type", wi.getType());
        o.put("title", wi.getTitle() == null ? ""
            : wi.getTitle().toString());
        o.put("rootPackage", wi.getRoot() == null
            || wi.getRoot().getPackageName() == null ? ""
            : wi.getRoot().getPackageName().toString());
        wa.put(o);
      }
      d.put("windows", wa);
    } catch (Throwable t) {
      d.put("windowsError", err(t));
    }
    return d;
  }
  JSONObject vdShot(JSONObject p) throws Exception {
    needVd();
    Image img = null;
    long deadline = System.currentTimeMillis() + 3000;
    while (System.currentTimeMillis() < deadline) {
      img = vdReader.acquireLatestImage();
      if (img != null) break;
      Thread.sleep(120);
    }
    if (img == null)
      throw new IllegalStateException(
          "vd_shot_failed: no frame from virtual display");
    try {
      Image.Plane plane = img.getPlanes()[0];
      int rowStride = plane.getRowStride();
      int pixelStride = plane.getPixelStride();
      int w = img.getWidth(), h = img.getHeight();
      Bitmap bmp = Bitmap.createBitmap(
          w + (rowStride - pixelStride * w) / pixelStride, h,
          Bitmap.Config.ARGB_8888);
      bmp.copyPixelsFromBuffer(plane.getBuffer());
      Bitmap cropped = Bitmap.createBitmap(bmp, 0, 0, w, h);
      JSONObject d = jpegChunks(cropped, "virtual_display");
      d.put("displayId", vdDisplayId);
      return d;
    } finally {
      img.close();
    }
  }
  JSONObject vdInput(JSONObject p) throws Exception {
    needVd();
    String action = p.optString("action", "tap");
    JSONObject q = new JSONObject(p.toString());
    q.put("displayId", vdDisplayId);
    switch (action) {
      case "tap": return uiTap(q, false);
      case "long_press": return uiTap(q, true);
      case "swipe": return uiSwipe(q);
      case "key": return uiKey(q);
      case "text": case "input": return uiInput(q);
      case "click_text": return uiFind(q, true);
      case "find_text": return uiFind(q, false);
      case "wait_text": return uiWait(q);
      default: return bad("vd_input action " + action);
    }
  }

  public void shutdown() {
    try { vdFinish(new JSONObject()); } catch (Throwable ignored) {}
    disconnectUiAuto();
  }
}
