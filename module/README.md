# phonebridge 桥模块源码（1.2.105-clean）

这是 Muse Phone Bridge root 档内置的 phonebridge 桥模块（Magisk / KernelSU / SukiSU）的文本源码，与 App 内置的 `phonebridge-v1.2.105-clean.zip` 同版。

## 目录

- `*.sh`：模块脚本（开机服务、改道守卫、配置、保活、卸载等）
- `pb-configure.sh`：单一真源配置入口，配置说明见 `README-CONFIGURE.md`
- `config/bridge.conf.example`：配置模板（空占位，密钥由本地生成）
- `cf-relay/`：Cloudflare relay Worker 与别名反代 Worker
- `client/`：Muse 侧客户端 `pbc.py` / `pbz.py` / `pbagent.py` 与配置示例
- `webroot/index.html`：模块面板页面
- `module.prop`：模块元信息

## 二进制说明

以下二进制不进仓库（体积与平台原因），随完整模块包分发，App 内置包里有：

- `pbdaemon`、`pbroute`（arm64 Go 二进制）
- `tailscale/tailscale`、`tailscale/tailscaled`（Tailscale 官方二进制）
- `vdhelper.dex`、`cliphelper.dex`、`aura-notify.apk`、`avatar.jpg`

完整包获取：安装 Muse Phone Bridge App，root 档配对时自动刷入内置模块；或见仓库 Releases。

## 配置

刷入重启后运行 `pb-configure.sh` 配置三条腿（CF / TL / 日历），详见 `README-CONFIGURE.md`。不要把密钥写进模块目录，运行时配置在 `/data/adb/phonebridge/bridge.conf`（0600）。

## 许可证

GPL-3.0，与仓库一致。
