#!/usr/bin/env python3
"""Benchmarks the Go and Rust servers on the same requests and data.

Builds both as the release does, starts each on a copy of the fixture data,
and drives each scenario with loadgen at 1 and 32 concurrent workers. Also
reports startup time, memory and binary size. Writes bench-results.json and a
Markdown table to stdout.

Usage: bench.py [SECONDS_PER_RUN]
"""

import json
import os
import shutil
import socket
import sqlite3
import subprocess
import sys
import tempfile
import time
import http.client

HERE = os.path.dirname(os.path.abspath(__file__))
REPO = os.path.abspath(os.path.join(HERE, "../.."))
BIN = os.path.join(HERE, "bin")
GO = os.path.join(BIN, "selfpush-go-release")
RUST = os.path.join(REPO, "rust/selfpush-server/target/release/selfpush-rs")
LOADGEN = os.path.join(BIN, "loadgen")
SECONDS = 8

SESSION = "Cookie: selfpush_session=fixture-session-token"
PHONE = "Authorization: Bearer fixture-phone-token"
DEVICE = "BQH6KQCTL33YAMAZ3JSQ2WORAC"
SCENARIOS = [
    ("health check", "GET", "/healthz", [], ""),
    ("static CSS", "GET", "/style.css", [], ""),
    ("login page", "GET", "/login", [], ""),
    ("inbox page (signed in)", "GET", "/inbox", [SESSION], ""),
    ("push list API", "GET", "/api/v1/pushes?limit=50", [PHONE], ""),
    ("who am I API", "GET", "/api/v1/me", [PHONE], ""),
    ("device update API (write)", "PUT", f"/api/v1/devices/{DEVICE}/color",
     [PHONE, "Content-Type: application/json"], '{"color": "blue"}'),
]
WORKERS = [1, 32]


def build():
    subprocess.run(["go", "build", "-trimpath", "-ldflags=-s -w", "-o", GO, "./cmd/server"],
                   cwd=REPO, check=True, env={**os.environ, "CGO_ENABLED": "0"})
    subprocess.run(["cargo", "build", "--release", "--bin", "selfpush-rs"],
                   cwd=os.path.join(REPO, "rust/selfpush-server"), check=True)


def free_port():
    with socket.socket() as s:
        s.bind(("127.0.0.1", 0))
        return s.getsockname()[1]


def fresh_data(root):
    data = os.path.join(root, "data")
    shutil.rmtree(data, ignore_errors=True)
    os.makedirs(data)
    shutil.copy(os.path.join(HERE, "template/app.db"), data)
    shutil.copytree(os.path.join(HERE, "template/attachments"), os.path.join(data, "attachments"))
    now = int(time.time())
    db = sqlite3.connect(os.path.join(data, "app.db"))
    db.executescript(f"""UPDATE sessions SET created_at={now}, last_seen_at={now}, expires_at={now}+2592000;
      UPDATE devices SET last_seen_at={now};
      UPDATE uploads SET expires_at={now}+(expires_at-created_at), created_at={now};""")
    db.commit()
    db.close()
    return data


def rss_kb(pid, field):
    for line in open(f"/proc/{pid}/status"):
        if line.startswith(field + ":"):
            return int(line.split()[1])
    return 0


def start(binary, data, port):
    env = {**os.environ, "APP_LISTEN_ADDR": f"127.0.0.1:{port}", "APP_PUBLIC_URL": f"http://127.0.0.1:{port}",
           "APP_DATA_DIR": data, "APP_LOGIN_MODE": "local"}
    t0 = time.perf_counter()
    proc = subprocess.Popen([binary], env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    while True:
        try:
            c = http.client.HTTPConnection("127.0.0.1", port, timeout=1)
            c.request("GET", "/readyz")
            if c.getresponse().status == 200:
                break
        except OSError:
            pass
        if time.perf_counter() - t0 > 20:
            raise SystemExit("server did not start")
        time.sleep(0.002)
    return proc, (time.perf_counter() - t0) * 1000


def load(port, method, path, headers, body, workers, seconds):
    args = [LOADGEN, "-url", f"http://127.0.0.1:{port}{path}", "-method", method,
            "-c", str(workers), "-d", f"{seconds}s"]
    for h in headers:
        args += ["-H", h]
    if body:
        args += ["-body", body]
    return json.loads(subprocess.run(args, capture_output=True, text=True, check=True).stdout)


def run(name, binary, root):
    port = free_port()
    proc, startup = start(binary, fresh_data(root), port)
    result = {"startup_ms": startup, "idle_rss_kb": rss_kb(proc.pid, "VmRSS"),
              "binary_kb": os.path.getsize(binary) // 1024, "scenarios": {}}
    try:
        for scen, method, path, headers, body in SCENARIOS:
            load(port, method, path, headers, body, 8, 1)  # warm up
            for w in WORKERS:
                r = load(port, method, path, headers, body, w, SECONDS)
                result["scenarios"][f"{scen} @{w}"] = r
                print(f"{name:4} {scen:28} c={w:<3} {r['rps']:9.0f} req/s  p50 {r['p50_ms']:6.2f} ms"
                      f"  p99 {r['p99_ms']:6.2f} ms  {r['status']}", file=sys.stderr)
        result["peak_rss_kb"] = rss_kb(proc.pid, "VmHWM")
    finally:
        proc.terminate()
        proc.wait()
    return result


def main():
    global SECONDS
    if len(sys.argv) > 1:
        SECONDS = float(sys.argv[1])
    build()
    root = tempfile.mkdtemp(prefix="selfpush-bench-")
    results = {"go": run("go", GO, root), "rust": run("rust", RUST, root)}
    with open(os.path.join(HERE, "bench-results.json"), "w") as f:
        json.dump(results, f, indent=1)
    g, r = results["go"], results["rust"]
    print("| Scenario | Workers | Go req/s | Rust req/s | Rust/Go | Go p99 ms | Rust p99 ms |")
    print("|---|---:|---:|---:|---:|---:|---:|")
    for key in g["scenarios"]:
        a, b = g["scenarios"][key], r["scenarios"][key]
        scen, w = key.rsplit(" @", 1)
        print(f"| {scen} | {w} | {a['rps']:,.0f} | {b['rps']:,.0f} | {b['rps'] / a['rps']:.2f}x "
              f"| {a['p99_ms']:.2f} | {b['p99_ms']:.2f} |")
    print()
    print("| | Go | Rust |")
    print("|---|---:|---:|")
    print(f"| Startup to ready | {g['startup_ms']:.0f} ms | {r['startup_ms']:.0f} ms |")
    print(f"| Memory at idle | {g['idle_rss_kb'] / 1024:.1f} MiB | {r['idle_rss_kb'] / 1024:.1f} MiB |")
    print(f"| Peak memory | {g['peak_rss_kb'] / 1024:.1f} MiB | {r['peak_rss_kb'] / 1024:.1f} MiB |")
    print(f"| Binary size | {g['binary_kb'] / 1024:.1f} MiB | {r['binary_kb'] / 1024:.1f} MiB |")


if __name__ == "__main__":
    main()
