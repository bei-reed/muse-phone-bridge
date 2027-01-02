#!/usr/bin/env python3
"""VM-side phonebridge client: 18711 direct (default) + CF fallback.

Transports
  direct  TCP line-JSON to daemon 127.0.0.1:18711 on the phone,
          reached through the Muse Tailscale proxy (HTTPS_PROXY host,
          port 3130, HTTP CONNECT to <phone tailnet IP>:18711).
          Eligible ops: all ops (daemon 1.4.9-zr localOpAllowed,
          deployed 2026-12-23). One persistent connection
          is reused by PBClient / `batch`; requests are multiplexed
          by id over a small pool (server answers sequentially per
          connection, so parallelism = more connections).
          exec goes direct too (2026-12-23, all links
          direct-first) via the 18711 daemon by default; the
          18710 sidecar JSON protocol is opt-in
          (PB_EXEC_SIDECAR_JSON=1, ledger at-most-once by command
          id, duplicate id = exit 125 result-unknown, no replay).
          The old 18710 space protocol was removed in 1.2.94.
          CF is the fallback when direct is
          unreachable before sending.
          Other daemon ops (ping/health/status/file_*/...) go
          direct too since daemon 1.4.9-zr shipped 2026-12-23.
  cf      Cloudflare relay envelope (previous behaviour, unchanged
          wire format). Used for non-eligible ops, when direct is
          unconfigured/unreachable BEFORE the request is sent, and
          on explicit --cf. A direct failure after sending is NOT
          silently resent for mutating ops (at-most-once dedup would
          eat the result as exit 125); read-only ops retry via CF
          under a fresh id. Default race (CF先发/TL同id接管): a 125
          from either leg polls the same id over TL for the daemon
          replay result until timeout instead of reporting a bare
          failure; TL fast-fail without a 125 only waits a short
          CF grace, then result-unknown (never a blind rerun).

Config (direct): env PB_DIRECT_HOST / PB_DIRECT_PORT /
PB_DIRECT_TOKEN, else phonebridge-client.json direct_* fields
(0600; provision with `pbc.py provision-direct <host>`, which pulls
the token over the encrypted CF envelope and never prints it).
PB_TRANSPORT=direct|cf|calendar forces a transport;
--direct/--cf/--calendar per call (calendar: cmd/macro only).

Defaults injected client-side (explicit args always win):
  vd_shot  format=jpeg max_width=720 quality=75
           (full PNG only when format=png or full=true is passed;
           crop_x/crop_y/crop_w/crop_h pass through to daemon)
  vd_macro final_vd_shot defaults ON unless final_vd_shot=false
           (one round trip: steps + small JPEG evidence)

Usage:
  .venv/bin/python pbc.py cmd <op> [args-json|@file|-] [--confirm]
                          [--direct|--cf|--calendar] [--timeout SEC]
  .venv/bin/python pbc.py macro @steps.json [--confirm] [--no-shot]
                          [--direct|--cf|--calendar]
      --calendar (or PB_TRANSPORT=calendar) only supports cmd/macro;
      batch/push-file/pull-file with calendar is a usage error.
      steps.json: [{"op":"vd_tap_text","args":{"text":"..."}}, ...]
      or {"steps":[...], "owner":"main", ...}  (vd_macro in 1 trip)
  .venv/bin/python pbc.py batch [--confirm]
      stdin lines: {"op":..., "args":{...}, "confirm":bool}
      stdout lines: result JSON (+_transport,_ms). Persistent
      direct connection reused across lines; CF per line if needed.
  .venv/bin/python pbc.py push-file <local> <phone-abs-path> [--mode=0755]
  .venv/bin/python pbc.py pull-file <phone-abs-path> <local> [--cf|--direct]
      Size-based legs (三条腿 c, 2026-12-28): >4MiB (PB_BIGFILE_BYTES)
      CF encrypted-envelope chunks first (daemon file_chunk_push/
      pull, push 1MiB / pull 256KiB chunks, per-chunk ack state for
      resume, whole-file MD5 verified, staging file renamed into
      place), TL native file stream (daemon >=1.4.11 file_put/
      file_get) as fallback; <=4MiB TL first, CF chunks fallback.
      --cf/--direct (or PB_TRANSPORT) force one leg, no fallback.
      File bytes never travel a public link.
  .venv/bin/python pbc.py provision-direct <phone-tailnet-ip>
  .venv/bin/python pbc.py direct-status   # config + CONNECT probe

Importable: from pbc import PBClient; c=PBClient(); c.cmd("vd_status")
Result JSON on stdout; timing/transport to stderr. Exit 3 = CF 504
(phone produced no result in Worker's 25s; calendar fallback with
same id/ts via pbz.py, see git history of this file / 复盘 doc).
"""
import base64, gzip, hashlib, http.client, json, os, re, shlex, socket, ssl, sys
import threading, time
import urllib.parse, uuid

HERE = os.path.dirname(os.path.abspath(__file__))
if HERE not in sys.path:
    sys.path.insert(0, HERE)
DIRECT_CFG = os.path.join(HERE, "phonebridge-direct.json")

# Lazy config/crypto loading: importing pbc must not crash when the
# CF state/key files or cryptography are absent (direct-only use,
# tooling, tests). Everything loads on first actual use.
_lazy = {}


def _pbz():
    if "pbz" not in _lazy:
        import pbz
        _lazy["pbz"] = pbz
    return _lazy["pbz"]


def load_secret():
    return _pbz().load_secret()


def derive_key(secret):
    return _pbz().derive_key(secret)


def _read_args_arg(arg):
    return _pbz()._read_args_arg(arg)


def _aesgcm(key):
    if "AESGCM" not in _lazy:
        from cryptography.hazmat.primitives.ciphers.aead import AESGCM
        _lazy["AESGCM"] = AESGCM
    return _lazy["AESGCM"](key)


def _client_cfg():
    if "CLIENT_CFG" not in _lazy:
        # Explicit error on malformed client JSON (same as pbz):
        # silently treating it as empty misleads debugging.
        _lazy["CLIENT_CFG"] = _pbz().client_config()
    return _lazy["CLIENT_CFG"]


def _state():
    if "STATE" not in _lazy:
        cfg = _client_cfg()
        if not cfg.get("cf_url"):
            raise RuntimeError(
                "no cf_url in phonebridge-client.json")
        _lazy["STATE"] = {"url": cfg["cf_url"]}
    return _lazy["STATE"]


def _key():
    if "KEY" not in _lazy:
        cfg = _client_cfg()
        if not cfg.get("cf_key"):
            raise RuntimeError(
                "no cf_key in phonebridge-client.json")
        _lazy["KEY"] = str(cfg["cf_key"]).strip()
    return _lazy["KEY"]


def _url():
    url = _state()["url"]
    u = urllib.parse.urlparse(url)
    if u.scheme != "https" or not u.hostname:
        raise ValueError(f"bad cf_url in client config: {url!r}")
    return url


def __getattr__(name):
    # Back-compat for external importers of pbc.STATE/KEY/URL.
    if name == "STATE":
        return _state()
    if name == "KEY":
        return _key()
    if name == "URL":
        return _url()
    raise AttributeError(name)


def _env_int(name, default, lo=None, hi=None):
    raw = os.environ.get(name)
    if raw is None or raw == "":
        return default
    try:
        v = int(raw)
    except (TypeError, ValueError):
        print(f"warning: ignoring invalid {name}={raw!r}", file=sys.stderr)
        return default
    if lo is not None:
        v = max(lo, v)
    if hi is not None:
        v = min(hi, v)
    return v


def _env_float(name, default, lo=None, hi=None):
    raw = os.environ.get(name)
    if raw is None or raw == "":
        return default
    try:
        v = float(raw)
    except (TypeError, ValueError):
        print(f"warning: ignoring invalid {name}={raw!r}", file=sys.stderr)
        return default
    if lo is not None:
        v = max(lo, v)
    if hi is not None:
        v = min(hi, v)
    return v


_HOST_RE = re.compile(r"^[A-Za-z0-9._-]+$")
_TOKEN_RE = re.compile(r"^[A-Za-z0-9._~+/=-]+$")


def _valid_host(host):
    return bool(host) and len(host) <= 253 and bool(_HOST_RE.match(host)) \
        and ".." not in host and not host.startswith((".", "-"))


def _valid_token(token):
    return bool(token) and 8 <= len(token) <= 4096 \
        and bool(_TOKEN_RE.match(token))


def _check_crlf(value, what):
    if value is None or any(c in str(value) for c in "\r\n \t\x00"):
        raise ValueError(f"bad {what}: contains whitespace/control")
    return value

EXIT_CF_TIMEOUT = 3
READONLY_OPS = {"vd_status", "vd_nodes", "vd_shot", "vd_alarm_status",
                "mailbox_list", "mailbox_read", "coord_status", "ping",
                "status", "health"}


def _is_readonly(op, args):
    """coord_status with content writes status/<owner>.md, so it
    is only read-only (safe fresh-id CF retry after a lost direct
    reply) when no content is carried."""
    if op == "coord_status":
        return not (args or {}).get("content")
    return op in READONLY_OPS


def direct_eligible(op):
    # daemon 1.4.9-zr localOpAllowed 放行全 op（2026-12-23 部署）；
    # exec 仍走 18710 侧车（cmd() 先判 exec），其余全走 18711。
    return bool(op)


SIDECAR_PORT = 18710


def apply_defaults(op, args):
    """Client-side perf defaults; explicit args always win."""
    a = dict(args or {})
    if op == "vd_shot" and not a.pop("full", False):
        a.setdefault("format", "jpeg")
        if a.get("format") in ("jpeg", "jpg"):
            a.setdefault("max_width", 720)
            a.setdefault("quality", 75)
    if op == "vd_macro":
        a.setdefault("final_vd_shot", True)
    return a


# ---------------- CF transport (unchanged envelope) ----------------

def encode_envelope(obj, secret):
    plain = json.dumps(obj, separators=(",", ":")).encode()
    gz = gzip.compress(plain, 9, mtime=0)
    flag, body = (b"G", gz) if len(gz) < len(plain) else (b"P", plain)
    nonce = os.urandom(12)
    ct = _aesgcm(derive_key(secret)).encrypt(nonce, body, None)
    return base64.urlsafe_b64encode(flag + nonce + ct).decode().rstrip("=")


def decode_envelope(s, secret):
    if len(s) > 24 * 1024 * 1024:
        raise ValueError("envelope too large")
    wire = base64.urlsafe_b64decode(s.strip() + "=" * (-len(s.strip()) % 4))
    if len(wire) < 14:
        raise ValueError("envelope too short")
    body = _aesgcm(derive_key(secret)).decrypt(wire[1:13], wire[13:], None)
    if wire[0:1] == b"G":
        body = gzip.decompress(body)
        if len(body) > 32 * 1024 * 1024:
            raise ValueError("envelope decompressed too large")
    return json.loads(body)


class CFTimeout(Exception):
    def __init__(self, command):
        self.command = command


_cf_lock = threading.Lock()
_cf_conn = None  # persistent HTTPSConnection via egress CONNECT tunnel


def _cf_connect(timeout):
    """TLS to CF relay through VM egress proxy CONNECT tunnel.
    Measured 2026-12-25: new conn ~490ms, reuse ~54ms TTFB."""
    u = urllib.parse.urlparse(_url())
    host = u.hostname
    if not _valid_host(host):
        raise ValueError(f"bad CF host: {host!r}")
    proxy = os.environ.get("HTTPS_PROXY") or os.environ.get("https_proxy")
    s = None
    try:
        if proxy:
            pu = urllib.parse.urlparse(proxy)
            if not _valid_host(pu.hostname or ""):
                raise ValueError("bad HTTPS_PROXY host")
            pport = pu.port or 3128
            if not (1 <= pport <= 65535):
                raise ValueError("bad HTTPS_PROXY port")
            s = socket.create_connection((pu.hostname, pport),
                                         timeout=timeout)
            s.settimeout(timeout)
            auth = ""
            if pu.username:
                user = urllib.parse.unquote(pu.username)
                pw = urllib.parse.unquote(pu.password or "")
                _check_crlf(user, "proxy user")
                _check_crlf(pw, "proxy password")
                cred = base64.b64encode(f"{user}:{pw}".encode()).decode()
                auth = f"Proxy-Authorization: Basic {cred}\r\n"
            s.sendall(f"CONNECT {host}:443 HTTP/1.1\r\n"
                      f"Host: {host}:443\r\n{auth}\r\n".encode())
            buf = b""
            while b"\r\n\r\n" not in buf:
                d = s.recv(4096)
                if not d:
                    raise ConnectionError("egress proxy closed CONNECT")
                buf += d
                if len(buf) > 16384:
                    raise ConnectionError("egress CONNECT response too large")
            if b" 200" not in buf.split(b"\r\n", 1)[0]:
                raise ConnectionError(f"egress CONNECT refused: {buf[:120]!r}")
        else:
            s = socket.create_connection((host, 443), timeout=timeout)
        s.settimeout(timeout)
        ss = ssl.create_default_context().wrap_socket(s, server_hostname=host)
        s = None  # owned by ss/conn now
        conn = http.client.HTTPSConnection(host, 443, timeout=timeout)
        conn.sock = ss
        return conn
    except Exception:
        if s is not None:
            try:
                s.close()
            except Exception:
                pass
        raise


def cf_cmd(command, timeout=35, cancel=None):
    """One CF envelope round trip. The pooled connection is checked
    out under the lock but the request itself runs unlocked, so a
    slow CF call never blocks other threads for its whole timeout.
    Retries reuse the same command id (daemon dedup) and stop when
    `cancel` is set (CF/TL race loser must not re-POST)."""
    timeout = max(1.0, min(float(timeout), 300.0))
    deadline = time.time() + timeout + 30
    cmd_id = str(command.get("id") or "")
    _check_crlf(cmd_id, "command id")
    env = encode_envelope(command, load_secret())
    path = urllib.parse.urlparse(_url()).path.rstrip("/") + "/vm/cmd"
    last_err = None
    for attempt in range(4):
        if cancel is not None and cancel.is_set():
            raise ConnectionError("cf cancelled (race loser)")
        remaining = deadline - time.time()
        if remaining <= 0:
            break
        attempt_timeout = min(timeout, remaining)
        conn = None
        pooled = False
        try:
            global _cf_conn
            with _cf_lock:
                if _cf_conn is not None:
                    conn, _cf_conn = _cf_conn, None
                    pooled = True
            if conn is None:
                conn = _cf_connect(attempt_timeout)
                pooled = True
            conn.sock.settimeout(attempt_timeout)
            conn.request(
                "POST", path, body=env.encode(),
                headers={"x-pb-key": _key(), "content-type": "text/plain",
                         "user-agent": "phonebridge/1.2.94",
                         "x-pb-cmd-id": cmd_id,
                         "connection": "keep-alive"})
            resp = conn.getresponse()
            raw = resp.read(16 * 1024 * 1024 + 1)
            if len(raw) > 16 * 1024 * 1024:
                raise ConnectionError("cf response too large")
            result_env = raw.decode()
            status = resp.status
            if resp.will_close:
                conn.close()
                conn = None
            if status == 504:
                raise CFTimeout(command)
            if status != 200:
                raise ConnectionError(f"cf http {status}")
            res = decode_envelope(result_env, load_secret())
            if not isinstance(res, dict):
                raise ConnectionError("cf result not an object")
            if res.get("id") is not None and str(res["id"]) != cmd_id:
                raise ConnectionError(
                    f"cf result id mismatch {res.get('id')!r} != {cmd_id!r}")
            return res
        except CFTimeout:
            raise
        except Exception as e:  # stale conn / egress flake; dedup by id
            last_err = e
            if conn is not None:
                try:
                    conn.close()
                except Exception:
                    pass
                conn = None
            if attempt + 1 < 4:
                if cancel is not None and cancel.wait(0.3):
                    raise ConnectionError("cf cancelled (race loser)")
                if cancel is None:
                    time.sleep(0.3)
        finally:
            if conn is not None:
                with _cf_lock:
                    if _cf_conn is None:
                        _cf_conn = conn
                    else:
                        try:
                            conn.close()
                        except Exception:
                            pass
    raise last_err or ConnectionError("cf deadline exceeded")


# ---------------- direct 18711 transport ----------------

def direct_config():
    cfg = {}
    if os.path.exists(DIRECT_CFG) and not os.path.islink(DIRECT_CFG):
        try:
            with open(DIRECT_CFG) as f:
                cfg = json.load(f)
            if not isinstance(cfg, dict):
                cfg = {}
        except Exception:
            cfg = {}
    ccfg = _client_cfg()
    host = (os.environ.get("PB_DIRECT_HOST") or ccfg.get("direct_host")
            or cfg.get("host"))
    token = (os.environ.get("PB_DIRECT_TOKEN")
             or ccfg.get("direct_token") or cfg.get("token"))
    port = (_env_int("PB_DIRECT_PORT", 0, 0, 65535)
            or ccfg.get("direct_port") or cfg.get("port") or 18711)
    try:
        port = int(port)
    except (TypeError, ValueError):
        return None
    if host and token and _valid_host(str(host)) \
            and _valid_token(str(token)) and 1 <= port <= 65535:
        return {"host": str(host), "port": port, "token": str(token)}
    return None


class DirectError(Exception):
    """sent=True: request may have executed; do not blind-resend."""
    def __init__(self, msg, sent=False):
        super().__init__(msg)
        self.sent = sent



# TL wire compression caps (阶段2): gzip1 line-JSON >8KiB, bin1
# binary frame (vd_shot raw, no base64), filegz1 text-file gzip.
# Old daemon ignores caps and answers plain; old client (no caps)
# gets plain from new daemon. Guardrails both sides: >8KiB only,
# compressed >=90% of plain -> plain, decompress capped 16MiB,
# gzip level 1 only.
WIRE_CAPS = ["gzip1", "bin1", "filegz1"]
_GZIP_THRESHOLD = 8 * 1024
_MAX_PLAIN_LINE = 16 * 1024 * 1024
_TEXT_EXTS = {".log", ".json", ".yaml", ".yml", ".md", ".txt"}


def _gzip1(plain):
    """gzip level 1; None when >=90% of plain (send plain)."""
    gz = gzip.compress(plain, 1, mtime=0)
    if len(gz) * 10 >= len(plain) * 9:
        return None
    return gz


def _gunzip_capped(data, cap=_MAX_PLAIN_LINE):
    out = gzip.decompress(data)
    if len(out) > cap:
        raise DirectError("decompressed line exceeds cap", sent=True)
    return out


def _encode_wire_line(plain):
    if len(plain) > _GZIP_THRESHOLD:
        gz = _gzip1(plain)
        if gz is not None:
            return b"GZ1 %d\n" % len(gz) + gz
    return plain + b"\n"


def _is_text_file(path):
    return os.path.splitext(str(path))[1].lower() in _TEXT_EXTS

class _Conn:
    def __init__(self, cfg, connect_timeout=8):
        self.cfg = cfg
        self.lock = threading.Lock()
        self.sock = None
        self.buf = b""
        self.connect_timeout = connect_timeout

    def _connect(self):
        proxy = os.environ.get("HTTPS_PROXY") or os.environ.get("https_proxy")
        if not proxy:
            raise DirectError("no HTTPS_PROXY for tailscale CONNECT")
        u = urllib.parse.urlparse(proxy)
        if not _valid_host(u.hostname or ""):
            raise DirectError("bad HTTPS_PROXY host")
        host, port = self.cfg["host"], self.cfg["port"]
        if not _valid_host(str(host)) or not (1 <= int(port) <= 65535):
            raise DirectError("bad direct host/port")
        s = None
        try:
            s = socket.create_connection((u.hostname, 3130),
                                         timeout=self.connect_timeout)
            s.settimeout(self.connect_timeout)
            s.sendall(f"CONNECT {host}:{port} HTTP/1.1\r\n"
                      f"Host: {host}:{port}\r\n\r\n".encode())
            resp = b""
            while b"\r\n\r\n" not in resp:
                d = s.recv(4096)
                if not d:
                    raise DirectError("tailscale proxy closed CONNECT "
                                      "(VM not joined / peer unreachable)")
                resp += d
                if len(resp) > 16384:
                    raise DirectError("proxy CONNECT response too large")
            status = resp.split(b"\r\n", 1)[0]
            if b" 200" not in status:
                raise DirectError(f"proxy CONNECT refused: {status!r}")
            self.buf = resp.split(b"\r\n\r\n", 1)[1]
            if len(self.buf) > 16 * 1024 * 1024:
                raise DirectError("proxy CONNECT leftover too large")
        except DirectError:
            if s is not None:
                try:
                    s.close()
                except Exception:
                    pass
            raise
        except Exception as e:
            if s is not None:
                try:
                    s.close()
                except Exception:
                    pass
            raise DirectError(f"direct connect failed: {e}")
        self.sock = s

    def _close_locked(self):
        if self.sock:
            try:
                self.sock.close()
            except Exception:
                pass
            self.sock = None
            self.buf = b""

    def close(self):
        with self.lock:
            self._close_locked()

    def _read_exact(self, n, deadline):
        while len(self.buf) < n:
            left = deadline - time.time()
            if left <= 0:
                raise DirectError("direct read total timeout", sent=True)
            self.sock.settimeout(left)
            d = self.sock.recv(262144)
            if not d:
                raise DirectError("direct connection closed awaiting "
                                  "result", sent=True)
            self.buf += d
            if len(self.buf) > _MAX_PLAIN_LINE + 1024 * 1024:
                raise DirectError("direct response too large", sent=True)
        out, self.buf = self.buf[:n], self.buf[n:]
        return out

    def _read_line_frame(self, deadline):
        while b"\n" not in self.buf:
            left = deadline - time.time()
            if left <= 0:
                raise DirectError("direct read total timeout", sent=True)
            self.sock.settimeout(left)
            d = self.sock.recv(262144)
            if not d:
                raise DirectError("direct connection closed awaiting "
                                  "result", sent=True)
            self.buf += d
            if len(self.buf) > _MAX_PLAIN_LINE + 1024 * 1024:
                raise DirectError("direct response too large", sent=True)
        raw, self.buf = self.buf.split(b"\n", 1)
        return raw

    def request(self, payload, timeout):
        with self.lock:
            if self.sock is None:
                self._connect()
            payload = dict(payload)
            payload.setdefault("caps", WIRE_CAPS)
            plain = json.dumps(payload, separators=(",", ":"),
                               ensure_ascii=False).encode()
            line = _encode_wire_line(plain)
            try:
                self.sock.settimeout(timeout)
                self.sock.sendall(line)
            except Exception as e:
                self._close_locked()
                raise DirectError(f"direct send failed: {e}", sent=False)
            try:
                deadline = time.time() + timeout
                raw = self._read_line_frame(deadline)
                if raw.startswith(b"GZ1 "):
                    n = int(raw[4:])
                    if n <= 0 or n > _MAX_PLAIN_LINE:
                        raise DirectError("bad GZ1 frame size", sent=True)
                    raw = _gunzip_capped(self._read_exact(n, deadline))
                elif raw.startswith(b"BIN1 "):
                    parts = raw.split()
                    hlen, dlen = int(parts[1]), int(parts[2])
                    if hlen <= 0 or hlen > 1024 * 1024 or dlen < 0 \
                            or dlen > _MAX_PLAIN_LINE:
                        raise DirectError("bad BIN1 frame size", sent=True)
                    header = json.loads(self._read_exact(hlen, deadline))
                    data = self._read_exact(dlen, deadline)
                    if header.get("data_len") != dlen or \
                            hashlib.md5(data).hexdigest() != \
                            header.get("data_md5"):
                        raise DirectError("BIN1 data md5 mismatch",
                                          sent=True)
                    # Rebuild base64 data for existing consumers;
                    # _wire_bytes/_plain_bytes prove the saving.
                    header["data"] = base64.b64encode(data).decode()
                    header["_wire_bytes"] = len(raw) + 1 + hlen + dlen
                    header["_plain_bytes"] = hlen + len(header["data"])
                    res = header
                    want_id = payload.get("id")
                    if want_id is not None and res.get("id") is not None \
                            and str(res["id"]) != str(want_id):
                        raise DirectError(
                            f"direct result id mismatch {res.get('id')!r}",
                            sent=True)
                    return res
                res = json.loads(raw)
            except DirectError:
                self._close_locked()
                raise
            except Exception as e:
                self._close_locked()
                raise DirectError(f"direct read failed: {e}", sent=True)
            if not isinstance(res, dict):
                self._close_locked()
                raise DirectError("direct result not an object", sent=True)
            want_id = payload.get("id")
            if want_id is not None and res.get("id") is not None \
                    and str(res["id"]) != str(want_id):
                self._close_locked()
                raise DirectError(
                    f"direct result id mismatch {res.get('id')!r}",
                    sent=True)
            return res


class PBClient:
    """Persistent multiplexed client: pool of direct connections,
    CF fallback per policy. Thread-safe cmd()."""

    def __init__(self, pool=4, transport=None, connect_timeout=8):
        self.cfg = direct_config()
        self.transport = transport or os.environ.get("PB_TRANSPORT")
        if self.transport not in (None, "", "direct", "cf"):
            raise ValueError(f"bad PB_TRANSPORT/transport: {self.transport!r}")
        if self.transport == "":
            self.transport = None
        pool = max(1, min(int(pool), 16))
        connect_timeout = max(1.0, min(float(connect_timeout), 60.0))
        self.pool = [_Conn(self.cfg, connect_timeout)
                     for _ in range(pool)] if self.cfg else []
        self._rr = 0
        self._rr_lock = threading.Lock()
        # short negative cache: don't pay CONNECT timeout per op
        # while tailnet is down; re-probe after 30s.
        self._direct_down_until = 0.0

    def _conn(self):
        with self._rr_lock:
            start = self._rr
            self._rr += 1
            # Prefer an idle connection over queueing behind a busy
            # one while pool mates sit unused.
            for i in range(len(self.pool)):
                c = self.pool[(start + i) % len(self.pool)]
                if not c.lock.locked():
                    return c
            return self.pool[start % len(self.pool)]

    def close(self):
        for c in self.pool:
            c.close()

    def _exec_sidecar_json_once(self, command, sock_timeout):
        """One 18710 JSON-protocol attempt (A path, space #221/#254).

        Sends {"token","id","ts","cmd_b64","confirm"} and reads one
        {"ok","exit","out_b64"} line from the dual handler. The JSON
        ledger stores only an empty marker (at-most-once), NOT the
        output, so there is no same-id replay: a duplicate id gets
        exit 125 with no result. Raises DirectError with sent=False
        only when nothing was sent."""
        cfg = dict(self.cfg, port=SIDECAR_PORT)
        conn = _Conn(cfg, self.pool[0].connect_timeout if self.pool else 8)
        try:
            conn._connect()  # raises DirectError(sent=False)
        except DirectError:
            raise
        except Exception as e:
            raise DirectError(f"sidecar json connect failed: {e}",
                              sent=False)
        s = conn.sock
        cmd = (command.get("args") or {}).get("cmd", "")
        payload = {"token": cfg["token"], "id": command["id"],
                   "ts": int(time.time()),
                   "cmd_b64": base64.b64encode(cmd.encode()).decode(),
                   "confirm": bool(command.get("confirm", False))}
        line = (json.dumps(payload, separators=(",", ":"),
                           ensure_ascii=False) + "\n").encode()
        try:
            s.settimeout(sock_timeout)
            s.sendall(line)
        except Exception as e:
            conn.close()
            raise DirectError(f"sidecar json send failed: {e}",
                              sent=False)
        buf = conn.buf or b""
        read_deadline = time.time() + sock_timeout
        try:
            while b"\n" not in buf:
                left = read_deadline - time.time()
                if left <= 0:
                    raise DirectError(
                        "sidecar json read total timeout", sent=True)
                s.settimeout(left)
                d = s.recv(262144)
                if not d:
                    break
                buf += d
                if len(buf) > 16 * 1024 * 1024:
                    raise DirectError("sidecar json reply too large",
                                      sent=True)
        except DirectError:
            conn.close()
            raise
        except Exception as e:
            conn.close()
            raise DirectError(f"sidecar json read failed: {e}",
                              sent=True)
        conn.close()
        raw = buf.split(b"\n", 1)[0].strip()
        if not raw:
            raise DirectError("sidecar json reply empty", sent=True)
        try:
            res = json.loads(raw)
            if res.get("id") is not None \
                    and str(res["id"]) != str(command["id"]):
                raise ValueError("sidecar json id mismatch")
            rc = int(res["exit"])
            if not (-1 <= rc <= 255):
                raise ValueError("sidecar json exit out of range")
            out = base64.b64decode(res.get("out_b64") or "").decode(
                errors="replace")
        except Exception as e:
            raise DirectError(f"sidecar json bad reply: {e}", sent=True)
        return {"id": command["id"], "ok": rc == 0, "out": out,
                "exit": rc, "kind": "text"}

    @staticmethod
    def _exec_unknown(command, why):
        """125 / lost-reply result for the JSON path: the command may
        already have executed and its output is unrecoverable from
        the ledger, so report result-unknown -- never success, never
        a blind fresh-id rerun of a write command. The caller must
        reconcile manually (check ledger / target state) first."""
        return {"id": command["id"], "ok": False, "exit": 125,
                "out": "", "kind": "text", "_unknown": True,
                "err": ("result unknown (%s): command may already "
                        "have executed; do not blindly rerun, "
                        "reconcile manually (ledger/target state) "
                        "first" % why)}

    def _exec_direct_json(self, command, timeout):
        """exec via 18710 JSON protocol. Semantics per space #221/#254/#255 (A offline段):
        - exit 125 (duplicate id) = result unknown, not success.
        - reply lost after send = result unknown (no same-id
          replay exists on this path; the legacy 18710 space
          protocol that replayed was removed in 1.2.94).
        - write commands (default): never auto-rerun under a fresh
          id on 125/lost reply; return _exec_unknown for manual
          reconciliation. Returning (not raising) also stops the
          caller falling back to CF and re-executing.
        - read-only commands (args.readonly=true, caller-declared):
          may retry exactly once under a fresh id.
        - 401/124 mean not executed -> DirectError(sent=False) so
          the caller may fall back.
        Opt-in only (PB_EXEC_SIDECAR_JSON=1); default client path
        is unchanged until the A真机段 is separately released."""
        args = command.get("args") or {}
        cmd = args.get("cmd", "")
        if not isinstance(cmd, str) or not cmd.strip() \
                or len(cmd) > 65536:
            return {"id": command["id"], "ok": False,
                    "err": "empty or oversized cmd", "kind": "text",
                    "_transport": "direct-18710-json", "_ms": 0}
        readonly = bool(args.get("readonly"))
        t = args.get("timeout") or 30
        try:
            t = int(t)
        except Exception:
            t = 30
        if t <= 0 or t > 300:
            t = 30
        sock_timeout = max(timeout, t + 30)
        t0 = time.time()
        attempt = command
        for n in (1, 2):
            try:
                res = self._exec_sidecar_json_once(attempt, sock_timeout)
            except DirectError as e:
                if not e.sent:
                    raise
                if readonly and n == 1:
                    attempt = dict(command, id=uuid.uuid4().hex,
                                   ts=int(time.time()))
                    continue
                res = self._exec_unknown(command,
                                         "reply lost after send")
                break
            if res["exit"] in (401, 124):
                raise DirectError(
                    f"sidecar json not executed exit={res['exit']}",
                    sent=False)
            if res["exit"] == 125:
                if readonly and n == 1:
                    attempt = dict(command, id=uuid.uuid4().hex,
                                   ts=int(time.time()))
                    continue
                res = self._exec_unknown(command, "duplicate id 125")
            break
        res["_transport"] = "direct-18710-json"
        res["_ms"] = round((time.time() - t0) * 1000)
        return res

    def _cmd_cf_first(self, command, op, args, timeout):
        """CF先发、headstart未回TL同id接管 (2026-12-28/29策略).

        125 semantics: a 125 from either leg means the same id is
        executing/executed on the other leg (daemon at-most-once).
        Never return it as a plain failure -- that invites a blind
        fresh-id rerun = duplicate execution. Instead poll the
        SAME id over TL until the caller's timeout: while the
        winner runs each poll gets 125, once it finishes the
        daemon replay cache returns the original result (handler
        never re-runs). Only at timeout (replay evicted / daemon
        restarted / TL unreachable throughout) report
        result-unknown. The CF box is checked every poll round,
        so a late CF result also wins.
        TL快速失败不等CF全程: if TL fails fast and no 125 has been
        seen, do not join the CF thread for its whole timeout.
        Retry the same id over TL for a short grace
        (PB_CF_FAIL_GRACE_MS, default 3s) -- a retry either
        executes first (CF never landed), gets 125/replay (CF
        landed), or keeps failing; if CF is still in flight after
        the grace, cancel its re-POSTs and return result-unknown
        promptly rather than blocking on CF. Seeing a 125 at any
        point extends polling to the full timeout.
        """
        head = _env_int("PB_CF_HEADSTART_MS", 1200, 0, 10000) / 1000
        poll_iv = _env_int("PB_REPLAY_POLL_MS", 500, 50, 10000) / 1000
        fail_grace = _env_int("PB_CF_FAIL_GRACE_MS", 3000,
                              0, 60000) / 1000
        if op == "exec":
            try:
                timeout = max(timeout,
                              int(args.get("timeout") or 30) + 30)
            except Exception:
                pass
        box = {}
        cancel = threading.Event()

        def run_cf():
            t0 = time.time()
            try:
                res = cf_cmd(command, timeout=max(35, min(timeout, 120)),
                             cancel=cancel)
                res["_transport"] = "cf"
                res["_ms"] = round((time.time() - t0) * 1000)
                box["res"] = res
            except Exception as e:
                box["err"] = e

        t0 = time.time()
        deadline = t0 + timeout
        th = threading.Thread(target=run_cf, daemon=True)
        th.start()
        th.join(min(head, max(0.05, deadline - time.time())))
        if "res" in box and box["res"].get("exit") != 125:
            return box["res"]
        seen125 = "res" in box  # CF 125: TL leg is executing
        if "err" in box and not self.cfg:
            raise box["err"]
        payload = dict(command, token=self.cfg["token"])

        def unknown(why):
            # Stop CF re-POSTs; an in-flight POST carries the same
            # id, so daemon dedup covers it -- never re-executes.
            cancel.set()
            unk = self._exec_unknown(command, why)
            unk["_transport"] = "direct-after-cf-headstart"
            unk["_ms"] = round((time.time() - t0) * 1000)
            return unk

        def cf_result():
            if "res" in box and box["res"].get("exit") != 125:
                return box["res"]
            return None

        # TL接管: 同command id, daemon去重防重复执行. First attempt
        # gets the full remaining timeout: it may be the executing
        # leg (CF never landed) running a long exec.
        tl_err = None
        try:
            res = self._conn().request(
                payload, max(0.1, deadline - time.time()))
            if res.get("exit") != 125:
                cancel.set()
                res["_transport"] = "direct-after-cf-headstart"
                res["_ms"] = round((time.time() - t0) * 1000)
                return res
            seen125 = True
        except Exception as e:
            tl_err = e
            got = cf_result()
            if got is not None:
                return got
            if "err" in box and not seen125:
                cancel.set()
                raise  # both legs finished with errors, no 125
        # Replay poll / TL retry loop (see docstring). Poll
        # attempts are capped at 10s: if a poll is the executing
        # leg and outlives the cap, execution continues daemon-
        # side and the next same-id poll gets 125/replay.
        poll_deadline = deadline if seen125 else min(
            deadline, time.time() + fail_grace)
        while True:
            got = cf_result()
            if got is not None:
                return got
            if "res" in box and not seen125:
                seen125 = True  # CF 125 landed during grace
                poll_deadline = deadline
            if "err" in box and not seen125 and tl_err is not None:
                cancel.set()
                raise tl_err  # both legs errored, no 125 seen
            now = time.time()
            if now >= poll_deadline:
                break
            time.sleep(min(poll_iv, poll_deadline - now))
            got = cf_result()
            if got is not None:
                return got
            if "res" in box and not seen125:
                seen125 = True
                poll_deadline = deadline
            now = time.time()
            if now >= poll_deadline:
                break
            try:
                res = self._conn().request(
                    payload, min(max(0.1, deadline - now), 10.0))
            except Exception as e:
                tl_err = e
                continue
            if res.get("exit") != 125:
                cancel.set()
                res["_transport"] = "direct-after-cf-headstart"
                res["_ms"] = round((time.time() - t0) * 1000)
                return res
            if not seen125:
                seen125 = True
                poll_deadline = deadline
        got = cf_result()
        if got is not None:
            return got
        if seen125 or "res" in box:
            return unknown(
                "duplicate id 125, replay not available before "
                "timeout")
        return unknown(
            "TL failed fast and CF still in flight after grace; "
            "command may execute via CF")

    def cmd(self, op, args=None, confirm=False, timeout=120,
            transport=None):
        if not op or not isinstance(op, str):
            raise ValueError("bad op")
        if transport not in (None, "direct", "cf"):
            raise ValueError(f"bad transport: {transport!r}")
        timeout = max(1.0, min(float(timeout), 3600.0))
        args = apply_defaults(op, args)
        command = {"id": uuid.uuid4().hex, "ts": int(time.time()),
                   "op": op, "confirm": confirm, "args": args}
        want = transport or self.transport
        # 2026-12-28: 桥CF优先TL回退。CF relay靠daemon长轮询,
        # 实测ping 18-26s(CF超时)远慢于TL 0.5s,硬切会拖死命令;
        # 故CF先发、PB_CF_HEADSTART_MS(默认1200,2026-12-29策略)未回则TL同id接管,
        # daemon按id去重,CF迟到结果丢弃。PB_TRANSPORT=direct/cf强制单腿。
        if (want is None and self.cfg and direct_eligible(op)
                and os.environ.get("PB_EXEC_SIDECAR_JSON") != "1"):
            return self._cmd_cf_first(command, op, args, timeout)
        use_direct = (want != "cf" and self.cfg and direct_eligible(op)
                      and (want == "direct"
                           or time.time() >= self._direct_down_until))
        if want == "direct" and not self.cfg:
            raise DirectError("direct not configured "
                              "(run provision-direct)")
        # exec default via 18711 persistent pool (full daemon
        # semantics; measured 303ms vs sidecar 704ms med,
        # 2026-12-25). PB_EXEC_SIDECAR_JSON=1 opts into the 18710
        # JSON path (A段, space #254/#255). The old 18710 space
        # protocol / PB_EXEC_SIDECAR entry was removed in 1.2.94;
        # JSON leg retained.
        if (op == "exec"
                and os.environ.get("PB_EXEC_SIDECAR_JSON") == "1"
                and want != "cf" and self.cfg
                and (want == "direct"
                     or time.time() >= self._direct_down_until)):
            try:
                return self._exec_direct_json(command, timeout)
            except DirectError as e:
                if e.sent or want == "direct":
                    raise
                self._direct_down_until = time.time() + 30
                print(f"exec json direct unavailable ({e}); "
                      "CF fallback", file=sys.stderr)
        if use_direct:
            if op == "exec":
                try:
                    timeout = max(timeout, int(args.get("timeout") or 30) + 30)
                except Exception:
                    pass
            payload = dict(command, token=self.cfg["token"])
            t0 = time.time()
            try:
                res = self._conn().request(payload, timeout)
                res["_transport"] = "direct"
                res["_ms"] = round((time.time() - t0) * 1000)
                return res
            except DirectError as e:
                if not e.sent:
                    self._direct_down_until = time.time() + 30
                    if want == "direct":
                        raise
                    print(f"direct unavailable ({e}); CF fallback",
                          file=sys.stderr)
                elif _is_readonly(op, args) and want != "direct":
                    print(f"direct lost after send ({e}); readonly, "
                          "CF retry fresh id", file=sys.stderr)
                    command = dict(command, id=uuid.uuid4().hex,
                                   ts=int(time.time()))
                else:
                    raise
        t0 = time.time()
        res = cf_cmd(command, timeout=max(35, min(timeout, 120)))
        res["_transport"] = "cf"
        res["_ms"] = round((time.time() - t0) * 1000)
        return res


# ---------------- file transfer: size-based leg selection ----------------
# 三条腿方案 c (2026-12-28): >4MiB CF encrypted-envelope chunks first,
# TL native file stream fallback; <=4MiB TL first, CF chunks fallback.
# CF path reuses daemon file_info/file_chunk_push/file_chunk_pull/
# file_verify ops over the AES-256-GCM envelope (cf_cmd); file bytes
# never go through a public link. Measured 2026-12-28: push 1MiB
# chunk ~475-525KiB/s, 256KiB ~150-200KiB/s; pull is capped at
# 256KiB/chunk by daemon file_chunk_pull (~210-290KiB/s); parallel
# CF windows (2/4) gave no gain (daemon CF loop is sequential and
# the VM egress proxy is the bottleneck), so chunks go sequentially.
# Resume: per-chunk acks (offset -> chunk MD5) persist in a state
# file; a rerun skips acked chunks, whole-file MD5 is verified at
# the end, and a push MD5 mismatch triggers one compare-and-repair
# pass over the staging file before giving up to the TL fallback.

BIGFILE_THRESHOLD = _env_int("PB_BIGFILE_BYTES", 4 * 1024 * 1024, 0, 1 << 40)
CF_PUSH_CHUNK = _env_int("PB_CF_PUSH_CHUNK_BYTES", 1024 * 1024,
                         65536, 2 * 1024 * 1024)
CF_PULL_CHUNK = _env_int("PB_CF_PULL_CHUNK_BYTES", 262144,
                         65536, 262144)


def _stall_secs():
    override = globals().get("_STALL_OVERRIDE")
    if override is not None:
        return float(override)
    return _env_float("PB_CF_STALL_SECS", 15.0, 1.0, 3600.0)
BIGFILE_STATE_DIR = os.environ.get("PB_BIGFILE_STATE_DIR") \
    or "/tmp/pbc-bigfile-state"


class BigFileError(Exception):
    pass


def _file_md5_size(path):
    h = hashlib.md5()
    size = 0
    with open(path, "rb") as f:
        while True:
            d = f.read(1024 * 1024)
            if not d:
                break
            h.update(d)
            size += len(d)
    return h.hexdigest(), size


def _chunks(total, chunk):
    if total <= 0:
        return [(0, 0)]
    return [(off, min(chunk, total - off))
            for off in range(0, total, chunk)]


def _state_path(key):
    if os.path.islink(BIGFILE_STATE_DIR):
        raise BigFileError("bigfile state dir is a symlink")
    os.makedirs(BIGFILE_STATE_DIR, exist_ok=True)
    if os.path.islink(BIGFILE_STATE_DIR):
        raise BigFileError("bigfile state dir is a symlink")
    try:
        os.chmod(BIGFILE_STATE_DIR, 0o700)
    except OSError:
        pass
    name = hashlib.sha256(key.encode()).hexdigest()[:32] + ".json"
    return os.path.join(BIGFILE_STATE_DIR, name)


def _state_load(key, meta):
    try:
        path = _state_path(key)
        if os.path.islink(path) or os.path.getsize(path) > 1024 * 1024:
            return {}
        with open(path) as f:
            st = json.load(f)
        if not isinstance(st, dict):
            return {}
    except Exception:
        return {}
    if any(st.get(k) != v for k, v in meta.items()):
        return {}
    acked = {}
    for off, cmd5 in (st.get("acked") or {}).items():
        try:
            acked[int(off)] = str(cmd5)
        except Exception:
            pass
    return acked


def _state_save(key, meta, acked):
    p = _state_path(key)
    if os.path.islink(p):
        raise BigFileError("bigfile state file is a symlink")
    tmp = p + f".tmp{os.getpid()}.{uuid.uuid4().hex[:8]}"
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_EXCL
                 | getattr(os, "O_NOFOLLOW", 0), 0o600)
    try:
        with os.fdopen(fd, "w") as f:
            json.dump(dict(meta,
                           acked={str(k): v for k, v in acked.items()}), f)
        os.rename(tmp, p)
    except Exception:
        try:
            os.remove(tmp)
        except OSError:
            pass
        raise


def _state_clear(key):
    try:
        os.remove(_state_path(key))
    except OSError:
        pass


def _cf_op(op, args, confirm=False, timeout=60, retries=3,
           allow_not_ok=False):
    """One daemon op over the CF envelope, fresh id per attempt.
    Only used for idempotent file ops (chunk push/pull at a fixed
    offset, info, verify) plus the staging rename, whose caller
    reconciles a lost reply by MD5. Guard/perm rejections are not
    retried."""
    last = None
    for attempt in range(retries):
        command = {"id": uuid.uuid4().hex, "ts": int(time.time()),
                   "op": op, "confirm": confirm, "args": args}
        try:
            res = cf_cmd(command, timeout=timeout)
        except Exception as e:  # CFTimeout 504 / egress flake
            last = e
            if attempt + 1 < retries:
                time.sleep(0.5 * (attempt + 1))
            continue
        if res.get("ok") or allow_not_ok:
            return res
        err = str(res.get("err") or res.get("out") or "not ok")
        if err.startswith("guard:") or "perm_level" in err:
            raise BigFileError(f"cf {op} rejected: {err}")
        last = BigFileError(f"cf {op} failed: {err}")
        if attempt + 1 < retries:
            time.sleep(0.5 * (attempt + 1))
    raise BigFileError(f"cf {op} failed after {retries} attempts: {last}")


def _cf_file_info(path):
    """{size,md5} or None when the phone file does not exist.
    Probe via bridge cmd (CF-first hedged, TL takeover) instead of
    raw CF queue: raw CF file_info timed out twice 2026-12-28 and
    wasted ~50s before TL fallback."""
    try:
        client = PBClient(pool=1)
        try:
            res = client.cmd("file_info", {"path": path}, timeout=30)
        finally:
            client.close()
    except Exception:
        res = _cf_op("file_info", {"path": path}, timeout=35, retries=2,
                     allow_not_ok=True)
    if not res.get("ok"):
        err = str(res.get("err") or "")
        if "no such file" in err or "not exist" in err:
            return None
        raise BigFileError(f"cf file_info failed: {err}")
    return json.loads(res["out"])


def _cf_pull_chunk(path, offset, length):
    res = _cf_op("file_chunk_pull",
                 {"path": path, "offset": offset, "length": length})
    data = base64.b64decode(res.get("data") or "")
    if len(data) != length:
        raise BigFileError(
            f"cf pull chunk @{offset} short {len(data)}/{length}")
    return data


def _cf_push_chunk(path, offset, data):
    res = _cf_op("file_chunk_push",
                 {"path": path, "offset": offset,
                  "data": base64.b64encode(data).decode()},
                 confirm=True)
    try:
        meta = json.loads(res.get("out") or "{}")
    except Exception:
        meta = {}
    if meta.get("bytes") != len(data) or meta.get("offset") != offset:
        raise BigFileError(
            f"cf push chunk @{offset} bad ack {res.get('out')!r}")


def _push_file_cf(local, remote, mode, md5, size):
    t0 = time.time()
    staging = remote + ".pbpart-" + md5[:16]
    key = f"push|{remote}|{md5}|{size}"
    meta = {"md5": md5, "size": size, "chunk": CF_PUSH_CHUNK,
            "remote": remote}
    acked = _state_load(key, meta)
    plan = _chunks(size, CF_PUSH_CHUNK)
    info = _cf_file_info(staging)
    if info and info["size"] > size:
        _cf_op("exec", {"cmd": "rm -f " + shlex.quote(staging)},
               confirm=True, timeout=35)
        info, acked = None, {}
    if info and info["size"] == size and info["md5"] == md5:
        acked = {off: None for off, _ in plan}
    elif info is None:
        acked = {}
    resumed = 0
    with open(local, "rb") as f:
        def read_chunk(off, length):
            f.seek(off)
            data = f.read(length)
            if len(data) != length:
                raise BigFileError(f"local short read @{off}")
            return data

        if info and not acked and info["size"] > 0:
            # State lost but staging survived: verify the prefix
            # chunk by chunk (256KiB pull cap) and resume from the
            # chunks that already match.
            for off, length in plan:
                if off + length > info["size"]:
                    break
                want = read_chunk(off, length)
                got = b"".join(
                    _cf_pull_chunk(staging, off + s,
                                   min(CF_PULL_CHUNK, length - s))
                    for s in range(0, length, CF_PULL_CHUNK))
                if got == want:
                    acked[off] = hashlib.md5(want).hexdigest()
            if acked:
                _state_save(key, meta, acked)
        for idx, (off, length) in enumerate(plan):
            data = read_chunk(off, length)
            cmd5 = hashlib.md5(data).hexdigest()
            if acked.get(off) in (cmd5, None) and off in acked:
                resumed += 1
                continue
            ct0 = time.time()
            _cf_push_chunk(staging, off, data)
            acked[off] = cmd5
            _state_save(key, meta, acked)
            cel = time.time() - ct0
            print(f"cf push chunk {idx + 1}/{len(plan)} off={off} "
                  f"{length}B {round(cel * 1000)}ms",
                  file=sys.stderr)
            # 自适应(2026-12-29): 单块>15s且还有剩余 -> 换TL路
            if cel > _stall_secs() and idx + 1 < len(plan):
                raise BigFileError(
                    f"cf push chunk stall {cel:.1f}s>15s, switch leg")
        # Whole-file MD5 on the phone; one repair pass on mismatch.
        for repair in (False, True):
            res = _cf_op("file_verify", {"path": staging, "md5": md5},
                         timeout=60, allow_not_ok=True)
            vmeta = json.loads(res.get("out") or "{}")
            if vmeta.get("match") and vmeta.get("size") == size:
                break
            if repair:
                raise BigFileError(
                    f"cf push staging md5 mismatch after repair: {vmeta}")
            print("cf push staging md5 mismatch; repair pass",
                  file=sys.stderr)
            for off, length in plan:
                want = read_chunk(off, length)
                try:
                    got = b"".join(
                        _cf_pull_chunk(staging, off + s,
                                       min(CF_PULL_CHUNK, length - s))
                        for s in range(0, length, CF_PULL_CHUNK))
                except BigFileError:
                    got = None
                if got != want:
                    _cf_push_chunk(staging, off, want)
    cmd = f"mv -f {shlex.quote(staging)} {shlex.quote(remote)}"
    if mode:
        cmd += f" && chmod {mode & 0o777:o} {shlex.quote(remote)}"
    try:
        _cf_op("exec", {"cmd": cmd}, confirm=True, timeout=35, retries=2)
    except BigFileError:
        # Rename may have landed with the reply lost; MD5 decides.
        info = _cf_file_info(remote)
        if not info or info["md5"] != md5 or info["size"] != size:
            raise
    info = _cf_file_info(remote)
    if not info or info["md5"] != md5 or info["size"] != size:
        raise BigFileError(f"cf push final verify failed: {info}")
    _state_clear(key)
    return {"ok": True, "kind": "text",
            "out": json.dumps({"path": remote, "size": size,
                               "md5": md5, "transport": "cf-chunk",
                               "chunks": len(plan),
                               "resumed_chunks": resumed}),
            "_transport": "cf-chunk",
            "_ms": round((time.time() - t0) * 1000),
            "_local_md5": md5, "_size": size, "_chunks": len(plan),
            "_resumed_chunks": resumed}


def _pull_file_cf(remote, local, md5, size):
    t0 = time.time()
    part = local + ".pbpart-" + md5[:16]
    key = f"pull|{remote}|{os.path.abspath(local)}|{md5}|{size}"
    meta = {"md5": md5, "size": size, "chunk": CF_PULL_CHUNK,
            "remote": remote}
    plan = _chunks(size, CF_PULL_CHUNK) if size else []
    acked = _state_load(key, meta)
    resumed = 0
    if os.path.exists(part):
        pmd5, psize = _file_md5_size(part)
        if psize == size and pmd5 == md5:
            os.rename(part, local)
            _state_clear(key)
            return {"ok": True, "kind": "text",
                    "out": json.dumps({"path": remote, "size": size,
                                       "md5": md5,
                                       "transport": "cf-chunk",
                                       "chunks": len(plan),
                                       "resumed_chunks": len(plan)}),
                    "_transport": "cf-chunk",
                    "_ms": round((time.time() - t0) * 1000),
                    "_local_md5": md5, "_size": size,
                    "_chunks": len(plan),
                    "_resumed_chunks": len(plan)}
        # Keep only acked chunks whose bytes on disk still verify.
        verified = {}
        with open(part, "rb") as f:
            for off, length in plan:
                if off not in acked:
                    continue
                f.seek(off)
                data = f.read(length)
                if len(data) == length and \
                        hashlib.md5(data).hexdigest() == acked[off]:
                    verified[off] = acked[off]
        acked = verified
    else:
        acked = {}
    parent = os.path.dirname(os.path.abspath(local))
    os.makedirs(parent, exist_ok=True)
    with open(part, "r+b" if os.path.exists(part) else "w+b") as f:
        for idx, (off, length) in enumerate(plan):
            if off in acked:
                resumed += 1
                continue
            ct0 = time.time()
            data = _cf_pull_chunk(remote, off, length)
            f.seek(off)
            f.write(data)
            f.flush()
            acked[off] = hashlib.md5(data).hexdigest()
            _state_save(key, meta, acked)
            cel = time.time() - ct0
            print(f"cf pull chunk {idx + 1}/{len(plan)} off={off} "
                  f"{length}B {round(cel * 1000)}ms",
                  file=sys.stderr)
            if cel > _stall_secs() and idx + 1 < len(plan):
                raise BigFileError(
                    f"cf pull chunk stall {cel:.1f}s>15s, switch leg")
        f.truncate(size)
    got_md5, got_size = _file_md5_size(part)
    if got_md5 != md5 or got_size != size:
        raise BigFileError(
            f"cf pull md5 mismatch {got_md5} != {md5} "
            f"({got_size}/{size}B); part kept for resume: {part}")
    os.rename(part, local)
    _state_clear(key)
    return {"ok": True, "kind": "text",
            "out": json.dumps({"path": remote, "size": size,
                               "md5": md5, "transport": "cf-chunk",
                               "chunks": len(plan),
                               "resumed_chunks": resumed}),
            "_transport": "cf-chunk",
            "_ms": round((time.time() - t0) * 1000),
            "_local_md5": md5, "_size": size, "_chunks": len(plan),
            "_resumed_chunks": resumed}


# ---------------- TL native file stream (daemon >=1.4.11) ----------------

def _file_stream_conn(cfg, timeout=30):  # TL流停滞30s换路(2026-12-29)
    conn = _Conn(cfg, connect_timeout=10)
    conn._connect()
    conn.sock.settimeout(timeout)
    return conn


def _read_line(conn, timeout=30):
    deadline = time.time() + timeout
    while b"\n" not in conn.buf:
        left = deadline - time.time()
        if left <= 0:
            raise DirectError("file stream header total timeout",
                              sent=True)
        conn.sock.settimeout(left)
        d = conn.sock.recv(262144)
        if not d:
            raise DirectError("file stream closed awaiting header",
                              sent=True)
        conn.buf += d
        if len(conn.buf) > 1024 * 1024:
            raise DirectError("file stream header too large", sent=True)
    raw, conn.buf = conn.buf.split(b"\n", 1)
    return json.loads(raw)


def _push_file_tl(local, remote, mode=None, md5=None, size=None):
    cfg = direct_config()
    if not cfg:
        raise DirectError("direct not configured (provision-direct)")
    if md5 is None or size is None:
        md5, size = _file_md5_size(local)
    if size > 4 * 1024 * 1024 * 1024:
        raise DirectError("file too large for TL stream (>4GiB)")
    args = {"path": remote, "size": size, "md5": md5}
    if mode:
        args["mode"] = mode
    # Text-class gzip (阶段2-4): only log/json/yaml/md/txt >8KiB,
    # gzip-1, >=90% of plain stays plain. zip/apk/img/enc plain.
    send_path, wire_size = local, size
    gz_tmp = None
    if _is_text_file(remote) and size > _GZIP_THRESHOLD:
        gz_tmp = local + f".pbgz.{os.getpid()}"
        with open(local, "rb") as fin, open(gz_tmp, "wb") as fout:
            with gzip.GzipFile(fileobj=fout, mode="wb",
                               compresslevel=1, mtime=0) as gz:
                while True:
                    chunk = fin.read(262144)
                    if not chunk:
                        break
                    gz.write(chunk)
        gz_size = os.path.getsize(gz_tmp)
        if gz_size * 10 < size * 9:
            send_path, wire_size = gz_tmp, gz_size
            args["encoding"] = "gzip1"
            args["wire_size"] = wire_size
        else:
            os.remove(gz_tmp)
            gz_tmp = None
    hdr = {"token": cfg["token"], "id": uuid.uuid4().hex,
           "ts": int(time.time()), "op": "file_put",
           "confirm": True, "args": args, "caps": WIRE_CAPS}
    conn = _file_stream_conn(cfg)
    t0 = time.time()
    try:
        conn.sock.sendall((json.dumps(hdr) + "\n").encode())
        # Stream in chunks: never hold the whole file in memory.
        # Socket timeout (30s) is the stall detector per chunk.
        sent = 0
        with open(send_path, "rb") as f:
            while True:
                chunk = f.read(262144)
                if not chunk:
                    break
                conn.sock.sendall(chunk)
                sent += len(chunk)
        if sent != wire_size:
            raise DirectError(
                f"local file changed during push {sent}/{wire_size}",
                sent=True)
        res = _read_line(conn, timeout=120)
    finally:
        conn.close()
        if gz_tmp:
            try:
                os.remove(gz_tmp)
            except OSError:
                pass
    if not res.get("ok"):
        raise DirectError(f"tl file_put rejected: {res.get('err')}",
                          sent=True)
    res["_transport"] = "direct-filestream"
    res["_ms"] = round((time.time() - t0) * 1000)
    res["_local_md5"] = md5
    res["_size"] = size
    res["_wire_size"] = wire_size
    return res


def _pull_file_tl(remote, local):
    cfg = direct_config()
    if not cfg:
        raise DirectError("direct not configured (provision-direct)")
    hdr = {"token": cfg["token"], "id": uuid.uuid4().hex,
           "ts": int(time.time()), "op": "file_get",
           "args": {"path": remote}, "caps": WIRE_CAPS}
    conn = _file_stream_conn(cfg)
    t0 = time.time()
    part = local + f".pbpart.{os.getpid()}.{uuid.uuid4().hex[:8]}"
    try:
        conn.sock.sendall((json.dumps(hdr) + "\n").encode())
        res = _read_line(conn)
        if not res.get("ok"):
            raise DirectError(f"tl file_get rejected: {res.get('err')}",
                              sent=True)
        meta = json.loads(res["out"])
        size, want_md5 = int(meta["size"]), str(meta["md5"])
        encoding = meta.get("encoding") or ""
        wire_size = int(meta.get("wire_size") or size)
        if size < 0 or size > 4 * 1024 * 1024 * 1024:
            raise DirectError(f"tl file_get bad size {size}", sent=True)
        if encoding not in ("", "gzip1") or wire_size < 0 \
                or wire_size > 4 * 1024 * 1024 * 1024:
            raise DirectError(f"tl file_get bad encoding {encoding!r}",
                              sent=True)
        if os.path.islink(part):
            raise DirectError("local part file is a symlink", sent=False)
        parent = os.path.dirname(os.path.abspath(local))
        os.makedirs(parent, exist_ok=True)
        h = hashlib.md5()
        got = 0
        buf = conn.buf
        conn.buf = b""
        # Stream to disk with incremental hash; 30s socket timeout
        # per recv is the stall detector.
        # Receive wire_size bytes; gzip1 text streams decompress
        # on the fly, plain size/md5 verified after (cap = size).
        gz = None
        plain_got = [0]

        def emit(chunk, f):
            if gz is not None:
                chunk = gz.decompress(chunk)
            if plain_got[0] + len(chunk) > size:
                raise DirectError("file stream plain exceeds size",
                                  sent=True)
            f.write(chunk)
            h.update(chunk)
            plain_got[0] += len(chunk)

        if encoding == "gzip1":
            import zlib
            gz = zlib.decompressobj(31)
        with open(part, "wb") as f:
            while got < wire_size:
                if buf:
                    chunk, buf = buf[:wire_size - got], \
                        buf[wire_size - got:]
                else:
                    conn.sock.settimeout(30)
                    chunk = conn.sock.recv(262144)
                    if not chunk:
                        raise DirectError(
                            f"file stream short read {got}/{wire_size}",
                            sent=True)
                emit(chunk, f)
                got += len(chunk)
            if gz is not None:
                tail = gz.flush()
                if tail:
                    if plain_got[0] + len(tail) > size:
                        raise DirectError(
                            "file stream plain exceeds size", sent=True)
                    f.write(tail)
                    h.update(tail)
                    plain_got[0] += len(tail)
        if plain_got[0] != size:
            raise DirectError(
                f"file stream plain {plain_got[0]}/{size}", sent=True)
        md5 = h.hexdigest()
        if md5 != want_md5:
            raise DirectError(f"pull md5 mismatch {md5} != {want_md5}",
                              sent=True)
        os.rename(part, local)
        part = None
    finally:
        conn.close()
        if part:
            try:
                os.remove(part)
            except OSError:
                pass
    res["_transport"] = "direct-filestream"
    res["_ms"] = round((time.time() - t0) * 1000)
    res["_local_md5"] = md5
    res["_size"] = size
    res["_wire_size"] = wire_size
    res["_encoding"] = encoding
    return res


def _want_transport(transport):
    want = transport or os.environ.get("PB_TRANSPORT") or None
    if want not in (None, "", "direct", "cf"):
        raise ValueError(f"bad PB_TRANSPORT/transport: {want!r}")
    return want or None


def push_file(local, remote, mode=None, transport=None):
    """Size-based leg selection: >4MiB CF chunks first, TL fallback;
    <=4MiB TL first, CF fallback. --cf/--direct force one leg."""
    want = _want_transport(transport)
    md5, size = _file_md5_size(local)
    if want == "direct":
        return _push_file_tl(local, remote, mode=mode, md5=md5, size=size)
    if want == "cf":
        return _push_file_cf(local, remote, mode, md5, size)
    first, second = ("cf", "tl") if size >= BIGFILE_THRESHOLD \
        else ("tl", "cf")
    print(f"push-file size={size} threshold={BIGFILE_THRESHOLD} "
          f"leg={first}-first", file=sys.stderr)
    try:
        return (_push_file_cf(local, remote, mode, md5, size)
                if first == "cf"
                else _push_file_tl(local, remote, mode=mode, md5=md5, size=size))
    except Exception as e:
        print(f"push-file {first} leg failed ({e}); {second} fallback",
              file=sys.stderr)
        try:
            res = (_push_file_tl(local, remote, mode=mode, md5=md5, size=size)
                   if second == "tl"
                   else _push_file_cf(local, remote, mode, md5, size))
        except Exception as e2:
            if first != "cf":
                raise
            # TL also bad: resume CF chunks, stall-switch off
            print(f"push-file tl failed ({e2}); cf resume",
                  file=sys.stderr)
            globals()["_STALL_OVERRIDE"] = 9999
            try:
                res = _push_file_cf(local, remote, mode, md5, size)
            finally:
                globals().pop("_STALL_OVERRIDE", None)
        res["_fallback_from"] = first
        return res


def pull_file(remote, local, transport=None):
    """Size-based leg selection. Size/MD5 probe is one file_info op
    (TL first, CF fallback) unless a leg is forced; the file bytes
    then travel the selected leg: >4MiB CF chunks first with TL
    fallback, <=4MiB TL first with CF fallback."""
    want = _want_transport(transport)
    if want == "direct":
        return _pull_file_tl(remote, local)
    info = None
    if want == "cf":
        info = _cf_file_info(remote)
    else:
        client = PBClient(pool=1)
        try:
            res = client.cmd("file_info", {"path": remote}, timeout=30)
            if res.get("ok"):
                info = json.loads(res["out"])
            else:
                raise BigFileError(
                    f"file_info probe failed: {res.get('err')}")
        finally:
            client.close()
    if not info:
        raise BigFileError(f"pull-file: no such phone file {remote}")
    md5, size = info["md5"], int(info["size"])
    if want == "cf":
        return _pull_file_cf(remote, local, md5, size)
    first, second = ("cf", "tl") if size >= BIGFILE_THRESHOLD \
        else ("tl", "cf")
    print(f"pull-file size={size} threshold={BIGFILE_THRESHOLD} "
          f"leg={first}-first", file=sys.stderr)
    try:
        return (_pull_file_cf(remote, local, md5, size)
                if first == "cf" else _pull_file_tl(remote, local))
    except Exception as e:
        print(f"pull-file {first} leg failed ({e}); {second} fallback",
              file=sys.stderr)
        try:
            res = (_pull_file_tl(remote, local) if second == "tl"
                   else _pull_file_cf(remote, local, md5, size))
        except Exception as e2:
            if first != "cf":
                raise
            print(f"pull-file tl failed ({e2}); cf resume",
                  file=sys.stderr)
            globals()["_STALL_OVERRIDE"] = 9999
            try:
                res = _pull_file_cf(remote, local, md5, size)
            finally:
                globals().pop("_STALL_OVERRIDE", None)
        res["_fallback_from"] = first
        return res


# ---------------- local persistent agent ----------------

AGENT_SOCK = os.environ.get("PB_AGENT_SOCK", "/tmp/pbagent.sock")


class AgentNotSent(Exception):
    """Connect failed before anything was sent: safe to spawn+retry."""


def _code_stamp():
    """Stamp of code the agent must match (audit 1.2.63: pbc.py mtime
    alone missed pbagent.py/pbz.py edits, and float mtime equality
    was fragile). mtime_ns+size for all three files."""
    out = []
    for name in ("pbc.py", "pbagent.py", "pbz.py"):
        try:
            st = os.stat(os.path.join(HERE, name))
            out.append(f"{name}:{st.st_mtime_ns}:{st.st_size}")
        except OSError:
            out.append(f"{name}:missing")
    return "|".join(out)


def _agent_sock_ok():
    path = AGENT_SOCK
    if not os.path.isabs(path) or len(path) > 100:
        return False
    try:
        st = os.lstat(path)
    except OSError:
        return True  # absent: spawn path handles it
    import stat as _stat
    if os.path.islink(path) or not _stat.S_ISSOCK(st.st_mode):
        return False
    if st.st_uid != os.getuid():
        return False
    return True


def _agent_request(req, timeout):
    if not _agent_sock_ok():
        raise AgentNotSent("agent socket path unsafe")
    s = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
    s.settimeout(timeout + 30)
    try:
        s.connect(AGENT_SOCK)
    except OSError as e:
        s.close()
        raise AgentNotSent(str(e))
    try:
        s.sendall((json.dumps(req, ensure_ascii=False) + "\n").encode())
        buf = b""
        deadline = time.time() + timeout + 30
        while b"\n" not in buf:
            left = deadline - time.time()
            if left <= 0:
                raise DirectError("agent reply total timeout", sent=True)
            s.settimeout(left)
            d = s.recv(1048576)
            if not d:
                raise DirectError("agent closed after send; op may "
                                  "have executed, not resending",
                                  sent=True)
            buf += d
            if len(buf) > 16 * 1024 * 1024:
                raise DirectError("agent reply too large", sent=True)
    except DirectError:
        raise
    except Exception as e:
        # Anything after connect+send is ambiguous: the agent may
        # have executed the op under a fresh command id. Never let
        # the caller fall back to a local resend (audit 1.2.63).
        raise DirectError(f"agent request failed after send: {e}",
                          sent=True)
    finally:
        s.close()
    out = json.loads(buf.split(b"\n", 1)[0])
    if not isinstance(out, dict):
        raise DirectError("agent reply not an object", sent=True)
    return out


_agent_hinted = [False]


def _agent_hint(msg):
    if not _agent_hinted[0]:
        _agent_hinted[0] = True
        print(f"pbagent unavailable: {msg}; running without resident "
              "agent (cold-start direct/CF per command)",
              file=sys.stderr)


def _spawn_agent():
    import subprocess
    if not _agent_sock_ok():
        _agent_hint("agent socket path not usable")
        return
    agent_py = os.path.join(HERE, "pbagent.py")
    if not os.path.isfile(agent_py):
        _agent_hint("pbagent.py missing beside pbc.py")
        return
    subprocess.Popen(
        [sys.executable, os.path.join(HERE, "pbagent.py")],
        stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
        stdin=subprocess.DEVNULL, start_new_session=True)
    for _ in range(50):
        if os.path.exists(AGENT_SOCK):
            # Socket file can predate listen(); probe connectability
            # by waiting a beat, the request retry handles refusal
            # as AgentNotSent.
            time.sleep(0.1)
            return
        time.sleep(0.1)


def agent_cmd(op, args, confirm, transport, timeout):
    """Via pbagent if reachable (auto-start once); None = use local.

    Retry policy (audit 1.2.63): only two cases may resend --
    AgentNotSent (nothing reached an agent) and stale (agent
    refused before executing and is exiting). A failure after send
    raises DirectError(sent=True) so run_one does NOT fall back to
    a local duplicate execution.
    """
    if os.environ.get("PB_NO_AGENT") == "1":
        return None
    req = {"op": op, "args": args, "confirm": confirm,
           "transport": transport, "timeout": timeout,
           "code_stamp": _code_stamp(),
           "pbc_mtime": os.path.getmtime(os.path.abspath(__file__))}
    spawned = False
    for attempt in range(3):
        try:
            out = _agent_request(req, timeout)
        except AgentNotSent:
            if spawned:
                _agent_hint("agent did not come up")
                return None
            spawned = True
            _spawn_agent()
            continue
        if out.get("stale"):
            # Not executed; old agent exits, spawn fresh and retry.
            if spawned and attempt >= 1:
                return None
            spawned = True
            time.sleep(0.3)
            _spawn_agent()
            continue
        if "res" in out:
            return out["res"]
        if "cf_timeout" in out:
            raise CFTimeout({"id": out["cf_timeout"]["id"],
                             "ts": out["cf_timeout"]["ts"]})
        if "direct_error" in out:
            raise DirectError(out["direct_error"], sent=out.get("sent"))
        raise RuntimeError(out.get("error", "agent error"))
    return None



def calendar_fallback(op, args, confirm, cmd_id=None, ts=None):
    """Encode the SAME logical command as calendar shards.

    Returns a result dict with events_json for the agent to pass to
    device calendar.events.create, then poll calendar.search on the
    2035-01-01 slot and decode with pbz.py decode. Same id/ts as the
    failed CF/TL attempt, so daemon at-most-once dedup prevents
    double execution if the earlier leg actually landed.
    Returns None when the calendar leg is disabled/unconfigured.
    """
    cfg = _client_cfg()
    if cfg.get("calendar") is False:
        return None
    try:
        events, mid, cid, cts = _pbz().cmd_encode(
            op, json.dumps(args or {}), confirm,
            cmd_id=cmd_id, ts=ts, quiet=True)
    except Exception as e:
        print(f"calendar fallback unavailable: {e}", file=sys.stderr)
        return None
    return {"ok": False, "fallback": "calendar", "id": cid, "ts": cts,
            "mid": mid, "events_json": events,
            "next": "calendar.events.create(events_json), then poll "
                    "calendar.search 2035-01-01 slot, then "
                    "pbz.py decode <search-result> --mid " + mid}

# ---------------- CLI ----------------

def _strip_meta(res):
    return {k: v for k, v in res.items() if not k.startswith("_")}


def run_one(client, op, args, confirm, transport, timeout):
    print(f"op={op}", file=sys.stderr)
    if transport == "calendar":
        fb = calendar_fallback(op, args, confirm)
        if fb is None:
            print("calendar leg not configured (secret missing?)",
                  file=sys.stderr)
            return 4
        print(json.dumps(fb, ensure_ascii=False))
        return EXIT_CF_TIMEOUT
    try:
        res = None
        if client is None:
            t0 = time.time()
            res = agent_cmd(op, args, confirm, transport, timeout)
            if res is not None:
                res["_ms"] = round((time.time() - t0) * 1000)
        if res is None:
            c = client or PBClient()
            try:
                res = c.cmd(op, args, confirm=confirm, timeout=timeout,
                            transport=transport)
            finally:
                if client is None:
                    c.close()
    except CFTimeout as e:
        c = e.command
        print(f"cf_timeout id={c['id']} ts={c['ts']} op={op} "
              f"auto-fallback=calendar same id/ts", file=sys.stderr)
        fb = calendar_fallback(op, args, confirm,
                               cmd_id=c["id"], ts=c["ts"])
        if fb is not None:
            print(json.dumps(fb, ensure_ascii=False))
        return EXIT_CF_TIMEOUT
    except DirectError as e:
        print(f"direct_error sent={e.sent}: {e}", file=sys.stderr)
        if not e.sent:
            # Nothing reached the phone: calendar leg is safe.
            fb = calendar_fallback(op, args, confirm)
            if fb is not None:
                print("auto-fallback=calendar (direct unsent)",
                      file=sys.stderr)
                print(json.dumps(fb, ensure_ascii=False))
                return EXIT_CF_TIMEOUT
        return 4
    print(f"id={res.get('id')} op={op} transport={res.get('_transport')} "
          f"roundtrip={res.get('_ms', 0) / 1000:.3f}s", file=sys.stderr)
    print(json.dumps(_strip_meta(res), ensure_ascii=False))
    return 0 if res.get("ok") else 1


def provision_direct(host):
    """Pull direct.token over CF envelope; store 0600, never print.

    """
    if not _valid_host(str(host)):
        print(f"provision failed: bad host {host!r}", file=sys.stderr)
        return 2
    command = {"id": uuid.uuid4().hex, "ts": int(time.time()),
               "op": "exec", "confirm": True,
               "args": {"cmd": "cat /data/adb/phonebridge/tailscale/"
                               "direct.token"}}
    res = cf_cmd(command)
    token = (res.get("out") or "").strip()
    if not res.get("ok") or not _valid_token(token) or len(token) < 16:
        print("provision failed: token not returned "
              f"(ok={res.get('ok')} exit={res.get('exit')} "
              f"err={res.get('err')!r})",
              file=sys.stderr)
        return 1
    if os.path.islink(DIRECT_CFG):
        print("provision failed: direct config is a symlink",
              file=sys.stderr)
        return 1
    os.makedirs(os.path.dirname(DIRECT_CFG), exist_ok=True)
    tmp = DIRECT_CFG + f".tmp{os.getpid()}.{uuid.uuid4().hex[:8]}"
    fd = os.open(tmp, os.O_WRONLY | os.O_CREAT | os.O_EXCL
                 | getattr(os, "O_NOFOLLOW", 0), 0o600)
    try:
        with os.fdopen(fd, "w") as f:
            json.dump({"host": host, "port": 18711, "token": token}, f)
        os.rename(tmp, DIRECT_CFG)
    except Exception:
        try:
            os.remove(tmp)
        except OSError:
            pass
        raise
    os.chmod(DIRECT_CFG, 0o600)
    print(f"direct config written host={host} port=18711 "
          f"token_len={len(token)} (value not printed)")
    # phonebridge-client.json direct_* outranks phonebridge-direct.json:
    # sync it so the freshly provisioned values actually take effect.
    try:
        ccfg = _client_cfg()
    except Exception as e:
        print(f"warning: client config unreadable ({e}); "
              "direct_* there may shadow provisioned values",
              file=sys.stderr)
        ccfg = {}
    if ccfg.get("direct_host") or ccfg.get("direct_token") \
            or ccfg.get("direct_port"):
        path = _pbz().client_config_path()
        synced = False
        if path and not os.path.islink(path):
            try:
                ccfg["direct_host"] = host
                ccfg["direct_port"] = 18711
                ccfg["direct_token"] = token
                tmp2 = path + f".tmp{os.getpid()}"
                fd2 = os.open(tmp2, os.O_WRONLY | os.O_CREAT | os.O_EXCL,
                              0o600)
                with os.fdopen(fd2, "w") as f:
                    json.dump(ccfg, f)
                os.rename(tmp2, path)
                os.chmod(path, 0o600)
                synced = True
            except Exception as e:
                print(f"warning: could not sync {path}: {e}",
                      file=sys.stderr)
        print("warning: phonebridge-client.json direct_* shadowed the "
              "provisioned config; " + (
                  f"synced {path} to the new host/token"
                  if synced else
                  "update direct_host/direct_token there manually"),
              file=sys.stderr)
    if os.environ.get("PB_DIRECT_HOST") or os.environ.get("PB_DIRECT_TOKEN"):
        print("warning: PB_DIRECT_HOST/PB_DIRECT_TOKEN env overrides "
              "provisioned config", file=sys.stderr)
    return 0


def direct_status():
    cfg = direct_config()
    if not cfg:
        print("direct: not configured (provision-direct <host>)")
        return 1
    print(f"direct: host={cfg['host']} port={cfg['port']} "
          f"token_len={len(cfg['token'])}")
    c = PBClient(pool=1, transport="direct", connect_timeout=10)
    t0 = time.time()
    try:
        res = c.cmd("vd_status", {}, timeout=15)
        print(f"direct vd_status ok={res.get('ok')} "
              f"ms={round((time.time() - t0) * 1000)} out={res.get('out')}")
        return 0 if res.get("ok") else 1
    except Exception as e:
        print(f"direct unreachable: {e}")
        return 1
    finally:
        c.close()


_KNOWN_FLAGS = {"--confirm", "--direct", "--cf", "--calendar", "--no-shot"}


def _parse_flags(argv):
    """Strict flag parsing: unknown flags and bad values are usage
    errors (exit 2), never silently ignored."""
    flags = []
    pos = []
    timeout = 120.0
    fmode = None
    for a in argv:
        if a.startswith("--timeout="):
            try:
                timeout = float(a.split("=", 1)[1])
            except ValueError:
                raise ValueError(f"bad --timeout value: {a!r}")
            if not (1 <= timeout <= 3600):
                raise ValueError("--timeout out of range 1..3600")
        elif a.startswith("--mode="):
            raw = a.split("=", 1)[1]
            try:
                fmode = int(raw, 8)
            except ValueError:
                raise ValueError(f"bad --mode value: {a!r}")
            if not (0 <= fmode <= 0o7777):
                raise ValueError("--mode out of range")
        elif a.startswith("--"):
            if a not in _KNOWN_FLAGS:
                raise ValueError(f"unknown flag: {a}")
            flags.append(a)
        else:
            pos.append(a)
    if sum(f in flags for f in ("--direct", "--cf", "--calendar")) > 1:
        raise ValueError("--direct/--cf/--calendar are mutually exclusive")
    transport = ("direct" if "--direct" in flags
                 else "cf" if "--cf" in flags
                 else "calendar" if "--calendar" in flags else None)
    return flags, pos, timeout, fmode, transport


def main(argv):
    if len(argv) < 2:
        print(__doc__, file=sys.stderr)
        return 2
    mode = argv[1]
    try:
        flags, pos, timeout, fmode, transport = _parse_flags(argv[2:])
    except ValueError as e:
        print(f"usage error: {e}", file=sys.stderr)
        return 2
    confirm = "--confirm" in flags
    if transport is None and os.environ.get("PB_TRANSPORT") == "calendar":
        transport = "calendar"
    if transport == "calendar" and mode not in ("cmd", "macro"):
        print(f"usage error: --calendar/PB_TRANSPORT=calendar only "
              f"supports cmd/macro, not {mode}", file=sys.stderr)
        return 2
    if mode == "provision-direct":
        if len(pos) != 1:
            print("usage: provision-direct <phone-tailnet-ip>",
                  file=sys.stderr)
            return 2
        return provision_direct(pos[0])
    if mode == "direct-status":
        if pos:
            print("usage: direct-status", file=sys.stderr)
            return 2
        return direct_status()
    if mode in ("push-file", "pull-file"):
        if len(pos) != 2:
            print(f"usage: {mode} <src> <dst>", file=sys.stderr)
            return 2
        try:
            res = (push_file(pos[0], pos[1], mode=fmode,
                             transport=transport)
                   if mode == "push-file"
                   else pull_file(pos[0], pos[1],
                                  transport=transport))
        except DirectError as e:
            print(f"direct_error sent={e.sent}: {e}", file=sys.stderr)
            return 4
        except Exception as e:
            print(f"{mode} failed: {e}", file=sys.stderr)
            return 4
        rate = ""
        if res.get("_size") and res.get("_ms"):
            rate = (f" size={res['_size']} "
                    f"rate={res['_size'] / (res['_ms'] / 1000) / 1024:.0f}"
                    "KiB/s")
        if res.get("_fallback_from"):
            rate += f" fallback_from={res['_fallback_from']}"
        print(f"op={mode} transport={res.get('_transport')} "
              f"roundtrip={res.get('_ms', 0) / 1000:.3f}s "
              f"md5={res.get('_local_md5')}{rate}", file=sys.stderr)
        print(json.dumps(_strip_meta(res), ensure_ascii=False))
        return 0 if res.get("ok") else 1
    if mode == "cmd":
        if not (1 <= len(pos) <= 2):
            print(__doc__, file=sys.stderr)
            return 2
        op = pos[0]
        try:
            args = _read_args_arg(pos[1] if len(pos) > 1 else None)
        except Exception as e:
            print(f"bad args: {e}", file=sys.stderr)
            return 2
        if args is not None and not isinstance(args, dict):
            print("bad args: expected JSON object", file=sys.stderr)
            return 2
        try:
            return run_one(None, op, args, confirm, transport, timeout)
        except RuntimeError as e:
            print(f"error: {e}", file=sys.stderr)
            return 4
    if mode == "macro":
        if len(pos) > 1:
            print("usage: macro @steps.json", file=sys.stderr)
            return 2
        try:
            raw = _read_args_arg(pos[0] if pos else "-")
        except Exception as e:
            print(f"bad macro args: {e}", file=sys.stderr)
            return 2
        args = raw if isinstance(raw, dict) else {"steps": raw}
        if "--no-shot" in flags:
            args["final_vd_shot"] = False
        try:
            return run_one(None, "vd_macro", args, confirm,
                           transport, timeout)
        except RuntimeError as e:
            print(f"error: {e}", file=sys.stderr)
            return 4
    if mode != "batch":
        print(__doc__, file=sys.stderr)
        return 2
    if pos:
        print("usage: batch [--confirm]", file=sys.stderr)
        return 2
    client = PBClient()
    try:
        rc = 0
        for line in sys.stdin:
            line = line.strip()
            if not line:
                continue
            if len(line) > 4 * 1024 * 1024:
                print(json.dumps({"ok": False,
                                  "err": "batch line too large"}),
                      flush=True)
                rc = rc or 2
                continue
            try:
                req = json.loads(line)
                if not isinstance(req, dict) \
                        or not isinstance(req.get("op"), str) \
                        or not req["op"]:
                    raise ValueError("batch line needs {op: str, ...}")
                if req.get("args") is not None \
                        and not isinstance(req["args"], dict):
                    raise ValueError("batch args must be an object")
                line_timeout = req.get("timeout", timeout)
                line_timeout = max(1.0, min(float(line_timeout), 3600.0))
                line_transport = req.get("transport", transport)
                if line_transport not in (None, "direct", "cf"):
                    raise ValueError("batch transport must be direct/cf")
            except Exception as e:
                # One bad line must not kill the whole batch.
                print(json.dumps({"ok": False,
                                  "err": f"bad batch line: {e}"}),
                      flush=True)
                rc = rc or 2
                continue
            try:
                res = client.cmd(
                    req["op"], req.get("args") or {},
                    confirm=(req["confirm"] is True if "confirm" in req else confirm),
                    timeout=line_timeout, transport=line_transport)
                if not res.get("ok"):
                    rc = rc or 1
            except CFTimeout as e:
                fb = calendar_fallback(
                    req["op"], req.get("args") or {},
                    req["confirm"] is True if "confirm" in req else confirm,
                    cmd_id=e.command["id"], ts=e.command["ts"])
                res = {"id": e.command["id"], "ok": False,
                       "exit": EXIT_CF_TIMEOUT,
                       "err": "cf 504, calendar fallback same id/ts",
                       "_transport": "cf"}
                if fb is not None:
                    res["fallback"] = "calendar"
                    res["mid"] = fb["mid"]
                    res["events_json"] = fb["events_json"]
                    res["next"] = fb["next"]
                rc = rc or EXIT_CF_TIMEOUT
            except DirectError as e:
                res = {"ok": False, "err": str(e), "sent": e.sent,
                       "_transport": "direct"}
                rc = rc or 4
            except Exception as e:
                res = {"ok": False, "err": str(e)}
                rc = rc or 4
            print(json.dumps(res, ensure_ascii=False), flush=True)
        return rc
    finally:
        client.close()


if __name__ == "__main__":
    sys.exit(main(sys.argv))
