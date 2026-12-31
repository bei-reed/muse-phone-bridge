package com.musebridge.noroot;
import android.accessibilityservice.*;
import android.graphics.*;
import android.os.Build;
import android.view.accessibility.*;
import org.json.*;
import java.io.*;
import java.util.concurrent.*;

/** Foreground UI access for a paired Muse. */
public class BridgeAccessibilityService extends AccessibilityService {
  public static volatile BridgeAccessibilityService instance;

  public void onServiceConnected() {
    instance = this;
    Store.audit(this, "无障碍已开启");
  }
  public void onInterrupt() {}
  public boolean onUnbind(android.content.Intent i) {
    instance = null;
    return super.onUnbind(i);
  }
  public void onAccessibilityEvent(AccessibilityEvent e) {}

  public JSONObject tree() throws Exception {
    AccessibilityNodeInfo r = getRootInActiveWindow();
    JSONObject o = new JSONObject();
    o.put("package", r == null ? "" : String.valueOf(r.getPackageName()));
    JSONArray a = new JSONArray();
    if (r != null) walk(r, a, 0);
    o.put("nodes", a);
    return o;
  }
  void walk(AccessibilityNodeInfo n, JSONArray a, int depth) throws Exception {
    if (n == null || a.length() > 400 || depth > 25) return;
    Rect b = new Rect();
    n.getBoundsInScreen(b);
    JSONObject o = new JSONObject();
    o.put("text", n.getText() == null ? "" : n.getText().toString());
    o.put("desc", n.getContentDescription() == null ? ""
        : n.getContentDescription().toString());
    o.put("class", n.getClassName() == null ? "" : n.getClassName().toString());
    o.put("id", n.getViewIdResourceName() == null ? ""
        : n.getViewIdResourceName());
    o.put("clickable", n.isClickable());
    o.put("editable", n.isEditable());
    o.put("password", n.isPassword());
    o.put("bounds", new JSONArray().put(b.left).put(b.top).put(b.right).put(b.bottom));
    if (o.getString("text").length() > 0 || o.getString("desc").length() > 0
        || n.isClickable() || n.isEditable()) a.put(o);
    for (int i = 0; i < n.getChildCount(); i++) {
      AccessibilityNodeInfo ch = n.getChild(i);
      walk(ch, a, depth + 1);
      if (ch != null) ch.recycle();
    }
  }
  AccessibilityNodeInfo findText(String t) {
    AccessibilityNodeInfo r = getRootInActiveWindow();
    return r == null ? null : find(r, t);
  }
  AccessibilityNodeInfo find(AccessibilityNodeInfo n, String t) {
    if (n == null) return null;
    String txt = n.getText() == null ? "" : n.getText().toString();
    String d = n.getContentDescription() == null ? ""
        : n.getContentDescription().toString();
    if (txt.contains(t) || d.contains(t)) return n;
    for (int i = 0; i < n.getChildCount(); i++) {
      AccessibilityNodeInfo f = find(n.getChild(i), t);
      if (f != null) return f;
    }
    return null;
  }
  public boolean isPasswordText(String t) {
    AccessibilityNodeInfo n = findText(t);
    return n != null && n.isPassword();
  }
  /** True when the point lands inside a password node. */
  public boolean passwordAt(float x, float y) {
    AccessibilityNodeInfo r = getRootInActiveWindow();
    return r != null && passwordAt(r, x, y, 0);
  }
  boolean passwordAt(AccessibilityNodeInfo n, float x, float y, int depth) {
    if (n == null || depth > 25) return false;
    Rect b = new Rect();
    n.getBoundsInScreen(b);
    if (n.isPassword() && b.contains((int) x, (int) y)) return true;
    for (int i = 0; i < n.getChildCount(); i++) {
      AccessibilityNodeInfo ch = n.getChild(i);
      boolean hit = passwordAt(ch, x, y, depth + 1);
      if (ch != null) ch.recycle();
      if (hit) return true;
    }
    return false;
  }
  public boolean focusIsPassword() {
    AccessibilityNodeInfo r = getRootInActiveWindow();
    if (r == null) return false;
    AccessibilityNodeInfo f = r.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
    return f != null && f.isPassword();
  }
  public boolean clickText(String t) {
    AccessibilityNodeInfo n = findText(t);
    if (n == null) return false;
    AccessibilityNodeInfo cur = n;
    while (cur != null && !cur.isClickable()) cur = cur.getParent();
    if (cur != null) return cur.performAction(AccessibilityNodeInfo.ACTION_CLICK);
    Rect b = new Rect();
    n.getBoundsInScreen(b);
    return tap(b.centerX(), b.centerY());
  }
  public boolean tap(float x, float y) {
    Path p = new Path();
    p.moveTo(x, y);
    GestureDescription g = new GestureDescription.Builder()
        .addStroke(new GestureDescription.StrokeDescription(p, 0, 80)).build();
    return dispatchGesture(g, null, null);
  }
  public boolean swipe(float x1, float y1, float x2, float y2, long ms) {
    Path p = new Path();
    p.moveTo(x1, y1);
    p.lineTo(x2, y2);
    GestureDescription g = new GestureDescription.Builder()
        .addStroke(new GestureDescription.StrokeDescription(
            p, 0, Math.max(50, ms))).build();
    return dispatchGesture(g, null, null);
  }
  public boolean inputText(String t) {
    AccessibilityNodeInfo r = getRootInActiveWindow();
    AccessibilityNodeInfo f = r == null ? null
        : r.findFocus(AccessibilityNodeInfo.FOCUS_INPUT);
    if (f == null) return false;
    android.os.Bundle b = new android.os.Bundle();
    b.putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, t);
    return f.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, b);
  }
  public boolean global(String a) {
    int act = "back".equals(a) ? GLOBAL_ACTION_BACK
        : "home".equals(a) ? GLOBAL_ACTION_HOME
        : "recents".equals(a) ? GLOBAL_ACTION_RECENTS
        : "notifications".equals(a) ? GLOBAL_ACTION_NOTIFICATIONS
        : "quick-settings".equals(a) ? GLOBAL_ACTION_QUICK_SETTINGS
        : "split-screen".equals(a) ? GLOBAL_ACTION_TOGGLE_SPLIT_SCREEN
        : "lock".equals(a) && Build.VERSION.SDK_INT >= 28
            ? GLOBAL_ACTION_LOCK_SCREEN
        : "screenshot".equals(a) && Build.VERSION.SDK_INT >= 28
            ? GLOBAL_ACTION_TAKE_SCREENSHOT
        : "power-menu".equals(a) ? GLOBAL_ACTION_POWER_DIALOG : -1;
    return act >= 0 && performGlobalAction(act);
  }
  public String screenshotBase64() throws Exception {
    if (Build.VERSION.SDK_INT < 30)
      throw new IllegalStateException("capability_missing: 截图需 Android 11+ 无障碍截图");
    final CountDownLatch latch = new CountDownLatch(1);
    final String[] out = {null};
    final Exception[] err = {null};
    takeScreenshot(android.view.Display.DEFAULT_DISPLAY, getMainExecutor(),
        new TakeScreenshotCallback() {
          public void onSuccess(ScreenshotResult r) {
            try {
              Bitmap bmp = Bitmap.wrapHardwareBuffer(
                  r.getHardwareBuffer(), r.getColorSpace());
              Bitmap soft = bmp.copy(Bitmap.Config.ARGB_8888, false);
              int w = soft.getWidth(), h = soft.getHeight();
              float s = Math.min(1f, 720f / Math.max(w, h));
              Bitmap small = Bitmap.createScaledBitmap(
                  soft, (int) (w * s), (int) (h * s), true);
              ByteArrayOutputStream b = new ByteArrayOutputStream();
              int q = 75; small.compress(Bitmap.CompressFormat.JPEG, q, b);
              while (b.size() > 150000 && q > 30) { q -= 15; b.reset();
                small.compress(Bitmap.CompressFormat.JPEG, q, b); }
              out[0] = android.util.Base64.encodeToString(
                  b.toByteArray(), android.util.Base64.NO_WRAP);
            } catch (Exception e) { err[0] = e; }
            latch.countDown();
          }
          public void onFailure(int code) {
            err[0] = new IllegalStateException("screenshot_failed:" + code);
            latch.countDown();
          }
        });
    if (!latch.await(8, TimeUnit.SECONDS))
      throw new IllegalStateException("screenshot_timeout");
    if (err[0] != null) throw err[0];
    return out[0];
  }
}
