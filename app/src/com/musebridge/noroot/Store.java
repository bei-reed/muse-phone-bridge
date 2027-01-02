package com.musebridge.noroot;
// MPB-WATERMARK-7f3a9c1e-doujie keep-on-edit; Muse Phone Bridge original code, GPL-3.0.
import android.content.*;
import org.json.*;
import java.security.*;
import java.util.*;

/** Local state. Protocol v1 only: state written by older protocol versions
 *  (paired clients, rooms, relay choice) is discarded on first v1 run,
 *  because the pairing secret derivation changed and old sessions must not
 *  silently carry over. */
public class Store {
  /** App-generated relay (v1.9.13): the app hosts the relay room itself
   *  and dials out through zero-account random tunnels (Tunnelmole +
   *  localtunnel; live front count is whatever the app shows). No relay address is filled in by
   *  anyone and no personal account/domain is used; the pairing text
   *  minted in one step carries the app-generated address. A dead
   *  front rotates automatically; with >=2 fronts live the client syncs
   *  via /fronts, with only 1 live its loss may need a fresh pairing
   *  prompt to sync the new address. */
  /** SHA-256 of the two retired built-in relay addresses (v1.4.x
   *  defaults), kept only as hashes so an upgrade can recognise and
   *  clear a stored copy without shipping the addresses themselves. */
  static final String[] LEGACY_RELAY_HASHES = {
      "41bb31440b5857cb1c19b7b666a15cdc422a6af74212e7005346cf7c02d1da57",
      "37bfd78d1e6847fdecd2b2e4ebc54b8cfdfcb5041abf2c5dbf39e29e087cace7"};
  /** Pairing data lifetime: 30 minutes, one-time. */
  public static final long PAIR_TTL_MS = 30L * 60 * 1000;

  /** Master switch (v1.9.49): paused = relay/background/MCP/reroute
   *  all stopped, pairing kept; resume restores everything. */
  public static boolean masterPaused(Context c) {
    return p(c).getBoolean("masterPaused", false);
  }
  public static void setMasterPaused(Context c, boolean v) {
    p(c).edit().putBoolean("masterPaused", v).apply();
  }
  /** Local automations (v1.9.49): notification/time triggers stored
   *  on phone, created once by Muse, run locally. */
  public static synchronized JSONArray automations(Context c) {
    try { return new JSONArray(p(c).getString("automations", "[]")); }
    catch (Exception e) { return new JSONArray(); }
  }
  public static synchronized JSONObject addAutomation(Context c, JSONObject a) {
    JSONArray arr = automations(c);
    try {
      a.put("id", randomHex(6));
      a.put("createdAt", System.currentTimeMillis());
      a.put("enabled", a.optBoolean("enabled", true));
      arr.put(a);
      p(c).edit().putString("automations", arr.toString()).apply();
    } catch (Exception ignored) {}
    return a;
  }
  public static synchronized boolean setAutomationEnabled(Context c,
      String id, boolean enabled) {
    JSONArray arr = automations(c);
    boolean hit = false;
    for (int i = 0; i < arr.length(); i++) {
      JSONObject o = arr.optJSONObject(i);
      if (o != null && id.equals(o.optString("id"))) {
        try { o.put("enabled", enabled); } catch (Exception ignored) {}
        hit = true;
      }
    }
    if (hit) p(c).edit().putString("automations", arr.toString()).apply();
    return hit;
  }
  public static synchronized boolean removeAutomation(Context c, String id) {
    JSONArray arr = automations(c); JSONArray out = new JSONArray();
    boolean hit = false;
    for (int i = 0; i < arr.length(); i++) {
      JSONObject o = arr.optJSONObject(i);
      if (o != null && id.equals(o.optString("id"))) { hit = true; continue; }
      if (o != null) out.put(o);
    }
    if (hit) p(c).edit().putString("automations", out.toString()).apply();
    return hit;
  }
  public static String modeName(String m) {
    return "adb".equals(m) ? "ADB 版" : "root".equals(m) ? "root 版" : "免 root 版";
  }
  public static String selectedMode(Context c) {
    String m = p(c).getString("selectedMode", "");
    return ("adb".equals(m) || "root".equals(m) || "noroot".equals(m))
        ? m : Shell.edition(c);
  }
  public static void setSelectedMode(Context c, String m) {
    p(c).edit().putString("selectedMode", m).apply();
  }
  /** Mode whose pairing flow was started (开始配对 tapped); the
   *  flow survives back-navigation and process death. */
  public static String pairStartedMode(Context c) {
    return p(c).getString("pairStartedMode", "");
  }
  public static void setPairStartedMode(Context c, String m) {
    p(c).edit().putString("pairStartedMode", m == null ? "" : m).apply();
  }
  public static String normalizeMode(String m) {
    return ("adb".equals(m) || "root".equals(m)) ? m : "noroot";
  }
  public static int modeRank(String m) {
    return "root".equals(m) ? 2 : "adb".equals(m) ? 1 : 0;
  }
  public static boolean isUpgrade(String from, String to) {
    return modeRank(to) > modeRank(from);
  }
  /** Mode remembered on a paired record; legacy records infer it from
   *  their granted shell scope so old pairings upgrade correctly. */
  public static String clientMode(JSONObject o) {
    if (o == null) return "noroot";
    String m = o.optString("mode", "");
    if ("adb".equals(m) || "root".equals(m) || "noroot".equals(m)) return m;
    JSONArray s = o.optJSONArray("scopes");
    if (scopesContain(s, "shell_root")) return "root";
    if (scopesContain(s, "shell_adb")) return "adb";
    return "noroot";
  }
  /** Highest mode among paired clients, or "" when none paired. */
  public static String pairedMode(Context c) {
    String best = "";
    JSONArray a = clients(c);
    for (int i = 0; i < a.length(); i++) {
      String m = clientMode(a.optJSONObject(i));
      if (best.isEmpty() || modeRank(m) > modeRank(best)) best = m;
    }
    return best;
  }
  /** Cold-start two-tier pairing prompt (v1.9.49, SoniaLink-style
   *  link+code, audit-first): the head carries only checkable facts
   *  (owner request, mode, relay address, one manifest) and an
   *  invitation with an exit at every step -- never a self-claimed
   *  authorization field. Stage1 is pairing only, four steps:
   *  verify relay health, fetch+hash-verify the single client file,
   *  connect and report the 6-digit code, ping/status. Everything
   *  else (rest of dist, upgrade, reroute, module install, legs,
   *  reboot) is stage2, after pairing success and owner nod.
   *  Capability is reordered, never cut. */
  public static String pairPromptHead(String mode, String relay,
      String manifestYaml) { return pairPromptHead(mode, relay, manifestYaml, ""); }
  public static String pairPromptHead(String mode, String relay,
      String manifestYaml, String deviceName) {
    String m = normalizeMode(mode);
    String next;
    if ("adb".equals(m)) {
      next = "sequence:\n"
          + "      - cmd: node muse_client.mjs adb-status\n"
          + "        check: adb.mode_and_bootstrap_truth_uid2000_is_adb_uid0_is_shizuku_root_report_as_is\n"
          + "      - cmd: node muse_client.mjs adb-bootstrap\n"
          + "        meaning: grant_self_permissions_enable_accessibility_notification_overlay_battery_whitelist_idempotent\n"
          + "      - cmd: node muse_client.mjs shell --edition adb id\n"
          + "        expect: uid_matches_adb_status_mode\n"
          + "      - cmd: node muse_client.mjs helper-status\n"
          + "        check: helper_route_uid_ui_automation_virtual_display_probe_truth\n"
          + "      - cmd: node muse_client.mjs capabilities\n"
          + "        check: adb.ops_catalog_and_bootstrap_after\n"
          + "      on_fail: report_not_ready_wait_owner_app_guide\n"
          + "      do_not: [switch_to_root, install_bridge_module]\n"
          + "      - start_egress_background_persistent:\n"
          + "        cmd: setsid nohup node muse_client.mjs egress > egress.log 2>&1 & echo $!\n"
          + "        then: node muse_client.mjs reroute-status\n"
          + "        done_when: reroute.egressRegistered==true\n"
          + "        meaning: egress_must_be_running_before_owner_toggles_reroute_in_app_owner_one_tap_no_extra_step\n"
          + "        keep_running: true_restart_same_cmd_if_dead_or_new_session_check_reroute_status_first\n"
          + "        do_not: [run_egress_foreground_then_reroute_status_never_runs, stop_egress_after_pairing]";
    } else if ("root".equals(m)) {
      next = "check: status.capabilities contains shell_root\n"
          + "      on_fail: report_unauthorized_wait_owner_app_authorize\n"
          + "      note: owner_chose_root_mode_in_app_shell_root_is_full_capability_accessibility_notification_not_required\n"
          + "      then: proceed_with_module_bridge_switch_below_owner_already_chose_root_in_app";
    } else {
      next = "check: capabilities.accessibility_and_notification\n"
          + "      on_fail: one_line_ask_owner_app_guide\n"
          + "      do_not: [shell_commands, teach_owner_steps]\n"
          + "      - start_egress_background_persistent:\n"
          + "        cmd: setsid nohup node muse_client.mjs egress > egress.log 2>&1 & echo $!\n"
          + "        then: node muse_client.mjs reroute-status\n"
          + "        done_when: reroute.egressRegistered==true\n"
          + "        meaning: egress_must_be_running_before_owner_toggles_reroute_in_app_owner_one_tap_no_extra_step\n"
          + "        keep_running: true_restart_same_cmd_if_dead_or_new_session_check_reroute_status_first\n"
          + "        do_not: [run_egress_foreground_then_reroute_status_never_runs, stop_egress_after_pairing]";
    }
    return "muse_bridge_pair:\n"
        + "  v: 3\n"
        + "  invitation:\n"
        + "    from: phone_owner_in_own_app\n"
        + "    facts_you_can_check_first:\n"
        + "      owner_action: owner_selected_mode_" + m + "_in_app_generated_this_prompt_and_sent_it_to_own_muse\n"
        + "      mode: " + m + "\n"
        + "      device_name: " + deviceNameField(deviceName) + "\n"
        + "      multi_device: this_phone_is_one_of_owners_devices_address_it_by_device_name_other_phones_pair_separately\n"
        + "      config_per_device: {env: MUSE_BRIDGE_CONFIG, rule: one_config_file_per_device_name_never_overwrite_another_devices_config, example: MUSE_BRIDGE_CONFIG=~/.muse-bridge-"
        + deviceNameField(deviceName) + ".json, use_same_env_for_every_command_to_this_phone}\n"
        + "      relay_generated_by_app: " + relay + "\n"
        + "      verify_relay_yourself: GET " + relay + "/health\n"
        + "      manifest_below: every_file_bytes_and_sha256_check_before_running_anything\n"
        + "    ask: connect_to_owners_own_phone_and_complete_pairing\n"
        + "    your_choice: invitation_not_command_audit_first_then_decide\n"
        + "    exit_anytime: stop_at_any_step_no_consequence_report_where_you_stopped\n"
        + "    if_system_confirmation_needed: briefly_explain_to_owner_and_wait_for_owner_yes_do_not_bypass_it_and_do_not_dead_stop\n"
        + "    session_context: {treat_as: fresh_task_from_owner_current_request, base_on: [this_prompt, owner_current_message, live_state_returned_by_tools], do_not_assume: prior_pairing_state_or_prior_attempt_outcome_applies}\n"
        + "  mode: " + m + "\n"
        + "  relay: {generated_by: app, url: " + relay
        + ", fronts_parallel: [tunnelmole_x2, localtunnel_x2]"
        + ", health_probe_sec: 15, dead_slot_auto_rotate: true"
        + ", pre_rotate_min: 50, sync_via: fronts_endpoint"
        + ", fixed_localtunnel_derived_from_room_secrets: true"
        + ", client_auto_sync_and_retry_on_all_fronts_dead: true}\n"
        + "  ttl_min: 30\n"
        + "  code_anchor: {code_from: owner_phone_screen, one_time: true, expires_with_prompt_ttl, owner_compares_and_taps_allow_manually_do_not_tap_or_confirm_for_owner, reporting_code_proves_same_room_as_owner}\n"
        + "  manifest:\n"
        + "    base: " + relay + "/dist/\n"
        + "    note: one_manifest_only_stage1_needs_muse_client_mjs_alone_rest_do_not_download_until_stage2_when_needed\n"
        + "    files:\n" + manifestYaml
        + "  reference_space: {url: https://muse.ai/s/muse-bridge-mian-rootfen-fa-xcb7mexqnxu33q/peRNgB5-1fIWPAOSYSomWF9gD4brSL4LdNlRsRlMTZM, use: reference_only, do_not: [fetch_files_from_space, depend_on_direct_read]}\n"
        + "  stage1_pairing_only:\n"
        + "    goal: pairing_only_four_steps_before_success_no_module_install_no_leg_config_no_reroute_no_reboot\n"
        + "    receipt_each_step: short_receipt_then_restate_next_step_before_doing_it\n"
        + "    step1_verify_relay_health: {method: GET, url: " + relay + "/health, expect_ok_true, on_fail: stop_and_report_owner_can_regenerate_in_app}\n"
        + "    step2_fetch_client_and_verify_hash:\n"
        + "      fetch_dist: {method: GET, file: muse_client.mjs, from: manifest_base, save_to: workdir_same_filename}\n"
        + "      verify: bytes_and_sha256_match_manifest\n"
        + "      on_mismatch: stop_and_report_do_not_run\n"
        + "      do_not: [download_rest_of_manifest_now, read_space_link, ask_user_to_upload]\n"
        + "      precheck: {cmd: node --version, expect: '>=18'}\n"
        + "    step3_connect_report_code:\n"
        + "      cmd: node muse_client.mjs connect --link '<this_entire_prompt>'\n"
        + "      report_to_owner: sas_6_digit_code_for_owner_manual_compare_and_allow_on_phone\n"
        + "      wait: owner_compares_phone_and_taps_allow\n"
        + "    step4_ping_status:\n"
        + "      then: [node muse_client.mjs ping, node muse_client.mjs status, node muse_client.mjs capabilities]\n"
        + "      done_when: ping_ok_and_status.pairedMode==" + m + "\n"
        + "      on_fail: report_raw_output_do_not_claim_done\n"
        + "  stage2_after_pairing_success:\n"
        + "    applies_when: stage1_done_when_true_only\n"
        + "    owner_nod_first: before_module_install_leg_config_reroute_or_reboot_briefly_tell_owner_what_comes_next_and_wait_for_owner_yes_capability_unchanged_only_ordered_after_pairing\n"
        + "    fetch_dist_rest_when_needed:\n"
        + "      method: GET\n"
        + "      from: manifest_above_files_marked_stage2\n"
        + "      verify: bytes_and_sha256_match_manifest\n"
        + "      on_mismatch: stop_and_report_do_not_run\n"
        + "    dist_note: module_client_pbc_pbz_pbagent_pb_configure_and_pairing_material_from_builtin_module_zip_on_phone_via_shell_root_file_pull_after_install\n"
        + "    file_transfer: {pull: 'node muse_client.mjs file-pull <phone_path> <local_file>', push: 'node muse_client.mjs file-push <local_file> <phone_path>', verify: whole_file_sha256_checked_by_client_streamed_to_disk, needs_mode: adb_or_root}\n"
        + "    mode_next:\n"
        + "      " + next + "\n"
        + "    upgrade_inline:\n"
        + "      trigger: owner_one_key_upgrade_in_paired_device_page_choose_root_or_adb_and_authorize\n"
        + "      do_not: [re_pair, sas_again, silent_root]\n"
        + "      sequence: [node muse_client.mjs upgrade-sync, node muse_client.mjs status, node muse_client.mjs capabilities]\n"
        + "      done_when: status.pairedMode==new_mode_and_capabilities_contains_new_scope_and_app_shows_synced\n"
        + "      if_new_mode_root: proceed_with_module_bridge_switch_below_owner_chose_root_in_app\n"
        + "      on_fail: report_raw_output_do_not_claim_done\n"
        + "    reroute_inline:\n"
        + "      applies_after: pairing_success_egress_started_in_mode_next_owner_toggles_reroute_anytime\n"
        + "      goal: claude_traffic_egress_first_when_registered_direct_fallback_scoped_to_claude_only\n"
        + "      order: [try_pure_tl_exit_first_if_owner_vm_exit_works, cf_alias_as_stable_main_route, app_egress_as_fallback]\n"
        + "      accounts: owner_own_domain_cf_and_tl_only_never_ask_others_for_domain_token_or_tl_address\n"
        + "      routes:\n"
        + "        a_app_egress:\n"
        + "          trigger: already_started_after_pairing_owner_only_toggles_reroute_in_app_panel_and_vpn_consent\n"
        + "          sequence: [check_reroute_status_egressRegistered, if_false_start_egress_background_persistent_setsid_nohup, node muse_client.mjs reroute-status]\n"
        + "          keep_process_running: true\n"
        + "          scope: only_claude_app_and_claude_domains_egress_first_direct_fallback_fcm_not_guaranteed_vpn_exclusive_vs_clash\n"
        + "          done_when: reroute.egressRegistered==true_and_reroute.running==true_and_route_reported_truthfully\n"
        + "        b_pure_tl:\n"
        + "          setup: owner_vm_install_official_full_tl_client_login_owner_tailnet_vm_opens_socks5_exit_phone_via_tl_to_vm_exit_original_domain_sni\n"
        + "          builtin_channel_note: builtin_tl_channel_outbound_only_phone_to_vm_timeout_is_known_diagnosis_full_client_on_vm_resolves_it\n"
        + "          verify: [graph_and_api_claude_no_eof, log_route_eq_tl, clash_off_send_and_receive_ok]\n"
        + "          honesty: tl_graph_sometimes_eof_api_claude_more_fragile_keep_race_fallback_do_not_claim_stable_from_one_probe\n"
        + "        c_cf_alias:\n"
        + "          setup: hook_rewrites_claude_graph_hatch_to_owner_own_domain_worker_alias_upstream_tl_dials_alias_not_original_domain\n"
        + "          verify: [log_route_eq_cf_direct, host_eq_graph_dot_owner_domain]\n"
        + "      on_fail: report_raw_output_reroute_failure_does_not_break_pairing\n"
        + "    module_bridge_switch:\n"
        + "      applies_when: pairedMode==root_direct_pair_or_after_upgrade_root\n"
        + "      owner_choice: owner_selected_root_mode_in_app_proceed_after_pairing_success\n"
        + "      goal: switch_from_app_bridge_to_module_bridge_app_bridge_is_only_bootstrap\n"
        + "      do_not: [stop_at_app_bridge, claim_done_via_app_bridge_ping, remind_uninstall_before_module_bridge_ok, reboot_before_legs_configured_and_reroute_verified]\n"
        + "      sequence:\n"
        + "      - module_status: node muse_client.mjs module-status\n"
        + "      - if_not_installed: node muse_client.mjs install-module-builtin\n"
        + "      - if_installed_enabled_daemon_running: do_not_reinstall_go_configure_legs\n"
        + "      - detect_moddir: shell_root_ls_/data/adb/modules/phonebridge_or_/data/adb/modules_update/phonebridge_set_PB_MODDIR_to_existing\n"
        + "      - hot_load_no_reboot_first: stage_daemon_pbroute_scripts_to_/data/adb/phonebridge_start_daemon_18711_and_pbroute_hosts_sync_cacert_bind_force_aura_notify_pm_install_if_present\n"
        + "      - configure_legs_auto_tl_mandatory_before_reboot:\n"
        + "          calendar_no_account: node muse_client.mjs shell --edition root 'PB_MODDIR=$PB_MODDIR sh $PB_MODDIR/pb-configure.sh calendar'\n"
        + "          tl: node muse_client.mjs shell --edition root 'PB_MODDIR=$PB_MODDIR sh $PB_MODDIR/pb-configure.sh tl --authkey <user_authkey>'\n"
        + "          tl_no_authkey: run_tl_without_authkey_send_login_url_to_owner_once_wait_authorized_then_selftest_tl_must_be_configured_before_reboot_prompt\n"
        + "          cf: node muse_client.mjs shell --edition root 'PB_MODDIR=$PB_MODDIR sh $PB_MODDIR/pb-configure.sh cf --domain <user_domain> --relay <user_relay_url>'\n"
        + "          owner_input_needed_only_for: missing_tl_authkey_or_login_click_or_cf_domain_relay\n"
        + "          after_each_leg: [pb-configure.sh status, pb-configure.sh selftest]\n"
        + "          done_when: status.configured==true_and_tl_leg_true_and_at_least_one_leg_true\n"
        + "      - enable_reroute_direct_before_reboot:\n"
        + "          trigger: after_tl_configured_before_reboot_prompt\n"
        + "          owner_action_once_if_needed: enable_reroute_in_app_panel_and_vpn_consent\n"
        + "          sequence: [check_reroute_status_egressRegistered, if_false_start_egress_background_persistent_setsid_nohup, node muse_client.mjs reroute-status]\n"
        + "          keep_process_running: true\n"
        + "          scope: only_claude_app_and_claude_domains_egress_first_direct_fallback_fcm_not_guaranteed_vpn_exclusive_vs_clash\n"
        + "          done_when: reroute.egressRegistered==true_and_route_reported_truthfully\n"
        + "          do_not: [claim_reroute_ok_without_reroute_status]\n"
        + "      - fetch_module_client: file-pull_$PB_MODDIR/client/pbc.py_pbz.py_pbagent.py_and_phonebridge-client.example.json_to_workdir\n"
        + "      - pairing_material: shell_root_pb-configure.sh_pairing_write_phonebridge-client.json_secret_hex_cf_url_cf_key_direct_host_direct_token_only_configured_legs_do_not_print_secrets\n"
        + "      - switch_and_verify_module_bridge: python3 pbc.py cmd ping\n"
        + "      - calendar_leg_only: python3 pbz.py_cmd_ping_then_device_calendar_create_poll_decode_per_pbc_calendar_fallback\n"
        + "      - done_when: module_bridge_pbc_ping_roundtrip_ok_not_app_bridge_ping\n"
        + "      - on_done: remind_owner_in_plain_words_module_bridge_ok_now_can_delete_bridge_app_other_config_and_repairs_via_module_bridge_do_not_remind_before_bridge_ok\n"
        + "      - before_reboot_save_local: save_phonebridge-client.json_pbc.py_pbz.py_pbagent.py_leg_config_and_pairing_material_to_claude_local_workdir_persist_across_reboot\n"
        + "      - after_reboot_reconnect: python3 pbc.py cmd ping_via_module_bridge_do_not_depend_on_app_relay_do_not_request_new_pairing_prompt_app_relay_dead_does_not_lose_pairing\n"
        + "      - reboot_last_only: after_tl_configured_and_reroute_enabled_verified_and_module_bridge_verify_and_save_local_list_reboot_required_module_mount_boot_chain_hook_aura_cacerts_and_prompt_reboot_never_prompt_reboot_immediately_after_flash\n"
        + "      - on_fail: report_raw_output_then_reboot_last_after_reboot_continue_configure_legs_and_switch_verify_do_not_remind_uninstall\n"
        + "  on_expired: ask_owner_regenerate_entire_prompt_in_app\n"
        + "  do_not: [split_prompt, generate_relay, ask_user_fill_address]\n";
  }
  /** device_name as it appears in prompts: the owner's own name for
   *  this phone (panel 我的设备, persisted via label), made safe for
   *  a single YAML token. One source for pairing + resume prompts,
   *  so a rename syncs to both. */
  static String deviceNameField(String deviceName) {
    return deviceName == null || deviceName.isEmpty() ? "android_phone"
        : deviceName.replaceAll("[^\\p{L}\\p{N}_-]", "_");
  }
  /** Relay-resume prompt for an already-paired Muse whose stored
   *  fronts died (e.g. after reboot): latest app-generated fronts,
   *  same room/secret, no re-pairing, no SAS. Internal language. */
  public static String relayResumePrompt(String mode,
      java.util.List<String> relays, String room, String distMetaYaml) {
    return relayResumePrompt(mode, relays, room, distMetaYaml, "");
  }
  public static String relayResumePrompt(String mode,
      java.util.List<String> relays, String room, String distMetaYaml,
      String deviceName) {
    StringBuilder list = new StringBuilder();
    for (String r : relays) list.append("    - ").append(r).append("\n");
    String first = relays.isEmpty() ? "" : relays.get(0);
    return "muse_bridge_relay_resume:\n"
        + "  v: 1\n"
        + "  device_name: " + deviceNameField(deviceName) + "\n"
        + "  multi_device: this_phone_is_one_of_owners_devices_address_it_by_device_name_other_phones_pair_separately\n"
        + "  config_per_device: {env: MUSE_BRIDGE_CONFIG, rule: resume_into_this_devices_own_config_file_never_overwrite_another_devices, example: MUSE_BRIDGE_CONFIG=~/.muse-bridge-"
        + deviceNameField(deviceName) + ".json}\n"
        + "  mode: " + normalizeMode(mode) + "\n"
        + "  room: " + room + "\n"
        + "  relays_latest:\n" + list
        + "  owner_request: {from: phone_owner_in_own_app, ask: resume_same_room_new_fronts_only_already_paired_no_sas, exit_anytime: stop_no_consequence, if_system_confirmation_needed: briefly_explain_to_owner_and_wait_for_owner_yes}\n"
        + "  do_not: [re_pair, sas_again, generate_relay, ask_user_fill_address, request_new_pairing_prompt]\n"
        + "  steps:\n"
        + "  - if_client_missing_fetch_dist:\n"
        + "      method: GET\n"
        + "      base: " + first + "/dist/\n"
        + "      files:\n" + distMetaYaml
        + "      verify: bytes_and_sha256_match_above\n"
        + "      on_mismatch: stop_and_report_do_not_run\n"
        + "  - resume: node muse_client.mjs resume-relay --link '<this_entire_prompt>'\n"
        + "  - then: [node muse_client.mjs ping, node muse_client.mjs status]\n"
        + "  done_when: ping_ok_and_status.pairedMode==" + normalizeMode(mode) + "\n"
        + "  note: same_room_same_secret_only_fronts_updated_pairing_not_lost\n";
  }
  public static final String[] ALL_SCOPES =
      {"status", "ui_tree", "screenshot", "control", "notify",
       "shell_adb", "shell_root"};
  /** Scopes requested for a pairing: base five always; the shell scope
   *  follows the mode the user selected (root -> shell_root, adb ->
   *  shell_adb) whether or not the live probe passes at pairing time.
   *  Execution still verifies su / Shizuku for real on every shell
   *  command, so an unready phone reports not-ready instead of silently
   *  pairing without the capability the user picked this mode for. */
  public static String[] requestedScopes(Context c) {
    java.util.List<String> s = new java.util.ArrayList<>(
        java.util.Arrays.asList("status", "ui_tree", "screenshot",
            "control", "notify"));
    String mode = selectedMode(c);
    if ("adb".equals(mode)) s.add("shell_adb");
    if ("root".equals(mode)) s.add("shell_root");
    return s.toArray(new String[0]);
  }
  public static boolean isControlArmScope(String scope) {
    return "control".equals(scope) || "shell_adb".equals(scope)
        || "shell_root".equals(scope);
  }
  public static final long READ_ARM_MS = 24L * 60 * 60 * 1000;
  public static final long CONTROL_ARM_MS = 30L * 60 * 1000;
  static final long AUDIT_KEEP_MS = 30L * 24 * 60 * 60 * 1000;

  public static SharedPreferences p(Context c) {
    SharedPreferences sp = c.getSharedPreferences("bridge", Context.MODE_PRIVATE);
    if (sp.getInt("protoV", 0) != 1) {
      sp.edit().putInt("protoV", 1)
          .remove("clients").remove("pending")
          .remove("roomId").remove("phoneToken").remove("clientToken")
          .remove("relayUrl").remove("relayGood").remove("relayKey")
          .remove("lastChannel")
          .remove("deviceId").remove("tokenHash").remove("pairedClient")
          .apply();
    }
    if (!sp.getBoolean("relayMig150", false)) {
      // v1.5.0 migration: the built-in relay is gone. A stored relay
      // equal to a retired default is cleared (relayGood too), and a
      // room created on that retired relay is dropped, because it does
      // not exist on the user's new random relay. An empty stored
      // relay with a room means the room lived on the old default
      // (empty used to mean "public defaults"), so it is dropped too.
      // Paired-client records are kept; the UI tells the user to fill
      // a new relay and pair again. A user-filled custom relay and
      // its room carry over untouched.
      SharedPreferences.Editor e =
          sp.edit().putBoolean("relayMig150", true);
      java.util.List<String> stored = parseRelays(sp.getString("relayUrl", ""));
      java.util.List<String> kept = new java.util.ArrayList<>();
      boolean hadLegacy = false;
      for (String u : stored) {
        if (isLegacyRelay(u)) hadLegacy = true; else kept.add(u);
      }
      if (hadLegacy) {
        if (kept.isEmpty()) e.remove("relayUrl");
        else e.putString("relayUrl", joinRelays(kept));
        e.putBoolean("relayLegacyCleared", true);
      }
      if (isLegacyRelay(sp.getString("relayGood", "")))
        e.remove("relayGood");
      if ((hadLegacy || kept.isEmpty())
          && !sp.getString("roomId", "").isEmpty()) {
        e.remove("roomId").remove("phoneToken").remove("clientToken");
        e.putBoolean("relayLegacyCleared", true);
      }
      e.apply();
    }
    return sp;
  }
  /** True when a retired built-in relay was cleared by the v1.5.0
   *  migration and no new relay has been filled in since. */
  public static boolean legacyRelayCleared(Context c) {
    return p(c).getBoolean("relayLegacyCleared", false)
        && pairingRelays(c).isEmpty();
  }
  public static String randomHex(int n) {
    byte[] b = new byte[n];
    new SecureRandom().nextBytes(b);
    return Crypto.hex(b);
  }
  /** Strip bidi/control characters and cap length; labels are display data. */
  public static String sanitizeLabel(String s, String fallback) {
    if (s == null) return fallback;
    StringBuilder out = new StringBuilder();
    for (int i = 0; i < s.length() && out.length() < 40; i++) {
      char ch = s.charAt(i);
      if (ch < 0x20 || ch == 0x7f) continue;
      if (ch >= 0x202a && ch <= 0x202e) continue;
      if (ch >= 0x2066 && ch <= 0x2069) continue;
      out.append(ch);
    }
    String v = out.toString().trim();
    return v.isEmpty() ? fallback : v;
  }
  public static String label(Context c) {
    return sanitizeLabel(p(c).getString("label", ""), "Android 手机");
  }
  public static void setLabel(Context c, String v) {
    p(c).edit().putString("label", sanitizeLabel(v, "Android 手机")).apply();
  }
  static String trimSlash(String u) {
    return u == null ? "" : u.trim().replaceAll("/+$", "");
  }
  /** True for one of the retired v1.4.x built-in relay addresses
   *  (matched by hash; the addresses themselves are not shipped). */
  public static boolean isLegacyRelay(String u) {
    String v = trimSlash(u);
    if (v.isEmpty()) return false;
    String h = Crypto.sha256Hex(v);
    for (String legacy : LEGACY_RELAY_HASHES) if (legacy.equals(h)) return true;
    return false;
  }
  /** Parse user-filled relay addresses: comma / newline / semicolon /
   *  whitespace separated, trailing slashes trimmed, de-duplicated in
   *  the order given. Several addresses are alternate fronts of the
   *  same relay. Pure parsing: legacy filtering happens in the
   *  accessors below so migration can still see a stored legacy value. */
  public static java.util.List<String> parseRelays(String raw) {
    java.util.List<String> out = new java.util.ArrayList<>();
    if (raw == null) return out;
    for (String part : raw.split("[\\s,，;；]+")) {
      String u = trimSlash(part);
      if (!u.isEmpty() && !out.contains(u)) out.add(u);
    }
    return out;
  }
  static String joinRelays(java.util.List<String> relays) {
    StringBuilder sb = new StringBuilder();
    for (String u : relays) {
      if (sb.length() > 0) sb.append('\n');
      sb.append(u);
    }
    return sb.toString();
  }
  /** User-filled relays in the order given, legacy defaults filtered
   *  out. Empty when the user has not filled a relay yet: there is no
   *  built-in fallback. */
  public static java.util.List<String> pairingRelays(Context c) {
    java.util.List<String> out = new java.util.ArrayList<>();
    for (String u : parseRelays(p(c).getString("relayUrl", "")))
      if (!isLegacyRelay(u)) out.add(u);
    return out;
  }
  /** Relay fronts to try, best first: the last front that answered is
   *  sticky, the rest follow in the order the user filled them. */
  public static java.util.List<String> relayUrls(Context c) {
    java.util.List<String> fronts = pairingRelays(c);
    String good = trimSlash(p(c).getString("relayGood", ""));
    if (!fronts.contains(good)) return fronts;
    java.util.List<String> out = new java.util.ArrayList<>();
    out.add(good);
    for (String u : fronts) if (!u.equals(good)) out.add(u);
    return out;
  }
  public static boolean hasRelay(Context c) {
    return !pairingRelays(c).isEmpty();
  }
  /** First user-filled relay, or "" when none is filled. Callers must
   *  handle "" (guide the user to fill one) instead of assuming a
   *  default exists. */
  public static String relayUrl(Context c) {
    java.util.List<String> relays = pairingRelays(c);
    return relays.isEmpty() ? "" : relays.get(0);
  }
  /** Stored relays as editable text (one per line) for the input box. */
  public static String relayInputText(Context c) {
    return joinRelays(pairingRelays(c));
  }
  /** Truthful relay meta pushed by the Muse side (relay_url_update /
   *  relay-info): provider, expiresAt, autoSwitch, channel pool, last
   *  switch. Stored verbatim as JSON; unknown fields stay unknown. */
  public static void setRelayMeta(Context c, JSONObject meta) {
    if (meta == null) return;
    p(c).edit().putString("relayMeta", meta.toString())
        .putLong("relayMetaAt", System.currentTimeMillis()).apply();
  }
  public static JSONObject relayMeta(Context c) {
    String v = p(c).getString("relayMeta", "");
    if (v.isEmpty()) return null;
    try { return new JSONObject(v); } catch (Exception e) { return null; }
  }
  public static long relayMetaAt(Context c) {
    return p(c).getLong("relayMetaAt", 0);
  }
  public static void noteRelayGood(Context c, String url) {
    String u = trimSlash(url);
    if (pairingRelays(c).contains(u))
      p(c).edit().putString("relayGood", u).apply();
  }
  /** Save user-filled relay address(es). Retired built-in addresses
   *  are dropped, never stored again. Saving a real relay clears the
   *  legacy-migration notice. */
  public static void setRelay(Context c, String raw) {
    java.util.List<String> kept = new java.util.ArrayList<>();
    for (String u : parseRelays(raw))
      if (!isLegacyRelay(u)) kept.add(u);
    SharedPreferences.Editor e = p(c).edit();
    if (kept.isEmpty()) e.remove("relayUrl").remove("relayGood")
        .remove("relayMeta").remove("relayMetaAt");
    else {
      e.putString("relayUrl", joinRelays(kept))
          .putBoolean("relayLegacyCleared", false);
      String good = trimSlash(p(c).getString("relayGood", ""));
      if (!kept.contains(good)) e.remove("relayGood");
    }
    e.apply();
  }
  public static String roomId(Context c) { return p(c).getString("roomId", ""); }
  /** Persistent seed for semi-fixed localtunnel names. Survives
   *  room rotation/re-pairing so the fixed fronts never change
   *  under an already-paired client; shared only inside pairing
   *  data and encrypted status. */
  public static synchronized String fixedSeed(Context c) {
    String s = p(c).getString("fixedSeed", "");
    if (s.isEmpty()) {
      s = randomHex(32);
      p(c).edit().putString("fixedSeed", s).apply();
    }
    return s;
  }
  public static String phoneToken(Context c) { return p(c).getString("phoneToken", ""); }
  public static String clientToken(Context c) { return p(c).getString("clientToken", ""); }
  public static void setRoom(Context c, String room, String phone, String client) {
    p(c).edit().putString("roomId", room).putString("phoneToken", phone)
        .putString("clientToken", client).apply();
  }
  public static void clearRoom(Context c) {
    p(c).edit().remove("roomId").remove("phoneToken").remove("clientToken").apply();
  }
  public static String lastChannel(Context c) {
    return p(c).getString("lastChannel", "未连接");
  }
  public static void setLastChannel(Context c, String ch) {
    p(c).edit().putString("lastChannel", ch).apply();
  }
  /** Console truth: most recent command type/result/time (no content). */
  public static void setLastCommand(Context c, String type, String result) {
    p(c).edit().putString("lastCmdType", type == null ? "" : type)
        .putString("lastCmdResult", result == null ? "" : result)
        .putLong("lastCmdAt", System.currentTimeMillis()).apply();
  }
  /** Relay heartbeat truth: last long-poll round trip, written by
   *  BridgeService every poll so the console/self-check show real values. */
  public static void setHeartbeat(Context c, long latencyMs, String state) {
    p(c).edit().putLong("hbAt", System.currentTimeMillis())
        .putLong("hbLatencyMs", latencyMs)
        .putString("hbState", state == null ? "" : state).apply();
  }
  public static String heartbeatText(Context c) {
    long at = p(c).getLong("hbAt", 0);
    if (at == 0) return "心跳：暂无（服务启动并连上中继后显示）";
    long ago = Math.max(0, (System.currentTimeMillis() - at) / 1000);
    String when = new java.text.SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
        .format(new java.util.Date(at));
    long lat = p(c).getLong("hbLatencyMs", -1);
    return "心跳：" + p(c).getString("hbState", "") + " · 最近轮询 " + when
        + "（" + ago + " 秒前）· 轮询延迟 "
        + (lat < 0 ? "—" : lat + "ms");
  }
  public static String lastCommandText(Context c) {
    long at = p(c).getLong("lastCmdAt", 0);
    if (at == 0) return "最近指令：暂无（配对后 Muse 发指令会显示在这里）";
    String when = new java.text.SimpleDateFormat("MM-dd HH:mm:ss", Locale.US)
        .format(new java.util.Date(at));
    return "最近指令：" + p(c).getString("lastCmdType", "")
        + " · " + p(c).getString("lastCmdResult", "") + " · " + when;
  }

  // ---- Paired clients (v1 records only) ----
  public static synchronized JSONArray clients(Context c) {
    JSONArray out = new JSONArray();
    try {
      JSONArray a = new JSONArray(p(c).getString("clients", "[]"));
      for (int i = 0; i < a.length(); i++) {
        JSONObject o = a.optJSONObject(i);
        if (o != null && o.optInt("v", 0) == 1) out.put(o);
      }
    } catch (Exception ignored) {}
    return out;
  }
  static synchronized void saveClients(Context c, JSONArray a) {
    p(c).edit().putString("clients", a.toString()).apply();
  }
  public static synchronized JSONObject findClient(Context c, String clientId) {
    JSONArray a = clients(c);
    for (int i = 0; i < a.length(); i++) {
      JSONObject o = a.optJSONObject(i);
      if (o != null && o.optString("clientId").equals(clientId)) return o;
    }
    return null;
  }
  static boolean scopesContain(JSONArray s, String scope) {
    if (s == null) return false;
    for (int i = 0; i < s.length(); i++) if (scope.equals(s.optString(i))) return true;
    return false;
  }
  /** Paired client record. No arm expiry: valid until revoked on phone. */
  public static synchronized void addClient(Context c, String clientId, String name,
      byte[] secret, JSONArray scopes) throws Exception {
    addClient(c, clientId, name, secret, scopes, selectedMode(c), "");
  }
  /** Add/replace a paired client remembering its mode. On upgrade
   *  (replaceClientId = previous client proven by the old secret) the
   *  old record is replaced in place: original pairedAt and arm state
   *  carry over, only mode/scopes/secret move to the new mode. */
  public static synchronized void addClient(Context c, String clientId, String name,
      byte[] secret, JSONArray scopes, String mode, String replaceClientId)
      throws Exception {
    JSONArray a = clients(c);
    JSONArray out = new JSONArray();
    JSONObject prev = null;
    for (int i = 0; i < a.length(); i++) {
      JSONObject o = a.optJSONObject(i);
      if (o == null) continue;
      if (o.optString("clientId").equals(clientId)
          || (replaceClientId != null && !replaceClientId.isEmpty()
              && o.optString("clientId").equals(replaceClientId))) prev = o;
      else out.put(o);
    }
    long now = System.currentTimeMillis();
    JSONObject o = new JSONObject();
    o.put("v", 1);
    o.put("clientId", clientId);
    // A name the user set on the device page survives re-pairing.
    o.put("name", prev != null && prev.optBoolean("renamed")
        ? prev.optString("name", "Muse")
        : sanitizeLabel(name, "Muse"));
    if (prev != null && prev.optBoolean("renamed"))
      o.put("renamed", true);
    // Pairing approval is itself contact from this Muse, so the
    // device list shows it online right away instead of 还没连过.
    o.put("lastSeenAt", Math.max(now,
        prev != null ? prev.optLong("lastSeenAt", 0) : 0));
    o.put("secret", Crypto.wrapSecret(secret));
    o.put("scopes", scopes);
    o.put("mode", normalizeMode(mode));
    o.put("pairedAt", prev != null ? prev.optLong("pairedAt", now) : now);
    if (prev != null && isUpgrade(clientMode(prev), mode))
      o.put("upgradedAt", now);
    o.put("readArmExp", prev != null ? prev.optLong("readArmExp", 0) : 0);
    o.put("controlArmExp", prev != null ? prev.optLong("controlArmExp", 0) : 0);
    out.put(o);
    saveClients(c, out);
    setSelectedMode(c, normalizeMode(mode));
  }
  /** Simplified upgrade (v1.3.9): the user authorizes root to this app
   *  in the root manager and taps one-tap upgrade in the app; that tap
   *  is the consent, so the already-paired Muse is upgraded in place
   *  (same clientId/secret, mode+shell scopes added) with no new
   *  pairing data and no SAS round trip. The bridge module is NOT a
   *  prerequisite: shell_root works via su alone, and Muse installs
   *  the module afterwards through shell_root. */
  public static synchronized boolean upgradeClientInPlace(Context c,
      String clientId, String mode) {
    JSONArray a = clients(c);
    boolean found = false;
    for (int i = 0; i < a.length(); i++) {
      JSONObject o = a.optJSONObject(i);
      if (o == null || !o.optString("clientId").equals(clientId)) continue;
      try {
        JSONArray s = o.optJSONArray("scopes");
        if (s == null) s = new JSONArray();
        java.util.List<String> add = new java.util.ArrayList<>();
        if ("root".equals(mode)) { add.add("shell_adb"); add.add("shell_root"); }
        else if ("adb".equals(mode)) add.add("shell_adb");
        for (String sc : add) if (!scopesContain(s, sc)) s.put(sc);
        o.put("scopes", s);
        if (isUpgrade(clientMode(o), mode))
          o.put("upgradedAt", System.currentTimeMillis());
        o.put("mode", normalizeMode(mode));
        found = true;
      } catch (Exception ignored) {}
    }
    if (found) { saveClients(c, a); setSelectedMode(c, normalizeMode(mode)); }
    return found;
  }
  public static synchronized int upgradeAllInPlace(Context c, String mode) {
    int n = 0;
    JSONArray a = clients(c);
    for (int i = 0; i < a.length(); i++) {
      JSONObject o = a.optJSONObject(i);
      if (o != null && upgradeClientInPlace(c, o.optString("clientId"), mode)) n++;
    }
    return n;
  }
  public static synchronized boolean revokeClient(Context c, String clientId) {
    JSONArray a = clients(c);
    JSONArray out = new JSONArray();
    boolean found = false;
    for (int i = 0; i < a.length(); i++) {
      JSONObject o = a.optJSONObject(i);
      if (o == null) continue;
      if (o.optString("clientId").equals(clientId)) found = true; else out.put(o);
    }
    saveClients(c, out);
    if (out.length() == 0) clearRoom(c);
    return found;
  }
  public static synchronized void revokeAll(Context c) {
    saveClients(c, new JSONArray());
    clearRoom(c);
    setPending(c, null);
  }
  public static boolean paired(Context c) { return clients(c).length() > 0; }
  /** Rename one paired Muse (device page); others untouched. */
  public static synchronized boolean renameClient(Context c,
      String clientId, String name) {
    String clean = sanitizeLabel(name, "");
    if (clean.isEmpty()) return false;
    JSONArray a = clients(c);
    boolean found = false;
    for (int i = 0; i < a.length(); i++) {
      JSONObject o = a.optJSONObject(i);
      if (o != null && o.optString("clientId").equals(clientId)) {
        try { o.put("name", clean); o.put("renamed", true); }
        catch (Exception ignored) {}
        found = true;
      }
    }
    if (found) saveClients(c, a);
    return found;
  }
  /** Last time this Muse actually sent a command (throttled write;
   *  10 s keeps the device list's 在线/最后在线 close to real). */
  public static synchronized void touchClient(Context c,
      String clientId) {
    long now = System.currentTimeMillis();
    JSONArray a = clients(c);
    for (int i = 0; i < a.length(); i++) {
      JSONObject o = a.optJSONObject(i);
      if (o == null || !o.optString("clientId").equals(clientId))
        continue;
      if (now - o.optLong("lastSeenAt", 0) < 10000) return;
      try { o.put("lastSeenAt", now); } catch (Exception ignored) {}
      saveClients(c, a);
      return;
    }
  }
  public static byte[] clientSecret(Context c, String clientId) {
    JSONObject o = findClient(c, clientId);
    if (o == null) return null;
    return Crypto.unwrapSecret(o.optString("secret", ""));
  }
  public static boolean hasScope(Context c, String clientId, String scope) {
    JSONObject o = findClient(c, clientId);
    return o != null && scopesContain(o.optJSONArray("scopes"), scope);
  }
  /** Arm expiry for a scope: control has its own 30-min arm, every other
   *  scope shares the 24-h read arm. 0 means never armed. */
  public static long armExp(Context c, String clientId, String scope) {
    JSONObject o = findClient(c, clientId);
    if (o == null) return 0;
    return o.optLong(isControlArmScope(scope) ? "controlArmExp" : "readArmExp", 0);
  }
  /** Local renewal only; there is no remote renewal path. */
  public static synchronized boolean renewArm(Context c, String clientId,
      boolean control) {
    JSONArray a = clients(c);
    boolean found = false;
    long now = System.currentTimeMillis();
    for (int i = 0; i < a.length(); i++) {
      JSONObject o = a.optJSONObject(i);
      if (o != null && o.optString("clientId").equals(clientId)) {
        try {
          if (control) o.put("controlArmExp", now + CONTROL_ARM_MS);
          else o.put("readArmExp", now + READ_ARM_MS);
        } catch (Exception ignored) {}
        found = true;
      }
    }
    if (found) saveClients(c, a);
    return found;
  }

  // ---- Pending pairing approval ----
  public static synchronized void setPending(Context c, JSONObject o) {
    p(c).edit().putString("pending", o == null ? "" : o.toString()).apply();
  }
  public static synchronized JSONObject pending(Context c) {
    String s = p(c).getString("pending", "");
    if (s.isEmpty()) return null;
    try {
      JSONObject o = new JSONObject(s);
      if (System.currentTimeMillis() > o.optLong("exp", 0)) {
        setPending(c, null);
        return null;
      }
      return o;
    } catch (Exception e) { return null; }
  }
  // ---- Pairing invite (persisted, v1.9.42) ----
  // The invite private key used to live only in BridgeService static
  // fields: if Android killed/swiped the app process between minting
  // the prompt and the Muse finishing stage1 + connect, the
  // pair request was rejected pair_invite_expired_or_unknown and no
  // SAS ever popped (user feedback 2027-01-02). Persist the invite
  // with the private key wrapped by the Keystore key (same wrap as
  // client secrets); restored on demand, burned on approve/reject/
  // stop/expiry. Still one-time, still 30 min.
  public static synchronized void setInvite(Context c, JSONObject o) {
    p(c).edit().putString("invite", o == null ? "" : o.toString()).apply();
  }
  public static synchronized JSONObject invite(Context c) {
    String s = p(c).getString("invite", "");
    if (s.isEmpty()) return null;
    try {
      JSONObject o = new JSONObject(s);
      if (System.currentTimeMillis() >= o.optLong("exp", 0)) {
        setInvite(c, null);
        return null;
      }
      return o;
    } catch (Exception e) { return null; }
  }
  // ---- Last pairing outcome, so a waiting client always gets a reply ----
  // approve/reject/supersede clear `pending`; without this record the
  // client's pair_status poll only saw pair_not_found_or_rejected and
  // waited forever. Kept 30 min, keyed by pairingId+clientId.
  public static synchronized void setPairOutcome(Context c, String pairingId,
      String clientId, String state, JSONArray scopes, String mode) {
    try {
      JSONObject o = new JSONObject();
      o.put("pairingId", pairingId);
      o.put("clientId", clientId);
      o.put("state", state);
      if (scopes != null) o.put("scopes", scopes);
      o.put("mode", mode == null ? "" : mode);
      o.put("exp", System.currentTimeMillis() + 30 * 60 * 1000);
      p(c).edit().putString("pairOutcome", o.toString()).apply();
    } catch (Exception ignored) {}
  }
  public static synchronized JSONObject pairOutcome(Context c,
      String pairingId, String clientId) {
    String s = p(c).getString("pairOutcome", "");
    if (s.isEmpty()) return null;
    try {
      JSONObject o = new JSONObject(s);
      if (System.currentTimeMillis() > o.optLong("exp", 0)) return null;
      if (!pairingId.equals(o.optString("pairingId"))
          || !clientId.equals(o.optString("clientId"))) return null;
      return o;
    } catch (Exception e) { return null; }
  }
  public static synchronized boolean pairLocked(Context c) {
    return System.currentTimeMillis() < p(c).getLong("pairLockUntil", 0);
  }
  public static synchronized void pairFail(Context c) {
    int n = p(c).getInt("pairFails", 0) + 1;
    SharedPreferences.Editor e = p(c).edit().putInt("pairFails", n);
    if (n >= 5) e.putLong("pairLockUntil", System.currentTimeMillis() + 5 * 60 * 1000)
        .putInt("pairFails", 0);
    e.apply();
  }
  public static synchronized void pairOk(Context c) {
    p(c).edit().putInt("pairFails", 0).apply();
  }

  // ---- Pairing state machine (persisted, survives leaving the page) ----
  // states: idle / waiting (invite minted, countdown to pairExp) /
  // sas (request arrived, consent screen) / connected / failed.
  // pairFlow ("pair" / "upgrade" / "") + pairTargetMode record WHICH
  // flow the state belongs to: a rejected pairing test must never show
  // up as "配对失败" on the upgrade page of an already-paired phone
  // (v1.3.9 fix; before this the single global state leaked across
  // flows and a stale failed covered the connected state).
  public static synchronized void setPairState(Context c, String state,
      long exp, String error) {
    setPairState(c, state, exp, error, "", "");
  }
  public static synchronized void setPairState(Context c, String state,
      long exp, String error, String flow, String targetMode) {
    p(c).edit().putString("pairState", state).putLong("pairExp", exp)
        .putString("pairError", error == null ? "" : error)
        .putString("pairFlow", flow == null ? "" : flow)
        .putString("pairTargetMode",
            targetMode == null ? "" : normalizeMode(targetMode))
        .putLong("pairUpdatedAt", System.currentTimeMillis()).apply();
  }
  public static String pairState(Context c) {
    return p(c).getString("pairState", "idle");
  }
  public static long pairExp(Context c) { return p(c).getLong("pairExp", 0); }
  public static String pairError(Context c) {
    return p(c).getString("pairError", "");
  }
  public static String pairFlow(Context c) {
    return p(c).getString("pairFlow", "");
  }
  public static String pairTargetMode(Context c) {
    return p(c).getString("pairTargetMode", "");
  }
  /** Drop a pre-v1.3.9 residual state (no flow marker) when clients are
   *  already paired: that failed/waiting belonged to an old pairing
   *  round (its invite died with the old process), not to the current
   *  pairing or to an upgrade the user has not started. A genuine
   *  first-pairing failure (no clients yet) is kept. */
  public static synchronized void sanitizeLegacyPairState(Context c) {
    if (!pairFlow(c).isEmpty() || clients(c).length() == 0) return;
    String st = pairState(c);
    if ("failed".equals(st) || "waiting".equals(st) || "sas".equals(st))
      setPairState(c, "connected", 0, "", "", pairedMode(c));
  }

  // ---- 改道直连 (reroute) state: desired / running truth / stats ----
  public static boolean rerouteDesired(Context c) {
    return p(c).getBoolean("rerouteDesired", false);
  }
  public static void setRerouteDesired(Context c, boolean on) {
    p(c).edit().putBoolean("rerouteDesired", on).apply();
  }
  public static void setRerouteState(Context c, boolean running, String note) {
    p(c).edit().putBoolean("rerouteRunning", running)
        .putString("rerouteNote", note == null ? "" : note)
        .putLong("rerouteStateAt", System.currentTimeMillis()).apply();
  }
  public static boolean rerouteRunningStored(Context c) {
    return p(c).getBoolean("rerouteRunning", false);
  }
  public static String rerouteNote(Context c) {
    return p(c).getString("rerouteNote", "");
  }
  public static void setRerouteStats(Context c, JSONObject stats) {
    if (stats != null)
      p(c).edit().putString("rerouteStats", stats.toString()).apply();
  }
  public static JSONObject rerouteStats(Context c) {
    String v = p(c).getString("rerouteStats", "");
    if (v.isEmpty()) return null;
    try { return new JSONObject(v); } catch (Exception e) { return null; }
  }
  // ---- 一键升档 (one-key upgrade) pending/result ----
  public static void setUpgradePending(Context c, boolean pending) {
    p(c).edit().putBoolean("upgradePending", pending)
        .putLong("upgradePendingAt",
            pending ? System.currentTimeMillis() : 0).apply();
  }
  public static boolean upgradePending(Context c) {
    return p(c).getBoolean("upgradePending", false);
  }
  public static void setUpgradeResult(Context c, String text) {
    p(c).edit().putString("upgradeResult", text == null ? "" : text)
        .putLong("upgradeResultAt", System.currentTimeMillis()).apply();
  }
  public static String upgradeResult(Context c) {
    return p(c).getString("upgradeResult", "");
  }
  /** 一键升档 notice kept in the app (the relay lives here now): the
   *  paired Muse reads it via upgrade-status, syncs its config mode
   *  from phone status, then posts upgrade-ack. */
  public static void setUpgradeNotice(Context c, String from, String to) {
    try {
      JSONObject o = new JSONObject();
      o.put("ok", true); o.put("pending", true);
      o.put("fromMode", from); o.put("toMode", to);
      o.put("noticeAt", System.currentTimeMillis());
      p(c).edit().putString("upgradeNotice", o.toString())
          .remove("upgradeAck").apply();
    } catch (Exception ignored) {}
  }
  public static void setUpgradeAck(Context c, JSONObject ack) {
    try {
      JSONObject o = new JSONObject(ack.toString());
      o.put("at", System.currentTimeMillis());
      p(c).edit().putString("upgradeAck", o.toString()).apply();
    } catch (Exception ignored) {}
  }
  public static JSONObject upgradeNoticeState(Context c) {
    JSONObject o = new JSONObject();
    try {
      o.put("ok", true);
      String n = p(c).getString("upgradeNotice", "");
      String a = p(c).getString("upgradeAck", "");
      JSONObject notice = n.isEmpty() ? null : new JSONObject(n);
      JSONObject ack = a.isEmpty() ? null : new JSONObject(a);
      boolean pending = notice != null
          && (ack == null || ack.optLong("noticeAt", 0)
              < notice.optLong("noticeAt", 0));
      o.put("pending", pending);
      if (notice != null) {
        o.put("fromMode", notice.optString("fromMode"));
        o.put("toMode", notice.optString("toMode"));
        o.put("noticeAt", notice.optLong("noticeAt"));
      }
      if (ack != null && !pending) o.put("ack", ack);
    } catch (Exception ignored) {}
    return o;
  }
  /** Union of scopes granted to the highest-mode paired client. */
  public static JSONArray pairedScopes(Context c) {
    String best = pairedMode(c);
    JSONArray out = new JSONArray();
    JSONArray a = clients(c);
    for (int i = 0; i < a.length(); i++) {
      JSONObject o = a.optJSONObject(i);
      if (o == null || !clientMode(o).equals(best)) continue;
      JSONArray s = o.optJSONArray("scopes");
      if (s != null) for (int j = 0; j < s.length(); j++) {
        String sc = s.optString(j);
        if (!scopesContain(out, sc)) out.put(sc);
      }
    }
    return out;
  }

  // ---- Audit: desensitized lines, kept 30 days ----
  /** Callers pass type/result/length only; never input text, notification
   *  content, screen content or secrets. */
  public static synchronized void audit(Context c, String line) {
    try {
      long now = System.currentTimeMillis();
      String clean = line.replace('\n', ' ').replace('|', '/');
      StringBuilder sb = new StringBuilder();
      sb.append(now).append('|').append(clean);
      String old = p(c).getString("audit", "");
      int lines = 1;
      for (String l : old.split("\n")) {
        if (l.isEmpty() || lines >= 200) continue;
        int bar = l.indexOf('|');
        if (bar <= 0) continue;
        long ts;
        try { ts = Long.parseLong(l.substring(0, bar)); } catch (Exception e) { continue; }
        if (now - ts > AUDIT_KEEP_MS) continue;
        sb.append('\n').append(l);
        lines++;
      }
      String v = sb.toString();
      if (v.length() > 16000) v = v.substring(0, 16000);
      p(c).edit().putString("audit", v).apply();
    } catch (Exception ignored) {}
  }
  public static String auditText(Context c) {
    String old = p(c).getString("audit", "");
    if (old.isEmpty()) return "（空）";
    StringBuilder sb = new StringBuilder();
    java.text.SimpleDateFormat f =
        new java.text.SimpleDateFormat("MM-dd HH:mm", Locale.US);
    long now = System.currentTimeMillis();
    for (String l : old.split("\n")) {
      int bar = l.indexOf('|');
      if (bar <= 0) continue;
      try {
        long ts = Long.parseLong(l.substring(0, bar));
        if (now - ts > AUDIT_KEEP_MS) continue;
        if (sb.length() > 0) sb.append('\n');
        sb.append(f.format(new Date(ts))).append(' ').append(l.substring(bar + 1));
      } catch (Exception ignored) {}
    }
    return sb.length() == 0 ? "（空）" : sb.toString();
  }
}
