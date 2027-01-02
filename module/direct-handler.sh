#!/system/bin/sh
# Direct shell-exec handler for 127.0.0.1:18710. Updated from the
# module at every boot by service.sh (token/ledger preserved).
#
# Protocol: one JSON line per connection:
#   {"token":"...","id":"<unique>","ts":<unix sec>,
#    "cmd_b64":"<base64 shell command>","confirm":true}
# Reply: one JSON line {"ok":bool,"exit":int,"out_b64":"..."}
# Token: $PB_DIRECT_DIR/direct.token (never in package).
# TTL: ts required numeric, within 600s. Dedup: ledger/<sha256(id)>
# created before execution; resent id gets exit 125, not re-run.
# Basic checks only: token, ts window, id/cmd_b64 shape,
# non-empty cmd, 1MiB request cap.
# Timeouts: 10s to deliver the line, PB_DIRECT_TIMEOUT (default
# 120s) to run, output capped at 256KiB.
DIR=${PB_DIRECT_DIR:-/data/adb/phonebridge/tailscale}
TOKEN_FILE="$DIR/direct.token"
LEDGER="$DIR/ledger"

reply() { printf '{"ok":%s,"exit":%s,"out_b64":"%s"}\n' "$1" "$2" "$3"; }
b64() { printf '%s' "$1" | base64 2>/dev/null | tr -d '\n'; }

if [ -f /data/adb/modules/phonebridge/disable ]; then
  reply false 403 "$(b64 'module disabled')"; exit 0
fi
# Read watchdog: a client that never sends a line must not pin the
# handler (nc -e spawns one per connection, they would pile up).
LINE=$(timeout 10 head -n 1 2>/dev/null)
[ -n "$LINE" ] || exit 0
if [ "${#LINE}" -gt 1048576 ]; then
  reply false 413 "$(b64 'request too large')"; exit 0
fi
# Field extraction must stay linear: LINE can carry a ~1MiB cmd_b64,
# and a greedy sed "s/.*\"key\"...//" backtracks over the whole line
# in toybox sed, spinning at ~70% CPU for minutes per large command
# (2026-12-29 battery drain: load >20, root UID top drain). awk
# index/substr scans once in C. Compact JSON first, spaced fallback.
field() {
  printf '%s' "$LINE" | awk -v k="\"$1\":\"" -v k2="\"$1\": \"" '
    { i = index($0, k); if (i) { s = substr($0, i + length(k)) }
      else { i = index($0, k2); if (!i) exit; s = substr($0, i + length(k2)) }
      j = index(s, "\""); if (j) print substr(s, 1, j - 1) }'
}
numfield() {
  printf '%s' "$LINE" | awk -v k="\"$1\":" '
    { i = index($0, k); if (!i) exit; s = substr($0, i + length(k))
      sub(/^[[:space:]]*/, "", s)
      if (match(s, /^[0-9]+/)) print substr(s, RSTART, RLENGTH) }'
}
TOKEN=$(field token)
ID=$(field id)
CMD_B64=$(field cmd_b64)
TS=$(numfield ts)
WANT=$(cat "$TOKEN_FILE" 2>/dev/null | tr -d ' \n\r')
if [ -z "$WANT" ] || [ "$TOKEN" != "$WANT" ]; then
  reply false 401 "$(b64 'unauthorized')"; exit 0
fi
case "$ID" in ''|*[!A-Za-z0-9._-]*)
  reply false 400 "$(b64 'bad id')"; exit 0 ;;
esac
case "$CMD_B64" in ''|*[!A-Za-z0-9+/=]*)
  reply false 400 "$(b64 'bad cmd_b64')"; exit 0 ;;
esac
if [ -z "$TS" ] || [ "${#TS}" -gt 10 ]; then
  # >10 digits overflows mksh arithmetic below (no reply at all).
  reply false 400 "$(b64 'missing or non-numeric ts')"; exit 0
fi
NOW=$(date +%s)
AGE=$((NOW - TS)); [ "$AGE" -lt 0 ] && AGE=$((-AGE))
if [ "$AGE" -gt 600 ]; then
  reply false 124 "$(b64 'stale command outside 600s window')"; exit 0
fi
CMD=$(printf '%s' "$CMD_B64" | base64 -d 2>/dev/null)
if [ -z "$CMD" ]; then
  reply false 400 "$(b64 'bad cmd_b64')"; exit 0
fi
mkdir -p "$LEDGER" 2>/dev/null
# Ledger pruning (throttled hourly): drop entries older than 7 days
# so dedup files do not grow without bound. IDs are only replayable
# inside the 600s TTL anyway.
PRUNE_MARK="$LEDGER/.prune-mark"
if [ ! -f "$PRUNE_MARK" ] || [ -n "$(find "$PRUNE_MARK" -mmin +60 2>/dev/null)" ]; then
  touch "$PRUNE_MARK" 2>/dev/null
  find "$LEDGER" -maxdepth 1 -type f -mtime +7 ! -name '.prune-mark' \
    -exec rm -f {} + 2>/dev/null
fi
KEY=$(printf '%s' "$ID" | sha256sum 2>/dev/null | cut -d' ' -f1)
[ -z "$KEY" ] && KEY=$(printf '%s' "$ID" | md5sum | cut -d' ' -f1)
if ! ( set -C; : > "$LEDGER/$KEY" ) 2>/dev/null; then
  reply false 125 "$(b64 'duplicate: already executed (at-most-once)')"
  exit 0
fi
TIMEOUT_S=${PB_DIRECT_TIMEOUT:-120}
case "$TIMEOUT_S" in ''|*[!0-9]*) TIMEOUT_S=120 ;; esac
OUTFILE="$LEDGER/.out.$$"
# Run in its own session/process group: on timeout, kill the whole
# group, not just the top sh -- grandchildren (sleep/curl/deploy
# scripts) otherwise keep running after the 124 reply, breaking
# at-most-once ("thought it never ran, actually it did").
SETSID=$(command -v setsid 2>/dev/null)
[ -n "$SETSID" ] || SETSID="busybox setsid"
# Execute from a file, not sh -c "$CMD": a single argv string is
# capped (~128KiB MAX_ARG_STRLEN), so large deployment scripts
# died with "Argument list too long" exit 126.
CMDFILE="$LEDGER/.cmd.$$"
printf '%s\n' "$CMD" > "$CMDFILE" || { reply false 500 "$(b64 'cannot stage command')"; exit 0; }
chmod 700 "$CMDFILE" 2>/dev/null
$SETSID timeout "$TIMEOUT_S" sh "$CMDFILE" > "$OUTFILE" 2>&1 &
CPID=$!
wait "$CPID" 2>/dev/null
RC=$?
if [ "$RC" -eq 124 ]; then
  kill -TERM -- "-$CPID" 2>/dev/null || kill -TERM "-$CPID" 2>/dev/null
  sleep 1
  kill -KILL -- "-$CPID" 2>/dev/null || kill -KILL "-$CPID" 2>/dev/null
fi
OUT=$(head -c 262144 "$OUTFILE" 2>/dev/null)
rm -f "$OUTFILE" "$CMDFILE"
if [ "$RC" -eq 0 ]; then OK=true; else OK=false; fi
reply "$OK" "$RC" "$(b64 "$OUT")"
exit 0
