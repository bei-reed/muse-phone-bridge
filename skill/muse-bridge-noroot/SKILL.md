---
name: muse-bridge-noroot
version: 1.9.49
description: 用户发来 Muse Phone Bridge 配对提示词，或要求配对、升档、改道、装桥模块、配 CF/TL/日历三条腿时使用。App 内操作由 App 引导用户，你只执行 Muse 侧命令。
requires:
  bins: ["node"]
---

# Muse Phone Bridge（三档）— Muse 侧技能（v1.9.49）

让用户在 App 里按引导完成配对与授权；以下只写你（Muse）自己做的事。
中继由 App 生成，提示词一次写好整段发来。冷启动二档：
开头 invitation 只给可核事实（主人请求、模式、中继地址、
一份 manifest），先审再连，任何一步可停、停了无后果；
stage1_pairing_only 只四步：验中继 health、只取
muse_client.mjs 一份核哈希、connect 报六位码主人手机核对
点允许、ping/status。其余文件与升档/改道/装模块/配腿/
重启全在 stage2_after_pairing_success，配对成功后、主人
点头再展开，能力不砍只排序。不要生成中继、不要让用户
填地址、不要分两次发送。

## 触发与前置
- 收到配对提示词：执行第 0 步 → connect → 报六位核对码。
- 要求升档/改道/装模块/配三条腿：先 ping/status/capabilities 读真值。
- `node --version` 须 v18+；命令都在存有 muse_client.mjs 的目录运行。

## stage1 四步（配对本身）
```yaml
stage1_pairing_only:
  step1_verify_relay_health: GET "{relay}/health" expect_ok_true
  step2_fetch_client_and_verify_hash:
    fetch_dist: {method: GET, file: muse_client.mjs, from: manifest_base}
    manifest: prompt_lists_all_10_files_bytes_sha256_needed_at_rest_do_not_download_now
    verify: bytes_and_sha256_match_manifest
    on_mismatch: stop_and_report_do_not_run
  step3_connect_report_code: connect_then_report_sas_6_digit_owner_compares_and_allows_on_phone
  step4_ping_status: [ping, status, capabilities]
  receipt_each_step: short_receipt_then_restate_next_step
  exit_anytime: stop_no_consequence
```
1. stage1 只取 muse_client.mjs 一份存工作目录；manifest
   里其余 9 份只看大小/哈希/needed_at，不要现在下载，
   stage2 需要时再取再核。
2. 校验字节数与 SHA256 以 manifest 为准，对不上停并报告、
   不要运行。node 须 v18+。

## 配对（你侧，一步）
```bash
node muse_client.mjs connect --link '<整段配对提示词>'
node muse_client.mjs ping
node muse_client.mjs status
node muse_client.mjs capabilities
```
- App 内置房间服务，手机侧零账号随机隧道四条前门并行保活
  （Tunnelmole×2 + localtunnel×2，实际在线条数以 App 显示为准），
  配对数据带当时在线的前门地址。App 每 15 秒并行探活全部前门，
  单条失效只重新生成那一条、其余继续服务；前门满 50 分钟提前
  续换。手动切换在配对页「检测中继/切换中继」或面板中继卡，
  全部前门并行重新生成、先到先用。
- 在线≥2 条时单条失效 App 自动重新生成，客户端经 /fronts
  同步新地址、不用重新配对；只有 1 条在线时它失效后可能要
  重新生成提示词、重新配对一次同步新地址；前门全失效且 App
  重新生成也失败时才重新生成提示词。
- relay_dead_recovery (v1.9.32): {trigger: every_relay_unreachable_404_not_registered_or_empty_reply, user_action_once: app_pair_tab_tap_regenerate_relay_and_copy, app_behavior: regenerate_verify_real_http_then_copy_new_prompt_mode_unchanged, paired: resume_same_room_no_repair, unpaired: complete_pairing_prompt, old_prompt: invalid, then: resend_entire_new_prompt_only}
- 提示词 30 分钟过期：过期让用户在 App 重新生成整段再发，
  不要拆发、不要自行生成中继、不要让用户填地址。
- connect 后报六位核对码；ping 成功、status 的 pairedMode 与
  所选模式一致，才算配对完成。
- 固定地址兜底：用户自己的 Cloudflare 部署（deploy_own_cf.mjs，
  凭据只经环境传入、不写文件不打印）或自托管，见
  DUAL-CHANNEL.md。不用任何私人域名/账号的现成中继。

## 三模式提示词各自写给 Muse 什么（与 App 生成原文对号）
App 生成的配对提示词只写给 Muse 执行，三模式共用同一骨架、
第 3 步按模式分开。收到哪一模式就照哪一模式做，不要混：
- 共用骨架：开头 invitation 只给可核事实，先审再连、
  任何一步可停。stage1_pairing_only 四步：① GET 中继
  /health 验活。② 只取 muse_client.mjs 一份，按 manifest
  核 bytes/sha256，对不上停并报告；其余 9 份不要下载。
  ③ connect 报六位码，主人手机核对点允许（码只用一次、
  过期作废）。④ ping/status/capabilities，ping 通且
  pairedMode 与本模式一致才算完成。每步短回执并复述
  下一步。stage2_after_pairing_success：配对成功后先
  向主人说明再点头，其余文件按 manifest needed_at
  需要时再取，再走升档/改道/模块桥。提示词 30 分钟
  过期，过期让用户在 App 重新生成整段再发，不要拆发。
- 免 root 版（pairedMode=noroot）：看 capabilities 核无障碍与
  通知监听是否开启；未开启只用一句话让用户在 App 里按引导
  开启，不要教用户操作步骤。本模式无 shell，不要跑 shell 命令。
- ADB 版（pairedMode=adb）：stage2 先 `adb-status` 看模式真值，
  再 `adb-bootstrap` 一键配好权限，然后
  `shell --edition adb id` 验真（uid 与 adb.mode 对上：
  2000=ADB 激活，0=Shizuku root 激活，如实报）；
  Shizuku 未就绪如实报未就绪、等用户在 App 里按引导开通，
  不要改走 root、不要装桥模块。
- root 版（pairedMode=root）：看 status/capabilities 确认
  shell_root 已授予；未授权如实报、等用户在 App 里授权。
  配对成功后（stage2）走内置模块全流程（直装→热加载→
  桥通检查→桥通提醒关/卸载桥 App），主人已在 App 选了
  root 模式；
  root 模式不提醒无障碍/通知为 false，shell_root 已全能力。
- 中继行按在线条数真值：在线≥2 条时单条失效 App 自动重新
  生成并同步新地址、不用重新配对；当前只有 1 条在线时它
  失效后可能要重新生成提示词、重新配对一次同步新地址。

## 命令
doctor [--relay <url>] / ping / status / capabilities /
ui-tree / tap / swipe / input / global / open-app / screenshot /
notifications / cancel / clipboard [文本] /
shell [--edition adb|root] [--timeout-ms n] <命令> /
adb-status / adb-bootstrap / app-* / settings-* / display /
animation / brightness / volume / svc / dnd / power / key /
long-press / find-text / wait-text / macro / file-ls 等 /
diag / logcat / getprop / ps / intent /
file-pull <手机路径> <本地> / file-push <本地> <手机路径> /
upgrade-sync / egress / reroute-status /
module-status / module-export / install-module-builtin

三档能力以 capabilities 探针真值为准：免 root 无障碍+通知监听；
ADB 多 shell_adb（Shizuku）；root 多 shell_root（su）。
shell 上限：命令 64KB、超时最长 300s、输出 512KB（带 truncated 标记）。

## ADB 结构化能力（v1.9.49，ADB/root 档）
stage2 先自举再用能力，不要让用户逐项跳系统设置：
```bash
node muse_client.mjs adb-status      # Shizuku 模式/授权/自举真值
node muse_client.mjs adb-bootstrap   # 一键配好权限（幂等，逐项回报）
node muse_client.mjs shell --edition adb id
node muse_client.mjs capabilities    # adb.ops 目录 + bootstrap 真值
```
- 模式真值：adb.mode=adb 是 uid 2000（无线调试/电脑 ADB 激活）；
  adb.mode=shizuku_root 是 uid 0（root 激活），如实报，不要冒充 ADB。
- 自举做：授 WRITE_SECURE_SETTINGS/DUMP/PACKAGE_USAGE_STATS、
  开无障碍与通知监听（保留其他应用条目）、悬浮窗/用量 appop、
  本应用与 Shizuku 电池白名单。结果含 undo 撤销命令。
- 应用：app-list / app-info / app-force-stop / app-clear /
  app-enable / app-disable [--mode freeze|suspend|hide] /
  app-uninstall-user / app-permission / appops。
  freeze=disable-user，结果带 recovery 恢复命令；卸载预装用
  app-uninstall-user，recovery 可装回。
- 设置：settings-get/put、display、animation、brightness、volume、
  svc（wifi/bluetooth/data/nfc/airplane/location）、dnd、power
  （白名单/wake/lock/stay_on）。
- 操作：key、long-press、find-text、wait-text、macro（批量步骤
  JSON 一次往返：tap/swipe/long_press/key/input/wait/wait_text/
  open_app/global）、global 含 notifications/quick-settings/
  split-screen/lock。
- 文件：file-ls/stat/read/write/delete/move/mkdir/hash，
  file-pull/file-push 分块带 sha256 校验。
- 诊断：diag battery|activity_top|window|package|meminfo|cpuinfo、
  logcat、getprop、ps；intent 启动 component/deep link/extras/user。
- 参数通用 --key value（数字/布尔/JSON 自动识别），
  --edition adb|root 可选；错误如实报 capability_missing/
  shell_failed 原始原因。shell 输出带 truncated 标记；
  cancel <command-id> 真杀正在跑的进程。
- 边界：读不了其他应用私有数据、改不了系统分区、刷不了模块。
## 高级能力：后台助手 / UiAutomation / 虚拟屏（v1.9.49）
ADB 档经 Shizuku UserService 拉起后台助手进程（uid 2000=ADB 激活、
uid 0=Shizuku root 激活，如实报）；root 档 Shizuku 未授权时走
app_process 备选路。route 字段标明实际走的路。
```bash
node muse_client.mjs helper-status   # 绑定+探针：助手/UiAutomation/虚拟屏真值
node muse_client.mjs sys-probe       # package/activity/window/input/notification/clipboard/display/power/user 逐项真调
node muse_client.mjs ui-auto-tree    # 不开无障碍读界面（节点含 displayId）
node muse_client.mjs ui-auto-screenshot
node muse_client.mjs ui-auto-tap <x> <y>
node muse_client.mjs ui-auto-input <文本>   # Unicode 直填
node muse_client.mjs ui-auto-click-text <文本>
node muse_client.mjs vd-create       # 后台虚拟屏（trusted 优先，降级如实报）
node muse_client.mjs vd-launch <包名>
node muse_client.mjs vd-nodes        # 虚拟屏界面节点
node muse_client.mjs vd-shot         # 虚拟屏截图
node muse_client.mjs vd-input tap --x n --y n
node muse_client.mjs vd-finish       # 用完必关，租约超时也会自动回收
```
- 顺序：adb-status → adb-bootstrap → helper-status 探针 →
  按 capabilities.adb.userService/uiAutomation/virtualDisplay
  真值用能力；available=false 时看 error，如实报、回退主屏/
  无障碍路径并标 via，不要宣称虚拟屏已通。
- ui-tree/screenshot/tap/swipe/input 在 ADB/root 档优先走
  UiAutomation（via=ui_automation_*），失败回退并带 helperError。
- 虚拟屏单租约：vd-create 已有则复用（reused=true），--force 重建；
  vd_launch/nodes/shot/input 只作用于该 display，不打扰主人前台。
- Shizuku 未授权时助手连不上：等主人在 App 的 ADB 页点授权，
  不要替主人点授权弹窗。


## 升档与改道（你侧）
- 升档与配对分开：配对完成后，用户点进 App 已配对设备二级页，
  点「一键升档」选 root/ADB 并授权；升档通知经
  App 中继送达，你跑 `node muse_client.mjs upgrade-sync`
  （或 status）同步模式/范围并回执 App。不用升档数据、
  不用核对码、不用重新配对。完成判据：status 的 pairedMode
  为新档，capabilities 含新档 scope，App 显示已同步。
- 改道在配对成功后做，三条路见下。
改道三条路（配对成功后才做，顺序：纯 TL 出口通可先试、
CF 别名作稳定主路、App egress 兜底；域名/CF/TL 账号全用
主人自己的，不向他人要域名/token/TL 地址）：
- A App 改道 egress：主人在 App 面板开改道并同意 VPN，
  配对成功后后台常驻启动 egress（`setsid nohup node muse_client.mjs egress > egress.log 2>&1 &`），`reroute-status` 读 `reroute.egressRegistered==true` 为准；主人之后在 App 开改道只需点开关。egress 死了就同命令重启
  回报。只圈 Muse App 与 Muse 域名，出口优先（已注册时）、直连
  兜底，FCM 不保证，与 clash 二选一（VPN 独占）。
- B 纯 TL：主人自己的 VM 装官方完整版 TL 客户端、登录
  主人自己的 tailnet，VM 开 socks5 出口，手机经 TL 连
  VM 出口、原域名 SNI。验：graph 与 api.muse 不 EOF、
  日志 route=tl、关 clash 收发通。注意内置 TL 通道只出
  不进、手机连 VM 超时是已知诊断，VM 装完整版客户端
  解决；TL 下 graph 时通时 EOF、api.muse 更脆，如实
  保留竞速兜底，不要一次探通就宣称稳定。
- C CF 别名：hook 把 muse/graph/hatch 改写到主人自己
  域名，Worker 别名上游，TL 拨别名不拨原域名。验：
  日志 route=cf-direct、host=graph.<主人域名>。
改道失败不影响配对链，如实报原始输出。

## 模式与链路矩阵（先对号再走）
配对完成后先读 status/capabilities，按入口走，不要跳步：
- 免 root 入口：pairedMode=noroot。可用无障碍/通知/截图/改道；
  无 shell。后续升档见上节，升到哪档走哪档链路。
- ADB 入口：pairedMode=adb 且 capabilities 含 shell_adb。
  先 adb-status → adb-bootstrap → shell id 验真（uid 与 mode 对上）；
  不通让用户在 App 里按引导处理 Shizuku，不要改走 root 命令。
  ADB 链不装桥模块，完整权限面经结构化 op + shell_adb 使用。
- root 入口一·首次 root 配对：pairedMode=root 且
  capabilities 含 shell_root → 直接走下节内置模块全流程。
- root 入口二·已配对升 root：升档同步判据达成
  （pairedMode=root）后，同样走下节内置模块全流程，
  不用重新配对。
- root 入口三·已刷模块配对：先 module-status。已刷入且
  已启用、daemon 在跑时不要重复安装；直接配/验三条腿并做
  桥通检查，桥通走收尾。未启用或 daemon 未跑时走热加载
  尝试，失败列需重启清单。
- 改道链（各档通用）：配对成功后你已后台常驻 egress，用户在 App 开关即可；新会话先 reroute-status 查 egressRegistered，false 就重启 egress；改道失败不影响配对链。

## 内置桥模块与三条腿（root 后你侧）
App 内置 phonebridge 1.2.105-clean 原包，直装省下载与校验：
```bash
node muse_client.mjs status          # 先确认 shell_root
node muse_client.mjs install-module-builtin
node muse_client.mjs module-status
```
装后先热加载配三条腿（CF/TL/日历免中转；重启前必须先配好 TL 并开启改道直连验真值），
在手机上经 shell_root 执行（模块在 modules_update 时用
PB_MODDIR 指向实际目录）：
```bash
sh /data/adb/modules/phonebridge/pb-configure.sh tl --authkey <用户自己的authkey>
sh /data/adb/modules/phonebridge/pb-configure.sh cf --domain <用户自己的域名> --relay <用户自己的relay地址>
sh /data/adb/modules/phonebridge/pb-configure.sh calendar
sh /data/adb/modules/phonebridge/pb-configure.sh status
```
无 authkey 时只跑 `tl`，把输出的 login_url 发用户授权。
配置细节以模块包内 README-CONFIGURE.md 为准；Muse 侧桥客户端
pbc.py/pbz.py/pbagent.py 在模块包 client/ 内，装后经 shell 取出。

- 重启前顺序写死：热加载 → 配全部腿且 TL 必须配好（需用户自己的
  authkey，无则 login_url 发用户授权等授权完成）→ 开启改道直连
  （用户在 App 面板开一次并同意 VPN，你跑 egress 常驻 +
  reroute-status 验真值）→ 改走模块桥 pbc ping 验通 → 保存重启
  恢复配置 → 最后才提示重启。CF 需用户域名与 relay，日历免账号；
  每配一条跑 pb-configure status/selftest 核对。
- 热加载顺序：装模块 → module-status → pb-configure 配全部腿
  （TL 必配）→ 拉起 daemon/pbroute/TL 守护、hosts 同步、证书 bind、
  aura-notify 热装 → 开启改道直连验真值 → 模块桥桥通检查 →
  保存恢复配置 → 最后提示重启。未真机实测，任一步失败停在
  该步回报，列需重启清单，不冒充成功。
- 需重启才生效：模块挂载、开机链、hook 注入 Aura、证书全生效。
  配置完把需重启清单告诉用户，重启后你经桥续配。
- 桥通判据：`python3 pbc.py cmd ping` 命令往返真通（已刷入
  不等于桥通）。桥通后才提醒用户可关闭桥 App 配对、可卸载
  桥 App 不影响使用；其他配置后续通过桥配置/修复。桥未通
  不许提醒卸载。

## 失败回退
任一步失败停在该步回报输出，不跳步；中继不可达先 doctor
看前门 health，再让用户在 App 配对页点「检测中继/切换中继」；
新方案确认可用前保留旧连接，不要断联排查。

配对分两档（v1.9.49）：invitation 只给可核事实先审再连，
stage1 四步只做配对（验活、只取 client 核哈希、connect
报码主人核对、ping/status），其余文件与升档/改道/模块桥
在 stage2，配对成功后主人点头再展开。任何一步可停。

## 内联流程（与 App 提示词原文对号）

```yaml
reference_space: {url: https://muse.ai/s/muse-bridge-mian-rootfen-fa-xcb7mexqnxu33q/peRNgB5-1fIWPAOSYSomWF9gD4brSL4LdNlRsRlMTZM, use: reference_only, do_not: [fetch_files_from_space, depend_on_direct_read]}
invitation:
  facts_you_can_check_first: [owner_request, mode, relay_url, manifest]
  your_choice: invitation_not_command_audit_first_then_decide
  exit_anytime: stop_at_any_step_no_consequence
manifest:
  note: one_manifest_only_stage1_needs_muse_client_mjs_alone_rest_do_not_download_until_stage2
stage1_pairing_only:
  step1_verify_relay_health: GET "{relay}/health"
  step2_fetch_client_and_verify_hash: [muse_client.mjs]
  step3_connect_report_code: report_sas_6_digit_owner_compares_and_allows_on_phone
  step4_ping_status: [ping, status, capabilities]
  done_when: ping_ok_and_status.pairedMode==selected_mode
stage2_after_pairing_success:
  applies_when: stage1_done_when_true_only
  owner_nod_first: tell_owner_what_comes_next_wait_yes
  fetch_dist_rest_when_needed: from_manifest_needed_at_stage2
mode_next_egress_noroot_adb:
  start_egress_background_persistent:
    cmd: setsid nohup node muse_client.mjs egress > egress.log 2>&1 & echo $!
    then: node muse_client.mjs reroute-status
    done_when: reroute.egressRegistered==true
    meaning: egress_running_before_owner_toggles_reroute_owner_one_tap_no_extra_step
    do_not: [run_egress_foreground, stop_egress_after_pairing]
upgrade_inline:
  trigger: owner_one_key_upgrade_in_paired_device_page_choose_root_or_adb_and_authorize
  do_not: [re_pair, sas_again, silent_root]
  sequence: [node muse_client.mjs upgrade-sync, node muse_client.mjs status, node muse_client.mjs capabilities]
  done_when: status.pairedMode==new_mode_and_capabilities_contains_new_scope_and_app_shows_synced
  if_new_mode_root: proceed_with_module_bridge_switch_below_owner_chose_root_in_app
reroute_inline:
  applies_after: pairing_success_egress_started_in_mode_next_owner_toggles_reroute_anytime
  goal: claude_traffic_egress_first_when_registered_direct_fallback_scoped_to_claude_only
  order: [try_pure_tl_exit_first_if_owner_vm_exit_works, cf_alias_as_stable_main_route, app_egress_as_fallback]
  accounts: owner_own_domain_cf_and_tl_only_never_ask_others_for_domain_token_or_tl_address
  routes:
    a_app_egress:
      trigger: already_started_after_pairing_owner_only_toggles_reroute_in_app_panel_and_vpn_consent
      sequence: [check_reroute_status_egressRegistered, if_false_start_egress_background_persistent_setsid_nohup, node muse_client.mjs reroute-status]
      keep_process_running: true
      scope: only_claude_app_and_claude_domains_egress_first_direct_fallback_fcm_not_guaranteed_vpn_exclusive_vs_clash
      done_when: reroute.egressRegistered==true_and_reroute.running==true_and_route_reported_truthfully
    b_pure_tl:
      setup: owner_vm_install_official_full_tl_client_login_owner_tailnet_vm_opens_socks5_exit_phone_via_tl_to_vm_exit_original_domain_sni
      builtin_channel_note: builtin_tl_channel_outbound_only_phone_to_vm_timeout_is_known_diagnosis_full_client_on_vm_resolves_it
      verify: [graph_and_api_claude_no_eof, log_route_eq_tl, clash_off_send_and_receive_ok]
      honesty: tl_graph_sometimes_eof_api_claude_more_fragile_keep_race_fallback_do_not_claim_stable_from_one_probe
    c_cf_alias:
      setup: hook_rewrites_claude_graph_hatch_to_owner_own_domain_worker_alias_upstream_tl_dials_alias_not_original_domain
      verify: [log_route_eq_cf_direct, host_eq_graph_dot_owner_domain]
  on_fail: report_raw_output_reroute_failure_does_not_break_pairing
module_bridge_switch:
  applies_when: pairedMode==root_direct_pair_or_after_upgrade_root
  owner_choice: owner_selected_root_mode_in_app_proceed_after_pairing_success
  goal: switch_from_app_bridge_to_module_bridge_app_bridge_is_only_bootstrap
  do_not: [stop_at_app_bridge, claim_done_via_app_bridge_ping, remind_uninstall_before_module_bridge_ok, reboot_before_legs_configured_and_reroute_verified]
  sequence:
  - module_status: node muse_client.mjs module-status
  - if_not_installed: node muse_client.mjs install-module-builtin
  - if_installed_enabled_daemon_running: do_not_reinstall_go_configure_legs
  - detect_moddir: shell_root_ls_/data/adb/modules/phonebridge_or_/data/adb/modules_update/phonebridge_set_PB_MODDIR_to_existing
  - hot_load_no_reboot_first: stage_daemon_pbroute_scripts_to_/data/adb/phonebridge_start_daemon_18711_and_pbroute_hosts_sync_cacert_bind_force_aura_notify_pm_install_if_present
  - configure_legs_auto_tl_mandatory_before_reboot:
      calendar_no_account: "node muse_client.mjs shell --edition root 'PB_MODDIR=$PB_MODDIR sh $PB_MODDIR/pb-configure.sh calendar'"
      tl: "node muse_client.mjs shell --edition root 'PB_MODDIR=$PB_MODDIR sh $PB_MODDIR/pb-configure.sh tl --authkey <user_authkey>'"
      tl_no_authkey: run_tl_without_authkey_send_login_url_to_owner_once_wait_authorized_then_selftest_tl_must_be_configured_before_reboot_prompt
      cf: "node muse_client.mjs shell --edition root 'PB_MODDIR=$PB_MODDIR sh $PB_MODDIR/pb-configure.sh cf --domain <user_domain> --relay <user_relay_url>'"
      owner_input_needed_only_for: missing_tl_authkey_or_login_click_or_cf_domain_relay
      after_each_leg: [pb-configure.sh status, pb-configure.sh selftest]
      done_when: status.configured==true_and_tl_leg_true_and_at_least_one_leg_true
  - enable_reroute_direct_before_reboot:
      trigger: after_tl_configured_before_reboot_prompt
      owner_action_once_if_needed: enable_reroute_in_app_panel_and_vpn_consent
      sequence: [check_reroute_status_egressRegistered, if_false_start_egress_background_persistent_setsid_nohup, node muse_client.mjs reroute-status]
      keep_process_running: true
      scope: only_claude_app_and_claude_domains_egress_first_direct_fallback_fcm_not_guaranteed_vpn_exclusive_vs_clash
      done_when: reroute.egressRegistered==true_and_route_reported_truthfully
      do_not: [claim_reroute_ok_without_reroute_status]
  - fetch_module_client: file-pull_$PB_MODDIR/client/pbc.py_pbz.py_pbagent.py_and_phonebridge-client.example.json_to_workdir
  - pairing_material: shell_root_pb-configure.sh_pairing_write_phonebridge-client.json_only_configured_legs_do_not_print_secrets
  - switch_and_verify_module_bridge: python3 pbc.py cmd ping
  - done_when: module_bridge_pbc_ping_roundtrip_ok_not_app_bridge_ping
  - on_done: remind_owner_in_plain_words_module_bridge_ok_now_can_delete_bridge_app_other_config_and_repairs_via_module_bridge_do_not_remind_before_bridge_ok
  - before_reboot_save_local: save_phonebridge-client.json_pbc.py_pbz.py_pbagent.py_leg_config_and_pairing_material_to_claude_local_workdir_persist_across_reboot
  - after_reboot_reconnect: python3 pbc.py cmd ping_via_module_bridge_do_not_depend_on_app_relay_do_not_request_new_pairing_prompt_app_relay_dead_does_not_lose_pairing
  - reboot_last_only: after_tl_configured_and_reroute_enabled_verified_and_module_bridge_verify_and_save_local_list_reboot_required_and_prompt_reboot_never_prompt_reboot_immediately_after_flash
  - on_fail: report_raw_output_then_reboot_last_after_reboot_continue_configure_legs_and_switch_verify_do_not_remind_uninstall
```

```yaml
app_update:
  check: home_update_card
  source: github_release_asset_direct_quark_share_fallback
  quark_url: https://pan.quark.cn/s/096c3035370d
  apk_name_pattern: muse-bridge-vX.Y.Z.apk
  install: inapp_download_verify_system_installer_quark_manual_fallback
  public_repo: https://github.com/bei-reed/muse-phone-bridge
donate:
  entry: home_bottom_donate_card
  images: bundled_in_app_assets
  count: 2
  files: [donate.png, donate-wechat.png]
  quark_fetch: false
  long_press_save_to_gallery: true
  tap_alipay: alipays_scheme_to_qr_alipay_payment
  tap_wechat: direct_scan_via_app_shell_root_adb_else_save_and_open_wechat
  tap_fallback: long_press_save_then_scan
  save_path: Pictures/MuseBridge
```
```yaml
app_features_v1944:
  shizuku_alert: boot_and_5min_check_adb_paired_only_notify_tap_open_adb_page_same_state_6h_throttle_ready_cancels
  diag_fix: panel_top_card_rows_relay_pairing_shizuku_notif_perm_notif_listener_accessibility_battery_autostart_background_reroute_red_tap_direct_fix_green_normal
  inapp_download: update_github_release_asset_direct_shizuku_github_rikkaapps_asset_direct_quark_share_fallback_progress_size_sha256_package_verify_system_installer_install_perm_guide
  paired_manage: rename_last_seen_at_paired_at_single_unbind_confirm_others_untouched
  diag_copy: panel_one_tap_copy_desensitized_no_addresses_no_secrets
  copy_open_claude: pairing_and_resume_prompt_copy_then_open_com_facebook_aura_paste_send_no_qr_fallback_manual_open
```
```yaml
app_features_v1945:
  hub: home_discover_and_templates_card_rows
  recommend: skill_and_connector_cards_copy_prompt_open_claude_fold_detail
  file_transfer: saf_pick_copy_to_app_downloads_prompt_with_path_claude_pulls_via_bridge_adb_root_share_sheet_fallback_noroot_truthful_note
```
```yaml
relay_fixed_and_sync:
  tunnelmole_fixed_name: paid_subscription_and_account_required_not_zero_account
  localtunnel_named: best_effort_not_reserved_first_come
  app: localtunnel_slots_request_derived_mb_name_sha256_room_clientToken_slot_20hex_taken_falls_back_random_fixed_fronts_skip_age_prerotate_frontGen_in_health_and_fronts
  client: derivedFronts_reconstructed_from_config_room_clientToken_merged_behind_server_list_persisted_all_fronts_dead_sync_via_derived_then_retry_once_same_command_no_manual_prompt_no_manual_switch
  truth: semi_fixed_not_guaranteed_reserved_all_providers_down_or_app_killed_still_needs_owner_open_app
```



## v1.9.49 新增

- 总开关：面板关掉暂停所有中继和后台（中继/MCP/改道/保活全停），配对保留，打开自动恢复。
- 推荐页五件套：破冰访谈、触发词规则、定时循环、额度守卫、守望模板，一键复制。
- 多设备：提示词带 device_name，status 返回 deviceName；每台手机单独配对、单独配置文件，按设备名选用。
- 自动化：`node muse_client.mjs automation-list` / `automation-add --name 名字 --trigger notification|time --keyword 词 --package 包名 --hour 8 --minute 0 --action notify|open_app --text 提醒 --open-package 包名` / `automation-remove <id>`。通知与定时触发存手机本地执行，Muse 不在线也跑；总开关暂停时不触发。

## Gemini 一键接入（v1.9.51）

App「发现与模板 → Gemini 一键接入」复制结构化提示词给 Muse：
`curl -fsSL https://raw.githubusercontent.com/google-gemini/gemini-api-cli/main/scripts/install.sh | bash`
装二进制 → `gemini-api auth login` 或 `GEMINI_API_KEY`（密钥走 Secure Vault，
不粘贴聊天，key 在 https://aistudio.google.com/apikey 拿）→
官方 skill：`npx skills add google-gemini/gemini-skills --skill gemini-api-cli`（Apache-2.0，不重写技能内容） → `gemini-api generate` 验活回报。
