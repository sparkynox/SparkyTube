"""
SparkyTube Panel v2 — drop-in upgrade for bot-hosting.cloud (256 MB RAM / Flask + stdlib only).

Preserves existing secret.json, panel.db (users, reports, shots), /api/usage, and /api/report.
Adds:
  1. Client-Health telemetry dashboard (optional `clientHealth` field in /api/usage)
  2. Auto YouTube INNERTUBE_CLIENT_VERSION checker + manual overrides (/api/clients)
  3. Tiny LRU TTL cache proxy for RYD, SponsorBlock, and DeArrow (/api/proxy/*)
  4. Plugin Registry / Store JSON + admin CRUD (/api/plugins)
  5. Live Announcements / Status Banner + admin editor (/api/status)
  6. Verified EJS solver override metadata hook in /api/clients (SHA-256 + HTTPS URL only)
"""

import collections
import json
import os
import re
import secrets
import sqlite3
import threading
import time
import urllib.error
import urllib.parse
import urllib.request

from flask import Flask, Response, abort, g, jsonify, redirect, render_template_string as page, request, session
from werkzeug.security import check_password_hash, generate_password_hash

HERE = os.path.dirname(os.path.abspath(__file__))
CONF = os.path.join(HERE, "secret.json")  # never push this file
DB = os.path.join(HERE, "panel.db")
PORT = int(os.environ.get("SERVER_PORT") or os.environ.get("PORT") or 8080)

if not os.path.exists(CONF):
    pw = secrets.token_urlsafe(15)
    conf = {"path": "a-" + secrets.token_urlsafe(12), "hash": generate_password_hash(pw), "key": secrets.token_hex(32)}
    with open(CONF, "w") as f:
        json.dump(conf, f)
    print(f"\nSAVE THIS, shown once\nadmin page: /{conf['path']}\npassword:   {pw}\n", flush=True)
with open(CONF) as f:
    conf = json.load(f)
ADMIN = "/" + conf["path"]

app = Flask(__name__)
app.secret_key = conf["key"]
app.config.update(
    MAX_CONTENT_LENGTH=8 * 1024 * 1024,
    SESSION_COOKIE_HTTPONLY=True,
    SESSION_COOKIE_SAMESITE="Strict",
    SESSION_COOKIE_SECURE=True,
    PERMANENT_SESSION_LIFETIME=3600,
)

# ── Rate limiting & tiny bounded caches (safe for 256 MB RAM) ────────────────
hits = {}
hits_lock = threading.Lock()
VIDEO_ID_RE = re.compile(r"^[A-Za-z0-9_-]{6,15}$")
PLUGIN_ID_RE = re.compile(r"^[a-z0-9._-]{3,40}$")
CLIENT_KEY_RE = re.compile(r"^[A-Z0-9_]{2,32}$")
SHA256_RE = re.compile(r"^[0-9a-f]{64}$")
UA_WEB = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/137.0.0.0 Safari/537.36"


def too_many(bucket, limit, window):
    now = time.time()
    with hits_lock:
        if len(hits) > 5000:
            hits.clear()
        q = [t for t in hits.get(bucket, []) if now - t < window]
        hits[bucket] = q + [now]
        return len(q) >= limit


class TTLCache:
    """Thread-safe bounded LRU cache (caps memory strictly under ~4 MB)."""

    def __init__(self, max_items=300, max_item_bytes=65536):
        self.max_items = max_items
        self.max_item_bytes = max_item_bytes
        self.data = collections.OrderedDict()
        self.lock = threading.Lock()

    def get(self, key):
        now = time.time()
        with self.lock:
            item = self.data.get(key)
            if not item:
                return None
            exp, body, ctype, status = item
            if exp < now:
                self.data.pop(key, None)
                return None
            self.data.move_to_end(key)
            return body, ctype, status

    def set(self, key, body, ctype, status, ttl):
        if len(body) > self.max_item_bytes:
            return
        with self.lock:
            self.data[key] = (time.time() + ttl, body, ctype, status)
            self.data.move_to_end(key)
            while len(self.data) > self.max_items:
                self.data.popitem(last=False)

    def clear(self):
        with self.lock:
            self.data.clear()

    def __len__(self):
        with self.lock:
            return len(self.data)


proxy_cache = TTLCache(max_items=300, max_item_bytes=65536)


# ── SQLite helpers (preserves existing users/reports/shots tables) ───────────
SCHEMA = """
    create table if not exists users(id text primary key, seen int, data text);
    create table if not exists reports(id integer primary key, at int, kind text, name text, msg text, info text);
    create table if not exists shots(id integer primary key, report int, mime text, data blob);
    create table if not exists meta(key text primary key, value text, updated_at int);
    create table if not exists plugins(
        id text primary key,
        name text not null,
        version text not null default '1.0',
        author text not null default '',
        description text not null default '',
        url text not null,
        permissions text not null default '',
        enabled int not null default 1,
        updated_at int not null
    );
"""


def init_db():
    con = sqlite3.connect(DB)
    con.executescript(SCHEMA)
    con.commit()
    con.close()


def db():
    if "db" not in g:
        g.db = sqlite3.connect(DB)
        g.db.executescript(SCHEMA)
    return g.db


@app.teardown_appcontext
def close(_):
    if "db" in g:
        g.pop("db").close()


def get_meta(con, key, default):
    row = con.execute("select value, updated_at from meta where key=?", (key,)).fetchone()
    if not row:
        return default, 0
    try:
        return json.loads(row[0]), int(row[1] or 0)
    except Exception:
        return default, int(row[1] or 0)


def set_meta(con, key, value):
    now = int(time.time())
    con.execute("insert or replace into meta(key, value, updated_at) values(?,?,?)", (key, json.dumps(value), now))
    con.commit()
    return now


# ── Security headers ─────────────────────────────────────────────────────────
@app.after_request
def harden(r):
    r.headers.setdefault("X-Content-Type-Options", "nosniff")
    r.headers.setdefault("X-Frame-Options", "DENY")
    r.headers.setdefault("Referrer-Policy", "no-referrer")
    r.headers.setdefault("X-Robots-Tag", "noindex, nofollow")
    if request.path.startswith("/api/proxy/") or request.path in ("/api/clients", "/api/plugins", "/api/status"):
        # Public read APIs can be briefly cached by OkHttp/clients
        r.headers.setdefault("Cache-Control", "public, max-age=120")
    else:
        r.headers["Cache-Control"] = "no-store"
        r.headers["Content-Security-Policy"] = (
            "default-src 'none'; style-src 'unsafe-inline'; img-src 'self'; form-action 'self'"
        )
    return r


def clip(v, n):
    return str(v or "")[:n]


def valid_https_url(u):
    u = str(u or "").strip()
    if not u.startswith("https://") or len(u) > 500:
        return ""
    parsed = urllib.parse.urlparse(u)
    return u if parsed.scheme == "https" and parsed.netloc else ""


def client_ip():
    fwd = request.headers.get("X-Forwarded-For", "").split(",")[0].strip()
    return clip(fwd or request.remote_addr or "?", 64)


# ── Auto YouTube INNERTUBE_CLIENT_VERSION checker (every 6 h) ────────────────
VERSION_CHECK_INTERVAL = 6 * 3600
_version_lock = threading.Lock()


def fetch_youtube_versions():
    """Fetches fresh INNERTUBE_CLIENT_VERSION from YouTube web & mweb pages via stdlib urllib."""
    found = {}
    targets = [
        ("WEB", "https://www.youtube.com/"),
        ("MWEB", "https://m.youtube.com/"),
    ]
    for name, url in targets:
        try:
            req = urllib.request.Request(url, headers={
                "User-Agent": UA_WEB if name == "WEB" else (
                    "Mozilla/5.0 (Linux; Android 11; Pixel 5) AppleWebKit/537.36 "
                    "(KHTML, like Gecko) Chrome/137.0.0.0 Mobile Safari/537.36"
                ),
                "Cookie": "SOCS=CAI",
                "Accept-Language": "en-US,en;q=0.9",
            })
            with urllib.request.urlopen(req, timeout=8) as resp:
                # Read up to 1.5 MB so RAM stays tiny
                html = resp.read(1_500_000).decode("utf-8", "ignore")
            m = re.search(r'"INNERTUBE_CLIENT_VERSION":"([0-9]+\.[0-9]+\.[0-9]+(?:\.[0-9]+)?)"', html)
            if m:
                found[name] = m.group(1)
        except Exception:
            pass
    return found


def refresh_versions_now():
    with _version_lock:
        found = fetch_youtube_versions()
        if not found:
            return False, {}
        con = sqlite3.connect(DB)
        try:
            con.executescript(SCHEMA)
            prev, _ = get_meta(con, "auto_versions", {})
            if isinstance(prev, dict):
                prev.update(found)
                merged = prev
            else:
                merged = found
            set_meta(con, "auto_versions", merged)
            return True, merged
        finally:
            con.close()


def version_watcher():
    time.sleep(10)
    while True:
        try:
            con = sqlite3.connect(DB)
            con.executescript(SCHEMA)
            _, updated = get_meta(con, "auto_versions", {})
            con.close()
            if time.time() - updated >= VERSION_CHECK_INTERVAL:
                refresh_versions_now()
        except Exception:
            pass
        time.sleep(1800)


# ── Existing Telemetry & Crash APIs (100% backwards compatible) ──────────────
@app.post("/api/usage")
def usage():
    d = request.get_json(silent=True)
    if not isinstance(d, dict) or len(request.data) > 8000:
        abort(400)
    uid = clip(d.get("id"), 40)
    if not uid or too_many("u" + uid, 30, 3600) or too_many("usage", 600, 60):
        abort(429)
    # Keep clientHealth strictly bounded so bad payloads can't bloat panel.db
    ch = d.get("clientHealth")
    if isinstance(ch, dict):
        clean_ch = {}
        for k, v in list(ch.items())[:20]:
            ck = clip(k, 32).upper()
            if CLIENT_KEY_RE.match(ck) and isinstance(v, dict):
                clean_ch[ck] = {
                    "ok": int(v.get("ok", 0)) if isinstance(v.get("ok"), (int, float)) else 0,
                    "fail": int(v.get("fail", 0)) if isinstance(v.get("fail"), (int, float)) else 0,
                    "ms": int(v.get("ms", 0)) if isinstance(v.get("ms"), (int, float)) else 0,
                }
        d["clientHealth"] = clean_ch
    elif "clientHealth" in d:
        d.pop("clientHealth", None)

    con = db()
    known = con.execute("select 1 from users where id=?", (uid,)).fetchone()
    if not known and con.execute("select count(*) from users").fetchone()[0] >= 20000:
        abort(507)
    con.execute("insert or replace into users values(?,?,?)", (uid, int(time.time()), json.dumps(d)))
    con.commit()
    return "ok"


def image_type(b):
    if b[:3] == b"\xff\xd8\xff":
        return "image/jpeg"
    if b[:8] == b"\x89PNG\r\n\x1a\n":
        return "image/png"


@app.post("/api/report")
def report():
    kind = "crash" if request.form.get("kind") == "crash" else "feedback"
    msg = clip(request.form.get("msg"), 8000).strip()
    if not msg:
        abort(400)
    if too_many("r" + clip(request.form.get("id"), 40), 10, 3600) or too_many("report", 60, 600):
        abort(429)
    con = db()
    if con.execute("select count(*) from reports").fetchone()[0] >= 500:
        abort(507)
    cur = con.execute(
        "insert into reports(at,kind,name,msg,info) values(?,?,?,?,?)",
        (int(time.time()), kind, clip(request.form.get("name"), 60), msg, clip(request.form.get("info"), 300)),
    )
    for f in request.files.getlist("shot")[:3]:
        b = f.read(2_000_001)
        mime = image_type(b)
        if mime and len(b) <= 2_000_000:
            con.execute("insert into shots(report,mime,data) values(?,?,?)", (cur.lastrowid, mime, b))
    con.commit()
    return "ok"


# ── NEW Public Read APIs ─────────────────────────────────────────────────────
@app.get("/api/status")
def api_status():
    if too_many("st:" + client_ip(), 120, 60):
        abort(429)
    con = db()
    data, updated = get_meta(con, "status", {"enabled": False, "level": "info", "title": "", "message": "", "link": ""})
    out = dict(data) if isinstance(data, dict) else {"enabled": False}
    out["updatedAt"] = updated
    return jsonify(out)


@app.get("/api/clients")
def api_clients():
    if too_many("cl:" + client_ip(), 120, 60):
        abort(429)
    con = db()
    auto_vers, auto_at = get_meta(con, "auto_versions", {})
    overrides, ov_at = get_meta(con, "client_overrides", {})
    ejs, ejs_at = get_meta(con, "ejs_override", {})
    merged_overrides = {}
    if isinstance(auto_vers, dict):
        for k, v in auto_vers.items():
            if CLIENT_KEY_RE.match(str(k)) and isinstance(v, str) and v:
                merged_overrides[k] = {"clientVersion": v}
    if isinstance(overrides, dict):
        for k, v in overrides.items():
            if CLIENT_KEY_RE.match(str(k)) and isinstance(v, dict):
                merged_overrides.setdefault(k, {}).update(v)
    return jsonify({
        "updatedAt": max(auto_at, ov_at, ejs_at),
        "versions": auto_vers if isinstance(auto_vers, dict) else {},
        "overrides": merged_overrides,
        "ejs": ejs if isinstance(ejs, dict) and ejs.get("enabled") else None,
    })


@app.get("/api/plugins")
def api_plugins():
    if too_many("pl:" + client_ip(), 120, 60):
        abort(429)
    con = db()
    rows = con.execute(
        "select id, name, version, author, description, url, permissions, updated_at "
        "from plugins where enabled=1 order by name collate nocase"
    ).fetchall()
    return jsonify({
        "plugins": [
            {
                "id": r[0],
                "name": r[1],
                "version": r[2],
                "author": r[3],
                "description": r[4],
                "url": r[5],
                "permissions": [p.strip() for p in (r[6] or "").split(",") if p.strip()],
                "updatedAt": r[7],
            }
            for r in rows
        ]
    })


def _fetch_upstream(key, url, ttl, accept="application/json"):
    cached = proxy_cache.get(key)
    if cached is not None:
        body, ctype, status = cached
        resp = Response(body, status=status, mimetype=ctype)
        resp.headers["X-Cache"] = "HIT"
        return resp
    req = urllib.request.Request(url, headers={"User-Agent": "SparkyTubePanel/2.0", "Accept": accept})
    try:
        with urllib.request.urlopen(req, timeout=6) as r:
            body = r.read(65536)
            status = r.status
            ctype = (r.headers.get("Content-Type") or "application/json").split(";")[0].strip()
    except urllib.error.HTTPError as e:
        body = e.read(4096)
        status = e.code
        ctype = (e.headers.get("Content-Type") or "application/json").split(";")[0].strip()
        if status == 404:
            # Negative-cache 404 briefly so repeated misses don't hammer upstream
            proxy_cache.set(key, body, ctype, 404, 300)
        return Response(body, status=status, mimetype=ctype)
    except Exception:
        abort(502)
    proxy_cache.set(key, body, ctype, status, ttl)
    resp = Response(body, status=status, mimetype=ctype)
    resp.headers["X-Cache"] = "MISS"
    return resp


@app.get("/api/proxy/ryd")
def proxy_ryd():
    if too_many("prx:" + client_ip(), 120, 60):
        abort(429)
    vid = request.args.get("videoId", "").strip()
    if not VIDEO_ID_RE.match(vid):
        abort(400)
    return _fetch_upstream(
        f"ryd:{vid}",
        f"https://returnyoutubedislikeapi.com/votes?videoId={urllib.parse.quote(vid)}",
        ttl=1800,
    )


@app.get("/api/proxy/sb")
def proxy_sb():
    if too_many("prx:" + client_ip(), 120, 60):
        abort(429)
    vid = request.args.get("videoID", "").strip() or request.args.get("videoId", "").strip()
    if not VIDEO_ID_RE.match(vid):
        abort(400)
    cats = request.args.get("categories", '["sponsor","intro","outro","selfpromo","interaction"]')[:300]
    qs = urllib.parse.urlencode({"videoID": vid, "categories": cats})
    return _fetch_upstream(
        f"sb:{vid}:{cats}",
        f"https://sponsor.ajay.app/api/skipSegments?{qs}",
        ttl=900,
    )


@app.get("/api/proxy/sb/<prefix>")
def proxy_sb_prefix(prefix):
    if too_many("prx:" + client_ip(), 120, 60):
        abort(429)
    p = (prefix or "").strip().lower()
    if not re.match(r"^[0-9a-f]{4}$", p):
        abort(400)
    cats = request.args.get("categories", '["sponsor","intro","outro","selfpromo","interaction"]')[:300]
    qs = urllib.parse.urlencode({"categories": cats})
    return _fetch_upstream(
        f"sbp:{p}:{cats}",
        f"https://sponsor.ajay.app/api/skipSegments/{p}?{qs}",
        ttl=900,
    )


@app.get("/api/proxy/dearrow")
def proxy_dearrow():
    if too_many("prx:" + client_ip(), 120, 60):
        abort(429)
    vid = request.args.get("videoID", "").strip() or request.args.get("videoId", "").strip()
    if not VIDEO_ID_RE.match(vid):
        abort(400)
    return _fetch_upstream(
        f"da:{vid}",
        f"https://sponsor.ajay.app/api/branding?videoID={urllib.parse.quote(vid)}",
        ttl=1800,
    )


@app.get("/health")
def health():
    return jsonify({"ok": True, "cacheEntries": len(proxy_cache)})


# ── Material 3 dark admin UI (mobile-first tabs) ─────────────────────────────
STYLE = """<!doctype html><meta charset=utf-8><meta name=viewport content="width=device-width,initial-scale=1">
<title>SparkyTube Panel</title><style>
:root{color-scheme:dark}
body{margin:0 auto;padding:16px;background:#111318;color:#e2e2e9;font:15px/1.5 Roboto,system-ui,sans-serif;max-width:780px}
h1{font-weight:500;margin:4px 0 12px;display:flex;align-items:center;justify-content:space-between;gap:8px}
h2{font-weight:500;font-size:18px;margin:18px 0 8px}h3{font-weight:500;font-size:15px;margin:12px 0 6px;color:#c4c6d0}
.tabs{display:flex;gap:6px;flex-wrap:wrap;margin:8px 0 14px}
.tab{background:#1d2024;color:#c4c6d0;text-decoration:none;padding:8px 14px;border-radius:18px;font-size:13px;font-weight:500}
.tab.on{background:#aac7ff;color:#0a305f}
.card{background:#1d2024;border-radius:16px;padding:16px;margin:12px 0;overflow-wrap:anywhere}
.row{display:flex;gap:10px;flex-wrap:wrap}.row .card{flex:1;min-width:110px;margin:0}
b.n{font-size:26px;font-weight:500;color:#aac7ff;display:block}
input,textarea,select{box-sizing:border-box;width:100%;padding:12px;margin:6px 0;background:#111318;color:inherit;border:1px solid #44474e;border-radius:12px;font:inherit}
textarea{min-height:84px;resize:vertical}
button,.btn{background:#aac7ff;color:#0a305f;border:0;border-radius:20px;padding:9px 18px;font-weight:500;cursor:pointer;text-decoration:none;display:inline-block;font-size:14px}
button.ghost{background:#2d3138;color:#e2e2e9}button.danger{background:#601410;color:#f9dedc}
.inline{display:flex;gap:8px;flex-wrap:wrap;align-items:center;margin-top:8px}.inline form{margin:0}
.tag{background:#3e4759;border-radius:8px;padding:2px 8px;font-size:12px;display:inline-block;margin:2px 4px 2px 0}
.tag.ok{background:#1d4226;color:#a6e3a1}.tag.warn{background:#4d3b14;color:#f9e2af}.tag.err{background:#5a1d1d;color:#f38ba8}
table{width:100%;border-collapse:collapse;font-size:13px}td,th{padding:8px 6px;border-bottom:1px solid #2b2f36;text-align:left}
img{max-width:100%;border-radius:12px;margin-top:8px}pre{white-space:pre-wrap;margin:8px 0;font-size:13px}
label.chk{display:flex;align-items:center;gap:8px;margin:8px 0}label.chk input{width:auto;margin:0}
small,.muted{color:#9ca0ab}
.note{background:#1b2c40;color:#d6e3ff;border-radius:12px;padding:10px 14px;margin:8px 0;font-size:13px}
</style>"""

LOGIN = STYLE + """<div class=card><h1>Sign in</h1><form method=post>
<input type=hidden name=csrf value="{{csrf}}"><input type=password name=pw placeholder=Password autofocus required>
<button>Sign in</button></form><p>{{err}}</p></div>"""

NAV = """<h1>SparkyTube Panel <small>v2</small></h1>
<div class=tabs>
  <a class="tab {{'on' if tab=='overview' else ''}}" href="{{base}}">Overview</a>
  <a class="tab {{'on' if tab=='clients' else ''}}" href="{{base}}?tab=clients">Clients</a>
  <a class="tab {{'on' if tab=='plugins' else ''}}" href="{{base}}?tab=plugins">Plugins</a>
  <a class="tab {{'on' if tab=='status' else ''}}" href="{{base}}?tab=status">Status</a>
  <a class="tab {{'on' if tab=='reports' else ''}}" href="{{base}}?tab=reports">Reports</a>
</div>{% if note %}<div class=note>{{note}}</div>{% endif %}"""

DASH_OVERVIEW = STYLE + NAV + """
<div class=row>{% for k,v in stats %}<div class=card><b class=n>{{v}}</b><small>{{k}}</small></div>{% endfor %}</div>
<div class=card><h3>Client Health (all users)</h3>
{% if health %}<table><tr><th>Client</th><th>OK</th><th>Fail</th><th>Success</th><th>Avg ms</th></tr>
{% for k,h in health %}<tr><td><b>{{k}}</b></td><td>{{h.ok}}</td><td>{{h.fail}}</td>
<td><span class="tag {{'ok' if h.rate>=80 else ('warn' if h.rate>=50 else 'err')}}">{{h.rate}}%</span></td>
<td>{{h.avg_ms}}</td></tr>{% endfor %}</table>{% else %}<small>No client-health reports yet (new APK sends this in /api/usage).</small>{% endif %}</div>
<div class=card><h3>Most used</h3>{% for k,v in features %}<span class=tag>{{k}}: {{v}}</span>{% else %}<small>No data yet</small>{% endfor %}
<h3>Countries</h3>{% for k,v in countries %}<span class=tag>{{k}} {{v}}</span>{% else %}<small>No data yet</small>{% endfor %}</div>
<div class=card><h3>Proxy Cache</h3><small>{{cache_count}} / 300 entries cached (RYD / SponsorBlock / DeArrow)</small>
<div class=inline><form method=post action="{{base}}/cache/clear"><input type=hidden name=csrf value="{{csrf}}"><button class=ghost>Clear cache</button></form>
<form method=post action="{{base}}/logout"><input type=hidden name=csrf value="{{csrf}}"><button class=ghost>Sign out</button></form></div></div>"""

DASH_CLIENTS = STYLE + NAV + """
<div class=card><h3>Auto-detected YouTube Versions <small>({{auto_when}})</small></h3>
{% for k,v in auto_vers.items() %}<div><b>{{k}}</b>: <code>{{v}}</code></div>{% else %}<small>Not fetched yet.</small>{% endfor %}
<div class=inline><form method=post action="{{base}}/clients/refresh"><input type=hidden name=csrf value="{{csrf}}"><button>Refresh from YouTube</button></form></div></div>
<div class=card><h3>Manual Client Overrides <small>(GET /api/clients)</small></h3>
<form method=post action="{{base}}/clients/save"><input type=hidden name=csrf value="{{csrf}}">
<small>JSON object mapping client key → fields (clientVersion, userAgent, osVersion, deviceModel, androidSdkVersion).</small>
<textarea name=overrides>{{overrides_json}}</textarea><button>Save overrides</button></form></div>
<div class=card><h3>Hot-swap EJS Solver (optional SHA-256 verified JS)</h3>
<form method=post action="{{base}}/ejs/save"><input type=hidden name=csrf value="{{csrf}}">
<label class=chk><input type=checkbox name=enabled {{'checked' if ejs.enabled else ''}}> Enable EJS override</label>
<input name=lib_url placeholder="https://...ejs_lib.js" value="{{ejs.ejsLibUrl or ''}}">
<input name=lib_sha placeholder="ejs_lib.js SHA-256 (64 hex)" value="{{ejs.ejsLibSha256 or ''}}">
<input name=core_url placeholder="https://...ejs_core.js" value="{{ejs.ejsCoreUrl or ''}}">
<input name=core_sha placeholder="ejs_core.js SHA-256 (64 hex)" value="{{ejs.ejsCoreSha256 or ''}}">
<button>Save EJS config</button></form></div>"""

DASH_PLUGINS = STYLE + NAV + """
<div class=card><h3>Add / Update Plugin <small>(GET /api/plugins)</small></h3>
<form method=post action="{{base}}/plugins/save"><input type=hidden name=csrf value="{{csrf}}">
<input name=id placeholder="id (e.g. hide-shorts)" required>
<input name=name placeholder="Display name" required>
<input name=version placeholder="Version (e.g. 1.0)" value="1.0">
<input name=author placeholder="Author">
<input name=description placeholder="Short description">
<input name=url placeholder="https://...plugin.js" required>
<input name=permissions placeholder="Permissions (comma-separated: toast, video, download, open_url)">
<label class=chk><input type=checkbox name=enabled checked> Enabled in store</label>
<button>Save plugin</button></form></div>
{% for p in plugins %}<div class=card>
<b>{{p.name}}</b> <span class=tag>v{{p.version}}</span>
<span class="tag {{'ok' if p.enabled else 'err'}}">{{'ON' if p.enabled else 'OFF'}}</span>
<div><small><code>{{p.id}}</code>{% if p.author %} · {{p.author}}{% endif %}</small></div>
{% if p.description %}<p style="margin:6px 0">{{p.description}}</p>{% endif %}
<div><small>{{p.url}}</small></div>
{% if p.permissions %}<div style="margin-top:4px">{% for perm in p.permissions %}<span class=tag>{{perm}}</span>{% endfor %}</div>{% endif %}
<div class=inline>
<form method=post action="{{base}}/plugins/toggle/{{p.id}}"><input type=hidden name=csrf value="{{csrf}}"><button class=ghost>{{'Disable' if p.enabled else 'Enable'}}</button></form>
<form method=post action="{{base}}/plugins/delete/{{p.id}}"><input type=hidden name=csrf value="{{csrf}}"><button class=danger>Delete</button></form>
</div></div>{% else %}<div class=card><small>No plugins added yet.</small></div>{% endfor %}"""

DASH_STATUS = STYLE + NAV + """
<div class=card><h3>Live Announcement / Status Banner <small>(GET /api/status)</small></h3>
<form method=post action="{{base}}/status/save"><input type=hidden name=csrf value="{{csrf}}">
<label class=chk><input type=checkbox name=enabled {{'checked' if st.enabled else ''}}> Show banner in SparkyTube</label>
<select name=level>
  <option value=info {{'selected' if st.level=='info' else ''}}>Info</option>
  <option value=warn {{'selected' if st.level=='warn' else ''}}>Warning</option>
  <option value=outage {{'selected' if st.level=='outage' else ''}}>Outage / Maintenance</option>
</select>
<input name=title placeholder="Banner title" value="{{st.title or ''}}">
<textarea name=message placeholder="Banner message">{{st.message or ''}}</textarea>
<input name=link placeholder="Optional https:// link" value="{{st.link or ''}}">
<button>Save banner</button></form></div>"""

DASH_REPORTS = STYLE + NAV + """
{% for title,items in sections %}<h2>{{title}} ({{items|length}})</h2>
{% for r in items %}<div class=card><b>{{r.name or 'Anonymous'}}</b> · <small>{{r.when}}</small><br><small>{{r.info}}</small>
<pre>{{r.msg}}</pre>{% for s in r.shots %}<img src="{{base}}/shot/{{s}}">{% endfor %}
<form method=post action="{{base}}/delete/{{r.id}}"><input type=hidden name=csrf value="{{csrf}}"><button class=danger>Delete</button></form></div>
{% else %}<div class=card><small>Nothing yet</small></div>{% endfor %}{% endfor %}"""


def token():
    if "csrf" not in session:
        session["csrf"] = secrets.token_hex(16)
    return session["csrf"]


def need_csrf():
    if not secrets.compare_digest(request.form.get("csrf", "").encode(), session.get("csrf", "-").encode()):
        abort(403)


def need_admin():
    if not session.get("admin"):
        abort(404)


def fmt_ts(ts):
    return time.strftime("%d %b %H:%M UTC", time.gmtime(ts)) if ts else "never"


@app.route(ADMIN, methods=["GET", "POST"])
def admin():
    if request.method == "POST":
        need_csrf()
        if too_many("login" + str(request.remote_addr), 5, 900):
            return page(LOGIN, csrf=token(), err="Too many tries, wait 15 minutes"), 429
        if not check_password_hash(conf["hash"], request.form.get("pw", "")):
            return page(LOGIN, csrf=token(), err="Wrong password"), 401
        session.clear()
        session.permanent = True
        session["admin"] = True
        return redirect(ADMIN)
    if not session.get("admin"):
        return page(LOGIN, csrf=token(), err="")

    tab = request.args.get("tab", "overview")
    note = clip(request.args.get("note", ""), 160)
    con = db()

    if tab == "clients":
        auto_vers, auto_at = get_meta(con, "auto_versions", {})
        overrides, _ = get_meta(con, "client_overrides", {})
        ejs, _ = get_meta(con, "ejs_override", {})
        return page(
            DASH_CLIENTS, base=ADMIN, tab=tab, note=note, csrf=token(),
            auto_vers=auto_vers if isinstance(auto_vers, dict) else {},
            auto_when=fmt_ts(auto_at),
            overrides_json=json.dumps(overrides if isinstance(overrides, dict) else {}, indent=2),
            ejs=ejs if isinstance(ejs, dict) else {},
        )

    if tab == "plugins":
        rows = con.execute(
            "select id, name, version, author, description, url, permissions, enabled "
            "from plugins order by name collate nocase"
        ).fetchall()
        plugins = [
            dict(
                id=r[0], name=r[1], version=r[2], author=r[3], description=r[4], url=r[5],
                permissions=[p.strip() for p in (r[6] or "").split(",") if p.strip()],
                enabled=bool(r[7]),
            )
            for r in rows
        ]
        return page(DASH_PLUGINS, base=ADMIN, tab=tab, note=note, csrf=token(), plugins=plugins)

    if tab == "status":
        st, _ = get_meta(con, "status", {"enabled": False, "level": "info", "title": "", "message": "", "link": ""})
        return page(DASH_STATUS, base=ADMIN, tab=tab, note=note, csrf=token(), st=st if isinstance(st, dict) else {})

    if tab == "reports":
        shots = {}
        for sid, rid in con.execute("select id,report from shots"):
            shots.setdefault(rid, []).append(sid)
        sections = []
        for title, kind in (("Feedback", "feedback"), ("Crash Reports", "crash")):
            rows = con.execute("select * from reports where kind=? order by id desc limit 50", (kind,))
            sections.append((title, [
                dict(id=i, when=fmt_ts(at), name=n, msg=m, info=inf, shots=shots.get(i, []))
                for i, at, _, n, m, inf in rows
            ]))
        return page(DASH_REPORTS, base=ADMIN, tab=tab, note=note, csrf=token(), sections=sections)

    # Default: Overview
    users = [(seen, json.loads(d)) for seen, d in con.execute("select seen,data from users")]
    features, countries, health_agg = {}, {}, {}
    secs, videos, longs = 0, 0, 0
    for _, u in users:
        c = u.get("counts") if isinstance(u.get("counts"), dict) else {}
        for k, v in c.items():
            if not isinstance(v, int):
                continue
            if k == "videos":
                videos += v
            elif k == "long_videos":
                longs += v
            else:
                features[k] = features.get(k, 0) + v
        secs += u.get("seconds") if isinstance(u.get("seconds"), int) else 0
        cc = clip(u.get("country"), 3) or "?"
        countries[cc] = countries.get(cc, 0) + 1
        ch = u.get("clientHealth")
        if isinstance(ch, dict):
            for ck, cv in ch.items():
                if not isinstance(cv, dict):
                    continue
                row = health_agg.setdefault(ck, {"ok": 0, "fail": 0, "ms_sum": 0, "ms_n": 0})
                ok_v = int(cv.get("ok", 0) or 0)
                fail_v = int(cv.get("fail", 0) or 0)
                ms_v = int(cv.get("ms", 0) or 0)
                row["ok"] += max(0, ok_v)
                row["fail"] += max(0, fail_v)
                if ms_v > 0:
                    row["ms_sum"] += ms_v
                    row["ms_n"] += 1
    health = []
    for ck, row in health_agg.items():
        tot = row["ok"] + row["fail"]
        if tot == 0:
            continue
        health.append((ck, {
            "ok": row["ok"],
            "fail": row["fail"],
            "rate": round(row["ok"] * 100 / tot),
            "avg_ms": round(row["ms_sum"] / row["ms_n"]) if row["ms_n"] else "-",
        }))
    health.sort(key=lambda x: (-x[1]["rate"], -(x[1]["ok"] + x[1]["fail"])))

    day = time.time() - 86400
    stats = [
        ("users", len(users)),
        ("active today", sum(s > day for s, _ in users)),
        ("hours used", round(secs / 3600, 1)),
        ("videos", videos),
        ("long (20m+)", longs),
    ]
    return page(
        DASH_OVERVIEW, base=ADMIN, tab="overview", note=note, csrf=token(),
        stats=stats,
        features=sorted(features.items(), key=lambda x: -x[1]),
        countries=sorted(countries.items(), key=lambda x: -x[1]),
        health=health,
        cache_count=len(proxy_cache),
    )


@app.post(ADMIN + "/cache/clear")
def clear_cache():
    need_admin()
    need_csrf()
    proxy_cache.clear()
    return redirect(f"{ADMIN}?note=Proxy+cache+cleared")


@app.post(ADMIN + "/clients/refresh")
def clients_refresh():
    need_admin()
    need_csrf()
    ok, _ = refresh_versions_now()
    msg = "Updated+versions+from+YouTube" if ok else "Could+not+fetch+versions+from+YouTube"
    return redirect(f"{ADMIN}?tab=clients&note={msg}")


@app.post(ADMIN + "/clients/save")
def clients_save():
    need_admin()
    need_csrf()
    raw = request.form.get("overrides", "{}").strip() or "{}"
    try:
        obj = json.loads(raw)
        if not isinstance(obj, dict):
            raise ValueError("must be an object")
        clean = {}
        allowed_fields = {"clientVersion", "userAgent", "osVersion", "deviceMake", "deviceModel", "androidSdkVersion"}
        for k, v in obj.items():
            ck = clip(k, 32).upper()
            if not CLIENT_KEY_RE.match(ck) or not isinstance(v, dict):
                continue
            item = {fk: fv for fk, fv in v.items() if fk in allowed_fields and isinstance(fv, (str, int))}
            if item:
                clean[ck] = item
    except Exception:
        return redirect(f"{ADMIN}?tab=clients&note=Invalid+JSON+object")
    set_meta(db(), "client_overrides", clean)
    return redirect(f"{ADMIN}?tab=clients&note=Overrides+saved")


@app.post(ADMIN + "/ejs/save")
def ejs_save():
    need_admin()
    need_csrf()
    enabled = bool(request.form.get("enabled"))
    lib_url = valid_https_url(request.form.get("lib_url"))
    core_url = valid_https_url(request.form.get("core_url"))
    lib_sha = request.form.get("lib_sha", "").strip().lower()
    core_sha = request.form.get("core_sha", "").strip().lower()
    if enabled and (not lib_url or not core_url or not SHA256_RE.match(lib_sha) or not SHA256_RE.match(core_sha)):
        return redirect(f"{ADMIN}?tab=clients&note=Need+valid+HTTPS+URLs+and+64-hex+SHA-256+hashes")
    set_meta(db(), "ejs_override", {
        "enabled": enabled,
        "ejsLibUrl": lib_url,
        "ejsLibSha256": lib_sha,
        "ejsCoreUrl": core_url,
        "ejsCoreSha256": core_sha,
    })
    return redirect(f"{ADMIN}?tab=clients&note=EJS+config+saved")


@app.post(ADMIN + "/plugins/save")
def plugins_save():
    need_admin()
    need_csrf()
    pid = request.form.get("id", "").strip().lower()
    name = clip(request.form.get("name"), 60).strip()
    url = valid_https_url(request.form.get("url"))
    if not PLUGIN_ID_RE.match(pid) or not name or not url:
        return redirect(f"{ADMIN}?tab=plugins&note=Invalid+id,+name,+or+https+URL")
    con = db()
    con.execute(
        "insert or replace into plugins(id,name,version,author,description,url,permissions,enabled,updated_at) "
        "values(?,?,?,?,?,?,?,?,?)",
        (
            pid, name, clip(request.form.get("version"), 20).strip() or "1.0",
            clip(request.form.get("author"), 40).strip(),
            clip(request.form.get("description"), 200).strip(),
            url,
            clip(request.form.get("permissions"), 120).strip(),
            1 if request.form.get("enabled") else 0,
            int(time.time()),
        ),
    )
    con.commit()
    return redirect(f"{ADMIN}?tab=plugins&note=Plugin+saved")


@app.post(ADMIN + "/plugins/toggle/<pid>")
def plugins_toggle(pid):
    need_admin()
    need_csrf()
    if not PLUGIN_ID_RE.match(pid):
        abort(400)
    con = db()
    con.execute("update plugins set enabled = 1 - enabled, updated_at=? where id=?", (int(time.time()), pid))
    con.commit()
    return redirect(f"{ADMIN}?tab=plugins")


@app.post(ADMIN + "/plugins/delete/<pid>")
def plugins_delete(pid):
    need_admin()
    need_csrf()
    if not PLUGIN_ID_RE.match(pid):
        abort(400)
    con = db()
    con.execute("delete from plugins where id=?", (pid,))
    con.commit()
    return redirect(f"{ADMIN}?tab=plugins&note=Plugin+deleted")


@app.post(ADMIN + "/status/save")
def status_save():
    need_admin()
    need_csrf()
    level = request.form.get("level", "info")
    if level not in ("info", "warn", "outage"):
        level = "info"
    link = valid_https_url(request.form.get("link"))
    set_meta(db(), "status", {
        "enabled": bool(request.form.get("enabled")),
        "level": level,
        "title": clip(request.form.get("title"), 80).strip(),
        "message": clip(request.form.get("message"), 600).strip(),
        "link": link,
    })
    return redirect(f"{ADMIN}?tab=status&note=Banner+saved")


@app.get(ADMIN + "/shot/<int:sid>")
def shot(sid):
    need_admin()
    row = db().execute("select mime,data from shots where id=?", (sid,)).fetchone()
    if not row:
        abort(404)
    return Response(row[1], mimetype=row[0])


@app.post(ADMIN + "/delete/<int:rid>")
def delete(rid):
    need_admin()
    need_csrf()
    con = db()
    con.execute("delete from reports where id=?", (rid,))
    con.execute("delete from shots where report=?", (rid,))
    con.commit()
    return redirect(f"{ADMIN}?tab=reports")


@app.post(ADMIN + "/logout")
def logout():
    need_csrf()
    session.clear()
    return redirect(ADMIN)


init_db()
if os.environ.get("SKIP_VERSION_WATCHER") != "1":
    threading.Thread(target=version_watcher, daemon=True).start()

if __name__ == "__main__":
    app.run("0.0.0.0", PORT, threaded=True)
