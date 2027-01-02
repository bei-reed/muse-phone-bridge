#!/usr/bin/env bash
# No-root edition (lite): same source, separate package
# com.musebridge.noroot.lite so it coexists with the full app,
# no built-in module zip (41 MB saved), only noroot+ADB tiers;
# the root entry becomes a download-full-version entry.
# Staging copy is patched with asserted replacements; the full
# source tree is never modified.
set -euo pipefail
cd "$(dirname "$0")"
S=build-lite/stage
rm -rf build-lite
mkdir -p "$S"
cp -r app libs tools skill docs relay "$S/"
cp README.md SECURITY.md PRIVACY.md LICENSE "$S/"

python3 - <<'PYEOF'
import pathlib, sys
S = pathlib.Path('build-lite/stage')
def patch(rel, pairs):
    p = S / rel
    t = p.read_text()
    for old, new in pairs:
        if old not in t:
            print(f'LITE PATCH FAIL {rel}: not found: {old[:80]}', file=sys.stderr)
            sys.exit(1)
        t = t.replace(old, new)
    p.write_text(t)

# Manifest: separate package + label + provider authorities.
patch('app/AndroidManifest.xml', [
    ('package="com.musebridge.noroot"',
     'package="com.musebridge.noroot.lite"'),
    ('android:label="Muse Phone Bridge"',
     'android:label="Muse Phone Bridge 免root版"'),
    ('android:authorities="com.musebridge.noroot.shizuku"',
     'android:authorities="com.musebridge.noroot.lite.shizuku"'),
    # Relative class names would resolve against the lite package;
    # Java classes keep the original package, so qualify them.
    ('android:name=".', 'android:name="com.musebridge.noroot.'),
    ('android:authorities="com.musebridge.noroot.files"',
     'android:authorities="com.musebridge.noroot.lite.files"'),
])

MA = 'app/src/com/musebridge/noroot/MainActivity.java'
patch(MA, [
    # Home mode list: root tier -> download-full entry.
    ('''        {"root", "root 版 · 能力最全",
         "以上全部 + 完整桥模块、超级岛审批、脱离本 App 运行",
         "需要：手机已 root 并授权本应用"}};''',
     '''        {"root", "root 完整版 · 下载",
         "本版是免 root 版，不含桥模块。需要 root 能力时下载完整版",
         "点此去下载（夸克网盘 / GitHub）"}};'''),
    # Root page -> download-full page (no pairing, no root request).
    ('''  void buildModeRoot() {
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
  }''',
     '''  void buildModeRoot() {
    header("root 完整版", "本版是免 root 版，不含桥模块。", true);
    section("下载完整版");
    LinearLayout c = card();
    c.addView(bodyText("完整版内置桥模块，root 后能力最全，"
        + "桥通了之后可以删除 App。完整版和本版可以同时装，"
        + "互不影响；装好完整版后在里面重新配对一次即可。"));
    c.addView(primaryBtn("夸克网盘下载完整版",
        v -> openUrl(QUARK_UPDATE_URL)));
    c.addView(secondaryBtn("GitHub 下载完整版",
        v -> openUrl("https://github.com/bei-reed/muse-phone-bridge/releases")));
    c.addView(secondaryBtn("复制下载链接", v -> {
      copyText("muse-bridge-full", QUARK_UPDATE_URL,
          "已复制夸克下载链接");
    }));
    section("说明");
    LinearLayout n = card();
    n.addView(bullet("不用 root 就继续用本版：免 root / ADB 两档都在"));
    n.addView(bullet("完整版文件名 muse-bridge-vX.Y.Z.apk，本版是 muse-bridge-noroot-vX.Y.Z.apk，别下错"));
  }'''),
    # Upgrade-to-root actions -> download page; wording to match.
    ('升到 root 版（推荐）', '下载 root 完整版（能力最全）'),
    ('请求 root 授权，升 root 版（推荐）', '下载 root 完整版（能力最全）'),
    ('改用 root 版（能力最全）', '下载 root 完整版（能力最全）'),
    ('"升到 root 版"', '"下载 root 完整版"'),
    ('root 已授权，可以直接升档。', '需要 root 能力时，下载完整版。'),
    ('ADB 已就绪；这台手机已 root，root 版能力更全，你选：',
     'ADB 已就绪可直接升档；需要 root 能力时下载完整版，你选：'),
    ('这台手机已 root，还没给本应用授权。',
     '需要 root 能力时，下载完整版（本版不含桥模块）。'),
    ('重新请求 root 授权', '下载 root 完整版'),
    # Panel module card -> download-full card.
    ('''    c.addView(bodyText("已内置在本 App 里。升到 root 版后，"
        + "告诉你的 Muse「装桥模块」，它会帮你装好。"
        + "桥通了之后可以删除本 App，其他配置以后通过桥来改和修复；"
        + "桥还没通之前先别删。"));''',
     '''    c.addView(bodyText("本版是免 root 版，不含桥模块。"
        + "需要 root 能力时下载完整版，完整版内置桥模块，"
        + "桥通了之后可以删除 App。两个版本可以同时装。"));
    c.addView(primaryBtn("下载 root 完整版", v -> go("root")));'''),
    # Update check must fetch the noroot asset, never the full one.
    ('name.equals("muse-bridge-v" + tag + ".apk")',
     'name.equals("muse-bridge-noroot-v" + tag + ".apk")'),
    ('java.util.regex.Pattern.compile("v?(\\\\d+\\\\.\\\\d+\\\\.\\\\d+)\\\\.apk$"',
     'java.util.regex.Pattern.compile("muse-bridge-noroot-v(\\\\d+\\\\.\\\\d+\\\\.\\\\d+)\\\\.apk$"'),
])

# chooseRoot(): whole body -> go to download page.
p = S / MA
t = p.read_text()
start = t.index('  void chooseRoot() {')
end = t.index('  void chooseAdb() {')
t = t[:start] + '  void chooseRoot() { go("root"); }\n' + t[end:]
# Module status thread in panel card: no builtin zip in lite.
t = t.replace('''    final TextView st = noteText(c, "正在查看状态…", C_SUMMARY, false);''',
              '''    final TextView st = noteText(c, "本版不含桥模块，完整版才有。", C_SUMMARY, false);''')
p.write_text(t)

# Store: root is not a selectable mode in lite; prompt says so.
patch('app/src/com/musebridge/noroot/Store.java', [
    ('''    return ("adb".equals(m) || "root".equals(m) || "noroot".equals(m))
        ? m : Shell.edition(c);''',
     '''    return ("adb".equals(m) || "noroot".equals(m))
        ? m : Shell.edition(c);'''),
    ('''  public static String normalizeMode(String m) {
    return ("adb".equals(m) || "root".equals(m)) ? m : "noroot";
  }''',
     '''  public static String normalizeMode(String m) {
    return "adb".equals(m) ? m : "noroot";
  }'''),
    ('''        + "      mode: " + m + "\\n"''',
     '''        + "      mode: " + m + "\\n"
        + "      app_edition: noroot_lite_no_builtin_module_root_tier_needs_full_app_download_from_quark_or_github_releases\\n"'''),
])

# Shell: edition never reports root in lite.
patch('app/src/com/musebridge/noroot/Shell.java', [
    ('''  public static String edition(Context c) {
    if (rootReadyCached()) return "root";''',
     '''  public static String edition(Context c) {'''),
])

# ModulePkg: honest not-in-this-edition answers, no fake builtin.
patch('app/src/com/musebridge/noroot/ModulePkg.java', [
    ('''  public static JSONObject status(Context c) throws Exception {
    JSONObject o = new JSONObject();''',
     '''  public static JSONObject status(Context c) throws Exception {
    JSONObject o = new JSONObject();
    o.put("state", "not_in_noroot_edition");
    o.put("note", "免 root 版不含桥模块；root 完整版才内置，"
        + "从夸克网盘或 GitHub Release 下载完整版。");
    if (true) return o;'''),
    ('''  public static JSONObject export(Context c) throws Exception {''',
     '''  public static JSONObject export(Context c) throws Exception {
    if (true) throw new IllegalStateException(
        "module_not_in_noroot_edition_download_full_app");'''),
])

# Distinct intent actions so lite/full never cross-talk.
for f in (S / 'app/src/com/musebridge/noroot').glob('*.java'):
    t = f.read_text()
    t2 = t.replace('"com.musebridge.noroot.', '"com.musebridge.noroot.lite.')
    # Helper class name in shell command must stay the real class.
    t2 = t2.replace('"com.musebridge.noroot.lite.HelperMain"',
                    '"com.musebridge.noroot.HelperMain"')
    t2 = t2.replace('"com.musebridge.noroot.lite.IHelperService"',
                    '"com.musebridge.noroot.IHelperService"')
    if t2 != t:
        f.write_text(t2)
print('LITE_PATCH_OK')
PYEOF

# Gates: lite must not claim builtin module / root pairing.
grep -q 'package="com.musebridge.noroot.lite"' "$S/app/AndroidManifest.xml" || { echo "LITE GATE FAIL package" >&2; exit 1; }
grep -rq '下载 root 完整版' "$S/app/src/" || { echo "LITE GATE FAIL download entry" >&2; exit 1; }
grep -rq '已开源（GPL-3.0）' "$S/app/src/" && grep -rq 'muse-bridge-noroot-v' "$S/app/src/" || { echo "LITE GATE FAIL update asset" >&2; exit 1; }
echo LITE_GATE_OK

export JAVA_HOME=$(ls -d ~/workspace/tools/jdk-17* | head -1)
export PATH=$JAVA_HOME/bin:$PATH
BT=$HOME/workspace/tools/android-sdk/build-tools/android-14
AJAR=$HOME/workspace/tools/android-sdk/platforms/android-34/android.jar
B=build-lite/build; mkdir -p $B/classes $B/gen
$BT/aapt2 compile --dir $S/app/res -o $B/res.zip
mkdir -p $B/assets/dist
cp $S/app/assets/donate.png $S/app/assets/donate-wechat.png $B/assets/
cp $S/tools/muse_client.mjs $S/skill/muse-bridge-noroot/SKILL.md $S/docs/PAIRING.md $S/docs/PROTOCOL.md $S/docs/DUAL-CHANNEL.md $S/README.md $S/SECURITY.md $S/PRIVACY.md $S/LICENSE $S/relay/deploy_own_cf.mjs $B/assets/dist/
# No module zip in lite assets -- that is the point.
$BT/aapt2 link -o $B/unsigned.apk -I $AJAR --manifest $S/app/AndroidManifest.xml $B/res.zip -A $B/assets --min-sdk-version 28 --target-sdk-version 34 --java $B/gen
find $S/app/src $B/gen -name '*.java' > $B/sources.txt
javac -encoding UTF-8 -cp $AJAR:libs/zxing-core-3.5.3.jar:libs/shizuku-api-13.1.5.jar:libs/jsch-0.2.9.jar -d $B/classes @$B/sources.txt
$BT/d8 --lib $AJAR --output $B $(find $B/classes -name '*.class') libs/zxing-core-3.5.3.jar libs/shizuku-api-13.1.5.jar libs/jsch-0.2.9.jar
(cd $B && zip -q unsigned.apk classes.dex)
$BT/zipalign -f 4 $B/unsigned.apk $B/aligned.apk
echo LITE_COMPILE_OK

KS_PASS="${MUSE_BRIDGE_KS_PASS:-}"
if [ -z "$KS_PASS" ]; then echo "请先设置环境变量 MUSE_BRIDGE_KS_PASS" >&2; exit 1; fi
KEY_PASS="${MUSE_BRIDGE_KEY_PASS:-$KS_PASS}"
$BT/apksigner sign --ks release.keystore --ks-pass "pass:$KS_PASS" --key-pass "pass:$KEY_PASS" --out muse-bridge-noroot-v1.9.51.apk $B/aligned.apk
$BT/apksigner verify --print-certs muse-bridge-noroot-v1.9.51.apk >/dev/null && echo LITE_SIGN_OK
$BT/aapt2 dump badging muse-bridge-noroot-v1.9.51.apk | head -3 || true
unzip -l muse-bridge-noroot-v1.9.51.apk | grep -i phonebridge && { echo "LITE GATE FAIL module zip inside" >&2; exit 1; } || echo LITE_NO_MODULE_OK
md5sum muse-bridge-noroot-v1.9.51.apk; ls -la muse-bridge-noroot-v1.9.51.apk
