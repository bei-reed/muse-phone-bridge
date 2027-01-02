<div align="center">

# Muse Phone Bridge

**免 root 先上手：让 Muse 远程使用你的安卓手机。**
**Start no-root: let Muse use your Android phone remotely.**

零配置一键配对 · 已开源（GPL-3.0）· 当前版本 v1.9.51
Zero-config one-tap pairing · Open source (GPL-3.0) · v1.9.51

[![Platform](https://img.shields.io/badge/platform-Android-3DDC84?logo=android&logoColor=white)](https://github.com/bei-reed/muse-phone-bridge)
[![Modes](https://img.shields.io/badge/modes-No--root%20%7C%20ADB%20%7C%20Root-blue)](https://github.com/bei-reed/muse-phone-bridge)
[![License](https://img.shields.io/badge/license-GPL--3.0-green)](https://www.gnu.org/licenses/gpl-3.0)
[![Version](https://img.shields.io/badge/app-v1.9.51-orange)](https://github.com/bei-reed/muse-phone-bridge/releases)

[中文](#中文) · [English](#english) · [下载 / Download](https://github.com/bei-reed/muse-phone-bridge/releases) · [夸克网盘](https://pan.quark.cn/s/096c3035370d)

**觉得有用，欢迎点个 Star ⭐ 支持继续维护。**

</div>

---

## 中文

### 先看演示：三步配对（约一分钟）

```text
1. 打开 App 选「免 root」  →  按引导开通无障碍 + 通知使用权
2. 点「生成配对提示词」    →  整段发给你的 Muse
3. Muse 报六位核对码      →  和手机一致时点「允许」，连接完成
```

不用 root、不用部署服务器、不用注册账号。配对后 Muse 能读界面、点击、滑动、截图、感知通知；以后想升 ADB / root，不用重新配对。

<p align="center">
  <img src="docs/assets/01-home-pair.jpg" width="260" alt="首页与配对">
  <img src="docs/assets/02-panel.jpg" width="260" alt="状态面板">
  <img src="docs/assets/05-island-vd.jpg" width="260" alt="超级岛与虚拟屏">
</p>

<p align="center"><sub>首页配对 · 状态面板 · 超级岛与虚拟屏</sub></p>

### 三种模式：免 root 先行

App 是大门：自动生成中继和一步配对提示词，你把提示词整段发给 Muse，手机上核对六位码点允许，完成。不用部署服务器、不用注册账号、不用改配置文件。

| 模式 | Muse 能做什么 | 你需要准备 |
|---|---|---|
| **免 root 版** | 读界面、点击、滑动、截图、通知感知 | 开通无障碍 + 通知使用权 |
| **ADB 版** | 以上全部 + 约 39 个结构化 ADB 操作：应用管理、设置、诊断、文件；一键配好权限；Shizuku 后台助手、不开无障碍读界面、App 内虚拟屏 | 运行 Shizuku 并授权本应用 |
| **root 版** | 以上全部 + root shell 与完整桥模块 | 手机已 root 并授权本应用 |

- **一个 Muse，掌控你所有安卓设备**——每台只需安装桥 App 配对一次，按设备名随时切换指挥，备用机、平板、家人手机都能管。
- **Gemini 一键接入（v1.9.51）**——发现与模板新增 Gemini 卡：三步拿密钥（走 Secure Vault、不进聊天），复制提示词让 Muse 装官方 gemini-api-cli 与 gemini-skills 技能并验活。
- **一键升档**——先免 root 上手，以后升 ADB/root 不用重新配对；由你选，不静默升权。
- **ADB 档补满（v1.9.46）**——结构化操作代替只有裸 shell，一键配好权限（授权/无障碍/通知/电池白名单），Shizuku 后台助手常驻，不开无障碍也能读界面注入，App 内虚拟屏后台跑应用；能力状态逐项如实显示。
- **中继自愈**——多条前门保活、自动检测切换，中继失效一键复制恢复提示词。
- **三档都能改道**——免 root 用 App VPN 服务只圈 Muse，root 在模块层改道。
- 后台保活拉满、App 内检查更新、两底栏 Miuix 界面大白话状态。

### 快速开始（约一分钟）

1. 打开 App，在「配对」页选模式，按引导开通授权。
2. 点「生成配对提示词」，整段发给你的 Muse。
3. Muse 报出六位核对码，和手机一致时点「允许」。连接完成。

### 下载与更新

- **最新版 v1.9.51（GitHub）：** https://github.com/bei-reed/muse-phone-bridge/releases
- **夸克网盘（国内推荐）：** https://pan.quark.cn/s/096c3035370d
- 也可以在 App 首页点「检查更新」。

### 进阶：root 桥模块（可选）

仅需安装这一个模块，**Muse 即可远程控制你的手机**；搭配 bot（[微信 bot](https://github.com/bei-reed/wechat-ilink-muse-bridge/tree/clean-config-20261231)）使用，随时随地在聊天中下达指令。root 档把完整的 **phonebridge 桥模块**（Magisk / KernelSU / SukiSU）直接内置在 App 里，刷入、热加载、配置全由你的 Muse 完成；模块桥一通，App 本身就可以关闭甚至卸载。

<p align="center">
  <img src="docs/assets/03-mode-root.jpg" width="260" alt="root 模式">
  <img src="docs/assets/04-module-panel.jpg" width="260" alt="桥模块面板">
</p>

<p align="center"><sub>root 模式 · 桥模块面板</sub></p>

**🌐 改道直连——Muse 免代理运行**
- 不用开 clash、不用装代理 App、不用维护订阅和规则，Muse 直接就能用，没有代理要保活。
- 只捕获 Muse 自己的流量（FCM 推送可选），其他 App 完全不受影响；不捕获 GPT / Google，不做全机 VPN 接管。
- CF 别名第一、TL 并行探活、连败负缓存回退；FCM 走 IPv6 直连 → IPv4 → TL，不踢已建立的推送长连接。
- 与 clash 共存：不依赖 clash 核心，只有桥自己的腿都用不了时才落 clash 兜底。

**🔀 三条连接腿，自动切换**
- **CF 腿（Cloudflare）**——relay Worker + 别名域名改道，首字节快，加密信封传输。
- **TL 腿（Tailscale）**——经 tailnet 直连手机守护进程：全指令集、文件流、事件实时订阅。
- **日历腿（免中转）**——指令以加密日历分片往返，零第三方服务器、零账号，最后兜底；重试复用同一消息 id，指令至多执行一次。
- 三条腿竞速自动切换，任意一条配好即可用，其余后补；全部配置一个真源文件，Muse 一条幂等命令配好。

**📱 给 Muse 的完整手机控制**
- root shell 执行、批量命令与宏、权限分级，敏感操作手机端确认。
- 无障碍元素树、点击 / 滑动 / 输入文字、截图。
- **虚拟屏**——在后台虚拟屏运行和操作 App，不打扰真实屏幕；状态同步超级岛，不自动弹预览。
- 文件推送/拉取：分片、断点续传、MD5 校验；大文件优先 CF 腿、失败自动回退。
- 剪贴板助手、通知感知、信箱/协调事件秒级唤醒。

**🏝️ 超级岛与审批**
- 工作中 / 卡住 / 完成动态图标上岛，大窗三按钮（暂停 / 停止 / 最小化回岛）。
- 审批请求上超级岛，真 **允许 / 永久允许 / 拒绝** 按钮；支付与凭据卡不绕过。

**🛡️ 面板与自维护**
- Miuix 风格面板，状态卡读真值，10 项健康检查；流量开关只剩 FCM 一个。
- 开机自启、守护进程最高优先级保活（nice −10、防杀）、日志轮转与清理。
- 守卫：CA 证书槽位、可选 hosts 同步。
- 干净包：不带任何个人域名、账号或烘焙密钥，secret 设备本地生成，三腿状态不假绿。

### 捐赠支持

欢迎在 App 首页底部「捐赠支持」里打赏（支付宝 / 微信赞赏码已内置，点击跳转付款，长按保存）。感谢支持！

### 源码

源码在本仓库（app/、relay/、skill/、docs/、tests/、tools/）；构建说明见 docs/SOURCE-BUILD.md。root 桥模块（phonebridge 1.2.105-clean）文本源码在 [module/](module/)，含脚本、配置模板、CF relay 与 Muse 侧客户端，二进制随 App 内置完整包分发，见 module/README.md。

### 许可证

GPL-3.0。自由使用、修改和分发；衍生作品须以相同许可开源，不得闭源商用。

---

## English

### Demo first: pair in three steps (about a minute)

```text
1. Open the app, pick "No-root"  ->  grant accessibility + notification access
2. Tap "Generate pairing prompt" ->  send the whole prompt to your Muse
3. Muse replies a 6-digit code  ->  tap "Allow" if it matches your phone
```

No root, no servers, no accounts. After pairing Muse can read the screen, tap, swipe, screenshot and sense notifications; upgrade to ADB / root later without re-pairing.

<p align="center">
  <img src="docs/assets/01-home-pair.jpg" width="260" alt="Home and pairing">
  <img src="docs/assets/02-panel.jpg" width="260" alt="Status panel">
  <img src="docs/assets/05-island-vd.jpg" width="260" alt="Dynamic Island and virtual display">
</p>

<p align="center"><sub>Home &amp; pairing · Status panel · Dynamic Island &amp; virtual display</sub></p>

### Three modes: start no-root

The app is the front door: it generates the relay and a one-step pairing prompt, you send the prompt to your Muse, confirm the six-digit code on the phone, done. No servers, no accounts, no config files.

| Mode | What Muse can do | What you need |
|---|---|---|
| **No-root** | Read the screen, tap, swipe, screenshot, sense notifications | Accessibility + notification access |
| **ADB** | Above + structured ADB ops (~39): app management, settings, diagnostics, files; one-tap bootstrap; Shizuku UserService helper, UiAutomation without accessibility, in-app virtual display | Shizuku running + authorize this app |
| **Root** | Above + root shell and the full bridge module | Rooted phone, authorize this app |

- **One Muse for all your Android devices** — install the bridge app and pair once per device, then switch by device name anytime: spare phones, tablets and family phones included.
- **Gemini one-tap setup (v1.9.51)** — a new Gemini card under Discover & templates: get a key in three steps (via Secure Vault, never pasted in chat), then send one prompt and Muse installs the official gemini-api-cli and gemini-skills and verifies it live.
- **One-tap upgrade** — start no-root, upgrade to ADB/root later without re-pairing; you choose, nothing is silently escalated.
- **ADB tier, filled in (v1.9.46)** — structured ops instead of raw shell only, one-tap bootstrap (permissions, accessibility, notification access, battery whitelist), a resident Shizuku UserService helper, UiAutomation screen reading/injection without enabling accessibility, and an in-app virtual display. Capability status is reported truthfully per item.
- **Self-healing relay** — multiple front doors, health checks, automatic switching, one-tap recovery prompt if a relay dies.
- Background keepalive, in-app update check, clean two-tab Miuix UI with plain-language status.

### Quick start (about a minute)

1. Open the app, pick a mode on the **Pairing** tab, grant the guided permissions.
2. Tap **Generate pairing prompt** and send the whole prompt to your Muse.
3. Muse replies with a six-digit code — if it matches your phone, tap **Allow**. Connected.

### Download & updates

- **Latest release v1.9.51 (GitHub):** https://github.com/bei-reed/muse-phone-bridge/releases
- **Quark Drive (recommended in China):** https://pan.quark.cn/s/096c3035370d
- Or tap **Check for updates** in the app.

### Advanced: the root bridge module (optional)

Install just this one module, and **Muse can operate your phone remotely** — pair it with a bot ([WeChat bot](https://github.com/bei-reed/wechat-ilink-muse-bridge/tree/clean-config-20261231)) and give commands from chat, anytime and anywhere. The root tier ships the complete **phonebridge module** (Magisk / KernelSU / SukiSU) inside the app; your Muse flashes, hot-loads and configures it, and once the module bridge is up, the app itself can be closed or uninstalled.

<p align="center">
  <img src="docs/assets/03-mode-root.jpg" width="260" alt="Root mode">
  <img src="docs/assets/04-module-panel.jpg" width="260" alt="Bridge module panel">
</p>

<p align="center"><sub>Root mode · Bridge module panel</sub></p>

**🔀 Three connection legs, automatic failover**
- **CF leg (Cloudflare)** — relay Worker; fast first byte, encrypted envelope.
- **TL leg (Tailscale)** — direct tailnet connection to the phone daemon: full command set, file streaming, live event subscription.
- **Calendar leg (no relay)** — commands travel as encrypted calendar shards; zero third-party server, zero account, last-resort fallback. Retries reuse the same message id, so a command executes at most once.
- Legs race and fail over automatically; any one leg configured is enough to start, the rest can be added later. One config file, one idempotent command your Muse runs for you.

**📱 Full phone control for Muse**
- Root shell, batch commands and macros, permission tiers with on-phone confirmation for sensitive operations.
- Accessibility element tree, tap / swipe / text input, screenshots.
- **Virtual display** — run and operate apps on a background screen without disturbing the real one; status syncs to the Dynamic Island, no preview pops up unless you ask.
- File push/pull with chunking, resume and MD5 verification; large files prefer the CF leg and fall back automatically.
- Clipboard helper, notification sensing, mailbox / coordination events with near-instant wake-up.

**🏝️ Dynamic Island & approvals**
- Working / stuck / done states with dynamic icons; big-window controls (pause / stop / minimize back to island).
- Approvals surface on the island with real **Allow / Always allow / Deny** buttons — payment and credential cards are never bypassed.

**🛡️ Panel & self-maintenance**
- Miuix-style panel with true-value status cards and a 10-item health check; the only traffic switch left is FCM.
- Boot self-start, top-priority daemon keepalive (nice −10, anti-kill), log rotation and housekeeping.
- Guards: CA certificate slot, optional hosts sync.
- Clean package: no personal domains, accounts or baked-in secrets; secrets are generated on-device, leg status never fakes green.

### Donate

Support development from the **Donate** entry at the bottom of the app's home page (Alipay / WeChat codes built in — tap to pay, long-press to save). Thank you!

### Source code

Source is in this repository (app/, relay/, skill/, docs/, tests/, tools/); see docs/SOURCE-BUILD.md for building. The root bridge module (phonebridge 1.2.105-clean) text source is in [module/](module/) — scripts, config template, CF relay and the Muse-side client; binaries ship with the complete module package built into the app, see module/README.md.

### License

GPL-3.0. Free to use, modify and distribute; derivative works must be open-sourced under the same license — no closed-source commercial use.
