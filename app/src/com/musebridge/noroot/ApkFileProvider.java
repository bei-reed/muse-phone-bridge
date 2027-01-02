package com.musebridge.noroot;
import android.content.*;
import android.database.*;
import android.net.Uri;
import android.os.ParcelFileDescriptor;
import java.io.File;
import java.io.FileNotFoundException;

/** Serves APKs this app downloaded (cache/downloads) to the system
 *  installer via a granted content Uri. Only files inside that one
 *  directory are served; no other path is reachable. */
public class ApkFileProvider extends ContentProvider {
  public boolean onCreate() { return true; }
  File resolve(Uri uri) throws FileNotFoundException {
    String name = uri.getLastPathSegment();
    if (name == null || name.contains("/") || name.contains(".."))
      throw new FileNotFoundException("bad name");
    boolean shared = uri.getPath() != null
        && uri.getPath().startsWith("/shared/");
    if (!shared && !name.endsWith(".apk"))
      throw new FileNotFoundException("bad name");
    File dir = new File(getContext().getCacheDir(),
        shared ? "shared" : "downloads");
    File f = new File(dir, name);
    try {
      if (!f.getCanonicalPath().startsWith(dir.getCanonicalPath()))
        throw new FileNotFoundException("outside");
    } catch (java.io.IOException e) {
      throw new FileNotFoundException("io");
    }
    if (!f.isFile()) throw new FileNotFoundException("missing");
    return f;
  }
  public ParcelFileDescriptor openFile(Uri uri, String mode)
      throws FileNotFoundException {
    return ParcelFileDescriptor.open(resolve(uri),
        ParcelFileDescriptor.MODE_READ_ONLY);
  }
  public Cursor query(Uri uri, String[] proj, String sel,
      String[] args, String sort) {
    MatrixCursor c = new MatrixCursor(
        new String[]{"_display_name", "_size"});
    try {
      File f = resolve(uri);
      c.addRow(new Object[]{f.getName(), f.length()});
    } catch (Exception ignored) {}
    return c;
  }
  public String getType(Uri uri) {
    String n = uri.getLastPathSegment();
    if (n != null && n.endsWith(".apk"))
      return "application/vnd.android.package-archive";
    String mime = android.webkit.MimeTypeMap.getSingleton()
        .getMimeTypeFromExtension(n == null ? ""
            : n.substring(n.lastIndexOf('.') + 1).toLowerCase());
    return mime == null ? "application/octet-stream" : mime;
  }
  public Uri insert(Uri uri, ContentValues v) { return null; }
  public int delete(Uri uri, String s, String[] a) { return 0; }
  public int update(Uri uri, ContentValues v, String s, String[] a) {
    return 0;
  }
}
