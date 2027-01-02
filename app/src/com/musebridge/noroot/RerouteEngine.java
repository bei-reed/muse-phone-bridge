package com.musebridge.noroot;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.nio.charset.StandardCharsets;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.Locale;
import java.util.Map;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;

/** TUN packet engine: DNS fake-IP + domain split, TCP proxy state
 *  machine, UDP NAT, QUIC/AAAA downgrade. Muse domains direct-first
 *  with VM-egress fallback via Connector; everything else direct.
 *  (Source recovered 2026-12-30 from the shipped v1.8.0 APK after
 *  the file went missing from the tree; logic unchanged.) */
public class RerouteEngine {
    static final int FAKE_BASE = -971898880;
    static final int FAKE_MASK = -131072;
    public volatile long bytesDown;
    public volatile long bytesUp;
    final Connector connector;
    public volatile long dnsQueries;
    final ExecutorService exec;
    public volatile long quicDropped;
    final PacketSink sink;
    public volatile long tcpConns;
    public volatile long tcpDirect;
    public volatile long tcpEgress;
    public volatile long tcpFailed;
    final UdpFactory udpFactory;
    public volatile long udpForwarded;
    public static final String[] MUSE_DOMAINS = {"muse.ai", "meta.ai",
            "facebook.com", "fbcdn.net", "meta.com"};
    public static final byte[] TUN_IP = {10, 88, 0, 2};
    public static final byte[] DNS_IP = {10, 88, 0, 1};
    final SecureRandom rnd = new SecureRandom();
    final Map<String, Integer> fakeByDomain = new ConcurrentHashMap();
    final Map<Integer, String> domainByFake = new ConcurrentHashMap();
    int fakeNext = 1;
    public volatile String lastRoute = "";
    public volatile String lastHost = "";
    public volatile String lastError = "";
    public volatile long startedAt = System.currentTimeMillis();
    final Map<String, TcpConn> tcp = new ConcurrentHashMap();
    final Map<String, UdpNat> udpNat = new ConcurrentHashMap();

    public interface Connector {
        Upstream connect(String str, int i, boolean z, UpstreamListener upstreamListener) throws IOException;
    }

    public interface PacketSink {
        void write(byte[] bArr);
    }

    public interface UdpChannel {
        void close();

        void send(byte[] bArr, int i, byte[] bArr2, int i2, int i3) throws IOException;
    }

    public interface UdpFactory {
        UdpChannel open(UdpListener udpListener) throws IOException;
    }

    public interface UdpListener {
        void onData(byte[] bArr, int i, byte[] bArr2, int i2, int i3);
    }

    public interface Upstream {
        void close();

        void closeWrite();

        String route();

        void write(byte[] bArr, int i, int i2) throws IOException;
    }

    public interface UpstreamListener {
        void onClosed();

        void onData(byte[] bArr, int i, int i2);
    }

    public static boolean isMuseHost(String str) {
        if (str == null) {
            return false;
        }
        String lowerCase = str.toLowerCase(Locale.US);
        if (lowerCase.endsWith(".")) {
            lowerCase = lowerCase.substring(0, lowerCase.length() - 1);
        }
        for (String str2 : MUSE_DOMAINS) {
            if (lowerCase.equals(str2) || lowerCase.endsWith("." + str2)) {
                return true;
            }
        }
        return false;
    }

    public RerouteEngine(PacketSink packetSink, Connector connector, UdpFactory udpFactory, ExecutorService executorService) {
        this.sink = packetSink;
        this.connector = connector;
        this.udpFactory = udpFactory;
        this.exec = executorService;
    }

    public void shutdown() {
        Iterator<TcpConn> it = this.tcp.values().iterator();
        while (it.hasNext()) {
            it.next().closeUpstream();
        }
        this.tcp.clear();
        Iterator<UdpNat> it2 = this.udpNat.values().iterator();
        while (it2.hasNext()) {
            it2.next().channel.close();
        }
        this.udpNat.clear();
    }

    synchronized int fakeIpFor(String str) {
        Integer num = this.fakeByDomain.get(str);
        if (num != null) {
            return num.intValue();
        }
        int i = this.fakeNext;
        int i2 = i + 1;
        this.fakeNext = i2;
        int i3 = (i & 131070) | FAKE_BASE;
        if (i2 > 131070) {
            this.fakeNext = 1;
        }
        this.fakeByDomain.put(str, Integer.valueOf(i3));
        this.domainByFake.put(Integer.valueOf(i3), str);
        return i3;
    }

    static boolean isFakeIp(int i) {
        return (i & FAKE_MASK) == FAKE_BASE;
    }

    public String domainForFake(int i) {
        return this.domainByFake.get(Integer.valueOf(i));
    }

    public void onPacket(byte[] bArr, int i) {
        if (i < 1) {
            return;
        }
        int i2 = (bArr[0] >> 4) & 15;
        try {
            if (i2 == 4) {
                onIpv4(bArr, i);
            } else if (i2 != 6) {
            } else {
                onIpv6(bArr, i);
            }
        } catch (Exception e) {
            this.lastError = "packet: " + e.getMessage();
        }
    }

    void onIpv4(byte[] bArr, int i) {
        int i2;
        if (i < 20 || (i2 = (bArr[0] & 15) * 4) < 20 || i < i2) {
            return;
        }
        int iU16 = u16(bArr, 2);
        if (iU16 <= i) {
            i = iU16;
        }
        int i3 = bArr[9] & 255;
        byte[] bArrCopyOfRange = Arrays.copyOfRange(bArr, 12, 16);
        byte[] bArrCopyOfRange2 = Arrays.copyOfRange(bArr, 16, 20);
        if ((u16(bArr, 6) & 8191) != 0 || (bArr[6] & 32) != 0) {
            return;
        }
        if (i3 != 6) {
            if (i3 == 17) {
                onUdp(4, bArrCopyOfRange, bArrCopyOfRange2, bArr, i2, i - i2);
                return;
            }
            return;
        }
        onTcp(4, bArrCopyOfRange, bArrCopyOfRange2, bArr, i2, i - i2);
    }

    void onIpv6(byte[] bArr, int i) {
        if (i < 40) {
            return;
        }
        int iMin = Math.min(i, u16(bArr, 4) + 40);
        int i2 = bArr[6] & 255;
        byte[] bArrCopyOfRange = Arrays.copyOfRange(bArr, 8, 24);
        byte[] bArrCopyOfRange2 = Arrays.copyOfRange(bArr, 24, 40);
        int i3 = 40;
        while (true) {
            if (i2 == 0 || i2 == 43 || i2 == 60) {
                if (i3 + 2 > iMin) {
                    return;
                }
                i2 = bArr[i3] & 255;
                i3 += ((bArr[i3 + 1] & 255) + 1) * 8;
            } else {
                if (i2 != 6) {
                    if (i2 == 17) {
                        onUdp(6, bArrCopyOfRange, bArrCopyOfRange2, bArr, i3, iMin - i3);
                        return;
                    }
                    return;
                }
                onTcp(6, bArrCopyOfRange, bArrCopyOfRange2, bArr, i3, iMin - i3);
                return;
            }
        }
    }

    public byte[] dnsResponse(byte[] bArr, int i, int i2) {
        int i3;
        if (i2 < 12 || u16(bArr, i + 4) < 1) {
            return null;
        }
        int i4 = i + 12;
        StringBuilder sb = new StringBuilder();
        int i5 = i4;
        while (true) {
            i3 = i + i2;
            if (i5 >= i3) {
                break;
            }
            int i6 = bArr[i5] & 255;
            if (i6 == 0) {
                i5++;
                break;
            }
            if ((i6 & 192) != 0) {
                return null;
            }
            int i7 = i5 + 1;
            if (i7 + i6 > i3) {
                return null;
            }
            if (sb.length() > 0) {
                sb.append('.');
            }
            sb.append(new String(bArr, i7, i6, StandardCharsets.US_ASCII));
            i5 += i6 + 1;
        }
        int i8 = i5 + 4;
        if (i8 > i3) {
            return null;
        }
        int iU16 = u16(bArr, i5);
        int iU17 = u16(bArr, i5 + 2);
        this.dnsQueries++;
        String lowerCase = sb.toString().toLowerCase(Locale.US);
        int i9 = (iU16 == 1 && iU17 == 1 && !lowerCase.isEmpty()) ? 1 : 0;
        ByteArrayOutputStream byteArrayOutputStream = new ByteArrayOutputStream();
        byteArrayOutputStream.write(bArr, i, 2);
        byteArrayOutputStream.write(129);
        byteArrayOutputStream.write(128 | (bArr[i + 2] & 1));
        byteArrayOutputStream.write(0);
        byteArrayOutputStream.write(1);
        byteArrayOutputStream.write(0);
        byteArrayOutputStream.write(i9);
        byteArrayOutputStream.write(0);
        byteArrayOutputStream.write(0);
        byteArrayOutputStream.write(0);
        byteArrayOutputStream.write(0);
        byteArrayOutputStream.write(bArr, i4, i8 - i4);
        if (i9 != 0) {
            int iFakeIpFor = fakeIpFor(lowerCase);
            byteArrayOutputStream.write(192);
            byteArrayOutputStream.write(12);
            byteArrayOutputStream.write(0);
            byteArrayOutputStream.write(1);
            byteArrayOutputStream.write(0);
            byteArrayOutputStream.write(1);
            byteArrayOutputStream.write(0);
            byteArrayOutputStream.write(0);
            byteArrayOutputStream.write(0);
            byteArrayOutputStream.write(60);
            byteArrayOutputStream.write(0);
            byteArrayOutputStream.write(4);
            byteArrayOutputStream.write((iFakeIpFor >> 24) & 255);
            byteArrayOutputStream.write((iFakeIpFor >> 16) & 255);
            byteArrayOutputStream.write((iFakeIpFor >> 8) & 255);
            byteArrayOutputStream.write(iFakeIpFor & 255);
        }
        return byteArrayOutputStream.toByteArray();
    }

    static class UdpNat {
        UdpChannel channel;
        volatile long lastUse = System.currentTimeMillis();
        volatile byte[] lastDstIp;
        volatile int lastDstPort;

        UdpNat() {
        }
    }

    void onUdp(final int i, final byte[] bArr, byte[] bArr2, byte[] bArr3, int i2, int i3) {
        byte[] address;
        String strDomainForFake;
        if (i3 < 8) {
            return;
        }
        final int iU16 = u16(bArr3, i2);
        int iU17 = u16(bArr3, i2 + 2);
        int iMin = Math.min(i3, u16(bArr3, i2 + 4));
        if (iMin < 8) {
            return;
        }
        byte[] bArrCopyOfRange = Arrays.copyOfRange(bArr3, i2 + 8, i2 + iMin);
        if (iU17 == 53) {
            byte[] bArrDnsResponse = dnsResponse(bArrCopyOfRange, 0, bArrCopyOfRange.length);
            if (bArrDnsResponse != null) {
                this.sink.write(buildUdp(i, bArr2, bArr, 53, iU16, bArrDnsResponse, 0, bArrDnsResponse.length));
                return;
            }
            return;
        }
        // Only the Muse app is captured, so dropping UDP/443 here
        // forces that app alone from QUIC to TCP, where DNS fake-IP
        // or SNI can classify the connection. Real-IP QUIC (DoH /
        // cached DNS) otherwise bypasses reroute entirely.
        if (iU17 == 443) {
            this.quicDropped++;
            return;
        }
        if (this.udpFactory == null) {
            return;
        }
        String str = i + ":" + ipStr(bArr) + ":" + iU16;
        UdpNat udpNat = this.udpNat.get(str);
        if (udpNat == null) {
            final UdpNat udpNat2 = new UdpNat();
            try {
                final int fVer = i;
                final byte[] fSrc = bArr;
                final int fSrcPort = iU16;
                udpNat2.channel = this.udpFactory.open(
                    (bArr4, i4, bArr5, i5, i6) ->
                        onUdpReply(udpNat2, fVer, fSrc, fSrcPort,
                            bArr4, i4, bArr5, i5, i6));
                UdpNat udpNatPutIfAbsent = this.udpNat.putIfAbsent(str, udpNat2);
                UdpNat udpNat3 = udpNatPutIfAbsent != null ? udpNatPutIfAbsent : udpNat2;
                if (udpNatPutIfAbsent != null) {
                    udpNat2.channel.close();
                }
                udpNat = udpNat3;
            } catch (IOException e) {
                this.lastError = "udp: " + e.getMessage();
                return;
            }
        }
        udpNat.lastUse = System.currentTimeMillis();
        udpNat.lastDstIp = bArr2;
        udpNat.lastDstPort = iU17;
        if (i == 4 && isFakeIp(ipInt(bArr2))) {
            String strDomainForFake2 = domainForFake(ipInt(bArr2));
            if (strDomainForFake2 == null) {
                return;
            }
            try {
                InetAddress[] allByName = InetAddress.getAllByName(strDomainForFake2);
                int length = allByName.length;
                int i4 = 0;
                while (true) {
                    if (i4 >= length) {
                        address = null;
                        break;
                    }
                    InetAddress inetAddress = allByName[i4];
                    if (inetAddress instanceof Inet4Address) {
                        address = inetAddress.getAddress();
                        break;
                    }
                    i4++;
                }
                if (address == null) {
                    return;
                }
            } catch (Exception e2) {
                return;
            }
        } else {
            address = bArr2;
        }
        try {
            udpNat.channel.send(address, iU17, bArrCopyOfRange, 0, bArrCopyOfRange.length);
            this.udpForwarded++;
        } catch (IOException e3) {
            this.lastError = "udp send: " + e3.getMessage();
        }
    }

    /* JADX INFO: Access modifiers changed from: private */
    public void onUdpReply(UdpNat udpNat, int i, byte[] bArr, int i2, byte[] bArr2, int i3, byte[] bArr3, int i4, int i5) {
        udpNat.lastUse = System.currentTimeMillis();
        byte[] bArrCopyOfRange = Arrays.copyOfRange(bArr3, i4, i4 + i5);
        // Reply source must be the address the app sent to (fake IP),
        // not the real upstream IP, or connected UDP drops it.
        byte[] srcIp = udpNat.lastDstIp != null ? udpNat.lastDstIp : bArr2;
        int srcPort = udpNat.lastDstIp != null ? udpNat.lastDstPort : i3;
        this.sink.write(buildUdp(i, srcIp, bArr, srcPort, i2, bArrCopyOfRange, 0, bArrCopyOfRange.length));
    }

    static class Seg {
        byte[] data;
        int retries;
        long sentAt = System.currentTimeMillis();
        long seq;

        Seg(long j, byte[] bArr) {
            this.seq = j;
            this.data = bArr;
        }
    }

    class TcpConn implements UpstreamListener {
        long clientIsn;
        long createdAt;
        final byte[] dstIp;
        final int dstPort;
        String host;
        final String key;
        long lastActivity;
        boolean muse;
        boolean sniffPending = false;
        boolean synAckSent = false;
        int clientWs = 0;
        final ByteArrayOutputStream sniffBuf = new ByteArrayOutputStream();
        long ourIsn;
        long rcvNext;
        long sndNext;
        long sndUnacked;
        boolean sniChecked;
        final byte[] srcIp;
        final int srcPort;
        volatile Upstream upstream;
        final int ver;
        volatile boolean connecting = true;
        volatile boolean established = false;
        volatile boolean clientFin = false;
        volatile boolean upstreamClosed = false;
        volatile boolean finSent = false;
        volatile boolean dead = false;
        int clientWindow = 65535;
        int mss = 1400;
        final TreeMap<Long, byte[]> outOfOrder = new TreeMap<>();
        final ArrayDeque<Seg> unacked = new ArrayDeque<>();
        final ArrayDeque<byte[]> pendingDown = new ArrayDeque<>();
        long pendingDownBytes = 0;

        TcpConn(int i, byte[] bArr, int i2, byte[] bArr2, int i3, String str, boolean z, long j) {
            long jCurrentTimeMillis = System.currentTimeMillis();
            this.createdAt = jCurrentTimeMillis;
            this.lastActivity = jCurrentTimeMillis;
            this.sniChecked = false;
            this.ver = i;
            this.srcIp = bArr;
            this.srcPort = i2;
            this.dstIp = bArr2;
            this.dstPort = i3;
            this.host = str;
            this.muse = z;
            this.clientIsn = j;
            this.rcvNext = j + 1;
            long jNextInt = ((long) RerouteEngine.this.rnd.nextInt()) & 4294967295L;
            this.ourIsn = jNextInt;
            this.sndNext = 1 + jNextInt;
            this.sndUnacked = jNextInt;
            this.key = i + ":" + RerouteEngine.ipStr(bArr) + ":" + i2 + ">" + RerouteEngine.ipStr(bArr2) + ":" + i3;
        }

        synchronized void sendPacket(int i, long j, long j2, byte[] bArr, int i2, int i3) {
            RerouteEngine.this.sink.write(RerouteEngine.buildTcp(this.ver, this.dstIp, this.srcIp, this.dstPort, this.srcPort, j, j2, i, 65535, bArr, i2, i3));
        }

        synchronized void sendAck() {
            sendPacket(16, this.sndNext, this.rcvNext, null, 0, 0);
        }

        void closeUpstream() {
            Upstream upstream = this.upstream;
            if (upstream != null) {
                upstream.close();
            }
        }

        synchronized void kill(boolean z) {
            if (this.dead) {
                return;
            }
            this.dead = true;
            if (z) {
                sendPacket(20, this.sndNext, this.rcvNext, null, 0, 0);
            }
            closeUpstream();
            RerouteEngine.this.tcp.remove(this.key);
        }

        @Override // com.musebridge.noroot.RerouteEngine.UpstreamListener
        public void onData(byte[] bArr, int i, int i2) {
            synchronized (this) {
                if (this.dead) {
                    return;
                }
                this.lastActivity = System.currentTimeMillis();
                long j = i2;
                RerouteEngine.this.bytesDown += j;
                this.pendingDown.add(Arrays.copyOfRange(bArr, i, i2 + i));
                this.pendingDownBytes += j;
                if (this.pendingDownBytes > 8 * 1024 * 1024) { kill(true); return; }
                if (this.established) flushDown();
            }
        }

        @Override // com.musebridge.noroot.RerouteEngine.UpstreamListener
        public void onClosed() {
            synchronized (this) {
                if (this.dead) {
                    return;
                }
                this.upstreamClosed = true;
                maybeSendFin();
            }
        }

        synchronized void flushDown() {
            while (!this.pendingDown.isEmpty()) {
                long jMax = Math.max(65536L, ((long) this.clientWindow) << this.clientWs) - (this.sndNext - this.sndUnacked);
                if (jMax <= 0) {
                    return;
                }
                // Poll first, then requeue only the unsent remainder.
                // Old code left the original chunk queued AND added
                // the remainder, so any downstream chunk > MSS was
                // resent forever and corrupted the TLS stream.
                byte[] bArrPeek = this.pendingDown.poll();
                int iMin = (int) Math.min(Math.min(bArrPeek.length, this.mss), jMax);
                byte[] bArrCopyOfRange = Arrays.copyOfRange(bArrPeek, 0, iMin);
                if (iMin < bArrPeek.length) {
                    this.pendingDown.addFirst(Arrays.copyOfRange(bArrPeek, iMin, bArrPeek.length));
                }
                long j = iMin;
                this.pendingDownBytes -= j;
                this.unacked.add(new Seg(this.sndNext, bArrCopyOfRange));
                sendPacket(24, this.sndNext, this.rcvNext, bArrCopyOfRange, 0, bArrCopyOfRange.length);
                this.sndNext += j;
            }
            maybeSendFin();
        }

        synchronized void maybeSendFin() {
            if (this.upstreamClosed && this.established && !this.finSent && this.pendingDown.isEmpty()) {
                this.finSent = true;
                sendPacket(17, this.sndNext, this.rcvNext, null, 0, 0);
                this.sndNext++;
            }
        }

        synchronized void onAck(long j) {
            if (j > this.sndUnacked && j <= this.sndNext) {
                this.sndUnacked = j;
                while (!this.unacked.isEmpty()) {
                    Seg segPeek = this.unacked.peek();
                    if (segPeek.seq + ((long) segPeek.data.length) > j) {
                        break;
                    } else {
                        this.unacked.poll();
                    }
                }
                flushDown();
            }
            if (this.finSent && this.clientFin && this.sndUnacked >= this.sndNext) {
                kill(false);
            }
        }

        synchronized void deliverToUpstream(byte[] bArr) {
            if (this.sniffPending) {
                this.sniffBuf.write(bArr, 0, bArr.length);
                RerouteEngine.this.bytesUp += (long) bArr.length;
                RerouteEngine.this.maybeFinishSniff(this);
                return;
            }
            if (!this.sniChecked) {
                this.sniChecked = true;
                String sni = RerouteEngine.parseSni(bArr, 0, bArr.length);
                if (sni != null) {
                    RerouteEngine.this.lastHost = sni;
                }
            }
            Upstream upstream = this.upstream;
            if (upstream == null) {
                return;
            }
            try {
                upstream.write(bArr, 0, bArr.length);
                RerouteEngine.this.bytesUp += (long) bArr.length;
            } catch (IOException e) {
                RerouteEngine.this.lastError = "upstream write: " + e.getMessage();
                kill(true);
            }
        }
    }

    void onTcp(int i, byte[] bArr, byte[] bArr2, byte[] bArr3, int i2, int i3) {
        String strIpStr;
        boolean zIsMuseHost;
        if (i3 < 20) {
            return;
        }
        int iU16 = u16(bArr3, i2);
        int iU17 = u16(bArr3, i2 + 2);
        long jU32 = u32(bArr3, i2 + 4);
        long jU33 = u32(bArr3, i2 + 8);
        int i4 = ((bArr3[i2 + 12] >> 4) & 15) * 4;
        if (i4 >= 20 && i3 >= i4) {
            int i5 = bArr3[i2 + 13] & 255;
            int iU18 = u16(bArr3, i2 + 14);
            byte[] bArrCopyOfRange = Arrays.copyOfRange(bArr3, i2 + i4, i3 + i2);
            String str = i + ":" + ipStr(bArr) + ":" + iU16 + ">" + ipStr(bArr2) + ":" + iU17;
            TcpConn tcpConn = this.tcp.get(str);
            if ((i5 & 4) != 0) {
                if (tcpConn != null) {
                    tcpConn.kill(false);
                    return;
                }
                return;
            }
            if ((i5 & 2) != 0 && (i5 & 16) == 0) {
                if (tcpConn != null) {
                    return;
                }
                boolean knownDomain = false;
                if (i == 4 && isFakeIp(ipInt(bArr2))) {
                    String strDomainForFake = domainForFake(ipInt(bArr2));
                    if (strDomainForFake != null) {
                        strIpStr = strDomainForFake;
                        zIsMuseHost = isMuseHost(strDomainForFake);
                        knownDomain = true;
                    } else {
                        // Stale fake IP cached across a VPN restart:
                        // do not RST. Sniff SNI/Host from the first
                        // payload and classify by name instead.
                        strIpStr = ipStr(bArr2);
                        zIsMuseHost = false;
                    }
                } else {
                    // Real IP: system DNS was bypassed (DoH, cached
                    // DNS, private DNS) or the app dialed an IP.
                    // Domain split by fake-IP never sees this, so
                    // 443/80 connections are SNI/Host-sniffed below
                    // before any upstream is chosen.
                    strIpStr = ipStr(bArr2);
                    zIsMuseHost = false;
                }
                String str2 = strIpStr;
                final TcpConn tcpConn2 = new TcpConn(i, bArr, iU16, bArr2, iU17, str2, zIsMuseHost, jU32);
                tcpConn2.clientWindow = iU18;
                tcpConn2.clientWs = parseWindowScale(bArr3, i2, i4);
                tcpConn2.mss = parseMss(bArr3, i2, i4);
                this.tcp.put(str, tcpConn2);
                this.tcpConns++;
                this.lastHost = str2;
                final boolean z = iU17 == 53 && i == 4 && Arrays.equals(bArr2, DNS_IP);
                if (!knownDomain && !z && (iU17 == 443 || iU17 == 80)) {
                    // Answer SYN locally, buffer the first payload,
                    // classify by SNI (443) / Host (80), only then
                    // connect upstream. Without this, real-IP Muse
                    // traffic was direct-only and reroute did
                    // nothing for it.
                    synchronized (tcpConn2) {
                        tcpConn2.sniffPending = true;
                        tcpConn2.established = true;
                        tcpConn2.synAckSent = true;
                        tcpConn2.sendPacket(18, tcpConn2.ourIsn,
                            tcpConn2.rcvNext, null, 0, 0);
                    }
                } else {
                    this.exec.execute(() -> connectTcpAsync(z, tcpConn2, null));
                }
                return;
            }
            if (tcpConn == null) {
                this.sink.write(buildTcp(i, bArr2, bArr, iU17, iU16, jU33, jU32 + ((long) Math.max(1, bArrCopyOfRange.length)), 20, 0, null, 0, 0));
                return;
            }
            synchronized (tcpConn) {
                if (tcpConn.dead) {
                    return;
                }
                tcpConn.lastActivity = System.currentTimeMillis();
                tcpConn.clientWindow = iU18;
                if ((i5 & 16) != 0) {
                    tcpConn.onAck(jU33);
                }
                if (bArrCopyOfRange.length > 0 && tcpConn.established) {
                    if (jU32 == tcpConn.rcvNext) {
                        tcpConn.rcvNext += (long) bArrCopyOfRange.length;
                        tcpConn.deliverToUpstream(bArrCopyOfRange);
                        while (true) {
                            byte[] bArrRemove = tcpConn.outOfOrder.remove(Long.valueOf(tcpConn.rcvNext));
                            if (bArrRemove == null) {
                                break;
                            }
                            tcpConn.rcvNext += (long) bArrRemove.length;
                            tcpConn.deliverToUpstream(bArrRemove);
                        }
                        tcpConn.sendAck();
                    } else if (jU32 < tcpConn.rcvNext) {
                        long j = tcpConn.rcvNext - jU32;
                        if (j < bArrCopyOfRange.length) {
                            byte[] bArrCopyOfRange2 = Arrays.copyOfRange(bArrCopyOfRange, (int) j, bArrCopyOfRange.length);
                            tcpConn.rcvNext += (long) bArrCopyOfRange2.length;
                            tcpConn.deliverToUpstream(bArrCopyOfRange2);
                        }
                        tcpConn.sendAck();
                    } else {
                        if (tcpConn.outOfOrder.size() < 64) {
                            tcpConn.outOfOrder.put(Long.valueOf(jU32), bArrCopyOfRange);
                        }
                        tcpConn.sendAck();
                    }
                }
                if ((i5 & 1) != 0) {
                    long length = jU32 + ((long) bArrCopyOfRange.length);
                    if (length == tcpConn.rcvNext || tcpConn.clientFin) {
                        if (!tcpConn.clientFin) {
                            tcpConn.clientFin = true;
                            tcpConn.rcvNext = length + 1;
                            Upstream upstream = tcpConn.upstream;
                            if (upstream != null) {
                                upstream.closeWrite();
                            }
                        }
                        tcpConn.sendAck();
                        tcpConn.maybeSendFin();
                        if (tcpConn.finSent && tcpConn.sndUnacked >= tcpConn.sndNext) {
                            tcpConn.kill(false);
                        }
                    } else {
                        tcpConn.sendAck();
                    }
                }
            }
        }
    }

    /* JADX INFO: Access modifiers changed from: private */
    public void connectTcpAsync(boolean z, TcpConn tcpConn, byte[] initial) {
        try {
            Upstream upstreamDnsTcpUpstream = z ? dnsTcpUpstream(tcpConn) : this.connector.connect(tcpConn.host, tcpConn.dstPort, tcpConn.muse, tcpConn);
            synchronized (tcpConn) {
                if (tcpConn.dead) {
                    upstreamDnsTcpUpstream.close();
                    return;
                }
                tcpConn.upstream = upstreamDnsTcpUpstream;
                tcpConn.connecting = false;
                tcpConn.established = true;
                if ("egress".equals(upstreamDnsTcpUpstream.route())) {
                    this.tcpEgress++;
                } else {
                    this.tcpDirect++;
                }
                this.lastRoute = upstreamDnsTcpUpstream.route();
                this.lastHost = tcpConn.host;
                if (!tcpConn.synAckSent) {
                    tcpConn.synAckSent = true;
                    tcpConn.sendPacket(18, tcpConn.ourIsn, tcpConn.rcvNext, null, 0, 0);
                }
                if (initial != null && initial.length > 0)
                    upstreamDnsTcpUpstream.write(initial, 0, initial.length);
                tcpConn.flushDown();
            }
        } catch (Exception e) {
            this.tcpFailed++;
            this.lastError = tcpConn.host + ":" + tcpConn.dstPort + " " + e.getMessage();
            synchronized (tcpConn) {
                tcpConn.connecting = false;
                tcpConn.kill(true);
            }
        }
    }


    /** First payload of a real-IP 443/80 connection arrived: classify
     *  by SNI / Host, then connect upstream and replay the buffer.
     *  Muse names go through the connector as muse=true (egress
     *  first when registered); anything else keeps the original IP
     *  as host so direct dialing is unchanged. */
    void maybeFinishSniff(TcpConn tcpConn) {
        byte[] buf = tcpConn.sniffBuf.toByteArray();
        String name = null;
        boolean decided = false;
        if (tcpConn.dstPort == 443) {
            if (buf.length >= 5 && (buf[0] & 255) == 22) {
                int recLen = u16(buf, 3) + 5;
                if (buf.length >= recLen) {
                    name = parseSni(buf, 0, recLen);
                    decided = true;
                } else if (buf.length >= 16384) {
                    decided = true;
                }
            } else if (buf.length >= 5) {
                decided = true; // not TLS: leave as direct IP
            }
        } else if (tcpConn.dstPort == 80) {
            String head = new String(buf, StandardCharsets.ISO_8859_1);
            int end = head.indexOf("\r\n\r\n");
            if (end >= 0 || buf.length >= 16384) {
                decided = true;
                for (String line : head.split("\r\n")) {
                    if (line.toLowerCase(Locale.US).startsWith("host:")) {
                        name = line.substring(5).trim().toLowerCase(Locale.US);
                        int colon = name.indexOf(':');
                        if (colon > 0) name = name.substring(0, colon);
                        break;
                    }
                }
            }
        } else {
            decided = true;
        }
        if (!decided) return;
        tcpConn.sniffPending = false;
        tcpConn.sniChecked = true;
        if (name != null && !name.isEmpty()) {
            this.lastHost = name;
            if (isMuseHost(name)) {
                tcpConn.host = name;
                tcpConn.muse = true;
            }
        }
        byte[] initial = buf;
        this.exec.execute(() -> connectTcpAsync(false, tcpConn, initial));
    }

    static int parseWindowScale(byte[] bArr, int i, int i2) {
        int i6 = i + 20;
        int i7 = i + i2;
        while (i6 < i7 && (bArr[i6] & 255) != 0) {
            int kind = bArr[i6] & 255;
            if (kind == 1) { i6++; continue; }
            if (i6 + 1 >= i7) break;
            int len = bArr[i6 + 1] & 255;
            if (len < 2 || i6 + len > i7) break;
            if (kind == 3 && len == 3)
                return Math.min(14, bArr[i6 + 2] & 255);
            i6 += len;
        }
        return 0;
    }

    Upstream dnsTcpUpstream(final TcpConn tcpConn) {
        return new Upstream() { // from class: com.musebridge.noroot.RerouteEngine.1
            final ByteArrayOutputStream buf = new ByteArrayOutputStream();

            @Override // com.musebridge.noroot.RerouteEngine.Upstream
            public void write(byte[] bArr, int i, int i2) {
                int iU16;
                int iU17;
                this.buf.write(bArr, i, i2);
                byte[] byteArray = this.buf.toByteArray();
                int i3 = 0;
                while (byteArray.length - i3 >= 2 && byteArray.length - i3 >= (iU17 = (iU16 = RerouteEngine.u16(byteArray, i3)) + 2)) {
                    byte[] bArrDnsResponse = RerouteEngine.this.dnsResponse(byteArray, i3 + 2, iU16);
                    if (bArrDnsResponse != null) {
                        int length = bArrDnsResponse.length + 2;
                        byte[] bArr2 = new byte[length];
                        bArr2[0] = (byte) (bArrDnsResponse.length >> 8);
                        bArr2[1] = (byte) bArrDnsResponse.length;
                        System.arraycopy(bArrDnsResponse, 0, bArr2, 2, bArrDnsResponse.length);
                        tcpConn.onData(bArr2, 0, length);
                    }
                    i3 += iU17;
                }
                this.buf.reset();
                if (i3 < byteArray.length) {
                    this.buf.write(byteArray, i3, byteArray.length - i3);
                }
            }

            @Override // com.musebridge.noroot.RerouteEngine.Upstream
            public void closeWrite() {
                tcpConn.onClosed();
            }

            @Override // com.musebridge.noroot.RerouteEngine.Upstream
            public void close() {
            }

            @Override // com.musebridge.noroot.RerouteEngine.Upstream
            public String route() {
                return "direct";
            }
        };
    }

    public void tick() {
        long jCurrentTimeMillis = System.currentTimeMillis();
        for (TcpConn tcpConn : new ArrayList<>(this.tcp.values())) {
            synchronized (tcpConn) {
                if (!tcpConn.dead) {
                    Seg segPeek = tcpConn.unacked.peek();
                    if (segPeek != null && jCurrentTimeMillis - segPeek.sentAt > 1000 && segPeek.retries < 8) {
                        segPeek.retries++;
                        segPeek.sentAt = jCurrentTimeMillis;
                        tcpConn.sendPacket(24, segPeek.seq, tcpConn.rcvNext, segPeek.data, 0, segPeek.data.length);
                    }
                    if (jCurrentTimeMillis - tcpConn.lastActivity > 300000) {
                        tcpConn.kill(true);
                    } else if (tcpConn.connecting && jCurrentTimeMillis - tcpConn.createdAt > 30000) {
                        tcpConn.kill(true);
                    }
                }
            }
        }
        for (Map.Entry<String, UdpNat> entry : new ArrayList<>(this.udpNat.entrySet())) {
            if (jCurrentTimeMillis - ((UdpNat) entry.getValue()).lastUse > 120000) {
                ((UdpNat) entry.getValue()).channel.close();
                this.udpNat.remove(entry.getKey());
            }
        }
    }

    public static String parseSni(byte[] bArr, int i, int i2) {
        if (i2 >= 43) {
            try {
                if ((bArr[i] & 255) == 22) {
                    int i3 = i + 5;
                    if ((bArr[i3] & 255) != 1) {
                        return null;
                    }
                    int i4 = i3 + 4 + 34;
                    int i5 = i4 + (bArr[i4] & 255) + 1;
                    int iU16 = i5 + u16(bArr, i5) + 2;
                    int i6 = iU16 + (bArr[iU16] & 255) + 1;
                    int iU17 = u16(bArr, i6);
                    int i7 = i6 + 2;
                    int iMin = Math.min(i + i2, iU17 + i7);
                    while (true) {
                        int i8 = i7 + 4;
                        if (i8 > iMin) {
                            return null;
                        }
                        int iU18 = u16(bArr, i7);
                        int iU19 = u16(bArr, i7 + 2);
                        if (iU18 == 0) {
                            int i9 = i8 + 2;
                            int i10 = i9 + 3;
                            int i11 = i8 + iU19;
                            if (i10 > i11) {
                                return null;
                            }
                            int i12 = bArr[i9] & 255;
                            int iU110 = u16(bArr, i9 + 1);
                            if (i12 == 0 && i10 + iU110 <= i11) {
                                return new String(bArr, i10, iU110, StandardCharsets.US_ASCII).toLowerCase(Locale.US);
                            }
                            return null;
                        }
                        i7 = iU19 + i8;
                    }
                }
            } catch (Exception e) {
                return null;
            }
        }
        return null;
    }

    static int parseMss(byte[] bArr, int i, int i2) {
        int i3;
        int i4;
        int i5;
        int i6 = i + 20;
        int i7 = i + i2;
        while (i6 < i7 && (i3 = bArr[i6] & 255) != 0) {
            if (i3 != 1) {
                int i8 = i6 + 1;
                if (i8 >= i7 || (i4 = bArr[i8] & 255) < 2 || (i5 = i6 + i4) > i7) {
                    break;
                }
                if (i3 == 2 && i4 == 4) {
                    return Math.max(536, Math.min(1400, u16(bArr, i6 + 2)));
                }
                i6 = i5;
            } else {
                i6++;
            }
        }
        return 1400;
    }

    static int u16(byte[] bArr, int i) {
        return (bArr[i + 1] & 255) | ((bArr[i] & 255) << 8);
    }

    static long u32(byte[] bArr, int i) {
        return ((long) (bArr[i + 3] & 255)) | (((long) (bArr[i] & 255)) << 24) | ((long) ((bArr[i + 1] & 255) << 16)) | ((long) ((bArr[i + 2] & 255) << 8));
    }

    static int ipInt(byte[] bArr) {
        return (bArr[3] & 255) | ((bArr[0] & 255) << 24) | ((bArr[1] & 255) << 16) | ((bArr[2] & 255) << 8);
    }

    static String ipStr(byte[] bArr) {
        try {
            return InetAddress.getByAddress(bArr).getHostAddress();
        } catch (Exception e) {
            return Arrays.toString(bArr);
        }
    }

    static long checksum(byte[] bArr, int i, int i2, long j) {
        while (i2 > 1) {
            j += (long) (((bArr[i] & 255) << 8) | (bArr[i + 1] & 255));
            i += 2;
            i2 -= 2;
        }
        if (i2 == 1) {
            j += (long) ((bArr[i] & 255) << 8);
        }
        while (true) {
            long j2 = j >> 16;
            if (j2 == 0) {
                return j;
            }
            j = (j & 65535) + j2;
        }
    }

    static int finishChecksum(long j) {
        int i = ((int) (j ^ (-1))) & 65535;
        if (i == 0) {
            return 65535;
        }
        return i;
    }

    static byte[] buildIp(int i, byte[] bArr, byte[] bArr2, int i2, byte[] bArr3) {
        if (i == 4) {
            int length = bArr3.length + 20;
            byte[] bArr4 = new byte[length];
            bArr4[0] = 69;
            bArr4[2] = (byte) (length >> 8);
            bArr4[3] = (byte) length;
            bArr4[6] = 64;
            bArr4[8] = 64;
            bArr4[9] = (byte) i2;
            System.arraycopy(bArr, 0, bArr4, 12, 4);
            System.arraycopy(bArr2, 0, bArr4, 16, 4);
            int iFinishChecksum = finishChecksum(checksum(bArr4, 0, 20, 0L));
            bArr4[10] = (byte) (iFinishChecksum >> 8);
            bArr4[11] = (byte) iFinishChecksum;
            System.arraycopy(bArr3, 0, bArr4, 20, bArr3.length);
            return bArr4;
        }
        byte[] bArr5 = new byte[bArr3.length + 40];
        bArr5[0] = 96;
        bArr5[4] = (byte) (bArr3.length >> 8);
        bArr5[5] = (byte) bArr3.length;
        bArr5[6] = (byte) i2;
        bArr5[7] = 64;
        System.arraycopy(bArr, 0, bArr5, 8, 16);
        System.arraycopy(bArr2, 0, bArr5, 24, 16);
        System.arraycopy(bArr3, 0, bArr5, 40, bArr3.length);
        return bArr5;
    }

    static byte[] buildTcp(int i, byte[] bArr, byte[] bArr2, int i2, int i3, long j, long j2, int i4, int i5, byte[] bArr3, int i6, int i7) {
        boolean z = (i4 & 2) != 0;
        int i8 = z ? 32 : 20;
        int i9 = i8 + i7;
        byte[] bArr4 = new byte[i9];
        bArr4[0] = (byte) (i2 >> 8);
        bArr4[1] = (byte) i2;
        bArr4[2] = (byte) (i3 >> 8);
        bArr4[3] = (byte) i3;
        put32(bArr4, 4, j);
        put32(bArr4, 8, j2);
        bArr4[12] = (byte) ((i8 / 4) << 4);
        bArr4[13] = (byte) i4;
        bArr4[14] = (byte) (i5 >> 8);
        bArr4[15] = (byte) i5;
        if (z) {
            // MSS 1400, window scale 7 (advertised 65535 << 7),
            // SACK permitted, NOP padding. Without window scaling
            // one connection was capped at 64KB per mux RTT.
            bArr4[20] = 2; bArr4[21] = 4; bArr4[22] = 5; bArr4[23] = 120;
            bArr4[24] = 3; bArr4[25] = 3; bArr4[26] = 7; bArr4[27] = 1;
            bArr4[28] = 4; bArr4[29] = 2; bArr4[30] = 1; bArr4[31] = 1;
        }
        if (i7 > 0) {
            System.arraycopy(bArr3, i6, bArr4, i8, i7);
        }
        int iFinishChecksum = finishChecksum(checksum(bArr4, 0, i9, pseudoSum(i, bArr, bArr2, 6, i9)));
        bArr4[16] = (byte) (iFinishChecksum >> 8);
        bArr4[17] = (byte) iFinishChecksum;
        return buildIp(i, bArr, bArr2, 6, bArr4);
    }

    static byte[] buildUdp(int i, byte[] bArr, byte[] bArr2, int i2, int i3, byte[] bArr3, int i4, int i5) {
        int i6 = i5 + 8;
        byte[] bArr4 = new byte[i6];
        bArr4[0] = (byte) (i2 >> 8);
        bArr4[1] = (byte) i2;
        bArr4[2] = (byte) (i3 >> 8);
        bArr4[3] = (byte) i3;
        bArr4[4] = (byte) (i6 >> 8);
        bArr4[5] = (byte) i6;
        System.arraycopy(bArr3, i4, bArr4, 8, i5);
        int iFinishChecksum = finishChecksum(checksum(bArr4, 0, i6, pseudoSum(i, bArr, bArr2, 17, i6)));
        bArr4[6] = (byte) (iFinishChecksum >> 8);
        bArr4[7] = (byte) iFinishChecksum;
        return buildIp(i, bArr, bArr2, 17, bArr4);
    }

    static long pseudoSum(int i, byte[] bArr, byte[] bArr2, int i2, int i3) {
        return checksum(bArr2, 0, bArr2.length, checksum(bArr, 0, bArr.length, 0L)) + ((long) (i2 + i3));
    }

    static void put32(byte[] bArr, int i, long j) {
        bArr[i] = (byte) (j >> 24);
        bArr[i + 1] = (byte) (j >> 16);
        bArr[i + 2] = (byte) (j >> 8);
        bArr[i + 3] = (byte) j;
    }
}
