# 协议 v1

通道：中继由 App 生成。App 内置房间服务（127.0.0.1 HTTP），
手机侧经零账号随机隧道四条前门并行保活（Tunnelmole×2 +
localtunnel×2，15 秒并行探活、失效只换那一条、50 分钟提前续换，
实际在线条数以 App 显示为准）对外。Muse 侧只 connect，不生成中继。
不用任何私人域名/账号的现成中继。

## 配对数据（一步生成）
链接 JSON 字段：v, kind, relay, relays[], room, clientToken,
pairingId, phonePub, exp, label, scopesRequested, mode,
fromMode, upgrade, pairTtlMin。
relay/relays 为 App 生成的当时在线前门地址；room 与令牌 App 本地
生成。配对提示词一次写好整段发送，不分阶段。

## 密钥与核对码
- secret = HKDF-SHA256(ECDH X 坐标, salt=pairingId,
  info="muse-bridge-v1")
- SAS = HMAC(secret, "sas:"+pairingId+":"+phonePub+":"
  +clientPub+":"+room+":"+scopesCsv) 前 4 字节大端 mod 1e6，
  六位数字。用户核对一致后在手机点允许。

## 信封
命令信封 {v, clientId, ts, nonce, enc, sig}：enc 为
AES-256-GCM 密封的指令 JSON，sig 为 HMAC 校验；结果信封
同法验证。房间只转发密封信封，看不到明文。

## 房间 API（App 侧）
- GET /health
- POST /v1/rooms/:room/submit（Bearer clientToken）
  异步受理返回 reqId；结果经 result 长轮询取回，
  长耗时指令不堵 submit。
- GET /v1/rooms/:room/result?reqId=...
- GET /v1/rooms/:room/fronts 当前前门表；客户端每条
  指令前同步，单条前门重新生成不断联。
- GET /v1/rooms/:room/upgrade-status 升档通知真值。
- POST /v1/rooms/:room/upgrade-ack 升档同步回执。
- POST /v1/rooms/:room/egress-poll + egress-data 改道出口：
  Muse 侧 `egress` 命令长轮询房间 HTTP 通道多路复用 TCP
  （open/open_ok/error/data/half_close/close 事件，data 为
  base64；原域名 SNI 端到端、不需 CA）。open 必须等 Muse 侧
  open_ok 确认拨通才算成功；事件带 seq、客户端 ackSeq 确认后
  手机才删队列，响应丢失会重放、客户端按 seq 去重；下行事件
  带 dseq，手机去重；单 egress 租约，新进程接管、旧进程收到
  superseded 退出。配对成功后免 root/ADB 的 Muse 应后台常驻
  启动 egress，主人在 App 开改道只需点开关。不依赖 WebSocket
  升级——HTTP 型随机前门不转发升级请求，出口必须走与配对/
  命令相同的 HTTP 通道。

## 升档
升档通知存 App 本地；Muse status 同步模式/范围后经
upgrade-ack 回执，App 读回执判据。不用升档数据、
不用核对码、不用重新配对。root/ADB 由用户在 App 选择。

## 改道直连
只圈 Muse App 与 Muse 域名（muse.ai/meta.ai/
facebook.com/fbcdn.net/meta.com），桥自身绕 TUN；出口已
注册时 Muse 域名先走 egress、直连兜底，未注册时只直连；
真实 IP 连接（DoH/缓存 DNS）按 SNI/Host 判定，QUIC UDP/443
降级 TCP；status.reroute.egressRegistered 为出口真值。
FCM 不保证；VPN 位独占、与 clash 二选一。
