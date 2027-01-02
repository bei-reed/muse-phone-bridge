#!/usr/bin/env python3
"""Local persistent agent (clean package: config comes from
phonebridge-client.json via pbc.py; no personal values): holds PBClient pool so CLI calls skip
the ~330ms CONNECT handshake per invocation (measured 2026-12-25:
CLI ping 632ms vs persistent 279ms med). Unix socket 0600,
idle-exit 3600s + 45s heartbeat keeps TL pool warm.

Stale-code handling (audit 1.2.63): the client sends a code stamp
(mtime_ns+size of pbc.py/pbagent.py/pbz.py). On mismatch the agent
replies {"stale":true} WITHOUT executing, stops accepting, and
exits once in-flight requests drain -- it no longer os._exit()s
mid-flight, killing other callers' ops after they were sent.
"""
import json, os, socket, sys, threading, time

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
os.chdir(HERE)
SOCK = os.environ.get("PB_AGENT_SOCK", "/tmp/pbagent.sock")
IDLE = int(os.environ.get("PB_AGENT_IDLE", "3600"))


def _code_stamp():
    out = []
    for name in ("pbc.py", "pbagent.py", "pbz.py"):
        try:
            st = os.stat(os.path.join(HERE, name))
            out.append(f"{name}:{st.st_mtime_ns}:{st.st_size}")
        except OSError:
            out.append(f"{name}:missing")
    return "|".join(out)


CODE_STAMP = _code_stamp()

from pbc import PBClient, CFTimeout, DirectError

client = PBClient(pool=4)
last = [time.time()]
active = [0]
active_lock = threading.Lock()
stopping = threading.Event()
server_sock = [None]


def _prewarm():
    for _ in range(4):
        try:
            client.cmd("ping", {}, timeout=15)
        except Exception:
            break


threading.Thread(target=_prewarm, daemon=True).start()


def _heartbeat():
    while not stopping.is_set() and time.time() - last[0] < IDLE:
        time.sleep(45)
        try:
            client.cmd("ping", {}, timeout=15)
        except Exception:
            pass
        # CF heartbeat removed: measured 15s queue spike (2026-12-25),
        # CF keepalive stays warm via real traffic + persistent conn.


threading.Thread(target=_heartbeat, daemon=True).start()


def _begin_stop():
    """Stop accepting; main loop exits when in-flight drains."""
    if stopping.is_set():
        return
    stopping.set()
    srv = server_sock[0]
    if srv is not None:
        try:
            srv.close()
        except Exception:
            pass
    try:
        os.unlink(SOCK)
    except OSError:
        pass


def handle(conn):
    with active_lock:
        active[0] += 1
    try:
        conn.settimeout(30)
        buf = b""
        deadline = time.time() + 30
        while b"\n" not in buf:
            left = deadline - time.time()
            if left <= 0:
                return
            conn.settimeout(left)
            d = conn.recv(1048576)
            if not d:
                return
            buf += d
            if len(buf) > 4 * 1024 * 1024:
                return
        req = json.loads(buf.split(b"\n", 1)[0])
        last[0] = time.time()
        # Stale check BEFORE executing anything. Old clients that
        # only send pbc_mtime are treated as stale once (they then
        # respawn us with the new protocol).
        if req.get("code_stamp") != CODE_STAMP:
            conn.sendall(b'{"stale":true}\n')
            _begin_stop()
            return
        try:
            res = client.cmd(req["op"], req.get("args") or {},
                             confirm=bool(req.get("confirm")),
                             timeout=int(req.get("timeout") or 120),
                             transport=req.get("transport"))
            out = {"res": res}
        except CFTimeout as e:
            out = {"cf_timeout": {"id": e.command["id"],
                                  "ts": e.command["ts"]}}
        except DirectError as e:
            out = {"direct_error": str(e), "sent": e.sent}
        except Exception as e:
            out = {"error": repr(e)}
        conn.sendall((json.dumps(out, ensure_ascii=False) + "\n").encode())
    except Exception:
        pass
    finally:
        conn.close()
        with active_lock:
            active[0] -= 1


def main():
    try:
        os.unlink(SOCK)
    except FileNotFoundError:
        pass
    srv = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    srv.bind(SOCK)
    os.chmod(SOCK, 0o600)
    srv.listen(16)
    srv.settimeout(5)
    server_sock[0] = srv
    while not stopping.is_set() and time.time() - last[0] < IDLE:
        try:
            conn, _ = srv.accept()
        except socket.timeout:
            continue
        except OSError:
            break  # listener closed by _begin_stop
        threading.Thread(target=handle, args=(conn,), daemon=True).start()
    # Drain in-flight (bounded) before exiting so a stale-triggered
    # shutdown never kills an op that was already sent.
    drain_deadline = time.time() + 180
    while time.time() < drain_deadline:
        with active_lock:
            if active[0] <= 0:
                break
        time.sleep(0.2)
    try:
        os.unlink(SOCK)
    except OSError:
        pass


if __name__ == "__main__":
    main()
