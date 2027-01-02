// Protocol v1 test vectors for tools/muse_client.mjs — zero dependencies.
// Run: node --test tests/test_client.mjs
// Fixed vectors below were cross-checked against an independent pure-Python
// P-256/HKDF/HMAC implementation (ECDH d=1 x d=2, secret, SAS, clientId)
// and RFC 5869 test case 1 (HKDF), so they pin the wire format, not just
// this implementation's opinion of it.
import assert from 'node:assert/strict';
import { spawn, spawnSync } from 'node:child_process';
import { existsSync, mkdtempSync, readFileSync, statSync, writeFileSync } from 'node:fs';
import { tmpdir } from 'node:os';
import { join } from 'node:path';
import test from 'node:test';
import { fileURLToPath } from 'node:url';
import * as c from '../tools/muse_client.mjs';

const CLIENT = fileURLToPath(new URL('../tools/muse_client.mjs', import.meta.url));

// Fixed keypairs: client scalar 1 (pub = generator G), phone scalar 2.
const client = c.keyPairFromScalar('0'.repeat(63) + '1');
const phone = c.keyPairFromScalar('0'.repeat(63) + '2');
const CLIENT_PUB = 'BGsX0fLhLEJH-Lzm5WOkQPJ3A32BLeszoPShOUXYmMKWT-NC4v4af5uO5-tKfA-eFivOM1drMV7Oy7ZAaDe_UfU';
const PHONE_PUB = 'BHzyexiNA09-ilI4AwS1GsPAiWnid_IbNaYLSPxHZpl4B3dVENuO0EApPZrGn3Qw27p9reY86YIpngS3nSJ4c9E';
const PAIRING_ID = 'pair-test-0001';
const ROOM = 'room-test-0001';
const SCOPES = ['status', 'ui_tree', 'control'];
const SECRET_HEX = 'cbe87a0d49874e22fa821452bcd5eb26f3c30280b191b574f9cc93c690473939';

test('HKDF-SHA256 matches RFC 5869 test case 1', () => {
  const okm = c.hkdfSha256(
    Buffer.alloc(22, 0x0b),
    Buffer.from('000102030405060708090a0b0c', 'hex'),
    Buffer.from('f0f1f2f3f4f5f6f7f8f9', 'hex'), 42);
  assert.equal(okm.toString('hex'),
    '3cb25f25faacd57a90434f64d0362f2a2d2d0a90cf1a5a4c5db02d56ecc4c5bf34007208d5b887185865');
});

test('EC P-256 keypair encoding + clientId vector', () => {
  assert.equal(client.clientPub, CLIENT_PUB);
  assert.equal(phone.clientPub, PHONE_PUB);
  assert.equal(client.pubRaw.length, 65);
  assert.equal(client.pubRaw[0], 0x04);
  assert.equal(client.clientId, '698bea63dc44a344'); // sha256(pubRaw) hex[:16]
  assert.equal(c.clientIdFromPub(client.pubRaw), client.clientId);
});

test('ECDH + HKDF secret vector, both directions agree', () => {
  const s1 = c.deriveSecret(client.ecdh, PHONE_PUB, PAIRING_ID);
  const s2 = c.deriveSecret(phone.ecdh, CLIENT_PUB, PAIRING_ID);
  assert.equal(s1.toString('hex'), SECRET_HEX);
  assert.ok(s1.equals(s2));
  // pairingId is the HKDF salt: a different pairing derives a different secret
  assert.notEqual(c.deriveSecret(client.ecdh, PHONE_PUB, 'other').toString('hex'), SECRET_HEX);
  assert.throws(() => c.deriveSecret(client.ecdh, c.b64u(Buffer.alloc(65, 4)), PAIRING_ID));
  assert.throws(() => c.deriveSecret(client.ecdh, 'AAAA', PAIRING_ID));
});

test('SAS vector binds pairingId, both pubs, room and scopes', () => {
  const secret = Buffer.from(SECRET_HEX, 'hex');
  const sas = c.computeSas(secret, {
    pairingId: PAIRING_ID, phonePub: PHONE_PUB, clientPub: CLIENT_PUB,
    room: ROOM, scopesRequested: SCOPES,
  });
  assert.equal(sas, '524909');
  const base = { pairingId: PAIRING_ID, phonePub: PHONE_PUB, clientPub: CLIENT_PUB, room: ROOM, scopesRequested: SCOPES };
  assert.notEqual(c.computeSas(secret, { ...base, scopesRequested: ['status'] }), sas);
  assert.notEqual(c.computeSas(secret, { ...base, room: 'room-x' }), sas);
  assert.notEqual(c.computeSas(secret, { ...base, phonePub: CLIENT_PUB }), sas);
});

const ENV = {
  v: 1, clientId: '698bea63dc44a344', ts: 1767225600000,
  nonce: 'aabbccddeeff00112233445566778899',
  enc: 'AQIDBAUGBwgJCgsMQiCGbOFPrRVTt1kN3jOe3aJ-2oNgkdV6aIFIfen47HAKXgHtqrAVIUDy19WLVragL0djpqhRBB7RmgCIZu3SrbNERLUDXTpkWqcKHBt0yC-208SRVHiCMssLTiyM_nj3jcDyJ4DECRwEWg',
  sig: '6e35aec8e872c95ff9d2860fd7253d7f591dcf3aeceeb0b8d06f44288a7239ca',
};

test('AES-256-GCM envelope vector: seal is byte-exact, open round-trips', () => {
  const secret = Buffer.from(SECRET_HEX, 'hex');
  const { id, envelope } = c.sealEnvelope(secret, client.clientId, 'ping', {}, {
    id: '0123456789abcdef', ts: ENV.ts, nonce: ENV.nonce,
    issuedAt: ENV.ts, ttlMs: 60000,
    aesNonce: Buffer.from('0102030405060708090a0b0c', 'hex'),
  });
  assert.equal(id, '0123456789abcdef');
  assert.deepEqual(envelope, ENV);
  assert.deepEqual(c.openEnvelope(secret, ENV, { now: ENV.ts }), {
    id: '0123456789abcdef', type: 'ping', params: {}, issuedAt: ENV.ts, ttlMs: 60000,
  });
});

test('envelope tampering is rejected: enc, sig, ts/AAD, clientId, stale, wrong key', () => {
  const secret = Buffer.from(SECRET_HEX, 'hex');
  const flip = (s) => s.slice(0, -1) + (s.endsWith('A') ? 'B' : 'A');
  assert.throws(() => c.openEnvelope(secret, { ...ENV, enc: flip(ENV.enc) }, { now: ENV.ts }), /签名/);
  assert.throws(() => c.openEnvelope(secret, { ...ENV, sig: flip(ENV.sig) }, { now: ENV.ts }), /签名/);
  assert.throws(() => c.openEnvelope(secret, { ...ENV, ts: ENV.ts + 1000 }, { now: ENV.ts }), /签名/);
  assert.throws(() => c.openEnvelope(secret, { ...ENV, nonce: flip(ENV.nonce) }, { now: ENV.ts }), /签名/);
  assert.throws(() => c.openEnvelope(secret, ENV, { now: ENV.ts, expectedClientId: 'deadbeefdeadbeef' }), /clientId/);
  assert.throws(() => c.openEnvelope(secret, ENV, { now: ENV.ts + 11 * 60_000 }), /时间戳/);
  assert.throws(() => c.openEnvelope(Buffer.alloc(32, 9), ENV, { now: ENV.ts }), /签名/);
  // re-signing a tampered ciphertext with the wrong key still fails GCM/sig
  const forged = { ...ENV, enc: flip(ENV.enc) };
  forged.sig = c.hmacHex(Buffer.alloc(32, 9),
    `POST\n/v1/command\n${ENV.ts}\n${ENV.nonce}\n${c.sha256Hex(forged.enc)}`);
  assert.throws(() => c.openEnvelope(secret, forged, { now: ENV.ts }), /签名/);
  // random-nonce seals differ but both open (nonce prefix is really random)
  const a = c.sealEnvelope(secret, client.clientId, 'status', {});
  const b = c.sealEnvelope(secret, client.clientId, 'status', {});
  assert.notEqual(a.envelope.enc, b.envelope.enc);
  assert.equal(c.openEnvelope(secret, a.envelope).type, 'status');
});

const LINK = {
  v: 1, kind: 'muse-bridge-pair', relay: 'https://relay.example.com/',
  room: ROOM, clientToken: 'tok-test', pairingId: PAIRING_ID,
  phonePub: PHONE_PUB, exp: 1893456000000, label: '测试手机',
  scopesRequested: SCOPES, repo: 'https://github.com/example/muse-bridge',
  clientSha256: 'a'.repeat(64),
  pairTtlMin: 30,
};

test('link parsing: raw JSON, pasted prose, #d= fragment, bare base64url', () => {
  for (const input of [
    JSON.stringify(LINK),
    `你好，这是我的手机配对数据，30 分钟内有效：\n\`\`\`json\n${JSON.stringify(LINK)}\n\`\`\`\n发给你了`,
    `https://relay.example.com/p#d=${c.b64u(Buffer.from(JSON.stringify(LINK)))}`,
    c.b64u(Buffer.from(JSON.stringify(LINK))),
  ]) {
    const l = c.parseLink(input);
    assert.equal(l.room, ROOM);
    assert.equal(l.relay, 'https://relay.example.com'); // trailing slash stripped
    assert.equal(l.relayHost, 'relay.example.com');
    assert.equal(l.relayInsecure, false);
    assert.equal(l.label, '测试手机');
    assert.deepEqual(l.scopesRequested, SCOPES);
    assert.equal(l.expMs, 1893456000000);
    assert.equal(l.clientSha256, 'a'.repeat(64));
    assert.equal(l.distribution, undefined);
    assert.equal(l.pairTtlMin, 30);
  }
});

test('link parsing: rejects wrong version/kind, missing fields, bad pubkey', () => {
  assert.throws(() => c.parseLink(JSON.stringify({ ...LINK, v: 2 })), /v1/);
  assert.throws(() => c.parseLink(JSON.stringify({ ...LINK, kind: 'other' })), /v1/);
  const { clientToken, ...noToken } = LINK;
  assert.throws(() => c.parseLink(JSON.stringify(noToken)), /clientToken/);
  assert.throws(() => c.parseLink(JSON.stringify({ ...LINK, phonePub: 'AAAA' })), /phonePub/);
  assert.throws(() => c.parseLink(JSON.stringify({ ...LINK, relay: 'ftp://x' })), /协议/);
  assert.throws(() => c.parseLink('随便一段话，没有配对数据'), /解析不出/);
  assert.throws(() => c.parseLink(''), /为空/);
});

test('link parsing: exp seconds, insecure relay flag, label sanitizing', () => {
  const secs = c.parseLink(JSON.stringify({ ...LINK, exp: 1893456000 }));
  assert.equal(secs.expMs, 1893456000000);
  const http = c.parseLink(JSON.stringify({ ...LINK, relay: 'http://relay.example.com' }));
  assert.equal(http.relayInsecure, true);
  const local = c.parseLink(JSON.stringify({ ...LINK, relay: 'http://127.0.0.1:8787' }));
  assert.equal(local.relayInsecure, false);
  // bidi overrides / control chars in an untrusted label are stripped
  assert.equal(c.sanitizeLabel('手\u202e机\u0007x'), '手机x');
  assert.equal(c.sanitizeLabel(''), '手机');
  assert.equal(c.parseLink(JSON.stringify({ ...LINK, label: '\u202eabc' })).label, 'abc');
});

test('config save/load round-trips with mode 0600', () => {
  const path = join(mkdtempSync(join(tmpdir(), 'mb-')), 'cfg.json');
  c.saveConfig({ v: 1, clientId: 'x', secret: 's' }, path);
  assert.equal(statSync(path).mode & 0o777, 0o600);
  assert.deepEqual(c.loadConfig(path), { v: 1, clientId: 'x', secret: 's' });
  assert.equal(c.loadConfig(path + '.missing'), null);
});

function runCli(argv, env = {}) {
  const cfg = join(mkdtempSync(join(tmpdir(), 'mb-cli-')), 'cfg.json');
  return spawnSync(process.execPath, [CLIENT, ...argv], {
    encoding: 'utf8', env: { ...process.env, MUSE_BRIDGE_CONFIG: cfg, ...env },
  });
}

test('CLI: help lists all commands; doctor works unpaired', () => {
  const help = runCli(['--help']);
  assert.equal(help.status, 0);
  for (const cmd of ['connect', 'doctor', 'ping', 'status', 'capabilities', 'ui-tree',
    'tap', 'swipe', 'input', 'global', 'open-app', 'screenshot', 'notifications', 'cancel',
    'connect', 'doctor', 'upgrade-sync', 'egress']) {
    assert.ok(help.stdout.includes(cmd), `help missing ${cmd}`);
  }
  const doc = runCli(['doctor']);
  assert.equal(doc.status, 0);
  assert.match(doc.stdout, /node: v\d+/);
  assert.match(doc.stdout, /未配对/);
  assert.doesNotMatch(doc.stdout, /Tailscale|ts\.net/);
  // no relay configured: doctor must point at the App pairing prompt
  // public relay exists
  assert.match(doc.stdout, /中继由 App 生成/);
  assert.match(doc.stdout, /App 生成|配对提示词/);
});

test('CLI: connect prints device then refuses an expired link before any network', () => {
  const expired = { ...LINK, exp: Date.now() - 60_000, clientSha256: '' };
  const r = runCli(['connect', '--link', JSON.stringify(expired)]);
  assert.equal(r.status, 1);
  assert.match(r.stdout, /设备: 测试手机/);
  assert.match(r.stdout, /中继: relay\.example\.com/);
  assert.match(r.stderr, /已过期/);
});

test('CLI: connect stops on clientSha256 mismatch', () => {
  const bad = { ...LINK, exp: Date.now() + 600_000, clientSha256: 'b'.repeat(64) };
  const r = runCli(['connect', '--link', JSON.stringify(bad)]);
  assert.equal(r.status, 1);
  assert.match(r.stdout, /不一致/);
  assert.match(r.stderr, /哈希/);
});

test('CLI: unpaired command explains next step; unknown command exits 2', () => {
  const ping = runCli(['ping']);
  assert.equal(ping.status, 1);
  assert.match(ping.stderr, /未配对/);
  assert.equal(runCli(['nope']).status, 2);
});

test('editions: parseLink carries edition/probe, defaults noroot, shell in help', () => {
  const root = c.parseLink(JSON.stringify({ ...LINK, edition: 'root',
    editions: { edition: 'root', root: { ready: true } },
    scopesRequested: [...SCOPES, 'shell_root'] }));
  assert.equal(root.edition, 'root');
  assert.equal(root.editions.root.ready, true);
  assert.ok(root.scopesRequested.includes('shell_root'));
  assert.equal(c.parseLink(JSON.stringify(LINK)).edition, 'noroot');
  assert.equal(c.parseLink(JSON.stringify({ ...LINK, edition: 'bogus' })).edition, 'noroot');
  const help = runCli(['--help']);
  assert.match(help.stdout, /shell \[--edition adb\|root\]/);
});

test('client command types match phone BridgeService scopeFor names', async () => {
  const { readFileSync } = await import('node:fs');
  const src = readFileSync(CLIENT, 'utf8');
  for (const bad of ['ui_tap', 'ui_swipe', 'ui_input_text', 'ui_global', 'notifications_recent'])
    assert.ok(!src.includes(bad), `stale type name ${bad}`);
  for (const good of ["'tap'", "'swipe'", "'input'", "'global'", "'notifications'", "'ui_tree'", "'screenshot'", "'open_app'", "'shell'"])
    assert.ok(src.includes(good), `missing type ${good}`);
});

test('upgrade: paired mode remembered, link carries mode/fromMode/upgrade', () => {
  const up = c.parseLink(JSON.stringify({ ...LINK, mode: 'root',
    selectedMode: 'root', edition: 'noroot', upgrade: true, fromMode: 'noroot',
    scopesRequested: [...SCOPES, 'shell_root'] }));
  assert.equal(up.mode, 'root'); // selected new mode wins over probe edition
  assert.equal(up.edition, 'root');
  assert.equal(up.upgrade, true);
  assert.equal(up.fromMode, 'noroot');
  assert.equal(c.isModeUpgrade('noroot', 'adb'), true);
  assert.equal(c.isModeUpgrade('adb', 'root'), true);
  assert.equal(c.isModeUpgrade('root', 'adb'), false);
  assert.equal(c.isModeUpgrade('adb', 'adb'), false);
  const plain = c.parseLink(JSON.stringify(LINK));
  assert.equal(plain.upgrade, false);
  assert.equal(plain.fromMode, '');
});

test('built-in module: identity pinned, no download path', () => {
  assert.equal(c.MODULE_BUILTIN.version, '1.2.105-clean');
  assert.equal(c.MODULE_BUILTIN.size, 42156664);
  assert.match(c.MODULE_BUILTIN.md5, /^[0-9a-f]{32}$/);
  assert.equal(c.buildModuleInstallScript, undefined);
});

test('app-generated relay: no shipped defaults, empty config means empty fronts', async () => {
  assert.equal(c[['DEFAULT', '_RELAYS'].join('')], undefined);
  // the old personal-account fronts must be gone from tools/ + tests/
  // (fragments joined at runtime so this test itself holds no residue)
  const banned = [
    ['pages', '.dev'].join(''),
    ['workers', '.dev'].join(''),
    ['DEFAULT', '_RELAYS ='].join(''),
  ];
  for (const f of [CLIENT, fileURLToPath(import.meta.url)]) {
    const src = readFileSync(f, 'utf8');
    for (const b of banned) assert.ok(!src.includes(b), `${f} still contains ${b}`);
  }
  // relayFronts only uses what config / pairing data carries
  assert.deepEqual(c.relayFronts({}), []);
  assert.deepEqual(c.relayFronts(null), []);
  assert.deepEqual(c.relayFronts(undefined), []);
  assert.deepEqual(c.relayFronts({ relays: [] }), []);
  assert.deepEqual(c.relayFronts({ relay: '' }), []);
  assert.deepEqual(c.relayFronts({ relay: 'not-a-url' }), []);
  // pairing data relays list wins, deduped and slash-trimmed
  assert.deepEqual(
    c.relayFronts({ relay: 'https://a.example/', relays: ['https://a.example/', 'https://b.example', 'https://a.example'] }),
    ['https://a.example', 'https://b.example']);
  // a single configured (e.g. random tunnel) relay is the only front
  assert.deepEqual(c.relayFronts({ relay: 'https://random-words.trycloudflare.com' }),
    ['https://random-words.trycloudflare.com']);
  const link = c.parseLink(JSON.stringify(LINK));
  assert.deepEqual(link.relays, ['https://relay.example.com']);
  // submitting with no relay fails with App-generated guidance
  await assert.rejects(
    c.roomSubmit({ room: 'r', clientToken: 't' }, 'pair', {}), /App 生成/);
});

test('roomSubmit rotates front on network error, same reqId', async () => {
  const seen = [];
  const realFetch = globalThis.fetch;
  globalThis.fetch = async (url, opts) => {
    seen.push({ url: String(url), body: opts?.body || '' });
    if (String(url).startsWith('https://front-a.example')) {
      throw new TypeError('fetch failed');
    }
    if (String(url).includes('/submit')) {
      return new Response(JSON.stringify({ ok: true }), { status: 202 });
    }
    return new Response(JSON.stringify({ state: 'approved' }), { status: 200 });
  };
  try {
    const r = await c.roomSubmit(
      { relay: 'https://front-a.example',
        relays: ['https://front-a.example', 'https://front-b.example'],
        room: 'room1', clientToken: 'tok' },
      'pair_status', { x: 1 }, { waitMs: 5000 });
    assert.equal(r.state, 'approved');
    const submits = seen.filter((s) => s.url.includes('/submit'));
    assert.equal(submits.length, 2);
    assert.ok(submits[0].url.startsWith('https://front-a.example'));
    assert.ok(submits[1].url.startsWith('https://front-b.example'));
    // same reqId on both fronts: relay dedupes, no double delivery
    assert.equal(JSON.parse(submits[0].body).reqId,
      JSON.parse(submits[1].body).reqId);
  } finally {
    globalThis.fetch = realFetch;
  }
});

test('relay_url_update envelope: type/params sealed and opened intact', () => {
  const built = c.buildRelayUrlUpdate([
    'https://new1.run.pinggy-free.link/', 'https://new1.free.pinggy.net',
    'https://new1.run.pinggy-free.link', 'not-a-url',
  ]);
  assert.deepEqual(built, {
    type: 'relay_url_update',
    params: { relays: ['https://new1.run.pinggy-free.link', 'https://new1.free.pinggy.net'] },
  });
  assert.throws(() => c.buildRelayUrlUpdate([]), /relay_url_update/);
  const secret = Buffer.from(SECRET_HEX, 'hex');
  const { envelope } = c.sealEnvelope(secret, client.clientId, built.type, built.params);
  const opened = c.openEnvelope(secret, envelope, { expectedClientId: client.clientId });
  assert.equal(opened.type, 'relay_url_update');
  assert.deepEqual(opened.params, built.params);
  const withMeta = c.buildRelayUrlUpdate(['https://x.tunnelmole.net'],
    { provider: 'tunnelmole', expiresAt: null, autoSwitch: true });
  assert.equal(withMeta.params.provider, 'tunnelmole');
  assert.equal(withMeta.params.autoSwitch, true);
});

test('config self-heal sync: stale relay moves to state fronts, current stays', () => {
  const state = {
    url: 'https://new1.run.pinggy-free.link',
    urls: ['https://new1.run.pinggy-free.link', 'https://new1.free.pinggy.net'],
  };
  const stale = { relay: 'https://old1.run.pinggy-free.link', relays: ['https://old1.run.pinggy-free.link'], secret: 's' };
  const next = c.syncConfigRelay(stale, state);
  assert.equal(next.relay, 'https://new1.run.pinggy-free.link');
  assert.deepEqual(next.relays, state.urls);
  assert.equal(next.secret, 's'); // pairing untouched
  const current = { relay: state.url, relays: [...state.urls] };
  assert.equal(c.syncConfigRelay(current, state), null);
  assert.equal(c.syncConfigRelay(null, state), null);
  assert.equal(c.syncConfigRelay(stale, null), null);
});

test('derived fixed fronts: deterministic, secret-bound, merged as fallback', () => {
  const cfg = { room: 'room123', clientToken: 'tok456', fixedSeed: 'seed789' };
  const a = c.derivedFronts(cfg);
  assert.equal(a.length, 2);
  assert.deepEqual(a, c.derivedFronts(cfg));
  assert.match(a[0], /^https:\/\/mb-[0-9a-f]{20}\.loca\.lt$/);
  assert.notEqual(a[0], a[1]);
  assert.deepEqual(c.derivedFronts({ room: 'room123' }), []);
  assert.deepEqual(c.derivedFronts({ fixedSeed: 'seed789' }), a);
  const merged = c.mergeFronts(['https://new.example/'], cfg);
  assert.equal(merged[0], 'https://new.example');
  assert.deepEqual(merged.slice(1), a);
  // Simulated rotation: stale config syncs to server list and
  // keeps derived fronts behind it for the next total outage.
  const stale = { ...cfg, relay: 'https://dead.example',
    relays: ['https://dead.example'], secret: 's' };
  const next = c.syncConfigRelay(stale,
    { urls: ['https://rotated.example'] });
  assert.equal(next.relay, 'https://rotated.example');
  assert.deepEqual(next.relays.slice(1), a);
  assert.equal(next.secret, 's');
});

test('reroute allowlist: only Muse domains, ports 80/443', () => {
  assert.equal(c.isRerouteHost('api.muse.ai'), true);
  assert.equal(c.isRerouteHost('hatch-api.meta.ai'), true);
  assert.equal(c.isRerouteHost('graph.facebook.com'), true);
  assert.equal(c.isRerouteHost('www.facebook.com'), true);
  assert.equal(c.isRerouteHost('hatch-api.facebook.com'), true);
  assert.equal(c.isRerouteHost('scontent.fbcdn.net'), true);
  assert.equal(c.isRerouteHost('www.meta.com'), true);
  assert.equal(c.isRerouteHost('muse.ai.evil.com'), false);
  assert.equal(c.isRerouteHost('evil-muse.ai'), false);
  assert.equal(c.rerouteTargetOk('api.muse.ai', 443), true);
  assert.equal(c.rerouteTargetOk('api.muse.ai', 22), false);
  assert.equal(c.rerouteTargetOk('example.com', 443), false);
});

test('ws frame codec: masked client frames, fragmentation, ping/close', () => {
  const parser = c.wsFrameParser();
  const mask = Buffer.from([1, 2, 3, 4]);
  const frames = parser.push(Buffer.concat([
    c.wsEncodeFrame(Buffer.from('hello'), 2, mask),
    c.wsEncodeFrame(Buffer.alloc(300, 65), 2, mask),
    c.wsEncodeFrame(Buffer.from('pi'), 9, mask),
  ]));
  assert.equal(frames.length, 3);
  assert.equal(frames[0].payload.toString(), 'hello');
  assert.equal(frames[1].payload.length, 300);
  assert.equal(frames[2].opcode, 9);
  assert.equal(c.wsAcceptKey('dGhlIHNhbXBsZSBub25jZQ=='),
    's3pPLMBiTxaQ9kYGzzhZRbK+xOo='); // RFC6455 example
});

test('applyUpgradeSync: mirrors phone mode/scopes, never downgrades', () => {
  const cfg = { mode: 'noroot', edition: 'noroot', scopes: ['status'],
    secret: 'x', room: 'r' };
  const up = c.applyUpgradeSync(cfg,
    { pairedMode: 'root', pairedScopes: ['status', 'shell_root'] });
  assert.equal(up.changed, true);
  assert.equal(up.from, 'noroot');
  assert.equal(up.to, 'root');
  assert.equal(up.cfg.mode, 'root');
  assert.deepEqual(up.cfg.scopes, ['status', 'shell_root']);
  assert.equal(up.cfg.secret, 'x'); // untouched
  const down = c.applyUpgradeSync(up.cfg, { pairedMode: 'noroot' });
  assert.equal(down.changed, false);
  assert.equal(down.cfg.mode, 'root');
  const same = c.applyUpgradeSync(up.cfg,
    { pairedMode: 'root', pairedScopes: ['status', 'shell_root'] });
  assert.equal(same.changed, false);
});


test('adb structured ops: catalog, params, help, phone op names', () => {
  assert.equal(c.ADB_COMMANDS['adb-bootstrap'], 'adb_bootstrap');
  assert.equal(c.ADB_COMMANDS['app-list'], 'app_list');
  assert.equal(c.ADB_COMMANDS['wait-text'], 'wait_text');
  assert.ok(Object.keys(c.ADB_COMMANDS).length >= 35);
  assert.deepEqual(
    c.adbParams('app-disable', { _: ['com.example.app'], mode: 'freeze', user: '0' }),
    { mode: 'freeze', user: 0, package: 'com.example.app' });
  assert.deepEqual(
    c.adbParams('settings-put', { _: ['global', 'stay_on_while_plugged_in', '3'] }),
    { namespace: 'global', key: 'stay_on_while_plugged_in', value: '3' });
  assert.deepEqual(
    c.adbParams('macro', { _: ['[{"action":"tap","x":1,"y":2}]'] }),
    { steps: [{ action: 'tap', x: 1, y: 2 }] });
  assert.deepEqual(
    c.adbParams('long-press', { _: ['100', '200', '900'] }),
    { x: 100, y: 200, ms: 900 });
  const help = runCli(['--help']);
  for (const name of ['adb-bootstrap', 'app-list', 'find-text', 'macro', 'diag'])
    assert.ok(help.stdout.includes(name), `help missing ${name}`);
  const phone = readFileSync(new URL(
    '../app/src/com/musebridge/noroot/AdbOps.java', import.meta.url), 'utf8')
    + readFileSync(new URL(
    '../app/src/com/musebridge/noroot/ShizukuHelper.java', import.meta.url), 'utf8');
  for (const op of Object.values(c.ADB_COMMANDS))
    assert.ok(phone.includes(`"${op}"`), `phone missing op ${op}`);
  assert.equal(c.ADB_COMMANDS['vd-create'], 'vd_create');
  assert.equal(c.ADB_COMMANDS['ui-auto-tree'], 'ui_auto_tree');
  assert.equal(c.ADB_COMMANDS['helper-status'], 'user_service_status');
  assert.deepEqual(
    c.adbParams('ui-auto-tap', { _: ['100', '200'] }),
    { x: 100, y: 200 });
  assert.deepEqual(
    c.adbParams('vd-launch', { _: ['com.example.app'] }),
    { package: 'com.example.app' });
  for (const name of ['vd-create', 'ui-auto-tree', 'helper-status'])
    assert.ok(help.stdout.includes(name), `help missing ${name}`);
});
