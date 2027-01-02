package com.musebridge.noroot;
import android.content.*;
import com.jcraft.jsch.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;

/** Free fixed fallback relay (v1.9.47): Serveo custom subdomain,
 *  zero account. Deterministic name mb-<seed hash>.serveo.net,
 *  only dialed when every random front is unhealthy; published
 *  only after a real HTTP /health check passes. Boundary: name is
 *  first-come (not reserved), free tier shows an interstitial to
 *  browsers, service is best-effort. Not absolute stability. */
public class ServeoFallback {
  static volatile Session session;
  static volatile boolean running;
  static volatile boolean published;
  static volatile long lastOkAt;
  public static boolean isRunning() { return running; }
  public static boolean isPublished() { return published; }
  public static long lastOkAt() { return lastOkAt; }
  /** Pause/stop: really disconnect the SSH session and unpublish. */
  public static synchronized void stop() {
    published = false;
    AppRelay.unpublishFallback();
    try { if (session != null) session.disconnect(); }
    catch (Exception ignored) {}
    session = null;
    running = false;
  }
  public static String fixedName(Context c) {
    try {
      String seed = Store.fixedSeed(c) + ":serveo";
      byte[] d = MessageDigest.getInstance("SHA-256")
          .digest(seed.getBytes(StandardCharsets.UTF_8));
      StringBuilder hex = new StringBuilder();
      for (byte x : d) hex.append(String.format("%02x", x));
      return "mb-" + hex.substring(0, 20);
    } catch (Exception e) { return ""; }
  }
  public static String fixedUrl(Context c) {
    String n = fixedName(c);
    return n.isEmpty() ? "" : "https://" + n + ".serveo.net";
  }
  public static synchronized void ensure(Context c, int localPort) {
    if (running || localPort <= 0 || Store.masterPaused(c)) return;
    running = true;
    new Thread(() -> {
      try {
        JSch jsch = new JSch();
        Session s = jsch.getSession("serveo", "serveo.net", 22);
        s.setConfig("StrictHostKeyChecking", "no");
        s.setConfig("PreferredAuthentications", "publickey,password");
        s.connect(20000);
        s.setPortForwardingR(fixedName(c), 80, "127.0.0.1", localPort);
        session = s;
        // Publish only after /health proves OUR service answers at
        // that name (probeHealth checks the service field): a
        // squatter holding the first-come name never gets published.
        for (int i = 0; i < 6; i++) {
          Thread.sleep(3000);
          if (Store.masterPaused(c)) break;
          if (AppRelay.probeHealth(fixedUrl(c)) >= 0) {
            published = true;
            lastOkAt = System.currentTimeMillis();
            AppRelay.publishFallback(fixedUrl(c));
            break;
          }
        }
        while (s.isConnected()) Thread.sleep(10000);
      } catch (Exception ignored) {
      } finally {
        running = false;
        published = false;
        AppRelay.unpublishFallback();
        try { if (session != null) session.disconnect(); }
        catch (Exception ignored) {}
        session = null;
      }
    }).start();
  }
}
