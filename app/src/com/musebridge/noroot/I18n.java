package com.musebridge.noroot;
import android.content.*;
import java.util.*;

/** Auto zh/en (v1.9.47): follows system language by default
 *  (Chinese system -> Chinese, otherwise English), manual override
 *  in panel. Only user-visible copy is translated; pairing prompt /
 *  protocol language is unchanged. Exact-match dictionary applied
 *  at the tv()/button helpers; unknown strings fall back as-is. */
public class I18n {
  static final String PREF = "ui_lang"; // auto|zh|en
  public static String mode(Context c) {
    return c.getSharedPreferences("bridge", 0).getString(PREF, "auto");
  }
  public static void setMode(Context c, String m) {
    c.getSharedPreferences("bridge", 0).edit().putString(PREF, m).apply();
  }
  public static boolean en(Context c) {
    String m = mode(c);
    if ("en".equals(m)) return true;
    if ("zh".equals(m)) return false;
    String lang = Locale.getDefault().getLanguage();
    return lang == null || !lang.startsWith("zh");
  }
  static final Map<String, String> EN = new HashMap<>();
  static void p(String zh, String en) { EN.put(zh, en); }
  static {
    p("配对", "Pair"); p("面板", "Panel"); p("已开启", "On");
    p("未开启", "Off"); p("中继", "Relay"); p("切换中继", "Switch relay");
    p("检测中继", "Check relay"); p("手动切换中继", "Switch relay");
    p("立即检测中继", "Check relay now"); p("选择模式", "Choose mode");
    p("新增配对 · 选择模式", "New pairing · Choose mode");
    p("中继链接", "Relay link"); p("连接管理", "Connection");
    p("连接", "Connection"); p("暂停连接", "Pause");
    p("恢复连接", "Resume"); p("重新连接", "Reconnect");
    p("检查连接", "Check connection"); p("状态", "Status");
    p("设备", "Device"); p("版本", "Version"); p("刷新", "Refresh");
    p("断开全部连接", "Disconnect all"); p("升档", "Upgrade");
    p("一键升档", "One-tap upgrade"); p("开始配对", "Start pairing");
    p("继续配对", "Continue pairing"); p("改道直连", "Direct reroute");
    p("桥模块", "Bridge module"); p("生成配对提示词", "Generate pairing text");
    p("复制新中继提示词", "Copy new relay text");
    p("重新生成中继链接并复制", "Regenerate relay link and copy");
    p("复制并打开 Muse", "Copy and open Muse");
    p("查看配对提示词  ▸", "View pairing text  ▸");
    p("配对提示词  ▾", "Pairing text  ▾");
    p("连不上？一键诊断", "Not connecting? One-tap check");
    p("语言", "Language"); p("跟随系统", "Follow system");
    p("中文", "Chinese"); p("英文", "English");
    p("其他 AI 连接（MCP）", "Other AI access (MCP)");
    p("稳定通道", "Stable channel");
    p("已暂停连接，点恢复连接继续", "Paused. Tap Resume to continue.");
    p("正在恢复连接", "Resuming…"); p("正在重新连接", "Reconnecting…");
    p("已断开全部连接", "Disconnected all");
    p("检查中…", "Checking…"); p("连接正常。", "Connected.");
    p("暂时连不上。", "Not connected right now.");
    p("你和 Muse 之间的指令是加密的，中间看不到内容。",
      "Commands between you and Muse are encrypted.");
    p("检测中…", "Checking…"); p("等待授权…", "Waiting for approval…");
    p("升档中…", "Upgrading…"); p("‹  返回", "‹  Back");
    p("状态总览", "Overview");
    p("还没配对", "Not paired yet");
    p("后台保活", "Background keep-alive");
    p("电池白名单已开", "Battery whitelist on");
    p("电池白名单未开（面板里去开）", "Battery whitelist off (Panel)");
    p("当前模式", "Current mode");
    p("已关闭（面板里可开）", "Off (Panel to enable)");
    p("运行中，只影响 Muse", "Running, Muse only");
    p("选择模式", "Choose mode");
    p("免 root 版 · 最省事", "No-root · easiest");
    p("ADB 版 · 能力更全", "ADB · more capable");
    p("root 版 · 能力最全", "Root · most capable");
    p("读界面、点击、滑动、输入、截图、通知感知、改道直连", "Screen, tap, swipe, type, screenshot, notifications, reroute");
    p("需要：开无障碍和通知监听，不用电脑", "Needs: accessibility + notification access, no PC");
    p("免 root 全部 + 应用管理、设置、文件、后台虚拟屏", "All no-root + apps, settings, files, virtual display");
    p("需要：Shizuku 已激活并授权本应用", "Needs: Shizuku active and authorized");
    p("以上全部 + 完整桥模块、超级岛审批、脱离本 App 运行", "All above + bridge module, island approval, runs without app");
    p("需要：手机已 root 并授权本应用", "Needs: rooted phone, app authorized");
    p("中继链接", "Relay link");
    p("发现与模板", "Discover & templates");
    p("Gemini 一键接入", "Gemini one-tap setup");
    p("让 Muse 用上 Gemini 生成文字图片视频", "Let Muse use Gemini for text, images and video");
    p("技能与连接器推荐", "Skills & connectors");
    p("现成玩法，点开复制就能让 Muse 开通", "Ready-made setups, copy to enable");
    p("文件快传", "File transfer");
    p("选手机里的文件，发给 Muse 处理", "Pick a phone file for Muse");
    p("微信 bot", "WeChat bot");
    p("在微信里发消息指挥 Muse", "Command Muse from WeChat");
    p("更新与源码", "Updates & source");
    p("检查更新", "Check for updates");
    p("下载并安装更新", "Download & install update");
    p("夸克网盘下载更新（备用）", "Quark download (backup)");
    p("查看公开源码", "View source");
    p("捐赠支持", "Donate");
    p("已暂停", "Paused");
    p("恢复连接", "Resume");
    p("正在恢复连接", "Resuming…");
    p("中继和后台已全部暂停，Muse 现在连不上这台手机。配对还在，点下面恢复就能继续用，不用重新配对。", "Relay and background are paused; Muse cannot reach this phone. Pairing is kept — resume to continue.");
    p("零配置一键使用 · 选模式，生成提示词发给 Muse。", "Zero-config · pick a mode, send the pairing text to Muse.");
    p("总开关", "Master switch");
    p("连接总开关", "Connection master switch");
    p("已暂停全部连接和后台", "All connections paused");
    p("运行中", "Running");
    p("已暂停：中继、后台、其他 AI 连接、改道直连全停，App 静默。配对保留，打开自动恢复。", "Paused: relay, background, other-AI access and reroute all stop. Pairing kept.");
    p("打开时正常连接。关掉会暂停所有中继和后台，配对保留，随时打开恢复。", "On: connected. Off pauses everything; pairing kept, resume anytime.");
    p("我的设备", "My devices");
    p("本机状态", "This phone");
    p("给这台手机起个名字", "Name this phone");
    p("保存本机名字", "Save phone name");
    p("名字不能为空", "Name cannot be empty");
    p("改名不用重新配对。名字会一直记在这台手机上，", "Renaming needs no re-pairing. The name stays on this phone,");
    p("重启也不会丢。", "even after reboot.");
    p("去配对", "Pair now");
    p("在线", "Online");
    p("离线", "Offline");
    p("最后在线", "Last online");
    p("解绑", "Unbind");
    p("解绑这个 Muse？", "Unbind this Muse?");
    p("取消", "Cancel");
    p("已解绑", "Unbound");
    p("连不上？一键诊断", "Not connecting? One-tap check");
    p("红的点下去直接去修，绿的表示正常。", "Tap a red row to fix it; green is fine.");
    p("正常，Muse 能连上", "OK, Muse can connect");
    p("去修复", "Fix");
    p("去开启", "Enable");
    p("去确认", "Check");
    p("正常", "OK");
    p("通知权限", "Notification permission");
    p("已允许，配对码和提醒能弹出", "Allowed; pairing codes can pop up");
    p("未允许，配对码可能不弹，点此允许", "Not allowed; tap to allow");
    p("通知监听", "Notification access");
    p("已开启", "On");
    p("未开启", "Off");
    p("未开启，Muse 看不到通知，点此去开启", "Off; Muse cannot see notifications, tap to enable");
    p("无障碍", "Accessibility");
    p("未开启，免 root 版读界面需要它，点此去开启", "Off; no-root mode needs it, tap to enable");
    p("电池白名单", "Battery whitelist");
    p("已加入，不容易被关掉", "Added; less likely to be killed");
    p("未加入，后台容易被系统关掉，点此加入", "Not added; tap to add");
    p("自启动", "Autostart");
    p("系统不让 App 查这一项，点此去确认已打开", "Android hides this; tap to confirm it is on");
    p("后台运行", "Background running");
    p("省电策略建议选无限制，点此去确认", "Set battery policy to unrestricted; tap to confirm");
    p("重新检测", "Check again");
    p("正在重新检测…", "Checking again…");
    p("已重新检测", "Checked again");
    p("一键复制诊断信息", "Copy diagnostics");
    p("诊断信息已复制，可发给 Muse 看", "Diagnostics copied");
    p("自动化", "Automations");
    p("通知触发", "On notification");
    p("提醒我", "Notify me");
    p("已停用这条自动化", "Automation disabled");
    p("已启用这条自动化", "Automation enabled");
    p("复制创建提示词并打开 Muse", "Copy setup text & open Muse");
    p("还没有自动化。让 Muse 帮你建：比如某个应用来通知时提醒你，或每天固定时间打开某个应用。建好后手机自己执行，不用 Muse 在线。", "No automations yet. Ask Muse to create one; the phone runs it locally.");
    p("让其他 AI 用令牌连接。银行和支付应用始终拦截。", "Let other AIs connect with a token. Banking/payment apps always blocked.");
    p("MCP 服务", "MCP service");
    p("默认关闭", "Off by default");
    p("连接地址", "Endpoint");
    p("令牌", "Token");
    p("一键复制连接配置", "Copy connection config");
    p("连接配置已复制，粘到其他 AI 的设置里", "Config copied; paste it into the other AI");
    p("换一个令牌（旧的立即失效）", "Rotate token (old one dies now)");
    p("令牌已换新，重新复制连接配置给其他 AI", "Token rotated; copy the config again");
    p("会话", "Session");
    p("息屏自动关闭", "Screen off closes it");
    p("还没连上 Wi-Fi，其他 AI 暂时找不到这台手机。", "No Wi-Fi yet; other AIs cannot find this phone.");
    p("复制没成功，再点一次", "Copy failed, tap again");
    p("可选，不配也能正常配对。配上你自己的固定地址后，", "Optional; pairing works without it. With your own fixed address,");
    p("手机会连上去守着，通了才优先走它；没通不会假装通了。", "the phone stays connected to it and prefers it only when live.");
    p("三种模式都能配。", "Works in all three modes.");
    p("Cloudflare 地址（https://xxx.pages.dev）", "Cloudflare address (https://xxx.pages.dev)");
    p("Tailscale 地址（http://100.x.x.x:18767）", "Tailscale address (http://100.x.x.x:18767)");
    p("已连通，优先走这个", "Connected, preferred");
    p("连不上，正在重试", "Unreachable, retrying");
    p("正在连接…", "Connecting…");
    p("免费备用连接", "Free fallback");
    p("已接通，随机连接全断时用它", "Connected; used if random fronts all die");
    p("正在尝试接通…", "Trying to connect…");
    p("待命，随机连接全断时自动启用", "Standby; auto-used if random fronts all die");
    p("保存并检测", "Save & check");
    p("Cloudflare 怎么配", "How to set up Cloudflare");
    p("Tailscale 怎么配", "How to set up Tailscale");
    p("打开 Cloudflare（用你自己的账号）", "Open Cloudflare (your account)");
    p("打开 Tailscale（用你自己的账号）", "Open Tailscale (your account)");
    p("还没填写，先看下面任意一份指引配好再填。", "Nothing filled yet; follow a guide below first.");
    p("选文件", "Pick a file");
    p("选择文件", "Choose file");
    p("已准备好", "Ready");
    p("文件会先放到本应用的下载文件夹里，", "The file goes into this app's download folder,");
    p("再复制一句话发给 Muse，它就能来取。", "then copy one line to Muse and it can fetch it.");
    p("复制发送提示词并打开 Muse", "Copy send text & open Muse");
    p("分享这个文件", "Share this file");
    p("说明", "Notes");
    p("大文件取走要一点时间，等 Muse 回话", "Large files take a while; wait for Muse");
    p("文件只放在这台手机里，不会自动上传", "The file stays on this phone; no auto-upload");
    p("正在准备文件…", "Preparing file…");
    p("文件已准备好，点下面发给 Muse", "File ready; send it below");
    p("文件没准备好，换一个再试", "File not ready; try another");
    p("打不开文件选择，换个文件管理器再试", "Cannot open file picker");
    p("分享没打开，再点一次", "Share failed, tap again");
    p("连接正常", "Connected");
    p("正在恢复连接，稍等一下…", "Reconnecting…");
    p("正在连接，稍等几秒…", "Connecting…");
    p("检测中…", "Checking…");
    p("已生成，复制整段发给 Muse", "Generated; copy the whole text to Muse");
    p("生成失败，可重试", "Generation failed; retry");
    p("正在生成配对提示词…", "Generating pairing text…");
    p("已打开 Muse，粘贴发送即可", "Muse opened; paste and send");
    p("提示词已复制。没打开 Muse，请手动打开 Muse 粘贴发送", "Copied. Open Muse manually and paste.");
    p("已改名", "Renamed");
    p("保存名字", "Save name");
    p("给这个 Muse 改个名字", "Rename this Muse");
    p("已开通", "Enabled");
    p("连接恢复", "Connection recovery");
    p("复制新中继提示词并打开 Muse", "Copy new relay text & open Muse");
    p("正在连接，稍等几秒再复制", "Connecting; copy in a few seconds");
    p("详情", "Details");
    p("推荐", "Recommended");
    p("复制开通提示词并打开 Muse", "Copy setup text & open Muse");
    p("桥模块", "Bridge module");
    p("刷新状态", "Refresh status");
    p("正在查看状态…", "Checking status…");
    p("后台保活", "Background keep-alive");
    p("连接管理", "Connection");
    p("暂停连接", "Pause");
    p("已暂停连接，点恢复连接继续", "Paused. Tap Resume to continue.");
    p("重新连接", "Reconnect");
    p("正在重新连接", "Reconnecting…");
    p("检查连接", "Check connection");
    p("连接正常。", "Connected.");
    p("暂时连不上。", "Not connected right now.");
    p("设备", "Device");
    p("版本", "Version");
    p("断开全部连接", "Disconnect all");
    p("已断开全部连接", "Disconnected all");
    p("刷新", "Refresh");
    p("语言", "Language");
    p("跟随系统", "Follow system");
    p("中文", "Chinese");
    p("英文", "English");
    p("正在下载，等它完成", "Downloading; please wait");
    p("正在找最新版…", "Finding latest version…");
    p("打不开安装页面，请再点一次下载", "Cannot open installer; tap download again");
    p("先允许本应用安装应用，允许后回来再点一次下载", "Allow installs first, then tap download again");
    p("暂时打不开，请稍后再试", "Cannot open right now");
    p("零配置开箱一键使用。如果帮到你，欢迎捐赠支持继续维护。", "Zero-config. Donations welcome if it helps.");

  }
  public static String tr(Context c, String s) {
    if (s == null || !en(c)) return s;
    String v = EN.get(s);
    if (v != null) return v;
    // Dynamic strings built by concatenation: translate a known
    // Chinese prefix and keep the dynamic tail as-is.
    for (Map.Entry<String, String> e : EN.entrySet()) {
      String k = e.getKey();
      if (k.length() >= 4 && s.startsWith(k))
        return e.getValue() + s.substring(k.length());
    }
    return s;
  }
}
