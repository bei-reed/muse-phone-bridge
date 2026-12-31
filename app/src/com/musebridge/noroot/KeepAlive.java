package com.musebridge.noroot;
import android.app.*;
import android.content.*;
import android.net.Uri;
import android.net.wifi.WifiManager;
import android.os.*;

/** 后台保活最高档: partial wake lock + wifi lock held by the
 *  foreground service, battery-whitelist / autostart / background
 *  settings entries with truthful status (autostart state cannot be
 *  read back on HyperOS, so it is shown as tap-to-open, never faked). */
public class KeepAlive {
  static PowerManager.WakeLock wake;
  static WifiManager.WifiLock wifi;
  public static synchronized void acquire(Context c) {
    try {
      if (wake == null) {
        PowerManager pm = (PowerManager)
            c.getSystemService(Context.POWER_SERVICE);
        wake = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK,
            "musebridge:keepalive");
        wake.setReferenceCounted(false);
      }
      if (!wake.isHeld()) wake.acquire();
    } catch (Exception ignored) {}
    try {
      if (wifi == null) {
        WifiManager wm = (WifiManager) c.getApplicationContext()
            .getSystemService(Context.WIFI_SERVICE);
        int mode = Build.VERSION.SDK_INT >= 29
            ? WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            : WifiManager.WIFI_MODE_FULL_HIGH_PERF;
        wifi = wm.createWifiLock(mode, "musebridge:keepalive");
        wifi.setReferenceCounted(false);
      }
      if (!wifi.isHeld()) wifi.acquire();
    } catch (Exception ignored) {}
  }
  public static synchronized void release() {
    try { if (wake != null && wake.isHeld()) wake.release(); }
    catch (Exception ignored) {}
    try { if (wifi != null && wifi.isHeld()) wifi.release(); }
    catch (Exception ignored) {}
  }
  public static boolean wakeHeld() {
    return wake != null && wake.isHeld();
  }
  public static boolean batteryWhitelisted(Context c) {
    try {
      PowerManager pm = (PowerManager)
          c.getSystemService(Context.POWER_SERVICE);
      return pm != null
          && pm.isIgnoringBatteryOptimizations(c.getPackageName());
    } catch (Exception e) { return false; }
  }
  public static void requestBatteryWhitelist(Context c) {
    try {
      c.startActivity(new Intent(
          android.provider.Settings
              .ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
          Uri.parse("package:" + c.getPackageName())));
    } catch (Exception e) {
      try {
        c.startActivity(new Intent(android.provider.Settings
            .ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
      } catch (Exception ignored) {}
    }
  }
  /** HyperOS/MIUI autostart management; falls back to app details. */
  public static void openAutostart(Context c) {
    String[][] targets = {
        {"com.miui.securitycenter",
         "com.miui.permcenter.autostart.AutoStartManagementActivity"},
        {"com.miui.securitycenter",
         "com.miui.appmanager.ApplicationsDetailsActivity"}};
    for (String[] t : targets) {
      try {
        Intent i = new Intent();
        i.setComponent(new ComponentName(t[0], t[1]));
        i.putExtra("package_name", c.getPackageName());
        c.startActivity(i);
        return;
      } catch (Exception ignored) {}
    }
    openAppDetails(c);
  }
  /** Background-run / lock-screen keepalive lives in the app battery
   *  page on HyperOS; open app details as the universal entry. */
  public static void openBackgroundSettings(Context c) {
    openAppDetails(c);
  }
  public static void openAppDetails(Context c) {
    try {
      c.startActivity(new Intent(
          android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
          Uri.parse("package:" + c.getPackageName())));
    } catch (Exception ignored) {}
  }
  /** App standby bucket truth: 10=ACTIVE (highest) .. 50=RESTRICTED. */
  public static String standbyText(Context c) {
    try {
      android.app.usage.UsageStatsManager usm =
          (android.app.usage.UsageStatsManager)
              c.getSystemService(Context.USAGE_STATS_SERVICE);
      int b = usm.getAppStandbyBucket();
      String name = b <= 10 ? "活跃（最高）" : b <= 20 ? "工作集"
          : b <= 30 ? "常用" : b <= 40 ? "不常用" : "受限";
      return name + "（" + b + "）";
    } catch (Exception e) { return "未知"; }
  }
}
