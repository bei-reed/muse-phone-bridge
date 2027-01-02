// Muse Bridge relay front door (Cloudflare Pages, *.pages.dev).
//
// Why: some networks block the *.workers.dev SNI at TLS handshake time
// (measured 2026-12-30: TCP connects, TLS reset; DNS and IP are fine).
// This front only changes the hostname/SNI the phone and the client
// dial. All room state stays in the muse-bridge-relay Worker's Durable
// Objects, reached through the RELAY service binding, so switching
// fronts never loses a pairing or a room. The relay still only ever
// forwards end-to-end encrypted envelopes.
export default {
  async fetch(request, env) {
    if (env && env.RELAY) return env.RELAY.fetch(request);
    // Fallback if the service binding is not configured: proxy to the
    // workers.dev hostname server-side (that leg is not SNI-blocked).
    const url = new URL(request.url);
    url.protocol = "https:";
    url.hostname = "__MUSE_BRIDGE_WORKERS_HOST__";
    url.port = "";
    return fetch(new Request(url.toString(), request));
  },
};
