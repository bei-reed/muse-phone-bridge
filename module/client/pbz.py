#!/usr/bin/env python3
"""phonebridge zerorelay VM-side client (calendar carrier, no third party).

Downlink: this tool encodes a Command dict into PBZR1 calendar-event
shards and prints the events_json array on stdout; the agent passes it
verbatim to device calendar.events.create. Uplink: the daemon writes
result shards as calendar events; the agent reads them back with
calendar.search (browse the 2035-01-01 slot window, no fuzzy query)
and saves the result text/JSON to a file; `decode` reassembles it.

This tool never talks to the device itself and never prints the secret.

Wire format (per logical message, same as prototype-zerorelay):
  plaintext JSON (Command {id,ts,op,confirm,args} / Result schema)
    -> gzip if it shrinks (flag byte 'G', else 'P' + raw)
    -> AES-256-GCM, key = SHA256(secret || "enc-zr1")
       (domain-separated from the git transport's "enc")
    -> wire = flag(1B) || nonce(12B) || ciphertext+tag
    -> base64url without padding, split into SHARD_CHARS chunks
  Each chunk = one all-day calendar event at the 2035-01-01 slot:
    title       = "PBZR1-<C|R>-<mid12hex>-<idx:03d>"  C=cmd, R=result
    description = "PBZR1 <C|R> <mid> <idx>/<n> <sha8>\\n<chunk>"
    sha8 = first 8 hex of SHA256(whole base64url string)

Usage (python3 with cryptography installed):
  .venv/bin/python pbz.py cmd ping
  .venv/bin/python pbz.py cmd exec '{"cmd":"id"}' [--confirm]
  .venv/bin/python pbz.py cmd vd_macro @steps.json   # args from file
  .venv/bin/python pbz.py cmd seq - < steps.json     # args from stdin
  .venv/bin/python pbz.py decode search-result.txt [--mid MID]
                                                 [--expect-id CMD_ID]
  .venv/bin/python pbz.py selftest

cmd:    stdout = events_json array only (feed to calendar.events.create);
        stderr = "mid=... id=... shards=..." for matching the result.
        A retry must resend the SAME events_json (same mid); never
        re-encode the same logical command under a fresh mid.
decode: stdout = Result JSON only. Exit 2 = no/incomplete shards yet
        (keep polling calendar.search), exit 3 = complete but corrupt
        (sha/GCM mismatch: tampering or truncation, do not retry as
        incomplete), exit 4 = several complete results in the file
        and no --mid given to choose between them.
"""
import argparse
import base64
import gzip
import hashlib
import json
import os
import re
import sys
import time
import uuid

from cryptography.exceptions import InvalidTag
from cryptography.hazmat.primitives.ciphers.aead import AESGCM

HERE = os.path.dirname(os.path.abspath(__file__))
SHARD_CHARS = 8000          # conservative until description-capacity probe
SLOT_DATE = "2035-01-01"    # far-future all-day slot, browse-window read
TITLE_RE = re.compile(r"^PBZR1-([CR])-([0-9a-f]{12})-(\d{3})$")
DESC_RE = re.compile(
    r"^PBZR1 ([CR]) ([0-9a-f]{12}) (\d+)/(\d+) ([0-9a-f]{8})\n"
    r"([A-Za-z0-9_-]*)(?: t=(\d+))?$", re.S)
# Same header embedded in free text / JSON-escaped text (search dumps):
# separator may be a real newline, a literal \n, or whitespace.
DESC_TEXT_RE = re.compile(
    r"PBZR1 ([CR]) ([0-9a-f]{12}) (\d+)/(\d+) ([0-9a-f]{8})"
    r"(?:\\n|\n|\s)+([A-Za-z0-9_-]+)")


class IncompleteShards(Exception):
    """Shard set not whole yet: poll again / resend same events_json."""
    def __init__(self, mid, have, total):
        super().__init__(
            f"incomplete shards mid={mid} have={have}/{total}")
        self.mid, self.have, self.total = mid, have, total


class CorruptShards(ValueError):
    """Complete shard set failed sha/GCM checks: never execute."""


class AmbiguousShards(Exception):
    def __init__(self, mids):
        super().__init__(
            "multiple complete results, pick one with --mid: "
            + ", ".join(mids))
        self.mids = mids


def client_config() -> dict:
    """Muse-side client config: $PB_CLIENT_CONFIG, else
    phonebridge-client.json next to this file, else
    ~/.config/phonebridge/client.json. Fields: secret_hex,
    cf_url, cf_key, direct_host, direct_port, direct_token,
    calendar. No personal values ship in the package."""
    path = client_config_path()
    if path:
        try:
            with open(path) as f:
                cfg = json.load(f)
        except Exception as e:
            raise RuntimeError(
                f"bad client config JSON in {path}: {e}") from e
        if not isinstance(cfg, dict):
            raise RuntimeError(
                f"bad client config in {path}: expected JSON object")
        return cfg
    return {}


def client_config_path():
    for path in (os.environ.get("PB_CLIENT_CONFIG"),
                 os.path.join(HERE, "phonebridge-client.json"),
                 os.path.expanduser("~/.config/phonebridge/client.json")):
        if path and os.path.isfile(path):
            return path
    return None


def load_secret() -> bytes:
    """Shared secret: $PB_SECRET_HEX, else client config
    secret_hex. Get it from the phone via pb-configure.sh
    pairing."""
    env = os.environ.get("PB_SECRET_HEX")
    if env:
        return bytes.fromhex(env.strip())
    cfg = client_config()
    if cfg.get("secret_hex"):
        return bytes.fromhex(str(cfg["secret_hex"]).strip())
    raise RuntimeError(
        "no secret configured: set PB_SECRET_HEX or secret_hex in "
        "phonebridge-client.json (see README-CONFIGURE.md)")


def derive_key(secret: bytes) -> bytes:
    return hashlib.sha256(secret + b"enc-zr1").digest()


def encode_message(obj: dict, secret: bytes, direction: str,
                   mid: str = None, shard_chars: int = SHARD_CHARS) -> list:
    """dict -> list of calendar-event dicts ready for events_json."""
    if direction not in ("C", "R"):
        raise ValueError(f"direction must be C or R, got {direction!r}")
    mid = mid or uuid.uuid4().hex[:12]
    if not re.fullmatch(r"[0-9a-f]{12}", mid):
        raise ValueError(f"mid must be 12 lowercase hex chars, got {mid!r}")
    plain = json.dumps(obj, separators=(",", ":")).encode()
    gz = gzip.compress(plain, 9, mtime=0)
    if len(gz) < len(plain):
        flag, body = b"G", gz
    else:
        flag, body = b"P", plain
    nonce = os.urandom(12)
    ct = AESGCM(derive_key(secret)).encrypt(nonce, body, None)
    wire = flag + nonce + ct
    b64 = base64.urlsafe_b64encode(wire).decode().rstrip("=")
    sha8 = hashlib.sha256(b64.encode()).hexdigest()[:8]
    chunks = [b64[i:i + shard_chars]
              for i in range(0, len(b64), shard_chars)] or [""]
    return [{
        "title": f"PBZR1-{direction}-{mid}-{idx:03d}",
        "start_time": f"{SLOT_DATE}T00:00:00Z",
        "all_day": True,
        "description": (f"PBZR1 {direction} {mid} {idx}/{len(chunks)} "
                        f"{sha8}\n{chunk} t={int(time.time())}"),
        # no reminder_minutes: transport events must never alert
    } for idx, chunk in enumerate(chunks)]


def _collect(events: list, direction: str) -> dict:
    """Group shards by mid: {mid: {total, sha8, shards{idx: chunk}}}.

    Raises CorruptShards if one mid carries conflicting totals/sha8 or
    two different chunks for the same index (mixed or tampered set).
    Identical duplicate shards (resend, or JSON + text extraction of
    the same event) collapse silently.
    """
    groups = {}
    for ev in events:
        if not isinstance(ev, dict):
            continue
        desc = ev.get("description") or ev.get("notes") or ""
        if not isinstance(desc, str):
            continue
        d = DESC_RE.match(desc.strip())
        if not d:
            continue
        if d.group(1) != direction:
            continue
        # If a title is present it must agree with the description;
        # a mismatch means a mangled/foreign event, not our shard.
        title = ev.get("title") or ""
        t = TITLE_RE.match(title) if isinstance(title, str) else None
        if title and (not t or t.group(1) != direction
                      or t.group(2) != d.group(2)
                      or int(t.group(3)) != int(d.group(3))):
            continue
        mid, idx, total, sha8, chunk = (d.group(2), int(d.group(3)),
                                        int(d.group(4)), d.group(5),
                                        d.group(6))
        if total <= 0 or idx >= total:
            raise CorruptShards(
                f"shard index {idx}/{total} out of range mid={mid}")
        g = groups.setdefault(mid, {"total": total, "sha8": sha8,
                                    "shards": {}})
        if g["total"] != total or g["sha8"] != sha8:
            raise CorruptShards(
                f"mixed shard sets for mid={mid} "
                f"(total/sha8 conflict: re-encoded resend?)")
        prev = g["shards"].get(idx)
        if prev is not None and prev != chunk:
            raise CorruptShards(
                f"conflicting chunk for shard {idx} mid={mid}")
        g["shards"][idx] = chunk
    return groups


def _decode_group(mid: str, g: dict, secret: bytes) -> dict:
    b64 = "".join(g["shards"][i] for i in range(g["total"]))
    if hashlib.sha256(b64.encode()).hexdigest()[:8] != g["sha8"]:
        raise CorruptShards(
            f"shard sha mismatch mid={mid} (truncated description?)")
    try:
        wire = base64.urlsafe_b64decode(b64 + "=" * (-len(b64) % 4))
    except Exception as e:
        raise CorruptShards(f"base64url decode failed mid={mid}: {e}")
    if len(wire) < 1 + 12 + 16:
        raise CorruptShards(f"wire too short mid={mid}: {len(wire)}B")
    flag, nonce, ct = wire[:1], wire[1:13], wire[13:]
    if flag not in (b"G", b"P"):
        raise CorruptShards(f"bad flag byte {flag!r} mid={mid}")
    try:
        body = AESGCM(derive_key(secret)).decrypt(nonce, ct, None)
    except InvalidTag:
        raise CorruptShards(
            f"GCM verification failed mid={mid} "
            "(tampered shard or wrong secret)")
    try:
        plain = gzip.decompress(body) if flag == b"G" else body
        return json.loads(plain)
    except Exception as e:
        raise CorruptShards(f"payload decode failed mid={mid}: {e}")


def decode_events(events: list, secret: bytes, direction: str = "R",
                  mid: str = None) -> dict:
    """Reassemble one message from calendar events.

    With mid=None: decode the single complete set if exactly one is
    complete; raise AmbiguousShards if several are, IncompleteShards
    if none is (reporting the fullest partial set).
    """
    groups = _collect(events, direction)
    if mid is not None:
        g = groups.get(mid)
        if g is None:
            raise IncompleteShards(mid, 0, 0)
        if len(g["shards"]) < g["total"]:
            raise IncompleteShards(mid, len(g["shards"]), g["total"])
        return _decode_group(mid, g, secret)
    complete = [m for m, g in groups.items()
                if len(g["shards"]) >= g["total"]]
    if len(complete) > 1:
        raise AmbiguousShards(sorted(complete))
    if len(complete) == 1:
        return _decode_group(complete[0], groups[complete[0]], secret)
    if groups:
        m = max(groups, key=lambda k: len(groups[k]["shards"]))
        raise IncompleteShards(m, len(groups[m]["shards"]),
                               groups[m]["total"])
    raise IncompleteShards("-", 0, 0)


def extract_events(text: str) -> list:
    """Pull PBZR1 shard events out of calendar.search output.

    Accepts: a JSON document (object/array, events nested anywhere,
    description under 'description' or 'notes'), JSON-escaped text,
    or a plain-text dump. Extraction is by the PBZR1 description
    header, so unrelated user events in the window are ignored and
    the same shard seen twice (JSON walk + text scan) dedups later.
    """
    events = []

    def walk(node):
        if isinstance(node, dict):
            desc = node.get("description") or node.get("notes")
            if isinstance(desc, str) and DESC_RE.match(desc.strip()):
                events.append({"title": node.get("title", ""),
                               "description": desc})
            for v in node.values():
                walk(v)
        elif isinstance(node, list):
            for v in node:
                walk(v)
        elif isinstance(node, str):
            scan(node)

    def scan(s):
        for m in DESC_TEXT_RE.finditer(s):
            direction, mid, idx, total, sha8, chunk = m.groups()
            events.append({
                "title": f"PBZR1-{direction}-{mid}-{int(idx):03d}",
                "description": (f"PBZR1 {direction} {mid} "
                                f"{idx}/{total} {sha8}\n{chunk}"),
            })

    stripped = text.strip()
    parsed = None
    if stripped[:1] in ("{", "["):
        try:
            parsed = json.loads(stripped)
        except ValueError:
            parsed = None
    if parsed is not None:
        walk(parsed)
    # Always also scan the raw text: covers non-JSON dumps and JSON
    # the strict parse rejected (truncated tool output etc.).
    scan(text)
    return events


# ---------- CLI ----------

def _read_args_arg(raw):
    """cmd args: JSON object string, @file, '-' for stdin, or None."""
    if raw is None:
        return {}
    if raw == "-":
        raw = sys.stdin.read()
    elif raw.startswith("@"):
        with open(raw[1:]) as f:
            raw = f.read()
    args = json.loads(raw)
    if not isinstance(args, dict):
        raise SystemExit("cmd args must be a JSON object")
    return args


def cmd_encode(op, raw_args, confirm, mid=None, cmd_id=None, ts=None, quiet=False):
    # cmd_id/ts: CF->calendar fallback re-issues the SAME logical
    # command (pbc.py exit 3 prints both). Shared exec-core dedup makes
    # this at-most-once across transports; a fresh id would re-execute.
    command = {
        "id": cmd_id or uuid.uuid4().hex,
        "ts": int(ts) if ts is not None else int(time.time()),
        "op": op,
        "confirm": bool(confirm),
        "args": _read_args_arg(raw_args),
    }
    events = encode_message(command, load_secret(), "C", mid=mid)
    used_mid = TITLE_RE.match(events[0]["title"]).group(2)
    if not quiet:
        print(f"mid={used_mid} id={command['id']} op={op} "
              f"confirm={bool(confirm)} shards={len(events)}",
              file=sys.stderr)
        print(json.dumps(events, separators=(",", ":")))
    return events, used_mid, command["id"], command["ts"]


def cmd_decode(path, mid=None, expect_id=None):
    text = sys.stdin.read() if path == "-" else open(path).read()
    events = extract_events(text)
    try:
        result = decode_events(events, load_secret(), "R", mid=mid)
    except IncompleteShards as e:
        print(f"incomplete: {e} (keep polling calendar.search)",
              file=sys.stderr)
        return 2
    except AmbiguousShards as e:
        print(str(e), file=sys.stderr)
        return 4
    except CorruptShards as e:
        print(f"corrupt: {e}", file=sys.stderr)
        return 3
    if expect_id and result.get("id") != expect_id:
        print(f"result id {result.get('id')!r} != expected "
              f"{expect_id!r} (stale result?)", file=sys.stderr)
        return 5
    print(json.dumps(result, ensure_ascii=False))
    return 0


def selftest():
    secret = os.urandom(32)   # synthetic; never touch the real secret
    cases = [
        ("ping", {"id": uuid.uuid4().hex, "ts": int(time.time()),
                  "op": "ping", "confirm": False, "args": {}}),
        ("macro30", {"id": uuid.uuid4().hex, "ts": int(time.time()),
                     "op": "vd_macro", "confirm": True,
                     "args": {"steps": [
                         {"op": "tap", "args": {"x": 100 + i, "y": 200},
                          "delay_ms": 300} for i in range(30)],
                         "final_vd_shot": True}}),
        ("ui_xml_result", {"id": "x", "ok": True, "kind": "text",
                           "out": "<hierarchy>" + '<node text="设置" '
                           'bounds="[0,0][100,50]"/>' * 400
                           + "</hierarchy>"}),
        ("thumb_b64_result", {"id": "y", "ok": True, "kind": "binary",
                              "data": base64.b64encode(
                                  os.urandom(28 * 1024)).decode()}),
        ("exec_out_60k", {"id": "z", "ok": True, "kind": "text",
                          "out": "line of output\n" * 4000}),
    ]
    import random
    for name, obj in cases:
        for direction in ("C", "R"):
            evs = encode_message(obj, secret, direction)
            assert all(TITLE_RE.match(e["title"]) for e in evs)
            assert all(e["all_day"] and
                       e["start_time"] == f"{SLOT_DATE}T00:00:00Z" and
                       "reminder_minutes" not in e for e in evs)
            feed = evs[:] + [evs[0]] + [
                {"title": "宝宝疫苗", "description": "带接种本"}]
            random.shuffle(feed)
            assert decode_events(feed, secret, direction) == obj, name
            # opposite direction must not pick these up
            try:
                decode_events(evs, secret,
                              "R" if direction == "C" else "C")
                raise AssertionError(f"{name}: direction leak")
            except IncompleteShards:
                pass
            if len(evs) > 1:
                try:
                    decode_events(evs[:-1], secret, direction)
                    raise AssertionError(f"{name}: incomplete accepted")
                except IncompleteShards:
                    pass
        print(f"{name:18s} shards={len(evs)} roundtrip C+R OK")

    # forced multi-shard with tiny shard size + notes-field variant
    obj = cases[1][1]
    evs = encode_message(obj, secret, "R", shard_chars=64)
    assert len(evs) > 3
    notes_feed = [{"title": e["title"], "notes": e["description"]}
                  for e in reversed(evs)]
    assert decode_events(notes_feed, secret, "R") == obj
    print(f"{'tiny_shards':18s} shards={len(evs)} notes-field OK")

    # extraction: JSON search-result shape, plain text, escaped text
    evs = encode_message(cases[2][1], secret, "R")
    as_json = json.dumps({"events": evs + [
        {"title": "家人聚餐", "description": "PBZR1 不是分片"}]})
    assert decode_events(extract_events(as_json), secret) == cases[2][1]
    as_text = "\n---\n".join(
        f"title: {e['title']}\nnotes: {e['description']}" for e in evs)
    assert decode_events(extract_events(as_text), secret) == cases[2][1]
    as_escaped = json.dumps(as_text)          # \n literal, quoted
    assert decode_events(extract_events(as_escaped),
                         secret) == cases[2][1]
    print(f"{'extract':18s} json/text/escaped OK")

    # two complete results -> ambiguous until --mid picks one
    a = encode_message({"id": "a", "ok": True}, secret, "R")
    b = encode_message({"id": "b", "ok": True}, secret, "R")
    try:
        decode_events(a + b, secret)
        raise AssertionError("ambiguity not detected")
    except AmbiguousShards:
        pass
    mid_b = TITLE_RE.match(b[0]["title"]).group(2)
    assert decode_events(a + b, secret, mid=mid_b)["id"] == "b"
    print(f"{'ambiguous':18s} detected + --mid select OK")

    # tamper: flip one chunk char -> corrupt, never a result
    evs = encode_message(cases[0][1], secret, "R")
    d = evs[0]["description"]
    ci = d.index("\n") + 1  # first chunk char (last chars are t=<epoch>)
    bad = [dict(evs[0], description=d[:ci] +
                ("A" if d[ci] != "A" else "B") + d[ci + 1:])]
    try:
        decode_events(bad, secret)
        raise AssertionError("tamper not detected")
    except CorruptShards:
        print(f"{'tamper_chunk':18s} rejected OK")
    # tamper: rewrite header sha8 -> corrupt
    bad = [dict(evs[0], description=re.sub(
        r" [0-9a-f]{8}\n", " 00000000\n", d))]
    try:
        decode_events(bad, secret)
        raise AssertionError("sha tamper not detected")
    except CorruptShards:
        print(f"{'tamper_sha8':18s} rejected OK")
    # wrong secret -> GCM rejects
    try:
        decode_events(evs, os.urandom(32))
        raise AssertionError("wrong secret accepted")
    except CorruptShards:
        print(f"{'wrong_secret':18s} rejected OK")
    # no shards at all -> incomplete, not corrupt
    try:
        decode_events([{"title": "x", "description": "y"}], secret)
        raise AssertionError("empty accepted")
    except IncompleteShards:
        print(f"{'no_shards':18s} incomplete OK")
    print("selftest PASS")


def main(argv=None):
    ap = argparse.ArgumentParser(
        description="phonebridge zerorelay calendar-carrier client")
    sub = ap.add_subparsers(dest="sub", required=True)

    p_cmd = sub.add_parser(
        "cmd", help="encode a command -> events_json on stdout")
    p_cmd.add_argument("op")
    p_cmd.add_argument("args", nargs="?", default=None,
                       help="JSON object, @file, or - for stdin")
    p_cmd.add_argument("--confirm", action="store_true",
                       help="mark command confirmed (write ops)")
    p_cmd.add_argument("--mid", default=None,
                       help="force mid (12 hex); resends must reuse "
                            "the same events_json instead")
    p_cmd.add_argument("--cmd-id", default=None,
                       help="reuse a command id (CF 504 fallback; "
                            "daemon dedups across transports)")
    p_cmd.add_argument("--ts", type=int, default=None,
                       help="reuse the original command ts with --cmd-id")

    p_dec = sub.add_parser(
        "decode", help="calendar.search output file -> Result JSON")
    p_dec.add_argument("file", help="search result text/JSON, or -")
    p_dec.add_argument("--mid", default=None)
    p_dec.add_argument("--expect-id", default=None,
                       help="fail unless Result id matches cmd id")

    sub.add_parser("selftest", help="codec roundtrip + tamper tests")

    a = ap.parse_args(argv)
    if a.sub == "cmd":
        cmd_encode(a.op, a.args, a.confirm, mid=a.mid,
                   cmd_id=a.cmd_id, ts=a.ts)
        return 0
    if a.sub == "decode":
        return cmd_decode(a.file, mid=a.mid, expect_id=a.expect_id)
    selftest()
    return 0


if __name__ == "__main__":
    sys.exit(main())
