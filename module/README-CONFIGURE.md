# phonebridge 配置说明（给 Muse 看）

刷入本模块并重启后，手机处于「待配置」状态：守护进程正常运行、
面板显示待配置，不会报错刷屏。一共三条腿：CF 直连、TL 直连、
日历免中转直连。配好任意一条即可用，其余可以后补；运行时
CF/TL 在前竞速，日历作免中转兜底（慢，但零第三方、零账号）。全部配置只有一个真源文件
`/data/adb/phonebridge/bridge.conf`（模板在模块
`config/bridge.conf.example`），不要手工改散落的运行时文件；
用模块自带的 `pb-configure.sh` 一条命令完成。

## 调用方式

通过 com.musebridge.noroot 的 root shell（或任意 root shell）执行：

```sh
sh /data/adb/modules/phonebridge/pb-configure.sh <子命令> [参数]
```

所有子命令在 stdout 输出一个 JSON 对象。配置类子命令幂等：
重复运行不会轮换已有 secret / 配对信息，只更新你传入的项，
并自动重启相关进程。secret 未传入时在设备本地自动生成。

## TL 通道（Tailscale，推荐先配这条）

准备：一个 Tailscale 账号。两种登录方式任选：

```sh
# 方式一：authkey 一步到位（在 Tailscale 管理后台生成 reusable/preauthorized key）
sh /data/adb/modules/phonebridge/pb-configure.sh tl --authkey tskey-auth-xxxx

# 方式二：无 authkey，输出里会带 login_url，让用户点一次授权
sh /data/adb/modules/phonebridge/pb-configure.sh tl
```

可选参数：

- `--hostname <名>` 手机在 tailnet 里的名字（默认 `phonebridge`）
- `--peer <host[:port]>` 对端出口 socks5 地址（例如你 VM 上经
  tailnet 可达的 socks5 出口，默认端口 18082）。不填则经本机
  tailscaled socks 直接出站（配合 exit node 使用）。
- `--serve-clash 1` 把 clash API 经 tailnet serve 出去（默认关）

配好后手机的 tailnet IP 在输出 JSON 的 `tl.ip` 里；VM 侧用这个
IP 连 18711 端口（direct token 用 `pairing` 子命令取）。

## CF 通道（Cloudflare Worker relay + 别名域名）

准备：一个 Cloudflare 账号；别名改道还需要一个托管在 CF 的域名。

1. 部署 relay Worker：把模块内 `cf-relay/worker.js` 部署为
   Worker（需要 Durable Object 绑定，类名 `Relay`），并给它设
   secret `PB_KEY`。先在手机上跑一次下面的命令拿到自动生成的
   `cf_key`，把同一个值设为 Worker 的 `PB_KEY`；或自己定一个
   key 用 `--key` 传入。
2. 配置手机：

```sh
sh /data/adb/modules/phonebridge/pb-configure.sh cf \
  --domain example.com \
  --relay https://relay.example.com
```

- `--relay` 是 relay Worker 的地址（workers.dev 子域或自定义域名）
- `--domain` 是别名域名：Aura 流量改道到 `muse.<domain>` /
  `hatch.<domain>` / `graph.<domain>`。还需把模块内
  `cf-relay/alias-proxy-worker.js` 部署到这些子域名上
  （Workers custom domains 或通配路由）。
- 只想用 relay、不做别名改道时，`--domain` 可以不填。
- `--relay-host <host>` 可选：relay 的自定义域名 host，
  覆盖 `--relay` 里的 host（直连优先）。

## 日历腿（免中转兜底）

不依赖 CF 域名和 TL 账号，只需共享 secret + Aura 的日历权限：

```sh
sh /data/adb/modules/phonebridge/pb-configure.sh calendar
sh /data/adb/modules/phonebridge/pb-configure.sh pairing   # 取 secret
```

把 `pairing` 输出的 secret 填进 Muse 侧客户端配置
`phonebridge-client.json` 的 `secret_hex`（见下）。同时确认
Aura 已授予日历读写权限。日历腿默认开启（`PB_CALENDAR=1`）；
手机侧 CalBridge 在 Aura 进程内轮询日历分片、经本地文件队列
交给 daemon 执行、再把结果分片写回日历，全程 AES-GCM 密文。

Muse 侧走日历腿的完整流程（`client/pbz.py`）：

```sh
# 1) 编码命令，stdout 是 events_json 数组
python3 pbz.py cmd ping
# 2) 把 events_json 原样交给官方 device calendar.events.create
# 3) 轮询官方 calendar.search，浏览 2035-01-01 槽位窗口，
#    把搜索结果保存成文件
# 4) 解码结果
python3 pbz.py decode search-result.txt --mid <第1步 stderr 里的 mid>
```

规矩：重试必须重发同一份 events_json（同 mid），不要把同一条
逻辑命令重新编码成新 mid，否则可能重复执行。`decode` 退出码
2 = 分片还没齐（继续轮询），3 = 分片齐但损坏，4 = 多个结果
需要 `--mid` 指定。

## Muse 侧客户端（client/）

模块 `client/` 目录带 Muse 侧客户端 `pbc.py` + `pbz.py`
（依赖 python3 + cryptography）。复制到 Muse 的工作目录，
把 `phonebridge-client.example.json` 改名为
`phonebridge-client.json` 并填入 `pairing` 输出的配对材料
（secret_hex / cf_url / cf_key / direct_host / direct_token；
只填你配好的腿即可）：

```sh
python3 pbc.py cmd ping              # CF/TL 竞速，失败自动切日历
python3 pbc.py cmd ping --cf         # 只走 CF
python3 pbc.py cmd ping --direct     # 只走 TL 18711 直连
python3 pbc.py cmd ping --calendar   # 只走日历，输出 events_json
python3 pbz.py selftest              # 日历编解码自检
```

自动 fallback：CF 超时或 TL 未送达时，`pbc.py` 自动用同一
id/ts 把命令编码成日历分片，stdout 输出
`{"fallback":"calendar","events_json":[...],"mid":...}` 并以
退出码 3 结束；Muse 接着按上面日历流程 create + 轮询 +
decode 即可。同 id/ts 保证 daemon 至多执行一次。

## 一次写入全部配置

参数也可以从一个 JSON 文件读入，方便一次写好再执行：

```sh
cat > /data/local/tmp/pb.json <<'EOF'
{"cf_domain":"example.com","cf_url":"https://relay.example.com",
 "tl_peer":"100.x.y.z:18082","hostname":"phonebridge"}
EOF
sh /data/adb/modules/phonebridge/pb-configure.sh cf --from-json /data/local/tmp/pb.json
sh /data/adb/modules/phonebridge/pb-configure.sh tl --from-json /data/local/tmp/pb.json
```

JSON 键可用 bridge.conf 原名（`PB_CF_DOMAIN`）或小写别名
（`cf_domain`、`cf_url`/`relay`、`cf_key`/`key`、`tl_peer`/`peer`、
`hostname`、`secret`、`authkey` 等）。

## 状态、自检与配对信息

```sh
sh /data/adb/modules/phonebridge/pb-configure.sh status    # JSON，密钥脱敏
sh /data/adb/modules/phonebridge/pb-configure.sh selftest  # JSON 逐项检查
sh /data/adb/modules/phonebridge/pb-configure.sh pairing   # JSON，含配对材料
```

- `status`：`configured` 为 true 表示至少一条腿可用；
  `legs.cf` / `legs.tl` / `legs.calendar` 分别看三条腿，
  CF 与日历带 `last_success`（最近成功时间戳）。
- `selftest`：`checks` 逐项给出 bridge.conf / secret / CF / TL /
  日历 / daemon / pbroute 的状态和 detail；`ok` 为 true 表示
  daemon 在跑且至少一条腿可用。单条腿未配置只会在 checks 里
  标 false，不会让整体失败。
- `pairing`：输出 secret、cf_url、cf_key、tl_ip、direct_token 等
  配对材料，供 VM 侧客户端配置使用。只在 root shell 里取，
  不要外传。

## 其它

```sh
# 只生成 secret 与运行时配置（首启会自动做，一般不用手动跑）
sh /data/adb/modules/phonebridge/pb-configure.sh init
# 手工改过 bridge.conf 后重新生成运行时配置并重启
sh /data/adb/modules/phonebridge/pb-configure.sh apply
# 安装自备 CA（Android cacerts 命名 <hash>.0；包内不带任何 CA）
sh /data/adb/modules/phonebridge/pb-configure.sh ca --file /data/local/tmp/abcd1234.0
```

clash 共存、FCM 开关、GGAT hosts 同步等可选项都在
`config/bridge.conf.example` 里有注释，改完跑 `apply` 生效。
没有 clash 时相关守护自动跳过。

## 常见失败

- `tl` 输出 `login_url` 非空：还没授权，让用户打开链接点一次，
  再跑 `selftest`。
- `error: tailscale binary not installed yet`：刚刷完还没重启，
  重启一次再配。
- CF 配了但 `selftest` 里 cf 为 false：检查 `--relay` 地址和
  Worker 的 `PB_KEY` 是否与手机 `cf_key` 一致（`pairing` 可看）。
- 别名改道不生效：确认 `alias-proxy-worker.js` 已部署到
  `muse/hatch/graph.<domain>`，且面板「Aura 直连改道」开关为开；
  改道在 Aura 进程内生效，配置后重启一次 Aura。
- 面板一直显示待配置：跑 `status` 看哪条腿没通，按上面逐项查。

## 与本机个人版的默认差异 / 补齐说明

- clash `log-level` 默认 `warning`（与手机已装版对齐）；guard
  check 容忍 `info|warning|error|silent` 任一合格级别不重写，
  fix 只在缺失/不合格时写入配置档（`PB_CLASH_LOG_LEVEL`）。
- 拒绝组首位：`PB_CLASH_REJECT_GROUPS/NAME` 留空时自动探测
  （组名含特殊/广告/拦截/reject 且成员含 REJECT 类拒绝项才维护，
  探测不到不乱改）；也可按模板示例显式填写。block 与 flow 式
  proxy-group 都识别；flow 式 `proxies:`/`proxy-groups:`/
  `fake-ip-filter:` 段不插入块条目（防写坏 YAML），日志明确报
  flow-style 并退避，其余修复照常，`clash -t` 兜底保留。
- FCM clash 兜底：`PB_CLASH_FCM_FALLBACK` 留空时兜底成员为
  `DIRECT`。面板关 FCM 时 clash 组切 DIRECT 直连、开时固定切 TL 出口（不按 TL 存活探活切换），
  开且 TL 活切回 TL 出口，不再 no-op。
- 存量清理：旧版桥注入的 `*-GPT`/`*-Google` 出口组（通用后缀
  模式，不带个人前缀）会被 guard 自清，OpenAI/Google RULE-SET
  改回核心组；全新安装无此组、无副作用。
- 面板双源：面板改的 FCM 开关（route-switches.json）与权限档
  （config.json perm_level）会在下次 pb-configure 前回读同步进
  bridge.conf，不会被悄悄改回；本次命令/`--from-json` 显式给
  新值时以新值为准。
- 三腿判定不假绿：TL 未登录显示「未登录/待配置」；日历显示
  权限已授/未授/未验（appops/dumpsys 实查，查不到降级未验）；
  CF 有最近成功时间戳才显示「已通」，否则「已配置·暂无成功」。
  `selftest` 日历无真往返成功只报「已配置·往返未验」。
- Aura/GMS uid 找不到时 guard/status/面板明确告警「捕获未
  生效」，不再假 armed。
- 首启时序：service watchdog 周期补镜像 route.conf/hook-token/
  vd-token，pb-configure 镜像前有界等待 token 就绪；全新安装
  不等重启岛/胶囊 token 就位。`pairing` 确保 direct_token 已
  生成（输出 `direct_token_ready`），secret 本次新生成时重启
  daemon 使配对材料与在跑 daemon 一致。
- `PB_TL_SERVE_CLASH=0`（默认关，opt-in；本机个人版默认开）时
  pb-configure tl/apply 与 pb-tailscale config 会 best-effort
  取消已 serve 的 clash 配置。GGAT 同为默认关 opt-in（本机
  默认开）；手动 check/update/force 未开时会明确提示如何开启，
  hosts-sync 的 clash 路径跟 `PB_CLASH_DIR`。
- CA 只认 `PB_CA_FILE` 显式文件，不扫目录里其它 `*.0`。
- 卸载会删 app 目录里的 route.conf/hook-token/vd-token 镜像；
  `/data/adb/phonebridge` 状态/token/登录保留语义不变。
- `PB_CF_ALIAS_HATCHAPI` 已删除（hatch-api 故意不改道，传入会
  警告忽略）。自定义 alias label 必须同步
  `alias-proxy-worker.js` 的 MAP：pb-configure cf 生成
  `cf-relay/alias-map.json` 片段并在输出 `next` 里警告，
  否则别名主机 404。
- config.json 单点：apply 生成前备份 `config.json.bak`；status/
  selftest 检测损坏时给出恢复提示，跑 `apply` 即从 bridge.conf
  重生成。
- client/ 含 `pbagent.py` 常驻 agent（配置读
  phonebridge-client.json）；agent 不可用时 pbc 明确提示降级为
  冷启动。`--calendar`/`PB_TRANSPORT=calendar` 只支持 cmd/macro，
  与 batch/push-file/pull-file 组合是用法错误（退出码 2）。
  `provision-direct` 若被 client json 的旧 `direct_*` 遮蔽会
  警告并同步更新 json。client json 格式错误明确报错。
- aura-notify.apk 为新通用签名：从个人版升级时可能因签名不
  一致装不上，需先卸载旧 aura-notify 再装并重开无障碍；
  陌生手机全新安装无此问题。入口说明：经
  com.musebridge.noroot App 的 root 配置通道是可选入口
  （用户定版），任意 root shell 同样可跑 pb-configure。
