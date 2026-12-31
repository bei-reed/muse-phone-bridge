package com.musebridge.noroot;
import java.util.*;
public class RelayPolicyCheck {
  static int pass=0, fail=0;
  static void ck(String n, boolean ok){ if(ok)pass++; else {fail++; System.out.println("FAIL "+n);} }
  public static void main(String[] a){
    long now=1_000_000L;
    // single-flight
    ck("inflight blocks", !RelayCheckPolicy.mayAutoRotate(true,true,false,false,true,0,6,0,now));
    // cooldown
    ck("cooldown blocks", !RelayCheckPolicy.mayAutoRotate(true,true,false,false,false,1,6,now-5_000,now));
    ck("cooldown passed", RelayCheckPolicy.mayAutoRotate(true,true,false,false,false,1,6,now-11_000,now));
    // generated-data freeze
    ck("generated freezes", !RelayCheckPolicy.mayAutoRotate(true,true,true,false,false,0,6,0,now));
    ck("waiting freezes", !RelayCheckPolicy.mayAutoRotate(true,true,false,true,false,0,6,0,now));
    ck("frozen helper", RelayCheckPolicy.frozenByPairingData(true,false)
        && !RelayCheckPolicy.frozenByPairingData(false,false));
    // mode page detect-only + cold start
    ck("mode page no rotate", !RelayCheckPolicy.mayAutoRotate(false,true,false,false,false,0,6,0,now));
    ck("cold start no rotate", !RelayCheckPolicy.mayAutoRotate(true,false,false,false,false,0,6,0,now));
    // pool exhausted
    ck("pool exhausted", !RelayCheckPolicy.mayAutoRotate(true,true,false,false,false,6,6,0,now));
    // tried set
    Set<String> tried=new HashSet<>(Arrays.asList("https://a","https://b"));
    ck("tried stops", RelayCheckPolicy.alreadyTried(tried,"https://a"));
    ck("new addr ok", !RelayCheckPolicy.alreadyTried(tried,"https://c"));
    // cache
    ck("cache fresh", RelayCheckPolicy.cacheFresh(now-10_000,now,"https://a","https://a",true));
    ck("cache stale", !RelayCheckPolicy.cacheFresh(now-30_000,now,"https://a","https://a",true));
    ck("cache addr changed", !RelayCheckPolicy.cacheFresh(now-10_000,now,"https://a","https://b",true));
    ck("cache unusable not cached", !RelayCheckPolicy.cacheFresh(now-10_000,now,"https://a","https://a",false));
    // v1.9.20 dead-slot rotation
    ck("dead 2 fails sibling ok", RelayCheckPolicy.shouldRotateDead(2,4,3,0,now));
    ck("dead 1 fail no", !RelayCheckPolicy.shouldRotateDead(1,4,3,0,now));
    // v1.9.32: all-down must still rotate (slower), never stay dead
    ck("dead all down 2 fails no", !RelayCheckPolicy.shouldRotateDead(2,4,0,0,now));
    ck("dead all down 3 fails rotates", RelayCheckPolicy.shouldRotateDead(3,4,0,0,now));
    ck("dead all down cooldown", !RelayCheckPolicy.shouldRotateDead(5,4,0,now-60_000,now));
    ck("dead all down cooldown passed", RelayCheckPolicy.shouldRotateDead(5,4,0,now-91_000,now));
    // definitive probe kinds
    ck("unregistered rotates at once", RelayCheckPolicy.shouldRotateDefinitive("unregistered",1,0,now));
    ck("unregistered cooldown", !RelayCheckPolicy.shouldRotateDefinitive("unregistered",3,now-10_000,now));
    ck("empty 1 fail no", !RelayCheckPolicy.shouldRotateDefinitive("empty",1,0,now));
    ck("empty 2 fails rotates", RelayCheckPolicy.shouldRotateDefinitive("empty",2,0,now));
    ck("timeout not definitive", !RelayCheckPolicy.shouldRotateDefinitive("timeout",9,0,now));
    ck("dead single 4 fails", RelayCheckPolicy.shouldRotateDead(4,1,0,0,now));
    ck("dead single 3 fails no", !RelayCheckPolicy.shouldRotateDead(3,1,0,0,now));
    ck("dead cooldown", !RelayCheckPolicy.shouldRotateDead(3,4,2,now-30_000,now));
    ck("dead cooldown passed", RelayCheckPolicy.shouldRotateDead(3,4,2,now-61_000,now));
    // pre-rotate
    ck("pre due", RelayCheckPolicy.preRotateDue(51*60_000L,50*60_000L,3,0,now));
    ck("pre young no", !RelayCheckPolicy.preRotateDue(10*60_000L,50*60_000L,3,0,now));
    ck("pre needs siblings", !RelayCheckPolicy.preRotateDue(51*60_000L,50*60_000L,1,0,now));
    ck("pre stagger", !RelayCheckPolicy.preRotateDue(51*60_000L,50*60_000L,3,now-60_000,now));
    System.out.println("RELAY_POLICY_CHECK pass="+pass+" fail="+fail);
    if(fail>0) System.exit(1);
  }
}
