package com.musebridge.noroot;
// MPB-WATERMARK-7f3a9c1e-doujie keep-on-edit; Muse Phone Bridge original code, GPL-3.0.
import android.app.*;
import android.content.*;
import android.os.*;
import org.json.*;
import java.util.*;

/** Local automations: notification + time triggers stored on phone,
 *  created once by Muse via automation_add, executed locally
 *  without Muse online. Actions: notify / open_app.
 *  Time triggers have two paths: a 30s in-process tick AND an
 *  AlarmManager alarm per automation (survives process death);
 *  both funnel into fireTimeOnce with per-id per-day dedup, so a
 *  trigger can never fire twice or swallow a sibling's firing.
 *  Notification triggers cool down per automation and never react
 *  to this app's own notifications. */
public class AutomationEngine {
  static final Handler h = new Handler(Looper.getMainLooper());
  static boolean scheduled;
  static Runnable ticker;
  static final long NOTIFY_COOLDOWN_MS = 60_000;

  public static synchronized void start(Context c) {
    scheduleAlarms(c);
    if (scheduled) return;
    scheduled = true;
    final Context app = c.getApplicationContext();
    ticker = new Runnable() {
      public void run() {
        if (!scheduled) return;
        try { tickTime(app); } catch (Exception ignored) {}
        h.postDelayed(this, 30000);
      }
    };
    h.postDelayed(ticker, 5000);
  }
  public static synchronized void stop() {
    scheduled = false;
    if (ticker != null) h.removeCallbacks(ticker);
    ticker = null;
  }
  /** (Re)arm one AlarmManager alarm per enabled time automation,
   *  for its next occurrence. Idempotent: same request code per id. */
  public static void scheduleAlarms(Context c) {
    try {
      AlarmManager am = (AlarmManager)
          c.getSystemService(Context.ALARM_SERVICE);
      if (am == null) return;
      JSONArray arr = Store.automations(c);
      for (int i = 0; i < arr.length(); i++) {
        JSONObject a = arr.optJSONObject(i);
        if (a == null || !"time".equals(a.optString("trigger")))
          continue;
        PendingIntent pi = alarmIntent(c, a.optString("id"));
        if (!a.optBoolean("enabled", true)
            || Store.masterPaused(c)) { am.cancel(pi); continue; }
        long at = nextOccurrence(a.optInt("hour", 8),
            a.optInt("minute", 0));
        try {
          am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pi);
        } catch (Exception e) {
          am.set(AlarmManager.RTC_WAKEUP, at, pi);
        }
      }
    } catch (Exception ignored) {}
  }
  static PendingIntent alarmIntent(Context c, String id) {
    Intent it = new Intent(c, AlarmReceiver.class)
        .setAction("com.musebridge.noroot.AUTOMATION_FIRE")
        .putExtra("automationId", id);
    return PendingIntent.getBroadcast(c,
        7100 + Math.abs(id.hashCode() % 400), it,
        PendingIntent.FLAG_UPDATE_CURRENT
            | PendingIntent.FLAG_IMMUTABLE);
  }
  static long nextOccurrence(int hour, int minute) {
    Calendar cal = Calendar.getInstance();
    cal.set(Calendar.HOUR_OF_DAY, hour);
    cal.set(Calendar.MINUTE, minute);
    cal.set(Calendar.SECOND, 0);
    cal.set(Calendar.MILLISECOND, 0);
    if (cal.getTimeInMillis() <= System.currentTimeMillis())
      cal.add(Calendar.DAY_OF_YEAR, 1);
    return cal.getTimeInMillis();
  }
  public static class AlarmReceiver extends BroadcastReceiver {
    public void onReceive(Context c, Intent i) {
      String id = i == null ? "" : i.getStringExtra("automationId");
      if (id == null) id = "";
      JSONArray arr = Store.automations(c);
      for (int k = 0; k < arr.length(); k++) {
        JSONObject a = arr.optJSONObject(k);
        if (a != null && id.equals(a.optString("id"))) {
          fireTimeOnce(c, a);
          break;
        }
      }
      scheduleAlarms(c); // arm tomorrow
    }
  }
  static void tickTime(Context c) {
    if (Store.masterPaused(c)) return;
    Calendar now = Calendar.getInstance();
    JSONArray arr = Store.automations(c);
    for (int i = 0; i < arr.length(); i++) {
      JSONObject a = arr.optJSONObject(i);
      if (a == null || !a.optBoolean("enabled", true)) continue;
      if (!"time".equals(a.optString("trigger"))) continue;
      if (a.optInt("hour", -1) != now.get(Calendar.HOUR_OF_DAY)) continue;
      if (a.optInt("minute", -1) != now.get(Calendar.MINUTE)) continue;
      fireTimeOnce(c, a);
    }
  }
  /** Per-id per-day dedup: each automation fires at most once a
   *  day, and one firing never suppresses another automation. */
  static synchronized void fireTimeOnce(Context c, JSONObject a) {
    if (Store.masterPaused(c) || !a.optBoolean("enabled", true)) return;
    Calendar now = Calendar.getInstance();
    String key = "fired_" + a.optString("id");
    String day = now.get(Calendar.YEAR) + "-"
        + now.get(Calendar.DAY_OF_YEAR);
    SharedPreferences sp = c.getSharedPreferences("automation", 0);
    if (day.equals(sp.getString(key, ""))) return;
    sp.edit().putString(key, day).apply();
    run(c, a);
  }
  public static void onNotification(Context c, String pkg,
      String title, String text) {
    if (Store.masterPaused(c)) return;
    if (pkg != null && pkg.equals(c.getPackageName())) return;
    JSONArray arr = Store.automations(c);
    SharedPreferences sp = c.getSharedPreferences("automation", 0);
    long now = System.currentTimeMillis();
    for (int i = 0; i < arr.length(); i++) {
      JSONObject a = arr.optJSONObject(i);
      if (a == null || !a.optBoolean("enabled", true)) continue;
      if (!"notification".equals(a.optString("trigger"))) continue;
      String wantPkg = a.optString("package", "");
      if (!wantPkg.isEmpty() && !wantPkg.equals(pkg)) continue;
      String kw = a.optString("keyword", "");
      if (!kw.isEmpty() && !(title + " " + text).contains(kw)) continue;
      String key = "cool_" + a.optString("id");
      if (now - sp.getLong(key, 0) < NOTIFY_COOLDOWN_MS) continue;
      sp.edit().putLong(key, now).apply();
      run(c, a);
    }
  }
  static void run(Context c, JSONObject a) {
    String name = a.optString("name", "自动化");
    String text = a.optString("text", "");
    String outcome = "已触发";
    if ("open_app".equals(a.optString("action"))) {
      String pkg = a.optString("openPackage", "");
      boolean opened = false;
      try {
        Intent it = c.getPackageManager()
            .getLaunchIntentForPackage(pkg);
        if (it != null) {
          it.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
          c.startActivity(it);
          opened = true;
        }
      } catch (Exception ignored) {}
      outcome = opened ? "已打开应用"
          : "没打开应用（可能没装或没有启动入口）";
    }
    try {
      NotificationManager nm = (NotificationManager)
          c.getSystemService(Context.NOTIFICATION_SERVICE);
      if (Build.VERSION.SDK_INT >= 26)
        nm.createNotificationChannel(new NotificationChannel(
            "automation", "自动化", NotificationManager.IMPORTANCE_HIGH));
      Notification n = new Notification.Builder(c, "automation")
          .setContentTitle(name)
          .setContentText(text.isEmpty() ? outcome
              : text + " · " + outcome)
          .setSmallIcon(android.R.drawable.stat_sys_warning)
          .setAutoCancel(true).build();
      nm.notify(7000 + Math.abs(a.optString("id").hashCode() % 500), n);
    } catch (Exception ignored) {}
    Store.audit(c, "自动化触发 " + name + "（" + outcome + "）");
  }
}
