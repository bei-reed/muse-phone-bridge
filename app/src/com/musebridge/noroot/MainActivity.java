package com.musebridge.noroot;
import android.app.*;
import android.content.*;
import android.content.res.Configuration;
import android.graphics.*;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.net.VpnService;
import android.os.*;
import android.provider.Settings;
import android.view.*;
import android.widget.*;
import org.json.*;
import java.util.*;
import com.google.zxing.BarcodeFormat;
import com.google.zxing.common.BitMatrix;
import com.google.zxing.qrcode.QRCodeWriter;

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
  TextView rerouteStatusTv;
  TextView updateStatusTv;
  String updateStatusText = "";
  boolean updateBusy = false;
  static final String QUARK_UPDATE_URL = "https://pan.quark.cn/s/096c3035370d";
  static final String QUARK_PWD_ID = "096c3035370d";
  // Public repo (source upload pending).
  static final String PUBLIC_REPO_URL = "https://github.com/bei-reed/muse-zero-bridge";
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
    startBridge();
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
          if (rerouteStatusTv != null)
            rerouteStatusTv.setText(rerouteStatusText());
        }
        handler.postDelayed(this, 1000);
      }
    }, 2000);
  }
  protected void onResume() {
    super.onResume();
    tokens();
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
    v.setText(t);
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
    b.setText(t);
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
    b.setText(t);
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
    e.setHint(hint);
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
  Bitmap qrBitmap(String text, int size) {
    try {
      BitMatrix m = new QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, size, size);
      Bitmap bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
      for (int x = 0; x < size; x++)
        for (int y = 0; y < size; y++)
          bmp.setPixel(x, y, m.get(x, y) ? 0xFF000000 : 0xFFFFFFFF);
      return bmp;
    } catch (Exception e) { return null; }
  }
  void toast(String s) { Toast.makeText(this, s, Toast.LENGTH_SHORT).show(); }
  void toastLong(String s) { Toast.makeText(this, s, Toast.LENGTH_LONG).show(); }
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
        Store.roomId(this), AppRelay.distMetaYaml());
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
                + "点下面「一键复制新版提示词」复制新版。";
        toastLong(copied ? "已复制新版提示词，旧的已失效"
            : "新版已生成，点一键复制新版提示词");
        buildPreserveScroll();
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
          + "点下面「一键复制新版提示词」复制，整段发给 Muse。";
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
      boolean anyOk = false;
      for (String[] r : rows) if ("1".equals(r[3])) anyOk = true;
      if (rows.isEmpty() || anyOk) {
        String text = rows.isEmpty()
            ? "还在连接中，稍等几秒再检测。"
            : "检测结果：连接正常，原来的提示词还能用。";
        handler.post(() -> {
          out.setText(text);
          if (relayStatusTv != null)
            relayStatusTv.setText(relayStatusText());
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
    c.addView(cardTitle(relayStatusText()));
    c.addView(bodyText("连接由 App 自动维护，不用填地址。"
        + "Muse 说连不上或旧提示词失效时，点重新生成，"
        + "复制新版整段发给它。"));
    autoRelayTv = noteText(c, autoRelayText.isEmpty()
        ? "打开本页会自动检测连接…" : autoRelayText, C_PRIMARY, true);
    relayStatusTv = bodyText(relayStatusText());
    c.addView(relayStatusTv);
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
      c.addView(secondaryBtn("一键复制新版提示词", v -> {
        boolean ok = copyTextVerified("muse-bridge-pair",
            regenPromptText);
        toastLong(ok ? "已复制新版提示词，旧的已失效"
            : "复制没成功，再点一次");
      }));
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
        usable = (Boolean) h[0] && (Boolean) h[3];
        result = usable
            ? "连接正常"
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
        if (autoRelayTv != null) autoRelayTv.setText(text);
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
  void openShizukuInstall() {
    try {
      startActivity(new Intent(Intent.ACTION_VIEW,
          Uri.parse("market://details?id=" + Shell.SHIZUKU_PKG)));
    } catch (Exception e) {
      try {
        startActivity(new Intent(Intent.ACTION_VIEW,
            Uri.parse("https://shizuku.rikka.app/download/")));
      } catch (Exception e2) {
        copyText("shizuku", Shell.SHIZUKU_PKG,
            "已复制，去应用商店搜 Shizuku 安装");
      }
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
      b.append("\n备用连接还没准备好，Muse 连上后就会准备好。");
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
              + " 给 Muse Bridge 授权", v -> {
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
      c.addView(primaryBtn("下载安装 Shizuku", v -> {
        upgradeChoice = "adb"; upgradePhase = "adbSetup"; renderUpgrade();
        openShizukuInstall();
      }));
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
        + " 弹窗里允许 Muse Bridge，允许后自动升档。";
    renderUpgrade();
    new Thread(() -> {
      boolean ok = Shell.requestRoot();
      handler.post(() -> {
        if (ok) { probeRootReady = true; doUpgrade("root"); }
        else {
          upgradePhase = "rootFailed";
          upgradeNote = "没拿到 root 授权（弹窗没出现或点了拒绝），"
              + "档位没变。在 " + Shell.rootManagerName(this)
              + " 的超级用户列表里给 Muse Bridge 打开授权，"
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
      upgradeNote = "请在 Shizuku 弹窗里允许 Muse Bridge，允许后自动升档。";
      renderUpgrade();
      if (!Shell.shizukuRequestPermission(42)) {
        upgradePhase = "adbFailed";
        upgradeNote = "Shizuku 授权请求没发出去，档位没变。打开 Shizuku 手动授权 Muse Bridge 后回到这个已配对设备页。";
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
        upgradeNote = "Shizuku 没授权，档位没变。点下面重新请求，或在 Shizuku 里手动授权 Muse Bridge。";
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

  void buildHome() {
    // 配对 tab = merged home: status + mode picker + paired summary
    // + one-key upgrade. No pair flow here (that is pairflow, after
    // 开始配对 on a mode page); no relay/reroute cards (面板).
    int paired = Store.clients(this).length();
    String pm = Store.pairedMode(this);
    header("配对", paired == 0 ? "选一个模式，点进去开始配对。" : null, false);
    if (paired == 0) {
      LinearLayout c = card();
      c.addView(tv("还没配对 Muse", 20, C_ON, true));
      c.addView(bodyText("选模式，生成提示词发给 Muse。"));
    }
    section(paired == 0 ? "选择模式" : "新增配对 · 选择模式");
    LinearLayout mc = card();
    String[][] modes = {
        {"noroot", "免 root 版", "读界面、点击、截图和通知提醒"},
        {"adb", "ADB 版", "免 root，能力更全（需要 Shizuku）"},
        {"root", "root 版", "能力最全（手机已 root 并授权）"}};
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
      r.addView(texts);
      r.addView(tv("›", 22, C_SUMMARY, false));
      r.setOnClickListener(v -> go(dest));
      mc.addView(r);
      if (i < modes.length - 1) mc.addView(divider());
    }
    section("中继链接");
    LinearLayout rgc = card();
    rgc.addView(bodyText(paired > 0
        ? "已配对的 Muse 连不上时点这里：重新生成新链接，"
            + "并复制新版提示词，整段发给它。不用重新配对，"
            + "模式不变（当前" + Store.modeName(pm) + "）。"
        : "还没配对也能用：按当前模式（"
            + Store.modeName(Store.selectedMode(this))
            + "）重新生成新链接，并复制完整配对提示词，"
            + "整段发给 Muse。想换模式先在上面选好再点。"));
    if (!autoRelayText.isEmpty())
      noteText(rgc, autoRelayText, C_PRIMARY, true);
    Button homeRegenBtn = primaryBtn(regenBusy
        ? "正在重新生成…" : "重新生成中继链接并复制",
        v -> regenAndCopy(""));
    if (regenBusy) {
      homeRegenBtn.setEnabled(false); homeRegenBtn.setAlpha(0.5f);
    }
    rgc.addView(homeRegenBtn);
    if (!regenPromptText.isEmpty())
      rgc.addView(secondaryBtn("一键复制新版提示词", v -> {
        boolean ok = copyTextVerified("muse-bridge-pair",
            regenPromptText);
        toastLong(ok ? "已复制新版提示词，旧的已失效"
            : "复制没成功，再点一次");
      }));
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
        texts.addView(tv(Store.modeName(Store.clientMode(cl)),
            13, C_SUMMARY, false));
        r.addView(texts);
        r.addView(tv("›", 22, C_SUMMARY, false));
        r.setOnClickListener(v -> { deviceId = cid; go("device"); });
        pc.addView(r);
        if (i < clients.length() - 1) pc.addView(divider());
      }
    }
    section("微信 bot");
    LinearLayout wc = card();
    wc.addView(tv("在微信里指挥 Muse", 17, C_ON, true));
    wc.addView(bodyText("开源微信 bot，搭配本桥使用：在微信发消息，Muse 就能远程操作这台手机，随时随地聊天下指令。"));
    wc.addView(primaryBtn("查看微信 bot", v -> go("wechatbot")));
    section("更新与源码");
    LinearLayout uc = card();
    uc.addView(tv("当前版本 v" + Caps.VERSION, 16, C_ON, true));
    updateStatusTv = bodyText(updateStatusText.isEmpty()
        ? "打开会自动检查更新，有新版会提示；也可点检查更新。"
        : updateStatusText);
    uc.addView(updateStatusTv);
    uc.addView(primaryBtn("检查更新", v -> checkUpdate()));
    uc.addView(secondaryBtn("夸克网盘下载更新", v -> openUrl(QUARK_UPDATE_URL)));
    uc.addView(secondaryBtn("查看公开源码", v -> {
      if (PUBLIC_REPO_URL.isEmpty()) toast("暂时打不开，请稍后再试");
      else openUrl(PUBLIC_REPO_URL);
    }));
    section("捐赠支持");
    LinearLayout dc = card();
    dc.addView(bodyText("零配置开箱一键使用。如果帮到你，欢迎捐赠支持继续维护。"));
    dc.addView(secondaryBtn("捐赠支持", v -> go("donate")));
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
        String name = "muse-zero-bridge-" + fileName;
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
        String latest = quarkLatestApkVersion();
        if (latest == null)
          result = "夸克里暂无更新包，当前 v" + Caps.VERSION + "。";
        else if (compareVersion(latest, Caps.VERSION) > 0)
          result = "有新版 v" + latest + "（当前 v" + Caps.VERSION
              + "），点「夸克网盘下载更新」下载安装。";
        else
          result = "已是最新版 v" + Caps.VERSION + "（夸克最新 v" + latest + "）。";
      } catch (Exception e) {
        result = "检查失败，可点「夸克网盘下载更新」手动看。";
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
      rc.addView(secondaryBtn("一键复制新版提示词", v -> {
        boolean ok = copyTextVerified("muse-bridge-pair",
            regenPromptText);
        toastLong(ok ? "已复制新版提示词，旧的已失效"
            : "复制没成功，再点一次");
      }));
    rc.addView(secondaryBtn("复制新中继提示词", v -> {
      java.util.List<String> fronts = AppRelay.frontUrls();
      if (fronts.isEmpty()) { toast("正在连接，稍等几秒再复制"); return; }
      copyText("新中继提示词",
          Store.relayResumePrompt(cm, fronts, Store.roomId(this),
              AppRelay.distMetaYaml()),
          "已复制，整段发给这个 Muse");
    }));
    section("解绑");
    LinearLayout dc = card();
    dc.addView(bodyText("解绑后，这个 Muse 不能再连这台手机。"));
    dc.addView(dangerBtn("断开 / 解绑这个 Muse", v -> {
      Store.revokeClient(this, cid);
      if (Store.clients(this).length() == 0)
        Store.setPairState(this, "idle", 0, "");
      Store.audit(this, "已停止并撤销一个会话");
      BridgeService.refreshNotification(this);
      toast("已解绑");
      go("home");
    }));
  }

  // ---------- Mode pages: one mode per page ----------
  void nextStep(String note) {
    section("配对");
    LinearLayout c = card();
    c.addView(bodyText(note));
    autoRelayTv = noteText(c, autoRelayText.isEmpty()
        ? "打开本页会自动检测连接…" : autoRelayText, C_PRIMARY, true);
    final String mode = Store.selectedMode(this);
    boolean started = mode.equals(Store.pairStartedMode(this));
    c.addView(primaryBtn(started ? "继续配对" : "开始配对", v -> {
      Store.setPairStartedMode(this, mode);
      go("pairflow");
    }));
  }
  void buildModeNoroot() {
    header("免 root 版", "开启三项权限，再开始配对。", true);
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
    if ("not_installed".equals(szState))
      a.addView(primaryBtn("下载安装 Shizuku", v -> openShizukuInstall()));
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
          toastLong("授权请求没发出去，打开 Shizuku 手动授权 Muse Bridge");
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
        "1 逐项开通上面四行\n"
        + "2 Shizuku 里选无线调试配对并激活\n"
        + "3 在 Shizuku 授权 Muse Bridge\n"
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
    n.addView(bullet("点上面一行，在弹窗里允许 Muse Bridge"));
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
    autoRelayTv = noteText(c, autoRelayText.isEmpty()
        ? "打开本页会自动检测连接…" : autoRelayText, C_PRIMARY, true);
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
    Bitmap qr = pairJson.isEmpty() ? null : qrBitmap(pairJson, dp(200));
    if (qr != null) {
      ImageView iv = new ImageView(this);
      iv.setImageBitmap(qr);
      LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(dp(200), dp(200));
      lp.gravity = Gravity.CENTER_HORIZONTAL;
      lp.setMargins(0, dp(14), 0, dp(6));
      iv.setLayoutParams(lp);
      iv.setBackground(cardBg(0xFFFFFFFF));
      iv.setPadding(dp(10), dp(10), dp(10), dp(10));
      c.addView(iv);
    }
    if (!pairText.isEmpty()) {
      c.addView(primaryBtn("一键复制整段配对提示词（发给 Muse）", v ->
          copyText("muse-bridge-pair", pairText,
              "已复制整段，粘贴给你的 Muse")));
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
        + "装好并确认能用之前，先别卸载本 App。"));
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
  void buildPanel() {
    header("面板", null, false);
    addRerouteCard();
    addRelayCard();
    addKeepAliveCard();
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
}
