#!/system/bin/sh
# disable blocks the automatic (boot) path; explicit manual
# check/update/force stay usable.
case "${1:-auto}" in
  auto) [ -f /data/adb/modules/phonebridge/disable ] && exit 0 ;;
  check|update|force) ;;
  *) echo "usage: $0 [auto|check|update|force]" >&2; exit 2 ;;
esac
# 2026-12-24 本端 Muse: GGAT 去广告规则在线更新 (免重刷模块)
# 用法: ggat-hosts-update.sh [auto|check|update|force]
#   auto   开机自动: 距上次检查>24h才后台检查, 有新版自动更新 (service.d 默认)
#   check  只查有没有新版
#   update 有新版才更新
#   force  不管版本, 强制重新下载安装最新规则
PB_CONSTANTS=/data/adb/modules/phonebridge/pb-constants.sh
[ -f "$PB_CONSTANTS" ] && sh -n "$PB_CONSTANTS" 2>/dev/null && . "$PB_CONSTANTS"
# Opt-in (PB_GGAT_SYNC=1 in bridge.conf); default off on clean installs
# (the personal build defaulted on). Manual check/update/force say so
# explicitly instead of silently exiting 0.
if [ "$PB_GGAT_SYNC" != "1" ]; then
  case "${1:-auto}" in
    check|update|force)
      echo "GGAT sync is off (PB_GGAT_SYNC=0): set PB_GGAT_SYNC='1' in /data/adb/phonebridge/bridge.conf (or via pb-configure --from-json), then re-run; auto/boot path stays silent." >&2
      exit 3 ;;
    *) exit 0 ;;
  esac
fi
MODDIR=${PB_GGAT_DIR:-/data/adb/modules/GGAT_10007}
STATE=/data/adb/phonebridge/ggat-update.state
LOG=/data/adb/phonebridge/ggat-update.log
SRC=/data/adb/phonebridge/hosts-ggat-merged
UPDATE_JSON_URL=https://lingeringsound.github.io/10007/update.json
MODE=${1:-auto}
mkdir -p /data/adb/phonebridge
log(){ echo "$(date '+%F %T') $*" >> "$LOG"; echo "$*"; }
get_state(){ grep "^$1=" "$STATE" 2>/dev/null | cut -d= -f2; }
set_state(){
  touch "$STATE"
  grep -v "^$1=" "$STATE" > "$STATE.tmp.$$" 2>/dev/null; mv "$STATE.tmp.$$" "$STATE"
  echo "$1=$2" >> "$STATE"
}
[ -f "$STATE" ] || { echo "versionCode=0" > "$STATE"; echo "last_check=0" >> "$STATE"; }
# Single instance: boot auto vs manual update must not interleave
# state/hosts writes. Stale lock (dead owner) is stolen atomically.
LOCK=/data/adb/phonebridge/.ggat-update.lock
if ! mkdir "$LOCK" 2>/dev/null; then
  OWNER=$(cat "$LOCK/pid" 2>/dev/null)
  case "$OWNER" in ''|*[!0-9]*) OWNER="" ;; esac
  if [ -n "$OWNER" ] && kill -0 "$OWNER" 2>/dev/null \
     && grep -qaE 'ggat-hosts-update|hosts-sync-ggat' "/proc/$OWNER/cmdline" 2>/dev/null; then
    log "已有更新在跑 pid=$OWNER, 跳过"; exit 0
  fi
  mv "$LOCK" "$LOCK.stale.$$" 2>/dev/null || exit 0
  rm -rf "$LOCK.stale.$$"; mkdir "$LOCK" 2>/dev/null || exit 0
fi
echo $$ > "$LOCK/pid"
trap 'rm -rf "$LOCK"' EXIT

if [ "$MODE" = auto ]; then
  now=$(date +%s); last=$(get_state last_check)
  case "$last" in ''|*[!0-9]*) last=0 ;; esac
  # Clock set backwards / state from the future: last>now would make
  # now-last negative forever and auto would never check again.
  if [ "$last" -gt "$now" ]; then
    log "last_check=$last 在未来 (now=$now), 时钟回拨, 重置后继续检查"
    last=0; set_state last_check 0
  fi
  [ $((now-last)) -lt 86400 ] && exit 0
  # Release our lock before spawning the updater (it re-acquires).
  rm -rf "$LOCK"; trap '' EXIT
  ( i=0; ok=0; while [ $i -lt 24 ]; do
      curl -fsSL -m 10 -o /dev/null "$UPDATE_JSON_URL" 2>/dev/null && { ok=1; break; }
      i=$((i+1)); sleep 10
    done
    [ "$ok" = 1 ] && sh "$0" update ) >/dev/null 2>&1 &
  exit 0
fi

TMP=/data/local/tmp/ggat-update.$$
mkdir -p "$TMP" || exit 1
trap 'rm -rf "$TMP" "$LOCK"' EXIT
if ! curl -fsSL -m 30 --max-filesize 1048576 -o "$TMP/update.json" "$UPDATE_JSON_URL"; then
  log "检查失败: 下载 update.json 失败 (网络?)"; exit 1
fi
NEW_VC=$(grep -o '"versionCode"[[:space:]]*:[[:space:]]*[0-9]*' "$TMP/update.json" | grep -o '[0-9]*$')
NEW_VER=$(grep -o '"version"[[:space:]]*:[[:space:]]*"[^"]*"' "$TMP/update.json" | sed 's/.*"\([^"]*\)"$/\1/')
ZIP_URL=$(grep -o '"zipUrl"[[:space:]]*:[[:space:]]*"[^"]*"' "$TMP/update.json" | sed 's/.*"\([^"]*\)"$/\1/')
CUR_VC=$(get_state versionCode)
case "$CUR_VC" in ''|*[!0-9]*) CUR_VC=0 ;; esac
log "当前规则 versionCode=$CUR_VC, 上游 $NEW_VER versionCode=$NEW_VC"
case "$NEW_VC" in ''|*[!0-9]*) log "检查失败: versionCode 解析异常"; exit 1 ;; esac
# zipUrl comes from a remote JSON: https alone is not trust. Only the
# upstream author's own hosts may serve the module zip.
case "$ZIP_URL" in
  https://lingeringsound.github.io/*|https://github.com/lingeringsound/*) ;;
  *) log "检查失败: zipUrl 域名不在白名单: $ZIP_URL"; exit 1 ;;
esac
set_state last_check "$(date +%s)"
if [ "$MODE" = check ]; then
  [ "$NEW_VC" -gt "$CUR_VC" ] && log "有新版可更新" || log "已是最新"
  exit 0
fi
if [ "$MODE" != force ] && [ "$NEW_VC" -le "$CUR_VC" ]; then
  log "已是最新, 不更新"; exit 0
fi
log "下载 $ZIP_URL"
curl -fsSL -m 120 --max-filesize 20971520 -o "$TMP/module.zip" "$ZIP_URL" || { log "下载模块包失败或超 20MiB 上限"; exit 1; }
ZIP_SZ=$(stat -c %s "$TMP/module.zip" 2>/dev/null || echo 0)
case "$ZIP_SZ" in ''|*[!0-9]*) ZIP_SZ=0 ;; esac
[ "$ZIP_SZ" -gt 20971520 ] && { log "模块包超体积上限 ($ZIP_SZ), 放弃"; exit 1; }
mkdir -p "$TMP/unzip/Host"
unzip -o -q "$TMP/module.zip" 'hosts' 'update.json' -d "$TMP/unzip" 2>/dev/null \
  || { log "模块包解压失败, 放弃"; exit 1; }
[ -f "$TMP/unzip/hosts" ] || { log "模块包里没有 hosts, 放弃"; exit 1; }
HOSTS_SZ=$(stat -c %s "$TMP/unzip/hosts" 2>/dev/null || echo 0)
case "$HOSTS_SZ" in ''|*[!0-9]*) HOSTS_SZ=0 ;; esac
[ "$HOSTS_SZ" -gt 31457280 ] && { log "hosts 超体积上限 ($HOSTS_SZ), 放弃"; exit 1; }
# Content trust check on the UPSTREAM hosts (before local custom
# lines are appended): every mapping must point at a block/loopback
# address. A compromised upstream pointing bank domains at a public
# IP must never reach the system hosts.
if ! awk '/^#/ || NF<2 { next }
  $1=="0.0.0.0" || $1=="::1" || $1 ~ /^127\./ { next }
  { bad=1; print "bad hosts line: " $0 > "/dev/stderr"; exit 1 }
  END { exit bad }' "$TMP/unzip/hosts" 2>>"$LOG"; then
  log "上游 hosts 内容校验失败 (存在公网 IP 指向), 放弃, 旧规则保留"; exit 1
fi
# 复刻原模块安装生成: 白名单剔除 -> 自定义host -> reward/all.
# Whitelist/reward matching is EXACT host-field (domain or its
# subdomain), never substring: sed "/$d/d" deleted unrelated lines
# merely containing the string (and '.' matched any char).
WL="$TMP/whitelist"
: > "$WL"
if [ -f "$MODDIR/放行白名单.prop" ]; then
  sed '/^#/d;/^!/d;/^[[:space:]]*$/d' "$MODDIR/放行白名单.prop" \
    | grep -Eo '([a-zA-Z0-9-]+\.)+[a-zA-Z]{2,}' | sort -u > "$WL"
fi
apply_whitelist() { # file
  [ -s "$WL" ] || return 0
  awk 'NR==FNR { wl[$1]=1; next }
       /^#/ || NF<2 { print; next }
       { h=$2; if (h in wl) next
         n=split(h, parts, "."); drop=0
         for (i=2; i<n; i++) { suf=parts[i]; for (j=i+1;j<=n;j++) suf=suf"."parts[j]
           if (suf in wl) { drop=1; break } }
         if (!drop) print }' "$WL" "$1" > "$1.wl" && mv "$1.wl" "$1"
}
WORK="$TMP/work-hosts"; cp -f "$TMP/unzip/hosts" "$WORK"
apply_whitelist "$WORK"
[ -f "$MODDIR/自定义host.conf" ] && cat "$MODDIR/自定义host.conf" >> "$WORK"
REWARD_DOMAINS="$TMP/reward-domains"
sed '/^#/d;/^[[:space:]]*$/d' "$MODDIR/广告奖励.prop" > "$REWARD_DOMAINS" 2>/dev/null
[ -f "$REWARD_DOMAINS" ] || : > "$REWARD_DOMAINS"
# reward = WORK minus exact reward hosts; all = reward + reward blocked
awk 'NR==FNR { if ($1 != "") rw[$1]=1; next }
     /^#/ || NF<2 { print; next }
     !($2 in rw) { print }' "$REWARD_DOMAINS" "$WORK" > "$TMP/unzip/Host/reward"
cp -f "$TMP/unzip/Host/reward" "$TMP/unzip/Host/all"
while read -r h; do [ -n "$h" ] && echo "0.0.0.0 $h" >> "$TMP/unzip/Host/all"; done < "$REWARD_DOMAINS"
NEW_ALL="$TMP/unzip/Host/all"
# Preserve only LOCAL extras (old lines not in the previous upstream
# baseline), so upstream removals actually shrink the rules instead
# of union-forever growth. First run has no baseline: keep old extras
# once, store baseline, subsequent updates shrink correctly.
BASE_ALL=/data/adb/phonebridge/hosts-ggat-upstream.prev
BASE_REWARD=/data/adb/phonebridge/hosts-ggat-reward.prev
merge_extras() { # newfile oldfile baselinefile
  [ -f "$2" ] || return 0
  if [ -f "$3" ]; then
    awk 'NR==FNR { base[$0]=1; next } !($0 in base)' "$3" "$2" > "$TMP/extras"
  else
    cp -f "$2" "$TMP/extras"
    log "无上游基线, 本次保留旧规则并集并建立基线 (下次起可收缩)"
  fi
  awk '!seen[$0]++' "$1" "$TMP/extras" > "$TMP/merged" && mv "$TMP/merged" "$1"
}
# Baseline = pre-extras upstream rules. Storing the post-merge file
# (old bug) put local extras INTO the baseline, so the next update
# filtered them out and local rules silently lived only one update.
cp -f "$NEW_ALL" "$TMP/base-all"
cp -f "$TMP/unzip/Host/reward" "$TMP/base-reward"
merge_extras "$NEW_ALL" "$MODDIR/Host/all" "$BASE_ALL"
merge_extras "$TMP/unzip/Host/reward" "$MODDIR/Host/reward" "$BASE_REWARD"
# 并集后再剔一次白名单, 防旧段把放行域名带回来; 自定义host 最后补回
apply_whitelist "$NEW_ALL"
apply_whitelist "$TMP/unzip/Host/reward"
if [ -f "$MODDIR/自定义host.conf" ]; then
  cat "$MODDIR/自定义host.conf" >> "$NEW_ALL"
  cat "$MODDIR/自定义host.conf" >> "$TMP/unzip/Host/reward"
  awk '!seen[$0]++' "$NEW_ALL" > "$TMP/dedup" && mv "$TMP/dedup" "$NEW_ALL"
  awk '!seen[$0]++' "$TMP/unzip/Host/reward" > "$TMP/dedup" && mv "$TMP/dedup" "$TMP/unzip/Host/reward"
fi
LINES=$(wc -l < "$NEW_ALL")
if [ "$LINES" -lt 5000 ] || ! grep -q localhost "$NEW_ALL" || ! grep -q pagead "$NEW_ALL"; then
  log "新规则校验失败 (行数=$LINES), 放弃, 旧规则保留"; exit 1
fi
BK=/data/adb/phonebridge/backup-ggat-update-$(date +%Y%m%d%H%M%S)
mkdir -p "$BK" || { log "备份目录创建失败, 放弃"; exit 1; }
# Back up EVERY install target (with existence markers) so rollback
# restores all of them, not just Host/all+reward: a partial rollback
# left SRC/system/clash hosts on the new rules and hosts-sync would
# re-propagate them.
BK_TARGETS="$MODDIR/Host/all|$MODDIR/Host/reward|$MODDIR/update.json|$SRC|$MODDIR/system/etc/hosts|/data/adb/box_bll/clash/etc/hosts"
_bk_i=0
printf '%s' "$BK_TARGETS" | tr '|' '\n' | while read -r _t; do
  _bk_i=$((_bk_i+1))
  if [ -f "$_t" ]; then cp -a "$_t" "$BK/t$_bk_i" 2>/dev/null; echo "$_t" > "$BK/t$_bk_i.path"
  else echo "$_t" > "$BK/t$_bk_i.absent"; fi
done
# Keep only the newest 3 backups.
ls -dt /data/adb/phonebridge/backup-ggat-update-* 2>/dev/null | tail -n +4 \
  | while read -r old; do rm -rf "$old"; done
install_hosts() { # src dst
  mkdir -p "${2%/*}" 2>/dev/null
  # In-place cat write, NEVER tmp+mv: mv swaps the inode and the
  # /system/etc/hosts bind mount keeps serving stale content
  # (2026-12-31 stale-inode incident, same fix as hosts-sync).
  cat "$1" > "$2" 2>/dev/null && cmp -s "$1" "$2"
}
FAIL=0
install_hosts "$NEW_ALL" "$MODDIR/Host/all" || FAIL=1
install_hosts "$TMP/unzip/Host/reward" "$MODDIR/Host/reward" || FAIL=1
install_hosts "$TMP/update.json" "$MODDIR/update.json" || FAIL=1
install_hosts "$NEW_ALL" "$SRC" || FAIL=1
for DST in "$MODDIR/system/etc/hosts" /data/adb/box_bll/clash/etc/hosts; do
  [ -d "${DST%/*}" ] && { install_hosts "$NEW_ALL" "$DST" || FAIL=1; }
done
for F in "$MODDIR/Host/all" "$MODDIR/Host/reward" "$SRC" "$MODDIR/system/etc/hosts" /data/adb/box_bll/clash/etc/hosts; do
  [ -f "$F" ] && { chmod 644 "$F" 2>/dev/null; chown root:net_admin "$F" 2>/dev/null; chcon u:object_r:system_file:s0 "$F" 2>/dev/null; }
done
sleep 3
SYS_LINES=$(wc -l < /system/etc/hosts 2>/dev/null); SYS_LINES=${SYS_LINES:-0}
if [ "$FAIL" != 0 ]; then
  log "更新失败: 规则文件写入/校验未全过, 回滚全部目标, 版本不推进"
  for _m in "$BK"/t*.path; do
    [ -f "$_m" ] || continue
    _t=$(cat "$_m"); _b=${_m%.path}
    mkdir -p "${_t%/*}" 2>/dev/null
    cat "$_b" > "$_t" 2>/dev/null
  done
  for _m in "$BK"/t*.absent; do
    [ -f "$_m" ] || continue
    rm -f "$(cat "$_m")" 2>/dev/null
  done
  exit 1
fi
# Store upstream baselines (pre-extras copies taken above).
cp -f "$TMP/base-all" "$BASE_ALL" 2>/dev/null
cp -f "$TMP/base-reward" "$BASE_REWARD" 2>/dev/null
[ "$SYS_LINES" != "$LINES" ] && log "注意: /system/etc/hosts $SYS_LINES 行 != 新规则 $LINES 行 (模块挂载可能需重启生效)"
set_state versionCode "$NEW_VC"
log "更新完成: $NEW_VER (versionCode=$NEW_VC), 规则 $LINES 行, /system/etc/hosts $SYS_LINES 行, 备份 $BK"
