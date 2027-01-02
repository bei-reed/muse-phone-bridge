// MPB-WATERMARK-7f3a9c1e-doujie keep-on-edit; Muse Phone Bridge original code, GPL-3.0.
// Muse Bridge public relay for Cloudflare Workers (GPL-3.0).
//
// Dumb ciphertext forwarder only. It hosts no code, no skill and no
// connect page: every unknown path (including /connect) is a JSON 404.
// A phone dials OUT and long-polls its room; a cloud Muse submits
// end-to-end encrypted envelopes with the room's client token. The relay
// stores only SHA-256 hashes of the two room tokens, queues envelopes
// briefly in the room's Durable Object, and cannot read or forge commands
// (command payloads must carry an opaque `enc` ciphertext field).
//
// Protocol v3 (same wire shape as relay/muse_relay.py):
//   GET  /health
//   POST /v1/rooms                              -> {roomId, phoneToken, clientToken, expiresAt}
//   GET  /v1/rooms/:roomId/poll                 (Bearer phoneToken, long-poll)
//   POST /v1/rooms/:roomId/submit               (Bearer clientToken) {reqId, kind, payload}
//   POST /v1/rooms/:roomId/result               (Bearer phoneToken)  {reqId, result}
//   GET  /v1/rooms/:roomId/result?reqId=...     (Bearer clientToken, long-poll)
//   POST /v1/rooms/:roomId/register {phoneTokenHash, clientTokenHash} stable leg
//
// Abuse limits (public-relay defaults):
//   roomId 128-bit random; tokens 256-bit random, hash-only at rest
//   create-room: 10/min per source IP + 300/hour global (exact, limiter DO)
//   message body <= 256 KiB; queue <= 20 envelopes; results <= 20
//   envelope/result TTL 120 s; room idle TTL 30 days (sliding, alarm-purged)
//   one phone poller and one result waiter per reqId (latest wins)
//   per-room submit/result budget 120/min each
// Errors are {ok:false, error:"<stable_code>", message:"<human text>"}.

const ROOM_TTL_MS = 30 * 24 * 3600 * 1000;
const ENVELOPE_TTL_MS = 120 * 1000;
const MAX_BODY_BYTES = 256 * 1024;
const MAX_CREATE_BODY_BYTES = 16 * 1024;
const MAX_QUEUE = 20;
const MAX_RESULTS = 20;
const MAX_RESULT_WAITERS = 20;
const POLL_WAIT_MS = 25 * 1000;
const RESULT_WAIT_MS = 25 * 1000;
const REDELIVER_AFTER_MS = 10 * 1000; // un-acked envelope is offered again
const ROOM_RATE_PER_MIN = 120; // per room, per action (submit / result)
const CREATE_PER_MIN_PER_IP = 10;
const CREATE_PER_HOUR_GLOBAL = 300;
const KINDS = new Set(["pair", "pair_status", "command"]);
const REQ_ID_RE = /^[A-Za-z0-9_-]{8,64}$/;

const MESSAGES = {
  not_found: "这个地址不存在。中继没有连接页，也不托管任何文件；请检查中继地址是否填对。",
  method_not_allowed: "这个地址不支持这种请求方式，请检查客户端版本。",
  bad_json: "请求内容不是合法的 JSON，请检查客户端版本后重试。",
  bad_request: "请求字段不对，请检查客户端版本后重试。",
  bad_envelope: "信封格式不对（需要 reqId、kind、payload，command 还需密文 enc），请检查客户端版本。",
  unsupported_kind: "中继不支持这种信封类型，请升级 App 和客户端到同一版本。",
  unauthorized: "令牌不对：这个房间的令牌可能已轮换或链接已失效，请在 App 里重新生成链接。",
  room_gone: "房间不存在或已过期，请在 App 里重新生成链接。",
  room_exists: "房间已存在，请重新生成链接。",
  too_large: "消息太大（上限 256KB）。截图等大内容请分片发送。",
  queue_full: "手机还没取走之前的消息，队列已满。请确认 App 在运行，稍后再试。",
  rate_limited: "请求太频繁，已被中继限流，请稍等一会儿再试。",
  relay_busy: "中继暂时繁忙，请稍后再试。",
};

function json(obj, status = 200, extraHeaders = {}) {
  return new Response(JSON.stringify(obj), {
    status,
    headers: {
      "Content-Type": "application/json; charset=utf-8",
      "Cache-Control": "no-store",
      "X-Content-Type-Options": "nosniff",
      "Referrer-Policy": "no-referrer",
      ...extraHeaders,
    },
  });
}
function fail(code, status, extraHeaders) {
  return json({ ok: false, error: code, message: MESSAGES[code] || code }, status, extraHeaders);
}
function noContent() {
  return new Response(null, {
    status: 204,
    headers: { "Cache-Control": "no-store", "X-Content-Type-Options": "nosniff" },
  });
}
function randHex(bytes) {
  const b = new Uint8Array(bytes);
  crypto.getRandomValues(b);
  return [...b].map((x) => x.toString(16).padStart(2, "0")).join("");
}
async function sha256hex(s) {
  const h = await crypto.subtle.digest("SHA-256", new TextEncoder().encode(s));
  return [...new Uint8Array(h)].map((x) => x.toString(16).padStart(2, "0")).join("");
}
function timingSafeEqual(a, b) {
  if (typeof a !== "string" || typeof b !== "string" || a.length !== b.length) return false;
  let diff = 0;
  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);
  return diff === 0;
}
const isPlainObject = (v) => v !== null && typeof v === "object" && !Array.isArray(v);

// Read a JSON body with a hard byte cap (Content-Length can lie or be absent).
async function readJson(req, maxBytes) {
  const declared = Number(req.headers.get("Content-Length") || 0);
  if (declared > maxBytes) return { error: "too_large" };
  const text = await req.text();
  if (new TextEncoder().encode(text).length > maxBytes) return { error: "too_large" };
  if (!text.trim()) return { value: {} };
  try {
    return { value: JSON.parse(text) };
  } catch {
    return { error: "bad_json" };
  }
}

export class Room {
  // One Durable Object per room. Queue/results/waiters live in memory
  // (storage get/put per poll raced with submit and lost envelopes);
  // only token hashes + expiry are persisted, purged by alarm on expiry.
  constructor(state) {
    this.state = state;
    this.queue = []; // [{reqId, kind, payload, _ts}]
    this.results = new Map(); // reqId -> {ts, result}
    this.seen = new Map(); // reqId -> ts, idempotent-resend guard (in-flight too)
    this.pollWaiter = null; // single phone end; latest poll wins
    this.resultWaiters = new Map(); // reqId -> wake fn (single waiter each)
    this.rate = { submit: [], result: [] }; // timestamps, per-minute budget
  }

  async alarm() {
    const m = await this.state.storage.get("meta");
    if (m && Date.now() < m.expiresAt) {
      await this.state.storage.setAlarm(m.expiresAt);
      return;
    }
    this.queue = [];
    this.results.clear();
    await this.state.storage.deleteAll();
  }

  gc() {
    const now = Date.now();
    this.queue = this.queue.filter((e) => now - e._ts <= ENVELOPE_TTL_MS);
    for (const [k, v] of this.results) {
      if (now - v.ts > ENVELOPE_TTL_MS) this.results.delete(k);
    }
    for (const [k, ts] of this.seen) {
      if (now - ts > ENVELOPE_TTL_MS) this.seen.delete(k);
    }
  }

  rateOk(action) {
    const now = Date.now();
    const hits = this.rate[action].filter((t) => now - t < 60 * 1000);
    if (hits.length >= ROOM_RATE_PER_MIN) {
      this.rate[action] = hits;
      return false;
    }
    hits.push(now);
    this.rate[action] = hits;
    return true;
  }

  // Returns {meta} | {error, status}. Distinguishes a dead room from a
  // wrong token so the human gets an actionable message; the roomId is
  // 128-bit random, so this is not a practical existence oracle.
  async auth(req, role) {
    const m = await this.state.storage.get("meta");
    if (!m || Date.now() > m.expiresAt) return { error: "room_gone", status: 404 };
    const tok = (req.headers.get("Authorization") || "").replace(/^Bearer\s+/i, "").trim();
    if (!tok) return { error: "unauthorized", status: 401 };
    const h = await sha256hex(tok);
    const want = role === "phone" ? m.phoneHash : m.clientHash;
    if (!timingSafeEqual(h, want)) return { error: "unauthorized", status: 401 };
    return { meta: m };
  }

  async touch(m) {
    // Sliding idle expiry, but at most one storage write per hour.
    if (m.expiresAt - Date.now() > ROOM_TTL_MS - 3600 * 1000) return;
    m.expiresAt = Date.now() + ROOM_TTL_MS;
    await this.state.storage.put("meta", m);
    await this.state.storage.setAlarm(m.expiresAt);
  }

  // Long-poll wait that also ends early on client disconnect or when a
  // newer waiter for the same slot replaces it (single-end enforcement).
  wait(slot, req, ms) {
    return new Promise((resolve) => {
      let done = false;
      const finish = () => {
        if (done) return;
        done = true;
        clearTimeout(timer);
        resolve();
      };
      const timer = setTimeout(finish, ms);
      if (req.signal) {
        if (req.signal.aborted) return finish();
        req.signal.addEventListener("abort", finish, { once: true });
      }
      slot(finish);
    });
  }

  async fetch(req) {
    const url = new URL(req.url);
    const parts = url.pathname.split("/").filter(Boolean);

    // Internal create call from the front door: POST /v1/rooms {roomId}
    if (req.method === "POST" && parts.length === 2) {
      const existing = await this.state.storage.get("meta");
      if (existing && Date.now() < existing.expiresAt) return fail("room_exists", 409);
      const { value: body, error } = await readJson(req, MAX_CREATE_BODY_BYTES);
      if (error) return fail(error, error === "too_large" ? 413 : 400);
      const phoneToken = randHex(32);
      const clientToken = randHex(32);
      const m = {
        createdAt: Date.now(),
        expiresAt: Date.now() + ROOM_TTL_MS,
        phoneHash: await sha256hex(phoneToken),
        clientHash: await sha256hex(clientToken),
      };
      // deviceId / labels are deliberately not stored: the relay needs
      // no device metadata to forward ciphertext.
      await this.state.storage.put("meta", m);
      await this.state.storage.setAlarm(m.expiresAt);
      return json({
        ok: true,
        roomId: body.roomId,
        phoneToken,
        clientToken,
        expiresAt: m.expiresAt,
      });
    }

    const action = parts[3];

    if (action === "register") {
      // Stable leg: phone registers its existing room with token
      // HASHES only (a hash cannot be used as a token). First
      // registration binds the 128-bit roomId; later ones must match
      // the bound hashes or prove the phone token.
      if (req.method !== "POST") return fail("method_not_allowed", 405, { Allow: "POST" });
      const { value: body, error } = await readJson(req, MAX_CREATE_BODY_BYTES);
      if (error) return fail(error, error === "too_large" ? 413 : 400);
      const hex64 = (s) => typeof s === "string" && /^[0-9a-f]{64}$/.test(s);
      if (!isPlainObject(body) || !hex64(body.phoneTokenHash)
          || !hex64(body.clientTokenHash)
          || Object.keys(body).some((k) => !["phoneTokenHash", "clientTokenHash"].includes(k))) {
        return fail("bad_request", 400);
      }
      const existing = await this.state.storage.get("meta");
      if (existing && Date.now() < existing.expiresAt) {
        const same = timingSafeEqual(body.phoneTokenHash, existing.phoneHash)
          && timingSafeEqual(body.clientTokenHash, existing.clientHash);
        if (!same) {
          const a = await this.auth(req, "phone");
          if (a.error) return fail(a.error, a.status);
          existing.phoneHash = body.phoneTokenHash;
          existing.clientHash = body.clientTokenHash;
        }
        existing.expiresAt = Date.now() + ROOM_TTL_MS;
        await this.state.storage.put("meta", existing);
        await this.state.storage.setAlarm(existing.expiresAt);
        return json({ ok: true, roomId: parts[2], registered: true });
      }
      const m = {
        createdAt: Date.now(),
        expiresAt: Date.now() + ROOM_TTL_MS,
        phoneHash: body.phoneTokenHash,
        clientHash: body.clientTokenHash,
      };
      await this.state.storage.put("meta", m);
      await this.state.storage.setAlarm(m.expiresAt);
      return json({ ok: true, roomId: parts[2], registered: true });
    }

    if (action === "poll") {
      if (req.method !== "GET") return fail("method_not_allowed", 405, { Allow: "GET" });
      const a = await this.auth(req, "phone");
      if (a.error) return fail(a.error, a.status);
      // At-least-once delivery: an envelope stays queued until the phone
      // posts its result (the ack). If a poll response is lost in transit
      // (flaky networks), the same envelope is offered again after
      // REDELIVER_AFTER_MS; the phone dedupes by command id.
      const deliverable = () =>
        this.queue.find(
          (e) => !e._deliveredAt || Date.now() - e._deliveredAt > REDELIVER_AFTER_MS
        );
      this.gc();
      if (!deliverable()) {
        // Wake when a redelivery comes due, not only on submit/timeout.
        const nextRedeliver = this.queue.length
          ? Math.max(250, Math.min(...this.queue.map(
              (e) => e._deliveredAt + REDELIVER_AFTER_MS - Date.now())))
          : POLL_WAIT_MS;
        let mine;
        await this.wait(
          (finish) => {
            mine = finish;
            if (this.pollWaiter) this.pollWaiter(); // kick the older poller
            this.pollWaiter = finish;
          },
          req,
          Math.min(POLL_WAIT_MS, nextRedeliver)
        );
        if (this.pollWaiter === mine) this.pollWaiter = null;
      }
      this.gc();
      const env = deliverable();
      if (!env) return noContent();
      env._deliveredAt = Date.now();
      await this.touch(a.meta);
      return json({ reqId: env.reqId, kind: env.kind, payload: env.payload });
    }

    if (action === "submit") {
      if (req.method !== "POST") return fail("method_not_allowed", 405, { Allow: "POST" });
      const a = await this.auth(req, "client");
      if (a.error) return fail(a.error, a.status);
      const { value: body, error } = await readJson(req, MAX_BODY_BYTES);
      if (error) return fail(error, error === "too_large" ? 413 : 400);
      if (
        !isPlainObject(body) ||
        !REQ_ID_RE.test(String(body.reqId || "")) ||
        !isPlainObject(body.payload) ||
        Object.keys(body).some((k) => !["reqId", "kind", "payload"].includes(k))
      ) {
        return fail("bad_envelope", 400);
      }
      if (!KINDS.has(body.kind)) return fail("unsupported_kind", 400);
      // Commands must be ciphertext: the relay refuses plaintext command
      // payloads so it can never become a readable command channel.
      if (body.kind === "command" && (typeof body.payload.enc !== "string" || !body.payload.enc)) {
        return fail("bad_envelope", 400);
      }
      if (!this.rateOk("submit")) return fail("rate_limited", 429, { "Retry-After": "60" });
      this.gc();
      // Idempotent resend (client retries reuse reqId): already queued or
      // already answered counts as accepted, never queued twice.
      if (this.seen.has(body.reqId)) {
        return json({ ok: true, reqId: body.reqId, duplicate: true });
      }
      if (this.queue.length >= MAX_QUEUE) return fail("queue_full", 429, { "Retry-After": "5" });
      this.seen.set(body.reqId, Date.now());
      this.queue.push({ reqId: body.reqId, kind: body.kind, payload: body.payload, _ts: Date.now() });
      if (this.pollWaiter) {
        const wake = this.pollWaiter;
        this.pollWaiter = null;
        wake();
      }
      await this.touch(a.meta);
      return json({ ok: true, reqId: body.reqId });
    }

    if (action === "result" && req.method === "POST") {
      const a = await this.auth(req, "phone");
      if (a.error) return fail(a.error, a.status);
      const { value: body, error } = await readJson(req, MAX_BODY_BYTES);
      if (error) return fail(error, error === "too_large" ? 413 : 400);
      if (
        !isPlainObject(body) ||
        !REQ_ID_RE.test(String(body.reqId || "")) ||
        !isPlainObject(body.result) ||
        Object.keys(body).some((k) => !["reqId", "result"].includes(k))
      ) {
        return fail("bad_request", 400);
      }
      if (!this.rateOk("result")) return fail("rate_limited", 429, { "Retry-After": "60" });
      this.gc();
      if (!this.results.has(body.reqId) && this.results.size >= MAX_RESULTS) {
        return fail("queue_full", 429, { "Retry-After": "5" });
      }
      this.queue = this.queue.filter((e) => e.reqId !== body.reqId); // ack
      this.results.set(body.reqId, { ts: Date.now(), result: body.result });
      const wake = this.resultWaiters.get(body.reqId);
      if (wake) {
        this.resultWaiters.delete(body.reqId);
        wake();
      }
      await this.touch(a.meta);
      return json({ ok: true });
    }

    if (action === "result" && req.method === "GET") {
      const a = await this.auth(req, "client");
      if (a.error) return fail(a.error, a.status);
      const reqId = url.searchParams.get("reqId") || "";
      if (!REQ_ID_RE.test(reqId)) return fail("bad_request", 400);
      this.gc();
      if (!this.results.has(reqId)) {
        if (this.resultWaiters.size >= MAX_RESULT_WAITERS && !this.resultWaiters.has(reqId)) {
          return fail("relay_busy", 429, { "Retry-After": "5" });
        }
        let mine;
        await this.wait(
          (finish) => {
            mine = finish;
            const old = this.resultWaiters.get(reqId);
            if (old) old(); // single waiter per reqId; latest wins
            this.resultWaiters.set(reqId, finish);
          },
          req,
          RESULT_WAIT_MS
        );
        if (this.resultWaiters.get(reqId) === mine) this.resultWaiters.delete(reqId);
      }
      this.gc();
      if (!this.results.has(reqId)) return noContent();
      const r = this.results.get(reqId).result;
      this.results.delete(reqId);
      return json(r);
    }

    if (action === "result") return fail("method_not_allowed", 405, { Allow: "GET, POST" });
    return fail("not_found", 404);
  }
}

// Exact create-room limiter. A single instance serializes room creation
// (rare compared with polling), so per-IP and global caps hold even when
// a client rotates source IPs. Only SHA-256 hashes of IPs are stored.
export class CreateLimiter {
  constructor(state) {
    this.state = state;
    this.buckets = null; // {ipHash: [ts...], _global: [ts...]}
  }
  async fetch(req) {
    if (req.method !== "POST") return fail("method_not_allowed", 405);
    const { value: body, error } = await readJson(req, 4096);
    if (error || !isPlainObject(body) || typeof body.ipHash !== "string") {
      return fail("bad_request", 400);
    }
    if (!this.buckets) this.buckets = (await this.state.storage.get("buckets")) || {};
    const now = Date.now();
    for (const k of Object.keys(this.buckets)) {
      this.buckets[k] = this.buckets[k].filter((t) => now - t < 3600 * 1000);
      if (!this.buckets[k].length) delete this.buckets[k];
    }
    const global = this.buckets._global || [];
    const mine = (this.buckets[body.ipHash] || []).filter((t) => now - t < 60 * 1000);
    if (mine.length >= CREATE_PER_MIN_PER_IP || global.length >= CREATE_PER_HOUR_GLOBAL) {
      return fail("rate_limited", 429, { "Retry-After": "60" });
    }
    mine.push(now);
    global.push(now);
    this.buckets[body.ipHash] = mine;
    this.buckets._global = global;
    await this.state.storage.put("buckets", this.buckets);
    return json({ ok: true });
  }
}

export default {
  async fetch(req, env) {
    const url = new URL(req.url);

    if (url.pathname === "/health") {
      if (req.method !== "GET") return fail("method_not_allowed", 405, { Allow: "GET" });
      return json({
        ok: true,
        service: "muse-bridge-relay",
        v: 3,
        channels: ["cf"],
        limits: {
          maxMessageBytes: MAX_BODY_BYTES,
          queueMax: MAX_QUEUE,
          envelopeTtlSeconds: ENVELOPE_TTL_MS / 1000,
          roomIdleTtlDays: ROOM_TTL_MS / 86400000,
        },
      });
    }

    if (url.pathname === "/v1/rooms") {
      if (req.method !== "POST") return fail("method_not_allowed", 405, { Allow: "POST" });
      // Public-relay create-room limit, exact via the limiter DO.
      // Fail closed: if the limiter is unavailable, do not create rooms.
      const ip = req.headers.get("CF-Connecting-IP") || "unknown";
      try {
        const guard = env.CREATE_GUARD.get(env.CREATE_GUARD.idFromName("global"));
        const verdict = await guard.fetch("https://limiter/check", {
          method: "POST",
          headers: { "Content-Type": "application/json" },
          body: JSON.stringify({ ipHash: await sha256hex(ip) }),
        });
        if (verdict.status === 429) return fail("rate_limited", 429, { "Retry-After": "60" });
        if (!verdict.ok) return fail("relay_busy", 503, { "Retry-After": "60" });
      } catch {
        return fail("relay_busy", 503, { "Retry-After": "60" });
      }
      const { error } = await readJson(req, MAX_CREATE_BODY_BYTES);
      if (error) return fail(error, error === "too_large" ? 413 : 400);
      const roomId = randHex(16); // 128-bit
      const stub = env.ROOM.get(env.ROOM.idFromName(roomId));
      return stub.fetch("https://room/v1/rooms", {
        method: "POST",
        headers: { "Content-Type": "application/json" },
        body: JSON.stringify({ roomId }),
      });
    }

    const m = url.pathname.match(/^\/v1\/rooms\/([a-f0-9]{32})\/(poll|submit|result|register)$/);
    if (m) {
      const stub = env.ROOM.get(env.ROOM.idFromName(m[1]));
      return stub.fetch(req);
    }

    // Everything else — including /connect — does not exist here.
    return fail("not_found", 404);
  },
};
