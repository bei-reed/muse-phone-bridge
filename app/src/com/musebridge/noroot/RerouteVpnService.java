package com.musebridge.noroot;
import android.app.*;
import android.content.*;
import android.content.pm.PackageManager;
import android.net.VpnService;
import android.os.*;
import org.json.*;
import java.io.*;
import java.net.*;
import java.security.SecureRandom;
import java.util.*;
import java.util.concurrent.*;
import javax.net.ssl.*;

/** 改道直连 VpnService: captures ONLY the Muse app (allowed-app list),
 *  DNS fake-IP + domain split in RerouteEngine, Muse domains direct
 *  first and on failure via the user's Muse 随机中继出口 (WebSocket TCP
 *  proxy through the random relay -- same channel pool, no private
 *  domain/account). Bridge app itself is never captured and every
 *  upstream socket is protect()ed: no loop. FCM not captured/guaranteed.
 *  Android has one VPN slot: this is either/or with clash, stated in UI.
 *  First start needs the system VPN consent once; after that the
 *  switch is one-tap on/off. ADB/root editions use the same switch;
 *  root can additionally pre-grant ACTIVATE_VPN appop, but the consent
 *  path stays the honest default. */
public class RerouteVpnService extends VpnService {
  public static final String ACTION_START = "com.musebridge.noroot.REROUTE_START";
  public static final String ACTION_STOP = "com.musebridge.noroot.REROUTE_STOP";
  /** Muse app packages captured when present on the phone. */
  public static final String[] MUSE_PACKAGES = {"com.facebook.aura"};
  public static volatile RerouteVpnService instance;
  public static volatile String lastError = "";
  public static volatile List<String> capturedPackages = new ArrayList<>();

  ParcelFileDescriptor tun;
  RerouteEngine engine;
  ExecutorService exec;
  Thread readerThread, tickThread;
  volatile boolean running;
  final Map<String, Long> directBadUntil = new ConcurrentHashMap<>();

  public static boolean isRunning() { return instance != null && instance.running; }

  public static List<String> presentMusePackages(Context c) {
    List<String> out = new ArrayList<>();
    for (String pkg : MUSE_PACKAGES) {
      try {
        c.getPackageManager().getPackageInfo(pkg, 0);
        out.add(pkg);
      } catch (PackageManager.NameNotFoundException ignored) {}
    }
    return out;
  }

  public int onStartCommand(Intent intent, int flags, int startId) {
    String act = intent == null ? null : intent.getAction();
    if (ACTION_STOP.equals(act)) {
      Store.setRerouteDesired(this, false);
      stopReroute("已关闭改道直连");
      stopSelf();
      return START_NOT_STICKY;
    }
    instance = this;
    startForegroundNotif();
    if (!running) startReroute();
    return START_STICKY;
  }

  void startForegroundNotif() {
    NotificationManager nm =
        (NotificationManager) getSystemService(NOTIFICATION_SERVICE);
    if (Build.VERSION.SDK_INT >= 26)
      nm.createNotificationChannel(new NotificationChannel(
          "reroute", "改道直连", NotificationManager.IMPORTANCE_LOW));
    Intent stop = new Intent(this, RerouteVpnService.class)
        .setAction(ACTION_STOP);
    PendingIntent stopPi = PendingIntent.getService(this, 11, stop,
        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    Intent open = new Intent(this, MainActivity.class);
    PendingIntent openPi = PendingIntent.getActivity(this, 12, open,
        PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
    Notification notif = new Notification.Builder(this, "reroute")
        .setContentTitle("改道直连运行中")
        .setContentText("只影响 Muse，其他 App 不受影响")
        .setSmallIcon(android.R.drawable.stat_sys_upload_done)
        .setContentIntent(openPi)
        .addAction(new Notification.Action.Builder(null, "关闭改道", stopPi)
            .build())
        .build();
    if (Build.VERSION.SDK_INT >= 34) {
      startForeground(42, notif,
          android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE);
    } else {
      startForeground(42, notif);
    }
  }

  synchronized void startReroute() {
    List<String> pkgs = presentMusePackages(this);
    capturedPackages = pkgs;
    if (pkgs.isEmpty()) {
      lastError = "没找到 Muse App，改道没开启";
      Store.setRerouteState(this, false, lastError);
      Store.audit(this, "改道直连未开启：没找到 Muse App");
      stopSelf();
      return;
    }
    try {
      Builder b = new Builder();
      b.setSession("Muse 改道直连");
      b.setMtu(1500);
      b.addAddress("10.88.0.2", 32);
      b.addRoute("0.0.0.0", 0);
      b.addAddress("fd00:8800::2", 128);
      b.addRoute("::", 0);
      b.addDnsServer("10.88.0.1");
      if (Build.VERSION.SDK_INT >= 29) b.setMetered(false);
      for (String pkg : pkgs) b.addAllowedApplication(pkg);
      b.setBlocking(true);
      Intent cfg = new Intent(this, MainActivity.class);
      b.setConfigureIntent(PendingIntent.getActivity(this, 13, cfg,
          PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE));
      tun = b.establish();
      if (tun == null) {
        lastError = "还没点允许：回「面板」点「开启改道直连」，在弹窗里点允许";
        Store.setRerouteState(this, false, lastError);
        stopSelf();
        return;
      }
    } catch (Exception e) {
      lastError = "改道没开启。可能有另一个 VPN 正在用，先关掉它再试";
      Store.setRerouteState(this, false, lastError);
      Store.audit(this, "改道直连开启失败");
      stopSelf();
      return;
    }
    exec = Executors.newCachedThreadPool();
    final FileOutputStream tunOut =
        new FileOutputStream(tun.getFileDescriptor());
    final Object writeLock = new Object();
    engine = new RerouteEngine(
        packet -> {
          synchronized (writeLock) {
            try { tunOut.write(packet); } catch (IOException ignored) {}
          }
        },
        this::connectUpstream,
        this::openUdp,
        exec);
    running = true;
    lastError = "";
    Store.setRerouteDesired(this, true);
    Store.setRerouteState(this, true, "");
    Store.audit(this, "改道直连已开启（只圈 " + String.join("、", pkgs) + "）");
    final FileInputStream tunIn =
        new FileInputStream(tun.getFileDescriptor());
    readerThread = new Thread(() -> {
      byte[] buf = new byte[32768];
      while (running) {
        try {
          int n = tunIn.read(buf);
          if (n > 0) engine.onPacket(Arrays.copyOf(buf, n), n);
          else if (n < 0) break;
        } catch (IOException e) {
          if (running) lastError = "改道中断了，重新开启试试";
          break;
        }
      }
    }, "reroute-tun");
    readerThread.start();
    tickThread = new Thread(() -> {
      while (running) {
        try { Thread.sleep(1000); } catch (InterruptedException e) { break; }
        if (engine != null) engine.tick();
        saveStats();
      }
    }, "reroute-tick");
    tickThread.start();
  }

  void saveStats() {
    if (engine == null) return;
    try {
      JSONObject o = new JSONObject();
      o.put("dnsQueries", engine.dnsQueries);
      o.put("tcpConns", engine.tcpConns);
      o.put("tcpDirect", engine.tcpDirect);
      o.put("tcpEgress", engine.tcpEgress);
      o.put("tcpFailed", engine.tcpFailed);
      o.put("udpForwarded", engine.udpForwarded);
      o.put("quicDropped", engine.quicDropped);
      o.put("bytesUp", engine.bytesUp);
      o.put("bytesDown", engine.bytesDown);
      o.put("lastRoute", engine.lastRoute);
      o.put("lastHost", engine.lastHost);
      o.put("lastError", engine.lastError);
      o.put("startedAt", engine.startedAt);
      Store.setRerouteStats(this, o);
    } catch (Exception ignored) {}
  }

  synchronized void stopReroute(String why) {
    running = false;
    saveStats();
    if (engine != null) { engine.shutdown(); engine = null; }
    if (tickThread != null) tickThread.interrupt();
    if (tun != null) {
      try { tun.close(); } catch (IOException ignored) {}
      tun = null;
    }
    if (exec != null) exec.shutdownNow();
    Store.setRerouteState(this, false, why);
    Store.audit(this, why);
    if (instance == this) instance = null;
    stopForeground(true);
  }

  public void onRevoke() {
    // Another VPN took the slot (e.g. clash) or user revoked consent.
    lastError = "改道被系统关掉了。可能有另一个 VPN 正在用，先关掉它再重新开启";
    Store.setRerouteDesired(this, false);
    stopReroute(lastError);
    super.onRevoke();
  }

  public void onDestroy() {
    if (running) stopReroute("改道服务已停止");
    if (instance == this) instance = null;
    super.onDestroy();
  }

  // ------------------------------------------------------------ upstream
  /** Direct first; Muse domains fall back to 随机中继出口 on connect
   *  failure, and a domain whose direct connection died instantly
   *  after ClientHello (SNI reset pattern) goes straight to egress
   *  for two minutes on retry. */
  RerouteEngine.Upstream connectUpstream(String host, int port,
      boolean muse, RerouteEngine.UpstreamListener listener)
      throws IOException {
    // Egress FIRST for Muse domains when the paired Muse has its
    // egress process registered. Direct-first was the user-visible
    // failure: TCP connect to a Muse IP often succeeds, then the
    // TLS ClientHello is reset by SNI filtering, the first
    // connection dies, and the app does not always retry into the
    // 2-minute bad-mark window. Reroute means reroute. Direct stays
    // as fallback when no egress is registered or egress dialing
    // fails, so turning the switch on is never worse than off.
    if (muse && Store.clients(this).length() > 0
        && AppRelay.egressCount() > 0) {
      try {
        return wsEgress(host, port, listener);
      } catch (IOException e) {
        try {
          return directConnect(host, port, muse, listener);
        } catch (IOException e2) {
          throw new IOException("备用连接失败（" + e.getMessage()
              + "），直连也失败（" + e2.getMessage() + "）");
        }
      }
    }
    try {
      return directConnect(host, port, muse, listener);
    } catch (IOException e) {
      if (!muse) throw e;
      try {
        return wsEgress(host, port, listener);
      } catch (IOException e2) {
        throw new IOException("直连失败（" + e.getMessage()
            + "），备用连接也失败（" + e2.getMessage() + "）");
      }
    }
  }

  RerouteEngine.Upstream directConnect(String host, int port, boolean muse,
      RerouteEngine.UpstreamListener listener) throws IOException {
    Socket socket = new Socket();
    protect(socket);
    InetAddress[] addrs = InetAddress.getAllByName(host);
    // IPv4 first: serially timing out on IPv6 addresses on a v4-only
    // network delayed SYN-ACK by many seconds.
    java.util.Arrays.sort(addrs, (a, b) ->
        Boolean.compare(b instanceof Inet4Address,
            a instanceof Inet4Address));
    IOException last = null;
    boolean connected = false;
    for (InetAddress a : addrs) {
      try {
        socket.connect(new InetSocketAddress(a, port), muse ? 1500 : 8000);
        connected = true;
        break;
      } catch (IOException e) {
        last = e;
        socket = new Socket();
        protect(socket);
      }
    }
    if (!connected) {
      try { socket.close(); } catch (IOException ignored) {}
      throw last != null ? last : new IOException("connect failed");
    }
    socket.setTcpNoDelay(true);
    // First-byte watchdog: SNI silent-drop leaves TCP open with no
    // reply forever. Poll with a short timeout until first
    // downstream byte; if the client sent and nothing came back
    // within 3.5s, kill and mark the domain bad for egress retry.
    socket.setSoTimeout(500);
    final Socket s = socket;
    final long bornAt = System.currentTimeMillis();
    final boolean[] gotDown = {false};
    final boolean[] sentUp = {false};
    Thread reader = new Thread(() -> {
      byte[] buf = new byte[16384];
      try {
        InputStream in = s.getInputStream();
        long sentAt = 0;
        while (true) {
          int n;
          try {
            n = in.read(buf);
          } catch (java.net.SocketTimeoutException te) {
            if (gotDown[0]) { s.setSoTimeout(0); continue; }
            if (sentUp[0] && sentAt == 0)
              sentAt = System.currentTimeMillis();
            if (muse && sentUp[0] && sentAt > 0
                && System.currentTimeMillis() - sentAt > 3500) {
              directBadUntil.put(host,
                  System.currentTimeMillis() + 120_000);
              break;
            }
            if (!sentUp[0]
                && System.currentTimeMillis() - bornAt > 120_000)
              break;
            continue;
          }
          if (n <= 0) break;
          if (!gotDown[0]) s.setSoTimeout(0);
          gotDown[0] = true;
          listener.onData(buf, 0, n);
        }
      } catch (IOException ignored) {}
      // SNI-reset pattern: client sent data, nothing came back, died
      // fast -> next retry for this Muse domain uses 随机中继出口.
      if (muse && sentUp[0] && !gotDown[0]) {
        directBadUntil.put(host, System.currentTimeMillis() + 120_000);
      }
      listener.onClosed();
    }, "reroute-direct");
    reader.setDaemon(true);
    reader.start();
    return new RerouteEngine.Upstream() {
      public void write(byte[] data, int off, int len) throws IOException {
        sentUp[0] = true;
        OutputStream out = s.getOutputStream();
        out.write(data, off, len);
        out.flush();
      }
      public void closeWrite() {
        try { s.shutdownOutput(); } catch (IOException ignored) {}
      }
      public void close() {
        try { s.close(); } catch (IOException ignored) {}
      }
      public String route() { return "direct"; }
    };
  }

  /** 随机中继出口: paired Muse registers an egress mux with the
   *  app-generated relay; original host/SNI end to end, no CA. */
  RerouteEngine.Upstream wsEgress(String host, int port,
      RerouteEngine.UpstreamListener listener) throws IOException {
    if (Store.clients(this).length() == 0)
      throw new IOException("还没配对，随机中继出口不可用（先配对）");
    return AppRelay.takeEgress(host, port, listener);
  }

  static String readHttpHead(InputStream in) throws IOException {
    ByteArrayOutputStream head = new ByteArrayOutputStream();
    int matched = 0;
    int b;
    while ((b = in.read()) >= 0) {
      head.write(b);
      if (head.size() > 16384) throw new IOException("出口握手响应过大");
      if ((matched == 0 && b == '\r') || (matched == 1 && b == '\n')
          || (matched == 2 && b == '\r')) matched++;
      else if (matched == 3 && b == '\n') break;
      else matched = b == '\r' ? 1 : 0;
    }
    String text = head.toString("UTF-8");
    int eol = text.indexOf("\r\n");
    return eol > 0 ? text.substring(0, eol) : text;
  }

  static byte[] randomBytes(int n) {
    byte[] b = new byte[n];
    new SecureRandom().nextBytes(b);
    return b;
  }

  RerouteEngine.UdpChannel openUdp(RerouteEngine.UdpListener listener)
      throws IOException {
    DatagramSocket socket = new DatagramSocket();
    protect(socket);
    Thread reader = new Thread(() -> {
      byte[] buf = new byte[65535];
      while (!socket.isClosed()) {
        DatagramPacket pkt = new DatagramPacket(buf, buf.length);
        try {
          socket.receive(pkt);
          listener.onData(pkt.getAddress().getAddress(), pkt.getPort(),
              pkt.getData(), pkt.getOffset(), pkt.getLength());
        } catch (IOException e) {
          break;
        }
      }
    }, "reroute-udp");
    reader.setDaemon(true);
    reader.start();
    return new RerouteEngine.UdpChannel() {
      public void send(byte[] dstIp, int dstPort, byte[] data, int off,
          int len) throws IOException {
        socket.send(new DatagramPacket(data, off, len,
            InetAddress.getByAddress(dstIp), dstPort));
      }
      public void close() { socket.close(); }
    };
  }

  /** RFC6455 client frames (masked) + incremental parser. */
  static class WsFrames {
    static class Frame { int opcode; byte[] payload; }
    byte[] buf = new byte[0];
    int fragOp = -1;
    ByteArrayOutputStream frags;

    static byte[] encode(byte[] payload, int opcode) {
      ByteArrayOutputStream out = new ByteArrayOutputStream();
      out.write(0x80 | opcode);
      int len = payload.length;
      if (len < 126) out.write(0x80 | len);
      else if (len < 65536) {
        out.write(0x80 | 126);
        out.write((len >> 8) & 255); out.write(len & 255);
      } else {
        out.write(0x80 | 127);
        for (int i = 7; i >= 0; i--) out.write((len >> (8 * i)) & 255);
      }
      byte[] mask = randomBytes(4);
      out.write(mask, 0, 4);
      for (int i = 0; i < len; i++) out.write(payload[i] ^ mask[i % 4]);
      return out.toByteArray();
    }

    List<Frame> push(byte[] data, int off, int len) throws IOException {
      byte[] merged = new byte[buf.length + len];
      System.arraycopy(buf, 0, merged, 0, buf.length);
      System.arraycopy(data, off, merged, buf.length, len);
      buf = merged;
      List<Frame> out = new ArrayList<>();
      while (true) {
        if (buf.length < 2) break;
        boolean fin = (buf[0] & 0x80) != 0;
        int opcode = buf[0] & 0x0F;
        boolean masked = (buf[1] & 0x80) != 0;
        long plen = buf[1] & 0x7F;
        int pos = 2;
        if (plen == 126) {
          if (buf.length < pos + 2) break;
          plen = ((buf[pos] & 255) << 8) | (buf[pos + 1] & 255);
          pos += 2;
        } else if (plen == 127) {
          if (buf.length < pos + 8) break;
          plen = 0;
          for (int i = 0; i < 8; i++) plen = (plen << 8) | (buf[pos + i] & 255);
          pos += 8;
        }
        if (plen > 4 * 1024 * 1024) throw new IOException("ws frame too large");
        byte[] mask = null;
        if (masked) {
          if (buf.length < pos + 4) break;
          mask = Arrays.copyOfRange(buf, pos, pos + 4);
          pos += 4;
        }
        if (buf.length < pos + plen) break;
        byte[] payload = Arrays.copyOfRange(buf, pos, pos + (int) plen);
        if (mask != null)
          for (int i = 0; i < payload.length; i++)
            payload[i] ^= mask[i % 4];
        buf = Arrays.copyOfRange(buf, pos + (int) plen, buf.length);
        if (opcode == 0) {
          if (frags == null) throw new IOException("ws bad fragment");
          frags.write(payload, 0, payload.length);
          if (fin) {
            Frame f = new Frame();
            f.opcode = fragOp; f.payload = frags.toByteArray();
            out.add(f);
            frags = null; fragOp = -1;
          }
        } else if ((opcode == 1 || opcode == 2) && !fin) {
          fragOp = opcode;
          frags = new ByteArrayOutputStream();
          frags.write(payload, 0, payload.length);
        } else {
          Frame f = new Frame();
          f.opcode = opcode; f.payload = payload;
          out.add(f);
        }
      }
      return out;
    }
  }

  // ------------------------------------------------------------ self-test
  /** 出口检测 (no TUN needed): direct TLS to a Muse domain vs VM
   *  egress WS+TLS, truthful timing/failure for the switch card. */
  public static String egressSelfTest(Context c) {
    String host = "api.muse.ai";
    StringBuilder b = new StringBuilder("检测结果：");
    long t0 = System.currentTimeMillis();
    try {
      Socket raw = new Socket();
      raw.connect(new InetSocketAddress(host, 443), 5000);
      SSLSocket tls = (SSLSocket) ((SSLSocketFactory) SSLSocketFactory.getDefault())
          .createSocket(raw, host, 443, true);
      tls.setSoTimeout(5000);
      tls.startHandshake();
      b.append("\n· 直连：通");
      tls.close();
    } catch (Exception e) {
      b.append("\n· 直连：不通，会自动走备用连接");
    }
    t0 = System.currentTimeMillis();
    if (!Store.hasRelay(c) || Store.roomId(c).isEmpty()
        || Store.clients(c).length() == 0) {
      b.append("\n· 备用连接：还没配对，先配对再测");
      return b.toString();
    }
    if (AppRelay.egressCount() == 0) {
      b.append("\n· 备用连接：还没准备好。让 Muse 按配对提示启动改道出口，再测");
      return b.toString();
    }
    // Reuse the service connector path without a running TUN: a
    // throwaway instance only for protect()-free WS dial (own app
    // traffic is not captured by our VPN, so no protect needed here;
    // when the VPN is on, allowed-app list still excludes this app).
    RerouteVpnService probe = instance != null ? instance
        : new RerouteVpnService();
    probe.attachBaseContext(c.getApplicationContext());
    final boolean[] closed = {false};
    try {
      RerouteEngine.Upstream up = probe.wsEgress(host, 443,
          new RerouteEngine.UpstreamListener() {
            public void onData(byte[] d, int o, int l) {}
            public void onClosed() { closed[0] = true; }
          });
      // wsEgress now waits for the Muse side to confirm its dial,
      // so reaching here means the egress really connected.
      b.append("\n· 备用连接：通");
      up.close();
    } catch (Exception e) {
      b.append("\n· 备用连接：不通。确认 Muse 在线，稍后再测");
    }
    return b.toString();
  }
}
