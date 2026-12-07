#!/usr/bin/env python3
"""Compares how the Go and Rust servers start, or refuse to start.

The recorded cases need a running server, so they cannot cover settings or
storage that stop the server at startup. This script starts both binaries with
each bad setting or damaged data folder below and compares the exit status and
the log lines (time removed, random codes masked). A server still running
after a few seconds counts as started; its startup log is compared too.

Usage: startup-compare.py [GO_BINARY RUST_BINARY]
"""

import json
import os
import re
import shutil
import socket
import sqlite3
import stat
import subprocess
import sys
import tempfile
import time

HERE = os.path.dirname(os.path.abspath(__file__))
GO = os.path.join(HERE, "bin/selfpush-go")
RUST = os.path.join(HERE, "../selfpush-server/target/debug/selfpush-rs")
OIDC = {"APP_OIDC_ISSUER": "https://auth.example.com", "APP_OIDC_CLIENT_ID": "selfpush",
        "APP_OIDC_CLIENT_SECRET": "test-client-secret-of-at-least-32-bytes",
        "APP_OIDC_ALLOWED_GROUPS": "selfpush"}


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


# Each case: name, settings, and a function that prepares the data folder.
def template(data):
    shutil.copy(os.path.join(HERE, "template/app.db"), data)


def schema(version):
    def prep(data):
        template(data)
        db = sqlite3.connect(os.path.join(data, "app.db"))
        db.execute(f"PRAGMA user_version = {version}")
        db.commit()
        db.close()
    return prep


def garbage(data):
    with open(os.path.join(data, "app.db"), "wb") as f:
        f.write(b"this is not a database" * 100)


def attachments_file(data):
    open(os.path.join(data, "attachments"), "w").close()


def attachments_readonly(data):
    os.makedirs(os.path.join(data, "attachments"))
    os.chmod(os.path.join(data, "attachments"), stat.S_IRUSR | stat.S_IXUSR)


def db_is_dir(data):
    os.makedirs(os.path.join(data, "app.db"))


def data_readonly(data):
    os.chmod(data, stat.S_IRUSR | stat.S_IXUSR)


CASES = [
    ("defaults on a new folder", {}, None),
    ("fixture data", {}, template),
    ("login mode wrong", {"APP_LOGIN_MODE": "ldap"}, None),
    ("login disabled", {"APP_LOGIN_MODE": "disabled"}, None),
    ("reset user in oidc mode", {"APP_LOGIN_MODE": "oidc", "APP_PASSWORD_RESET_USER": "admin", **OIDC}, None),
    ("reset user invalid", {"APP_PASSWORD_RESET_USER": "Bad Name!"}, None),
    ("reset user unknown", {"APP_PASSWORD_RESET_USER": "nobody"}, template),
    ("reset user known", {"APP_PASSWORD_RESET_USER": "ADMIN"}, template),
    ("private networks wrong", {"APP_PUSH_ALLOW_PRIVATE_NETWORKS": "maybe"}, None),
    ("private networks yes", {"APP_PUSH_ALLOW_PRIVATE_NETWORKS": "1"}, None),
    ("upload size zero", {"APP_UPLOAD_MAX_MB": "0"}, None),
    ("upload size text", {"APP_UPLOAD_MAX_MB": "ten"}, None),
    ("upload size too big", {"APP_UPLOAD_MAX_MB": "10241"}, None),
    ("upload size plus", {"APP_UPLOAD_MAX_MB": "+5"}, None),
    ("retention too long", {"APP_UPLOAD_RETENTION_DAYS": "3651"}, None),
    ("envelope retention", {"APP_ENVELOPE_RETENTION_DAYS": "31"}, None),
    ("listen no port", {"APP_LISTEN_ADDR": "127.0.0.1"}, None),
    ("listen port zero", {"APP_LISTEN_ADDR": "127.0.0.1:0"}, None),
    ("listen port name", {"APP_LISTEN_ADDR": "127.0.0.1:http"}, None),
    ("listen host name", {"APP_LISTEN_ADDR": "localhost:{port}"}, None),
    ("listen too many colons", {"APP_LISTEN_ADDR": "::1:{port}"}, None),
    ("listen ipv6", {"APP_LISTEN_ADDR": "[::1]:{port}"}, None),
    ("public url path", {"APP_PUBLIC_URL": "https://push.example.com/app"}, None),
    ("public url query", {"APP_PUBLIC_URL": "https://push.example.com/?x=1"}, None),
    ("public url user", {"APP_PUBLIC_URL": "https://me@push.example.com"}, None),
    ("public url scheme", {"APP_PUBLIC_URL": "ftp://push.example.com"}, None),
    ("public url port", {"APP_PUBLIC_URL": "https://push.example.com:70000"}, None),
    ("public url http", {"APP_PUBLIC_URL": "http://push.example.com"}, None),
    ("public url https", {"APP_PUBLIC_URL": "https://push.example.com/"}, None),
    ("oidc mode without issuer", {"APP_LOGIN_MODE": "oidc"}, None),
    ("oidc issuer when disabled", {"APP_LOGIN_MODE": "disabled", **OIDC}, None),
    ("oidc issuer http", {**OIDC, "APP_OIDC_ISSUER": "http://auth.example.com"}, None),
    ("oidc issuer query", {**OIDC, "APP_OIDC_ISSUER": "https://auth.example.com/?a=b"}, None),
    ("oidc no client id", {**OIDC, "APP_OIDC_CLIENT_ID": ""}, None),
    ("oidc two secrets", {**OIDC, "APP_OIDC_CLIENT_SECRET_FILE": "/nonexistent"}, None),
    ("oidc secret file missing", {**{k: v for k, v in OIDC.items() if k != "APP_OIDC_CLIENT_SECRET"},
                                  "APP_OIDC_CLIENT_SECRET_FILE": "/nonexistent/secret"}, None),
    ("oidc no secret", {k: v for k, v in OIDC.items() if k != "APP_OIDC_CLIENT_SECRET"}, None),
    ("oidc no groups", {**OIDC, "APP_OIDC_ALLOWED_GROUPS": " , "}, None),
    ("oidc no admin groups", {**OIDC}, None),
    ("database is garbage", {}, garbage),
    ("database from the future", {}, schema(99)),
    ("database is a folder", {}, db_is_dir),
    ("attachments is a file", {}, attachments_file),
    ("attachments read-only", {}, attachments_readonly),
    ("data folder read-only", {}, data_readonly),
]


def mask(line, data):
    try:
        rec = json.loads(line)
    except ValueError:
        return "RAW " + line
    rec.pop("time", None)
    if rec.get("msg") == "server started":
        rec.pop("version", None)
    text = json.dumps(rec, sort_keys=True).replace(data, "<data>")
    text = re.sub(r"\b[A-Z2-7]{4}(-[A-Z2-7]{4}){3,}\b", "<code>", text)
    text = re.sub(r"code=[A-Za-z0-9%-]+", "code=<code>", text)
    text = re.sub(r":\d{4,5}\b", ":<port>", text)
    text = re.sub(r"\.write-check-\d+", ".write-check-<n>", text)
    return text


def run(binary, case, work):
    name, env_extra, prep = case
    data = os.path.join(work, re.sub(r"\W+", "-", name))
    os.makedirs(data)
    if prep:
        prep(data)
    port = free_port()
    env = {k: v for k, v in os.environ.items() if not k.startswith("APP_")}
    env.update({"APP_LISTEN_ADDR": f"127.0.0.1:{port}", "APP_PUBLIC_URL": f"http://127.0.0.1:{port}",
                "APP_DATA_DIR": data})
    env.update({k: v.replace("{port}", str(port)) for k, v in env_extra.items()})
    proc = subprocess.Popen([binary], env=env, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
    try:
        out, _ = proc.communicate(timeout=3)
        status = proc.returncode
    except subprocess.TimeoutExpired:
        proc.terminate()
        out, _ = proc.communicate()
        status = "started"
    for root, dirs, _ in os.walk(work):
        for d in dirs:
            os.chmod(os.path.join(root, d), 0o755)
    return {"status": status, "log": [mask(line, data) for line in out.splitlines() if line.strip()]}


def main():
    go, rust = (sys.argv[1], sys.argv[2]) if len(sys.argv) == 3 else (GO, RUST)
    work = tempfile.mkdtemp(prefix="startup-compare-")
    diffs = 0
    for case in CASES:
        a = run(go, case, os.path.join(work, "go"))
        b = run(rust, case, os.path.join(work, "rust"))
        same = a == b
        diffs += not same
        print(f"{'same' if same else 'DIFF'}  {case[0]:<28} {a['status']}")
        if not same:
            print(f"   go:   {a['status']} {a['log']}\n   rust: {b['status']} {b['log']}")
    print(f"{len(CASES)} startups compared; {diffs} differences")
    sys.exit(1 if diffs else 0)


if __name__ == "__main__":
    main()
