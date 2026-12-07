#!/usr/bin/env python3
"""Compares the Go and Rust servers' connection timeouts and limits.

Runs both servers at once on the fixture data and drives each with raw
sockets: headers sent too slowly, a body that stalls, idle keep-alive
connections, oversized headers, a live stream held open past the write
timeout, and a slow upload that keeps moving. Takes a little over a minute.

Usage: timeout-compare.py [GO_BINARY RUST_BINARY]
"""

import concurrent.futures
import json
import os
import socket
import sys
import tempfile
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import bench  # noqa: E402

HERE = os.path.dirname(os.path.abspath(__file__))
GO = os.path.join(HERE, "bin/selfpush-go")
RUST = os.path.join(HERE, "../selfpush-server/target/debug/selfpush-rs")
PHONE = "Authorization: Bearer fixture-phone-token\r\n"


def connect(port):
    s = socket.create_connection(("127.0.0.1", port), timeout=90)
    return s


def read_all(s, until=90):
    """Reads until the server closes; returns (bytes, seconds, how it ended)."""
    t0 = time.monotonic()
    data = b""
    try:
        while True:
            left = until - (time.monotonic() - t0)
            if left <= 0:
                raise socket.timeout
            s.settimeout(left)
            chunk = s.recv(65536)
            if not chunk:
                return data, time.monotonic() - t0, "closed"
            data += chunk
    except socket.timeout:
        return data, time.monotonic() - t0, "still open"
    except ConnectionResetError:
        return data, time.monotonic() - t0, "reset"


def status_line(data):
    return data.split(b"\r\n", 1)[0].decode(errors="replace") if data else ""


def seconds(t):
    """Rounds to the nearest whole second, the precision the timeouts have."""
    return round(t)


def slow_headers(port):
    s = connect(port)
    s.sendall(b"GET /healthz HTTP/1.1\r\nHost: x\r\n")
    data, t, how = read_all(s, 20)
    return {"status": status_line(data), "after_s": seconds(t), "end": how}


def stalled_body(port):
    s = connect(port)
    s.sendall(b"POST /login HTTP/1.1\r\nHost: x\r\nContent-Type: application/x-www-form-urlencoded\r\n"
              b"Content-Length: 100\r\n\r\nusername=a")
    data, t, how = read_all(s, 30)
    return {"status": status_line(data), "after_s": seconds(t), "end": how}


def idle(port, wait):
    s = connect(port)
    s.sendall(b"GET /healthz HTTP/1.1\r\nHost: x\r\n\r\n")
    s.settimeout(5)
    first = s.recv(65536)
    time.sleep(wait)
    try:
        s.sendall(b"GET /healthz HTTP/1.1\r\nHost: x\r\nConnection: close\r\n\r\n")
        data, _, how = read_all(s, 10)
    except (BrokenPipeError, ConnectionResetError):
        data, how = b"", "reset"
    return {"first": status_line(first), "second": status_line(data), "end": how}


def big_headers(port, size):
    s = connect(port)
    s.sendall(b"GET /healthz HTTP/1.1\r\nHost: x\r\nX-Big: " + b"a" * size + b"\r\n\r\n")
    data, _, how = read_all(s, 10)
    head, _, body = data.partition(b"\r\n\r\n")
    return {"status": status_line(data), "end": how}


def live_held(port):
    s = connect(port)
    s.sendall(b"GET /api/v1/live HTTP/1.1\r\nHost: x\r\n" + PHONE.encode() + b"\r\n")
    data, t, how = read_all(s, 31)
    return {"status": status_line(data), "pinged": b": ping" in data, "end": how}


def slow_upload(port):
    # Reserve an upload of 40 bytes, then send it 4 bytes every 2 seconds.
    s = connect(port)
    body = json.dumps({"file_name": "slow.txt", "size": 40, "media_type": "text/plain"}).encode()
    s.sendall(b"POST /api/v1/uploads HTTP/1.1\r\nHost: x\r\n" + PHONE.encode() +
              b"Content-Type: application/json\r\nConnection: close\r\nContent-Length: " +
              str(len(body)).encode() + b"\r\n\r\n" + body)
    data, _, _ = read_all(s, 10)
    try:
        up = json.loads(data.partition(b"\r\n\r\n")[2])
        uid = up["upload"]["id"] if "upload" in up else up["id"]
    except (ValueError, KeyError):
        return {"reserve": status_line(data)}
    s = connect(port)
    s.sendall(f"PUT /api/v1/uploads/{uid}/content HTTP/1.1\r\nHost: x\r\n{PHONE}"
              "Content-Type: application/octet-stream\r\nConnection: close\r\nContent-Length: 40\r\n\r\n".encode())
    for _ in range(10):
        time.sleep(2)
        s.sendall(b"abcd")
    data, _, how = read_all(s, 20)
    return {"status": status_line(data), "end": how}


CHECKS = [
    ("headers sent too slowly", slow_headers),
    ("body stalls", stalled_body),
    ("idle 6 s, then a request", lambda p: idle(p, 6)),
    ("idle 61 s, then a request", lambda p: idle(p, 61)),
    ("headers of 16 KiB", lambda p: big_headers(p, 16 << 10)),
    ("headers of 24 KiB", lambda p: big_headers(p, 24 << 10)),
    ("live stream past 15 s", live_held),
    ("upload taking 20 s", slow_upload),
]


def run_all(binary):
    root = tempfile.mkdtemp(prefix="timeout-compare-")
    port = bench.free_port()
    proc, _ = bench.start(binary, bench.fresh_data(root), port)
    try:
        with concurrent.futures.ThreadPoolExecutor(len(CHECKS)) as pool:
            futures = {name: pool.submit(fn, port) for name, fn in CHECKS}
            out = {}
            for name, f in futures.items():
                out[name] = f.result()
                print(f"  {os.path.basename(binary)}: {name} done", file=sys.stderr, flush=True)
            return out
    finally:
        proc.terminate()
        proc.wait()


def main():
    go, rust = (sys.argv[1], sys.argv[2]) if len(sys.argv) == 3 else (GO, RUST)
    with concurrent.futures.ThreadPoolExecutor(2) as pool:
        a, b = pool.submit(run_all, go), pool.submit(run_all, rust)
        a, b = a.result(), b.result()
    diffs = 0
    for name, _ in CHECKS:
        same = a[name] == b[name]
        diffs += not same
        print(f"{'same' if same else 'DIFF'}  {name:<28} {a[name]}")
        if not same:
            print(f"      rust: {b[name]}")
    print(f"{len(CHECKS)} checks; {diffs} differences")
    sys.exit(1 if diffs else 0)


if __name__ == "__main__":
    main()
