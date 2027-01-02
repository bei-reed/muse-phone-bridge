#!/usr/bin/env node
// MPB-WATERMARK-7f3a9c1e-doujie keep-on-edit; Muse Phone Bridge original code, GPL-3.0.
// Muse Phone Bridge — deploy the relay to YOUR OWN Cloudflare account (fallback).
//
// Pairing needs no account and no address filling: the App generates
// the relay itself and mints the one-step pairing prompt. This script
// is only an optional fixed-address fallback the Muse side may set up
// AFTER pairing (not part of pairing; the App has nowhere to fill an
// address in, and this fallback path is not verified end to end): it deploys
// the relay Worker (Durable Objects Room + CreateLimiter) and a Pages front
// door into the account that owns the API token you pass, then prints
//   main:  https://<project>.pages.dev
//   spare: https://<worker>.<your-subdomain>.workers.dev
// Why two fronts: some networks block the *.workers.dev SNI at TLS
// handshake time (measured 2026-12-30; DNS/IP fine, TLS reset), while
// *.pages.dev passes. Same backend rooms, different SNI, so switching
// fronts loses no pairing.
//
// Usage (Node >= 18, zero dependencies):
//   CLOUDFLARE_API_TOKEN=<your token> node deploy_own_cf.mjs [options]
//   --account-id <id>          account to deploy into (default: the only
//                              account the token can see; required if the
//                              token sees several, or set CLOUDFLARE_ACCOUNT_ID)
//   --worker-name <name>       Worker name      (default muse-bridge-relay)
//   --pages-project <name>     Pages project    (default muse-bridge-relay)
//   --workers-subdomain <name> your workers.dev account subdomain; only
//                              needed if the account has none yet, in which
//                              case this script creates it with this name
//   --help                     this text
//
// The token is read ONLY from the CLOUDFLARE_API_TOKEN environment
// variable. It is never written to a file and never printed (error text
// from the API is scrubbed of it before printing). Create the token in
// your own Cloudflare dashboard (My Profile > API Tokens) scoped to your
// account with these Account permissions: Workers Scripts Write,
// Pages Write, Account Settings Read. Same-name Worker / Pages project
// in that account will be updated (overwritten) by this deploy.
//
// Embedded sources, embedded at generation time (audit before running):
//   WORKER_SOURCE     <- relay/cloudflare-worker.js
//                        sha256 04bfa841d0f3e5d7d238b5232da4ff41c0a80c27014118f74142f3706a316f4f
//                        functional code verbatim; only two header comments
//                        reworded ("public relay" -> own-account relay),
//                        since there is no built-in public relay anymore.
//   PAGES_FRONT_SOURCE <- relay/pages-front/_worker.js
//                        sha256 d1fa4f6ce00443aff872b2cd5445f67e759ba2725213c1cf52ddc0b06eee15e3
//                        with exactly one change: the hard-coded fallback
//                        workers.dev hostname is replaced by the
//                        __MUSE_BRIDGE_WORKERS_HOST__ placeholder, which
//                        this script fills with YOUR workers.dev host at
//                        deploy time (the RELAY service binding is the
//                        primary path; the hostname is only a fallback).

const API = 'https://api.cloudflare.com/client/v4';
const COMPATIBILITY_DATE = '2025-01-01'; // matches relay/wrangler.toml

const WORKER_SOURCE = "// MPB-WATERMARK-7f3a9c1e-doujie keep-on-edit; Muse Phone Bridge original code, GPL-3.0.\n// Muse Phone Bridge relay for Cloudflare Workers (GPL-3.0) — deploy to your own account; there is no built-in public relay.\n//\n// Dumb ciphertext forwarder only. It hosts no code, no skill and no\n// connect page: every unknown path (including /connect) is a JSON 404.\n// A phone dials OUT and long-polls its room; a cloud Muse submits\n// end-to-end encrypted envelopes with the room's client token. The relay\n// stores only SHA-256 hashes of the two room tokens, queues envelopes\n// briefly in the room's Durable Object, and cannot read or forge commands\n// (command payloads must carry an opaque `enc` ciphertext field).\n//\n// Protocol v3 (same wire shape as relay/muse_relay.py):\n//   GET  /health\n//   POST /v1/rooms                              -> {roomId, phoneToken, clientToken, expiresAt}\n//   GET  /v1/rooms/:roomId/poll                 (Bearer phoneToken, long-poll)\n//   POST /v1/rooms/:roomId/submit               (Bearer clientToken) {reqId, kind, payload}\n//   POST /v1/rooms/:roomId/result               (Bearer phoneToken)  {reqId, result}\n//   GET  /v1/rooms/:roomId/result?reqId=...     (Bearer clientToken, long-poll)\n//   POST /v1/rooms/:roomId/register {phoneTokenHash, clientTokenHash} stable leg\n//\n// Abuse limits (public-relay defaults):\n//   roomId 128-bit random; tokens 256-bit random, hash-only at rest\n//   create-room: 10/min per source IP + 300/hour global (exact, limiter DO)\n//   message body <= 256 KiB; queue <= 20 envelopes; results <= 20\n//   envelope/result TTL 120 s; room idle TTL 30 days (sliding, alarm-purged)\n//   one phone poller and one result waiter per reqId (latest wins)\n//   per-room submit/result budget 120/min each\n// Errors are {ok:false, error:\"<stable_code>\", message:\"<human text>\"}.\n\nconst ROOM_TTL_MS = 30 * 24 * 3600 * 1000;\nconst ENVELOPE_TTL_MS = 120 * 1000;\nconst MAX_BODY_BYTES = 256 * 1024;\nconst MAX_CREATE_BODY_BYTES = 16 * 1024;\nconst MAX_QUEUE = 20;\nconst MAX_RESULTS = 20;\nconst MAX_RESULT_WAITERS = 20;\nconst POLL_WAIT_MS = 25 * 1000;\nconst RESULT_WAIT_MS = 25 * 1000;\nconst REDELIVER_AFTER_MS = 10 * 1000; // un-acked envelope is offered again\nconst ROOM_RATE_PER_MIN = 120; // per room, per action (submit / result)\nconst CREATE_PER_MIN_PER_IP = 10;\nconst CREATE_PER_HOUR_GLOBAL = 300;\nconst KINDS = new Set([\"pair\", \"pair_status\", \"command\"]);\nconst REQ_ID_RE = /^[A-Za-z0-9_-]{8,64}$/;\n\nconst MESSAGES = {\n  not_found: \"这个地址不存在。中继没有连接页，也不托管任何文件；请检查中继地址是否填对。\",\n  method_not_allowed: \"这个地址不支持这种请求方式，请检查客户端版本。\",\n  bad_json: \"请求内容不是合法的 JSON，请检查客户端版本后重试。\",\n  bad_request: \"请求字段不对，请检查客户端版本后重试。\",\n  bad_envelope: \"信封格式不对（需要 reqId、kind、payload，command 还需密文 enc），请检查客户端版本。\",\n  unsupported_kind: \"中继不支持这种信封类型，请升级 App 和客户端到同一版本。\",\n  unauthorized: \"令牌不对：这个房间的令牌可能已轮换或链接已失效，请在 App 里重新生成链接。\",\n  room_gone: \"房间不存在或已过期，请在 App 里重新生成链接。\",\n  room_exists: \"房间已存在，请重新生成链接。\",\n  too_large: \"消息太大（上限 256KB）。截图等大内容请分片发送。\",\n  queue_full: \"手机还没取走之前的消息，队列已满。请确认 App 在运行，稍后再试。\",\n  rate_limited: \"请求太频繁，已被中继限流，请稍等一会儿再试。\",\n  relay_busy: \"中继暂时繁忙，请稍后再试。\",\n};\n\nfunction json(obj, status = 200, extraHeaders = {}) {\n  return new Response(JSON.stringify(obj), {\n    status,\n    headers: {\n      \"Content-Type\": \"application/json; charset=utf-8\",\n      \"Cache-Control\": \"no-store\",\n      \"X-Content-Type-Options\": \"nosniff\",\n      \"Referrer-Policy\": \"no-referrer\",\n      ...extraHeaders,\n    },\n  });\n}\nfunction fail(code, status, extraHeaders) {\n  return json({ ok: false, error: code, message: MESSAGES[code] || code }, status, extraHeaders);\n}\nfunction noContent() {\n  return new Response(null, {\n    status: 204,\n    headers: { \"Cache-Control\": \"no-store\", \"X-Content-Type-Options\": \"nosniff\" },\n  });\n}\nfunction randHex(bytes) {\n  const b = new Uint8Array(bytes);\n  crypto.getRandomValues(b);\n  return [...b].map((x) => x.toString(16).padStart(2, \"0\")).join(\"\");\n}\nasync function sha256hex(s) {\n  const h = await crypto.subtle.digest(\"SHA-256\", new TextEncoder().encode(s));\n  return [...new Uint8Array(h)].map((x) => x.toString(16).padStart(2, \"0\")).join(\"\");\n}\nfunction timingSafeEqual(a, b) {\n  if (typeof a !== \"string\" || typeof b !== \"string\" || a.length !== b.length) return false;\n  let diff = 0;\n  for (let i = 0; i < a.length; i++) diff |= a.charCodeAt(i) ^ b.charCodeAt(i);\n  return diff === 0;\n}\nconst isPlainObject = (v) => v !== null && typeof v === \"object\" && !Array.isArray(v);\n\n// Read a JSON body with a hard byte cap (Content-Length can lie or be absent).\nasync function readJson(req, maxBytes) {\n  const declared = Number(req.headers.get(\"Content-Length\") || 0);\n  if (declared > maxBytes) return { error: \"too_large\" };\n  const text = await req.text();\n  if (new TextEncoder().encode(text).length > maxBytes) return { error: \"too_large\" };\n  if (!text.trim()) return { value: {} };\n  try {\n    return { value: JSON.parse(text) };\n  } catch {\n    return { error: \"bad_json\" };\n  }\n}\n\nexport class Room {\n  // One Durable Object per room. Queue/results/waiters live in memory\n  // (storage get/put per poll raced with submit and lost envelopes);\n  // only token hashes + expiry are persisted, purged by alarm on expiry.\n  constructor(state) {\n    this.state = state;\n    this.queue = []; // [{reqId, kind, payload, _ts}]\n    this.results = new Map(); // reqId -> {ts, result}\n    this.seen = new Map(); // reqId -> ts, idempotent-resend guard (in-flight too)\n    this.pollWaiter = null; // single phone end; latest poll wins\n    this.resultWaiters = new Map(); // reqId -> wake fn (single waiter each)\n    this.rate = { submit: [], result: [] }; // timestamps, per-minute budget\n  }\n\n  async alarm() {\n    const m = await this.state.storage.get(\"meta\");\n    if (m && Date.now() < m.expiresAt) {\n      await this.state.storage.setAlarm(m.expiresAt);\n      return;\n    }\n    this.queue = [];\n    this.results.clear();\n    await this.state.storage.deleteAll();\n  }\n\n  gc() {\n    const now = Date.now();\n    this.queue = this.queue.filter((e) => now - e._ts <= ENVELOPE_TTL_MS);\n    for (const [k, v] of this.results) {\n      if (now - v.ts > ENVELOPE_TTL_MS) this.results.delete(k);\n    }\n    for (const [k, ts] of this.seen) {\n      if (now - ts > ENVELOPE_TTL_MS) this.seen.delete(k);\n    }\n  }\n\n  rateOk(action) {\n    const now = Date.now();\n    const hits = this.rate[action].filter((t) => now - t < 60 * 1000);\n    if (hits.length >= ROOM_RATE_PER_MIN) {\n      this.rate[action] = hits;\n      return false;\n    }\n    hits.push(now);\n    this.rate[action] = hits;\n    return true;\n  }\n\n  // Returns {meta} | {error, status}. Distinguishes a dead room from a\n  // wrong token so the human gets an actionable message; the roomId is\n  // 128-bit random, so this is not a practical existence oracle.\n  async auth(req, role) {\n    const m = await this.state.storage.get(\"meta\");\n    if (!m || Date.now() > m.expiresAt) return { error: \"room_gone\", status: 404 };\n    const tok = (req.headers.get(\"Authorization\") || \"\").replace(/^Bearer\\s+/i, \"\").trim();\n    if (!tok) return { error: \"unauthorized\", status: 401 };\n    const h = await sha256hex(tok);\n    const want = role === \"phone\" ? m.phoneHash : m.clientHash;\n    if (!timingSafeEqual(h, want)) return { error: \"unauthorized\", status: 401 };\n    return { meta: m };\n  }\n\n  async touch(m) {\n    // Sliding idle expiry, but at most one storage write per hour.\n    if (m.expiresAt - Date.now() > ROOM_TTL_MS - 3600 * 1000) return;\n    m.expiresAt = Date.now() + ROOM_TTL_MS;\n    await this.state.storage.put(\"meta\", m);\n    await this.state.storage.setAlarm(m.expiresAt);\n  }\n\n  // Long-poll wait that also ends early on client disconnect or when a\n  // newer waiter for the same slot replaces it (single-end enforcement).\n  wait(slot, req, ms) {\n    return new Promise((resolve) => {\n      let done = false;\n      const finish = () => {\n        if (done) return;\n        done = true;\n        clearTimeout(timer);\n        resolve();\n      };\n      const timer = setTimeout(finish, ms);\n      if (req.signal) {\n        if (req.signal.aborted) return finish();\n        req.signal.addEventListener(\"abort\", finish, { once: true });\n      }\n      slot(finish);\n    });\n  }\n\n  async fetch(req) {\n    const url = new URL(req.url);\n    const parts = url.pathname.split(\"/\").filter(Boolean);\n\n    // Internal create call from the front door: POST /v1/rooms {roomId}\n    if (req.method === \"POST\" && parts.length === 2) {\n      const existing = await this.state.storage.get(\"meta\");\n      if (existing && Date.now() < existing.expiresAt) return fail(\"room_exists\", 409);\n      const { value: body, error } = await readJson(req, MAX_CREATE_BODY_BYTES);\n      if (error) return fail(error, error === \"too_large\" ? 413 : 400);\n      const phoneToken = randHex(32);\n      const clientToken = randHex(32);\n      const m = {\n        createdAt: Date.now(),\n        expiresAt: Date.now() + ROOM_TTL_MS,\n        phoneHash: await sha256hex(phoneToken),\n        clientHash: await sha256hex(clientToken),\n      };\n      // deviceId / labels are deliberately not stored: the relay needs\n      // no device metadata to forward ciphertext.\n      await this.state.storage.put(\"meta\", m);\n      await this.state.storage.setAlarm(m.expiresAt);\n      return json({\n        ok: true,\n        roomId: body.roomId,\n        phoneToken,\n        clientToken,\n        expiresAt: m.expiresAt,\n      });\n    }\n\n    const action = parts[3];\n\n    if (action === \"register\") {\n      // Stable leg: phone registers its existing room with token\n      // HASHES only (a hash cannot be used as a token). First\n      // registration binds the 128-bit roomId; later ones must match\n      // the bound hashes or prove the phone token.\n      if (req.method !== \"POST\") return fail(\"method_not_allowed\", 405, { Allow: \"POST\" });\n      const { value: body, error } = await readJson(req, MAX_CREATE_BODY_BYTES);\n      if (error) return fail(error, error === \"too_large\" ? 413 : 400);\n      const hex64 = (s) => typeof s === \"string\" && /^[0-9a-f]{64}$/.test(s);\n      if (!isPlainObject(body) || !hex64(body.phoneTokenHash)\n          || !hex64(body.clientTokenHash)\n          || Object.keys(body).some((k) => ![\"phoneTokenHash\", \"clientTokenHash\"].includes(k))) {\n        return fail(\"bad_request\", 400);\n      }\n      const existing = await this.state.storage.get(\"meta\");\n      if (existing && Date.now() < existing.expiresAt) {\n        const same = timingSafeEqual(body.phoneTokenHash, existing.phoneHash)\n          && timingSafeEqual(body.clientTokenHash, existing.clientHash);\n        if (!same) {\n          const a = await this.auth(req, \"phone\");\n          if (a.error) return fail(a.error, a.status);\n          existing.phoneHash = body.phoneTokenHash;\n          existing.clientHash = body.clientTokenHash;\n        }\n        existing.expiresAt = Date.now() + ROOM_TTL_MS;\n        await this.state.storage.put(\"meta\", existing);\n        await this.state.storage.setAlarm(existing.expiresAt);\n        return json({ ok: true, roomId: parts[2], registered: true });\n      }\n      const m = {\n        createdAt: Date.now(),\n        expiresAt: Date.now() + ROOM_TTL_MS,\n        phoneHash: body.phoneTokenHash,\n        clientHash: body.clientTokenHash,\n      };\n      await this.state.storage.put(\"meta\", m);\n      await this.state.storage.setAlarm(m.expiresAt);\n      return json({ ok: true, roomId: parts[2], registered: true });\n    }\n\n    if (action === \"poll\") {\n      if (req.method !== \"GET\") return fail(\"method_not_allowed\", 405, { Allow: \"GET\" });\n      const a = await this.auth(req, \"phone\");\n      if (a.error) return fail(a.error, a.status);\n      // At-least-once delivery: an envelope stays queued until the phone\n      // posts its result (the ack). If a poll response is lost in transit\n      // (flaky networks), the same envelope is offered again after\n      // REDELIVER_AFTER_MS; the phone dedupes by command id.\n      const deliverable = () =>\n        this.queue.find(\n          (e) => !e._deliveredAt || Date.now() - e._deliveredAt > REDELIVER_AFTER_MS\n        );\n      this.gc();\n      if (!deliverable()) {\n        // Wake when a redelivery comes due, not only on submit/timeout.\n        const nextRedeliver = this.queue.length\n          ? Math.max(250, Math.min(...this.queue.map(\n              (e) => e._deliveredAt + REDELIVER_AFTER_MS - Date.now())))\n          : POLL_WAIT_MS;\n        let mine;\n        await this.wait(\n          (finish) => {\n            mine = finish;\n            if (this.pollWaiter) this.pollWaiter(); // kick the older poller\n            this.pollWaiter = finish;\n          },\n          req,\n          Math.min(POLL_WAIT_MS, nextRedeliver)\n        );\n        if (this.pollWaiter === mine) this.pollWaiter = null;\n      }\n      this.gc();\n      const env = deliverable();\n      if (!env) return noContent();\n      env._deliveredAt = Date.now();\n      await this.touch(a.meta);\n      return json({ reqId: env.reqId, kind: env.kind, payload: env.payload });\n    }\n\n    if (action === \"submit\") {\n      if (req.method !== \"POST\") return fail(\"method_not_allowed\", 405, { Allow: \"POST\" });\n      const a = await this.auth(req, \"client\");\n      if (a.error) return fail(a.error, a.status);\n      const { value: body, error } = await readJson(req, MAX_BODY_BYTES);\n      if (error) return fail(error, error === \"too_large\" ? 413 : 400);\n      if (\n        !isPlainObject(body) ||\n        !REQ_ID_RE.test(String(body.reqId || \"\")) ||\n        !isPlainObject(body.payload) ||\n        Object.keys(body).some((k) => ![\"reqId\", \"kind\", \"payload\"].includes(k))\n      ) {\n        return fail(\"bad_envelope\", 400);\n      }\n      if (!KINDS.has(body.kind)) return fail(\"unsupported_kind\", 400);\n      // Commands must be ciphertext: the relay refuses plaintext command\n      // payloads so it can never become a readable command channel.\n      if (body.kind === \"command\" && (typeof body.payload.enc !== \"string\" || !body.payload.enc)) {\n        return fail(\"bad_envelope\", 400);\n      }\n      if (!this.rateOk(\"submit\")) return fail(\"rate_limited\", 429, { \"Retry-After\": \"60\" });\n      this.gc();\n      // Idempotent resend (client retries reuse reqId): already queued or\n      // already answered counts as accepted, never queued twice.\n      if (this.seen.has(body.reqId)) {\n        return json({ ok: true, reqId: body.reqId, duplicate: true });\n      }\n      if (this.queue.length >= MAX_QUEUE) return fail(\"queue_full\", 429, { \"Retry-After\": \"5\" });\n      this.seen.set(body.reqId, Date.now());\n      this.queue.push({ reqId: body.reqId, kind: body.kind, payload: body.payload, _ts: Date.now() });\n      if (this.pollWaiter) {\n        const wake = this.pollWaiter;\n        this.pollWaiter = null;\n        wake();\n      }\n      await this.touch(a.meta);\n      return json({ ok: true, reqId: body.reqId });\n    }\n\n    if (action === \"result\" && req.method === \"POST\") {\n      const a = await this.auth(req, \"phone\");\n      if (a.error) return fail(a.error, a.status);\n      const { value: body, error } = await readJson(req, MAX_BODY_BYTES);\n      if (error) return fail(error, error === \"too_large\" ? 413 : 400);\n      if (\n        !isPlainObject(body) ||\n        !REQ_ID_RE.test(String(body.reqId || \"\")) ||\n        !isPlainObject(body.result) ||\n        Object.keys(body).some((k) => ![\"reqId\", \"result\"].includes(k))\n      ) {\n        return fail(\"bad_request\", 400);\n      }\n      if (!this.rateOk(\"result\")) return fail(\"rate_limited\", 429, { \"Retry-After\": \"60\" });\n      this.gc();\n      if (!this.results.has(body.reqId) && this.results.size >= MAX_RESULTS) {\n        return fail(\"queue_full\", 429, { \"Retry-After\": \"5\" });\n      }\n      this.queue = this.queue.filter((e) => e.reqId !== body.reqId); // ack\n      this.results.set(body.reqId, { ts: Date.now(), result: body.result });\n      const wake = this.resultWaiters.get(body.reqId);\n      if (wake) {\n        this.resultWaiters.delete(body.reqId);\n        wake();\n      }\n      await this.touch(a.meta);\n      return json({ ok: true });\n    }\n\n    if (action === \"result\" && req.method === \"GET\") {\n      const a = await this.auth(req, \"client\");\n      if (a.error) return fail(a.error, a.status);\n      const reqId = url.searchParams.get(\"reqId\") || \"\";\n      if (!REQ_ID_RE.test(reqId)) return fail(\"bad_request\", 400);\n      this.gc();\n      if (!this.results.has(reqId)) {\n        if (this.resultWaiters.size >= MAX_RESULT_WAITERS && !this.resultWaiters.has(reqId)) {\n          return fail(\"relay_busy\", 429, { \"Retry-After\": \"5\" });\n        }\n        let mine;\n        await this.wait(\n          (finish) => {\n            mine = finish;\n            const old = this.resultWaiters.get(reqId);\n            if (old) old(); // single waiter per reqId; latest wins\n            this.resultWaiters.set(reqId, finish);\n          },\n          req,\n          RESULT_WAIT_MS\n        );\n        if (this.resultWaiters.get(reqId) === mine) this.resultWaiters.delete(reqId);\n      }\n      this.gc();\n      if (!this.results.has(reqId)) return noContent();\n      const r = this.results.get(reqId).result;\n      this.results.delete(reqId);\n      return json(r);\n    }\n\n    if (action === \"result\") return fail(\"method_not_allowed\", 405, { Allow: \"GET, POST\" });\n    return fail(\"not_found\", 404);\n  }\n}\n\n// Exact create-room limiter. A single instance serializes room creation\n// (rare compared with polling), so per-IP and global caps hold even when\n// a client rotates source IPs. Only SHA-256 hashes of IPs are stored.\nexport class CreateLimiter {\n  constructor(state) {\n    this.state = state;\n    this.buckets = null; // {ipHash: [ts...], _global: [ts...]}\n  }\n  async fetch(req) {\n    if (req.method !== \"POST\") return fail(\"method_not_allowed\", 405);\n    const { value: body, error } = await readJson(req, 4096);\n    if (error || !isPlainObject(body) || typeof body.ipHash !== \"string\") {\n      return fail(\"bad_request\", 400);\n    }\n    if (!this.buckets) this.buckets = (await this.state.storage.get(\"buckets\")) || {};\n    const now = Date.now();\n    for (const k of Object.keys(this.buckets)) {\n      this.buckets[k] = this.buckets[k].filter((t) => now - t < 3600 * 1000);\n      if (!this.buckets[k].length) delete this.buckets[k];\n    }\n    const global = this.buckets._global || [];\n    const mine = (this.buckets[body.ipHash] || []).filter((t) => now - t < 60 * 1000);\n    if (mine.length >= CREATE_PER_MIN_PER_IP || global.length >= CREATE_PER_HOUR_GLOBAL) {\n      return fail(\"rate_limited\", 429, { \"Retry-After\": \"60\" });\n    }\n    mine.push(now);\n    global.push(now);\n    this.buckets[body.ipHash] = mine;\n    this.buckets._global = global;\n    await this.state.storage.put(\"buckets\", this.buckets);\n    return json({ ok: true });\n  }\n}\n\nexport default {\n  async fetch(req, env) {\n    const url = new URL(req.url);\n\n    if (url.pathname === \"/health\") {\n      if (req.method !== \"GET\") return fail(\"method_not_allowed\", 405, { Allow: \"GET\" });\n      return json({\n        ok: true,\n        service: \"muse-bridge-relay\",\n        v: 3,\n        channels: [\"cf\"],\n        limits: {\n          maxMessageBytes: MAX_BODY_BYTES,\n          queueMax: MAX_QUEUE,\n          envelopeTtlSeconds: ENVELOPE_TTL_MS / 1000,\n          roomIdleTtlDays: ROOM_TTL_MS / 86400000,\n        },\n      });\n    }\n\n    if (url.pathname === \"/v1/rooms\") {\n      if (req.method !== \"POST\") return fail(\"method_not_allowed\", 405, { Allow: \"POST\" });\n      // Public-relay create-room limit, exact via the limiter DO.\n      // Fail closed: if the limiter is unavailable, do not create rooms.\n      const ip = req.headers.get(\"CF-Connecting-IP\") || \"unknown\";\n      try {\n        const guard = env.CREATE_GUARD.get(env.CREATE_GUARD.idFromName(\"global\"));\n        const verdict = await guard.fetch(\"https://limiter/check\", {\n          method: \"POST\",\n          headers: { \"Content-Type\": \"application/json\" },\n          body: JSON.stringify({ ipHash: await sha256hex(ip) }),\n        });\n        if (verdict.status === 429) return fail(\"rate_limited\", 429, { \"Retry-After\": \"60\" });\n        if (!verdict.ok) return fail(\"relay_busy\", 503, { \"Retry-After\": \"60\" });\n      } catch {\n        return fail(\"relay_busy\", 503, { \"Retry-After\": \"60\" });\n      }\n      const { error } = await readJson(req, MAX_CREATE_BODY_BYTES);\n      if (error) return fail(error, error === \"too_large\" ? 413 : 400);\n      const roomId = randHex(16); // 128-bit\n      const stub = env.ROOM.get(env.ROOM.idFromName(roomId));\n      return stub.fetch(\"https://room/v1/rooms\", {\n        method: \"POST\",\n        headers: { \"Content-Type\": \"application/json\" },\n        body: JSON.stringify({ roomId }),\n      });\n    }\n\n    const m = url.pathname.match(/^\\/v1\\/rooms\\/([a-f0-9]{32})\\/(poll|submit|result|register)$/);\n    if (m) {\n      const stub = env.ROOM.get(env.ROOM.idFromName(m[1]));\n      return stub.fetch(req);\n    }\n\n    // Everything else — including /connect — does not exist here.\n    return fail(\"not_found\", 404);\n  },\n};\n";
const PAGES_FRONT_SOURCE = "// Muse Phone Bridge relay front door (Cloudflare Pages, *.pages.dev).\n//\n// Why: some networks block the *.workers.dev SNI at TLS handshake time\n// (measured 2026-12-30: TCP connects, TLS reset; DNS and IP are fine).\n// This front only changes the hostname/SNI the phone and the client\n// dial. All room state stays in the muse-bridge-relay Worker's Durable\n// Objects, reached through the RELAY service binding, so switching\n// fronts never loses a pairing or a room. The relay still only ever\n// forwards end-to-end encrypted envelopes.\nexport default {\n  async fetch(request, env) {\n    if (env && env.RELAY) return env.RELAY.fetch(request);\n    // Fallback if the service binding is not configured: proxy to the\n    // workers.dev hostname server-side (that leg is not SNI-blocked).\n    const url = new URL(request.url);\n    url.protocol = \"https:\";\n    url.hostname = \"__MUSE_BRIDGE_WORKERS_HOST__\";\n    url.port = \"\";\n    return fetch(new Request(url.toString(), request));\n  },\n};\n";

const USAGE = `用法: CLOUDFLARE_API_TOKEN=<你自己的token> node deploy_own_cf.mjs [选项]
  --account-id <id>          部署到的账号（token 能看到多个账号时必填，
                              或设环境变量 CLOUDFLARE_ACCOUNT_ID）
  --worker-name <name>       Worker 名（默认 muse-bridge-relay）
  --pages-project <name>     Pages 项目名（默认 muse-bridge-relay）
  --workers-subdomain <name> 账号还没有 workers.dev 子域时，用这个名字创建
  --help                     本说明
token 只从环境变量 CLOUDFLARE_API_TOKEN 读，不写文件、不打印。
所需 Account 权限: Workers Scripts Write、Pages Write、Account Settings Read。
同名 Worker / Pages 项目会被更新（覆盖）。`;

function parseArgs(argv) {
  const opts = {
    accountId: process.env.CLOUDFLARE_ACCOUNT_ID || '',
    workerName: 'muse-bridge-relay',
    pagesProject: 'muse-bridge-relay',
    workersSubdomain: '',
  };
  const takesValue = {
    '--account-id': 'accountId',
    '--worker-name': 'workerName',
    '--pages-project': 'pagesProject',
    '--workers-subdomain': 'workersSubdomain',
  };
  for (let i = 0; i < argv.length; i++) {
    const a = argv[i];
    if (a === '--help' || a === '-h') { console.log(USAGE); process.exit(0); }
    if (!(a in takesValue)) throw new Error(`不认识的参数: ${a}\n${USAGE}`);
    const v = argv[++i];
    if (!v || v.startsWith('--')) throw new Error(`${a} 需要一个值\n${USAGE}`);
    opts[takesValue[a]] = v;
  }
  for (const [label, v] of [['--worker-name', opts.workerName],
    ['--pages-project', opts.pagesProject],
    ['--workers-subdomain', opts.workersSubdomain]]) {
    if (v && !/^[a-z0-9][a-z0-9-]*$/.test(v)) {
      throw new Error(`${label} 只能是小写字母/数字/连字符且以字母或数字开头，收到: ${v}`);
    }
  }
  return opts;
}

const token = process.env.CLOUDFLARE_API_TOKEN || '';
const scrub = (s) => (token ? String(s).split(token).join('<token>') : String(s));

class CfError extends Error {
  constructor(step, status, detail) {
    super(`${step} 失败（HTTP ${status}）: ${scrub(detail)}`);
    this.status = status;
  }
}

async function cf(step, method, path, { json, form } = {}) {
  let res;
  try {
    res = await fetch(API + path, {
      method,
      headers: {
        Authorization: `Bearer ${token}`,
        ...(json !== undefined ? { 'Content-Type': 'application/json' } : {}),
      },
      body: form !== undefined ? form
        : json !== undefined ? JSON.stringify(json) : undefined,
    });
  } catch (e) {
    throw new Error(`${step} 失败：连不上 Cloudflare API（${scrub(e.cause?.message || e.message)}）。查出站网络后重跑。`);
  }
  const text = await res.text();
  let body = null;
  try { body = JSON.parse(text); } catch { /* non-JSON body */ }
  if (!res.ok || (body && body.success === false)) {
    const errs = body?.errors?.length
      ? body.errors.map((e) => `[${e.code}] ${e.message}`).join('; ')
      : text.slice(0, 500);
    throw new CfError(step, res.status, errs);
  }
  return body ? body.result : null;
}

/** Like cf(), but a 404 returns null instead of throwing (existence probe). */
async function cfOrNull(step, method, path, opts) {
  try {
    return await cf(step, method, path, opts);
  } catch (e) {
    if (e instanceof CfError && e.status === 404) return null;
    throw e;
  }
}

function permissionHint(e) {
  if (e instanceof CfError && (e.status === 401 || e.status === 403)) {
    return '\ntoken 无效或权限不足：在你自己的 Cloudflare 控制台 My Profile > API Tokens '
      + '新建 token，限定到你自己的账号，Account 权限给 Workers Scripts Write、'
      + 'Pages Write、Account Settings Read，再以环境变量 CLOUDFLARE_API_TOKEN 传入重跑。'
      + '不要把 token 发到聊天或写进文件。';
  }
  return '';
}

async function pickAccount(opts) {
  if (opts.accountId) return opts.accountId;
  const accounts = await cf('列出 token 可见账号', 'GET', '/accounts');
  if (!Array.isArray(accounts) || accounts.length === 0) {
    throw new Error('这个 token 看不到任何账号。确认 token 限定到了你自己的账号并给了 Account Settings Read，或用 --account-id 指定。');
  }
  if (accounts.length > 1) {
    const list = accounts.map((a) => `  ${a.id}  ${a.name}`).join('\n');
    throw new Error(`token 能看到 ${accounts.length} 个账号，请用 --account-id 指定部署到哪一个:\n${list}`);
  }
  console.log(`账号: ${accounts[0].name} (${accounts[0].id})`);
  return accounts[0].id;
}

async function ensureWorkersSubdomain(accountId, opts) {
  const cur = await cfOrNull('查 workers.dev 子域', 'GET',
    `/accounts/${accountId}/workers/subdomain`);
  if (cur?.subdomain) {
    if (opts.workersSubdomain && opts.workersSubdomain !== cur.subdomain) {
      console.log(`注意: 账号已有 workers.dev 子域 ${cur.subdomain}，忽略 --workers-subdomain ${opts.workersSubdomain}。`);
    }
    return cur.subdomain;
  }
  if (!opts.workersSubdomain) {
    throw new Error('这个账号还没有 workers.dev 子域，备前门地址无从生成。'
      + '重跑时加 --workers-subdomain <你想用的名字>（全网唯一，先到先得），'
      + '或先在 Cloudflare 控制台 Workers & Pages 里设好子域再重跑。');
  }
  const made = await cf('创建 workers.dev 子域', 'PUT',
    `/accounts/${accountId}/workers/subdomain`,
    { json: { subdomain: opts.workersSubdomain } });
  return made?.subdomain || opts.workersSubdomain;
}

async function deployWorker(accountId, opts) {
  const settings = await cfOrNull('查现有 Worker', 'GET',
    `/accounts/${accountId}/workers/scripts/${opts.workerName}/settings`);
  const metadata = {
    main_module: 'cloudflare-worker.js',
    compatibility_date: COMPATIBILITY_DATE,
    bindings: [
      { type: 'durable_object_namespace', name: 'ROOM', class_name: 'Room' },
      { type: 'durable_object_namespace', name: 'CREATE_GUARD', class_name: 'CreateLimiter' },
    ],
  };
  // Fresh script (or one with no migration tag yet): create both SQLite
  // Durable Object classes in one migration. An already-migrated script
  // keeps its namespaces; resending migrations would be rejected.
  if (!settings || !settings.migration_tag) {
    metadata.migrations = {
      new_tag: 'v1',
      new_sqlite_classes: ['Room', 'CreateLimiter'],
    };
  }
  const form = new FormData();
  form.append('metadata', JSON.stringify(metadata));
  form.append('cloudflare-worker.js',
    new Blob([WORKER_SOURCE], { type: 'application/javascript+module' }),
    'cloudflare-worker.js');
  await cf(`部署 Worker ${opts.workerName}`, 'PUT',
    `/accounts/${accountId}/workers/scripts/${opts.workerName}`, { form });
  console.log(`Worker 已部署: ${opts.workerName}（Durable Objects Room / CreateLimiter）`);
  await cf('开启 workers.dev 地址', 'POST',
    `/accounts/${accountId}/workers/scripts/${opts.workerName}/subdomain`,
    { json: { enabled: true, previews_enabled: false } });
}

async function deployPagesFront(accountId, opts, workersHost) {
  const services = { RELAY: { service: opts.workerName } };
  const existing = await cfOrNull('查 Pages 项目', 'GET',
    `/accounts/${accountId}/pages/projects/${opts.pagesProject}`);
  if (!existing) {
    await cf(`创建 Pages 项目 ${opts.pagesProject}`, 'POST',
      `/accounts/${accountId}/pages/projects`, {
        json: {
          name: opts.pagesProject,
          production_branch: 'main',
          deployment_configs: {
            production: { services },
            preview: { services },
          },
        },
      });
    console.log(`Pages 项目已创建: ${opts.pagesProject}`);
  } else {
    // Merge the RELAY service binding in, preserving other project config.
    const dc = existing.deployment_configs || {};
    const merged = {};
    for (const envName of ['production', 'preview']) {
      merged[envName] = {
        ...(dc[envName] || {}),
        services: { ...(dc[envName]?.services || {}), ...services },
      };
    }
    await cf(`更新 Pages 项目 ${opts.pagesProject} 的 RELAY 绑定`, 'PATCH',
      `/accounts/${accountId}/pages/projects/${opts.pagesProject}`,
      { json: { deployment_configs: merged } });
    console.log(`Pages 项目已更新: ${opts.pagesProject}`);
  }

  const source = PAGES_FRONT_SOURCE.split('__MUSE_BRIDGE_WORKERS_HOST__').join(workersHost);
  // Direct-upload deployment: _worker.bundle is a multipart body nested
  // inside the outer multipart form (same shape wrangler sends).
  const innerBoundary = `----muse-bridge-${Math.random().toString(16).slice(2)}`;
  const inner = [
    `--${innerBoundary}`,
    'Content-Disposition: form-data; name="metadata"',
    'Content-Type: application/json',
    '',
    JSON.stringify({ main_module: '_worker.js' }),
    `--${innerBoundary}`,
    'Content-Disposition: form-data; name="_worker.js"; filename="_worker.js"',
    'Content-Type: application/javascript+module',
    '',
    source,
    `--${innerBoundary}--`,
    '',
  ].join('\r\n');
  const form = new FormData();
  form.append('manifest', '{}');
  form.append('branch', 'main');
  form.append('_worker.bundle',
    new Blob([inner], { type: `multipart/form-data; boundary=${innerBoundary}` }),
    '_worker.bundle');
  await cf('部署 Pages 前门', 'POST',
    `/accounts/${accountId}/pages/projects/${opts.pagesProject}/deployments`, { form });
  const project = await cf('读 Pages 项目子域', 'GET',
    `/accounts/${accountId}/pages/projects/${opts.pagesProject}`);
  return project?.subdomain || `${opts.pagesProject}.pages.dev`;
}

async function health(url) {
  let last = 'no attempt';
  for (let attempt = 1; attempt <= 6; attempt++) {
    try {
      const r = await fetch(`${url}/health`, { signal: AbortSignal.timeout(10000) });
      const body = await r.text();
      if (r.ok && body.includes('"ok":true')) return { ok: true, detail: `HTTP ${r.status}` };
      last = `HTTP ${r.status} ${body.slice(0, 120)}`;
    } catch (e) {
      last = e.cause?.message || e.message;
    }
    if (attempt < 6) await new Promise((r) => setTimeout(r, 5000));
  }
  return { ok: false, detail: scrub(last) };
}

async function main() {
  const opts = parseArgs(process.argv.slice(2));
  if (!token) {
    console.error('缺少 CLOUDFLARE_API_TOKEN。兜底部署用你自己的 Cloudflare 账号:');
    console.error('  CLOUDFLARE_API_TOKEN=<你自己的token> node deploy_own_cf.mjs');
    console.error('token 在你自己的 Cloudflare 控制台 My Profile > API Tokens 创建，'
      + '限定到你自己的账号，Account 权限: Workers Scripts Write、Pages Write、'
      + 'Account Settings Read。只经环境变量传入，不要写进文件或发到聊天。');
    console.error('不想用账号就走主路: 中继由 App 生成，配对一步整段提示词 connect。');
    process.exitCode = 2;
    return;
  }
  if (!WORKER_SOURCE || !PAGES_FRONT_SOURCE) {
    throw new Error('内嵌源码为空：这份 deploy_own_cf.mjs 生成不完整，请重新取一份完整的。');
  }
  const accountId = await pickAccount(opts);
  const subdomain = await ensureWorkersSubdomain(accountId, opts);
  const workersHost = `${opts.workerName}.${subdomain}.workers.dev`;
  await deployWorker(accountId, opts);
  const pagesHost = await deployPagesFront(accountId, opts, workersHost);
  const mainUrl = `https://${pagesHost}`;
  const spareUrl = `https://${workersHost}`;
  console.log('');
  console.log(`主地址（填进 App 中继地址）: ${mainUrl}`);
  console.log(`备地址（workers.dev 前门）:   ${spareUrl}`);
  for (const [label, url] of [['主地址', mainUrl], ['备地址', spareUrl]]) {
    const h = await health(url);
    console.log(h.ok
      ? `${label} /health 自检通过（${h.detail}）`
      : `${label} /health 暂未通（${h.detail}）。刚部署可能还在传播，稍等几分钟再用 doctor 复查；`
        + '备地址不通也可能是当前网络拦 workers.dev SNI，主地址通即可用。');
  }
  console.log('下一步: 把主地址填进 App，Muse 跑 doctor --relay <主地址> 自检，'
    + '再在 App 生成配对数据发回 connect。');
}

main().catch((e) => {
  console.error(`部署未完成: ${scrub(e.message)}${permissionHint(e)}`);
  process.exitCode = 1;
});
