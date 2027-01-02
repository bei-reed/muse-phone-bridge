# Source layout (v1.9.51)

- `app/` — Android app source (Java, no Gradle; built by `build.sh` (full) / `build-lite.sh` (no-root edition) with aapt2/javac/d8).
- `tools/muse_client.mjs` — Muse-side client (Node >= 18, zero dependencies).
- `skill/`, `docs/` — pairing/protocol documents shipped in the app dist bundle.
- `relay/deploy_own_cf.mjs` — optional self-hosted Cloudflare relay deployer (your own account).
- `tests/` — client tests: `node --test tests/test_client.mjs`.

Not in this repository: signing keystore/password (supply via
`MUSE_BRIDGE_KS_PASS` env), the built-in root bridge module zip
(`MUSE_BRIDGE_MODULE_ZIP`), third-party jars in `libs/`
(shizuku-api, zxing — see `libs/SHIZUKU-NOTICE.md` / `libs/ZXING-LICENSE`),
and donate QR images. Release APKs are on the Releases page.
