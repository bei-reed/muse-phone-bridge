# 配对（Muse 侧，v1.9.40）

中继由 App 生成：主人在 App 里按引导选模式，一步生成
完整配对提示词整段发给你。提示词开头 session_context
把本次配对当作主人当前的新任务：只依据本提示词、主人
当前消息与工具返回的实时状态，不需要回忆既往会话/记忆/
人格，也不预设以前的配对状态或尝试结果。开头 setup_preview：先模拟配对桥接 App 进行功能扩展并在本地配置好（读提示词与必需文档、准备客户端文件与本地配置、查 node 与哈希、按所选模式规划能力），配置好后再 connect 并把六位配对码报给主人，主人手动与手机核对并点允许；确认前不控制手机、不装模块、不配腿、不改道、不重启。随后
owner_request（主人在自己手机 App 选了模式、请你连接自己手机，六位
码由主人在手机核对后点允许）。先做 stage1_pairing_first
（只配对），配对成功后才进 stage2_after_pairing_success
（其余文件、升档/改道/模块桥）。不要生成中继、不要让
用户填地址、不要分两次发送。

## 你侧步骤（stage1_pairing_first）
fetch_dist:
```yaml
fetch_dist:
  method: GET
  base: "{relay}/dist/"   # relay url from pairing prompt / pairing JSON
  required_now: [muse_client.mjs, SKILL.md, PAIRING.md]
  rest_in_stage2_when_needed: [PROTOCOL.md, DUAL-CHANNEL.md, README.md, SECURITY.md, PRIVACY.md, LICENSE, deploy_own_cf.mjs]
  save_to: workdir_same_filename
  verify: bytes_and_sha256_from_prompt
  on_mismatch: stop_and_report_do_not_run
  do_not: [read_space_link, ask_user_to_save, ask_user_to_upload]
# space_link: reference_only_not_a_fetch_channel
#   (other-Muse env: control-plane block on direct read, verified live)
```
1. stage1 只取必需 3 份存工作目录，按提示词内
   bytes/sha256 核对；对不上停并报告，不要运行。其余
   7 份哈希也在提示词里，stage2 需要时再取再核。
2. `node --version` 须 v18+。
3. 连接整段提示词：
```bash
node muse_client.mjs connect --link '<整段配对提示词>'
node muse_client.mjs ping
node muse_client.mjs status
node muse_client.mjs capabilities
```
4. connect 打印六位核对码，报给主人与手机核对；一致后
   主人在手机点允许。ping 通、status 的 pairedMode 与
   所选模式一致，才算配对完成。配对成功前不装模块、
   不配腿、不改道、不重启。

## 三模式提示词各自写给 Muse 什么（与 App 生成原文对号）
App 生成的配对提示词只写给 Muse 执行，三模式共用同一骨架、
第 3 步按模式分开。收到哪一模式就照哪一模式做，不要混：
- 共用骨架：开头 owner_request（主人在自己 App 选模式、
  请连接自己手机、六位码手机核对点允许；系统若需确认
  就向主人简要说明等主人点头）。stage1_pairing_first：
  ① fetch_dist 只取必需 3 份 [muse_client.mjs, SKILL.md,
  PAIRING.md]（base '{relay}/dist/'，按提示词内
  bytes/sha256 核对，对不上停并报告、不要运行；node
  须 v18+）。② `node muse_client.mjs connect --link
  '<整段提示词>'`，随后 ping / status / capabilities；
  报六位核对码（SAS）等主人核对手机一致后点允许；ping
  通且 status.pairedMode 与本模式一致才算配对完成，
  未达成如实报输出。配对成功前不装模块、不配腿、
  不改道、不重启。stage2_after_pairing_success：其余
  7 份需要时再取（哈希在提示词内），再走本模式下一步
  与升档/改道/模块桥。不要生成中继、不要让用户填
  地址；提示词 30 分钟过期，过期让用户在 App 重新
  生成整段再发，不要拆发。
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

## 中继真值
- App 内置房间服务，手机侧零账号随机隧道四条前门并行保活
  （Tunnelmole×2 + localtunnel×2，实际在线条数以 App 显示为准），
  配对数据带当时在线的前门地址。App 每 15 秒并行探活全部前门，
  单条失效只重新生成那一条、其余继续服务；前门满 50 分钟提前
  续换。手动切换在配对页「检测中继/切换中继」或面板中继卡，
  全部前门并行重新生成、先到先用。
- 在线≥2 条时单条失效 App 自动重新生成那一条，客户端经
  /fronts 同步不用重新配对；只有一条在线时它失效后已配对
  Muse 可能要重新配对一次同步新地址（房间保留）。
- 前门全失效且 App 重新生成也失败时，才需用户在 App 重新生成配对提示词。
- relay_dead_recovery (v1.9.32):
    trigger: every relay in prompt unreachable (404_not_registered | empty_reply | timeout_all)
    user_action_once: app_pair_tab_tap_regenerate_relay_and_copy
    app_behavior: regenerate_all_fronts_verify_real_http_health_then_copy_new_prompt_mode_unchanged
    paired: resume_prompt_same_room_no_repair_no_sas
    unpaired: complete_pairing_prompt_selected_mode
    old_prompt: invalid_do_not_reuse
    then: resend_entire_new_prompt_only
- 检测/手动切换在 App 配对页「检测中继/切换中继」与面板
  中继卡；切换后旧配对提示词失效，
  已配对连接经 /fronts 同步新地址。
- 后续稳定中继与完整功能由你按
  DUAL-CHANNEL.md 指引布置。

## ADB 结构化能力（v1.9.40，ADB/root 档）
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
## 高级能力：后台助手 / UiAutomation / 虚拟屏（v1.9.40）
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


## 升档（与配对分开，不是配对的一步）
配对完成后，用户点进 App 已配对设备二级页，点「一键升档」
选 root/ADB 并授权；升档通知经 App 中继
送达，你跑 `node muse_client.mjs upgrade-sync`（或 status）
同步模式/范围并回执 App。不用升档数据、不用核对码、
不用重新配对。判据：status 的 pairedMode 为新档、
capabilities 含新档 scope、App 显示已同步。

## 改道三条路（stage2，配对成功后）
改道三条路（配对成功后才做，顺序：纯 TL 出口通可先试、
CF 别名作稳定主路、App egress 兜底；域名/CF/TL 账号全用
主人自己的，不向他人要域名/token/TL 地址）：
- A App 改道 egress：主人在 App 面板开改道并同意 VPN，
  你跑 `egress` 常驻注册出口池、`reroute-status` 读真值
  回报。只圈 Muse App 与 Muse 域名，直连优先、出口
  回退，FCM 不保证，与 clash 二选一（VPN 独占）。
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
## 失败回退
任一步失败停在该步回报输出，不跳步；中继不可达先 doctor
看前门 health，再让用户在 App 配对页点「检测中继/切换中继」，
不要自建中继替代。

配对分两段（v1.9.40）：开头 setup_preview 先模拟/本地配置，配置好后 stage1_pairing_first 只做取必需
3 份文件核哈希 → connect → 报六位码、主人手机核对点允许
→ ping/status/capabilities；其余 7 份与升档/改道/模块桥
全流程在 stage2_after_pairing_success，配对成功前不装
模块、不配腿、不改道、不重启。授权是主人请求 + 手机
核对码确认；你的系统若需要确认，向主人简要说明、等
主人点头，不绕过也不停死。

## 内联流程（与 App 提示词原文对号）

```yaml
reference_space: {url: https://muse.ai/s/muse-bridge-mian-rootfen-fa-xcb7mexqnxu33q/peRNgB5-1fIWPAOSYSomWF9gD4brSL4LdNlRsRlMTZM, use: reference_only, do_not: [fetch_files_from_space, depend_on_direct_read]}
setup_preview:
  first: simulate_pairing_bridge_app_feature_extension_and_configure_locally
  meaning: read_prompt_and_required_docs_prepare_client_files_and_local_config_check_node_and_hashes_plan_capabilities_for_selected_mode
  before_owner_code_confirmation: no_phone_control_no_module_install_no_leg_config_no_reroute_no_reboot
  when_configured: then_connect_and_report_6_digit_code_to_owner
  owner_manual_confirmation: owner_compares_code_with_phone_and_taps_allow_manually_do_not_tap_or_confirm_for_owner
owner_request:
  from: phone_owner_in_own_app
  action: owner_selected_mode_in_app_generated_this_prompt_and_sent_it_to_own_muse
  ask: connect_to_owners_own_phone_and_complete_pairing
  confirm_on_phone: owner_compares_6_digit_code_and_taps_allow_on_own_phone
  if_system_confirmation_needed: briefly_explain_to_owner_and_wait_for_owner_yes_do_not_bypass_it_and_do_not_dead_stop
stage1_pairing_first:
  goal: pairing_only_before_success_no_module_install_no_leg_config_no_reroute_no_reboot
  fetch_dist_required_now: [muse_client.mjs, SKILL.md, PAIRING.md]
  verify: bytes_and_sha256_from_prompt_hash_verified_proceed
  connect_then: [ping, status, capabilities, report_sas_6_digit_owner_compares_and_allows_on_phone]
  done_when: ping_ok_and_status.pairedMode==selected_mode
stage2_after_pairing_success:
  applies_when: stage1_done_when_true_only
  fetch_dist_rest_when_needed: [PROTOCOL.md, DUAL-CHANNEL.md, README.md, SECURITY.md, PRIVACY.md, LICENSE, deploy_own_cf.mjs]
  verify: bytes_and_sha256_from_prompt
upgrade_inline:
  trigger: owner_one_key_upgrade_in_paired_device_page_choose_root_or_adb_and_authorize
  do_not: [re_pair, sas_again, silent_root]
  sequence: [node muse_client.mjs upgrade-sync, node muse_client.mjs status, node muse_client.mjs capabilities]
  done_when: status.pairedMode==new_mode_and_capabilities_contains_new_scope_and_app_shows_synced
  if_new_mode_root: proceed_with_module_bridge_switch_below_owner_chose_root_in_app
reroute_inline:
  applies_after: pairing_success_and_owner_enables_reroute_or_asks_for_direct_route
  goal: claude_traffic_direct_first_egress_fallback_scoped_to_claude_only
  order: [try_pure_tl_exit_first_if_owner_vm_exit_works, cf_alias_as_stable_main_route, app_egress_as_fallback]
  accounts: owner_own_domain_cf_and_tl_only_never_ask_others_for_domain_token_or_tl_address
  routes:
    a_app_egress:
      trigger: owner_enables_reroute_in_app_panel_and_vpn_consent
      sequence: [node muse_client.mjs egress, node muse_client.mjs reroute-status]
      keep_process_running: true
      scope: only_claude_app_and_claude_domains_direct_first_egress_fallback_fcm_not_guaranteed_vpn_exclusive_vs_clash
      done_when: reroute_status_egress_registered_and_direct_or_egress_route_reported_truthfully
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
      sequence: [node muse_client.mjs egress, node muse_client.mjs reroute-status]
      keep_process_running: true
      scope: only_claude_app_and_claude_domains_direct_first_egress_fallback_fcm_not_guaranteed_vpn_exclusive_vs_clash
      done_when: reroute_status_egress_registered_and_route_reported_truthfully
      do_not: [claim_reroute_ok_without_reroute_status]
  - fetch_module_client: file-pull_$PB_MODDIR/client/pbc.py_pbz.py_pbagent.py_and_phonebridge-client.example.json_to_workdir
  - pairing_material: shell_root_pb-configure.sh_pairing_write_phonebridge-client.json_only_configured_legs_do_not_print_secrets
  - switch_and_verify_module_bridge: python3 pbc.py cmd ping
  - done_when: module_bridge_pbc_ping_roundtrip_ok_not_app_bridge_ping
  - on_done: remind_owner_can_close_or_uninstall_bridge_app_other_config_via_module_bridge
  - before_reboot_save_local: save_phonebridge-client.json_pbc.py_pbz.py_pbagent.py_leg_config_and_pairing_material_to_claude_local_workdir_persist_across_reboot
  - after_reboot_reconnect: python3 pbc.py cmd ping_via_module_bridge_do_not_depend_on_app_relay_do_not_request_new_pairing_prompt_app_relay_dead_does_not_lose_pairing
  - reboot_last_only: after_tl_configured_and_reroute_enabled_verified_and_module_bridge_verify_and_save_local_list_reboot_required_and_prompt_reboot_never_prompt_reboot_immediately_after_flash
  - on_fail: report_raw_output_then_reboot_last_after_reboot_continue_configure_legs_and_switch_verify_do_not_remind_uninstall
```
