package com.musebridge.noroot;
// MPB-WATERMARK-7f3a9c1e-doujie keep-on-edit; Muse Phone Bridge original code, GPL-3.0.
import android.app.*;
import android.content.*;
import android.content.res.Configuration;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.net.VpnService;
import android.os.*;
import android.provider.Settings;
import android.text.Editable;
import android.text.TextWatcher;
import android.view.*;
import android.widget.*;
import org.json.*;
import java.util.*;

/** Miuix v0.9.5 Colors.kt true tokens, native views (no Compose dep):
 *  primary #3482ff/#277af7, onPrimary #ffffff, surface #f7f7f7/#000000,
 *  surfaceContainer #ffffff/#242424, surfaceContainerHigh #f0f0f0/#292929,
 *  onSurface #000000/#f2f2f2, onSurfaceSecondary 80% black/white,
 *  onSurfaceVariantSummary 60% black / 50% white, tertiaryContainer
 *  #eaf2ff/#242424, error #e94634/#f12522, dividerLine 10% black/white.
 *  Grouped cards, large title, section summaries. */
public class MainActivity extends Activity {
  boolean dark;
  int C_PRIMARY, C_ON_PRIMARY, C_SURFACE, C_CONTAINER, C_ON, C_SECONDARY,
      C_SUMMARY, C_CONTAINER_HIGH, C_ERROR, C_TERTIARY, C_DIVIDER;
  LinearLayout root;
  String page = "home";
  String deviceId = "";
  String pairJson = "";
  String pairText = "";
  String lastPendingKey = "";
  String lastFrontSig = "";
  Handler handler = new Handler(Looper.getMainLooper());
  EditText relayInput, labelInput;
  TextView pairStateTv;
  TextView relayStatusTv;
  TextView autoRelayTv;
  String autoRelayText = "";
  boolean autoRelayBusy = false;
  boolean switchBusy = false;
  boolean regenBusy = false;
  String regenPromptText = "";
  boolean pendingAutoCheck = false;
  boolean pendingAutoRotate = false;
  long lastAutoCheckAt = 0;
  String lastAutoAddr = "";
  boolean lastAutoUsable = false;
  String dirtyRelayText = null;
  // Unsaved 本机名字 typed on the panel; survives in-place rebuilds
  // (front-list changes) until saved or the user leaves the panel.
  String dirtyDeviceName = null;
  TextView rerouteStatusTv;
  TextView updateStatusTv;
  String updateStatusText = "";
  boolean updateBusy = false;
  boolean downloadBusy = false;
  String latestVersion = "", latestApkUrl = "", latestApkName = "";
  long latestApkSize = 0;
  String latestApkSha = "";
  TextView downloadStatusTv;
  String downloadStatusText = "";
  String pickedFileName = "", pickedFilePath = "", pickedFileSha = "";
  long pickedFileSize = 0;
  static final int REQ_FILE = 44;
  static final String QUARK_UPDATE_URL = "https://pan.quark.cn/s/096c3035370d";
  static final String QUARK_PWD_ID = "096c3035370d";
  // Public repo (source upload pending).
  static final String PUBLIC_REPO_URL = "https://github.com/bei-reed/muse-phone-bridge";
  static final String WECHAT_BOT_URL = "https://github.com/bei-reed/wechat-ilink-muse-bridge/tree/clean-config-20261231";
  // Donation images are bundled in assets (beautified v2,
  // approved by owner); no Quark fetch on the donate page.
  // Long-press an image to save it to the gallery.
  ScrollView scrollView;
  static final int REQ_VPN = 41;

  int dp(float v) {
    return (int) (v * getResources().getDisplayMetrics().density + 0.5f);
  }
  void tokens() {
    dark = (getResources().getConfiguration().uiMode
        & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
    C_ON_PRIMARY = 0xFFFFFFFF;
    if (dark) {
      C_PRIMARY = 0xFF277AF7; C_SURFACE = 0xFF000000; C_CONTAINER = 0xFF242424;
      C_ON = 0xFFF2F2F2; C_SECONDARY = 0xCCFFFFFF; C_SUMMARY = 0x80FFFFFF;
      C_CONTAINER_HIGH = 0xFF292929; C_ERROR = 0xFFF12522;
      C_TERTIARY = 0xFF242424; C_DIVIDER = 0x1AFFFFFF;
    } else {
      C_PRIMARY = 0xFF3482FF; C_SURFACE = 0xFFF7F7F7; C_CONTAINER = 0xFFFFFFFF;
      C_ON = 0xFF000000; C_SECONDARY = 0xCC000000; C_SUMMARY = 0x99000000;
      C_CONTAINER_HIGH = 0xFFF0F0F0; C_ERROR = 0xFFE94634;
      C_TERTIARY = 0xFFEAF2FF; C_DIVIDER = 0x1A000000;
    }
  }
  protected void onCreate(Bundle b) {
    super.onCreate(b);
    tokens();
    String openPage = getIntent() == null ? null
        : getIntent().getStringExtra("openPage");
    if (openPage != null && !openPage.isEmpty()) page = openPage;
    startBridge();
    // Pairing-code pop needs notification permission on Android 13+;
    // without it the SAS heads-up/full-screen intent is suppressed.
    if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(
        "android.permission.POST_NOTIFICATIONS")
        != android.content.pm.PackageManager.PERMISSION_GRANTED)
      requestPermissions(
          new String[]{"android.permission.POST_NOTIFICATIONS"}, 43);
    registerShizukuListener();
    build();
    // Auto update check on open (throttled to once per 6h; only
    // surfaces when a newer version exists, silent otherwise).
    handler.postDelayed(this::autoCheckUpdate, 3000);
    handler.postDelayed(new Runnable() {
      public void run() {
        JSONObject pend = Store.pending(MainActivity.this);
        String key = pend == null ? "" : pend.optString("pairingId");
        // Rebuild when the front list itself changes (a switch can
        // replace all 4 urls with the count unchanged; the card
        // title must not keep showing the old addresses).
        String frontSig = String.join("\n", AppRelay.frontUrls());
        if (!key.equals(lastPendingKey)
            || !frontSig.equals(lastFrontSig)) {
          lastFrontSig = frontSig;
          buildPreserveScroll();
          if (pairStateTv != null) pairStateTv.setText(pairStateText());
        }
        else {
          if (pairStateTv != null) pairStateTv.setText(pairStateText());
          if (relayStatusTv != null) relayStatusTv.setText(
              relayStatusText());
          syncRelayNote();
          if (rerouteStatusTv != null)
            rerouteStatusTv.setText(rerouteStatusText());
        }
        handler.postDelayed(this, 1000);
      }
    }, 2000);
  }
  protected void onNewIntent(Intent i) {
    super.onNewIntent(i);
    setIntent(i);
    String openPage = i == null ? null : i.getStringExtra("openPage");
    if (openPage != null && !openPage.isEmpty()) page = openPage;
  }
  protected void onResume() {
    super.onResume();
    tokens();
    BridgeService.checkShizukuAlert(this, false);
    build();
    // Returning from root manager / Shizuku: continue the chosen
    // upgrade path once, in place on the manage card.
    resumeUpgradeCheck();
  }
  protected void onActivityResult(int req, int result, Intent data) {
    super.onActivityResult(req, result, data);
    if (req == REQ_VPN) {
      if (result == RESULT_OK) {
        startRerouteService();
        toast("改道直连开启中");
      } else {
        toastLong("没点允许，改道没开启；再点一次可重试");
        Store.setRerouteState(this, false, "还没点允许");
      }
      handler.postDelayed(this::build, 800);
    }
    if (req == REQ_FILE && result == RESULT_OK && data != null
        && data.getData() != null) handlePickedFile(data.getData());
  }
  void handlePickedFile(Uri uri) {
    toast("正在准备文件…");
    new Thread(() -> {
      String err = null;
      try {
        String name = "file";
        long size = 0;
        try (android.database.Cursor cur = getContentResolver()
            .query(uri, null, null, null, null)) {
          if (cur != null && cur.moveToFirst()) {
            int ni = cur.getColumnIndex(
                android.provider.OpenableColumns.DISPLAY_NAME);
            int si = cur.getColumnIndex(
                android.provider.OpenableColumns.SIZE);
            if (ni >= 0 && cur.getString(ni) != null)
              name = cur.getString(ni);
            if (si >= 0) size = cur.getLong(si);
          }
        }
        String safe = name.replaceAll("[^A-Za-z0-9._\u4e00-\u9fff-]", "_");
        java.io.File dir = new java.io.File(
            getExternalFilesDir(android.os.Environment.DIRECTORY_DOWNLOADS),
            "MuseBridge");
        if (!dir.exists()) dir.mkdirs();
        java.io.File out = new java.io.File(dir, safe);
        java.io.File sharedDir = new java.io.File(getCacheDir(), "shared");
        if (!sharedDir.exists()) sharedDir.mkdirs();
        java.io.File shared = new java.io.File(sharedDir, safe);
        long total = 0;
        java.security.MessageDigest md =
            java.security.MessageDigest.getInstance("SHA-256");
        try (java.io.InputStream in =
                getContentResolver().openInputStream(uri);
             java.io.FileOutputStream fos =
                 new java.io.FileOutputStream(out);
             java.io.FileOutputStream fos2 =
                 new java.io.FileOutputStream(shared)) {
          if (in == null) throw new Exception("open failed");
          byte[] buf = new byte[65536];
          int n;
          while ((n = in.read(buf)) > 0) {
            fos.write(buf, 0, n); fos2.write(buf, 0, n);
            md.update(buf, 0, n); total += n;
          }
        }
        StringBuilder hex = new StringBuilder();
        for (byte bb : md.digest())
          hex.append(String.format(Locale.US, "%02x", bb));
        pickedFileSha = hex.toString();
        pickedFileName = safe;
        pickedFilePath = out.getAbsolutePath();
        pickedFileSize = total > 0 ? total : size;
        getSharedPreferences("filetransfer", MODE_PRIVATE).edit()
            .putString("name", pickedFileName)
            .putString("path", pickedFilePath)
            .putString("sha256", pickedFileSha)
            .putLong("size", pickedFileSize).apply();
      } catch (Exception e) { err = e.getMessage(); }
      final String error = err;
      handler.post(() -> {
        toastLong(error == null
            ? "文件已准备好，点下面发给 Muse"
            : "文件没准备好，换一个再试");
        build();
      });
    }).start();
  }
  protected void onPause() {
    super.onPause();
    if (labelInput != null) Store.setLabel(this, labelInput.getText().toString());
  }
  void startBridge() {
    Intent s = new Intent(this, BridgeService.class);
    if (Build.VERSION.SDK_INT >= 26) startForegroundService(s);
    else startService(s);
  }
  GradientDrawable cardBg(int color) {
    GradientDrawable g = new GradientDrawable();
    g.setColor(color);
    g.setCornerRadius(dp(20));
    return g;
  }
  TextView tv(String t, float size, int color, boolean bold) {
    TextView v = new TextView(this);
    v.setText(I18n.tr(this, t));
    v.setTextSize(size);
    v.setTextColor(color);
    if (bold) v.setTypeface(Typeface.DEFAULT_BOLD);
    v.setLineSpacing(0, 1.28f);
    return v;
  }
  LinearLayout card() {
    LinearLayout c = new LinearLayout(this);
    c.setOrientation(LinearLayout.VERTICAL);
    c.setBackground(cardBg(C_CONTAINER));
    c.setPadding(dp(18), dp(18), dp(18), dp(18));
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
    lp.setMargins(dp(16), 0, dp(16), dp(16));
    c.setLayoutParams(lp);
    root.addView(c);
    return c;
  }
  void section(String t) {
    TextView v = tv(t, 13, C_SUMMARY, true);
    v.setPadding(dp(22), dp(14), dp(22), dp(8));
    root.addView(v);
  }
  Button primaryBtn(String t, View.OnClickListener l) {
    Button b = new Button(this);
    b.setText(I18n.tr(this, t));
    b.setTextColor(C_ON_PRIMARY);
    b.setTextSize(16);
    b.setBackground(cardBg(C_PRIMARY));
    b.setAllCaps(false);
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(50));
    lp.setMargins(0, dp(10), 0, 0);
    b.setLayoutParams(lp);
    b.setOnClickListener(l);
    return b;
  }
  Button secondaryBtn(String t, View.OnClickListener l) {
    Button b = new Button(this);
    b.setText(I18n.tr(this, t));
    b.setTextColor(C_ON);
    b.setTextSize(15);
    b.setBackground(cardBg(C_CONTAINER_HIGH));
    b.setAllCaps(false);
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, dp(48));
    lp.setMargins(0, dp(8), 0, 0);
    b.setLayoutParams(lp);
    b.setOnClickListener(l);
    return b;
  }
  Button dangerBtn(String t, View.OnClickListener l) {
    Button b = secondaryBtn(t, l);
    b.setTextColor(C_ERROR);
    return b;
  }
  View divider() {
    View v = new View(this);
    v.setBackgroundColor(C_DIVIDER);
    v.setLayoutParams(new LinearLayout.LayoutParams(-1, Math.max(1, dp(0.5f))));
    return v;
  }
  View row(String title, String summary, boolean on, View.OnClickListener l) {
    LinearLayout r = new LinearLayout(this);
    r.setOrientation(LinearLayout.HORIZONTAL);
    r.setGravity(Gravity.CENTER_VERTICAL);
    r.setPadding(0, dp(10), 0, dp(10));
    LinearLayout texts = new LinearLayout(this);
    texts.setOrientation(LinearLayout.VERTICAL);
    texts.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
    texts.addView(tv(title, 16, C_ON, false));
    if (summary != null && !summary.isEmpty())
      texts.addView(tv(summary, 13, C_SUMMARY, false));
    r.addView(texts);
    TextView pill = tv(on ? "已开启" : "未开启", 13, on ? C_PRIMARY : C_SUMMARY, true);
    pill.setPadding(dp(12), dp(6), dp(12), dp(6));
    pill.setBackground(cardBg(on ? C_TERTIARY : C_CONTAINER_HIGH));
    r.addView(pill);
    if (l != null) r.setOnClickListener(l);
    return r;
  }
  EditText input(String hint, String value) {
    EditText e = new EditText(this);
    e.setHint(I18n.tr(this, hint));
    e.setText(value);
    e.setTextSize(14);
    e.setTextColor(C_ON);
    e.setHintTextColor(C_SUMMARY);
    e.setBackground(cardBg(C_CONTAINER_HIGH));
    e.setPadding(dp(14), dp(12), dp(14), dp(12));
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
    lp.setMargins(0, dp(12), 0, 0);
    e.setLayoutParams(lp);
    return e;
  }
  void toast(String s) {
    Toast.makeText(this, I18n.tr(this, s), Toast.LENGTH_SHORT).show();
  }
  void toastLong(String s) {
    Toast.makeText(this, I18n.tr(this, s), Toast.LENGTH_LONG).show();
  }
  // ---------- Relay card: step 0, shown on home / pair / more ----------
  /** Parse + validate the relay input; toast and return null on bad
   *  input. Empty input is valid only when allowEmpty (clearing). */
  java.util.List<String> checkedRelayInput(boolean allowEmpty) {
    AppRelay.start(this);
    java.util.List<String> fronts = AppRelay.frontUrls();
    if (fronts.isEmpty() && !allowEmpty)
      toastLong("正在连接，稍等几秒再试");
    return fronts;
  }
  /** Truthful auto-switch status from Muse-side meta (unknown = say so). */
  String relayStatusText() {
    if (AppRelay.frontUrls().isEmpty()) return "正在连接，稍等几秒…";
    return AppRelay.healthyCount() > 0
        ? "连接正常" : "正在恢复连接，稍等一下…";
  }
  /** Single relay truth (v1.9.49): the card title is the status.
   *  The blue note only carries non-status news (regen results);
   *  a stale failure/checking/status note is suppressed whenever
   *  a front is currently healthy, so the card can never show
   *  连接正常 and 暂时连不上 at the same time. */
  String relayNoteDisplay() {
    String t = autoRelayText == null ? "" : autoRelayText;
    if (AppRelay.healthyCount() > 0 && (t.isEmpty()
        || t.contains("暂时连不上") || t.contains("连接没建起来")
        || t.contains("正在检测连接") || "连接正常".equals(t)))
      return "";
    return t.isEmpty() ? "打开本页会自动检测连接…" : t;
  }
  void syncRelayNote() {
    if (autoRelayTv == null) return;
    String d = relayNoteDisplay();
    autoRelayTv.setText(d);
    if (autoRelayTv.getParent() instanceof View)
      ((View) autoRelayTv.getParent())
          .setVisibility(d.isEmpty() ? View.GONE : View.VISIBLE);
  }
  String plainRerouteNote() {
    String n = Store.rerouteNote(this);
    if (n.isEmpty()) return n;
    if (n.contains("VPN") && n.contains("同意")) return "还没点允许";
    if (n.contains("clash") || n.contains("TUN") || n.contains("占用"))
      return "先关掉其他 VPN 再试";
    if (n.contains("com.") || n.contains("包名"))
      return "没找到 Muse App";
    return n;
  }
  String fmtTime(long ms) {
    return new java.text.SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
        .format(new java.util.Date(ms));
  }
  String fmtDur(long ms) {
    long sec = Math.max(0, ms / 1000);
    if (sec >= 3600) return (sec / 3600) + " 小时 " + ((sec % 3600) / 60) + " 分";
    if (sec >= 60) return (sec / 60) + " 分 " + (sec % 60) + " 秒";
    return sec + " 秒";
  }
  /** Mint the prompt that matches the current state, mode unchanged
   *  (v1.9.32): pairflow / not paired yet -> complete pairing
   *  prompt in the selected mode; already paired -> resume prompt
   *  in the paired mode (same pairing, only new addresses, no
   *  re-pair). resumeMode overrides the paired mode (device page).
   *  Blocking (full mint may wait for fronts): off the UI thread. */
  String mintPromptAuto(java.util.List<String> verifiedFronts,
      String resumeMode) throws Exception {
    boolean full = "pairflow".equals(page)
        || Store.clients(this).length() == 0;
    if (full) {
      JSONObject o = BridgeService.newConnectLink(this);
      pairJson = o.optString("json");
      pairText = o.optString("text");
      return pairText;
    }
    String mode = resumeMode == null || resumeMode.isEmpty()
        ? Store.pairedMode(this) : resumeMode;
    return Store.relayResumePrompt(mode, verifiedFronts,
        Store.roomId(this), AppRelay.distMetaYaml("    ", 0, 1),
        Store.label(this));
  }
  /** Copy and read back: the toast may only claim copied when the
   *  clipboard really holds the new prompt. */
  boolean copyTextVerified(String label, String text) {
    ClipboardManager cm =
        (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
    cm.setPrimaryClip(ClipData.newPlainText(label, text));
    try {
      ClipData back = cm.getPrimaryClip();
      return back != null && back.getItemCount() > 0
          && text.equals(String.valueOf(
              back.getItemAt(0).coerceToText(this)));
    } catch (Exception e) { return false; }
  }
  /** 重新生成中继链接并复制 (v1.9.32): regenerate every link,
   *  verify a new one with a real request, mint the matching
   *  prompt and copy it whole. Works paired and unpaired; the
   *  mode never changes. Failure copies nothing and says so. */
  void regenAndCopy(String resumeMode) {
    if (regenBusy || switchBusy) {
      toastLong("正在生成，等它完成"); return;
    }
    regenBusy = true;
    autoRelayText = "正在重新生成中继链接…";
    toast("正在重新生成中继链接…");
    buildPreserveScroll();
    new Thread(() -> {
      String prompt = null;
      try {
        AppRelay.start(this);
        java.util.List<String> verified =
            AppRelay.regenerateVerified(60000);
        if (!verified.isEmpty())
          prompt = mintPromptAuto(verified, resumeMode);
      } catch (Exception ignored) { prompt = null; }
      regenBusy = false;
      final String text = prompt;
      handler.post(() -> {
        if (text == null || text.isEmpty()) {
          autoRelayText = "没生成成功，旧提示词先别发。"
              + "检查手机网络，再点一次重新生成。";
          toastLong("没生成成功，检查手机网络再试");
          buildPreserveScroll();
          return;
        }
        regenPromptText = text;
        boolean copied = copyTextVerified("muse-bridge-pair", text);
        autoRelayText = copied
            ? "新中继链接已生成，新版提示词已复制。"
                + "旧提示词已失效，只发新版整段给 Muse。"
            : "新中继链接已生成，旧提示词已失效。"
                + "点下面「复制并打开 Muse」。";
        toastLong(copied ? "已复制新版提示词，旧的已失效"
            : "新版已生成，点复制并打开 Muse");
        buildPreserveScroll();
        if (copied) openMuseApp();
      });
    }).start();
  }
  /** After a detect/switch regeneration: mint the new prompt,
   *  announce the old one is dead, leave one-tap copy ready. */
  String mintAfterRegen(java.util.List<String> verified) {
    try {
      String prompt = mintPromptAuto(verified, "");
      regenPromptText = prompt;
      return "旧提示词已失效，新版已生成，"
          + "点下面「复制并打开 Muse」，粘贴发送。";
    } catch (Exception e) {
      return "新链接已生成，但新版提示词没生成好，"
          + "点「重新生成中继链接并复制」再试一次。";
    }
  }
  /** 检测中继: real request per link. All dead -> regenerate at
   *  once, mint the new prompt and offer one-tap copy (v1.9.32);
   *  a working link is never rotated away by a detection. */
  void detectRelay(TextView out) {
    if (regenBusy || switchBusy) {
      toastLong("正在生成，等它完成"); return;
    }
    if (out.getParent() instanceof View)
      ((View) out.getParent()).setVisibility(View.VISIBLE);
    out.setText("检测中…");
    new Thread(() -> {
      AppRelay.start(this);
      java.util.List<String[]> rows = AppRelay.probeAll();
      AppRelay.lastDetectAt = System.currentTimeMillis();
      boolean anyOkTmp = false;
      for (String[] r : rows) if ("1".equals(r[3])) anyOkTmp = true;
      final boolean anyOk = anyOkTmp;
      if (rows.isEmpty() || anyOk) {
        String text = rows.isEmpty()
            ? "还在连接中，稍等几秒再检测。"
            : "检测结果：连接正常，原来的提示词还能用。";
        handler.post(() -> {
          out.setText(text);
          if (anyOk && autoRelayText != null
              && (autoRelayText.contains("暂时连不上")
                  || autoRelayText.contains("连接没建起来")))
            autoRelayText = "";
          if (relayStatusTv != null)
            relayStatusTv.setText(relayStatusText());
          syncRelayNote();
        });
        return;
      }
      handler.post(() -> out.setText(
          "检测结果：暂时连不上，正在重新生成新链接…"));
      regenBusy = true;
      java.util.List<String> verified =
          AppRelay.regenerateVerified(60000);
      regenBusy = false;
      final String text = verified.isEmpty()
          ? "检测结果：暂时连不上，新链接也没生成好。"
              + "检查手机网络，再点「重新生成中继链接并复制」。"
          : "检测结果：原来的链接已失效，新链接已生成。"
              + mintAfterRegen(verified);
      autoRelayText = text;
      handler.post(() -> {
        toastLong(verified.isEmpty()
            ? "暂时连不上，检查手机网络再试"
            : "新链接已生成，旧提示词已失效");
        buildPreserveScroll();
      });
    }).start();
  }
  /** 手动切换中继: regenerate, verify a new link with a real
   *  request, then auto-mint the new prompt (old one dead, one-tap
   *  copy ready). Paired Muse keeps its pairing and mode. */
  void switchRelayNow(TextView out, Button btn) {
    if (switchBusy || regenBusy) {
      toastLong("正在切换，等它完成"); return;
    }
    switchBusy = true;
    if (btn != null) {
      btn.setEnabled(false); btn.setAlpha(0.5f);
      btn.setText("切换中…");
    }
    if (out.getParent() instanceof View)
      ((View) out.getParent()).setVisibility(View.VISIBLE);
    out.setText("正在换新链接，已配对的 Muse 不受影响。");
    new Thread(() -> {
      AppRelay.start(this);
      java.util.List<String> verified =
          AppRelay.regenerateVerified(60000);
      switchBusy = false;
      if (verified.isEmpty()) {
        autoRelayText = "还没换好，原来的连接继续用，后台还会重试。"
            + "检查手机网络后可再试一次。";
        handler.post(() -> {
          toastLong("还没换好，检查手机网络再试");
          buildPreserveScroll();
        });
        return;
      }
      autoRelayText = "连接已切换。" + mintAfterRegen(verified);
      handler.post(() -> {
        toastLong("连接已切换，旧提示词已失效");
        buildPreserveScroll();
      });
    }).start();
  }
  /** One/two-line relay truth for the slim home card. */
  String relaySummaryText() { return relayStatusText(); }
  String truncMid(String t, int max) {
    return t.length() <= max ? t
        : t.substring(0, max / 2) + "…" + t.substring(t.length() - max / 2);
  }
  void addRelayCard() { addRelayCard(true, "中继"); }
  /** Compact relay card for the pairing page: detect/switch in
   *  place, below the pairing flow, never mixed with upgrade. */
  void addPairRelayCard() {
    section("中继");
    fillRelayCard(card(), "切换中继", "检测中继");
  }
  /** full=true (面板): status + detect + switch + edit, the one place
   *  relay is managed. full=false (配对流程合并步): same relay body
   *  with the 手动切换中继 button in place; both call switchRelayNow. */
  void addRelayCard(boolean full, String sectionTitle) {
    section(sectionTitle);
    fillRelayCard(card(), "手动切换中继", "立即检测中继");
  }
  void fillRelayCard(LinearLayout c, String switchLabel,
      String detectLabel) {
    AppRelay.start(this);
    java.util.List<String> fronts = AppRelay.frontUrls();
    relayStatusTv = cardTitle(relayStatusText());
    c.addView(relayStatusTv);
    c.addView(bodyText("连接由 App 自动维护，不用填地址。"
        + "Muse 说连不上或旧提示词失效时，点重新生成，"
        + "复制新版整段发给它。"));
    autoRelayTv = noteText(c, relayNoteDisplay(), C_PRIMARY, true);
    syncRelayNote();
    LinearLayout outBox = noteBox(c);
    outBox.setVisibility(View.GONE);
    TextView detectOut = tv("", 13, C_SECONDARY, false);
    outBox.addView(detectOut);
    Button regenBtn = primaryBtn(regenBusy
        ? "正在重新生成…" : "重新生成中继链接并复制",
        v -> regenAndCopy(""));
    if (regenBusy) { regenBtn.setEnabled(false); regenBtn.setAlpha(0.5f); }
    c.addView(regenBtn);
    if (!regenPromptText.isEmpty())
      c.addView(secondaryBtn("复制并打开 Muse", v -> copyAndOpenMuse(regenPromptText)));
    c.addView(secondaryBtn(detectLabel, v -> detectRelay(detectOut)));
    Button switchBtn = secondaryBtn(switchLabel, v -> {
      Button b = (Button) v;
      switchRelayNow(detectOut, b);
    });
    c.addView(switchBtn);
    // keep result box below the buttons it belongs to
    c.removeView(outBox);
    c.addView(outBox);
  }
  void setAutoRelayText(String t) {
    autoRelayText = t;
    handler.post(() -> { if (autoRelayTv != null) autoRelayTv.setText(t); });
  }
  /** One health round over all fronts plus a pairing-channel probe
   *  (room layer routing; real room via relay-info when paired).
   *  Returns {healthOk, ms, host, channelOk, failKind}. */
  Object[] healthOnce() {
    long best = -1; String host = ""; String bestRelay = "";
    String failKind = "";
    for (String[] r : AppRelay.probeAll()) {
      long ms = Long.parseLong(r[4]);
      if ("1".equals(r[3]) && (best < 0 || ms < best)) {
        best = ms; host = BridgeService.relayHost(r[2]); bestRelay = r[2];
      } else if (!"1".equals(r[3])) failKind = r[5];
    }
    boolean channelOk = false;
    if (best >= 0) {
      try {
        JSONObject probe = BridgeService.httpJsonTimeout("GET",
            bestRelay + "/v1/rooms/" + Store.roomId(this) + "/fronts",
            null, Store.clientToken(this), 4000, 6000);
        channelOk = probe.optBoolean("ok");
      } catch (Exception ignored) { channelOk = false; }
    }
    return new Object[]{best >= 0, best, host, channelOk, failKind};
  }
  String checkStamp() {
    return "（" + new java.text.SimpleDateFormat("HH:mm:ss", Locale.US)
        .format(new java.util.Date()) + " 检测）";
  }
  int relayPoolSize() {
    JSONObject m = Store.relayMeta(this);
    JSONArray ch = m == null ? null : m.optJSONArray("channels");
    return ch != null && ch.length() > 0 ? ch.length() : 6;
  }
  /** Entering a mode page (detect only) / pair-flow page (detect +
   *  auto-rotate) auto-checks the relay. Unavailable + paired
   *  channel -> request the Muse-side supervisor rotate channels
   *  (supervisor is the only executor), wait for the new address,
   *  re-check; loop until usable, an already-tried address returns,
   *  or the channel pool is exhausted, reported truthfully. Frozen
   *  after pairing data is generated. Cold start only checks the
   *  filled address and guides a paste of a fresh address. */
  void startAutoRelayCheck(boolean allowRotate) {
    if (autoRelayBusy || switchBusy) return;
    AppRelay.start(this);
    if (RelayCheckPolicy.cacheFresh(lastAutoCheckAt,
        System.currentTimeMillis(), lastAutoAddr,
        Store.relayInputText(this), lastAutoUsable)) return;
    autoRelayBusy = true;
    setAutoRelayText("正在检测连接…");
    new Thread(() -> {
      String result; boolean usable = false;
      try {
        AppRelay.awaitFronts(30000);
        Object[] h = healthOnce();
        usable = (Boolean) h[0];
        result = usable
            ? ""
            : "暂时连不上。检查手机网络，或到「面板」点「手动切换中继」。";
      } catch (Exception e) {
        result = "连接没建起来。检查手机网络，或到「面板」点「手动切换中继」。";
      }
      autoRelayBusy = false;
      lastAutoCheckAt = System.currentTimeMillis();
      lastAutoAddr = Store.relayInputText(this);
      lastAutoUsable = usable;
      final String text = result;
      handler.post(() -> {
        autoRelayText = text;
        syncRelayNote();
        if (relayStatusTv != null) relayStatusTv.setText(relayStatusText());
      });
    }).start();
  }
  void copyText(String label, String text, String msg) {
    ClipboardManager cm = (ClipboardManager) getSystemService(CLIPBOARD_SERVICE);
    cm.setPrimaryClip(ClipData.newPlainText(label, text));
    toast(msg);
  }
  // ---------- Text layout: title / short body / kv / note / fold ----
  TextView cardTitle(String t) {
    TextView v = tv(t, 16, C_ON, true);
    v.setPadding(0, 0, 0, dp(2));
    return v;
  }
  TextView bodyText(String t) {
    TextView v = tv(t, 13, C_SUMMARY, false);
    v.setPadding(0, dp(4), 0, 0);
    return v;
  }
  LinearLayout noteBox(LinearLayout parent) {
    LinearLayout n = new LinearLayout(this);
    n.setOrientation(LinearLayout.VERTICAL);
    n.setBackground(cardBg(C_CONTAINER_HIGH));
    n.setPadding(dp(14), dp(10), dp(14), dp(10));
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
    lp.setMargins(0, dp(10), 0, 0);
    n.setLayoutParams(lp);
    parent.addView(n);
    return n;
  }
  TextView noteText(LinearLayout parent, String t, int color, boolean bold) {
    TextView v = tv(t, 13, color, bold);
    noteBox(parent).addView(v);
    return v;
  }
  View kvRow(String label, String value) {
    LinearLayout r = new LinearLayout(this);
    r.setOrientation(LinearLayout.HORIZONTAL);
    r.setPadding(0, dp(5), 0, dp(5));
    TextView l = tv(label, 13, C_SUMMARY, false);
    l.setLayoutParams(new LinearLayout.LayoutParams(dp(92), -2));
    r.addView(l);
    TextView v = tv(value, 13, C_ON, false);
    v.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
    r.addView(v);
    return r;
  }
  /** kvRow whose value view is returned for live status updates. */
  View kvRowValue(LinearLayout parent, String label, String value) {
    LinearLayout r = new LinearLayout(this);
    r.setOrientation(LinearLayout.HORIZONTAL);
    r.setPadding(0, dp(5), 0, dp(5));
    TextView l = tv(label, 13, C_SUMMARY, false);
    l.setLayoutParams(new LinearLayout.LayoutParams(dp(92), -2));
    r.addView(l);
    TextView v = tv(value, 13, C_ON, false);
    v.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
    r.addView(v);
    parent.addView(r);
    return v;
  }
  View bullet(String t) {
    LinearLayout r = new LinearLayout(this);
    r.setOrientation(LinearLayout.HORIZONTAL);
    r.setPadding(0, dp(3), 0, dp(3));
    TextView d = tv("·", 13, C_PRIMARY, true);
    d.setLayoutParams(new LinearLayout.LayoutParams(dp(14), -2));
    r.addView(d);
    TextView v = tv(t, 13, C_SUMMARY, false);
    v.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
    r.addView(v);
    return r;
  }
  TextView chip(String t, boolean on) {
    TextView v = tv(t, 12, on ? C_PRIMARY : C_SUMMARY, true);
    v.setPadding(dp(10), dp(5), dp(10), dp(5));
    v.setBackground(cardBg(on ? C_TERTIARY : C_CONTAINER_HIGH));
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-2, -2);
    lp.setMargins(0, 0, dp(8), 0);
    v.setLayoutParams(lp);
    return v;
  }
  LinearLayout chipRow(LinearLayout parent) {
    LinearLayout r = new LinearLayout(this);
    r.setOrientation(LinearLayout.HORIZONTAL);
    r.setPadding(0, dp(10), 0, 0);
    parent.addView(r);
    return r;
  }
  void addGuide(LinearLayout parent, String title, String body) {
    LinearLayout box = noteBox(parent);
    box.setVisibility(View.GONE);
    TextView t = tv(body, 13, C_SECONDARY, false);
    box.addView(t);
    Button b = secondaryBtn(title + "  ▸", v -> {
      boolean show = box.getVisibility() != View.VISIBLE;
      box.setVisibility(show ? View.VISIBLE : View.GONE);
      ((Button) v).setText(title + (show ? "  ▾" : "  ▸"));
    });
    parent.removeView(box);
    parent.addView(b);
    parent.addView(box);
  }
  /** Long prompt: folded code block, copy stays the primary action. */
  void addPromptFold(LinearLayout parent, String prompt) {
    LinearLayout box = noteBox(parent);
    box.setVisibility(View.GONE);
    TextView t = tv(prompt, 11, C_SECONDARY, false);
    t.setTypeface(Typeface.MONOSPACE);
    t.setTextIsSelectable(true);
    box.addView(t);
    Button b = secondaryBtn("查看配对提示词  ▸", v -> {
      boolean show = box.getVisibility() != View.VISIBLE;
      box.setVisibility(show ? View.VISIBLE : View.GONE);
      ((Button) v).setText("配对提示词" + (show ? "  ▾" : "  ▸"));
    });
    parent.removeView(box);
    parent.addView(b);
    parent.addView(box);
  }
  // Shizuku 安装包放在夸克分享里（和更新包同一个文件夹），
  // 点「下载安装 Shizuku」直接跳过去下载。
  void openShizukuInstall() {
    try {
      startActivity(new Intent(Intent.ACTION_VIEW,
          Uri.parse(QUARK_UPDATE_URL)));
    } catch (Exception e) {
      copyText("shizuku", QUARK_UPDATE_URL,
          "已复制下载链接，粘贴到浏览器打开，下载 Shizuku 安装");
    }
  }
  void openDevSettings() {
    try {
      startActivity(new Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS));
    } catch (Exception e) {
      toast("打不开开发者选项：设置→关于手机连点版本号 7 次后在系统设置里找");
    }
  }
  void openWirelessDebug() {
    try {
      startActivity(new Intent("android.settings.WIRELESS_DEBUGGING_SETTINGS"));
    } catch (Exception e) { openDevSettings(); }
  }
  // ---------- Navigation shell ----------
  // Two bottom tabs only: 配对 (home: status + mode picker + paired
  // devices/upgrade) / 面板 (reroute + relay + status/advanced).
  // Secondary pages: noroot/adb/root mode pages, pairflow (one-step
  // pairing prompt, only after 开始配对), device.
  // Entering a mode page or the pair-flow page auto-checks the relay.
  void go(String p) {
    if (!"panel".equals(p)) dirtyDeviceName = null;
    if ("noroot".equals(p) || "adb".equals(p) || "root".equals(p))
      Store.setSelectedMode(this, p);
    if ("noroot".equals(p) || "adb".equals(p) || "root".equals(p)
        || "pairflow".equals(p)) {
      pendingAutoCheck = true;
      pendingAutoRotate = "pairflow".equals(p);
    }
    page = p; build();
  }
  public void onBackPressed() {
    if (!"home".equals(page)) go("home");
    else super.onBackPressed();
  }
  void header(String title, String sub, boolean back) {
    if (back) {
      TextView b = tv("‹  返回", 16, C_PRIMARY, false);
      b.setPadding(dp(22), 0, dp(22), dp(6));
      b.setOnClickListener(v -> go("home"));
      root.addView(b);
    }
    TextView t = tv(title, 28, C_ON, true);
    t.setPadding(dp(22), 0, dp(22), 0);
    root.addView(t);
    if (sub != null) {
      TextView s = tv(sub, 13, C_SUMMARY, false);
      s.setPadding(dp(22), dp(6), dp(22), dp(16));
      s.setLineSpacing(0, 1.25f);
      root.addView(s);
    }
  }
  View bottomNav() {
    LinearLayout nav = new LinearLayout(this);
    nav.setOrientation(LinearLayout.HORIZONTAL);
    nav.setBackgroundColor(C_CONTAINER);
    nav.setPadding(dp(12), dp(8), dp(12), dp(14));
    String[][] items = {{"home", "配对"}, {"panel", "面板"}};
    for (String[] it : items) {
      boolean sel = it[0].equals(page)
          || ("home".equals(it[0]) && !"panel".equals(page));
      TextView t = tv(it[1], 15, sel ? C_PRIMARY : C_SUMMARY, sel);
      t.setGravity(Gravity.CENTER);
      t.setPadding(0, dp(8), 0, dp(8));
      if (sel) t.setBackground(cardBg(C_TERTIARY));
      t.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
      final String dest = it[0];
      t.setOnClickListener(v -> go(dest));
      nav.addView(t);
    }
    LinearLayout wrap = new LinearLayout(this);
    wrap.setOrientation(LinearLayout.VERTICAL);
    wrap.addView(divider());
    wrap.addView(nav);
    return wrap;
  }
  void build() {
    LinearLayout shell = new LinearLayout(this);
    shell.setOrientation(LinearLayout.VERTICAL);
    shell.setBackgroundColor(C_SURFACE);
    ScrollView sv = new ScrollView(this);
    scrollView = sv;
    sv.setLayoutParams(new LinearLayout.LayoutParams(-1, 0, 1));
    sv.setFillViewport(true);
    sv.setClipToPadding(false);
    sv.setVerticalScrollBarEnabled(true);
    sv.setScrollbarFadingEnabled(false);
    root = new LinearLayout(this);
    root.setOrientation(LinearLayout.VERTICAL);
    // Bottom safe area: last card must scroll fully clear of the nav bar.
    root.setPadding(0, dp(28), 0, dp(64));
    sv.addView(root);
    shell.addView(sv);
    shell.addView(bottomNav());

    JSONObject pend = Store.pending(this);
    lastPendingKey = pend == null ? "" : pend.optString("pairingId");
    if (pend != null) buildConsent(pend);
    else if ("noroot".equals(page)) buildModeNoroot();
    else if ("adb".equals(page)) buildModeAdb();
    else if ("root".equals(page)) buildModeRoot();
    else if ("pairflow".equals(page)) buildPairFlow();
    else if ("device".equals(page)) buildDevice();
    else if ("donate".equals(page)) buildDonate();
    else if ("wechatbot".equals(page)) buildWechatBot();
    else if ("discover".equals(page)) buildDiscover();
    else if ("gemini".equals(page)) buildGemini();
    else if ("filetransfer".equals(page)) buildFileTransfer();
    else if ("panel".equals(page)) buildPanel();
    else buildHome();
    setContentView(shell);
    if (pendingAutoCheck && pend == null
        && ("noroot".equals(page) || "adb".equals(page)
            || "root".equals(page) || "pairflow".equals(page)
            || "panel".equals(page))) {
      pendingAutoCheck = false;
      startAutoRelayCheck(pendingAutoRotate);
    }
  }

  void buildPreserveScroll() {
    final int y = scrollView == null ? 0 : scrollView.getScrollY();
    build();
    if (scrollView != null) scrollView.post(() -> scrollView.scrollTo(0, y));
  }
  void registerShizukuListener() {
    try {
      Class<?> k = Class.forName("rikka.shizuku.Shizuku");
      Class<?> iface = Class.forName(
          "rikka.shizuku.Shizuku$OnRequestPermissionResultListener");
      Object listener = java.lang.reflect.Proxy.newProxyInstance(
          getClassLoader(), new Class<?>[]{iface},
          (proxy, method, args) -> {
            if ("onRequestPermissionResult".equals(method.getName())
                && args != null && args.length == 2)
              onShizukuPermissionResult((Integer) args[0], (Integer) args[1]);
            return null;
          });
      k.getMethod("addRequestPermissionResultListener", iface)
          .invoke(null, listener);
      // Binder received/dead: Shizuku activated or killed after this
      // page opened must refresh truth and auto-continue a chosen
      // ADB upgrade, not wait for a manual re-detect tap.
      Class<?> recv = Class.forName(
          "rikka.shizuku.Shizuku$OnBinderReceivedListener");
      Object recvListener = java.lang.reflect.Proxy.newProxyInstance(
          getClassLoader(), new Class<?>[]{recv},
          (proxy, method, args) -> {
            handler.post(() -> { build(); resumeUpgradeCheck(); });
            return null;
          });
      k.getMethod("addBinderReceivedListenerSticky", recv)
          .invoke(null, recvListener);
      Class<?> dead = Class.forName(
          "rikka.shizuku.Shizuku$OnBinderDeadListener");
      Object deadListener = java.lang.reflect.Proxy.newProxyInstance(
          getClassLoader(), new Class<?>[]{dead},
          (proxy, method, args) -> {
            handler.post(this::build);
            return null;
          });
      k.getMethod("addBinderDeadListener", dead).invoke(null, deadListener);
    } catch (Throwable ignored) {}
  }

  // ---------- Home: pick a mode, nothing else ----------
  String rerouteStatusText() {
    boolean running = RerouteVpnService.isRunning();
    StringBuilder b = new StringBuilder();
    b.append(running ? "运行中" : "已关闭");
    if (!running && !plainRerouteNote().isEmpty())
      b.append(" · ").append(plainRerouteNote());
    b.append("\n只影响 Muse，其他 App 不受影响。");
    if (running && Store.paired(this) && AppRelay.egressCount() == 0)
      b.append("\n备用连接还没准备好：让 Muse 按配对提示启动改道出口后，这里会自动变好。");
    if (running && Store.paired(this) && AppRelay.egressCount() > 0)
      b.append("\n备用连接已准备好。");
    return b.toString();
  }
  void startRerouteService() {
    Intent v = new Intent(this, RerouteVpnService.class)
        .setAction(RerouteVpnService.ACTION_START);
    if (Build.VERSION.SDK_INT >= 26) startForegroundService(v);
    else startService(v);
  }
  void toggleReroute() {
    if (RerouteVpnService.isRunning()) {
      Intent v = new Intent(this, RerouteVpnService.class)
          .setAction(RerouteVpnService.ACTION_STOP);
      if (Build.VERSION.SDK_INT >= 26) startForegroundService(v);
      else startService(v);
      toast("改道直连已关闭");
      handler.postDelayed(this::build, 600);
      return;
    }
    if (RerouteVpnService.presentMusePackages(this).isEmpty()) {
      toastLong("没找到 Muse App，改道没开启");
      return;
    }
    // System VPN consent once; afterwards one-tap on/off. ADB/root
    // editions use the same switch (root may pre-grant ACTIVATE_VPN,
    // then prepare() returns null and it starts with no dialog).
    Intent consent = VpnService.prepare(this);
    if (consent != null) {
      toastLong("第一次开启，请在系统弹窗里点允许");
      startActivityForResult(consent, REQ_VPN);
    } else {
      startRerouteService();
      toast("改道直连开启中");
      handler.postDelayed(this::build, 800);
    }
  }
  String rerouteSummaryText() {
    if (!RerouteVpnService.isRunning())
      return "已关闭 · 只影响 Muse"
          + (plainRerouteNote().isEmpty() ? ""
              : " · " + plainRerouteNote());
    return "运行中 · 只影响 Muse";
  }
  void addRerouteCard() { addRerouteCard(true); }
  void addRerouteCard(boolean full) {
    boolean running = RerouteVpnService.isRunning();
    LinearLayout c = card();
    c.addView(row("改道直连",
        running ? "运行中，只影响 Muse"
            : "已关闭，点下面开启（第一次需点一次允许）",
        running, null));
    rerouteStatusTv = noteText(c,
        full ? rerouteStatusText() : rerouteSummaryText(),
        C_SECONDARY, false);
    c.addView(primaryBtn(running ? "关闭改道直连" : "开启改道直连",
        v -> toggleReroute()));
    LinearLayout testBox = noteBox(c);
    testBox.setVisibility(View.GONE);
    TextView testOut = tv("", 13, C_SECONDARY, false);
    testBox.addView(testOut);
    c.removeView(testBox);
    c.addView(secondaryBtn("检测连接", v -> {
      testBox.setVisibility(View.VISIBLE);
      testOut.setText("检测中…");
      new Thread(() -> {
        String r = RerouteVpnService.egressSelfTest(this);
        handler.post(() -> testOut.setText(r));
      }).start();
    }));
    c.addView(testBox);
  }

  // ---------- 一键升档: detect -> user chooses -> authorize -> sync ----
  /** One card, on the manage page only, executed in place there.
   *  Flow: tap 一键升档 -> detect root/Shizuku
   *  truth -> guide + recommend, but root vs ADB is the USER's choice
   *  (never silently upgrade to root) -> authorize the chosen path ->
   *  upgrade paired record in place -> notify Muse, wait ack.
   *  Exactly one primary action per state; failures show one clear
   *  next step in the same card. */
  String upgradeBaseMode = "";
  String upgradePhase = "idle"; // idle|detecting|choose|authorizing|adbSetup|rootFailed|adbFailed|upgrading|syncing|done|syncFailed
  String upgradeChoice = "";    // root|adb, set only by user tap
  String upgradeFrom = "";
  String upgradeNote = "";
  boolean probeRootReady, probeRooted, probeAdbReady;
  boolean probeShizukuInstalled, probeShizukuRunning, probeShizukuGranted;
  LinearLayout upgradeCard;

  void addUpgradeCard(String baseMode) {
    upgradeBaseMode = baseMode;
    section("升档");
    upgradeCard = card();
    renderUpgrade();
  }
  View optionRow(String title, String desc, boolean primary,
      View.OnClickListener l) {
    LinearLayout r = new LinearLayout(this);
    r.setOrientation(LinearLayout.VERTICAL);
    r.setBackground(cardBg(primary ? C_PRIMARY : C_CONTAINER_HIGH));
    r.setPadding(dp(16), dp(12), dp(16), dp(12));
    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
    lp.setMargins(0, dp(10), 0, 0);
    r.setLayoutParams(lp);
    r.addView(tv(title, 16, primary ? C_ON_PRIMARY : C_ON, true));
    r.addView(tv(desc, 13, primary ? C_ON_PRIMARY : C_SUMMARY, false));
    r.setOnClickListener(l);
    return r;
  }
  TextView smallLink(String text, View.OnClickListener l) {
    TextView t = tv(text, 13, C_PRIMARY, false);
    t.setPadding(0, dp(12), 0, dp(2));
    t.setOnClickListener(l);
    return t;
  }
  void renderUpgrade() {
    if (upgradeCard == null) return;
    LinearLayout c = upgradeCard;
    c.removeAllViews();
    String pm = upgradeBaseMode.isEmpty()
        ? Store.pairedMode(this) : upgradeBaseMode;
    if (!Store.paired(this)) {
      c.addView(tv("还没配对。先在「配对」页配对，配对后点进已配对设备"
          + "在这里升档。", 14, C_SUMMARY, false));
      c.addView(primaryBtn("去配对", v -> go("home")));
      return;
    }
    if ("root".equals(pm) && !"upgrading".equals(upgradePhase)
        && !"syncing".equals(upgradePhase)) {
      c.addView(tv("这个 Muse 已是最高档 root 版，无需升档。",
          15, C_PRIMARY, true));
      if (!upgradeNote.isEmpty())
        c.addView(tv(upgradeNote, 13, C_SUMMARY, false));
      return;
    }
    switch (upgradePhase) {
      case "detecting": {
        c.addView(tv("正在检测这台手机能升哪档…", 14, C_ON, false));
        Button b = primaryBtn("检测中…", v -> {});
        b.setEnabled(false); b.setAlpha(0.6f);
        c.addView(b);
        break;
      }
      case "choose": renderUpgradeChoose(c, pm); break;
      case "authorizing": {
        c.addView(tv(upgradeNote, 14, C_ON, false));
        Button b = primaryBtn("等待授权…", v -> {});
        b.setEnabled(false); b.setAlpha(0.6f);
        c.addView(b);
        break;
      }
      case "adbSetup": renderAdbSetup(c); break;
      case "rootFailed": {
        c.addView(tv(upgradeNote, 14, C_ON, false));
        String mgr = Shell.rootManagerPkg(this);
        if (!mgr.isEmpty())
          c.addView(primaryBtn("打开 " + Shell.rootManagerName(this)
              + " 给 Muse Phone Bridge 授权", v -> {
            try {
              startActivity(getPackageManager().getLaunchIntentForPackage(mgr));
            } catch (Exception e) { toast("打不开 root 管理器，请手动打开"); }
          }));
        c.addView(secondaryBtn("重新请求 root 授权", v -> chooseRoot()));
        if (Store.isUpgrade(pm, "adb"))
          c.addView(smallLink("改用 ADB 版（免 root，需 Shizuku）",
              v -> chooseAdb()));
        break;
      }
      case "adbFailed": {
        c.addView(tv(upgradeNote, 14, C_ON, false));
        c.addView(primaryBtn("重新请求 Shizuku 授权", v -> chooseAdb()));
        if (probeRooted && Store.isUpgrade(pm, "root"))
          c.addView(smallLink("改用 root 版（能力最全）", v -> chooseRoot()));
        break;
      }
      case "upgrading":
      case "syncing": {
        c.addView(tv(upgradeNote, 14, C_ON, false));
        Button b = primaryBtn("升档中…", v -> {});
        b.setEnabled(false); b.setAlpha(0.6f);
        c.addView(b);
        break;
      }
      case "done": {
        c.addView(tv(upgradeNote, 15, C_PRIMARY, true));
        break;
      }
      case "syncFailed": {
        c.addView(tv(upgradeNote, 14, C_ON, false));
        c.addView(primaryBtn("重新通知 Muse 同步",
            v -> notifyUpgradeSync(upgradeFrom, upgradeChoice)));
        break;
      }
      default: { // idle
        int n = Store.clients(this).length();
        c.addView(cardTitle("当前：" + Store.modeName(pm)));
        c.addView(bullet("root / ADB 由你选"));
        c.addView(bullet("授权通过即升档，不用重新配对"));
        if (n > 1)
          c.addView(bullet("全部 " + n + " 个已配对 Muse 一起升"));
        c.addView(primaryBtn("一键升档", v -> startUpgradeDetect()));
        if (!upgradeNote.isEmpty()) {
          TextView note = tv(upgradeNote, 13, C_SUMMARY, false);
          note.setPadding(0, dp(8), 0, 0);
          c.addView(note);
        }
      }
    }
  }
  /** Choice matrix: both ready -> two option cards, recommended marked,
   *  user taps one. One ready -> only that primary. Rooted but this
   *  app unauthorized -> request-root primary, ADB small alternative.
   *  Neither -> guide to enable one, one sentence on the difference. */
  void renderUpgradeChoose(LinearLayout c, String pm) {
    boolean canRoot = !"root".equals(pm);
    boolean canAdb = Store.isUpgrade(pm, "adb");
    if (probeRootReady && probeAdbReady && canRoot && canAdb) {
      c.addView(tv("两条路都可用，你选一条：", 14, C_ON, true));
      c.addView(optionRow("升到 root 版（推荐）",
          "能力最全；已授权，点完直接升档", true,
          v -> chooseRoot()));
      c.addView(optionRow("升到 ADB 版",
          "免 root，能力次之；已就绪，点完直接升档", false,
          v -> chooseAdb()));
    } else if (probeRootReady && canRoot) {
      c.addView(tv("root 已授权，可以直接升档。", 14, C_ON, false));
      c.addView(primaryBtn("升到 root 版", v -> chooseRoot()));
    } else if (probeAdbReady && canAdb && probeRooted && canRoot) {
      c.addView(tv("ADB 已就绪；这台手机已 root，root 版能力更全，你选：",
          14, C_ON, true));
      c.addView(optionRow("请求 root 授权，升 root 版（推荐）",
          "能力最全；弹窗里点允许", true, v -> chooseRoot()));
      c.addView(optionRow("直接升到 ADB 版",
          "免 root，能力次之；不用等授权", false, v -> chooseAdb()));
    } else if (probeAdbReady && canAdb) {
      c.addView(tv("ADB 已就绪，可以直接升档。", 14, C_ON, false));
      c.addView(primaryBtn("升到 ADB 版", v -> chooseAdb()));
    } else if (probeRooted && canRoot) {
      c.addView(tv("这台手机已 root，还没给本应用授权。", 14, C_ON, false));
      c.addView(primaryBtn("请求 root 授权，升 root 版（推荐）",
          v -> chooseRoot()));
      if (canAdb)
        c.addView(smallLink("改用 ADB 版（免 root，需 Shizuku）",
            v -> chooseAdb()));
    } else if (canAdb) {
      c.addView(tv("没检测到 root。开通 ADB 版即可升档（免 root，能力次之）。",
          14, C_ON, false));
      renderAdbSetupAction(c);
    } else {
      c.addView(tv("当前" + Store.modeName(pm) + "，没有可升的档位。",
          14, C_SUMMARY, false));
    }
  }
  /** Single next action for the Shizuku path, by its real state. */
  void renderAdbSetupAction(LinearLayout c) {
    if (!probeShizukuInstalled) {
      c.addView(tv("还没装 Shizuku：点下面直接下载安装，"
          + "装好再回来。", 13, C_SUMMARY, false));
      c.addView(primaryBtn("下载安装 Shizuku", v -> {
        upgradeChoice = "adb"; upgradePhase = "adbSetup"; renderUpgrade();
        downloadShizuku();
      }));
      c.addView(secondaryBtn("夸克网盘下载 Shizuku（备用）",
          v -> openShizukuInstall()));
    } else if (!probeShizukuRunning) {
      c.addView(tv("Shizuku 已安装，还没激活：在 Shizuku 里用无线调试配对激活。",
          13, C_SUMMARY, false));
      c.addView(primaryBtn("打开 Shizuku 激活", v -> {
        upgradeChoice = "adb"; upgradePhase = "adbSetup"; renderUpgrade();
        try {
          startActivity(getPackageManager()
              .getLaunchIntentForPackage(Shell.SHIZUKU_PKG));
        } catch (Exception e) { openShizukuInstall(); }
      }));
      c.addView(smallLink("打开无线调试设置", v -> openWirelessDebug()));
    } else if (!probeShizukuGranted) {
      c.addView(primaryBtn("请求 Shizuku 授权", v -> chooseAdb()));
    } else {
      c.addView(primaryBtn("升到 ADB 版", v -> chooseAdb()));
    }
  }
  void renderAdbSetup(LinearLayout c) {
    c.addView(tv("装好并激活 Shizuku、授权本应用后，回到这个已配对"
        + "设备页会自动继续升档；只装好还没激活时，回来这里会显示下一步。",
        14, C_ON, false));
    renderAdbSetupAction(c);
    if (probeRooted)
      c.addView(smallLink("改用 root 版（能力最全）", v -> chooseRoot()));
  }
  void startUpgradeDetect() {
    if (!Store.paired(this)) { go("home"); return; }
    upgradePhase = "detecting";
    upgradeNote = "";
    renderUpgrade();
    new Thread(() -> {
      // Detect without invoking su: an unauthorized su probe can pop
      // the manager dialog before the user has chosen, and repeated
      // probes get silently denied. Root authorization is requested
      // only after the user picks root.
      probeRootReady = Shell.rootReadyCached();
      probeRooted = Shell.deviceRooted(this);
      probeShizukuInstalled = Shell.shizukuInstalled(this);
      probeShizukuRunning = probeShizukuInstalled && Shell.shizukuApiPresent();
      probeShizukuGranted = probeShizukuRunning && Shell.shizukuGranted();
      probeAdbReady = probeShizukuGranted;
      handler.post(() -> {
        upgradePhase = "choose";
        renderUpgrade();
      });
    }).start();
  }
  void chooseRoot() {
    upgradeChoice = "root";
    if (Shell.rootReadyCached()) { doUpgrade("root"); return; }
    upgradePhase = "authorizing";
    upgradeNote = "请在 " + Shell.rootManagerName(this)
        + " 弹窗里允许 Muse Phone Bridge，允许后自动升档。";
    renderUpgrade();
    new Thread(() -> {
      boolean ok = Shell.requestRoot();
      handler.post(() -> {
        if (ok) { probeRootReady = true; doUpgrade("root"); }
        else {
          upgradePhase = "rootFailed";
          upgradeNote = "没拿到 root 授权（弹窗没出现或点了拒绝），"
              + "档位没变。在 " + Shell.rootManagerName(this)
              + " 的超级用户列表里给 Muse Phone Bridge 打开授权，"
              + "回到这个已配对设备页会自动继续。";
          renderUpgrade();
        }
      });
    }).start();
  }
  void chooseAdb() {
    upgradeChoice = "adb";
    probeShizukuInstalled = Shell.shizukuInstalled(this);
    probeShizukuRunning = probeShizukuInstalled && Shell.shizukuApiPresent();
    probeShizukuGranted = probeShizukuRunning && Shell.shizukuGranted();
    probeAdbReady = probeShizukuGranted;
    if (probeAdbReady) { doUpgrade("adb"); return; }
    if (probeShizukuRunning && !probeShizukuGranted) {
      upgradePhase = "authorizing";
      upgradeNote = "请在 Shizuku 弹窗里允许 Muse Phone Bridge，允许后自动升档。";
      renderUpgrade();
      if (!Shell.shizukuRequestPermission(42)) {
        upgradePhase = "adbFailed";
        upgradeNote = "Shizuku 授权请求没发出去，档位没变。打开 Shizuku 手动授权 Muse Phone Bridge 后回到这个已配对设备页。";
        renderUpgrade();
      }
      return;
    }
    upgradePhase = "adbSetup";
    renderUpgrade();
  }
  /** Shizuku permission result (registered in onCreate). */
  void onShizukuPermissionResult(int requestCode, int grantResult) {
    if (requestCode == 43) {
      handler.post(() -> {
        toast(grantResult == android.content.pm.PackageManager.PERMISSION_GRANTED
            ? "Shizuku 已授权" : "Shizuku 没授权");
        build();
      });
      return;
    }
    if (requestCode != 42 || !"adb".equals(upgradeChoice)) return;
    handler.post(() -> {
      if (grantResult == android.content.pm.PackageManager.PERMISSION_GRANTED) {
        probeShizukuGranted = true; probeAdbReady = true;
        doUpgrade("adb");
      } else {
        upgradePhase = "adbFailed";
        upgradeNote = "Shizuku 没授权，档位没变。点下面重新请求，或在 Shizuku 里手动授权 Muse Phone Bridge。";
        renderUpgrade();
      }
    });
  }
  /** Returning from root manager / Shizuku / settings: re-check the
   *  chosen path once and continue alone. No background su spam. */
  void resumeUpgradeCheck() {
    if ("rootFailed".equals(upgradePhase) && "root".equals(upgradeChoice)) {
      upgradePhase = "authorizing";
      upgradeNote = "正在确认 root 授权…";
      renderUpgrade();
      new Thread(() -> {
        boolean ok = Shell.requestRoot();
        handler.post(() -> {
          if (ok) { probeRootReady = true; doUpgrade("root"); }
          else { upgradePhase = "rootFailed"; renderUpgrade(); }
        });
      }).start();
    } else if ("adbSetup".equals(upgradePhase) && "adb".equals(upgradeChoice)) {
      probeShizukuInstalled = Shell.shizukuInstalled(this);
      probeShizukuRunning = probeShizukuInstalled && Shell.shizukuApiPresent();
      probeShizukuGranted = probeShizukuRunning && Shell.shizukuGranted();
      probeAdbReady = probeShizukuGranted;
      if (probeAdbReady) doUpgrade("adb");
      else renderUpgrade();
    }
  }
  void doUpgrade(String mode) {
    String from = upgradeBaseMode.isEmpty()
        ? Store.pairedMode(this) : upgradeBaseMode;
    if (!Store.isUpgrade(from, mode)) {
      upgradePhase = "idle";
      upgradeNote = "当前已是" + Store.modeName(from) + "，无需升档。";
      renderUpgrade();
      return;
    }
    // Authorization is re-verified for real before the mode changes;
    // a stale probe never upgrades on paper only.
    boolean authorized = "root".equals(mode)
        ? Shell.rootReadyCached() : Shell.adbReady(this);
    if (!authorized) {
      upgradePhase = "root".equals(mode) ? "rootFailed" : "adbFailed";
      upgradeNote = ("root".equals(mode)
          ? "还没确认到 root 授权，档位没变。点下面重新请求授权。"
          : "还没确认到 Shizuku 授权，档位没变。点下面重新请求授权。");
      renderUpgrade();
      return;
    }
    int n = Store.upgradeAllInPlace(this, mode);
    Store.setUpgradePending(this, false);
    Store.setPairState(this, "connected", 0, "", "upgrade", mode);
    Store.audit(this, "一键升档：" + from + " → " + mode + "，已给 " + n
        + " 个已配对 Muse 原地开通");
    BridgeService.refreshNotification(this);
    upgradePhase = "syncing";
    upgradeNote = "已升到" + Store.modeName(mode)
        + "，正在通知你的 Muse 同步…";
    Store.setUpgradeResult(this, upgradeNote);
    upgradeFrom = from;
    upgradeBaseMode = mode;
    renderUpgrade();
    notifyUpgradeSync(from, mode);
  }
  void notifyUpgradeSync(String from, String mode) {
    upgradePhase = "syncing";
    upgradeNote = "已升到" + Store.modeName(mode)
        + "，正在通知你的 Muse 同步…";
    renderUpgrade();
    new Thread(() -> {
      String result;
      boolean ok = false;
      try {
        BridgeService.upgradeNotice(this, from, mode);
        long deadline = System.currentTimeMillis() + 90_000;
        result = null;
        while (System.currentTimeMillis() < deadline) {
          Thread.sleep(3000);
          JSONObject st = BridgeService.upgradeStatus(this);
          JSONObject ack = st.optJSONObject("ack");
          if (ack != null && ack.optLong("noticeAt", 0) > 0
              && !st.optBoolean("pending")) {
            ok = ack.optBoolean("ok")
                && mode.equals(ack.optString("toMode"));
            result = ok
                ? "升档完成：已是" + Store.modeName(mode) + "。"
                    + ("root".equals(mode)
                        ? "想装桥模块时，告诉你的 Muse「装桥模块」即可。"
                        : "")
                : "手机上已升到" + Store.modeName(mode)
                    + "，Muse 还没同步上。点下面重新通知，"
                    + "或告诉 Muse 同步一下。";
            break;
          }
        }
        if (result == null)
          result = "手机上已升到" + Store.modeName(mode)
              + "，Muse 可能不在线，还没同步上。"
              + "它上线后点下面重新通知即可。";
      } catch (Exception e) {
        result = "手机上已升到" + Store.modeName(mode)
            + "，通知 Muse 没成功。稍后点下面重新通知。";
      }
      final String text = result;
      final boolean done = ok;
      handler.post(() -> {
        upgradePhase = done ? "done" : "syncFailed";
        upgradeNote = text;
        Store.setUpgradeResult(this, text);
        renderUpgrade();
        if (done) handler.postDelayed(this::buildPreserveScroll, 800);
      });
    }).start();
  }


  // ---------- 复制提示词后直达 Muse ----------
  void openMuseApp() {
    try {
      Intent i = getPackageManager()
          .getLaunchIntentForPackage("com.facebook.aura");
      if (i == null) throw new Exception("no muse");
      i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
      startActivity(i);
      toast("已打开 Muse，粘贴发送即可");
    } catch (Exception e) {
      toastLong("提示词已复制。没打开 Muse，请手动打开 Muse 粘贴发送");
    }
  }
  void copyAndOpenMuse(String text) {
    boolean ok = copyTextVerified("muse-bridge-pair", text);
    if (ok) openMuseApp();
    else toastLong("复制没成功，再点一次");
  }
  String lastSeenText(JSONObject cl) {
    long seen = cl.optLong("lastSeenAt", 0);
    if (seen > 0) return "最后在线 " + fmtTime(seen);
    long pairedAt = cl.optLong("pairedAt", 0);
    return pairedAt > 0 ? "配对于 " + fmtTime(pairedAt) + "，还没连过"
        : "还没连过";
  }
  /** Online truth per paired Muse: there is no always-on presence
   *  signal from the Muse side, so 在线 means exactly "sent a
   *  command within the last 5 minutes" (lastSeenAt is written on
   *  every authenticated command). Anything older is 离线 with the
   *  real last-seen time; never-connected says so. */
  static final long ONLINE_WINDOW_MS = 5L * 60 * 1000;
  boolean clientOnline(JSONObject cl) {
    long seen = cl.optLong("lastSeenAt", 0);
    return seen > 0
        && System.currentTimeMillis() - seen <= ONLINE_WINDOW_MS;
  }
  String clientOnlineText(JSONObject cl) {
    long seen = cl.optLong("lastSeenAt", 0);
    if (seen <= 0) return "离线 · " + lastSeenText(cl);
    long agoMin = Math.max(0,
        (System.currentTimeMillis() - seen) / 60000);
    String ago = agoMin < 1 ? "刚刚"
        : agoMin < 60 ? agoMin + " 分钟前"
        : agoMin < 1440 ? (agoMin / 60) + " 小时前"
        : (agoMin / 1440) + " 天前";
    return (clientOnline(cl) ? "在线" : "离线")
        + " · 最后在线 " + fmtTime(seen) + "（" + ago + "）";
  }
  View rowPill(String title, String summary, String pill,
      boolean on, View.OnClickListener l) {
    LinearLayout r = new LinearLayout(this);
    r.setOrientation(LinearLayout.HORIZONTAL);
    r.setGravity(Gravity.CENTER_VERTICAL);
    r.setPadding(0, dp(10), 0, dp(10));
    LinearLayout texts = new LinearLayout(this);
    texts.setOrientation(LinearLayout.VERTICAL);
    texts.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
    texts.addView(tv(title, 16, C_ON, false));
    if (summary != null && !summary.isEmpty())
      texts.addView(tv(summary, 13, C_SUMMARY, false));
    r.addView(texts);
    TextView p = tv(pill, 13, on ? C_PRIMARY : C_ERROR, true);
    p.setPadding(dp(12), dp(6), dp(12), dp(6));
    p.setBackground(cardBg(on ? C_TERTIARY : C_CONTAINER_HIGH));
    r.addView(p);
    if (l != null) r.setOnClickListener(l);
    return r;
  }
  boolean notifPermOn() {
    return Build.VERSION.SDK_INT < 33 || checkSelfPermission(
        "android.permission.POST_NOTIFICATIONS")
        == android.content.pm.PackageManager.PERMISSION_GRANTED;
  }
  void openNotifPerm() {
    if (Build.VERSION.SDK_INT >= 33 && !notifPermOn()) {
      requestPermissions(
          new String[]{"android.permission.POST_NOTIFICATIONS"}, 43);
      return;
    }
    try {
      Intent i = new Intent(
          "android.settings.APP_NOTIFICATION_SETTINGS");
      i.putExtra("android.provider.extra.APP_PACKAGE", getPackageName());
      startActivity(i);
    } catch (Exception e) { KeepAlive.openAppDetails(this); }
  }
  String shizukuPlain() {
    String st = Shell.shizukuState(this);
    if ("ready".equals(st)) return "正常，已激活并授权";
    if ("not_installed".equals(st)) return "还没装，点此下载安装";
    if ("not_granted".equals(st)) return "已激活，未授权本应用，点此请求授权";
    return "已安装，未激活，点此打开 Shizuku 激活";
  }
  void fixShizuku() {
    String st = Shell.shizukuState(this);
    if ("ready".equals(st)) { go("adb"); return; }
    if ("not_installed".equals(st)) { downloadShizuku(); return; }
    if ("not_granted".equals(st)) {
      if (!Shell.shizukuRequestPermission(43))
        toastLong("授权请求没发出去，打开 Shizuku 手动授权 Muse Phone Bridge");
      return;
    }
    try {
      startActivity(getPackageManager()
          .getLaunchIntentForPackage(Shell.SHIZUKU_PKG));
    } catch (Exception e) { downloadShizuku(); }
  }
  /** 脱敏诊断文本: no addresses, no codes, no personal info. */
  String diagText() {
    StringBuilder b = new StringBuilder();
    b.append("Muse Phone Bridge 诊断\n");
    b.append("版本 v").append(Caps.VERSION).append("\n");
    b.append("手机 ").append(Build.MANUFACTURER).append(" ")
        .append(Build.MODEL).append(" · Android ")
        .append(Build.VERSION.RELEASE).append("\n");
    JSONArray clients = Store.clients(this);
    b.append("配对 ").append(clients.length()).append(" 个 Muse\n");
    for (int i = 0; i < clients.length(); i++) {
      JSONObject cl = clients.optJSONObject(i);
      if (cl == null) continue;
      b.append("- ").append(cl.optString("name", "Muse"))
          .append(" · ").append(Store.modeName(Store.clientMode(cl)))
          .append(" · ").append(lastSeenText(cl)).append("\n");
    }
    b.append("连接 ").append(AppRelay.frontUrls().isEmpty()
        ? "正在连接" : AppRelay.healthyCount() > 0
        ? "正常" : "正在恢复").append("\n");
    b.append("连接状态 ").append(pairedStatusText()).append("\n");
    b.append("Shizuku ").append(shizukuPlain()).append("\n");
    b.append("无障碍 ").append(Caps.accessibilityOn(this)
        ? "已开启" : "未开启").append("\n");
    b.append("通知监听 ").append(Caps.notificationOn(this)
        ? "已开启" : "未开启").append("\n");
    b.append("通知权限 ").append(notifPermOn()
        ? "已允许" : "未允许").append("\n");
    b.append("电池白名单 ").append(KeepAlive.batteryWhitelisted(this)
        ? "已加入" : "未加入").append("\n");
    b.append("改道直连 ").append(RerouteVpnService.isRunning()
        ? "运行中" : "已关闭").append("\n");
    b.append(Store.lastCommandText(this)).append("\n");
    b.append("最近记录:\n");
    String audit = Store.auditText(this);
    String[] lines = audit.split("\n");
    for (int i = Math.max(0, lines.length - 12); i < lines.length; i++)
      b.append(lines[i]).append("\n");
    return b.toString();
  }
  /** 连不上？一键诊断: every red row taps straight to its fix. */
  void addDiagCard() {
    section("连不上？一键诊断");
    LinearLayout c = card();
    c.addView(bodyText("红的点下去直接去修，绿的表示正常。"));
    boolean relayOk = AppRelay.healthyCount() > 0;
    LinearLayout outBox = noteBox(c);
    outBox.setVisibility(View.GONE);
    TextView detectOut = tv("", 13, C_SECONDARY, false);
    outBox.addView(detectOut);
    c.addView(rowPill("连接", relayOk ? "正常，Muse 能连上"
        : AppRelay.frontUrls().isEmpty()
        ? "正在连接，稍等几秒；点此检测"
        : "暂时连不上，点此检测并自动修复",
        relayOk ? "正常" : "去修复", relayOk,
        v -> detectRelay(detectOut)));
    c.addView(divider());
    int paired = Store.clients(this).length();
    c.addView(rowPill("配对", paired > 0
        ? "已配对 " + paired + " 个 Muse"
        : "还没配对，点此去配对",
        paired > 0 ? "正常" : "去配对", paired > 0,
        v -> go("home")));
    c.addView(divider());
    boolean szOk = "ready".equals(Shell.shizukuState(this));
    c.addView(rowPill("Shizuku", shizukuPlain(),
        szOk ? "正常" : "去修复", szOk, v -> fixShizuku()));
    c.addView(divider());
    boolean npOk = notifPermOn();
    c.addView(rowPill("通知权限", npOk
        ? "已允许，配对码和提醒能弹出"
        : "未允许，配对码可能不弹，点此允许",
        npOk ? "正常" : "去开启", npOk, v -> openNotifPerm()));
    c.addView(divider());
    boolean nlOk = Caps.notificationOn(this);
    c.addView(rowPill("通知监听", nlOk ? "已开启"
        : "未开启，Muse 看不到通知，点此去开启",
        nlOk ? "正常" : "去开启", nlOk, v -> {
          try {
            startActivity(new Intent(
                "android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"));
          } catch (Exception e) {
            toast("打不开通知监听设置，请在系统设置里找");
          }
        }));
    c.addView(divider());
    boolean a11yOk = Caps.accessibilityOn(this);
    c.addView(rowPill("无障碍", a11yOk ? "已开启"
        : "未开启，免 root 版读界面需要它，点此去开启",
        a11yOk ? "正常" : "去开启", a11yOk, v -> {
          try {
            startActivity(new Intent(
                Settings.ACTION_ACCESSIBILITY_SETTINGS));
          } catch (Exception e) { toast("打不开无障碍设置"); }
        }));
    c.addView(divider());
    boolean battOk = KeepAlive.batteryWhitelisted(this);
    c.addView(rowPill("电池白名单", battOk ? "已加入，不容易被关掉"
        : "未加入，后台容易被系统关掉，点此加入",
        battOk ? "正常" : "去开启", battOk,
        v -> KeepAlive.requestBatteryWhitelist(this)));
    c.addView(divider());
    c.addView(rowPill("自启动", "系统不让 App 查这一项，点此去确认已打开",
        "去确认", false, v -> KeepAlive.openAutostart(this)));
    c.addView(divider());
    c.addView(rowPill("后台运行", "省电策略建议选无限制，点此去确认",
        "去确认", false,
        v -> KeepAlive.openBackgroundSettings(this)));
    c.addView(divider());
    boolean rrOk = RerouteVpnService.isRunning();
    boolean rrWant = Store.rerouteDesired(this);
    c.addView(rowPill("改道直连", rrOk ? "运行中，只影响 Muse"
        : rrWant ? "之前开着现在没运行，点此重新开启"
        : "已关闭，不用可不管，点此开启",
        rrOk ? "正常" : rrWant ? "去修复" : "未开启", rrOk,
        v -> toggleReroute()));
    c.removeView(outBox);
    c.addView(outBox);
    c.addView(secondaryBtn("重新检测", v -> {
      toast("正在重新检测…");
      new Thread(() -> {
        AppRelay.start(this);
        AppRelay.probeAll(); // real request per front, not a rebuild
        handler.post(() -> { build(); toast("已重新检测"); });
      }).start();
    }));
    c.addView(primaryBtn("一键复制诊断信息", v -> {
      boolean ok = copyTextVerified("muse-bridge-diag", diagText());
      toastLong(ok ? "诊断信息已复制，可发给 Muse 看"
          : "复制没成功，再点一次");
    }));
  }
  // ---------- App 内下载安装（更新 / Shizuku） ----------
  void setDownloadStatus(String t) {
    downloadStatusText = t;
    handler.post(() -> {
      if (downloadStatusTv != null) downloadStatusTv.setText(t);
      setUpdateStatus(t);
    });
  }
  boolean installPermOk() {
    return Build.VERSION.SDK_INT < 26
        || getPackageManager().canRequestPackageInstalls();
  }
  boolean ensureInstallPerm() {
    if (installPermOk()) return true;
    toastLong("先允许本应用安装应用，允许后回来再点一次下载");
    setDownloadStatus("还没允许本应用安装应用："
        + "在打开的页面里打开允许，再回来点下载。");
    try {
      startActivity(new Intent(
          Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
          Uri.parse("package:" + getPackageName())));
    } catch (Exception e) { KeepAlive.openAppDetails(this); }
    return false;
  }
  /** GitHub latest release apk asset: {tag,url,name,size,sha256}. */
  String[] githubLatestApk(String repo) throws Exception {
    JSONObject rel = httpJson("GET",
        "https://api.github.com/repos/" + repo + "/releases/latest",
        null);
    String tag = rel.optString("tag_name", "").replaceFirst("^v", "");
    JSONArray assets = rel.optJSONArray("assets");
    String[] best = null;
    boolean ownRepo = repo.contains("muse-phone-bridge");
    if (assets != null) for (int i = 0; i < assets.length(); i++) {
      JSONObject a = assets.optJSONObject(i);
      if (a == null) continue;
      String name = a.optString("name", "");
      String lower = name.toLowerCase(Locale.US);
      if (!lower.endsWith(".apk")) continue;
      // Exact asset only: our update must be muse-bridge-v<tag>.apk,
      // Shizuku must be a shizuku*.apk. Never grab a random apk.
      boolean exact = ownRepo
          ? name.equals("muse-bridge-v" + tag + ".apk")
          : lower.startsWith("shizuku");
      if (!exact) continue;
      String sha = a.optString("digest", "");
      if (sha.startsWith("sha256:")) sha = sha.substring(7);
      else sha = "";
      best = new String[]{tag, a.optString("browser_download_url", ""),
          name, String.valueOf(a.optLong("size", 0)), sha};
      break;
    }
    if (best == null || best[1].isEmpty())
      throw new Exception("no apk asset");
    return best;
  }
  void downloadUpdate() {
    if (downloadBusy) { toast("正在下载，等它完成"); return; }
    if (!ensureInstallPerm()) return;
    if (!latestApkUrl.isEmpty()
        && compareVersion(latestVersion, Caps.VERSION) > 0) {
      downloadAndInstall(latestApkUrl, latestApkName,
          latestApkSize, latestApkSha, getPackageName(), "更新包");
      return;
    }
    setDownloadStatus("正在找最新版…");
    new Thread(() -> {
      try {
        String[] a = githubLatestApk("bei-reed/muse-phone-bridge");
        latestVersion = a[0]; latestApkUrl = a[1];
        latestApkName = a[2]; latestApkSize = Long.parseLong(a[3]);
        latestApkSha = a[4];
        if (compareVersion(latestVersion, Caps.VERSION) <= 0) {
          setDownloadStatus("已是最新版 v" + Caps.VERSION + "。");
          return;
        }
        handler.post(() -> downloadAndInstall(latestApkUrl,
            latestApkName, latestApkSize, latestApkSha,
            getPackageName(), "更新包 v" + latestVersion));
      } catch (Exception e) {
        setDownloadStatus("没找到可直接下载的更新包，"
            + "点「夸克网盘下载更新（备用）」手动下载。");
      }
    }).start();
  }
  void downloadShizuku() {
    if (downloadBusy) { toast("正在下载，等它完成"); return; }
    if (!ensureInstallPerm()) return;
    setDownloadStatus("正在找 Shizuku 安装包…");
    toast("正在下载 Shizuku，稍等一下");
    new Thread(() -> {
      try {
        String[] a = githubLatestApk("RikkaApps/Shizuku");
        handler.post(() -> downloadAndInstall(a[1], a[2],
            Long.parseLong(a[3]), a[4],
            Shell.SHIZUKU_PKG, "Shizuku"));
      } catch (Exception e) {
        setDownloadStatus("直接下载没成功，已打开夸克网盘备用下载。");
        handler.post(this::openShizukuInstall);
      }
    }).start();
  }
  String certFingerprint(String pathOrPkg, boolean archive) {
    try {
      int flags = android.content.pm.PackageManager
          .GET_SIGNING_CERTIFICATES;
      android.content.pm.PackageInfo pi = archive
          ? getPackageManager().getPackageArchiveInfo(pathOrPkg, flags)
          : getPackageManager().getPackageInfo(pathOrPkg, flags);
      if (pi == null || pi.signingInfo == null) return "";
      android.content.pm.Signature[] sigs =
          pi.signingInfo.getApkContentsSigners();
      if (sigs == null || sigs.length == 0) return "";
      byte[] d = java.security.MessageDigest.getInstance("SHA-256")
          .digest(sigs[0].toByteArray());
      StringBuilder hex = new StringBuilder();
      for (byte bb : d) hex.append(String.format(Locale.US, "%02x", bb));
      return hex.toString();
    } catch (Exception e) { return ""; }
  }
  void downloadAndInstall(String url, String name, long size,
      String sha256, String expectPkg, String label) {
    if (downloadBusy) { toast("正在下载，等它完成"); return; }
    if (!ensureInstallPerm()) return;
    downloadBusy = true;
    setDownloadStatus("正在下载" + label + "… 0%");
    new Thread(() -> {
      String err = null;
      java.io.File out = null;
      try {
        java.io.File dir = new java.io.File(getCacheDir(), "downloads");
        if (!dir.exists()) dir.mkdirs();
        String safe = name.replaceAll("[^A-Za-z0-9._-]", "_");
        if (!safe.endsWith(".apk")) safe += ".apk";
        out = new java.io.File(dir, safe);
        java.net.HttpURLConnection c = (java.net.HttpURLConnection)
            new java.net.URL(url).openConnection();
        c.setConnectTimeout(15000);
        c.setReadTimeout(60000);
        c.setRequestProperty("User-Agent", "MuseBridge");
        int code = c.getResponseCode();
        if (code >= 400) throw new Exception("HTTP " + code);
        long total = size > 0 ? size : c.getContentLengthLong();
        long done = 0;
        int lastPct = -1;
        try (java.io.InputStream in = c.getInputStream();
             java.io.FileOutputStream fos =
                 new java.io.FileOutputStream(out)) {
          byte[] buf = new byte[65536];
          int n;
          while ((n = in.read(buf)) > 0) {
            fos.write(buf, 0, n);
            done += n;
            if (total > 0) {
              int pct = (int) (done * 100 / total);
              if (pct != lastPct) {
                lastPct = pct;
                setDownloadStatus("正在下载" + label + "… " + pct + "%");
              }
            }
          }
        }
        if (size > 0 && out.length() != size)
          throw new Exception("size mismatch");
        // Always hash the download; a missing published sha256 is
        // never skipped — fall back to signing-cert fingerprint
        // equality with the installed package, else refuse.
        java.security.MessageDigest md =
            java.security.MessageDigest.getInstance("SHA-256");
        try (java.io.InputStream in =
            new java.io.FileInputStream(out)) {
          byte[] buf = new byte[65536];
          int n;
          while ((n = in.read(buf)) > 0) md.update(buf, 0, n);
        }
        StringBuilder hex = new StringBuilder();
        for (byte bb : md.digest())
          hex.append(String.format(Locale.US, "%02x", bb));
        if (sha256 != null && !sha256.isEmpty()) {
          if (!hex.toString().equalsIgnoreCase(sha256))
            throw new Exception("sha mismatch");
        } else {
          String archiveCert = certFingerprint(out.getAbsolutePath(), true);
          String installedCert = certFingerprint(expectPkg, false);
          if (archiveCert.isEmpty() || installedCert.isEmpty()
              || !archiveCert.equals(installedCert))
            throw new Exception("no sha and cert mismatch");
        }
        android.content.pm.PackageInfo pi = getPackageManager()
            .getPackageArchiveInfo(out.getAbsolutePath(), 0);
        if (pi == null || !expectPkg.equals(pi.packageName))
          throw new Exception("wrong package");
        // Version truth: an update must really be newer by
        // versionCode, not just by tag name.
        try {
          android.content.pm.PackageInfo cur = getPackageManager()
              .getPackageInfo(expectPkg, 0);
          long newCode = Build.VERSION.SDK_INT >= 28
              ? pi.getLongVersionCode() : pi.versionCode;
          long curCode = Build.VERSION.SDK_INT >= 28
              ? cur.getLongVersionCode() : cur.versionCode;
          if (expectPkg.equals(getPackageName()) && newCode <= curCode)
            throw new Exception("versionCode not newer");
          if (!expectPkg.equals(getPackageName()) && newCode < curCode)
            throw new Exception("versionCode older");
        } catch (android.content.pm.PackageManager
            .NameNotFoundException ignored) {}
      } catch (Exception e) {
        err = e.getMessage();
      }
      downloadBusy = false;
      final String error = err;
      final java.io.File apk = out;
      handler.post(() -> {
        if (error != null || apk == null) {
          setDownloadStatus(label + "下载没成功，检查网络再试，"
              + "或用夸克网盘备用下载。");
          toastLong(label + "下载没成功，检查网络再试");
          return;
        }
        setDownloadStatus(label + "已下载好，正在打开安装…");
        try {
          Uri uri = Uri.parse("content://"
              + getPackageName() + ".files/" + apk.getName());
          Intent i = new Intent(Intent.ACTION_VIEW);
          i.setDataAndType(uri,
              "application/vnd.android.package-archive");
          i.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION
              | Intent.FLAG_ACTIVITY_NEW_TASK);
          startActivity(i);
          toast("在安装页面点安装，装好回来");
        } catch (Exception e) {
          toastLong("打不开安装页面，请再点一次下载");
        }
      });
    }).start();
  }
  void buildHome() {
    // 配对 tab = merged home: status + mode picker + paired summary
    // + one-key upgrade. No pair flow here (that is pairflow, after
    // 开始配对 on a mode page); no relay/reroute cards (面板).
    int paired = Store.clients(this).length();
    String pm = Store.pairedMode(this);
    header("配对", "零配置一键使用 · 选模式，生成提示词发给 Muse。", false);
    if (Store.masterPaused(this)) {
      LinearLayout pc2 = card();
      pc2.addView(tv("已暂停", 18, C_ON, true));
      pc2.addView(bodyText("中继和后台已全部暂停，Muse 现在连不上这台手机。配对还在，点下面恢复就能继续用，不用重新配对。"));
      pc2.addView(primaryBtn("恢复连接", v -> {
        Intent s = new Intent(this, BridgeService.class)
            .setAction(BridgeService.ACTION_RESUME);
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(s);
        else startService(s);
        toast("正在恢复连接");
        build();
      }));
    }
    section("状态总览");
    LinearLayout ov = card();
    ov.addView(kvRow("配对", paired == 0 ? "还没配对"
        : "已配对 " + paired + " 个 · " + Store.modeName(pm)));
    ov.addView(divider());
    relayStatusTv = (TextView) kvRowValue(ov, "中继", relayStatusText());
    ov.addView(divider());
    ov.addView(kvRow("改道直连", RerouteVpnService.isRunning()
        ? "运行中，只影响 Muse" : "已关闭（面板里可开）"));
    ov.addView(divider());
    ov.addView(kvRow("后台保活", KeepAlive.batteryWhitelisted(this)
        ? "电池白名单已开" : "电池白名单未开（面板里去开）"));
    ov.addView(divider());
    ov.addView(kvRow("当前模式", Store.modeName(Store.selectedMode(this))
        + " · 版本 v" + Caps.VERSION));
    section(paired == 0 ? "选择模式" : "新增配对 · 选择模式");
    LinearLayout mc = card();
    String[][] modes = {
        {"noroot", "免 root 版 · 最省事",
         "读界面、点击、滑动、输入、截图、通知感知、改道直连",
         "需要：开无障碍和通知监听，不用电脑"},
        {"adb", "ADB 版 · 能力更全",
         "免 root 全部 + 应用管理、设置、文件、后台虚拟屏",
         "需要：Shizuku 已激活并授权本应用"},
        {"root", "root 版 · 能力最全",
         "以上全部 + 完整桥模块、超级岛审批、脱离本 App 运行",
         "需要：手机已 root 并授权本应用"}};
    for (int i = 0; i < modes.length; i++) {
      final String dest = modes[i][0];
      LinearLayout r = new LinearLayout(this);
      r.setOrientation(LinearLayout.HORIZONTAL);
      r.setGravity(Gravity.CENTER_VERTICAL);
      r.setPadding(0, dp(12), 0, dp(12));
      LinearLayout texts = new LinearLayout(this);
      texts.setOrientation(LinearLayout.VERTICAL);
      texts.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
      texts.addView(tv(modes[i][1], 17, C_ON, true));
      texts.addView(tv(modes[i][2], 13, C_SUMMARY, false));
      texts.addView(tv(modes[i][3], 12, C_PRIMARY, false));
      r.addView(texts);
      r.addView(tv("›", 22, C_SUMMARY, false));
      r.setOnClickListener(v -> go(dest));
      mc.addView(r);
      if (i < modes.length - 1) mc.addView(divider());
    }
    section("中继链接");
    LinearLayout rgc = card();
    rgc.addView(bodyText(paired > 0
        ? "Muse 连不上时点这里换新链接并复制新版提示词，"
            + "不用重新配对，模式不变（" + Store.modeName(pm) + "）。"
        : "按当前模式（" + Store.modeName(Store.selectedMode(this))
            + "）生成新链接并复制完整配对提示词，整段发给 Muse。"));
    if (!relayNoteDisplay().isEmpty()
        && !"打开本页会自动检测连接…".equals(relayNoteDisplay()))
      noteText(rgc, relayNoteDisplay(), C_PRIMARY, true);
    Button homeRegenBtn = primaryBtn(regenBusy
        ? "正在重新生成…" : "重新生成中继链接并复制",
        v -> regenAndCopy(""));
    if (regenBusy) {
      homeRegenBtn.setEnabled(false); homeRegenBtn.setAlpha(0.5f);
    }
    rgc.addView(homeRegenBtn);
    if (!regenPromptText.isEmpty())
      rgc.addView(secondaryBtn("复制并打开 Muse", v -> copyAndOpenMuse(regenPromptText)));
    if (paired > 0) {
      section("已配对 " + paired + " 个 Muse");
      LinearLayout pc = card();
      pc.addView(bodyText(pairedStatusText()));
      pc.addView(divider());
      JSONArray clients = Store.clients(this);
      for (int i = 0; i < clients.length(); i++) {
        JSONObject cl = clients.optJSONObject(i);
        if (cl == null) continue;
        final String cid = cl.optString("clientId");
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, dp(12), 0, dp(12));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        texts.addView(tv(cl.optString("name", "Muse"), 17, C_ON, true));
        texts.addView(tv(Store.modeName(Store.clientMode(cl))
            + " · " + clientOnlineText(cl), 13, C_SUMMARY, false));
        r.addView(texts);
        r.addView(tv("›", 22, C_SUMMARY, false));
        r.setOnClickListener(v -> { deviceId = cid; go("device"); });
        pc.addView(r);
        if (i < clients.length() - 1) pc.addView(divider());
      }
    }
    section("发现与模板");
    LinearLayout hub = card();
    String[][] hubItems = {
        {"discover", "技能与连接器推荐", "现成玩法，点开复制就能让 Muse 开通"},
        {"filetransfer", "文件快传", "选手机里的文件，发给 Muse 处理"},
        {"wechatbot", "微信 bot", "在微信里发消息指挥 Muse"},
        {"gemini", "Gemini 一键接入", "让 Muse 用上 Gemini 生成文字图片视频"}};
    for (int i = 0; i < hubItems.length; i++) {
      final String dest = hubItems[i][0];
      LinearLayout r = new LinearLayout(this);
      r.setOrientation(LinearLayout.HORIZONTAL);
      r.setGravity(Gravity.CENTER_VERTICAL);
      r.setPadding(0, dp(12), 0, dp(12));
      LinearLayout texts = new LinearLayout(this);
      texts.setOrientation(LinearLayout.VERTICAL);
      texts.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
      texts.addView(tv(hubItems[i][1], 17, C_ON, true));
      texts.addView(tv(hubItems[i][2], 13, C_SUMMARY, false));
      r.addView(texts);
      r.addView(tv("›", 22, C_SUMMARY, false));
      r.setOnClickListener(v -> go(dest));
      hub.addView(r);
      if (i < hubItems.length - 1) hub.addView(divider());
    }
    section("更新与源码");
    LinearLayout uc = card();
    uc.addView(tv("当前版本 v" + Caps.VERSION, 16, C_ON, true));
    updateStatusTv = bodyText(updateStatusText.isEmpty()
        ? "打开会自动检查更新，有新版会提示；也可点检查更新。"
        : updateStatusText);
    uc.addView(updateStatusTv);
    downloadStatusTv = bodyText(downloadStatusText);
    if (!downloadStatusText.isEmpty()) uc.addView(downloadStatusTv);
    uc.addView(primaryBtn("检查更新", v -> checkUpdate()));
    uc.addView(primaryBtn("下载并安装更新", v -> downloadUpdate()));
    uc.addView(secondaryBtn("夸克网盘下载更新（备用）",
        v -> openUrl(QUARK_UPDATE_URL)));
    uc.addView(bodyText("本项目已开源（GPL-3.0），源码在 GitHub："
        + "bei-reed/muse-phone-bridge，可自由查看、修改和分发，"
        + "衍生作品须以相同许可开源。"));
    uc.addView(secondaryBtn("GitHub 仓库（已开源，欢迎点 Star）", v -> {
      if (PUBLIC_REPO_URL.isEmpty()) toast("暂时打不开，请稍后再试");
      else openUrl(PUBLIC_REPO_URL);
    }));
    section("捐赠支持");
    LinearLayout dc = card();
    dc.addView(bodyText("零配置开箱一键使用。如果帮到你，欢迎捐赠支持继续维护。"));
    dc.addView(secondaryBtn("捐赠支持", v -> go("donate")));
  }


  // ---------- 发现与模板: cards, short lines, fold details ----------
  void recCard(String title, String oneLine, String detail,
      String prompt) {
    LinearLayout c = card();
    c.addView(tv(title, 17, C_ON, true));
    c.addView(bodyText(oneLine));
    c.addView(primaryBtn("复制开通提示词并打开 Muse",
        v -> copyAndOpenMuse(prompt)));
    addGuide(c, "详情", detail);
  }
  static final String GEMINI_PROMPT =
      "kind: gemini_api_cli_oneclick_setup\n"
      + "owner_request: connect_gemini_api_cli_to_my_muse\n"
      + "source_repo: https://github.com/google-gemini/gemini-api-cli\n"
      + "steps:\n"
      + "  step1_install_binary:\n"
      + "    run: curl -fsSL https://raw.githubusercontent.com/google-gemini/gemini-api-cli/main/scripts/install.sh | bash\n"
      + "    verify: gemini-api --help\n"
      + "  step2_auth:\n"
      + "    key_source: owner_gets_key_at https://aistudio.google.com/apikey\n"
      + "    secret_handling: secure_vault_only_never_paste_key_in_chat\n"
      + "    options: [gemini-api auth login, GEMINI_API_KEY_env_from_vault]\n"
      + "  step3_install_official_skill:\n"
      + "    source: https://github.com/google-gemini/gemini-skills (Apache-2.0)\n"
      + "    run: npx skills add google-gemini/gemini-skills --skill gemini-api-cli\n"
      + "    fallback: copy skills/gemini-api-cli folder from that repo into your skills dir\n"
      + "    do_not_rewrite_skill_content: true\n"
      + "  step4_verify_live:\n"
      + "    run: gemini-api generate \"用一句话介绍你自己\"\n"
      + "    report: version_and_generate_result_or_exact_blocker\n"
      + "exit_anytime: true\n";

  void buildGemini() {
    header("Gemini 一键接入", "三步让 Muse 用上 Gemini。", true);
    section("它能做什么");
    LinearLayout c = card();
    c.addView(bodyText("装好后 Muse 能调用 Gemini 生成文字、图片、视频和语音，"
        + "也能分析文件。工具装在 Muse 那边，手机不用装东西。"));
    section("三步开通");
    LinearLayout s = card();
    s.addView(tv("第 1 步 · 拿一把密钥", 17, C_ON, true));
    s.addView(bodyText("点下面去 Google AI Studio 免费创建 API 密钥。"
        + "密钥不要发到聊天里，下一步 Muse 会用安全方式向你要。"));
    s.addView(secondaryBtn("去 AI Studio 拿密钥",
        v -> openUrl("https://aistudio.google.com/apikey")));
    s.addView(tv("第 2 步 · 复制提示词发给 Muse", 17, C_ON, true));
    s.addView(bodyText("点下面复制并打开 Muse，粘贴发送。"
        + "Muse 会自己下载安装工具、装好官方配套技能，"
        + "需要密钥时会走安全保管方式向你要，不用粘贴到聊天。"));
    s.addView(primaryBtn("复制一键接入提示词并打开 Muse",
        v -> copyAndOpenMuse(GEMINI_PROMPT)));
    s.addView(tv("第 3 步 · 等它验活回报", 17, C_ON, true));
    s.addView(bodyText("Muse 装好后会真发一次生成测试，"
        + "成功会告诉你；卡住也会说清卡在哪一步。"));
    section("说明");
    LinearLayout n = card();
    n.addView(bullet("密钥只走安全保管，不进聊天记录"));
    n.addView(bullet("部分模型需要付费密钥，免费档能用的 Muse 会先说明"));
    n.addView(secondaryBtn("查看官方项目",
        v -> openUrl("https://github.com/google-gemini/gemini-api-cli")));
  }
  void buildDiscover() {
    header("技能与连接器推荐", "桥生态五件套，复制提示词发给 Muse 就能开通。", true);
    section("推荐");
    recCard("破冰访谈：先让 Muse 懂你",
        "新 Muse 第一次用，先反问你 5 个问题再派活。",
        "适合：刚配对好，不知道让 Muse 做什么。\n它会先分清确定事实和猜测，问完停住等你回答。",
        "先别派活，做一次破冰访谈：盘点你已知关于我的信息，分清确定事实和猜测，再反问我 5 个问题。停在这里，先别出任务列表，等我回答。");
    recCard("触发词规则：教它一套规矩",
        "一句话触发词，Muse 以后照着做。",
        "适合：高频重复的事。\n规则写清步骤、输出格式和禁区，5 到 10 个够用。",
        "记住这条工作规则，以后只要我发「简报」就严格照着执行：汇总今天重要通知和待办，按重要程度排序，每条一句话，最后给一个建议。不要编造没有的事项。");
    recCard("定时循环：固定时间自动做",
        "每天或每周固定时间，Muse 自动跑一遍。",
        "适合：日报、周报、固定提醒。\n写清时间、内容、格式和停止条件。",
        "帮我设定时任务：每天早上 8 点汇总昨晚重要通知和今天待办，每条一句话附来源，推给我。我说停就停。");
    recCard("额度守卫：省着用不翻车",
        "连发合并、贵活先警告、失败不盲重试。",
        "适合：免费额度或怕超支。\n长任务先预览再执行。",
        "以后按额度守卫做事：我连发的消息合并理解再回复；贵活和长任务先警告我并给预览，我点头再跑；失败不要盲目重试，先告诉我卡在哪。");
    recCard("守望模板：有事才提醒",
        "盯着一件事，有变化才出声。",
        "适合：等包裹、等回复、盯价格。\n五要素：时间、来源、通知条件、格式、停止条件。",
        "帮我守望一件事：先问我盯什么、看哪个来源、什么变化才通知我、用什么格式、什么时候停止。没变化保持安静，有变化再提醒。");
    recCard("Gemini 一键接入",
        "让 Muse 用上 Gemini 生成文字、图片、视频。",
        "点开看三步：拿密钥、复制提示词、Muse 自动装好。",
        GEMINI_PROMPT);
    section("说明");
    LinearLayout n = card();
    n.addView(bullet("推荐只是入口，开通前 Muse 会先说明"));
    n.addView(bullet("涉及登录和付费的，先看清再点允许"));
  }
  String fmtSize(long n) {
    if (n >= 1024 * 1024)
      return String.format(Locale.US, "%.1f MB", n / 1048576.0);
    if (n >= 1024) return (n / 1024) + " KB";
    return n + " B";
  }
  void buildFileTransfer() {
    header("文件快传", "选手机里的文件，发给 Muse 处理。", true);
    if (pickedFileName.isEmpty()) {
      android.content.SharedPreferences sp =
          getSharedPreferences("filetransfer", MODE_PRIVATE);
      pickedFileName = sp.getString("name", "");
      pickedFilePath = sp.getString("path", "");
      pickedFileSha = sp.getString("sha256", "");
      pickedFileSize = sp.getLong("size", 0);
    }
    section("选文件");
    LinearLayout c = card();
    c.addView(bodyText("文件会先放到本应用的下载文件夹里，"
        + "再复制一句话发给 Muse，它就能来取。"));
    c.addView(primaryBtn("选择文件", v -> {
      try {
        Intent i = new Intent(Intent.ACTION_OPEN_DOCUMENT);
        i.setType("*/*");
        i.addCategory(Intent.CATEGORY_OPENABLE);
        startActivityForResult(i, REQ_FILE);
      } catch (Exception e) { toastLong("打不开文件选择，换个文件管理器再试"); }
    }));
    if (!pickedFileName.isEmpty()) {
      section("已准备好");
      LinearLayout f = card();
      f.addView(tv(pickedFileName, 16, C_ON, true));
      f.addView(bodyText(fmtSize(pickedFileSize)
          + " · 已放到手机里，点下面发给 Muse。"));
      boolean canPull = "adb".equals(Store.pairedMode(this))
          || "root".equals(Store.pairedMode(this));
      if (!canPull)
        noteText(f, "提醒：免 root 版 Muse 取不到手机文件，"
            + "升到 ADB 或 root 版后就能直接取；"
            + "也可以用下面分享发到其他应用。", C_ERROR, false);
      f.addView(primaryBtn("复制发送提示词并打开 Muse", v ->
          copyAndOpenMuse("我用文件快传放了一个文件在手机里："
              + pickedFileName + "（" + fmtSize(pickedFileSize)
              + "），路径是 " + pickedFilePath
              + "。请用 node muse_client.mjs file-pull '"
              + pickedFilePath + "' ./" + pickedFileName
              + " 把它取走（客户端会整文件校验，sha256 应为 "
              + pickedFileSha + "），取到并核对一致后告诉我一声；"
              + "如果取不到，告诉我卡在哪一步。")));
      f.addView(secondaryBtn("分享这个文件", v -> {
        try {
          Uri uri = Uri.parse("content://"
              + getPackageName() + ".files/shared/" + pickedFileName);
          Intent send = new Intent(Intent.ACTION_SEND);
          send.setType("*/*");
          send.putExtra(Intent.EXTRA_STREAM, uri);
          send.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION);
          startActivity(Intent.createChooser(send, "分享文件"));
        } catch (Exception e) { toastLong("分享没打开，再点一次"); }
      }));
    }
    section("说明");
    LinearLayout n = card();
    n.addView(bullet("大文件取走要一点时间，等 Muse 回话"));
    n.addView(bullet("文件只放在这台手机里，不会自动上传"));
  }
  void buildWechatBot() {
    header("微信 bot", "开源项目，搭配本桥使用。", true);
    LinearLayout c = card();
    c.addView(tv("它能做什么", 17, C_ON, true));
    c.addView(bodyText("把微信变成 Muse 的遥控器：在微信里发一句话，Muse 收到后通过本桥操作手机，再把结果回发到微信。不用打开其他应用，聊天里就能下指令、收汇报。"));
    LinearLayout s = card();
    s.addView(tv("搭配使用三步", 17, C_ON, true));
    s.addView(bodyText("1. 先在本应用完成配对，让 Muse 能操作这台手机。"));
    s.addView(bodyText("2. 打开开源仓库，按说明把微信 bot 部署到你的 Muse。"));
    s.addView(bodyText("3. 在微信里给 bot 发消息，开始远程指挥。"));
    LinearLayout l = card();
    l.addView(tv("开源仓库", 17, C_ON, true));
    l.addView(bodyText("源码与部署说明都在仓库里，免费开源。"));
    l.addView(primaryBtn("打开微信 bot 仓库", v -> openUrl(WECHAT_BOT_URL)));
    l.addView(secondaryBtn("复制仓库链接", v -> {
      android.content.ClipboardManager cm = (android.content.ClipboardManager)
          getSystemService(CLIPBOARD_SERVICE);
      if (cm != null) {
        cm.setPrimaryClip(android.content.ClipData.newPlainText("wechat-bot", WECHAT_BOT_URL));
        toast("链接已复制");
      }
    }));
  }

  // Donation page: bundled images only, shown directly.
  // Long-press saves to gallery (MediaStore, Pictures/MuseBridge).
  void buildDonate() {
    header("捐赠支持", "感谢支持，捐赠完全自愿。点击图片跳转支付宝/微信，长按保存到相册。", true);
    LinearLayout c = card();
    LinearLayout box = new LinearLayout(this);
    box.setOrientation(LinearLayout.VERTICAL);
    c.addView(box);
    String[][] bundledImgs = {{"donate.png", "支付宝赞赏码 · 点击打开支付宝 · 长按保存"},
        {"donate-wechat.png", "微信赞赏码 · 点击直接打开微信扫一扫 · 长按保存"}};
    int loaded = 0;
    for (String[] bi : bundledImgs) {
      try (java.io.InputStream in = getAssets().open(bi[0])) {
        android.graphics.Bitmap b =
            android.graphics.BitmapFactory.decodeStream(in);
        if (b != null) { addDonateImage(box, b, bi[1], bi[0]); loaded++; }
      } catch (Exception ignored) {}
    }
    c.addView(bodyText(loaded > 0
        ? "点击图片跳转付款，长按保存到相册。感谢支持。"
        : "捐赠图加载失败，请稍后再试。"));
  }

  void addDonateImage(LinearLayout box, android.graphics.Bitmap bmp,
      String caption, String fileName) {
    android.widget.ImageView iv = new android.widget.ImageView(this);
    iv.setAdjustViewBounds(true);
    iv.setScaleType(android.widget.ImageView.ScaleType.FIT_CENTER);
    iv.setMinimumHeight(dp(220));
    iv.setBackgroundColor(C_CONTAINER_HIGH);
    iv.setImageBitmap(bmp);
    iv.setOnClickListener(v -> openDonateTarget(bmp, fileName));
    iv.setOnLongClickListener(v -> { saveDonateImage(bmp, fileName); return true; });
    box.addView(iv);
    TextView cap = tv(caption, 13, C_SUMMARY, false);
    cap.setGravity(Gravity.CENTER);
    cap.setPadding(0, dp(4), 0, dp(12));
    box.addView(cap);
  }

  // Tap: Alipay QR decodes to qr.alipay.com link -> alipays scheme
  // straight to payment; WeChat appreciation code is a mini-program
  // code (no URL) -> open WeChat scan. Any failure falls back to
  // long-press save guidance.
  void openDonateTarget(android.graphics.Bitmap bmp, String fileName) {
    try {
      if ("donate.png".equals(fileName)) {
        String qrcode = "https://qr.alipay.com/2m610006ztkhg5kveko4e7a";
        String scheme = "alipays://platformapi/startapp?saId=10000007&qrcode="
            + java.net.URLEncoder.encode(qrcode, "UTF-8");
        try {
          startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(scheme)));
          toast("正在打开支付宝付款…");
          return;
        } catch (Exception e) {
          startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(qrcode)));
          toast("正在打开支付宝收款链接…");
          return;
        }
      } else {
        // WeChat scan: weixin://dl/scan is dead (opens webview /
        // page-unavailable) and BaseScanUI is not exported, so a
        // plain intent fails. Direct route: this app's own
        // root/ADB shell runs `am start` (shell can start it).
        // No shell (noroot): save code + open WeChat album scan.
        saveDonateImage(bmp, fileName);
        toast("正在打开微信扫一扫…");
        new Thread(() -> {
          boolean opened = false;
          String cmd = "am start -n com.tencent.mm/"
              + "com.tencent.mm.plugin.scanner.ui.BaseScanUI";
          try {
            if (Shell.adbReady(this)) {
              org.json.JSONObject r = Shell.run(this, "adb", cmd, 10000);
              opened = r.optInt("exit", -1) == 0;
            }
          } catch (Exception ignored) {}
          if (!opened) {
            try {
              if (Shell.deviceRooted(this) && Shell.requestRoot()) {
                org.json.JSONObject r = Shell.run(this, "root", cmd, 10000);
                opened = r.optInt("exit", -1) == 0;
              }
            } catch (Exception ignored) {}
          }
          if (!opened) {
            try {
              Intent scan = new Intent();
              scan.setComponent(new ComponentName("com.tencent.mm",
                  "com.tencent.mm.plugin.scanner.ui.BaseScanUI"));
              startActivity(scan);
              opened = true;
            } catch (Exception ignored) {}
          }
          final boolean ok = opened;
          handler.post(() -> {
            if (ok) {
              toast("已打开微信扫一扫，赞赏码已保存到相册可相册选图");
            } else {
              try {
                Intent launch = getPackageManager()
                    .getLaunchIntentForPackage("com.tencent.mm");
                if (launch != null) startActivity(launch);
                toast("赞赏码已保存到相册，已打开微信：扫一扫里相册选图识别");
              } catch (Exception e) {
                toast("跳转失败，请长按保存图片后扫码捐赠");
              }
            }
          });
        }).start();
        return;
      }
    } catch (Exception e) {
      toast("跳转失败，请长按保存图片后扫码捐赠");
    }
  }

  void saveDonateImage(android.graphics.Bitmap bmp, String fileName) {
    new Thread(() -> {
      String msg;
      try {
        String name = "muse-phone-bridge-" + fileName;
        android.content.ContentValues cv = new android.content.ContentValues();
        cv.put(android.provider.MediaStore.Images.Media.DISPLAY_NAME, name);
        cv.put(android.provider.MediaStore.Images.Media.MIME_TYPE, "image/png");
        if (android.os.Build.VERSION.SDK_INT >= 29) {
          cv.put(android.provider.MediaStore.Images.Media.RELATIVE_PATH,
              "Pictures/MuseBridge");
          cv.put(android.provider.MediaStore.Images.Media.IS_PENDING, 1);
        }
        android.net.Uri uri = getContentResolver().insert(
            android.provider.MediaStore.Images.Media.EXTERNAL_CONTENT_URI, cv);
        if (uri == null) throw new Exception("相册写入被拒绝");
        try (java.io.OutputStream out = getContentResolver().openOutputStream(uri)) {
          if (out == null || !bmp.compress(
              android.graphics.Bitmap.CompressFormat.PNG, 100, out))
            throw new Exception("图片写入失败");
        }
        if (android.os.Build.VERSION.SDK_INT >= 29) {
          cv.clear();
          cv.put(android.provider.MediaStore.Images.Media.IS_PENDING, 0);
          getContentResolver().update(uri, cv, null, null);
        }
        msg = "已保存到相册";
      } catch (Exception e) {
        msg = "保存失败，请长按图片再试一次";
      }
      final String m = msg;
      handler.post(() -> toast(m));
    }).start();
  }

  void openUrl(String url) {
    try {
      startActivity(new Intent(Intent.ACTION_VIEW, Uri.parse(url)));
    } catch (Exception e) { toast("打不开链接，请稍后再试"); }
  }

  // Update check via Quark share (anonymous): token -> list share
  // recursively -> newest muse-bridge-vX.Y.Z.apk filename wins.
  // Download/install stays manual in Quark (no silent install).
  void autoCheckUpdate() {
    android.content.SharedPreferences sp =
        getSharedPreferences("update", MODE_PRIVATE);
    long last = sp.getLong("last_auto_check", 0);
    if (System.currentTimeMillis() - last < 6L * 3600 * 1000) return;
    sp.edit().putLong("last_auto_check", System.currentTimeMillis()).apply();
    checkUpdate(true);
  }
  void checkUpdate() { checkUpdate(false); }
  void checkUpdate(boolean auto) {
    if (updateBusy) return;
    updateBusy = true;
    if (!auto) setUpdateStatus("正在检查更新…");
    new Thread(() -> {
      String result;
      try {
        String[] a = githubLatestApk("bei-reed/muse-phone-bridge");
        latestVersion = a[0]; latestApkUrl = a[1];
        latestApkName = a[2]; latestApkSize = Long.parseLong(a[3]);
        latestApkSha = a[4];
        result = compareVersion(latestVersion, Caps.VERSION) > 0
            ? "有新版 v" + latestVersion + "（当前 v" + Caps.VERSION
                + "），点「下载并安装更新」直接装。"
            : "已是最新版 v" + Caps.VERSION + "。";
      } catch (Exception e1) {
        try {
          String latest = quarkLatestApkVersion();
          if (latest == null)
            result = "暂无更新包，当前 v" + Caps.VERSION + "。";
          else if (compareVersion(latest, Caps.VERSION) > 0)
            result = "有新版 v" + latest + "（当前 v" + Caps.VERSION
                + "），点「下载并安装更新」，"
                + "不行再用夸克网盘备用下载。";
          else
            result = "已是最新版 v" + Caps.VERSION + "。";
        } catch (Exception e) {
          result = "检查失败，可点「夸克网盘下载更新（备用）」手动看。";
        }
      }
      final String r = result;
      handler.post(() -> {
        updateBusy = false; setUpdateStatus(r);
        if (auto && r.startsWith("有新版")) toastLong(r);
      });
    }).start();
  }

  void setUpdateStatus(String t) {
    updateStatusText = t;
    if (updateStatusTv != null) updateStatusTv.setText(t);
  }

  static int compareVersion(String a, String b) {
    String[] x = a.split("\\."), y = b.split("\\.");
    for (int i = 0; i < Math.max(x.length, y.length); i++) {
      int xi = i < x.length ? Integer.parseInt(x[i]) : 0;
      int yi = i < y.length ? Integer.parseInt(y[i]) : 0;
      if (xi != yi) return xi - yi;
    }
    return 0;
  }

  String quarkLatestApkVersion() throws Exception {
    JSONObject tok = httpJson("POST",
        "https://drive-h.quark.cn/1/clouddrive/share/sharepage/token?pr=ucpro&fr=pc",
        new JSONObject().put("pwd_id", QUARK_PWD_ID).put("passcode", ""));
    String stoken = tok.getJSONObject("data").getString("stoken");
    java.util.List<String> names = new java.util.ArrayList<>();
    quarkList(stoken, "0", 0, names);
    String latest = null;
    java.util.regex.Pattern pat =
        java.util.regex.Pattern.compile("v?(\\d+\\.\\d+\\.\\d+)\\.apk$",
            java.util.regex.Pattern.CASE_INSENSITIVE);
    for (String n : names) {
      java.util.regex.Matcher m = pat.matcher(n);
      if (m.find() && (latest == null
          || compareVersion(m.group(1), latest) > 0)) latest = m.group(1);
    }
    return latest;
  }

  void quarkList(String stoken, String pdir, int depth,
      java.util.List<String> names) throws Exception {
    if (depth > 3) return;
    String url = "https://drive-h.quark.cn/1/clouddrive/share/sharepage/detail"
        + "?pr=ucpro&fr=pc&pwd_id=" + QUARK_PWD_ID
        + "&stoken=" + java.net.URLEncoder.encode(stoken, "UTF-8")
        + "&pdir_fid=" + pdir + "&force=0&_page=1&_size=100"
        + "&_fetch_banner=0&_fetch_share=0&_fetch_total=1";
    JSONObject d = httpJson("GET", url, null);
    JSONArray list = d.getJSONObject("data").optJSONArray("list");
    if (list == null) return;
    for (int i = 0; i < list.length(); i++) {
      JSONObject f = list.optJSONObject(i);
      if (f == null) continue;
      if (f.optBoolean("dir")) quarkList(stoken, f.optString("fid"), depth + 1, names);
      else names.add(f.optString("file_name"));
    }
  }

  JSONObject httpJson(String method, String url, JSONObject body) throws Exception {
    java.net.HttpURLConnection c =
        (java.net.HttpURLConnection) new java.net.URL(url).openConnection();
    c.setConnectTimeout(10000);
    c.setReadTimeout(15000);
    c.setRequestMethod(method);
    c.setRequestProperty("User-Agent", "MuseBridge");
    c.setRequestProperty("Accept", "application/vnd.github+json");
    if (body != null) {
      c.setDoOutput(true);
      c.setRequestProperty("Content-Type", "application/json");
      try (java.io.OutputStream os = c.getOutputStream()) {
        os.write(body.toString().getBytes("UTF-8"));
      }
    }
    int code = c.getResponseCode();
    java.io.InputStream in = code >= 400 ? c.getErrorStream() : c.getInputStream();
    StringBuilder sb = new StringBuilder();
    try (java.io.BufferedReader br = new java.io.BufferedReader(
        new java.io.InputStreamReader(in, "UTF-8"))) {
      String line;
      while ((line = br.readLine()) != null) sb.append(line);
    }
    if (code >= 400) throw new Exception("HTTP " + code);
    return new JSONObject(sb.toString());
  }



  String scopeNames(JSONArray scopes) {
    java.util.Map<String, String> names = new java.util.HashMap<>();
    names.put("status", "状态");
    names.put("ui_tree", "读取界面");
    names.put("screenshot", "截图");
    names.put("control", "控制");
    names.put("notify", "通知");
    names.put("shell_adb", "ADB 版能力");
    names.put("shell_root", "root 版能力");
    StringBuilder b = new StringBuilder();
    for (int i = 0; i < scopes.length(); i++) {
      String n = names.get(scopes.optString(i));
      if (n == null) continue;
      if (b.length() > 0) b.append("、");
      b.append(n);
    }
    return b.length() == 0 ? "暂无" : b.toString();
  }
  // ---------- Paired device detail (secondary page) ----------
  void buildDevice() {
    JSONArray clients = Store.clients(this);
    JSONObject found = null;
    for (int i = 0; i < clients.length(); i++) {
      JSONObject cl = clients.optJSONObject(i);
      if (cl != null && deviceId.equals(cl.optString("clientId"))) found = cl;
    }
    if (found == null) { buildHome(); return; }
    final JSONObject cl = found;
    final String cid = cl.optString("clientId");
    header(cl.optString("name", "Muse"), null, true);
    LinearLayout c = card();
    String cm = Store.clientMode(cl);
    c.addView(kvRow("当前模式", Store.modeName(cm)));
    c.addView(divider());
    c.addView(kvRow("状态", clientOnline(cl) ? "在线" : "离线"));
    c.addView(divider());
    c.addView(kvRow("最后在线", lastSeenText(cl)));
    if (cl.optLong("pairedAt", 0) > 0) {
      c.addView(divider());
      c.addView(kvRow("配对时间", fmtTime(cl.optLong("pairedAt", 0))));
    }
    EditText renameInput = input("给这个 Muse 改个名字",
        cl.optString("name", "Muse"));
    c.addView(renameInput);
    c.addView(secondaryBtn("保存名字", v -> {
      if (Store.renameClient(this, cid,
          renameInput.getText().toString())) {
        toast("已改名");
        build();
      } else toastLong("名字不能为空");
    }));
    JSONArray scopes = cl.optJSONArray("scopes");
    c.addView(divider());
    c.addView(kvRow("已开通", scopeNames(
        scopes == null ? new JSONArray() : scopes)));
    noteText(c, pairedStatusText(),
        AppRelay.frontUrls().isEmpty() ? C_ERROR : C_PRIMARY, true);
    if (Store.isUpgrade(cm, "root")) addUpgradeCard(cm);
    else {
      section("升档");
      LinearLayout uc = card();
      uc.addView(tv("这个 Muse 已是最高档 root 版，无需升档。",
          15, C_PRIMARY, true));
      uc.addView(bodyText("桥模块配置好、桥通了之后，可以删除本 App，"
          + "其他配置以后通过桥来改和修复。桥还没通之前先别删。"));
      if (!upgradeNote.isEmpty())
        uc.addView(tv(upgradeNote, 13, C_SUMMARY, false));
    }
    section("连接恢复");
    LinearLayout rc = card();
    rc.addView(bodyText("连不上时点重新生成：换新链接并复制新版提示词，"
        + "整段发给这个 Muse 就能恢复连接，不用重新配对，模式不变。"));
    Button devRegenBtn = primaryBtn(regenBusy
        ? "正在重新生成…" : "重新生成中继链接并复制",
        v -> regenAndCopy(cm));
    if (regenBusy) {
      devRegenBtn.setEnabled(false); devRegenBtn.setAlpha(0.5f);
    }
    rc.addView(devRegenBtn);
    if (!regenPromptText.isEmpty())
      rc.addView(secondaryBtn("复制并打开 Muse", v -> copyAndOpenMuse(regenPromptText)));
    rc.addView(secondaryBtn("复制新中继提示词并打开 Muse", v -> {
      java.util.List<String> fronts = AppRelay.frontUrls();
      if (fronts.isEmpty()) { toast("正在连接，稍等几秒再复制"); return; }
      copyAndOpenMuse(Store.relayResumePrompt(cm, fronts,
          Store.roomId(this), AppRelay.distMetaYaml("    ", 0, 1),
          Store.label(this)));
    }));
    section("解绑");
    LinearLayout dc = card();
    dc.addView(bodyText("只解绑这一个，其他已配对的 Muse 不受影响。"
        + "解绑后，这个 Muse 不能再连这台手机。"));
    dc.addView(dangerBtn("断开 / 解绑这个 Muse", v ->
      new AlertDialog.Builder(this)
          .setTitle(I18n.tr(this, "解绑这个 Muse？"))
          .setMessage(I18n.tr(this, "只解绑「" + cl.optString("name", "Muse")
              + "」，其他 Muse 不受影响。"))
          .setPositiveButton(I18n.tr(this, "解绑"), (d, w) -> {
            Store.revokeClient(this, cid);
            if (Store.clients(this).length() == 0)
              Store.setPairState(this, "idle", 0, "");
            Store.audit(this, "已停止并撤销一个会话");
            BridgeService.refreshNotification(this);
            toast("已解绑");
            go("home");
          })
          .setNegativeButton(I18n.tr(this, "取消"), null)
          .show()));
  }

  // ---------- Mode pages: one mode per page ----------
  void nextStep(String note) {
    section("配对");
    LinearLayout c = card();
    c.addView(bodyText(note));
    autoRelayTv = noteText(c, relayNoteDisplay(), C_PRIMARY, true);
    syncRelayNote();
    final String mode = Store.selectedMode(this);
    boolean started = mode.equals(Store.pairStartedMode(this));
    c.addView(primaryBtn(started ? "继续配对" : "开始配对", v -> {
      Store.setPairStartedMode(this, mode);
      go("pairflow");
    }));
  }
  /** Mode detail (v1.9.49): what it can do / needs / cannot do,
   *  short bullets on the mode's own page before the checks. */
  void modeDetail(String mode) {
    section("这个模式");
    LinearLayout c = card();
    if ("adb".equals(mode)) {
      c.addView(bullet("能做：免 root 全部功能，加上应用管理、系统设置、文件读写、诊断"));
      c.addView(bullet("能做：不开无障碍也能读界面，后台虚拟屏里跑应用不打扰你"));
      c.addView(bullet("能做：一键配好权限，改道直连免代理"));
      c.addView(bullet("需要：Shizuku 已激活（无线调试或电脑激活一次），并授权本应用"));
      c.addView(bullet("不能：装桥模块、改系统底层；重启后 Shizuku 可能要重新激活"));
    } else if ("root".equals(mode)) {
      c.addView(bullet("能做：以上全部，加上完整桥模块（多条连接自动切换、改道免代理）"));
      c.addView(bullet("能做：超级岛审批、后台虚拟屏、文件分片续传、通知感知"));
      c.addView(bullet("配置全部完成、桥通了之后，可以删除本 App，其他配置以后通过桥来改和修复"));
      c.addView(bullet("需要：手机已 root（Magisk / KernelSU / SukiSU），授权本应用"));
      c.addView(bullet("注意：配对成功后 Muse 会先说明再装模块，重启放最后一步"));
    } else {
      c.addView(bullet("能做：读界面、点击、滑动、输入文字、截图、通知感知"));
      c.addView(bullet("能做：改道直连，只圈 Muse，其他应用不受影响"));
      c.addView(bullet("需要：开无障碍和通知监听，不用电脑、不用 root"));
      c.addView(bullet("不能：执行系统命令、取手机文件、后台虚拟屏；锁屏时受限"));
      c.addView(bullet("以后想更强：已配对页一键升档，不用重新配对"));
    }
  }
  void buildModeNoroot() {
    header("免 root 版", "开启三项权限，再开始配对。", true);
    modeDetail("noroot");
    section("权限");
    LinearLayout c = card();
    c.addView(row("无障碍", "读界面 / 点击 / 输入 / 截图 · 点此去开启",
        Caps.accessibilityOn(this),
        v -> startActivity(new Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))));
    c.addView(divider());
    c.addView(row("通知监听", "感知通知内容 · 点此去开启",
        Caps.notificationOn(this),
        v -> startActivity(new Intent(
            "android.settings.ACTION_NOTIFICATION_LISTENER_SETTINGS"))));
    c.addView(divider());
    boolean batteryOk = false;
    try {
      android.os.PowerManager pmgr =
          (android.os.PowerManager) getSystemService(POWER_SERVICE);
      batteryOk = pmgr != null
          && pmgr.isIgnoringBatteryOptimizations(getPackageName());
    } catch (Exception ignored) {}
    c.addView(row("电池白名单", batteryOk ? "已加入白名单"
         : "减少被系统关掉 · 点此去开启", batteryOk, v -> {
      try {
        startActivity(new Intent(
            Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
            Uri.parse("package:" + getPackageName())));
      } catch (Exception e) {
        startActivity(new Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS));
      }
    }));
    section("说明");
    LinearLayout n = card();
    n.addView(bullet("开不了无障碍时：先在应用信息里允许「受限设置」"));
    n.addView(bullet("只能操作前台界面，锁屏受限"));
    nextStep(Caps.accessibilityOn(this)
        ? "无障碍已开启，可以开始配对。"
        : "未开无障碍也可配对，读界面/点击/截图不可用。");
  }
  void buildModeAdb() {
    header("ADB 版配对", "免 root，能力更全（需要 Shizuku）。", true);
    modeDetail("adb");
    section("检测");
    LinearLayout c = card();
    c.addView(row("开发者选项", Shell.devOptionsOn(this) ? "已开启"
        : "未开启：设置→关于手机→连点版本号 7 次", Shell.devOptionsOn(this),
        v -> openDevSettings()));
    c.addView(divider());
    c.addView(row("USB 调试（ADB）", Shell.adbEnabled(this) ? "已开启"
        : "未开启：点此去开发者选项打开", Shell.adbEnabled(this),
        v -> openDevSettings()));
    c.addView(divider());
    c.addView(row("无线调试（无线 ADB）",
        Shell.wirelessAdbOn(this)
            ? "已开启"
            : "未开启：点此去打开（需同一 Wi-Fi）",
        Shell.wirelessAdbOn(this), v -> openWirelessDebug()));
    c.addView(divider());
    String szMode = Shell.shizukuMode();
    c.addView(row("Shizuku",
        Shell.shizukuInstalled(this)
            ? (Shell.adbReady(this)
                ? ("adb".equals(szMode) ? "已激活并授权本应用（ADB 方式）"
                    : "shizuku_root".equals(szMode)
                        ? "已激活并授权本应用（root 方式）"
                        : "已激活并授权本应用")
                : Shell.shizukuApiPresent() ? "已激活，未授权本应用"
                : "已安装，未激活")
            : "未安装：点下面「下载安装 Shizuku」装好再激活",
        Shell.adbReady(this), v -> {
          try {
            startActivity(getPackageManager()
                .getLaunchIntentForPackage(Shell.SHIZUKU_PKG));
          } catch (Exception e) { openShizukuInstall(); }
        }));
    section("开启");
    LinearLayout a = card();
    // Exactly one primary action for the real Shizuku state.
    String szState = Shell.shizukuState(this);
    if ("not_installed".equals(szState)) {
      a.addView(tv("还没装 Shizuku：点下面直接下载安装，"
          + "装好再回来激活。", 13, C_SUMMARY, false));
      downloadStatusTv = bodyText(downloadStatusText);
      if (!downloadStatusText.isEmpty()) a.addView(downloadStatusTv);
      a.addView(primaryBtn("下载安装 Shizuku", v -> downloadShizuku()));
      a.addView(secondaryBtn("夸克网盘下载 Shizuku（备用）",
          v -> openShizukuInstall()));
    }
    else if ("not_running".equals(szState))
      a.addView(primaryBtn("打开 Shizuku 激活（无线调试配对）", v -> {
        try {
          startActivity(getPackageManager()
              .getLaunchIntentForPackage(Shell.SHIZUKU_PKG));
        } catch (Exception e) { openShizukuInstall(); }
      }));
    else if ("not_granted".equals(szState))
      a.addView(primaryBtn("请求 Shizuku 授权", v -> {
        if (!Shell.shizukuRequestPermission(43))
          toastLong("授权请求没发出去，打开 Shizuku 手动授权 Muse Phone Bridge");
      }));
    else
      a.addView(tv("Shizuku 已激活并授权，可以开始配对。",
          14, C_PRIMARY, true));
    a.addView(secondaryBtn("打开开发者选项", v -> openDevSettings()));
    a.addView(secondaryBtn("打开无线调试设置", v -> openWirelessDebug()));
    a.addView(secondaryBtn("复制电脑 ADB 激活 Shizuku 命令", v ->
        copyText("shizuku-start",
            "adb shell sh /sdcard/Android/data/moe.shizuku.privileged.api/start.sh",
            "已复制，电脑连上手机后在终端执行")));
    a.addView(secondaryBtn("重新检测", v -> { build(); toast("已重新检测"); }));
    addGuide(a, "开启流程",
        "1 逐项开通上面四行（没装 Shizuku 先点「下载安装 Shizuku」直接下载安装）\n"
        + "2 Shizuku 里选无线调试配对并激活\n"
        + "3 在 Shizuku 授权 Muse Phone Bridge\n"
        + "4 回本页重新检测\n"
        + "重启后需重新激活 Shizuku。");
    section("能力清单");
    LinearLayout cap = card();
    try {
      JSONObject bs = Shell.bootstrapJson(this);
      cap.addView(row("读界面与点击",
          bs.optBoolean("accessibility") ? "无障碍已开启"
              : "点下面一键配好，或去系统设置开启",
          bs.optBoolean("accessibility"), null));
      cap.addView(divider());
      cap.addView(row("读取通知",
          bs.optBoolean("notificationListener") ? "已开启"
              : "点下面一键配好",
          bs.optBoolean("notificationListener"), null));
      cap.addView(divider());
      cap.addView(row("悬浮窗",
          bs.optBoolean("overlay") ? "已允许" : "点下面一键配好",
          bs.optBoolean("overlay"), null));
      cap.addView(divider());
      cap.addView(row("电池白名单",
          bs.optBoolean("batteryWhitelistSelf")
              && bs.optBoolean("batteryWhitelistShizuku")
              ? "本应用和 Shizuku 都已加入"
              : "减少被系统关掉，点下面一键配好",
          bs.optBoolean("batteryWhitelistSelf")
              && bs.optBoolean("batteryWhitelistShizuku"), null));
      cap.addView(divider());
      cap.addView(row("系统设置权限",
          bs.optBoolean("writeSecureSettings") ? "已授予"
              : "点下面一键配好",
          bs.optBoolean("writeSecureSettings"), null));
      cap.addView(divider());
      cap.addView(row("应用用量读取",
          bs.optBoolean("usageStatsAppOp") ? "已允许"
              : "点下面一键配好",
          bs.optBoolean("usageStatsAppOp"), null));
      JSONObject hp = ShizukuHelper.stateJson(this)
          .optJSONObject("probe");
      JSONObject ua = hp == null ? null
          : hp.optJSONObject("uiAutomation");
      JSONObject vdj = hp == null ? null
          : hp.optJSONObject("virtualDisplay");
      boolean helperOk = hp != null && hp.optBoolean("available");
      cap.addView(divider());
      cap.addView(row("后台助手",
          helperOk ? "已连通，Muse 可以直接调用系统能力"
              : "点下面检测高级能力",
          helperOk, null));
      cap.addView(divider());
      cap.addView(row("不开无障碍读界面",
          ua != null && ua.optBoolean("available")
              ? "已可用，读界面和点击不用开无障碍"
              : "点下面检测高级能力",
          ua != null && ua.optBoolean("available"), null));
      cap.addView(divider());
      cap.addView(row("后台虚拟屏",
          vdj != null && vdj.optBoolean("available")
              ? (vdj.optBoolean("active") ? "正在运行"
                  : "已可用，应用可以在后台打开不打扰你")
              : "点下面检测高级能力",
          vdj != null && vdj.optBoolean("available"), null));
    } catch (Exception ignored) {}
    cap.addView(secondaryBtn("检测高级能力", v -> {
      toast("正在检测，稍等一下");
      new Thread(() -> {
        String msg;
        try {
          JSONObject r = ShizukuHelper.probe(this);
          msg = r.optBoolean("available")
              ? "高级能力已连通"
              : "还没连通：先完成上面的 Shizuku 授权";
        } catch (Exception e) {
          msg = "检测没完成：" + e.getMessage();
        }
        final String doneMsg = msg;
        handler.post(() -> { toastLong(doneMsg); build(); });
      }).start();
    }));
    if (Shell.adbReady(this)) {
      cap.addView(primaryBtn("一键配好权限", v -> {
        toast("正在配好权限，稍等一下");
        new Thread(() -> {
          String msg;
          try {
            JSONObject r = AdbOps.bootstrap(this, "adb",
                new JSONObject(), "ui-bootstrap");
            msg = "配好 " + r.optInt("okCount") + "/"
                + r.optInt("total") + " 项";
          } catch (Exception e) {
            msg = "没配好：" + e.getMessage();
          }
          final String doneMsg = msg;
          handler.post(() -> { toastLong(doneMsg); build(); });
        }).start();
      }));
    } else {
      cap.addView(tv("Shizuku 激活并授权后，这里可以一键配好上面这些权限，"
          + "不用逐项去系统设置里开。", 14, C_SUMMARY, false));
    }
    addGuide(cap, "撤销方法",
        "在系统设置里关掉本应用的无障碍和通知读取、"
        + "把本应用移出电池白名单即可；"
        + "也可以让你的 Muse 按撤销命令逐项恢复。");
    section("重启后怎么恢复");
    LinearLayout rec = card();
    rec.addView(bullet("手机重启后 Shizuku 会停，需要重新激活一次"));
    rec.addView(bullet("在 Shizuku 设置里打开开机启动，连上常用 Wi-Fi 时"
        + "有机会自己恢复"));
    rec.addView(bullet("保持开发者选项和无线调试开启，"
        + "关掉任何一个 Shizuku 都会停"));
    rec.addView(bullet("没自己恢复时：打开 Shizuku 点启动，"
        + "再回本页重新检测，不用重新配对"));
    nextStep(Shell.adbReady(this)
        ? "已就绪，可以开始配对。"
        : "还没就绪也可先配对，开通后自动生效，不用重新配对。");
  }
  void buildModeRoot() {
    header("root 版配对", "能力最全。", true);
    modeDetail("root");
    section("检测");
    LinearLayout c = card();
    c.addView(row("root 授权",
        Shell.rootReadyCached() ? "已授权本应用"
            : Shell.deviceRooted(this) ? "已 root，未授权本应用（点此请求授权）"
            : "未检测到 root：这台手机还没 root，不能用 root 版配对",
        Shell.rootReadyCached(), v -> new Thread(() -> {
          boolean ok = Shell.requestRoot();
          handler.post(() -> { toast(ok ? "root 已授权" : "未获得 root 授权"); build(); });
        }).start()));
    c.addView(secondaryBtn("重新检测", v -> { build(); toast("已重新检测"); }));
    section("说明");
    LinearLayout n = card();
    n.addView(bullet("点上面一行，在弹窗里允许 Muse Phone Bridge"));
    n.addView(bullet("未授权也可先配对，授权后生效，不用重新配对"));
    nextStep(Shell.rootReadyCached()
        ? "已授权，可以开始配对。"
        : Shell.deviceRooted(this)
            ? "先完成上面授权，再开始配对。"
            : "未检测到 root，请改选免 root / ADB 版。");
  }

  /** Progress text for the page being shown. State only surfaces when
   *  it belongs to this flow (pair vs upgrade) and target mode; a stale
   *  failure from another round never covers a paired/connected phone. */
  boolean pairStateMatches(boolean upgrade, String mode) {
    String flow = Store.pairFlow(this);
    if (flow.isEmpty()) return Store.clients(this).length() == 0;
    if (!flow.equals(upgrade ? "upgrade" : "pair")) return false;
    String target = Store.pairTargetMode(this);
    return target.isEmpty() || target.equals(mode);
  }
  String pairStateText() {
    Store.sanitizeLegacyPairState(this);
    JSONArray clients = Store.clients(this);
    JSONObject pend = Store.pending(this);
    if (pend != null)
      return "核对码已到达，一致点允许";
    String st = Store.pairState(this);
    boolean mine = pairStateMatches(false, Store.selectedMode(this));
    long remain = Store.pairExp(this) - System.currentTimeMillis();
    // Failure/generating must outrank "fronts empty": otherwise a failed
    // generation is covered by 正在生成中继 and the user never sees why
    // (v1.9.13真跑实测毛病，v1.9.14/1.9.15修).
    if (mine && "generating".equals(st))
      return "正在生成配对提示词，稍等一下…";
    if (mine && "failed".equals(st))
      return "配对没完成。点下面「重新生成配对提示词」再发给 Muse";
    if (mine && "waiting".equals(st) && remain > 0) {
      long sec = remain / 1000;
      return "配对提示词已生成，等待 Muse 连接… 还剩 "
          + (sec / 60) + " 分 " + String.format(Locale.US, "%02d", sec % 60)
          + " 秒（过期后重新生成）";
    }
    if (mine && "waiting".equals(st))
      return "配对提示词已过期，点下面「重新生成配对提示词」再发给 Muse";
    if (AppRelay.frontUrls().isEmpty())
      return "正在连接，稍等几秒";
    if (clients.length() > 0)
      return "已配对 " + clients.length() + " 个 Muse · 下面是新增配对";
    return "点下面生成提示词，整段发给 Muse";
  }
  /** Truthful status for a paired record: a kept record whose relay
   *  is gone is not "connected" until a new relay is filled and
   *  pairing is redone. */
  String pairedStatusText() {
    if (BridgeService.instance != null && BridgeService.instance.paused)
      return "已暂停连接（在「面板」点恢复连接）";
    if (AppRelay.frontUrls().isEmpty())
      return "正在连接，连接好后 Muse 就能连上";
    return AppRelay.healthyCount() > 0
        ? "已连接，等待 Muse 指令"
        : "正在恢复连接，稍等一下…";
  }
  void generatePair() {
    if (labelInput != null) Store.setLabel(this, labelInput.getText().toString());
    Store.setPairState(this, "generating",
        System.currentTimeMillis() + 120000, "",
        "pair", Store.selectedMode(this));
    toast("正在生成配对提示词…");
    build();
    new Thread(() -> {
      try {
        JSONObject o = BridgeService.newConnectLink(this);
        pairJson = o.optString("json");
        pairText = o.optString("text");
        handler.post(() -> { toast("已生成，复制整段发给 Muse");
            buildPreserveScroll();
            if (pairStateTv != null) pairStateTv.setText(pairStateText()); });
      } catch (Exception e) {
        Store.setPairState(this, "failed", 0,
            "生成失败，检查手机网络后重试",
            "pair", Store.selectedMode(this));
        // Failure must show by itself: rebuild in place and set the
        // status line directly, no tap/return needed to refresh.
        handler.post(() -> { toast("生成失败，可重试");
            buildPreserveScroll();
            if (pairStateTv != null) pairStateTv.setText(pairStateText()); });
      }
    }).start();
  }
  // ---------- Pairing flow (merged, only after 开始配对) ----------
  // Step 1 merges the old prepare + relay steps: entering this page
  // the prep text is ready to copy and the relay auto-checks (and
  // auto-rotates when paired); step 2 mints pairing data, then SAS.
  void buildPairFlow() {
    String mode = Store.selectedMode(this);
    JSONArray clients = Store.clients(this);
    header(Store.modeName(mode) + "配对", "生成提示词，整段发给 Muse。", true);
    pairStateTv = noteText(card(), pairStateText(), C_ON, true);
    LinearLayout c = card();
    c.addView(cardTitle("配对提示词"));
    LinearLayout chips = chipRow(c);
    chips.addView(chip("30 分钟有效", true));
    chips.addView(chip("整段发送", false));
    if (clients.length() > 0) chips.addView(chip("新增配对", false));
    String shellNote = "";
    if ("adb".equals(mode) && !Shell.adbReady(this))
      shellNote = "Shizuku 还没就绪，开通后自动生效。";
    if ("root".equals(mode) && !Shell.rootReadyCached())
      shellNote = "root 未授权，授权后生效。";
    if (!shellNote.isEmpty()) c.addView(bodyText(shellNote));
    autoRelayTv = noteText(c, relayNoteDisplay(), C_PRIMARY, true);
    syncRelayNote();
    labelInput = input("设备标签（会出现在配对提示词里）", Store.label(this));
    c.addView(labelInput);
    String pairSt = Store.pairState(this);
    boolean regen = !pairText.isEmpty()
        || (pairStateMatches(false, mode)
            && ("failed".equals(pairSt) || "waiting".equals(pairSt)));
    c.addView(primaryBtn(regen ? "重新生成配对提示词（30 分钟有效）"
        : "生成配对提示词", v -> generatePair()));
    Button pairRegenBtn = secondaryBtn(regenBusy
        ? "正在重新生成…" : "重新生成中继链接并复制",
        v -> regenAndCopy(""));
    if (regenBusy) {
      pairRegenBtn.setEnabled(false); pairRegenBtn.setAlpha(0.5f);
    }
    c.addView(pairRegenBtn);
    c.addView(bodyText("Muse 说旧链接连不上时点上面这个："
        + "换新链接并复制新版完整提示词，旧的作废，模式不变。"));
    if (!pairText.isEmpty()) {
      c.addView(primaryBtn("复制并打开 Muse", v ->
          copyAndOpenMuse(pairText)));
      c.addView(bodyText("复制后会打开 Muse，粘贴发送即可；"
          + "打不开就手动打开 Muse 粘贴。"));
      c.addView(secondaryBtn("分享整段配对提示词", v -> {
        Intent send = new Intent(Intent.ACTION_SEND);
        send.setType("text/plain");
        send.putExtra(Intent.EXTRA_TEXT, pairText);
        startActivity(Intent.createChooser(send, "发给你的 Muse"));
      }));
      addPromptFold(c, pairText);
      noteText(c, "等 Muse 报六位核对码，一致时点允许。", C_SUMMARY, false);
    }
    addPairRelayCard();
  }

  // ---------- Consent: pending pairing takes over ----------
  void buildConsent(JSONObject pend) {
    header("配对请求", "请核对后再决定。", false);
    LinearLayout c = card();
    c.addView(tv(pend.optString("clientName", "Muse") + " 想配对这台手机（"
        + Store.modeName(pend.optString("mode")) + "）",
        17, C_ON, true));
    if (!pend.optString("replaceClientId").isEmpty())
      c.addView(bodyText("重新配对：允许后替换原记录。"));
    LinearLayout sasBox = noteBox(c);
    TextView sasLabel = tv("核对码（和 Muse 报出的一致）",
        12, C_SUMMARY, false);
    sasLabel.setGravity(Gravity.CENTER);
    sasBox.addView(sasLabel);
    TextView sas = tv(pend.optString("sas"), 40, C_PRIMARY, true);
    sas.setTypeface(Typeface.MONOSPACE, Typeface.BOLD);
    sas.setGravity(Gravity.CENTER);
    sas.setPadding(0, dp(6), 0, dp(6));
    sasBox.addView(sas);
    c.addView(bodyText("一致点允许即开通下面能力，随时可解绑。"));
    JSONArray req = pend.optJSONArray("scopes");
    String[][] defs = {
        {"status", "状态", "查看连接状态和已开通的能力"},
        {"ui_tree", "读取界面", "当前界面的文字与控件"},
        {"screenshot", "截图", "当前屏幕截图"},
        {"control", "控制", "点击、滑动、输入、打开应用"},
        {"notify", "通知", "通知标题与内容"},
        {"shell_adb", "ADB 版能力", "通过 Shizuku 使用 ADB 版能力"},
        {"shell_root", "root 版能力", "使用 root 版全部能力"}};
    for (String[] d : defs) {
      if (!Store.scopesContain(req, d[0])) continue;
      LinearLayout r = new LinearLayout(this);
      r.setOrientation(LinearLayout.HORIZONTAL);
      r.setGravity(Gravity.CENTER_VERTICAL);
      r.setPadding(0, dp(6), 0, dp(6));
      LinearLayout texts = new LinearLayout(this);
      texts.setOrientation(LinearLayout.VERTICAL);
      texts.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
      texts.addView(tv(d[1], 15, C_ON, false));
      texts.addView(tv(d[2], 12, C_SUMMARY, false));
      r.addView(texts);
      r.addView(tv("已包含", 13, C_PRIMARY, true));
      c.addView(r);
      c.addView(divider());
    }
    c.addView(primaryBtn("核对码一致，允许配对", v -> {
      JSONArray granted = new JSONArray();
      for (String sc : Store.ALL_SCOPES) {
        if (Store.scopesContain(req, sc)) granted.put(sc);
      }
      boolean ok = BridgeService.approvePending(this, granted);
      if (!ok) Store.setPairState(this, "failed", 0,
          "配对失败或已过期", "pair", pend.optString("mode", ""));
      if (ok) { pairJson = ""; pairText = ""; }
      toast(ok ? "配对成功" : "失败或已过期，可重新生成重试");
      page = "home";
      build();
    }));
    c.addView(dangerBtn("拒绝", v -> {
      BridgeService.rejectPending(this);
      toast("已拒绝");
      build();
    }));
  }

  // ---------- 桥模块卡: 内置包 / 已刷入 / 已启用 / daemon / 桥通判据 ----------
  void addModuleCard() {
    section("桥模块");
    LinearLayout c = card();
    c.addView(cardTitle("桥模块"));
    c.addView(bodyText("已内置在本 App 里。升到 root 版后，"
        + "告诉你的 Muse「装桥模块」，它会帮你装好。"
        + "桥通了之后可以删除本 App，其他配置以后通过桥来改和修复；"
        + "桥还没通之前先别删。"));
    final TextView st = noteText(c, "正在查看状态…", C_SUMMARY, false);
    new Thread(() -> {
      String text;
      try {
        org.json.JSONObject m = ModulePkg.status(this);
        if ("unknown_no_root_auth".equals(m.optString("state")))
          text = "给了 root 授权后，才能查看桥模块状态。";
        else if (!m.optBoolean("installed"))
          text = "桥模块还没安装。";
        else if (m.optBoolean("pendingReboot"))
          text = "桥模块已安装，重启手机后生效。";
        else if (!m.optBoolean("enabled"))
          text = "桥模块已安装，但没启用。告诉 Muse 帮你处理。";
        else if (m.optBoolean("daemonRunning"))
          text = "桥模块已安装，正在运行。";
        else
          text = "桥模块已安装，但没在运行。告诉 Muse 帮你处理。";
      } catch (Exception e) {
        text = "状态没查到，稍后再试。";
      }
      final String t = text;
      handler.post(() -> st.setText(t));
    }).start();
    c.addView(secondaryBtn("刷新状态", v -> build()));
  }

  // ---------- 面板: reroute / relay / status / advanced ----------
  void addKeepAliveCard() {
    section("后台保活");
    LinearLayout c = card();
    c.addView(bodyText("把下面几项打开，App 在后台不容易被系统关掉，"
        + "连接更稳。"));
    c.addView(row("电池白名单", KeepAlive.batteryWhitelisted(this)
        ? "已开启" : "点此去开启", KeepAlive.batteryWhitelisted(this),
        v -> KeepAlive.requestBatteryWhitelist(this)));
    c.addView(divider());
    c.addView(row("自启动", "点此去开启（在系统设置里打开）", false,
        v -> KeepAlive.openAutostart(this)));
    c.addView(divider());
    c.addView(row("后台运行", "点此去开启（省电策略选无限制）",
        false, v -> KeepAlive.openBackgroundSettings(this)));
  }
  /** 我的设备 (multi-device): this phone's own name (persisted,
   *  carried into every new pairing prompt and shown to already
   *  paired Muses when they next check status), plus every paired
   *  Muse with its real online/last-seen state and its own unbind.
   *  Other phones pair separately in their own app; this list is
   *  who may connect to THIS phone. */
  void addDevicesCard() {
    section("我的设备");
    LinearLayout c = card();
    c.addView(bodyText("家里有几台手机，就在每台手机上装这个 App、"
        + "各自配对一次。每台起个不一样的名字，比如「我的手机」"
        + "「备用机」，Muse 就能分清是哪台、按名字找它。"
        + "下面是这台手机，和已经配对、能连这台手机的 Muse。"));
    c.addView(divider());
    c.addView(kvRow("本机状态", Store.masterPaused(this)
        || (BridgeService.instance != null
            && BridgeService.instance.paused)
        ? "已暂停连接" : relayStatusText()));
    EditText nameInput = input("给这台手机起个名字",
        dirtyDeviceName != null ? dirtyDeviceName : Store.label(this));
    nameInput.addTextChangedListener(new TextWatcher() {
      public void beforeTextChanged(CharSequence s, int a, int b, int n) {}
      public void onTextChanged(CharSequence s, int a, int b, int n) {
        dirtyDeviceName = s.toString();
      }
      public void afterTextChanged(Editable s) {}
    });
    c.addView(nameInput);
    c.addView(secondaryBtn("保存本机名字", v -> {
      String name = nameInput.getText().toString().trim();
      if (name.isEmpty()) { toastLong("名字不能为空"); return; }
      Store.setLabel(this, name);
      dirtyDeviceName = null;
      toastLong("已保存。之后生成的配对提示词会用这个名字，"
          + "已配对的 Muse 下次查看状态时也会看到新名字");
      buildPreserveScroll();
    }));
    c.addView(bodyText("改名不用重新配对。名字会一直记在这台手机上，"
        + "重启也不会丢。"));
    JSONArray clients = Store.clients(this);
    c.addView(divider());
    c.addView(cardTitle("已配对的 Muse（" + clients.length() + " 个）"));
    if (clients.length() == 0) {
      c.addView(bodyText("还没配对。去「配对」页选个模式，"
          + "把提示词发给你的 Muse 就能配上。"));
      c.addView(primaryBtn("去配对", v -> go("home")));
    } else {
      c.addView(bodyText("在线是按它最后一次发指令的时间算的："
          + "5 分钟内发过指令显示在线，超过就显示离线"
          + "和最后在线时间。点一行可以改它的名字或升档。"));
      for (int i = 0; i < clients.length(); i++) {
        JSONObject cl = clients.optJSONObject(i);
        if (cl == null) continue;
        final String cid = cl.optString("clientId");
        final String cname = cl.optString("name", "Muse");
        LinearLayout r = new LinearLayout(this);
        r.setOrientation(LinearLayout.HORIZONTAL);
        r.setGravity(Gravity.CENTER_VERTICAL);
        r.setPadding(0, dp(12), 0, dp(4));
        LinearLayout texts = new LinearLayout(this);
        texts.setOrientation(LinearLayout.VERTICAL);
        texts.setLayoutParams(new LinearLayout.LayoutParams(0, -2, 1));
        texts.addView(tv(cname, 17, C_ON, true));
        texts.addView(tv(Store.modeName(Store.clientMode(cl))
            + " · " + clientOnlineText(cl), 13,
            clientOnline(cl) ? C_PRIMARY : C_SUMMARY, false));
        r.addView(texts);
        r.addView(tv("›", 22, C_SUMMARY, false));
        r.setOnClickListener(v -> { deviceId = cid; go("device"); });
        c.addView(r);
        c.addView(dangerBtn("解绑「" + cname + "」", v ->
          new AlertDialog.Builder(this)
              .setTitle(I18n.tr(this, "解绑这个 Muse？"))
              .setMessage(I18n.tr(this, "只解绑「" + cname + "」，"
                  + "其他 Muse 和这台手机的名字都不受影响。"
                  + "解绑后，它不能再连这台手机。"))
              .setPositiveButton(I18n.tr(this, "解绑"), (d, w) -> {
                Store.revokeClient(this, cid);
                if (Store.clients(this).length() == 0)
                  Store.setPairState(this, "idle", 0, "");
                Store.audit(this, "已停止并撤销一个会话");
                BridgeService.refreshNotification(this);
                toast("已解绑");
                buildPreserveScroll();
              })
              .setNegativeButton(I18n.tr(this, "取消"), null)
              .show()));
        if (i < clients.length() - 1) c.addView(divider());
      }
    }
  }
  void buildPanel() {
    header("面板", null, false);
    section("总开关");
    LinearLayout mc2 = card();
    boolean mp = Store.masterPaused(this);
    mc2.addView(bodyText(mp
        ? "已暂停：中继、后台、其他 AI 连接、改道直连全停，App 静默。配对保留，打开自动恢复。"
        : "打开时正常连接。关掉会暂停所有中继和后台，配对保留，随时打开恢复。"));
    mc2.addView(row("连接总开关", mp ? "已暂停" : "运行中", !mp, v -> {
      Intent s = new Intent(this, BridgeService.class)
          .setAction(mp ? BridgeService.ACTION_RESUME
              : BridgeService.ACTION_PAUSE);
      if (Build.VERSION.SDK_INT >= 26) startForegroundService(s);
      else startService(s);
      toast(mp ? "正在恢复连接" : "已暂停全部连接和后台");
      build();
    }));
    addDevicesCard();
    addDiagCard();
    addRerouteCard();
    addRelayCard();
    addMcpCard();
    addStableCard();
    addLangCard();
    addKeepAliveCard();
    addAutomationCard();
    addModuleCard();
    section("连接管理");
    LinearLayout cc = card();
    cc.addView(kvRow("连接", pairedStatusText()));
    boolean isPaused = (BridgeService.instance != null
        && BridgeService.instance.paused)
        || "已暂停".equals(Store.lastChannel(this));
    Button pauseBtn = secondaryBtn("暂停连接", v -> {
      Intent s = new Intent(this, BridgeService.class)
          .setAction(BridgeService.ACTION_PAUSE);
      if (Build.VERSION.SDK_INT >= 26) startForegroundService(s);
      else startService(s);
      toast("已暂停连接，点恢复连接继续");
      build();
    });
    pauseBtn.setEnabled(!isPaused);
    pauseBtn.setAlpha(isPaused ? 0.4f : 1f);
    cc.addView(pauseBtn);
    Button resumeBtn = secondaryBtn("恢复连接", v -> {
      Intent s = new Intent(this, BridgeService.class)
          .setAction(BridgeService.ACTION_RESUME);
      if (Build.VERSION.SDK_INT >= 26) startForegroundService(s);
      else startService(s);
      toast("正在恢复连接");
      build();
    });
    resumeBtn.setEnabled(isPaused);
    resumeBtn.setAlpha(isPaused ? 1f : 0.4f);
    cc.addView(resumeBtn);
    cc.addView(secondaryBtn("重新连接", v -> {
      Intent s = new Intent(this, BridgeService.class)
          .setAction(BridgeService.ACTION_RESTART);
      if (Build.VERSION.SDK_INT >= 26) startForegroundService(s);
      else startService(s);
      toast("正在重新连接");
      build();
    }));
    cc.addView(bodyText("你和 Muse 之间的指令是加密的，中间看不到内容。"));
    LinearLayout selfBox = noteBox(cc);
    selfBox.setVisibility(View.GONE);
    final TextView selfCheck = tv("", 13, C_SECONDARY, false);
    selfBox.addView(selfCheck);
    cc.removeView(selfBox);
    cc.addView(secondaryBtn("检查连接", v -> {
      selfBox.setVisibility(View.VISIBLE);
      selfCheck.setText("检查中…");
      new Thread(() -> {
        boolean ok = false;
        if (!AppRelay.frontUrls().isEmpty()) {
          try {
            JSONObject h = BridgeService.httpJsonRelay(this,
                "GET", "/health", null, null);
            ok = h.optBoolean("ok");
          } catch (Exception ignored) { ok = false; }
        }
        String result = (ok ? "连接正常。" : "暂时连不上。")
            + "\n已配对 " + Store.clients(this).length() + " 个 Muse"
            + "\n无障碍：" + (Caps.accessibilityOn(this) ? "已开启" : "未开启")
            + "\n通知监听：" + (Caps.notificationOn(this) ? "已开启" : "未开启")
            + (ok ? "" : "\n检查手机网络，或点上面「手动切换中继」。");
        handler.post(() -> selfCheck.setText(result));
      }).start();
    }));
    cc.addView(selfBox);
    addGuide(cc, "连不上？",
        "配对提示词过期：重新生成，整段再发给 Muse。\n"
        + "还是连不上：点「立即检测中继」或「手动切换中继」，"
        + "并确认电池白名单已打开。\n"
        + "核对码不一致：点拒绝，重新生成。\n"
        + "重启手机后打开一次 App，确认权限还在。");
    section("状态");
    LinearLayout sc = card();
    try {
      JSONObject cap = Caps.json(this);
      sc.addView(kvRow("设备", cap.optString("model")
          + " · Android " + cap.optString("android")));
      sc.addView(divider());
      sc.addView(kvRow("版本", "v" + Caps.VERSION));
    } catch (Exception ignored) {}
    if (Store.clients(this).length() > 0)
      sc.addView(dangerBtn("断开全部连接", v -> {
        BridgeService.stopAll(this);
        toast("已断开全部连接");
        build();
      }));
    sc.addView(secondaryBtn("刷新", v -> build()));
  }

  void addAutomationCard() {
    section("自动化");
    LinearLayout c = card();
    JSONArray arr = Store.automations(this);
    c.addView(bodyText(arr.length() == 0
        ? "还没有自动化。让 Muse 帮你建：比如某个应用来通知时提醒你，或每天固定时间打开某个应用。建好后手机自己执行，不用 Muse 在线。"
        : "共 " + arr.length() + " 条，手机本地执行。"));
    for (int i = 0; i < arr.length(); i++) {
      JSONObject a = arr.optJSONObject(i);
      if (a == null) continue;
      final String aid = a.optString("id");
      String desc = "notification".equals(a.optString("trigger"))
          ? "通知触发" + (a.optString("package").isEmpty() ? "" : " · " + a.optString("package"))
              + (a.optString("keyword").isEmpty() ? "" : " · 含「" + a.optString("keyword") + "」")
          : "每天 " + String.format("%02d:%02d", a.optInt("hour"), a.optInt("minute"));
      desc += " → " + ("open_app".equals(a.optString("action"))
          ? "打开应用 " + a.optString("openPackage")
          : "提醒我" + (a.optString("text").isEmpty() ? ""
              : "：" + a.optString("text")));
      boolean en2 = a.optBoolean("enabled", true);
      c.addView(row(a.optString("name", "自动化"), desc, en2, v -> {
        Store.setAutomationEnabled(this, aid, !en2);
        AutomationEngine.scheduleAlarms(this);
        toast(en2 ? "已停用这条自动化" : "已启用这条自动化");
        buildPreserveScroll();
      }));
      c.addView(secondaryBtn("删除「" + a.optString("name", "自动化") + "」", v -> {
        Store.removeAutomation(this, aid); build();
      }));
    }
    c.addView(primaryBtn("复制创建提示词并打开 Muse", v ->
        copyAndOpenMuse("帮我在这台手机上建一条自动化：先问我想在什么情况下触发（某个应用的通知含某个词，或每天几点），触发后做什么（提醒我，或打开某个应用），确认后用 automation_add 建好，再用 automation_list 核对给我看。")));
  }
  void addMcpCard() {
    section("其他 AI 连接（MCP）");
    LinearLayout c = card();
    boolean on = McpServer.enabled(this);
    c.addView(bodyText("让其他 AI 用令牌连接。银行和支付应用始终拦截。"));
    c.addView(row("MCP 服务",
        on ? "地址 " + McpServer.endpoint(this) : "默认关闭", on, v -> {
          McpServer.setEnabled(this, !on); buildPreserveScroll();
        }));
    if (on) {
      c.addView(kvRow("连接地址", McpServer.endpoint(this)));
      c.addView(kvRow("令牌", McpServer.token(this)));
      c.addView(primaryBtn("一键复制连接配置", v -> {
        boolean ok = copyTextVerified("mcp-config",
            McpServer.configJson(this));
        toastLong(ok ? "连接配置已复制，粘到其他 AI 的设置里"
            : "复制没成功，再点一次");
      }));
      c.addView(secondaryBtn("换一个令牌（旧的立即失效）", v -> {
        McpServer.rotateToken(this);
        toastLong("令牌已换新，重新复制连接配置给其他 AI");
        buildPreserveScroll();
      }));
      boolean sess = McpServer.sessionOpen();
      c.addView(row("会话", "息屏自动关闭", sess, v -> {
        McpServer.setSession(!sess); buildPreserveScroll();
      }));
      if (McpServer.lanIp().isEmpty())
        c.addView(bodyText("还没连上 Wi-Fi，其他 AI 暂时找不到这台手机。"));
    }
  }
  void addStableCard() {
    section("稳定通道");
    LinearLayout c = card();
    c.addView(bodyText("可选，不配也能正常配对。配上你自己的固定地址后，"
        + "手机会连上去守着，通了才优先走它；没通不会假装通了。"
        + "三种模式都能配。"));
    SharedPreferences sp = getSharedPreferences("bridge", 0);
    EditText cf = input("Cloudflare 地址（https://xxx.pages.dev）",
        sp.getString("stable_cf_url", ""));
    c.addView(cf);
    EditText tl = input("Tailscale 地址（http://100.x.x.x:18767）",
        sp.getString("stable_tl_url", ""));
    c.addView(tl);
    // Live truth per leg + free fallback state.
    for (String u : AppRelay.stableFrontUrls(this)) {
      String st = StableRelay.statusText(u);
      c.addView(kvRow(u, "live".equals(st) ? "已连通，优先走这个"
          : "error".equals(st) ? "连不上，正在重试"
          : "正在连接…"));
    }
    c.addView(kvRow("免费备用连接",
        ServeoFallback.isPublished() ? "已接通，随机连接全断时用它"
            : ServeoFallback.isRunning() ? "正在尝试接通…"
            : "待命，随机连接全断时自动启用"));
    TextView out = tv("", 13, C_SECONDARY, false);
    c.addView(secondaryBtn("保存并检测", v -> {
      String cfRaw = cf.getText().toString().trim();
      String tlRaw = tl.getText().toString().trim();
      if (!cfRaw.isEmpty()
          && StableRelay.validate("cf", cfRaw).isEmpty()) {
        out.setText("Cloudflare 地址不对：要 https:// 开头，"
            + "像 https://xxx.pages.dev，不要带路径。");
        return;
      }
      if (!tlRaw.isEmpty()
          && StableRelay.validate("tl", tlRaw).isEmpty()) {
        out.setText("Tailscale 地址不对：要像 "
            + "http://100.x.x.x:18767（100 开头的地址）。");
        return;
      }
      sp.edit().putString("stable_cf_url",
              StableRelay.validate("cf", cfRaw))
          .putString("stable_tl_url",
              StableRelay.validate("tl", tlRaw)).apply();
      StableRelay.stopAll();
      out.setText("检测中…");
      new Thread(() -> {
        StringBuilder sb = new StringBuilder();
        if (!cfRaw.isEmpty()) {
          String[] r = StableRelay.probe(this, "cf", cfRaw);
          sb.append("Cloudflare ").append("1".equals(r[0])
              ? "✓ 已连通，以后优先走这个"
              : "✗ 没连通，检查地址和部署").append("\n");
        }
        if (!tlRaw.isEmpty()) {
          String[] r = StableRelay.probe(this, "tl", tlRaw);
          sb.append("Tailscale ").append("1".equals(r[0])
              ? "✓ 已连通，以后优先走这个"
              : "✗ 没连通，确认手机 Tailscale 开着、"
                  + "那台机器上的中继服务在运行").append("\n");
        }
        String r2 = sb.length() == 0
            ? "还没填写，先看下面任意一份指引配好再填。"
            : sb.toString().trim();
        handler.post(() -> { out.setText(r2); buildPreserveScroll(); });
      }).start();
    }));
    c.addView(out);
    addGuide(c, "Cloudflare 怎么配",
        "1. 点下面 Cloudflare 按钮，用你自己的账号注册或登录（免费）。\n"
        + "2. 在 Cloudflare 页面点右上角头像，进 My Profile，再进 API Tokens，点 Create Token。\n"
        + "3. 权限勾 Workers Scripts 编辑、Pages 编辑、Account Settings 查看，创建后复制令牌。\n"
        + "4. 把令牌只发给你自己的 Muse，说「用 deploy_own_cf.mjs 部署到我的 Cloudflare」。它会回你一个 pages.dev 地址。令牌别发给其他人，部署完可以在 Cloudflare 页面里删掉。\n"
        + "5. 把地址粘到上面第一行，点「保存并检测」，出现 ✓ 就是配好了。");
    c.addView(secondaryBtn("打开 Cloudflare（用你自己的账号）",
        v -> openUrl("https://dash.cloudflare.com/sign-up")));
    addGuide(c, "Tailscale 怎么配",
        "1. 点下面 Tailscale 按钮注册或登录，手机和 Muse 所在的那台机器登同一个账号。\n"
        + "2. 让你的 Muse 从公开仓库 relay 目录取中继服务程序启动（端口 18767），并把那台机器 100 开头的地址告诉你。\n"
        + "3. 把地址填到上面第二行，样子是 http://100.x.x.x:18767。\n"
        + "4. 点「保存并检测」，出现 ✓ 就是配好了。手机上 Tailscale 要保持打开。");
    c.addView(secondaryBtn("打开 Tailscale（用你自己的账号）",
        v -> openUrl("https://login.tailscale.com/start")));
  }
  void addLangCard() {
    section("语言");
    LinearLayout c = card();
    String m = I18n.mode(this);
    c.addView(row("跟随系统", "", "auto".equals(m), v -> { I18n.setMode(this, "auto"); build(); }));
    c.addView(row("中文", "", "zh".equals(m), v -> { I18n.setMode(this, "zh"); build(); }));
    c.addView(row("英文", "", "en".equals(m), v -> { I18n.setMode(this, "en"); build(); }));
  }
}
