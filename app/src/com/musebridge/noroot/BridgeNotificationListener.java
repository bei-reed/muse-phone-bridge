package com.musebridge.noroot;
import android.service.notification.*;import android.os.Bundle;import org.json.*;
public class BridgeNotificationListener extends NotificationListenerService{
  public static final JSONArray recent=new JSONArray();
  public void onNotificationPosted(StatusBarNotification sbn){try{Bundle e=sbn.getNotification().extras;JSONObject o=new JSONObject();o.put("package",sbn.getPackageName());o.put("title",String.valueOf(e.getCharSequence("android.title")));o.put("text",String.valueOf(e.getCharSequence("android.text")));o.put("time",sbn.getPostTime());synchronized(recent){JSONArray n=new JSONArray();n.put(o);for(int i=0;i<recent.length()&&i<49;i++)n.put(recent.get(i));while(recent.length()>0)recent.remove(0);for(int i=0;i<n.length();i++)recent.put(n.get(i));}}catch(Exception ignored){}}
}
