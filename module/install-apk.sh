#!/system/bin/sh
# Install aura-notify.apk and PROVE it landed: success means the
# installed base.apk md5 equals the shipped APK md5, not merely that
# `pm install` printed Success. Retries across install routes, logs
# every attempt, and leaves a pending flag so service.sh retries at
# next boot instead of silently keeping the old APK (the v1.2.7 bug:
# customize installed from /data/adb/... with output swallowed, the
# install failed, and nobody noticed until notification checks).
#
# Usage: install-apk.sh [source-apk]
# Exit:  0 verified current/installed, 1 failed (pending flag set)
PKG=com.phonebridge.auranotify
SVC="$PKG/$PKG.CapsuleService"
PB_DIR=${PB_DIR:-/data/adb/phonebridge}
SRC=${1:-$PB_DIR/aura-notify.apk}
STAGE=${PB_STAGE_APK:-/data/local/tmp/aura-notify.apk}
LOG=$PB_DIR/apk-install.log
PENDING=$PB_DIR/apk-install.pending

mkdir -p "$PB_DIR" 2>/dev/null
if [ -f /data/adb/modules/phonebridge/disable ] && [ "$PB_FORCE" != "1" ]; then
  echo "module disabled: APK install skipped (PB_FORCE=1 to override)"
  exit 0
fi
# Single instance: boot service vs manual run must not race pm install.
LOCK="$PB_DIR/.install-apk.lock"
if ! mkdir "$LOCK" 2>/dev/null; then
  OWNER=$(cat "$LOCK/pid" 2>/dev/null)
  case "$OWNER" in ''|*[!0-9]*) OWNER="" ;; esac
  if [ -n "$OWNER" ] && kill -0 "$OWNER" 2>/dev/null \
     && grep -qa install-apk "/proc/$OWNER/cmdline" 2>/dev/null; then
    echo "install-apk already running pid=$OWNER"; exit 0
  fi
  mv "$LOCK" "$LOCK.stale.$$" 2>/dev/null || exit 1
  rm -rf "$LOCK.stale.$$"; mkdir "$LOCK" 2>/dev/null || exit 1
fi
echo $$ > "$LOCK/pid"
trap 'rm -rf "$LOCK"' EXIT
# Pending flag is read, not just written: surface why last boot deferred.
PENDING_REASON=""
[ -f "$PB_DIR/apk-install.pending" ] && \
  PENDING_REASON=$(cat "$PB_DIR/apk-install.pending" 2>/dev/null)
log() {
  echo "$(date '+%F %T' 2>/dev/null) $*"
  echo "$(date '+%F %T' 2>/dev/null) $*" >> "$LOG" 2>/dev/null
}
md5_of() {
  md5sum "$1" 2>/dev/null | awk '{print $1}'
}
installed_path() {
  pm path "$PKG" 2>/dev/null | head -n 1 | sed 's/^package://'
}
installed_md5() {
  _ip=$(installed_path)
  [ -n "$_ip" ] && [ -f "$_ip" ] && md5_of "$_ip"
}
installed_vc() {
  dumpsys package "$PKG" </dev/null 2>/dev/null \
    | grep -m 1 'versionCode=' | sed 's/.*versionCode=\([0-9]*\).*/\1/'
}
src_vc() {
  # Shipped versionCode travels in aura-notify.version next to the
  # APK (shell cannot parse binary AndroidManifest reliably).
  for _f in "$(dirname "$SRC")/aura-notify.version" \
      "$PB_DIR/aura-notify.version"; do
    if [ -f "$_f" ]; then
      awk '{print $1; exit}' "$_f" 2>/dev/null
      return
    fi
  done
}
log_version() {
  _v=$(dumpsys package "$PKG" </dev/null 2>/dev/null | grep -m 1 'versionCode=')
  _n=$(dumpsys package "$PKG" </dev/null 2>/dev/null | grep -m 1 'versionName=')
  [ -n "$_v$_n" ] && log "installed version: $_v $_n"
}
# pm install -r can drop the accessibility binding; restore our
# service while preserving every other enabled service verbatim.
ensure_a11y() {
  _cur=$(settings get secure enabled_accessibility_services 2>/dev/null)
  case "$_cur" in
    null) _new=$SVC ;;
    "") log "a11y read empty (ambiguous), not overwriting other services"; return 0 ;;
    *"$SVC"*) _new=$_cur ;;
    *) _new="$_cur:$SVC" ;;
  esac
  if [ "$_new" != "$_cur" ]; then
    if settings put secure enabled_accessibility_services "$_new" 2>/dev/null \
       && [ "$(settings get secure enabled_accessibility_services 2>/dev/null)" = "$_new" ]; then
      log "accessibility services restored: $_new"
    else
      log "WARN: accessibility services restore FAILED (readback mismatch)"
    fi
  fi
  settings put secure accessibility_enabled 1 2>/dev/null
}
verify() {
  _im=$(installed_md5)
  log "verify: installed_md5=${_im:-none} expected=$SRC_MD5"
  [ -n "$_im" ] && [ "$_im" = "$SRC_MD5" ]
}
# LSPosed modules_config.db caches the module apk_path; pm install
# -r moves the apk to a new random /data/app dir and the stale path
# silently stops injection (hook dead, verified 2026-12-25 2.13).
# If the cached path is missing, copy the installed apk there so
# LSPosed loads the current build without a db edit.
ensure_lspd_path() {
  _db=/data/adb/lspd/config/modules_config.db
  [ -f "$_db" ] || return 0
  _old=$(strings "$_db" 2>/dev/null | grep -o "/data/app/[^ ]*$PKG[^ ]*/base.apk" | head -n 1)
  _new=$(installed_path)
  [ -n "$_old" ] && [ -n "$_new" ] && [ "$_old" != "$_new" ] || return 0
  if [ ! -f "$_old" ] || [ "$(md5_of "$_old")" != "$(md5_of "$_new")" ]; then
    mkdir -p "$(dirname "$_old")" 2>/dev/null
    if cp -f "$_new" "$_old.tmp.$$" 2>/dev/null && chmod 644 "$_old.tmp.$$" 2>/dev/null \
       && [ "$(md5_of "$_old.tmp.$$")" = "$(md5_of "$_new")" ] \
       && mv -f "$_old.tmp.$$" "$_old" \
       && [ "$(md5_of "$_old")" = "$(md5_of "$_new")" ]; then
      chcon --reference="$_new" "$_old" 2>/dev/null
      log "lspd stale apk_path synced: $_old"
    else
      rm -f "$_old.tmp.$$"
      log "WARN: lspd stale apk_path sync FAILED: $_old (hook may stay dead)"
    fi
  fi
}
succeed() {
  rm -f "$PENDING"
  echo "$SRC_MD5" > "$PB_DIR/apk-installed.md5" 2>/dev/null
  ensure_a11y
  ensure_lspd_path
  log_version
  log "APK verified installed (md5 match)"
  exit 0
}

if [ ! -f "$SRC" ]; then
  PENDING_WHY="source APK missing: $SRC"
  log "ERROR: source APK missing: $SRC"
  echo "$(date '+%F %T') $PENDING_WHY" > "$PENDING" 2>/dev/null
  exit 1
fi
SRC_MD5=$(md5_of "$SRC")
if [ -z "$SRC_MD5" ]; then
  # Empty md5 makes every later compare vacuously pass (stage check
  # "" == ""), installing an unverified APK.
  log "ERROR: cannot md5 source APK $SRC, refusing unverified install"
  echo "$(date '+%F %T') source md5 unreadable" > "$PENDING" 2>/dev/null
  exit 1
fi
SRC_VC=$(src_vc)
case "$SRC_VC" in ''|*[!0-9]*) [ -n "$SRC_VC" ] && log "warn: aura-notify.version non-numeric [$SRC_VC], downgrade check skipped"; SRC_VC="" ;; esac
INST_VC=$(installed_vc)
log "install-apk: src=$SRC md5=$SRC_MD5 src_vc=${SRC_VC:-unknown} installed_vc=${INST_VC:-none} pending_prev=${PENDING_REASON:-none}"

# Already current? Prove it and finish without reinstalling.
if verify; then
  log "APK already current, no reinstall needed"
  succeed
fi

# Downgrade protection (audit 1.2.63): flashing an older module
# must not silently roll the hook back via `pm install -d` (that
# loses hook fixes and can break LSPosed scope state). A newer
# installed APK is a fine end state: log, clear pending, exit 0.
# Explicit PB_ALLOW_DOWNGRADE=1 overrides (manual rollback).
if [ -n "$SRC_VC" ] && [ -n "$INST_VC" ] \
    && [ "$SRC_VC" -lt "$INST_VC" ] 2>/dev/null \
    && [ "$PB_ALLOW_DOWNGRADE" != "1" ]; then
  log "DOWNGRADE REFUSED: shipped vc=$SRC_VC < installed vc=$INST_VC; keeping installed APK (set PB_ALLOW_DOWNGRADE=1 to force)"
  rm -f "$PENDING"
  log_version
  exit 0
fi

# Package manager needs a booted system; flashing from recovery or
# early boot cannot install. Defer to service.sh after boot instead
# of pretending success.
i=0
until [ "$(getprop sys.boot_completed 2>/dev/null)" = "1" ] || [ $i -ge 15 ]; do
  sleep 2
  i=$((i + 1))
done
if [ "$(getprop sys.boot_completed 2>/dev/null)" != "1" ]; then
  PENDING_WHY="boot not completed"
  log "boot not completed, deferring APK install to service.sh"
  echo "$(date '+%F %T') $PENDING_WHY" > "$PENDING" 2>/dev/null
  exit 1
fi

# Stage where the package installer can actually read it. Installing
# straight from /data/adb/... is the suspected v1.2.7 failure mode.
if ! cp -f "$SRC" "$STAGE.tmp.$$" 2>/dev/null || ! chmod 644 "$STAGE.tmp.$$" 2>/dev/null \
   || [ "$(md5_of "$STAGE.tmp.$$")" != "$SRC_MD5" ] \
   || ! mv -f "$STAGE.tmp.$$" "$STAGE"; then
  rm -f "$STAGE.tmp.$$"
  PENDING_WHY="staging failed or md5 mismatch (refusing stale staged APK)"
  log "ERROR: staging failed/md5 mismatch, refusing to install possibly stale $STAGE"
  echo "$(date '+%F %T') $PENDING_WHY" > "$PENDING" 2>/dev/null
  exit 1
fi
log "staged: $STAGE md5=$(md5_of "$STAGE") (verified)"

attempt=0
# -d (allow downgrade) only under explicit PB_ALLOW_DOWNGRADE=1;
# default routes can upgrade or same-version reinstall, never roll back.
if [ "$PB_ALLOW_DOWNGRADE" = "1" ]; then
  set -- "timeout 120 pm install -r $STAGE" "timeout 120 cmd package install -r -d $STAGE" \
    "timeout 120 pm install -r -d $SRC"
else
  set -- "timeout 120 pm install -r $STAGE" "timeout 120 cmd package install -r $STAGE" \
    "timeout 120 pm install -r $SRC"
fi
for route in "$@"; do
  attempt=$((attempt + 1))
  log "attempt $attempt: $route"
  OUT=$($route </dev/null 2>&1)
  RC=$?
  log "attempt $attempt rc=$RC out=$OUT"
  sleep 2
  if verify; then
    log "attempt $attempt verified"
    succeed
  fi
  log "attempt $attempt did not land (md5 mismatch), retrying"
  sleep 3
done

PENDING_WHY="install failed after $attempt attempts src_md5=$SRC_MD5"
log "ERROR: APK install failed after $attempt attempts; old APK still in place"
echo "$(date '+%F %T') $PENDING_WHY" > "$PENDING" 2>/dev/null
exit 1
