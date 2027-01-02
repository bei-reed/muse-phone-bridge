// Alias reverse proxy for Aura hosts, generic version.
// Deploy on *.<your-domain> (Workers custom domains for the four
// alias subdomains, or a wildcard route).
// hatch-api is deliberately not rewritten, so no hatchapi label.. The label -> upstream
// mapping is derived from the subdomain label, so no personal
// domain is baked in; keep labels in sync with bridge.conf
// PB_CF_ALIAS_* (defaults below). Only Aura hosts are proxied.
const MAP = {
  "muse": "api.muse.ai",
  "hatch": "hatch.metaaivm.com",
  "graph": "graph.facebook.com",
};
// Cookie host-only: upstream Domain attributes must NOT be
// rewritten to the alias domain -- that would send session
// cookies to every alias subdomain. Stripping Domain makes the
// cookie host-only.
function hostOnlyCookies(rh) {
  const list = typeof rh.getSetCookie === "function"
    ? rh.getSetCookie()
    : (rh.get("set-cookie") ? [rh.get("set-cookie")] : []);
  if (!list.length) return;
  rh.delete("set-cookie");
  for (const c of list) {
    rh.append("set-cookie", c.replace(/;\s*domain=[^;]*/gi, ""));
  }
}
// Strip Cloudflare / forwarding headers so upstream sees a clean
// request aligned to the target host.
function cleanHeaders(src, target) {
  const h = new Headers();
  for (const [k, v] of src.entries()) {
    const lk = k.toLowerCase();
    if (lk.startsWith("cf-") || lk.startsWith("x-forwarded-") ||
        lk === "x-real-ip" || lk === "forwarded" || lk === "host" ||
        lk === "cdn-loop") continue;
    h.append(k, v);
  }
  // Tigon native may add a second Authorization; the CF edge
  // combines duplicates into one header which upstream rejects.
  // Keep first.
  const auth = h.get("authorization");
  if (auth) {
    const parts = auth.split(/,\s*(?=Bearer\s)/i);
    if (parts.length > 1) h.set("authorization", parts[0].trim());
  }
  h.set("host", target);
  return h;
}
export default {
  async fetch(req) {
    const u = new URL(req.url);
    const label = u.hostname.split(".")[0];
    const target = MAP[label];
    if (!target) return new Response("no mapping", { status: 404 });
    u.hostname = target; u.protocol = "https:"; u.port = "";
    const h = cleanHeaders(req.headers, target);
    const resp = await fetch(u.toString(), {
      method: req.method, headers: h,
      body: ["GET", "HEAD"].includes(req.method) ? undefined : req.body,
      redirect: "manual",
    });
    const rh = new Headers(resp.headers);
    hostOnlyCookies(rh);
    return new Response(resp.body, { status: resp.status, headers: rh });
  }
};
