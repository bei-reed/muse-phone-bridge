package com.musebridge.noroot;
import android.content.*;import android.os.Build;
public class BootReceiver extends BroadcastReceiver{public void onReceive(Context c,Intent i){
  if(true){Intent s=new Intent(c,BridgeService.class);
    if(Build.VERSION.SDK_INT>=26)c.startForegroundService(s);else c.startService(s);}
  // 改道直连 was on before reboot: VPN consent persists, restore it.
  // If consent was revoked, the service reports truthfully and stops.
  if(Store.rerouteDesired(c)){Intent v=new Intent(c,RerouteVpnService.class)
      .setAction(RerouteVpnService.ACTION_START);
    if(Build.VERSION.SDK_INT>=26)c.startForegroundService(v);else c.startService(v);}
}}
