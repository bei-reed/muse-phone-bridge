// phonebridge Cloudflare relay: long-poll rendezvous between VM and phone.
// Payloads are opaque AES-256-GCM envelopes; the worker never sees plaintext.
// Auth: shared secret in X-PB-Key header (worker secret PB_KEY).
//
// POST /vm/cmd     body: envelope text. Waits up to 25s for the phone result.
// GET  /phone/poll long-poll up to 25s; returns queued command envelope or 204.
// POST /phone/result body: result envelope text.
// GET  /health     returns queue/waiter state.
//
// Event channel (mailbox/claim/status wakeups):
// POST /event        phone daemon reports a mailbox/claim/status change.
//                    Body JSON {type, filename, ts?}; metadata only —
//                    never letter bodies or secrets. Worker stamps a
//                    monotonic seq and wakes event pollers.
// GET  /events/poll?since=<seq>&wait=<sec>
//                    VM side long-polls (wait capped at 25s). Returns
//                    {events:[{seq,type,filename,ts}], lastSeq, reset}
//                    immediately when events newer than `since` exist,
//                    otherwise after the wait with an empty list.
//                    `reset:true` means seq restarted (DO eviction) and
//                    the client should re-baseline from lastSeq and
//                    re-check the mailbox directly.
// Auth is the same X-PB-Key check as every other route.

const WAIT_MS = 25000; // 50s broke delivery (VPN/NAT idle expiry, 2026-12-19): keep 25s
const EVENT_CAP = 200; // ring size; clients behind by more get reset

export class Relay {
  constructor(state, env) {
    this.env = env;
    this.cmdQueue = [];        // envelopes waiting for phone
    this.phoneWaiters = [];    // resolve fns for phone long-poll
    this.resultWaiters = new Map(); // cmd id -> {resolve, timer}
    this.resultQueue = new Map();   // cmd id -> {body, at} (early results)
    this.seenCmds = new Map();    // cmd id -> at (delivered/queued)
    this.lastPhonePoll = 0;
    this.events = [];          // {seq,type,filename,ts} ring, oldest first
    this.eventSeq = 0;         // last assigned seq (0 = none yet)
    this.eventWaiters = [];    // resolve fns for /events/poll
  }

  async fetch(request) {
    const url = new URL(request.url);
    const path = url.pathname;

    if (path === "/health") {
      return Response.json({
        ok: true,
        cmdQueue: this.cmdQueue.length,
        phoneWaiting: this.phoneWaiters.length,
        resultWaiters: this.resultWaiters.size,
        lastPhonePollAgeMs: this.lastPhonePoll ? Date.now() - this.lastPhonePoll : null,
        eventSeq: this.eventSeq,
        eventWaiters: this.eventWaiters.length,
      });
    }

    if (path === "/event" && request.method === "POST") {
      let ev;
      try { ev = await request.json(); } catch { ev = null; }
      const type = ev && typeof ev.type === "string" ? ev.type.slice(0, 64) : "";
      const filename = ev && typeof ev.filename === "string" ? ev.filename.slice(0, 256) : "";
      if (!type || !filename || filename.includes("..")) {
        return Response.json({ ok: false, error: "bad event" }, { status: 400 });
      }
      const stored = {
        seq: ++this.eventSeq,
        type,
        filename,
        ts: Number.isFinite(ev.ts) ? ev.ts : Math.floor(Date.now() / 1000),
      };
      this.events.push(stored);
      if (this.events.length > EVENT_CAP) {
        this.events.splice(0, this.events.length - EVENT_CAP);
      }
      const waiters = this.eventWaiters.splice(0);
      for (const w of waiters) w();
      return Response.json({ ok: true, seq: stored.seq });
    }

    if (path === "/events/poll" && request.method === "GET") {
      const since = Math.max(0, parseInt(url.searchParams.get("since") || "0", 10) || 0);
      const waitSec = Math.min(25, Math.max(0,
        parseFloat(url.searchParams.get("wait") || "25") || 0));
      const collect = () => {
        // Client ahead of us (DO restarted, seq reset) or so far
        // behind the ring no longer reaches back to `since`:
        // tell it to re-baseline and re-check the mailbox itself.
        const oldest = this.events.length ? this.events[0].seq : this.eventSeq + 1;
        const reset = since > this.eventSeq || (since > 0 && since < oldest - 1);
        return {
          events: reset ? [] : this.events.filter((e) => e.seq > since),
          lastSeq: this.eventSeq,
          reset,
        };
      };
      let out = collect();
      if (!out.events.length && !out.reset && waitSec > 0) {
        await new Promise((resolve) => {
          const waiter = () => { clearTimeout(timer); resolve(); };
          const timer = setTimeout(() => {
            const i = this.eventWaiters.indexOf(waiter);
            if (i >= 0) this.eventWaiters.splice(i, 1);
            resolve();
          }, waitSec * 1000);
          this.eventWaiters.push(waiter);
        });
        out = collect();
      }
      return Response.json(out);
    }

    if (path === "/vm/cmd" && request.method === "POST") {
      const body = await request.text();
      const cmdId = request.headers.get("x-pb-cmd-id") || "";
      // A retry of the same envelope must never queue a second
      // copy -- not only while queued, but also after the phone
      // took it (VM egress proxy retries slow POSTs ~1-2s in;
      // the second copy executed as daemon dedup exit 125 and
      // its receipt stole the real result, 2026-12-23). Seen ids
      // just join the result wait; resultQueue covers the case
      // where the result already landed.
      const now = Date.now();
      for (const [id, at] of this.seenCmds) {
        if (now - at > 180000) this.seenCmds.delete(id);
      }
      if (!cmdId || !this.seenCmds.has(cmdId)) {
        if (cmdId) this.seenCmds.set(cmdId, now);
        const phone = this.phoneWaiters.shift();
        if (phone) phone(body);
        else this.cmdQueue.push({ id: cmdId, body });
      }
      const result = await this.waitResult(cmdId);
      if (result === null) return new Response("timeout", { status: 504 });
      return new Response(result, { headers: { "content-type": "text/plain" } });
    }

    if (path === "/phone/poll" && request.method === "GET") {
      this.lastPhonePoll = Date.now();
      if (this.cmdQueue.length) {
        return new Response(this.cmdQueue.shift().body, {
          headers: { "content-type": "text/plain" },
        });
      }
      // Only the newest poll may receive a command; an older waiter
      // whose client already timed out would swallow it silently.
      while (this.phoneWaiters.length) this.phoneWaiters.shift()(null);
      const body = await new Promise((resolve) => {
        const waiter = (v) => { clearTimeout(timer); resolve(v); };
        const timer = setTimeout(() => {
          const i = this.phoneWaiters.indexOf(waiter);
          if (i >= 0) this.phoneWaiters.splice(i, 1);
          resolve(null);
        }, WAIT_MS);
        this.phoneWaiters.push(waiter);
      });
      this.lastPhonePoll = Date.now();
      if (body === null) return new Response(null, { status: 204 });
      return new Response(body, { headers: { "content-type": "text/plain" } });
    }

    if (path === "/phone/result" && request.method === "POST") {
      const body = await request.text();
      const cmdId = request.headers.get("x-pb-cmd-id") || "";
      const waiters = cmdId ? this.resultWaiters.get(cmdId) : null;
      if (waiters && waiters.length) {
        this.resultWaiters.delete(cmdId);
        for (const w of waiters) { clearTimeout(w.timer); w.resolve(body); }
        this.resultQueue.set(cmdId, { body, at: Date.now() });
      } else if (cmdId) {
        // Early result (VM caller between retries): hold by id,
        // never hand it to a different command.
        this.resultQueue.set(cmdId, { body, at: Date.now() });
      } else {
        const first = this.resultWaiters.entries().next();
        if (!first.done) {
          this.resultWaiters.delete(first.value[0]);
          for (const w of first.value[1]) {
            clearTimeout(w.timer); w.resolve(body);
          }
        }
      }
      return new Response("ok");
    }

    return new Response("not found", { status: 404 });
  }

  waitResult(cmdId) {
    const now = Date.now();
    for (const [id, r] of this.resultQueue) {
      if (now - r.at > 120000) this.resultQueue.delete(id);
    }
    if (cmdId && this.resultQueue.has(cmdId)) {
      // peek, don't delete: proxy-retry duplicates of the same id
      // must all receive the same result (pruned after 120s above)
      return Promise.resolve(this.resultQueue.get(cmdId).body);
    }
    return new Promise((resolve) => {
      const entry = { resolve, timer: null };
      entry.timer = setTimeout(() => {
        const list = this.resultWaiters.get(cmdId) || [];
        const i = list.indexOf(entry);
        if (i >= 0) list.splice(i, 1);
        if (!list.length) this.resultWaiters.delete(cmdId);
        resolve(null);
      }, WAIT_MS);
      const list = this.resultWaiters.get(cmdId) || [];
      list.push(entry);
      this.resultWaiters.set(cmdId, list);
    });
  }
}

export default {
  async fetch(request, env) {
    try {
      if (request.headers.get("x-pb-key") !== env.PB_KEY) {
        return new Response("unauthorized", { status: 401 });
      }
      if (new URL(request.url).pathname === "/ping") {
        return new Response("pong");
      }
      const id = env.RELAY.idFromName("phonebridge-v2");
      const stub = env.RELAY.get(id);
      return await stub.fetch(request);
    } catch (e) {
      return new Response("error: " + (e && e.stack || e), { status: 500 });
    }
  },
};
