#!/usr/bin/env python3
"""Compares OpenID Connect sign-in in the Go and Rust servers.

The recorded cases cannot cover the callback, because its state and cookie are
random. This script drives both servers through the same flows against the fake
provider in oidcop/, then compares every response, the log messages and the
database. Random values (state, codes, IDs, tokens) are replaced, in order of
first appearance, by numbered placeholders, so a value that is reused must be
reused at the same places in both runs.

Usage: oidc-compare.py [GO_BINARY RUST_BINARY]
"""

import http.client
import json
import os
import re
import shutil
import socket
import sqlite3
import subprocess
import sys
import tempfile
import time
import urllib.parse
from http.cookies import SimpleCookie

HERE = os.path.dirname(os.path.abspath(__file__))
GO = os.path.join(HERE, "bin/selfpush-go")
RUST = os.path.join(HERE, "../selfpush-server/target/debug/selfpush-rs")
OP_BIN = os.path.join(HERE, "bin/oidcop")
SECRET = "test-client-secret-of-at-least-32-bytes"


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def wait_port(port, path="/readyz", ok=(200,)):
    for _ in range(200):
        try:
            c = http.client.HTTPConnection("127.0.0.1", port, timeout=2)
            c.request("GET", path)
            if c.getresponse().status in ok:
                return
        except OSError:
            pass
        time.sleep(0.05)
    raise SystemExit(f"port {port} did not answer")


OP_PORT = free_port()
APP_PORT = free_port()
ISSUER = f"http://127.0.0.1:{OP_PORT}"
BASE = f"http://127.0.0.1:{APP_PORT}"


def op_control(**ctl):
    c = http.client.HTTPConnection("127.0.0.1", OP_PORT, timeout=5)
    c.request("POST", "/control", json.dumps(ctl), {"Content-Type": "application/json"})
    r = c.getresponse()
    r.read()
    assert r.status == 204, r.status


class Server:
    def __init__(self, binary, data, mode, log):
        self.binary, self.data, self.mode, self.log = binary, data, mode, log
        self.proc = None

    def start(self):
        env = dict(os.environ)
        env.update({
            "APP_LISTEN_ADDR": f"127.0.0.1:{APP_PORT}",
            "APP_PUBLIC_URL": BASE,
            "APP_DATA_DIR": self.data,
            "APP_LOGIN_MODE": self.mode,
            "APP_OIDC_ISSUER": ISSUER,
            "APP_OIDC_CLIENT_ID": "selfpush",
            "APP_OIDC_CLIENT_SECRET": SECRET,
            "APP_OIDC_ALLOWED_GROUPS": "selfpush",
            "APP_OIDC_ADMIN_GROUPS": "selfpush-admins",
        })
        self.proc = subprocess.Popen([self.binary], env=env, stdout=self.log, stderr=self.log)
        wait_port(APP_PORT)
        time.sleep(0.3)  # let the startup provider check finish

    def stop(self):
        self.proc.terminate()
        self.proc.wait(timeout=15)


class Client:
    """A browser: a cookie jar, and no redirects followed by itself."""

    def __init__(self, trace):
        self.cookies = {}
        self.trace = trace

    def request(self, method, url, body=None, headers=None, note=""):
        u = urllib.parse.urlsplit(url if "://" in url else BASE + url)
        h = dict(headers or {})
        if self.cookies and u.port == APP_PORT:
            h["Cookie"] = "; ".join(f"{k}={v}" for k, v in self.cookies.items())
        if body is not None:
            body = urllib.parse.urlencode(body)
            h["Content-Type"] = "application/x-www-form-urlencoded"
        c = http.client.HTTPConnection(u.hostname, u.port, timeout=15)
        target = u.path + ("?" + u.query if u.query else "")
        c.request(method, target, body, h)
        r = c.getresponse()
        text = r.read().decode("utf-8", "replace")
        set_cookies = []
        for raw in r.headers.get_all("Set-Cookie") or []:
            sc = SimpleCookie()
            sc.load(raw)
            for name, m in sc.items():
                if m["max-age"] in ("-1", "0") or m.value == "":
                    self.cookies.pop(name, None)
                else:
                    self.cookies[name] = m.value
            # Attributes as sent, value masked
            set_cookies.append(re.sub(r"^([^=]+)=[^;]*", r"\1=<v>", raw))
        entry = {
            "note": note,
            "request": f"{method} {'OP' if u.port == OP_PORT else ''}{target}",
            "status": r.status,
            "location": r.getheader("Location"),
            "content_type": r.getheader("Content-Type"),
            "retry_after": r.getheader("Retry-After"),
            "set_cookie": sorted(set_cookies),
        }
        if u.port == APP_PORT:
            entry["body"] = text
        self.trace.append(entry)
        return r.status, r.getheader("Location"), text

    def get(self, url, **kw):
        return self.request("GET", url, **kw)

    def post(self, url, form, **kw):
        return self.request("POST", url, body=form, **kw)


def ctl(sub="", username="", groups=("selfpush",), **extra):
    return dict(sub=sub, username=username, groups=list(groups), **extra)


def through_op(c, loc, before_callback=None, edit=None, note=""):
    """Follows the authorize redirect to the provider and back to the callback."""
    st, back, _ = c.get(loc, note=note + " authorize")
    if st != 302:
        return st
    if before_callback:
        before_callback()
    if edit:
        back = edit(back)
    st, nxt, _ = c.get(back, note=note + " callback")
    if st == 303 and nxt and nxt.startswith("/"):
        c.get(nxt, note=note + " after")
    return st


def sign_in(c, control, start="/auth/oidc/login", note="", **kw):
    op_control(**control)
    st, loc, _ = c.get(start, note=note + " start")
    if st != 303 or not loc.startswith(ISSUER):
        return st
    return through_op(c, loc, note=note, **kw)


def set_query(url, **changes):
    u = urllib.parse.urlsplit(url)
    q = [(k, v) for k, v in urllib.parse.parse_qsl(u.query) if k not in changes]
    q += [(k, v) for k, v in changes.items() if v is not None]
    return urllib.parse.urlunsplit(u._replace(query=urllib.parse.urlencode(q)))


def user_id(data, username):
    db = sqlite3.connect(os.path.join(data, "app.db"))
    try:
        row = db.execute("SELECT id FROM users WHERE username = ?", (username,)).fetchone()
        return row[0] if row else "missing"
    finally:
        db.close()


def oidc_mode(binary, work, log):
    """APP_LOGIN_MODE=oidc on a new data folder."""
    data = os.path.join(work, "oidc")
    os.makedirs(data)
    trace = []
    srv = Server(binary, data, "oidc", log)

    # The provider is down at startup and at the first sign-in.
    op_control(down=True)
    srv.start()
    c = Client(trace)
    c.get("/login", note="login page")
    c.get("/auth/oidc/login", note="provider down before discovery")
    c.get("/", note="home signed out")
    op_control()
    c.get("/auth/oidc/login", note="provider back")
    srv.stop()

    srv.start()
    alice = Client(trace)
    sign_in(alice, ctl("sub-alice", "alice"), note="alice first")
    alice.get("/api/v1/me", note="alice me")
    alice.get("/account", note="alice account")
    alice.get("/admin", note="alice admin 404")
    sign_in(Client(trace), ctl("sub-alice", "alice-renamed"), note="alice again")
    sign_in(Client(trace), ctl("sub-alice2", "alice"), note="username taken")
    sign_in(Client(trace), ctl("sub-weird", "Bad Name!"), note="invalid username")
    sign_in(Client(trace), ctl("sub-empty", ""), note="no username")
    sign_in(Client(trace), ctl("sub-none", "nobody", groups=()), note="no group")
    sign_in(Client(trace), ctl("sub-other", "other", groups=("elsewhere",)), note="wrong group")
    root = Client(trace)
    sign_in(root, ctl("sub-root", "root", groups=("selfpush-admins",)), note="admin")
    root.get("/admin", note="admin page")
    root.get(f"/admin/accounts/{user_id(data, 'alice')}", note="admin alice page")
    srv.stop()

    srv.start()
    # A spoiled callback
    for note, edit in [
        ("wrong state", lambda u: set_query(u, state="nope")),
        ("no state", lambda u: set_query(u, state=None)),
        ("other issuer", lambda u: set_query(u, iss="http://evil.example")),
        ("no iss", lambda u: set_query(u, iss=None)),
        ("no code", lambda u: set_query(u, code=None)),
        ("bad code", lambda u: set_query(u, code="forged")),
    ]:
        sign_in(Client(trace), ctl("sub-alice", "alice"), note=note, edit=edit)
    nocookie = Client(trace)
    op_control(**ctl("sub-alice", "alice"))
    _, loc, _ = nocookie.get("/auth/oidc/login", note="no cookie start")
    nocookie.cookies.clear()
    through_op(nocookie, loc, note="no cookie")
    sign_in(Client(trace), ctl("sub-alice", "alice", error="access_denied"), note="provider error")
    # The cookie is spent at the first callback.
    replay = Client(trace)
    op_control(**ctl("sub-alice", "alice"))
    _, loc, _ = replay.get("/auth/oidc/login", note="replay start")
    _, back, _ = replay.get(loc, note="replay authorize")
    saved = dict(replay.cookies)
    replay.get(back, note="replay first")
    replay.cookies = saved
    replay.get(back, note="replay second")
    srv.stop()

    srv.start()
    for i, (note, extra) in enumerate([
        ("other audience", dict(claims={"aud": "someone-else"})),
        ("audience list", dict(claims={"aud": ["selfpush", "x"]})),
        ("expired", dict(claims={"exp": -30})),
        ("no exp", dict(claims={"exp": None})),
        ("not yet valid", dict(claims={"nbf": 600})),
        ("nbf in leeway", dict(claims={"nbf": 120})),
        ("wrong nonce", dict(claims={"nonce": "forged"})),
        ("no nonce", dict(claims={"nonce": None})),
        ("wrong iss claim", dict(claims={"iss": "http://evil.example"})),
        ("other sub", dict(claims={"sub": "sub-mallory"})),
        ("no sub", dict(claims={"sub": None})),
        ("bad at_hash", dict(claims={"at_hash": "AAAAAAAAAAAAAAAAAAAAAA"})),
        ("no at_hash", dict(claims={"at_hash": None})),
        ("hmac signed", dict(hmac=True)),
        ("userinfo other sub", dict(userinfo={"sub": "sub-mallory"})),
        ("userinfo no username", dict(userinfo={"preferred_username": None})),
        ("userinfo no groups", dict(userinfo={"groups": None})),
        ("userinfo string group", dict(userinfo={"groups": "selfpush"})),
        ("es512 signed", dict(es512=True)),
        ("es512 bad at_hash", dict(es512=True, claims={"at_hash": "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA"})),
        ("signed userinfo", dict(signed="good")),
        ("forged userinfo", dict(signed="forged")),
        ("rotated key", dict(rotate=True)),
        ("after rotation", dict()),
    ]):
        if i and i % 15 == 0:  # stay under the sign-in rate limit
            srv.stop()
            srv.start()
        sign_in(Client(trace), ctl("sub-alice", "alice", **extra), note=note)
    srv.stop()

    srv.start()
    sign_in(Client(trace), ctl("sub-alice", "alice"), note="token step down",
            before_callback=lambda: op_control(down=True))
    op_control()
    srv.stop()

    srv.start()
    root = Client(trace)
    sign_in(root, ctl("sub-root", "root", groups=("selfpush-admins",)), note="admin again")
    alice_id = user_id(data, "alice")
    root.post(f"/admin/accounts/{alice_id}/disable", {}, note="disable alice")
    sign_in(Client(trace), ctl("sub-alice", "alice"), note="disabled alice")
    root.post(f"/admin/accounts/{alice_id}/enable", {}, note="enable alice")
    sign_in(Client(trace), ctl("sub-alice", "alice"), note="enabled alice")
    root.post(f"/admin/accounts/{alice_id}/unlink", {}, note="unlink alice")
    root.get(f"/admin/accounts/{alice_id}", note="alice unlinked page")
    sign_in(Client(trace), ctl("sub-alice", "alice"), note="alice after unlink")
    root.post(f"/admin/accounts/{alice_id}/link-invite", {}, note="link invite in oidc mode")
    sign_in(Client(trace), ctl("sub-root", "root"), note="admin demoted")
    root.get("/admin", note="demoted admin page")
    srv.stop()

    srv.start()
    burst = Client(trace)
    op_control(**ctl("sub-alice", "alice"))
    for i in range(21):
        burst.get("/auth/oidc/login", note=f"burst {i}")
    srv.stop()
    return trace, data


def local_mode(binary, work, log):
    """APP_LOGIN_MODE=local with a provider, on the recorded fixture data."""
    data = os.path.join(work, "local")
    os.makedirs(data)
    shutil.copy(os.path.join(HERE, "template/app.db"), data)
    shutil.copytree(os.path.join(HERE, "template/attachments"), os.path.join(data, "attachments"))
    now = int(time.time())
    db = sqlite3.connect(os.path.join(data, "app.db"))
    db.executescript(f"""UPDATE sessions SET created_at={now}, last_seen_at={now}, expires_at={now}+2592000;
      UPDATE devices SET last_seen_at={now};
      UPDATE invites SET expires_at={now}+(expires_at-created_at), created_at={now};""")
    db.commit()
    db.close()
    trace = []
    srv = Server(binary, data, "local", log)
    srv.start()

    anon = Client(trace)
    anon.get("/auth/oidc/link", note="link signed out")
    anon.get("/auth/oidc/login", note="no oidc login route")
    anon.get("/link", note="link page")
    anon.post("/link", {"code": "WRONG-CODE"}, note="link bad code")

    admin = Client(trace)
    admin.cookies["selfpush_session"] = "fixture-session-token"
    admin.get("/account", note="admin account")
    admin.get("/auth/oidc/link", headers={"Sec-Fetch-Site": "cross-site"}, note="link cross-site")
    sign_in(admin, ctl("sub-admin", "someone"), start="/auth/oidc/link", note="link admin")
    admin.get("/account", note="admin linked account")
    sign_in(admin, ctl("sub-admin", "someone"), start="/auth/oidc/link", note="relink same")
    sign_in(admin, ctl("sub-admin-2", "someone"), start="/auth/oidc/link", note="relink other")
    sign_in(admin, ctl("sub-nogroup", "x", groups=()), start="/auth/oidc/link", note="link no group")

    bob, carol = "fixtureUserBob00000000000", "fixtureUserCarol000000000"
    _, _, page = admin.post(f"/admin/accounts/{bob}/link-invite", {}, note="bob link invite")
    code = re.search(r'<code class="key">([^<]+)</code>', page)
    code = code.group(1) if code else "missing"
    admin.get(f"/admin/accounts/{bob}", note="bob invite page")
    guest = Client(trace)
    guest.get("/link?code=" + urllib.parse.quote(code), note="link page with code")
    guest.post("/link", {"code": code.lower().replace("-", " ")}, note="link confirm page")
    op_control(**ctl("sub-bob", "bobby"))
    st, loc, _ = guest.post("/link", {"code": code, "confirm": "yes"}, note="link start")
    if st == 303 and loc.startswith(ISSUER):
        through_op(guest, loc, note="link bob")
    guest.post("/link", {"code": code}, note="spent code")
    admin.get(f"/admin/accounts/{bob}", note="bob linked page")
    admin.post(f"/admin/accounts/{bob}/link-invite", {}, note="bob already linked invite")

    _, _, page = admin.post(f"/admin/accounts/{carol}/link-invite", {}, note="carol link invite")
    code = re.search(r'<code class="key">([^<]+)</code>', page)
    code = code.group(1) if code else "missing"
    op_control(**ctl("sub-bob", "bobby"))
    st, loc, _ = guest.post("/link", {"code": code, "confirm": "yes"}, note="carol start")
    if st == 303 and loc.startswith(ISSUER):
        through_op(guest, loc, note="identity taken")
    # The invite is cancelled while the person is at the provider.
    invite = sqlite3.connect(os.path.join(data, "app.db")).execute(
        "SELECT id FROM invites WHERE user_id = ? AND kind = 'link' AND used_at IS NULL AND cancelled_at IS NULL", (carol,)).fetchone()
    op_control(**ctl("sub-carol", "carol"))
    st, loc, _ = guest.post("/link", {"code": code, "confirm": "yes"}, note="carol again")
    if st == 303 and loc.startswith(ISSUER) and invite:
        through_op(guest, loc, note="cancelled meanwhile", before_callback=lambda: admin.post(
            f"/admin/accounts/{carol}/invites/{invite[0]}/cancel", {}, note="cancel carol invite"))
    admin.post(f"/admin/accounts/{bob}/unlink", {}, note="unlink bob")
    admin.get(f"/admin/accounts/{bob}", note="bob unlinked page")
    srv.stop()
    return trace, data


def dump(data):
    out = subprocess.run(["sqlite3", os.path.join(data, "app.db"), ".dump"],
                         capture_output=True, text=True, check=True).stdout
    return out.splitlines()


class Masker:
    """Replaces random values by placeholders numbered in order of first use."""

    TOKEN = re.compile(r"(?<![A-Za-z0-9_-])((?=[A-Za-z0-9_-]*\d)(?=[A-Za-z0-9_-]*[A-Za-z])[A-Za-z0-9_-]{16,}|[A-Z2-7]{26}|[A-Za-z0-9_-]{32,})(?![A-Za-z0-9_-])")
    HEX = re.compile(r"X'[0-9A-Fa-f]+'")

    def __init__(self):
        self.seen = {}

    def name(self, v):
        if v not in self.seen:
            self.seen[v] = f"<r{len(self.seen)}>"
        return self.seen[v]

    def __call__(self, s):
        if s is None:
            return None
        if isinstance(s, list):
            return [self(x) for x in s]
        s = s.replace(str(APP_PORT), "<app>").replace(str(OP_PORT), "<op>")
        s = re.sub(r"/[^ <>\"']*/oidc-compare-[^/]+/(go|rust)/", "<work>/", s)
        s = re.sub(r" m=\+\d+\.\d+", " m=<mono>", s)
        s = self.HEX.sub(lambda m: self.name(m.group(0)), s)
        s = self.TOKEN.sub(lambda m: m.group(0) if m.group(0).startswith("fixture") else self.name(m.group(0)), s)
        s = re.sub(r"\b1[6-9]\d{8}\b", "<unix>", s)
        s = re.sub(r"\b1[6-9]\d{17,18}\b", "<nanos>", s)
        s = re.sub(r"\d{1,2} [A-Z][a-z]{2} \d{4}, \d{2}:\d{2}( UTC)?", "<datetime>", s)
        s = re.sub(r">\d{2}:\d{2}( UTC)?<", "><clock><", s)
        s = re.sub(r"\d{4}-\d{2}-\d{2}[ T]\d{2}:\d{2}(:\d{2}(\.\d+)?)?(Z| UTC)?", "<time>", s)
        return s


def logs(path):
    out = []
    for line in open(path, encoding="utf-8", errors="replace"):
        try:
            rec = json.loads(line)
        except ValueError:
            out.append("RAW " + line.rstrip())
            continue
        rec.pop("time", None)
        if rec.get("msg") == "server started":
            rec.pop("version", None)
        out.append(json.dumps(rec, sort_keys=True))
    return out


def run(binary, label, work):
    root = os.path.join(work, label)
    os.makedirs(root)
    result = {}
    for name, fn in [("oidc", oidc_mode), ("local", local_mode)]:
        logpath = os.path.join(root, name + ".log")
        with open(logpath, "w") as log:
            trace, data = fn(binary, root, log)
        m = Masker()
        for e in trace:
            for k in ("request", "location", "body", "set_cookie"):
                if k in e:
                    e[k] = m(e[k])
        result[name] = {
            "trace": trace,
            "db": [m(line) for line in dump(data)],
            "log": sorted(m(line) for line in logs(logpath)),
        }
    return result


def main():
    go, rust = (sys.argv[1], sys.argv[2]) if len(sys.argv) == 3 else (GO, RUST)
    op = subprocess.Popen([OP_BIN], env={**os.environ, "OP_ADDR": f"127.0.0.1:{OP_PORT}"},
                          stderr=subprocess.DEVNULL)
    try:
        wait_port(OP_PORT, "/.well-known/openid-configuration")
        work = tempfile.mkdtemp(prefix="oidc-compare-")
        a, b = run(go, "go", work), run(rust, "rust", work)
    finally:
        op.terminate()
    for side, res in (("go", a), ("rust", b)):
        with open(os.path.join(work, side + ".json"), "w") as f:
            json.dump(res, f, indent=1)
    diffs = 0
    for mode in ("oidc", "local"):
        ta, tb = a[mode]["trace"], b[mode]["trace"]
        if len(ta) != len(tb):
            print(f"{mode}: {len(ta)} Go steps, {len(tb)} Rust steps")
            diffs += 1
        for ea, eb in zip(ta, tb):
            for k in ea:
                if ea[k] != eb.get(k):
                    diffs += 1
                    print(f"{mode} [{ea['note']}] {ea['request']}: {k} differs")
                    if k != "body":
                        print(f"   go:   {ea[k]}\n   rust: {eb.get(k)}")
        for part in ("db", "log"):
            if a[mode][part] != b[mode][part]:
                diffs += 1
                sa, sb = set(a[mode][part]), set(b[mode][part])
                print(f"{mode} {part} differs:")
                for line in sorted(sa - sb)[:15]:
                    print("   go only:   " + line[:300])
                for line in sorted(sb - sa)[:15]:
                    print("   rust only: " + line[:300])
    n = sum(len(a[m]["trace"]) for m in a)
    print(f"{n} steps compared; {diffs} differences; traces in {work}")
    sys.exit(1 if diffs else 0)


if __name__ == "__main__":
    main()
