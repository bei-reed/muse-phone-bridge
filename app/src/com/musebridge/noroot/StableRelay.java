package com.musebridge.noroot;
// MPB-WATERMARK-7f3a9c1e-doujie keep-on-edit; Muse Phone Bridge original code, GPL-3.0.
import android.content.*;
import org.json.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.*;
import java.util.concurrent.*;

/** Stable channel legs (v1.9.50, real): the phone registers its
 *  existing room on the owner's own relay (Cloudflare Worker /
 *  Tailscale-hosted relay program) by presenting SHA-256 hashes of
 *  the room tokens, then long-polls that room and posts results —
 *  the same submit/result wire shape the client already speaks, so
 *  a stable address in the pairing relays list really carries
 *  commands, preferred only while its poll leg is live. Hashes are
 *  not usable as tokens (the relay hashes what it receives).
 *  Tailscale http://100.x cleartext is spoken over a raw socket so
 *  the app-wide cleartext ban stays on for everything else. */
public class StableRelay {
  static volatile Context appCtx;
  static volatile int generation;
  static final Map<String, long[]> state =
      new ConcurrentHashMap<>(); // url -> {lastOkMs, lastErrMs}
  static final Map<String, String> errText = new ConcurrentHashMap<>();
  static final Set<String> loops = ConcurrentHashMap.newKeySet();
  static final Set<Object> activeConns =
      Collections.newSetFromMap(new ConcurrentHashMap<>());
  static final Map<String, String> doneResults =
      Collections.synchronizedMap(new LinkedHashMap<String, String>());

  /** Validate + normalize a stable address. kind: cf|tl.
   *  Returns normalized url or "" when invalid. */
  public static String validate(String kind, String raw) {
    if (raw == null) return "";
    String u = raw.trim().replaceAll("/+$", "");
    if (u.isEmpty()) return "";
    try {
      URL url = new URL(u);
      String proto = url.getProtocol().toLowerCase(Locale.US);
      String host = url.getHost() == null ? ""
          : url.getHost().toLowerCase(Locale.US);
      if (host.isEmpty() || url.getUserInfo() != null
          || url.getQuery() != null || url.getRef() != null) return "";
      String path = url.getPath();
      if (path != null && !path.isEmpty() && !"/".equals(path)) return "";
      int port = url.getPort();
      if (port != -1 && (port < 1 || port > 65535)) return "";
      if ("cf".equals(kind)) {
        if (!"https".equals(proto)) return "";
        if (!host.contains(".") || host.startsWith(".")
            || host.endsWith(".")) return "";
      } else {
        if (!"http".equals(proto) && !"https".equals(proto)) return "";
        if (!isTailnetOrLan(host)) return "";
      }
      return proto + "://" + host + (port == -1 ? "" : ":" + port);
    } catch (Exception e) { return ""; }
  }
  static boolean isTailnetOrLan(String host) {
    if (host.endsWith(".ts.net")) return true;
    String[] p = host.split("\\.");
    if (p.length != 4) return false;
    try {
      int a = Integer.parseInt(p[0]), b = Integer.parseInt(p[1]);
      for (String x : p) {
        int v = Integer.parseInt(x);
        if (v < 0 || v > 255) return false;
      }
      return (a == 100 && b >= 64 && b <= 127) // CGNAT / Tailscale
          || a == 10 || (a == 172 && b >= 16 && b <= 31)
          || (a == 192 && b == 168);
    } catch (Exception e) { return false; }
  }
  public static boolean isLive(String url) {
    long[] s = state.get(url);
    return s != null && s[0] > 0
        && System.currentTimeMillis() - s[0] < 70_000;
  }
  public static String statusText(String url) {
    long[] s = state.get(url);
    if (isLive(url)) return "live";
    if (s != null && s[1] > 0) return "error";
    return "unknown";
  }
  public static String errorText(String url) {
    return errText.getOrDefault(url, "");
  }
  static String sha256Hex(String s) throws Exception {
    byte[] d = MessageDigest.getInstance("SHA-256")
        .digest(s.getBytes(StandardCharsets.UTF_8));
    StringBuilder hex = new StringBuilder();
    for (byte x : d) hex.append(String.format("%02x", x));
    return hex.toString();
  }
  static void markOk(String url) {
    long[] s = state.computeIfAbsent(url, k -> new long[2]);
    s[0] = System.currentTimeMillis();
    errText.remove(url);
  }
  static void markErr(String url, String msg) {
    long[] s = state.computeIfAbsent(url, k -> new long[2]);
    s[1] = System.currentTimeMillis();
    errText.put(url, msg == null ? "" : msg);
  }

  public static synchronized void start(Context c) {
    appCtx = c.getApplicationContext();
    if (Store.masterPaused(c)) return;
    AppRelay.ensureRoom(appCtx);
    for (String url : AppRelay.stableFrontUrls(appCtx)) {
      String key = url + "|" + Store.roomId(appCtx);
      if (!loops.add(key)) continue;
      final int gen = generation;
      Thread t = new Thread(() -> pollLoop(url, key, gen),
          "stable-relay");
      t.setDaemon(true); t.start();
    }
  }
  public static synchronized void stopAll() {
    generation++;
    loops.clear();
    for (Object o : new ArrayList<>(activeConns)) {
      try {
        if (o instanceof HttpURLConnection)
          ((HttpURLConnection) o).disconnect();
        else if (o instanceof Socket) ((Socket) o).close();
      } catch (Exception ignored) {}
    }
    activeConns.clear();
    state.clear(); errText.clear();
  }
  static boolean alive(String url, int gen) {
    return gen == generation && appCtx != null
        && !Store.masterPaused(appCtx)
        && AppRelay.stableFrontUrls(appCtx).contains(url);
  }
  static void pollLoop(String url, String key, int gen) {
    long backoff = 2000;
    try {
      while (alive(url, gen)) {
        try {
          register(appCtx, url);
          markOk(url);
          backoff = 2000;
          while (alive(url, gen)) {
            Resp r = http("GET", url + "/v1/rooms/"
                + Store.roomId(appCtx) + "/poll", null,
                Store.phoneToken(appCtx), 8000, 35000);
            if (r.code == 204) { markOk(url); continue; }
            if (r.code == 404 || r.code == 401) break; // re-register
            if (r.code != 200) throw new IOException("HTTP " + r.code);
            markOk(url);
            JSONObject env = new JSONObject(r.body);
            String reqId = env.optString("reqId");
            String kind = env.optString("kind");
            JSONObject payload = env.optJSONObject("payload");
            if (reqId.isEmpty() || payload == null) continue;
            String cached;
            synchronized (doneResults) { cached = doneResults.get(reqId); }
            JSONObject result;
            if (cached != null) result = new JSONObject(cached);
            else {
              result = BridgeService.handleEnvelope(appCtx, kind, payload);
              synchronized (doneResults) {
                doneResults.put(reqId, result.toString());
                while (doneResults.size() > 100)
                  doneResults.remove(doneResults.keySet().iterator().next());
              }
            }
            JSONObject post = new JSONObject();
            post.put("reqId", reqId); post.put("result", result);
            Resp pr = http("POST", url + "/v1/rooms/"
                + Store.roomId(appCtx) + "/result", post.toString(),
                Store.phoneToken(appCtx), 8000, 20000);
            if (pr.code == 404 || pr.code == 401) break;
            if (pr.code >= 400)
              throw new IOException("result HTTP " + pr.code);
            markOk(url);
          }
        } catch (Exception e) {
          if (!alive(url, gen)) return;
          markErr(url, String.valueOf(e.getMessage()));
          try { Thread.sleep(backoff); } catch (Exception x) { return; }
          backoff = Math.min(60000, backoff * 2);
        }
      }
    } finally { loops.remove(key); }
  }
  /** Register this phone's room (token hashes only) on the relay. */
  public static void register(Context c, String url) throws Exception {
    AppRelay.ensureRoom(c);
    JSONObject body = new JSONObject();
    body.put("phoneTokenHash", sha256Hex(Store.phoneToken(c)));
    body.put("clientTokenHash", sha256Hex(Store.clientToken(c)));
    Resp r = http("POST", url + "/v1/rooms/" + Store.roomId(c)
        + "/register", body.toString(), Store.phoneToken(c),
        8000, 15000);
    if (r.code != 200)
      throw new IOException("register HTTP " + r.code + " "
          + r.body.substring(0, Math.min(120, r.body.length())));
    JSONObject o = new JSONObject(r.body);
    if (!o.optBoolean("ok")) throw new IOException("register refused");
  }
  /** Real check: health must name our relay service AND the room
   *  interface must accept registration. Returns {ok, detail}. */
  public static String[] probe(Context c, String kind, String raw) {
    String url = validate(kind, raw);
    if (url.isEmpty()) return new String[]{"0", "invalid"};
    try {
      Resp h = http("GET", url + "/health", null, null, 5000, 8000);
      if (h.code != 200) return new String[]{"0", "health_http_" + h.code};
      JSONObject hj = new JSONObject(h.body);
      String svc = hj.optString("service");
      if (!hj.optBoolean("ok") || !svc.startsWith("muse-bridge"))
        return new String[]{"0", "not_our_relay"};
      register(c, url);
      markOk(url);
      start(c);
      return new String[]{"1", url};
    } catch (Exception e) {
      markErr(url, String.valueOf(e.getMessage()));
      return new String[]{"0", String.valueOf(e.getMessage())};
    }
  }

  static class Resp { int code; String body = ""; }
  /** HTTP(S) JSON call; http:// goes over a raw socket (TL LAN). */
  static Resp http(String method, String urlText, String body,
      String bearer, int connectMs, int readMs) throws Exception {
    URL url = new URL(urlText);
    if ("https".equals(url.getProtocol())) {
      HttpURLConnection conn =
          (HttpURLConnection) url.openConnection();
      activeConns.add(conn);
      try {
        conn.setRequestMethod(method);
        conn.setConnectTimeout(connectMs);
        conn.setReadTimeout(readMs);
        conn.setRequestProperty("Content-Type", "application/json");
        conn.setRequestProperty("Connection", "close");
        conn.setRequestProperty("User-Agent", "muse-bridge-stable");
        if (bearer != null && !bearer.isEmpty())
          conn.setRequestProperty("Authorization", "Bearer " + bearer);
        if (body != null) {
          conn.setDoOutput(true);
          try (OutputStream os = conn.getOutputStream()) {
            os.write(body.getBytes(StandardCharsets.UTF_8));
          }
        }
        Resp r = new Resp();
        r.code = conn.getResponseCode();
        InputStream in = r.code >= 400 ? conn.getErrorStream()
            : conn.getInputStream();
        r.body = in == null ? "" : BridgeService.readAll(in);
        return r;
      } finally {
        activeConns.remove(conn);
        conn.disconnect();
      }
    }
    int port = url.getPort() == -1 ? 80 : url.getPort();
    Socket s = new Socket();
    activeConns.add(s);
    try {
      s.connect(new InetSocketAddress(url.getHost(), port), connectMs);
      s.setSoTimeout(readMs);
      String path = url.getPath()
          + (url.getQuery() == null ? "" : "?" + url.getQuery());
      byte[] payload = body == null ? new byte[0]
          : body.getBytes(StandardCharsets.UTF_8);
      StringBuilder head = new StringBuilder();
      head.append(method).append(' ').append(path).append(" HTTP/1.1\r\n");
      head.append("Host: ").append(url.getHost()).append(':')
          .append(port).append("\r\n");
      head.append("Content-Type: application/json\r\n");
      head.append("User-Agent: muse-bridge-stable\r\n");
      head.append("Connection: close\r\n");
      if (bearer != null && !bearer.isEmpty())
        head.append("Authorization: Bearer ").append(bearer).append("\r\n");
      head.append("Content-Length: ").append(payload.length)
          .append("\r\n\r\n");
      OutputStream os = s.getOutputStream();
      os.write(head.toString().getBytes(StandardCharsets.UTF_8));
      os.write(payload); os.flush();
      InputStream in = s.getInputStream();
      ByteArrayOutputStream raw = new ByteArrayOutputStream();
      byte[] buf = new byte[16384]; int n;
      while ((n = in.read(buf)) > 0) raw.write(buf, 0, n);
      String text = raw.toString("UTF-8");
      int split = text.indexOf("\r\n\r\n");
      Resp r = new Resp();
      String first = split < 0 ? text : text.substring(0, split);
      String[] parts = first.split(" ");
      r.code = parts.length > 1 ? Integer.parseInt(parts[1]) : 0;
      String rest = split < 0 ? "" : text.substring(split + 4);
      if (first.toLowerCase(Locale.US).contains("transfer-encoding: chunked"))
        rest = dechunk(rest);
      r.body = rest;
      return r;
    } finally {
      activeConns.remove(s);
      try { s.close(); } catch (Exception ignored) {}
    }
  }
  static String dechunk(String s) {
    StringBuilder out = new StringBuilder();
    int i = 0;
    while (i < s.length()) {
      int eol = s.indexOf("\r\n", i);
      if (eol < 0) break;
      int len;
      try { len = Integer.parseInt(s.substring(i, eol).trim(), 16); }
      catch (Exception e) { break; }
      if (len == 0) break;
      out.append(s, eol + 2, Math.min(s.length(), eol + 2 + len));
      i = eol + 2 + len + 2;
    }
    return out.toString();
  }
}
