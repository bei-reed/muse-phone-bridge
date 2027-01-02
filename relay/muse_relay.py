#!/usr/bin/env python3
# MPB-WATERMARK-7f3a9c1e-doujie keep-on-edit; Muse Phone Bridge original code, GPL-3.0.
"""Muse Bridge relay, self-hosted (stdlib only, GPL-3.0).

Same wire protocol and limits as relay/cloudflare-worker.js: a dumb
ciphertext forwarder. It hosts no code, no skill and no connect page
(every unknown path, including /connect, is a JSON 404). A phone dials
OUT and long-polls its room; a cloud Muse submits end-to-end encrypted
envelopes with the room's client token. Only SHA-256 hashes of the two
room tokens are kept; command payloads must carry an opaque `enc`
ciphertext field, so the relay can never become a readable command
channel.

  GET  /health
  POST /v1/rooms                              -> {roomId, phoneToken, clientToken, expiresAt}
  GET  /v1/rooms/:roomId/poll                 (Bearer phoneToken, long-poll)
  POST /v1/rooms/:roomId/submit               (Bearer clientToken) {reqId, kind, payload}
  POST /v1/rooms/:roomId/result               (Bearer phoneToken)  {reqId, result}
  GET  /v1/rooms/:roomId/result?reqId=...     (Bearer clientToken, long-poll)
  POST /v1/rooms/:roomId/register {phoneTokenHash, clientTokenHash} stable leg

Limits: roomId 128-bit, tokens 256-bit (hash-only), create-room
10/min/IP + 300/hour global, body <= 256 KiB, queue/results <= 20, envelope/result TTL
120 s, room idle TTL 30 days sliding, one phone poller and one result
waiter per reqId (latest wins), per-room submit/result 120/min.
Errors are {ok:false, error:"<stable_code>", message:"<human text>"}.

Run:  python3 muse_relay.py --port 18767   (put TLS in front for public use)
State is in-memory: restarting the relay drops all rooms (clients
re-create them). For a durable public relay use the Worker version.
"""
import argparse, hashlib, hmac, json, re, secrets, threading, time
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from urllib.parse import urlparse, parse_qs

ROOM_TTL = 30 * 24 * 3600
ENV_TTL = 120
MAX_BODY = 256 * 1024
MAX_CREATE_BODY = 16 * 1024
MAX_QUEUE = 20
MAX_RESULTS = 20
MAX_RESULT_WAITERS = 20
MAX_ROOMS = 5000
POLL_WAIT = 25
REDELIVER_AFTER = 10  # un-acked envelope is offered again
RESULT_WAIT = 25
CREATE_PER_MIN = 10
CREATE_PER_HOUR_GLOBAL = 300
ROOM_RATE_PER_MIN = 120
KINDS = {"pair", "pair_status", "command"}
REQ_ID_RE = re.compile(r"^[A-Za-z0-9_-]{8,64}$")
ROOM_ID_RE = re.compile(r"^[a-f0-9]{32}$")  # 128-bit hex

MESSAGES = {
    "not_found": "这个地址不存在。中继没有连接页，也不托管任何文件；请检查中继地址是否填对。",
    "method_not_allowed": "这个地址不支持这种请求方式，请检查客户端版本。",
    "bad_json": "请求内容不是合法的 JSON，请检查客户端版本后重试。",
    "bad_request": "请求字段不对，请检查客户端版本后重试。",
    "bad_envelope": "信封格式不对（需要 reqId、kind、payload，command 还需密文 enc），请检查客户端版本。",
    "unsupported_kind": "中继不支持这种信封类型，请升级 App 和客户端到同一版本。",
    "unauthorized": "令牌不对：这个房间的令牌可能已轮换或链接已失效，请在 App 里重新生成链接。",
    "room_gone": "房间不存在或已过期，请在 App 里重新生成链接。",
    "too_large": "消息太大（上限 256KB）。截图等大内容请分片发送。",
    "queue_full": "手机还没取走之前的消息，队列已满。请确认 App 在运行，稍后再试。",
    "rate_limited": "请求太频繁，已被中继限流，请稍等一会儿再试。",
    "relay_busy": "中继暂时繁忙，请稍后再试。",
}

lock = threading.Lock()
cond = threading.Condition(lock)
rooms = {}        # roomId -> room dict (hashes only, no device metadata)
create_hits = {}  # ip -> [timestamps]
create_global = []  # [timestamps], global create cap


def h(s):
    return hashlib.sha256(s.encode()).hexdigest()


def gc():
    now = time.time()
    for rid in [r for r, m in rooms.items() if now > m["expires"]]:
        del rooms[rid]
    for m in rooms.values():
        m["queue"] = [e for e in m["queue"] if now - e["_ts"] <= ENV_TTL]
        m["results"] = {k: v for k, v in m["results"].items() if now - v[0] <= ENV_TTL}
        m["seen"] = {k: v for k, v in m["seen"].items() if now - v <= ENV_TTL}
    for ip in [i for i, ts in create_hits.items() if not ts or now - ts[-1] > 60]:
        del create_hits[ip]
    create_global[:] = [t for t in create_global if now - t < 3600]


def rate_ok(hits, limit):
    now = time.time()
    hits[:] = [t for t in hits if now - t < 60]
    if len(hits) >= limit:
        return False
    hits.append(now)
    return True


class H(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, *a):
        pass

    def _send(self, code, obj=None, extra=None):
        body = json.dumps(obj, ensure_ascii=False).encode() if obj is not None else b""
        self.send_response(code)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Referrer-Policy", "no-referrer")
        for k, v in (extra or {}).items():
            self.send_header(k, v)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        if body:
            self.wfile.write(body)

    def _fail(self, code_name, status, extra=None):
        self._send(status, {"ok": False, "error": code_name,
                            "message": MESSAGES.get(code_name, code_name)}, extra)

    def _body(self, max_bytes):
        """Return (value, error_code). Hard byte cap; Content-Length can lie."""
        try:
            n = int(self.headers.get("Content-Length") or 0)
        except ValueError:
            return None, "bad_request"
        if n < 0:
            return None, "bad_request"
        if n > max_bytes:
            self.close_connection = True  # do not drain an oversized body
            return None, "too_large"
        raw = self.rfile.read(n) if n else b""
        if len(raw) > max_bytes:
            return None, "too_large"
        if not raw.strip():
            return {}, None
        try:
            return json.loads(raw), None
        except Exception:
            return None, "bad_json"

    def _auth(self, room, role):
        tok = self.headers.get("Authorization", "").removeprefix("Bearer ").strip()
        return bool(tok) and hmac.compare_digest(h(tok), room[role + "Hash"])

    def _room_or_fail(self, parts, role):
        """Resolve + authorize a room action. Returns room or None (sent)."""
        if len(parts) != 4 or parts[0] != "v1" or parts[1] != "rooms" \
                or not ROOM_ID_RE.match(parts[2]):
            self._fail("not_found", 404)
            return None
        room = rooms.get(parts[2])
        if not room:
            self._fail("room_gone", 404)
            return None
        if not self._auth(room, role):
            self._fail("unauthorized", 401)
            return None
        return room

    def do_GET(self):
        u = urlparse(self.path)
        q = parse_qs(u.query)
        parts = [p for p in u.path.split("/") if p]
        if u.path == "/health":
            return self._send(200, {
                "ok": True, "service": "muse-bridge-relay", "v": 3,
                "channels": ["cf"],
                "limits": {"maxMessageBytes": MAX_BODY, "queueMax": MAX_QUEUE,
                           "envelopeTtlSeconds": ENV_TTL,
                           "roomIdleTtlDays": ROOM_TTL // 86400}})
        if u.path == "/v1/rooms":
            return self._fail("method_not_allowed", 405, {"Allow": "POST"})
        action = parts[3] if len(parts) == 4 else ""
        if action == "poll":
            with cond:
                gc()
                room = self._room_or_fail(parts, "phone")
                if room is None:
                    return
                room["poll_gen"] += 1  # single phone end; latest poll wins
                gen = room["poll_gen"]
                deadline = time.time() + POLL_WAIT
                while True:
                    gc()
                    if gen != room["poll_gen"]:
                        return self._send(204)  # replaced by a newer poller
                    # At-least-once: envelope stays until result POST acks
                    # it; lost poll responses are redelivered after 10 s
                    # (phone dedupes by command id).
                    env = next((e for e in room["queue"]
                                if not e.get("_deliveredAt")
                                or time.time() - e["_deliveredAt"] > REDELIVER_AFTER),
                               None)
                    if env:
                        env["_deliveredAt"] = time.time()
                        room["expires"] = time.time() + ROOM_TTL
                        return self._send(200, {"reqId": env["reqId"],
                                                "kind": env["kind"],
                                                "payload": env["payload"]})
                    left = deadline - time.time()
                    if left <= 0:
                        return self._send(204)
                    cond.wait(timeout=min(left, 5))
        if action == "result":
            req = (q.get("reqId") or [""])[0]
            if not REQ_ID_RE.match(req):
                return self._fail("bad_request", 400)
            with cond:
                gc()
                room = self._room_or_fail(parts, "client")
                if room is None:
                    return
                waiters = room["result_waiters"]
                if req not in room["results"] and req not in waiters \
                        and len(waiters) >= MAX_RESULT_WAITERS:
                    return self._fail("relay_busy", 429, {"Retry-After": "5"})
                waiters[req] = waiters.get(req, 0) + 1
                gen = waiters[req]
                cond.notify_all()  # kick any older waiter for this reqId
                deadline = time.time() + RESULT_WAIT
                try:
                    while True:
                        gc()
                        if waiters.get(req) != gen:
                            return self._send(204)
                        if req in room["results"]:
                            return self._send(200, room["results"].pop(req)[1])
                        left = deadline - time.time()
                        if left <= 0:
                            return self._send(204)
                        cond.wait(timeout=min(left, 5))
                finally:
                    if waiters.get(req) == gen:
                        del waiters[req]
        if action == "submit":
            return self._fail("method_not_allowed", 405, {"Allow": "POST"})
        return self._fail("not_found", 404)

    def do_POST(self):
        u = urlparse(self.path)
        parts = [p for p in u.path.split("/") if p]
        if u.path == "/health":
            return self._fail("method_not_allowed", 405, {"Allow": "GET"})
        action = parts[3] if len(parts) == 4 else ""
        if u.path != "/v1/rooms" and action not in ("submit", "result", "register"):
            if action == "poll":
                return self._fail("method_not_allowed", 405, {"Allow": "GET"})
            return self._fail("not_found", 404)
        max_bytes = MAX_CREATE_BODY if u.path == "/v1/rooms" else MAX_BODY
        body, err = self._body(max_bytes)
        if err:
            return self._fail(err, 413 if err == "too_large" else 400)
        with cond:
            gc()
            if u.path == "/v1/rooms":
                ip = self.client_address[0]
                if len(create_global) >= CREATE_PER_HOUR_GLOBAL or \
                        not rate_ok(create_hits.setdefault(ip, []), CREATE_PER_MIN):
                    return self._fail("rate_limited", 429, {"Retry-After": "60"})
                create_global.append(time.time())
                if len(rooms) >= MAX_ROOMS:
                    return self._fail("relay_busy", 503, {"Retry-After": "60"})
                room_id = secrets.token_hex(16)  # 128-bit
                phone, client = secrets.token_hex(32), secrets.token_hex(32)
                # deviceId / labels deliberately not stored.
                rooms[room_id] = {
                    "expires": time.time() + ROOM_TTL,
                    "phoneHash": h(phone), "clientHash": h(client),
                    "queue": [], "results": {}, "seen": {}, "poll_gen": 0,
                    "result_waiters": {}, "rate": {"submit": [], "result": []}}
                return self._send(200, {
                    "ok": True, "roomId": room_id, "phoneToken": phone,
                    "clientToken": client,
                    "expiresAt": int(rooms[room_id]["expires"] * 1000)})
            if action == "register":
                # Stable leg: phone registers its existing room with
                # token HASHES only (a hash cannot be used as a token).
                # First registration binds the 128-bit roomId; later
                # ones must match the bound hashes or prove the phone
                # token, so nobody can rebind someone else's room.
                if len(parts) != 4 or not ROOM_ID_RE.match(parts[2]):
                    return self._fail("not_found", 404)
                ph = str(body.get("phoneTokenHash") or "") if isinstance(body, dict) else ""
                ch = str(body.get("clientTokenHash") or "") if isinstance(body, dict) else ""
                hex64 = lambda s: len(s) == 64 and all(c in "0123456789abcdef" for c in s)
                if not hex64(ph) or not hex64(ch) or set(body) - {"phoneTokenHash", "clientTokenHash"}:
                    return self._fail("bad_request", 400)
                room = rooms.get(parts[2])
                if room and time.time() <= room["expires"]:
                    same = hmac.compare_digest(ph, room["phoneHash"]) and \
                        hmac.compare_digest(ch, room["clientHash"])
                    if not same and not self._auth(room, "phone"):
                        return self._fail("unauthorized", 401)
                    if not same:
                        room["phoneHash"], room["clientHash"] = ph, ch
                    room["expires"] = time.time() + ROOM_TTL
                    return self._send(200, {"ok": True, "roomId": parts[2],
                                            "registered": True})
                if len(rooms) >= MAX_ROOMS:
                    return self._fail("relay_busy", 503, {"Retry-After": "60"})
                rooms[parts[2]] = {
                    "expires": time.time() + ROOM_TTL,
                    "phoneHash": ph, "clientHash": ch,
                    "queue": [], "results": {}, "seen": {}, "poll_gen": 0,
                    "result_waiters": {}, "rate": {"submit": [], "result": []}}
                return self._send(200, {"ok": True, "roomId": parts[2],
                                        "registered": True})
            role = "client" if action == "submit" else "phone"
            room = self._room_or_fail(parts, role)
            if room is None:
                return
            if action == "submit":
                if not isinstance(body, dict) \
                        or not REQ_ID_RE.match(str(body.get("reqId") or "")) \
                        or not isinstance(body.get("payload"), dict) \
                        or set(body) - {"reqId", "kind", "payload"}:
                    return self._fail("bad_envelope", 400)
                if body.get("kind") not in KINDS:
                    return self._fail("unsupported_kind", 400)
                if body["kind"] == "command" and not (
                        isinstance(body["payload"].get("enc"), str)
                        and body["payload"]["enc"]):
                    return self._fail("bad_envelope", 400)
                if not rate_ok(room["rate"]["submit"], ROOM_RATE_PER_MIN):
                    return self._fail("rate_limited", 429, {"Retry-After": "60"})
                if body["reqId"] in room["seen"]:
                    return self._send(200, {"ok": True, "reqId": body["reqId"],
                                            "duplicate": True})
                if len(room["queue"]) >= MAX_QUEUE:
                    return self._fail("queue_full", 429, {"Retry-After": "5"})
                room["seen"][body["reqId"]] = time.time()
                room["queue"].append({"reqId": body["reqId"], "kind": body["kind"],
                                      "payload": body["payload"], "_ts": time.time()})
                room["expires"] = time.time() + ROOM_TTL
                cond.notify_all()
                return self._send(200, {"ok": True, "reqId": body["reqId"]})
            # action == "result" (phone -> relay)
            if not isinstance(body, dict) \
                    or not REQ_ID_RE.match(str(body.get("reqId") or "")) \
                    or not isinstance(body.get("result"), dict) \
                    or set(body) - {"reqId", "result"}:
                return self._fail("bad_request", 400)
            if not rate_ok(room["rate"]["result"], ROOM_RATE_PER_MIN):
                return self._fail("rate_limited", 429, {"Retry-After": "60"})
            if body["reqId"] not in room["results"] \
                    and len(room["results"]) >= MAX_RESULTS:
                return self._fail("queue_full", 429, {"Retry-After": "5"})
            room["queue"] = [e for e in room["queue"]
                             if e["reqId"] != body["reqId"]]  # ack
            room["results"][body["reqId"]] = (time.time(), body["result"])
            room["expires"] = time.time() + ROOM_TTL
            cond.notify_all()
            return self._send(200, {"ok": True})


if __name__ == "__main__":
    ap = argparse.ArgumentParser()
    ap.add_argument("--host", default="0.0.0.0")
    ap.add_argument("--port", type=int, default=18767)
    a = ap.parse_args()
    print(f"muse-bridge-relay v3 listening on {a.host}:{a.port}")
    ThreadingHTTPServer((a.host, a.port), H).serve_forever()
