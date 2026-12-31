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
    e.shutdown(); ex.shutdownNow();
    System.out.println("ENGINE_CHECK pass="+pass+" fail="+fail);
    if(fail>0) System.exit(1);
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
