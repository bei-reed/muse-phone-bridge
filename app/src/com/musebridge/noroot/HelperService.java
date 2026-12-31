package com.musebridge.noroot;
import android.content.Context;
import android.os.*;
import org.json.JSONObject;

/** Shizuku UserService entry: Shizuku starts this class in its own
 *  process as shell (uid 2000, ADB-started) or root (uid 0,
 *  root-started). Hand-written Binder, one JSON transact:
 *  code 1 = request JSON string -> response JSON string.
 *  Destroy uses Shizuku's reserved transaction 16777115. */
public class HelperService extends Binder {
  public static final String DESCRIPTOR =
      "com.musebridge.noroot.IHelperService";
  public static final int CODE_CALL = 1;
  public static final int CODE_DESTROY = 16777115;
  final HelperCore core;

  public HelperService() { core = new HelperCore(null); }
  public HelperService(Context c) { core = new HelperCore(c); }

  public String getInterfaceDescriptor() { return DESCRIPTOR; }

  protected boolean onTransact(int code, Parcel data, Parcel reply,
      int flags) throws RemoteException {
    if (code == CODE_DESTROY) {
      core.shutdown();
      new Thread(() -> {
        try { Thread.sleep(200); } catch (Exception ignored) {}
        System.exit(0);
      }).start();
      return true;
    }
    if (code != CODE_CALL)
      return super.onTransact(code, data, reply, flags);
    data.enforceInterface(DESCRIPTOR);
    String req = data.readString();
    String res;
    try {
      res = core.handle(new JSONObject(
          req == null ? "{}" : req)).toString();
    } catch (Throwable t) {
      res = "{\"ok\":false,\"error\":\"helper_parse:"
          + String.valueOf(t.getMessage()).replace("\"", "'")
          + "\"}";
    }
    if (reply != null) {
      reply.writeNoException();
      reply.writeString(res);
    }
    return true;
  }
}
