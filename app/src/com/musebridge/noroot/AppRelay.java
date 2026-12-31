package com.musebridge.noroot;
import android.content.*;
import android.util.Base64;
import org.json.*;
import java.io.*;
import java.net.*;
import java.nio.charset.StandardCharsets;
import java.security.*;
import java.util.*;
import java.util.concurrent.*;
import javax.net.ssl.*;

/** App-generated relay (v1.9.20): the phone itself hosts the relay room
 *  and dials OUT through zero-account random tunnels. Four front slots
 *  run in parallel (Tunnelmole x2 + localtunnel x2) so one provider or
 *  one front dying never drops the room to a single address: the
 *  supervisor probes every front's public /health every 15s in
 *  parallel, rotates only the dead slot (the survivors keep serving
 *  and the paired Muse syncs the new list via /fronts), pre-rotates
 *  fronts older than 50 minutes one at a time, and a manual switch
 *  rotates all slots in parallel, first new front wins. The user's
 *  Muse only connects to the address inside the one-step pairing
 *  text; it never generates a relay. Only every front dying at once
 *  (or the app process being killed for good) needs re-pair. */
public class AppRelay {
  static final ExecutorService pool = Executors.newCachedThreadPool();
  static volatile boolean started;
  static volatile int localPort;
  static volatile Context appCtx;
  // front provider -> public https url
  static final Map<String, String> fronts =
      Collections.synchronizedMap(new LinkedHashMap<String, String>());
  static final Map<String, Long> frontSince =
      Collections.synchronizedMap(new HashMap<String, Long>());
  static volatile String lastSwitchText = "";
  static volatile long lastSwitchAt;
  static volatile String statusText = "正在连接…";
  // Four parallel front slots over two zero-account providers.
  static final String[] SLOTS =
      {"tunnelmole-1", "tunnelmole-2", "localtunnel-1", "localtunnel-2"};
  static final long HEALTH_EVERY_MS = 15_000;
  static final long PRE_ROTATE_AGE_MS = 50 * 60_000L;
  static String providerOf(String slot) {
    return slot.startsWith("tunnelmole") ? "tunnelmole" : "localtunnel";
  }
  static String providerLabel(String provider) {
    return "tunnelmole".equals(provider) ? "Tunnelmole" : "localtunnel";
  }
  // slot -> last health truth {ok, latencyMs, consecutiveFails}
  static final Map<String, long[]> health =
      Collections.synchronizedMap(new HashMap<String, long[]>());
  static final Map<String, Long> lastRotateAt =
      Collections.synchronizedMap(new HashMap<String, Long>());
  static volatile long lastHealthAt;
  static volatile long nextHealthAt;
  static volatile long lastDetectAt;
  static volatile long switchStartedAt;
  static volatile long switchFirstNewMs = -1;
  // reqId -> result JSONObject (submit/result mailbox)
  static final Map<String, JSONObject> results =
      Collections.synchronizedMap(new LinkedHashMap<String, JSONObject>());
  static final Object resultLock = new Object();
  static final Set<String> inflight =
      Collections.synchronizedSet(new HashSet<String>());

  public static synchronized void start(Context c) {
    appCtx = c.getApplicationContext();
    if (started) return;
    started = true;
    ensureRoom(appCtx);
    pool.execute(AppRelay::serveLocal);
    for (int i = 0; i < SLOTS.length; i++) {
      final String slot = SLOTS[i];
      final long delay = i * 2500L; // stagger: no allocation thundering herd
      pool.execute(() -> {
        try { Thread.sleep(delay); } catch (Exception e) { return; }
        tunnelLoop(slot, genOf(slot));
      });
    }
    pool.execute(AppRelay::supervise);
  }

  /** Room + tokens are minted locally by the app; no server creates
   *  them. Existing paired room is kept across tunnel rotations. */
  public static synchronized void ensureRoom(Context c) {
    if (Store.roomId(c).isEmpty() || Store.phoneToken(c).isEmpty()
        || Store.clientToken(c).isEmpty()) {
      Store.setRoom(c, Store.randomHex(16), Store.randomHex(32),
          Store.randomHex(32));
    }
  }
  public static synchronized void freshRoom(Context c) {
    Store.setRoom(c, Store.randomHex(16), Store.randomHex(32),
        Store.randomHex(32));
  }

  public static List<String> frontUrls() {
    synchronized (fronts) { return new ArrayList<>(fronts.values()); }
  }
  public static String providerNames() {
    Map<String, Integer> count = new LinkedHashMap<>();
    synchronized (fronts) {
      for (String k : fronts.keySet())
        count.merge(providerOf(k), 1, Integer::sum);
    }
    List<String> n = new ArrayList<>();
    for (Map.Entry<String, Integer> e : count.entrySet())
      n.add(providerLabel(e.getKey())
          + (e.getValue() > 1 ? "×" + e.getValue() : ""));
    return String.join(" + ", n);
  }
  /** Fronts whose last parallel health probe answered ok. */
  public static int healthyCount() {
    int n = 0;
    synchronized (fronts) {
      for (String slot : fronts.keySet()) {
        long[] h = health.get(slot);
        if (h != null && h[0] == 1) n++;
      }
    }
    return n;
  }
  /** Fronts whose last real HTTP probe answered ok, in slot order. */
  public static List<String> healthyFrontUrls() {
    List<String> out = new ArrayList<>();
    synchronized (fronts) {
      for (Map.Entry<String, String> e : fronts.entrySet()) {
        long[] h = health.get(e.getKey());
        if (h != null && h[0] == 1) out.add(e.getValue());
      }
    }
    return out;
  }
  /** All fronts, verified-healthy first: a prompt must never lead
   *  with a front already known dead when a live one exists. */
  public static List<String> orderedFrontUrls() {
    List<String> out = healthyFrontUrls();
    for (String u : frontUrls()) if (!out.contains(u)) out.add(u);
    return out;
  }
  /** ms until the oldest front hits the pre-rotate age, -1 if none. */
  public static long preRotateInMs() {
    long oldest = Long.MAX_VALUE;
    synchronized (fronts) {
      for (String slot : fronts.keySet()) {
        Long since = frontSince.get(slot);
        if (since != null) oldest = Math.min(oldest, since);
      }
    }
    if (oldest == Long.MAX_VALUE) return -1;
    return Math.max(0, oldest + PRE_ROTATE_AGE_MS
        - System.currentTimeMillis());
  }
  static void publishFronts() {
    List<String> urls = frontUrls();
    if (!urls.isEmpty())
      Store.setRelay(appCtx, String.join("\n", urls));
    JSONObject meta = new JSONObject();
    try {
      meta.put("autoSwitch", true);
      meta.put("providerName", providerNames());
      meta.put("channels", new JSONArray(new ArrayList<>(fronts.keySet())));
      meta.put("healthy", healthyCount());
      meta.put("lastHealthAt", lastHealthAt);
      meta.put("nextHealthAt", nextHealthAt);
      meta.put("preRotateInMs", preRotateInMs());
      meta.put("relays", new JSONArray(urls));
      if (lastSwitchAt > 0) {
        JSONObject ls = new JSONObject();
        ls.put("at", lastSwitchAt);
        ls.put("result", lastSwitchText);
        meta.put("lastSwitch", ls);
      }
      meta.put("note", "中继由 App 生成（在线 " + urls.size()
          + " 条前门并行保活，15 秒探活、失效只换那一条、"
          + "50 分钟提前续换；单条失效自动同步新地址，房间不丢）");
    } catch (Exception ignored) {}
    Store.setRelayMeta(appCtx, meta);
    statusText = urls.isEmpty() ? "正在连接…"
        : healthyCount() > 0 ? "连接正常" : "正在恢复连接…";
    BridgeService.refreshNotification(appCtx);
  }

  /** Prompt-first: return as soon as at least one front exists.
   *  An existing front is used immediately and a newly generated
   *  front is returned the moment it appears; /health verification
   *  is reported separately by the relay self-check and must never
   *  block minting the pairing prompt (a single live front whose
   *  public /health probe is slow or failing previously stalled
   *  prompt generation for the full timeout). Only when no front
   *  exists at all do we wait, up to timeoutMs, for one to appear. */
  public static List<String> awaitFronts(long timeoutMs) throws Exception {
    long deadline = System.currentTimeMillis() + timeoutMs;
    while (true) {
      List<String> urls = frontUrls();
      if (!urls.isEmpty()) return urls;
      if (System.currentTimeMillis() >= deadline) break;
      Thread.sleep(200);
    }
    throw new IOException("连接没建起来，检查手机网络后重试");
  }

  static final Map<String, Integer> gens =
      new java.util.concurrent.ConcurrentHashMap<>();
  static int genOf(String provider) { return gens.getOrDefault(provider, 0); }
  static boolean alive(String provider, int myGen) {
    return genOf(provider) == myGen;
  }
  /** Rotate one slot: the old front stays published until its
   *  replacement lands, so a paired Muse can always sync the new
   *  list via /fronts on a surviving front. Room/pairing kept. */
  static void rotateSlot(String slot, String reason) {
    int g = genOf(slot) + 1;
    gens.put(slot, g);
    lastRotateAt.put(slot, System.currentTimeMillis());
    Store.audit(appCtx, "中继前门轮换 " + slot + "（" + reason + "）");
    pool.execute(() -> tunnelLoop(slot, g));
  }
  /** Manual switch (v1.9.20 parallel race): rotate every slot at
   *  once instead of one-by-one with a 60s wait each; the first new
   *  front to land is the switch result, the rest keep filling in
   *  behind it. Old fronts stay published until replaced. */
  public static void switchNow() {
    switchStartedAt = System.currentTimeMillis();
    switchFirstNewMs = -1;
    lastSwitchAt = switchStartedAt;
    lastSwitchText = "正在切换连接…";
    final Map<String, String> before;
    synchronized (fronts) { before = new HashMap<>(fronts); }
    publishFronts();
    for (String slot : SLOTS) rotateSlot(slot, "手动切换");
    pool.execute(() -> {
      long deadline = switchStartedAt + 45_000;
      while (System.currentTimeMillis() < deadline) {
        int changed = 0;
        synchronized (fronts) {
          for (String slot : SLOTS) {
            String now = fronts.get(slot);
            if (now != null && !now.equals(before.get(slot))) changed++;
          }
        }
        if (changed > 0 && switchFirstNewMs < 0) {
          switchFirstNewMs = System.currentTimeMillis() - switchStartedAt;
          lastSwitchAt = System.currentTimeMillis();
          lastSwitchText = "连接已切换";
          publishFronts();
        }
        if (changed >= SLOTS.length) break;
        try { Thread.sleep(250); } catch (Exception e) { return; }
      }
      if (switchFirstNewMs < 0) {
        lastSwitchAt = System.currentTimeMillis();
        lastSwitchText = "还没换好，原来的连接继续用，后台还会重试";
        publishFronts();
      }
    });
  }

  /** Regenerate every front and wait until at least one NEW front
   *  is verified by a real HTTP /health request (v1.9.32, the
   *  pairing-page one-tap regenerate). Returns verified new fronts
   *  (healthy first, then other new fronts still filling in), or an
   *  empty list when nothing new verified within timeoutMs: the
   *  caller must then say so plainly and must not copy a prompt
   *  carrying unverified addresses. Room/pairing are kept, so an
   *  already-paired Muse only needs the new addresses (resume
   *  prompt), never a re-pair. Blocking: call off the UI thread. */
  public static List<String> regenerateVerified(long timeoutMs) {
    final java.util.Set<String> before =
        new java.util.HashSet<>(frontUrls());
    switchStartedAt = System.currentTimeMillis();
    switchFirstNewMs = -1;
    lastSwitchAt = switchStartedAt;
    lastSwitchText = "正在重新生成连接…";
    publishFronts();
    for (String slot : SLOTS) rotateSlot(slot, "重新生成");
    long deadline = System.currentTimeMillis() + timeoutMs;
    java.util.Set<String> verified = new java.util.LinkedHashSet<>();
    while (System.currentTimeMillis() < deadline) {
      List<String> fresh = new ArrayList<>();
      for (String u : frontUrls())
        if (!before.contains(u)) fresh.add(u);
      for (String u : fresh) {
        if (verified.contains(u)) continue;
        if ("1".equals(probeOne(u)[0])) verified.add(u);
      }
      // One verified new front is enough to mint/copy; give the
      // rest a short grace so the prompt carries more than one.
      if (!verified.isEmpty()) {
        long graceEnd = System.currentTimeMillis() + 4000;
        while (System.currentTimeMillis() < graceEnd
            && System.currentTimeMillis() < deadline) {
          boolean added = false;
          for (String u : frontUrls()) {
            if (before.contains(u) || verified.contains(u)) continue;
            if ("1".equals(probeOne(u)[0])) {
              verified.add(u); added = true;
            }
          }
          if (verified.size() >= SLOTS.length) break;
          if (!added) {
            try { Thread.sleep(600); }
            catch (Exception e) { break; }
          }
        }
        break;
      }
      try { Thread.sleep(500); } catch (Exception e) { break; }
    }
    if (verified.isEmpty()) {
      lastSwitchAt = System.currentTimeMillis();
      lastSwitchText = "还没生成好，原来的连接继续用，后台还会重试";
      publishFronts();
      return new ArrayList<>();
    }
    switchFirstNewMs = System.currentTimeMillis() - switchStartedAt;
    lastSwitchAt = System.currentTimeMillis();
    lastSwitchText = "连接已重新生成";
    // Refresh shared health truth for every slot, then order the
    // result verified-first with other new fronts behind.
    probeAll();
    // Only verified addresses go into the copied prompt: an
    // unverified tail address that answers empty to the other
    // Muse would poison its first attempts. Remaining fronts
    // still fill in behind and sync via /fronts.
    publishFronts();
    return new ArrayList<>(verified);
  }

  /** One real HTTP probe of a front's public /health. Returns
   *  {ok "1"/"0", kind, plainErr, ms}. Kinds: ok, unregistered
   *  (tunnel service 404: name not registered), empty (accepted
   *  then closed, no HTTP response), http, timeout, dns, tls,
   *  connect. A tunnel process merely being alive never counts. */
  static String[] probeOne(String url) {
    long t0 = System.currentTimeMillis();
    HttpURLConnection c = null;
    try {
      c = (HttpURLConnection)
          new URL(url + "/health").openConnection();
      c.setConnectTimeout(3000); c.setReadTimeout(4000);
      c.setRequestProperty("User-Agent", "muse-bridge-relay-check");
      c.setRequestProperty("Connection", "close");
      int code = c.getResponseCode();
      java.io.InputStream in =
          code >= 400 ? c.getErrorStream() : c.getInputStream();
      String text = in == null ? "" : BridgeService.readAll(in);
      boolean ok = code == 200 && !text.isEmpty()
          && new JSONObject(text).optBoolean("ok");
      long ms = System.currentTimeMillis() - t0;
      if (ok) return new String[]{"1", "ok", "", String.valueOf(ms)};
      if (code == 404 && text.toLowerCase(Locale.US)
          .contains("no matching"))
        return new String[]{"0", "unregistered", "连接已失效",
            String.valueOf(ms)};
      if (text.isEmpty())
        return new String[]{"0", "empty", "连接已失效",
            String.valueOf(ms)};
      return new String[]{"0", "http", "连接已失效",
          String.valueOf(ms)};
    } catch (Exception ex) {
      String m = String.valueOf(ex);
      String kind = m.contains("UnknownHost") ? "dns"
          : m.contains("SSL") || m.contains("Certificate") ? "tls"
          : m.contains("timed out") || m.contains("Timeout")
              ? "timeout"
          : m.contains("EOF") || m.contains("Connection reset")
              || m.contains("closed") || m.contains("empty")
              ? "empty" : "connect";
      return new String[]{"0", kind, "暂时连不上",
          String.valueOf(System.currentTimeMillis() - t0)};
    } finally {
      if (c != null) c.disconnect();
    }
  }

  /** Parallel health probe of every published front (public /health,
   *  short timeouts). Returns rows {slot, providerLabel, url, ok,
   *  latencyMs, error}. Updates the shared health truth. */
  public static List<String[]> probeAll() {
    final Map<String, String> snap;
    synchronized (fronts) { snap = new LinkedHashMap<>(fronts); }
    List<String[]> rows = Collections.synchronizedList(new ArrayList<>());
    List<Thread> ts = new ArrayList<>();
    for (Map.Entry<String, String> e : snap.entrySet()) {
      Thread t = new Thread(() -> {
        String slot = e.getKey(), url = e.getValue();
        String[] r = probeOne(url);
        boolean ok = "1".equals(r[0]);
        long[] h = health.get(slot);
        long fails = ok ? 0 : (h == null ? 1 : h[2] + 1);
        health.put(slot, new long[]{ok ? 1 : 0,
            Long.parseLong(r[3]), fails});
        rows.add(new String[]{slot, providerLabel(providerOf(slot)), url,
            r[0], r[3], r[2], r[1]});
      });
      t.setDaemon(true); t.start(); ts.add(t);
    }
    for (Thread t : ts) {
      try { t.join(6000); } catch (Exception ignored) {}
    }
    lastHealthAt = System.currentTimeMillis();
    nextHealthAt = lastHealthAt + HEALTH_EVERY_MS;
    rows.sort(Comparator.comparing(r -> r[0]));
    return rows;
  }

  /** Supervisor: 15s parallel health, rotate only dead slots,
   *  pre-rotate aged fronts one at a time. A front whose public
   *  /health keeps failing while a sibling answers is dead weight:
   *  rotate it alone. When nothing answers (phone network down)
   *  do not churn every slot; tunnel loops retry on their own. */
  static void supervise() {
    long lastProactive = 0;
    while (true) {
      try { Thread.sleep(HEALTH_EVERY_MS); } catch (Exception e) { return; }
      if (appCtx == null) continue;
      try {
        List<String[]> rows = probeAll();
        int okCount = 0;
        for (String[] r : rows) if ("1".equals(r[3])) okCount++;
        long now = System.currentTimeMillis();
        boolean rotatedThisRound = false;
        for (String[] r : rows) {
          if ("1".equals(r[3])) continue;
          // All-down: one slot per round, staggered, never a herd.
          if (okCount == 0 && rotatedThisRound) continue;
          long[] h = health.get(r[0]);
          long fails = h == null ? 0 : h[2];
          Long lr = lastRotateAt.get(r[0]);
          long lastRot = lr == null ? 0 : lr;
          String kind = r.length > 6 ? r[6] : "";
          if (RelayCheckPolicy.shouldRotateDefinitive(kind, fails,
                  lastRot, now)
              || RelayCheckPolicy.shouldRotateDead(fails, rows.size(),
                  okCount, lastRot, now)) {
            lastSwitchAt = now;
            lastSwitchText = "一条连接不通，正在自动更换";
            rotateSlot(r[0], "探活失败");
            publishFronts();
            rotatedThisRound = true;
          }
        }
        // Pre-rotate the oldest front before it can expire, only
        // while at least two healthy siblings keep serving.
        if (okCount >= 2) {
          String oldestSlot = null; long oldest = Long.MAX_VALUE;
          synchronized (fronts) {
            for (String slot : fronts.keySet()) {
              Long since = frontSince.get(slot);
              if (since != null && since < oldest) {
                oldest = since; oldestSlot = slot;
              }
            }
          }
          if (oldestSlot != null && RelayCheckPolicy.preRotateDue(
              now - oldest, PRE_ROTATE_AGE_MS, okCount,
              lastProactive, now)) {
            lastProactive = now;
            lastSwitchAt = now;
            lastSwitchText = "正在自动更新一条连接";
            rotateSlot(oldestSlot, "提前续换");
            publishFronts();
          }
        }
        publishFronts();
      } catch (Exception ignored) {}
    }
  }

  // ---------------- local HTTP room server ----------------
  static void serveLocal() {
    try {
      ServerSocket ss = new ServerSocket(0, 50,
          InetAddress.getByName("127.0.0.1"));
      localPort = ss.getLocalPort();
      while (true) {
        Socket s = ss.accept();
        pool.execute(() -> handleSocket(s));
      }
    } catch (Exception e) {
      statusText = "连接启动失败，重新打开 App 再试";
    }
  }
  static void handleSocket(Socket s) {
    try {
      s.setSoTimeout(40000);
      InputStream in = s.getInputStream();
      ByteArrayOutputStream head = new ByteArrayOutputStream();
      int matched = 0;
      while (matched < 4) {
        int b = in.read();
        if (b < 0) { s.close(); return; }
        head.write(b);
        matched = (b == "\r\n\r\n".charAt(matched)) ? matched + 1
            : (b == '\r' ? 1 : 0);
        if (head.size() > 65536) { s.close(); return; }
      }
      String headText = new String(head.toByteArray(), StandardCharsets.UTF_8);
      String[] lines = headText.split("\r\n");
      String[] rl = lines[0].split(" ");
      String method = rl.length > 0 ? rl[0] : "GET";
      String path = rl.length > 1 ? rl[1] : "/";
      Map<String, String> headers = new HashMap<>();
      for (int i = 1; i < lines.length; i++) {
        int c = lines[i].indexOf(':');
        if (c > 0) headers.put(lines[i].substring(0, c).trim().toLowerCase(Locale.US),
            lines[i].substring(c + 1).trim());
      }
      int len = 0;
      try { len = Integer.parseInt(headers.getOrDefault("content-length", "0")); }
      catch (Exception ignored) {}
      byte[] body = new byte[Math.max(0, Math.min(len, 1024 * 1024))];
      int off = 0;
      while (off < body.length) {
        int n = in.read(body, off, body.length - off);
        if (n < 0) break;
        off += n;
      }
      if ("websocket".equalsIgnoreCase(headers.getOrDefault("upgrade", ""))
          && path.contains("/egress")) {
        handleEgress(s, path, headers, in);
        return;
      }
      Resp r = dispatch(method, path, headers,
          new String(body, 0, off, StandardCharsets.UTF_8));
      byte[] out = r.body.getBytes(StandardCharsets.UTF_8);
      OutputStream os = s.getOutputStream();
      os.write(("HTTP/1.1 " + r.code + " OK\r\nContent-Type: " + r.contentType + "\r\n"
          + "Cache-Control: no-store\r\nContent-Length: " + out.length
          + "\r\nConnection: close\r\n\r\n").getBytes(StandardCharsets.UTF_8));
      os.write(out);
      os.flush();
      s.close();
    } catch (Exception ignored) {
      try { s.close(); } catch (Exception ignored2) {}
    }
  }
  // ---- reroute egress: paired Muse registers outbound WS pool ----
  static final BlockingQueue<Socket> egressPool =
      new LinkedBlockingQueue<>();
  static void handleEgress(Socket s, String path,
      Map<String, String> headers, InputStream in) throws Exception {
    String[] parts = path.split("\\?")[0].split("/");
    boolean ok = parts.length == 5
        && parts[3].equals(Store.roomId(appCtx))
        && authed(headers, Store.clientToken(appCtx));
    OutputStream out = s.getOutputStream();
    if (!ok) {
      out.write("HTTP/1.1 401 Unauthorized\r\nContent-Length: 0\r\n\r\n"
          .getBytes(StandardCharsets.UTF_8));
      out.flush(); s.close(); return;
    }
    String key = headers.getOrDefault("sec-websocket-key", "");
    MessageDigest sha1 = MessageDigest.getInstance("SHA-1");
    String accept = Base64.encodeToString(sha1.digest(
        (key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11")
            .getBytes(StandardCharsets.UTF_8)), Base64.NO_WRAP);
    out.write(("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\n"
        + "Connection: Upgrade\r\nSec-WebSocket-Accept: " + accept
        + "\r\n\r\n").getBytes(StandardCharsets.UTF_8));
    out.flush();
    s.setSoTimeout(0);
    egressPool.offer(s);
  }

  // ---- reroute egress over the room HTTP channel (v1.9.13) ----
  // Root cause of dead reroute on other phones: Tunnelmole forwards
  // only HTTP request/response pairs (forwardedRequest -> dispatch),
  // so a WebSocket upgrade to /egress never reaches this server;
  // localtunnel pipes raw TCP and would carry WS, but it frequently
  // never comes up, leaving a single Tunnelmole front. Egress now
  // multiplexes over the same room HTTP channel that pairing and
  // commands already prove works through every front: the paired
  // Muse long-polls egress-poll (that poll IS the registration) and
  // posts downstream bytes to egress-data. WS pool stays as a fast
  // path when a raw-TCP front happens to carry it.
  static final Map<String, RerouteEngine.UpstreamListener> muxConns =
      new ConcurrentHashMap<>();
  static final ArrayDeque<JSONObject> muxEvents = new ArrayDeque<>();
  static final Object muxLock = new Object();
  static volatile long egressSeenAt;
  static long muxSeq;
  static boolean muxAlive() {
    return System.currentTimeMillis() - egressSeenAt < 70_000;
  }
  static void muxEnqueue(JSONObject ev) {
    synchronized (muxLock) {
      try { ev.put("seq", ++muxSeq); } catch (Exception ignored) {}
      muxEvents.add(ev);
      while (muxEvents.size() > 4096) muxEvents.poll();
      muxLock.notifyAll();
    }
  }
  static Resp egressPoll() {
    egressSeenAt = System.currentTimeMillis();
    long deadline = System.currentTimeMillis() + 20_000;
    JSONArray events = new JSONArray();
    synchronized (muxLock) {
      while (muxEvents.isEmpty()
          && System.currentTimeMillis() < deadline) {
        try { muxLock.wait(1000); } catch (Exception e) { break; }
        egressSeenAt = System.currentTimeMillis();
      }
      int bytes = 0;
      while (!muxEvents.isEmpty() && bytes < 262_144) {
        JSONObject ev = muxEvents.poll();
        events.put(ev);
        bytes += ev.optString("data").length();
      }
    }
    JSONObject o = new JSONObject();
    try {
      o.put("ok", true); o.put("events", events);
      o.put("muxConns", muxConns.size());
    } catch (Exception ignored) {}
    return new Resp(200, o);
  }
  static Resp egressData(JSONObject body) {
    egressSeenAt = System.currentTimeMillis();
    JSONArray events = body.optJSONArray("events");
    if (events != null) {
      for (int i = 0; i < events.length(); i++) {
        JSONObject ev = events.optJSONObject(i);
        if (ev == null) continue;
        String id = ev.optString("id");
        RerouteEngine.UpstreamListener l = muxConns.get(id);
        if (l == null) continue;
        String data = ev.optString("data");
        if (!data.isEmpty()) {
          try {
            byte[] raw = Base64.decode(data, Base64.DEFAULT);
            l.onData(raw, 0, raw.length);
          } catch (Exception ignored) {}
        }
        if (ev.optBoolean("close")) {
          muxConns.remove(id);
          l.onClosed();
        }
      }
    }
    JSONObject ok = new JSONObject();
    try { ok.put("ok", true); } catch (Exception ignored) {}
    return new Resp(200, ok);
  }
  static RerouteEngine.Upstream muxEgress(String host, int port,
      RerouteEngine.UpstreamListener listener) throws IOException {
    if (!muxAlive())
      throw new IOException("随机中继出口未注册（让 Muse 运行 egress 注册出口，或等直连恢复）");
    final String id = Store.randomHex(8);
    muxConns.put(id, listener);
    JSONObject open = new JSONObject();
    try {
      open.put("id", id); open.put("open", true);
      open.put("host", host); open.put("port", port);
    } catch (Exception ignored) {}
    muxEnqueue(open);
    return new RerouteEngine.Upstream() {
      volatile boolean closed;
      public void write(byte[] data, int off, int len) throws IOException {
        if (closed) throw new IOException("egress closed");
        if (!muxAlive()) throw new IOException("随机中继出口已掉线");
        JSONObject ev = new JSONObject();
        try {
          ev.put("id", id);
          ev.put("data", Base64.encodeToString(
              Arrays.copyOfRange(data, off, off + len), Base64.NO_WRAP));
        } catch (Exception ignored) {}
        muxEnqueue(ev);
      }
      public void closeWrite() { close(); }
      public void close() {
        if (closed) return;
        closed = true;
        muxConns.remove(id);
        JSONObject ev = new JSONObject();
        try { ev.put("id", id); ev.put("close", true); }
        catch (Exception ignored) {}
        muxEnqueue(ev);
      }
      public String route() { return "egress"; }
    };
  }

  public static int egressCount() {
    return egressPool.size() + (muxAlive() ? 1 : 0);
  }
  /** Take one registered egress socket and ask the Muse side to dial
   *  host:port; binary frames then pipe end to end (original SNI). */
  public static RerouteEngine.Upstream takeEgress(String host, int port,
      RerouteEngine.UpstreamListener listener) throws IOException {
    Socket s = egressPool.poll();
    if (s == null || s.isClosed()) return muxEgress(host, port, listener);
    final Socket sock = s;
    OutputStream out = sock.getOutputStream();
    InputStream in = sock.getInputStream();
    JSONObject hello = new JSONObject();
    try { hello.put("host", host); hello.put("port", port); }
    catch (Exception ignored) {}
    Object writeLock = new Object();
    synchronized (writeLock) {
      out.write(serverFrame(1, hello.toString().getBytes(StandardCharsets.UTF_8)));
      out.flush();
    }
    Thread reader = new Thread(() -> {
      try {
        while (true) {
          WsFrame fr = wsRead(in);
          if (fr == null || fr.opcode == 8) break;
          if (fr.opcode == 9) {
            synchronized (writeLock) {
              out.write(serverFrame(10, fr.payload)); out.flush();
            }
          } else if (fr.opcode == 2 || fr.opcode == 1) {
            listener.onData(fr.payload, 0, fr.payload.length);
          }
        }
      } catch (Exception ignored) {}
      listener.onClosed();
    }, "app-relay-egress");
    reader.setDaemon(true); reader.start();
    return new RerouteEngine.Upstream() {
      public void write(byte[] data, int off, int len) throws IOException {
        synchronized (writeLock) {
          out.write(serverFrame(2, Arrays.copyOfRange(data, off, off + len)));
          out.flush();
        }
      }
      public void closeWrite() { close(); }
      public void close() {
        try {
          synchronized (writeLock) {
            out.write(serverFrame(8, new byte[0])); out.flush();
          }
        } catch (Exception ignored) {}
        try { sock.close(); } catch (Exception ignored) {}
      }
      public String route() { return "egress"; }
    };
  }
  static byte[] serverFrame(int opcode, byte[] payload) {
    ByteArrayOutputStream f = new ByteArrayOutputStream();
    f.write(0x80 | opcode);
    if (payload.length < 126) f.write(payload.length);
    else if (payload.length < 65536) {
      f.write(126); f.write(payload.length >> 8); f.write(payload.length);
    } else {
      f.write(127);
      for (int i = 7; i >= 0; i--) f.write((int) ((long) payload.length >> (8 * i)));
    }
    f.write(payload, 0, payload.length);
    return f.toByteArray();
  }
  static class Resp {
    int code; String body; final String contentType;
    Resp(int c, JSONObject o) { code = c; body = o.toString();
      contentType = "application/json; charset=utf-8"; }
    Resp(int c, String b, String t) { code = c; body = b; contentType = t; }
  }
  static Resp fail(int code, String err, String msg) {
    JSONObject o = new JSONObject();
    try { o.put("ok", false); o.put("error", err); o.put("message", msg); }
    catch (Exception ignored) {}
    return new Resp(code, o);
  }
  static boolean authed(Map<String, String> h, String token) {
    String a = h.getOrDefault("authorization", "");
    return !token.isEmpty() && a.equals("Bearer " + token);
  }

  /** Single dispatch used by local server and tunnelmole forwarding. */
  static Resp dispatch(String method, String rawPath,
      Map<String, String> headers, String bodyText) {
    try {
      String path = rawPath.split("\\?")[0];
      Map<String, String> q = new HashMap<>();
      if (rawPath.contains("?"))
        for (String kv : rawPath.split("\\?", 2)[1].split("&")) {
          String[] p = kv.split("=", 2);
          if (p.length == 2) q.put(URLDecoder.decode(p[0], "UTF-8"),
              URLDecoder.decode(p[1], "UTF-8"));
        }
      if ("/health".equals(path)) {
        JSONObject o = new JSONObject();
        o.put("ok", true); o.put("service", "muse-bridge-app-relay");
        o.put("v", 3);
        o.put("fronts", new JSONArray(frontUrls()));
        return new Resp(200, o);
      }
      if (path.startsWith("/dist/")) return distFile(path.substring(6));
      String[] parts = path.split("/");
      // /v1/rooms/:id/:action
      if (parts.length != 5 || !"v1".equals(parts[1])
          || !"rooms".equals(parts[2]))
        return fail(404, "not_found", "地址不存在");
      String room = parts[3], action = parts[4];
      if (!room.equals(Store.roomId(appCtx)))
        return fail(404, "room_gone", "房间不存在或已过期，请在 App 里重新生成配对提示词");
      boolean clientOk = authed(headers, Store.clientToken(appCtx));
      boolean phoneOk = authed(headers, Store.phoneToken(appCtx));
      JSONObject body = bodyText == null || bodyText.trim().isEmpty()
          ? new JSONObject() : new JSONObject(bodyText);
      switch (action) {
        case "submit": {
          if (!clientOk) return fail(401, "unauthorized", "令牌不对");
          String reqId = body.optString("reqId");
          String kind = body.optString("kind");
          JSONObject payload = body.optJSONObject("payload");
          if (reqId.isEmpty() || payload == null
              || !Arrays.asList("pair", "pair_status", "command").contains(kind))
            return fail(400, "bad_envelope", "信封格式不对");
          synchronized (results) {
            if (results.containsKey(reqId))
              return new Resp(200, new JSONObject().put("ok", true));
          }
          if (inflight.add(reqId)) {
            pool.execute(() -> {
              JSONObject resp;
              try { resp = BridgeService.handleEnvelope(appCtx, kind, payload); }
              catch (Exception e) {
                resp = new JSONObject();
                try { resp.put("ok", false); resp.put("error", "phone_error"); }
                catch (Exception ignored) {}
              }
              synchronized (resultLock) {
                results.put(reqId, resp);
                while (results.size() > 100)
                  results.remove(results.keySet().iterator().next());
                resultLock.notifyAll();
              }
              inflight.remove(reqId);
            });
          }
          return new Resp(202, new JSONObject().put("ok", true));
        }
        case "result": {
          if (!clientOk) return fail(401, "unauthorized", "令牌不对");
          String reqId = q.getOrDefault("reqId", "");
          long deadline = System.currentTimeMillis() + 25000;
          synchronized (resultLock) {
            while (!results.containsKey(reqId)
                && System.currentTimeMillis() < deadline) {
              try { resultLock.wait(1000); } catch (Exception ignored) {}
            }
            JSONObject r = results.get(reqId);
            if (r != null) return new Resp(200, r);
          }
          return new Resp(204, new JSONObject().put("ok", true));
        }
        case "egress-poll": {
          if (!clientOk) return fail(401, "unauthorized", "令牌不对");
          return egressPoll();
        }
        case "egress-data": {
          if (!clientOk) return fail(401, "unauthorized", "令牌不对");
          return egressData(body);
        }
        case "fronts": {
          if (!clientOk) return fail(401, "unauthorized", "令牌不对");
          JSONObject o = new JSONObject();
          o.put("ok", true);
          o.put("relays", new JSONArray(frontUrls()));
          o.put("providerName", providerNames());
          o.put("autoSwitch", true);
          return new Resp(200, o);
        }
        case "upgrade-status": {
          if (!clientOk && !phoneOk) return fail(401, "unauthorized", "令牌不对");
          return new Resp(200, Store.upgradeNoticeState(appCtx));
        }
        case "upgrade-ack": {
          if (!clientOk) return fail(401, "unauthorized", "令牌不对");
          Store.setUpgradeAck(appCtx, body);
          return new Resp(200, new JSONObject().put("ok", true));
        }
        default:
          return fail(404, "not_found", "地址不存在");
      }
    } catch (Exception e) {
      return fail(500, "relay_busy", "App 中继暂时繁忙");
    }
  }

  /** Distribution channel (v1.9.19): all ten distribution files are
   *  built into the APK and served by the app itself over its own
   *  generated relay front: GET {relay}/dist/<file>. Other Muse
   *  environments cannot read the public space link (control-plane
   *  block, verified live), so the space is reference only; the
   *  prompt carries bytes+sha256 and the receiver verifies before
   *  running anything. Files are public open-source text. */
  static final String[] DIST_FILES =
      {"muse_client.mjs", "SKILL.md", "PAIRING.md", "PROTOCOL.md",
      "DUAL-CHANNEL.md", "README.md", "SECURITY.md", "PRIVACY.md",
      "LICENSE", "deploy_own_cf.mjs"};
  static Resp distFile(String name) {
    boolean ok = false;
    for (String f : DIST_FILES) if (f.equals(name)) ok = true;
    if (!ok || appCtx == null)
      return fail(404, "not_found", "dist file not found");
    try (InputStream in = appCtx.getAssets().open("dist/" + name)) {
      ByteArrayOutputStream b = new ByteArrayOutputStream();
      byte[] buf = new byte[16384]; int n;
      while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
      return new Resp(200, new String(b.toByteArray(),
          StandardCharsets.UTF_8), "text/plain; charset=utf-8");
    } catch (Exception e) {
      return fail(500, "dist_unavailable", "dist file unavailable");
    }
  }
  /** yaml lines: per-file bytes+sha256 computed from built-in assets. */
  static String distMetaYaml() {
    return distMetaYaml("    ", 0, DIST_FILES.length);
  }
  /** Subset variant (v1.9.33 staged prompt): required files first,
   *  the rest in stage2; hashes for all ten stay in the prompt. */
  static String distMetaYaml(String indent, int from, int to) {
    StringBuilder sb = new StringBuilder();
    for (int i = from; i < to && i < DIST_FILES.length; i++) {
      String f = DIST_FILES[i];
      try (InputStream in = appCtx.getAssets().open("dist/" + f)) {
        ByteArrayOutputStream b = new ByteArrayOutputStream();
        byte[] buf = new byte[16384]; int n;
        while ((n = in.read(buf)) > 0) b.write(buf, 0, n);
        byte[] d = MessageDigest.getInstance("SHA-256")
            .digest(b.toByteArray());
        StringBuilder hex = new StringBuilder();
        for (byte x : d) hex.append(String.format("%02x", x));
        sb.append(indent).append("- {name: ").append(f)
          .append(", bytes: ").append(b.size())
          .append(", sha256: ").append(hex).append("}\n");
      } catch (Exception e) {
        sb.append(indent).append("- {name: ").append(f).append(", error: unavailable}\n");
      }
    }
    return sb.toString();
  }

  // ---------------- tunnels (phone dials out) ----------------
  static void tunnelLoop(String slot, int myGen) {
    long backoff = 800;
    while (alive(slot, myGen)) {
      long startedAt = System.currentTimeMillis();
      try {
        if ("tunnelmole".equals(providerOf(slot)))
          runTunnelmole(slot, myGen);
        else runLocaltunnel(slot, myGen);
      } catch (Exception e) {
        Store.audit(appCtx, "隧道 " + slot + " 异常：" + e);
      }
      if (!alive(slot, myGen)) return; // superseded: new gen owns slot
      // This generation died: drop its front (if still the published
      // one) and regenerate fast with capped backoff, not a fixed 3s.
      synchronized (fronts) { fronts.remove(slot); }
      health.remove(slot);
      lastSwitchAt = System.currentTimeMillis();
      lastSwitchText = "一条连接断了，正在自动恢复";
      publishFronts();
      if (System.currentTimeMillis() - startedAt > 60_000) backoff = 800;
      try { Thread.sleep(backoff); } catch (Exception e) { return; }
      backoff = Math.min(30000, backoff * 2);
    }
  }
  static void setFront(String slot, String url, int myGen) {
    if (!alive(slot, myGen)) return;
    synchronized (fronts) { fronts.put(slot, url); }
    frontSince.put(slot, System.currentTimeMillis());
    // Not verified yet: health truth comes from the real HTTP
    // probe below, never from the tunnel merely existing.
    health.put(slot, new long[]{0, -1, 0});
    publishFronts();
    Store.audit(appCtx, "App 中继前门已生成：" + slot + " " + url);
    // Verify the new front end-to-end right away (parallel, off the
    // tunnel thread) so health truth is real within seconds.
    pool.execute(AppRelay::probeAll);
  }

  // localtunnel: apply for random url, pipe TCP sockets to local server.
  static void runLocaltunnel(String slot, int myGen) throws Exception {
    HttpURLConnection c = (HttpURLConnection)
        new URL("https://localtunnel.me/?new").openConnection();
    c.setConnectTimeout(8000); c.setReadTimeout(8000);
    c.setRequestProperty("User-Agent", "muse-bridge-app-relay");
    c.setRequestProperty("Accept", "application/json");
    c.setRequestProperty("Connection", "close");
    String text;
    try {
      text = BridgeService.readAll(c.getInputStream());
    } finally {
      c.disconnect();
    }
    JSONObject info = new JSONObject(text);
    String url = info.getString("url").replaceAll("/+$", "");
    int port = info.getInt("port");
    int count = Math.max(1, info.optInt("max_conn_count", 2));
    // Do not publish the front until a pool socket really connects:
    // allocating a URL whose sockets never connect was the old
    // "online but dead" single-front failure.
    final java.util.concurrent.atomic.AtomicInteger active =
        new java.util.concurrent.atomic.AtomicInteger();
    final java.util.concurrent.atomic.AtomicLong lastActive =
        new java.util.concurrent.atomic.AtomicLong(System.currentTimeMillis());
    List<Thread> threads = new ArrayList<>();
    List<Socket> socks = Collections.synchronizedList(new ArrayList<Socket>());
    for (int i = 0; i < count; i++) {
      Thread t = new Thread(() -> {
        while (alive(slot, myGen)) {
          Socket remote = null, local = null;
          try {
            remote = new Socket();
            remote.connect(new InetSocketAddress("localtunnel.me", port), 8000);
            socks.add(remote);
            local = new Socket("127.0.0.1", localPort);
            socks.add(local);
            active.incrementAndGet();
            lastActive.set(System.currentTimeMillis());
            try { pipe(remote, local); }
            finally {
              active.decrementAndGet();
              lastActive.set(System.currentTimeMillis());
            }
          } catch (Exception ignored) {
          } finally {
            try { if (remote != null) remote.close(); } catch (Exception ignored) {}
            try { if (local != null) local.close(); } catch (Exception ignored) {}
            if (remote != null) socks.remove(remote);
            if (local != null) socks.remove(local);
          }
          // Back off on every reconnect, not only on exception:
          // a front that accepts then drops idle pool sockets made
          // this loop churn a fresh connection every few seconds
          // (2026-12-31 leak).
          try { Thread.sleep(1200); } catch (Exception e) { return; }
        }
      });
      t.setDaemon(true); t.start(); threads.add(t);
    }
    long allocAt = System.currentTimeMillis();
    boolean published = false;
    long publishedAt = 0;
    boolean verified = false;
    int emptyProbes = 0;
    long lastVerifyAt = 0;
    while (alive(slot, myGen)) {
      Thread.sleep(1000);
      long now = System.currentTimeMillis();
      if (!published && active.get() > 0) {
        setFront(slot, url, myGen);
        published = true;
        publishedAt = now;
      }
      // Real HTTP verification (v1.9.32): pool sockets connected
      // is not proof the public address answers; empty-reply
      // fronts looked alive while every request was dropped.
      // Three definitive empty/unregistered probes in a row kill
      // this front and regenerate a fresh name; other failures
      // (phone network) are left to the supervisor.
      if (published && !verified && now - publishedAt > 2000
          && now - lastVerifyAt > 3000) {
        lastVerifyAt = now;
        String[] r = probeOne(url);
        if ("1".equals(r[0])) verified = true;
        else if ("empty".equals(r[1])
            || "unregistered".equals(r[1])) {
          if (++emptyProbes >= 3) break;
        } else verified = true; // inconclusive: supervisor owns it
      }
      // Liveness truth: no connected pool socket for 25s means this
      // front is dead even though reconnect threads are "alive"
      // (the old check never rotated such fronts). Regenerate.
      if (active.get() == 0 && now - lastActive.get() > 25_000
          && now - allocAt > 25_000) break;
      boolean any = false;
      for (Thread t : threads) if (t.isAlive()) { any = true; break; }
      if (!any) break;
    }
    for (Socket s : socks) try { s.close(); } catch (Exception ignored) {}
  }
  static void pipe(Socket a, Socket b) throws Exception {
    Thread t = new Thread(() -> {
      try {
        InputStream in = b.getInputStream();
        OutputStream out = a.getOutputStream();
        byte[] buf = new byte[16384]; int n;
        while ((n = in.read(buf)) > 0) { out.write(buf, 0, n); out.flush(); }
      } catch (Exception ignored) {}
      try { a.close(); } catch (Exception ignored) {}
      try { b.close(); } catch (Exception ignored) {}
    });
    t.setDaemon(true); t.start();
    InputStream in = a.getInputStream();
    OutputStream out = b.getOutputStream();
    byte[] buf = new byte[16384]; int n;
    while ((n = in.read(buf)) > 0) { out.write(buf, 0, n); out.flush(); }
  }

  // tunnelmole: minimal WebSocket client over TLS.
  static void runTunnelmole(String slot, int myGen) throws Exception {
    SSLSocketFactory f = (SSLSocketFactory) SSLSocketFactory.getDefault();
    SSLSocket s = (SSLSocket) f.createSocket();
    s.connect(new InetSocketAddress("service.tunnelmole.com", 8083), 8000);
    s.setSoTimeout(70000);
    s.startHandshake();
    InputStream in = s.getInputStream();
    OutputStream out = s.getOutputStream();
    String key = Base64.encodeToString(randomBytes(16), Base64.NO_WRAP);
    out.write(("GET / HTTP/1.1\r\nHost: service.tunnelmole.com:8083\r\n"
        + "Upgrade: websocket\r\nConnection: Upgrade\r\n"
        + "Sec-WebSocket-Key: " + key + "\r\nSec-WebSocket-Version: 13\r\n\r\n")
        .getBytes(StandardCharsets.UTF_8));
    out.flush();
    // read handshake headers
    ByteArrayOutputStream head = new ByteArrayOutputStream();
    int matched = 0;
    while (matched < 4) {
      int b = in.read();
      if (b < 0) throw new IOException("tunnelmole handshake closed");
      head.write(b);
      matched = (b == "\r\n\r\n".charAt(matched)) ? matched + 1 : (b == '\r' ? 1 : 0);
    }
    if (!head.toString("UTF-8").contains("101"))
      throw new IOException("tunnelmole handshake failed");
    JSONObject init = new JSONObject();
    init.put("type", "initialise");
    init.put("clientId", "mb" + Store.randomHex(9));
    init.put("connectionInfo", new JSONObject());
    wsSend(out, init.toString());
    // Registration must complete promptly (v1.9.32): no hostname
    // within 20s means this attempt is dead; close and retry with
    // a fresh clientId instead of sitting on the 70s read timeout.
    final java.util.concurrent.atomic.AtomicBoolean assigned =
        new java.util.concurrent.atomic.AtomicBoolean();
    Thread assignTimer = new Thread(() -> {
      try { Thread.sleep(20000); } catch (Exception e) { return; }
      if (!assigned.get() && alive(slot, myGen)) {
        Store.audit(appCtx, "隧道 " + slot + " 注册超时，换名重试");
        try { s.close(); } catch (Exception ignored) {}
      }
    });
    assignTimer.setDaemon(true); assignTimer.start();
    // Keepalive: ping every 25s so idle fronts are not dropped by
    // the service/NAT; no frame for 70s (soTimeout) = dead, rotate.
    Thread pinger = new Thread(() -> {
      while (alive(slot, myGen) && !s.isClosed()) {
        try { Thread.sleep(25000); } catch (Exception e) { return; }
        try { synchronized (out) { wsSendRaw(out, 9, new byte[0]); } }
        catch (Exception e) { return; }
      }
    });
    pinger.setDaemon(true); pinger.start();
    StringBuilder frag = new StringBuilder();
    while (alive(slot, myGen)) {
      WsFrame fr = wsRead(in);
      if (fr == null) break;
      if (fr.opcode == 9) { wsSendRaw(out, 10, fr.payload); continue; }
      if (fr.opcode == 8) break;
      if (fr.opcode == 1 || fr.opcode == 0) {
        frag.append(new String(fr.payload, StandardCharsets.UTF_8));
        if (!fr.fin) continue;
        String msg = frag.toString(); frag.setLength(0);
        JSONObject m = new JSONObject(msg);
        if ("hostnameAssigned".equals(m.optString("type"))) {
          assigned.set(true);
          final String frontUrl =
              "https://" + m.getString("hostname");
          setFront(slot, frontUrl, myGen);
          // Verify registration with real HTTP (v1.9.32): a name
          // the service then answers 404 "not registered" for is
          // dead no matter how alive this socket looks. Retry a
          // few times for propagation, then close so the loop
          // re-registers under a fresh clientId/name.
          pool.execute(() -> {
            for (int i = 0; i < 3; i++) {
              try { Thread.sleep(i == 0 ? 1500 : 3500); }
              catch (Exception e) { return; }
              if (!alive(slot, myGen)) return;
              synchronized (fronts) {
                if (!frontUrl.equals(fronts.get(slot))) return;
              }
              String[] r = probeOne(frontUrl);
              if ("1".equals(r[0])) return;
              if (!"unregistered".equals(r[1])) return;
              if (i == 2) {
                Store.audit(appCtx, "隧道 " + slot
                    + " 注册失效，换名重新注册");
                lastSwitchAt = System.currentTimeMillis();
                lastSwitchText = "一条连接不通，正在自动更换";
                try { s.close(); } catch (Exception ignored) {}
              }
            }
          });
        } else if ("forwardedRequest".equals(m.optString("type"))) {
          pool.execute(() -> {
            try {
              Map<String, String> headers = new HashMap<>();
              JSONObject hh = m.optJSONObject("headers");
              if (hh != null) {
                Iterator<String> it = hh.keys();
                while (it.hasNext()) {
                  String k = it.next();
                  headers.put(k.toLowerCase(Locale.US), hh.optString(k));
                }
              }
              String bodyText = m.has("body") && !m.isNull("body")
                  ? new String(Base64.decode(m.optString("body"), Base64.DEFAULT),
                      StandardCharsets.UTF_8) : "";
              Resp r = dispatch(m.optString("method", "GET"),
                  m.optString("url", "/"), headers, bodyText);
              JSONObject reply = new JSONObject();
              reply.put("type", "forwardedResponse");
              reply.put("requestId", m.optString("requestId"));
              reply.put("url", m.optString("url"));
              reply.put("statusCode", r.code);
              JSONObject rh = new JSONObject();
              rh.put("content-type", r.contentType);
              reply.put("headers", rh);
              reply.put("body", Base64.encodeToString(
                  r.body.getBytes(StandardCharsets.UTF_8), Base64.NO_WRAP));
              synchronized (out) { wsSend(out, reply.toString()); }
            } catch (Exception ignored) {}
          });
        }
      }
    }
    try { s.close(); } catch (Exception ignored) {}
  }
  static byte[] randomBytes(int n) {
    byte[] b = new byte[n];
    new SecureRandom().nextBytes(b);
    return b;
  }
  static class WsFrame { boolean fin; int opcode; byte[] payload; }
  static WsFrame wsRead(InputStream in) throws Exception {
    int b0 = in.read(); if (b0 < 0) return null;
    int b1 = in.read(); if (b1 < 0) return null;
    WsFrame fr = new WsFrame();
    fr.fin = (b0 & 0x80) != 0;
    fr.opcode = b0 & 0x0f;
    boolean masked = (b1 & 0x80) != 0;
    long len = b1 & 0x7f;
    if (len == 126) len = (in.read() << 8) | in.read();
    else if (len == 127) {
      len = 0;
      for (int i = 0; i < 8; i++) len = (len << 8) | in.read();
    }
    byte[] mask = new byte[4];
    if (masked) readFully(in, mask);
    fr.payload = new byte[(int) Math.min(len, 4 * 1024 * 1024)];
    readFully(in, fr.payload);
    if (masked)
      for (int i = 0; i < fr.payload.length; i++)
        fr.payload[i] ^= mask[i % 4];
    return fr;
  }
  static void readFully(InputStream in, byte[] buf) throws Exception {
    int off = 0;
    while (off < buf.length) {
      int n = in.read(buf, off, buf.length - off);
      if (n < 0) throw new EOFException();
      off += n;
    }
  }
  static void wsSend(OutputStream out, String text) throws Exception {
    wsSendRaw(out, 1, text.getBytes(StandardCharsets.UTF_8));
  }
  static void wsSendRaw(OutputStream out, int opcode, byte[] payload)
      throws Exception {
    ByteArrayOutputStream f = new ByteArrayOutputStream();
    f.write(0x80 | opcode);
    byte[] mask = randomBytes(4);
    if (payload.length < 126) f.write(0x80 | payload.length);
    else if (payload.length < 65536) {
      f.write(0x80 | 126);
      f.write(payload.length >> 8); f.write(payload.length);
    } else {
      f.write(0x80 | 127);
      for (int i = 7; i >= 0; i--) f.write((int) ((long) payload.length >> (8 * i)));
    }
    f.write(mask);
    for (int i = 0; i < payload.length; i++) f.write(payload[i] ^ mask[i % 4]);
    out.write(f.toByteArray());
    out.flush();
  }
}
