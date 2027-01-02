#!/system/bin/sh
# Start the fallback direct shell-exec sidecar on 127.0.0.1:18710.
# Only used when no runtime direct-start.sh from a previous install
# is present. Loopback only; tailnet access arrives via the
# userspace-networking forwarder.
#
# Liveness is judged by the LISTEN socket, not by process name:
# the server process is named "busybox", so `pidof pb-direct`
# never matches and every watchdog round used to spawn another
# nc that died on bind, overwriting direct.pid with a dead pid
# and spamming direct.log with "Address already in use".
# Keep the nc line as-is: -lk (persistent) + -s 127.0.0.1
# (loopback only). Do not drop either flag.
# (liveness segment + start line synced from runtime proposed
#  3141B md5 31f2d0e89a9529ccdaad90dad9dfe859, space #208/#210;
#  token generation and handler fallback kept from module.)
[ -f /data/adb/modules/phonebridge/disable ] && exit 0
DIR=${PB_DIRECT_DIR:-/data/adb/phonebridge/tailscale}
# Handler fallback chain (module-*.sh staging is gone): runtime copy
# first, then beside this script, then the module dir directly.
HANDLER=""
for _h in "$DIR/direct-handler.sh" "$(dirname "$0")/direct-handler.sh" \
    /data/adb/modules/phonebridge/direct-handler.sh; do
  [ -x "$_h" ] && { HANDLER="$_h"; break; }
done
[ -n "$HANDLER" ] || exit 0
mkdir -p "$DIR/ledger" "$DIR/state"
chmod 700 "$DIR" "$DIR/ledger" "$DIR/state" 2>/dev/null
LOCK="$DIR/.direct-start.lock"

listen_pid() {
  ss -ltnp 2>/dev/null | sed -n 's/.*127\.0\.0\.1:18710 .*pid=\([0-9][0-9]*\).*/\1/p' | head -n 1
}

# If 18710 is already listening, adopt the real listener pid
# into direct.pid and exit. A listener whose cmdline does not
# name our handler is a foreign process squatting the port:
# do not adopt its pid (that would mask the fault), do not
# spawn, log one line and exit nonzero.
adopt_listener() {
  LP=$(listen_pid)
  [ -n "$LP" ] || return 1
  if grep -a -q 'direct-handler' "/proc/$LP/cmdline" 2>/dev/null; then
    echo "$LP" > "$DIR/direct.pid"
    exit 0
  fi
  echo "$(date '+%F %T') direct-start: 127.0.0.1:18710 held by foreign pid $LP (cmdline lacks direct-handler), not adopting, not spawning" >> "$DIR/direct.log"
  exit 1
}

# Adopt fast-path only when a token exists; with an empty/missing
# token we must fall through to the lock to mint one (handler reads
# it per connection, no listener restart needed).
if [ -s "$DIR/direct.token" ]; then
  adopt_listener
  # Listening but ss hid the pid: still do not spawn a second nc,
  # and never write an empty pid; next round retries.
  if ss -ltn 2>/dev/null | grep -q '127\.0\.0\.1:18710 '; then
    exit 0
  fi
fi

# Serialize starters (boot vs watchdog) so two rounds cannot
# both pass the check above and race on bind. A lock whose
# owner is dead is stale and is reclaimed once.
if ! mkdir "$LOCK" 2>/dev/null; then
  OWNER=$(cat "$LOCK/pid" 2>/dev/null)
  case "$OWNER" in ''|*[!0-9]*) OWNER="" ;; esac
  if [ -n "$OWNER" ] && kill -0 "$OWNER" 2>/dev/null \
     && grep -qa direct-start "/proc/$OWNER/cmdline" 2>/dev/null; then
    # Another starter is on it; wait briefly, adopt its pid.
    i=0
    while [ "$i" -lt 3 ]; do
      adopt_listener
      i=$((i + 1)); sleep 1
    done
    exit 0
  fi
  mv "$LOCK" "$LOCK.stale.$$" 2>/dev/null || exit 0
  rm -rf "$LOCK.stale.$$"
  mkdir "$LOCK" 2>/dev/null || exit 0
fi
echo $$ > "$LOCK/pid"
trap 'rm -rf "$LOCK"' EXIT INT TERM
# Token generation under the start lock + hard-link no-clobber:
# two starters can never mint two tokens and overwrite each other.
if [ ! -s "$DIR/direct.token" ]; then
  umask 077
  head -c 32 /dev/urandom | od -An -tx1 | tr -d ' \n' > "$DIR/direct.token.tmp.$$"
  echo >> "$DIR/direct.token.tmp.$$"
  chmod 600 "$DIR/direct.token.tmp.$$"
  if ! ln "$DIR/direct.token.tmp.$$" "$DIR/direct.token" 2>/dev/null \
     && [ ! -s "$DIR/direct.token" ]; then
    rm -f "$DIR/direct.token.tmp.$$"
    echo "$(date '+%F %T') direct-start: token mint FAILED (ln), not starting nc (handler would 401 all)" >> "$DIR/direct.log"
    exit 1
  fi
  rm -f "$DIR/direct.token.tmp.$$"
  chmod 600 "$DIR/direct.token" 2>/dev/null
fi

# Re-check under the lock (a starter may have just finished).
adopt_listener
if ss -ltn 2>/dev/null | grep -q '127\.0\.0\.1:18710 '; then
  exit 0
fi
# Pid file points at a live nc for this handler but the socket
# is not up yet (still starting): do not spawn a second one.
# A recycled pid (cmdline mismatch) does not count as alive.
if [ -f "$DIR/direct.pid" ]; then
  P=$(cat "$DIR/direct.pid" 2>/dev/null)
  case "$P" in ''|*[!0-9]*) P="" ;; esac
  if [ -n "$P" ] && kill -0 "$P" 2>/dev/null \
     && grep -a -q 'direct-handler' "/proc/$P/cmdline" 2>/dev/null; then
    exit 0
  fi
fi

BB=$(command -v busybox || echo /data/adb/phonebridge/tailscale/busybox)
[ -x "$BB" ] || BB=busybox
nohup "$BB" nc -lk -s 127.0.0.1 -p 18710 -e \
  "$HANDLER" >> "$DIR/direct.log" 2>&1 &
echo $! > "$DIR/direct.pid"
# Rewrite the pid file from the socket so it always names the
# real listener (also covers losing a bind race to a starter
# that did not take the lock, e.g. a manual launch).
i=0
while [ "$i" -lt 3 ]; do
  adopt_listener
  i=$((i + 1)); sleep 1
done
if ! ss -ltn 2>/dev/null | grep -q '127\.0\.0\.1:18710 '; then
  echo "$(date '+%F %T') direct-start: nc failed to listen on 18710" >> "$DIR/direct.log"
  exit 1
fi
exit 0
