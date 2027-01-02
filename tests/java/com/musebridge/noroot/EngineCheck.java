package com.musebridge.noroot;
import java.util.*;
import java.util.concurrent.*;
public class EngineCheck {
  static int pass=0, fail=0;
  static void ck(String n, boolean ok){ if(ok)pass++; else {fail++; System.out.println("FAIL "+n);} }
  public static void main(String[] a) throws Exception {
    ck("muse.ai", RerouteEngine.isMuseHost("api.muse.ai"));
    ck("meta.ai", RerouteEngine.isMuseHost("meta.ai"));
    ck("graph", RerouteEngine.isMuseHost("graph.facebook.com"));
    ck("hatch-api fb", RerouteEngine.isMuseHost("hatch-api.facebook.com"));
    ck("fbcdn", RerouteEngine.isMuseHost("scontent.fbcdn.net"));
    ck("meta.com", RerouteEngine.isMuseHost("www.meta.com"));
    ck("not evil-muse", !RerouteEngine.isMuseHost("evil-muse.ai"));
    ck("not example", !RerouteEngine.isMuseHost("example.com"));
    ck("null host", !RerouteEngine.isMuseHost(null));
    // DNS query packet -> fake IP answer via onPacket
    List<byte[]> out=new ArrayList<>();
    ExecutorService ex=Executors.newCachedThreadPool();
    RerouteEngine e=new RerouteEngine(out::add,
      (h,p,m,l)->{ throw new java.io.IOException("no upstream in check"); },
      l->{ throw new java.io.IOException("no udp"); }, ex);
    // build DNS A query for api.muse.ai to 10.88.0.1:53 from 10.88.0.2:12345
    byte[] dns=dnsQuery("api.muse.ai",1);
    byte[] pkt=udpPacket(new byte[]{10,88,0,2},12345,new byte[]{10,88,0,1},53,dns);
    e.onPacket(pkt,pkt.length);
    ck("dns answered", out.size()==1);
    ck("dnsQueries=1", e.dnsQueries==1);
    if(!out.isEmpty()){
      byte[] r=out.get(0);
      // answer IP last 4 bytes should be fake range
      int ip=((r[r.length-4]&255)<<24)|((r[r.length-3]&255)<<16)|((r[r.length-2]&255)<<8)|(r[r.length-1]&255);
      ck("fake ip range", RerouteEngine.isFakeIp(ip));
      ck("fake maps back", "api.muse.ai".equals(e.domainForFake(ip)));
    }
    // AAAA downgrade: answer with no AAAA (empty) or NODATA
    out.clear();
    byte[] dns6=dnsQuery("api.muse.ai",28);
    byte[] pkt6=udpPacket(new byte[]{10,88,0,2},12346,new byte[]{10,88,0,1},53,dns6);
    e.onPacket(pkt6,pkt6.length);
    ck("aaaa answered downgrade", out.size()==1);
    // SNI parse: build minimal ClientHello with SNI api.muse.ai
    byte[] hello=clientHello("api.muse.ai");
    ck("sni parse", "api.muse.ai".equals(RerouteEngine.parseSni(hello,0,hello.length)));
    ck("sni garbage null", RerouteEngine.parseSni(new byte[]{1,2,3},0,3)==null);

    // --- TCP data plane: >MSS downstream chunk must be sent once,
    // in order, exactly (old flushDown resent the original chunk
    // forever and corrupted TLS streams).
    {
      List<byte[]> out2 = Collections.synchronizedList(new ArrayList<>());
      ExecutorService ex2 = Executors.newCachedThreadPool();
      final RerouteEngine.UpstreamListener[] lis = new RerouteEngine.UpstreamListener[1];
      RerouteEngine e2 = new RerouteEngine(out2::add,
        (h, pr, m, l) -> {
          lis[0] = l;
          return new RerouteEngine.Upstream() {
            public void write(byte[] d, int o, int n) {}
            public void closeWrite() {}
            public void close() {}
            public String route() { return "egress"; }
          };
        },
        l -> { throw new java.io.IOException("no udp"); }, ex2);
      // DNS first so api.muse.ai maps to a fake IP
      byte[] q = dnsQuery("api.muse.ai", 1);
      byte[] qp = udpPacket(new byte[]{10,88,0,2}, 12347,
          new byte[]{10,88,0,1}, 53, q);
      e2.onPacket(qp, qp.length);
      byte[] dnsResp = out2.get(out2.size() - 1);
      byte[] fake = Arrays.copyOfRange(dnsResp, dnsResp.length - 4, dnsResp.length);
      out2.clear();
      // SYN from 10.88.0.2:40000 to fake:443, ISN 1000, WS option 7
      byte[] syn = tcpPacket(new byte[]{10,88,0,2}, 40000, fake, 443,
          1000, 0, 0x02, null, true);
      e2.onPacket(syn, syn.length);
      Thread.sleep(300);
      ck("syn-ack sent", out2.size() == 1
          && (out2.get(0)[33] & 0x12) == 0x12);
      // SYN-ACK must carry window-scale option
      boolean wsOpt = false;
      if (!out2.isEmpty()) {
        byte[] sa = out2.get(0);
        int hl = ((sa[32] >> 4) & 15) * 4;
        for (int i = 40; i + 2 < 20 + hl; i++)
          if (sa[i] == 3 && sa[i+1] == 3 && sa[i+2] == 7) wsOpt = true;
      }
      ck("syn-ack window scale", wsOpt);
      out2.clear();
      // downstream 4000 bytes in one chunk
      byte[] big = new byte[4000];
      for (int i = 0; i < big.length; i++) big[i] = (byte) (i % 251);
      lis[0].onData(big, 0, big.length);
      int total = 0; boolean ordered = true; int expect = 0;
      for (byte[] pkt2 : new ArrayList<>(out2)) {
        int hl = ((pkt2[32] >> 4) & 15) * 4;
        int plen = pkt2.length - 20 - hl;
        total += plen;
        for (int i = 0; i < plen; i++)
          if (pkt2[20 + hl + i] != (byte) (expect++ % 251)) ordered = false;
      }
      ck("big chunk exact bytes", total == 4000);
      ck("big chunk ordered", ordered);
      e2.shutdown(); ex2.shutdownNow();
    }
    // --- Real-IP SNI sniff: TCP to a real IP:443 with ClientHello
    // SNI api.muse.ai must reach connector as muse host.
    {
      List<byte[]> out3 = Collections.synchronizedList(new ArrayList<>());
      ExecutorService ex3 = Executors.newCachedThreadPool();
      final String[] seenHost = new String[1];
      final boolean[] seenMuse = new boolean[1];
      final ByteArrayOutputStreamShim up = new ByteArrayOutputStreamShim();
      RerouteEngine e3 = new RerouteEngine(out3::add,
        (h, pr, m, l) -> {
          seenHost[0] = h; seenMuse[0] = m;
          return new RerouteEngine.Upstream() {
            public void write(byte[] d, int o, int n) { up.write(d, o, n); }
            public void closeWrite() {}
            public void close() {}
            public String route() { return "egress"; }
          };
        },
        l -> { throw new java.io.IOException("no udp"); }, ex3);
      byte[] realIp = new byte[]{1, 2, 3, 4};
      byte[] syn = tcpPacket(new byte[]{10,88,0,2}, 40001, realIp, 443,
          2000, 0, 0x02, null, false);
      e3.onPacket(syn, syn.length);
      ck("sniff syn-ack immediate", out3.size() == 1);
      byte[] hello2 = clientHello("api.muse.ai");
      // ACK of SYN-ACK (seq 2001) + ClientHello payload; our ISN unknown,
      // ack value is not validated for data delivery.
      byte[] data = tcpPacket(new byte[]{10,88,0,2}, 40001, realIp, 443,
          2001, 1, 0x18, hello2, false);
      e3.onPacket(data, data.length);
      Thread.sleep(300);
      ck("sni sniff host", "api.muse.ai".equals(seenHost[0]));
      ck("sni sniff muse", seenMuse[0]);
      ck("sni sniff replay", up.size() == hello2.length);
      // QUIC UDP/443 to real IP dropped
      long q0 = e3.quicDropped;
      byte[] quic = udpPacket(new byte[]{10,88,0,2}, 40002, realIp, 443,
          new byte[]{1,2,3});
      e3.onPacket(quic, quic.length);
      ck("quic real-ip dropped", e3.quicDropped == q0 + 1);
      e3.shutdown(); ex3.shutdownNow();
    }
    e.shutdown(); ex.shutdownNow();
    System.out.println("ENGINE_CHECK pass="+pass+" fail="+fail);
    if(fail>0) System.exit(1);
  }
  static class ByteArrayOutputStreamShim extends java.io.ByteArrayOutputStream {}
  static byte[] tcpPacket(byte[] src, int sp, byte[] dst, int dp,
      long seq, long ack, int flags, byte[] payload, boolean ws) {
    int optLen = ws ? 12 : 0;
    int hl = 20 + optLen;
    int total = 20 + hl + (payload == null ? 0 : payload.length);
    byte[] p = new byte[total];
    p[0] = 0x45; p[2] = (byte)(total >> 8); p[3] = (byte) total;
    p[8] = 64; p[9] = 6;
    System.arraycopy(src, 0, p, 12, 4);
    System.arraycopy(dst, 0, p, 16, 4);
    int t = 20;
    p[t] = (byte)(sp >> 8); p[t+1] = (byte) sp;
    p[t+2] = (byte)(dp >> 8); p[t+3] = (byte) dp;
    p[t+4] = (byte)(seq >> 24); p[t+5] = (byte)(seq >> 16);
    p[t+6] = (byte)(seq >> 8); p[t+7] = (byte) seq;
    p[t+8] = (byte)(ack >> 24); p[t+9] = (byte)(ack >> 16);
    p[t+10] = (byte)(ack >> 8); p[t+11] = (byte) ack;
    p[t+12] = (byte)((hl / 4) << 4);
    p[t+13] = (byte) flags;
    p[t+14] = (byte) 0xff; p[t+15] = (byte) 0xff;
    if (ws) {
      p[t+20] = 2; p[t+21] = 4; p[t+22] = 5; p[t+23] = (byte) 0xb4;
      p[t+24] = 3; p[t+25] = 3; p[t+26] = 7; p[t+27] = 1;
      p[t+28] = 4; p[t+29] = 2; p[t+30] = 1; p[t+31] = 1;
    }
    if (payload != null)
      System.arraycopy(payload, 0, p, 20 + hl, payload.length);
    return p;
  }
  static byte[] dnsQuery(String name,int type){
    java.io.ByteArrayOutputStream o=new java.io.ByteArrayOutputStream();
    o.write(0x12);o.write(0x34);o.write(1);o.write(0);o.write(0);o.write(1);o.write(0);o.write(0);o.write(0);o.write(0);o.write(0);o.write(0);
    for(String part:name.split("\\.")){o.write(part.length());for(char c:part.toCharArray())o.write(c);}
    o.write(0);o.write(type>>8);o.write(type&255);o.write(0);o.write(1);
    return o.toByteArray();
  }
  static byte[] udpPacket(byte[] src,int sp,byte[] dst,int dp,byte[] payload){
    int total=20+8+payload.length; byte[] p=new byte[total];
    p[0]=0x45; p[2]=(byte)(total>>8); p[3]=(byte)total; p[8]=64; p[9]=17;
    System.arraycopy(src,0,p,12,4); System.arraycopy(dst,0,p,16,4);
    p[20]=(byte)(sp>>8);p[21]=(byte)sp;p[22]=(byte)(dp>>8);p[23]=(byte)dp;
    int ul=8+payload.length; p[24]=(byte)(ul>>8);p[25]=(byte)ul;
    System.arraycopy(payload,0,p,28,payload.length);
    return p;
  }
  static byte[] clientHello(String sni){
    // TLS record + handshake + clienthello with server_name extension
    java.io.ByteArrayOutputStream body=new java.io.ByteArrayOutputStream();
    body.write(3);body.write(3); for(int i=0;i<32;i++)body.write(0);
    body.write(0); body.write(0);body.write(2);body.write(0x13);body.write(0x01);
    body.write(1);body.write(0);
    byte[] name=sni.getBytes(java.nio.charset.StandardCharsets.UTF_8);
    int extLen=2+1+2+name.length; int extsLen=4+extLen;
    body.write(extsLen>>8);body.write(extsLen&255);
    body.write(0);body.write(0); body.write(extLen>>8);body.write(extLen&255);
    int listLen=1+2+name.length; body.write(listLen>>8);body.write(listLen&255);
    body.write(0); body.write(name.length>>8);body.write(name.length&255);
    body.write(name,0,name.length);
    byte[] b=body.toByteArray();
    java.io.ByteArrayOutputStream o=new java.io.ByteArrayOutputStream();
    o.write(22);o.write(3);o.write(1); int rec=4+b.length; o.write(rec>>8);o.write(rec&255);
    o.write(1); o.write(b.length>>16);o.write(b.length>>8);o.write(b.length&255);
    o.write(b,0,b.length);
    return o.toByteArray();
  }
}
