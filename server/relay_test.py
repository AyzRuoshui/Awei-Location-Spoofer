#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""awei-relay 环回自测：对 127.0.0.1:17520 跑完整协议流程。全部 PASS 即验收通过。"""
import json
import os
import socket
import struct
import sys
import time

HOST = "127.0.0.1"
PORT = int(os.environ.get("AWEL_PORT", "17520"))


def recv_exact(s, n):
    buf = b""
    while len(buf) < n:
        c = s.recv(n - len(buf))
        if not c:
            raise EOFError("EOF waiting %d bytes" % (n - len(buf)))
        buf += c
    return buf


def read_frame(s):
    (n,) = struct.unpack(">I", recv_exact(s, 4))
    body = recv_exact(s, n)
    return body[0], body[1:]


def read_json(s):
    t, payload = read_frame(s)
    assert t == 0x01, "expect JSON frame, got type=%d" % t
    return json.loads(payload.decode("utf-8"))


def send_json(s, obj):
    d = json.dumps(obj, separators=(",", ":")).encode("utf-8")
    s.sendall(struct.pack(">IB", 1 + len(d), 0x01) + d)


def conn():
    s = socket.create_connection((HOST, PORT), timeout=10)
    s.settimeout(10)
    return s


results = []


def check(name, cond, detail=""):
    results.append((name, bool(cond)))
    print("[%s] %s %s" % ("PASS" if cond else "FAIL", name, detail))


# ---- 1. 远程端注册 ----
devid = "testdev-selftest-001"
ra = conn()
send_json(ra, {"t": "reg", "devid": devid, "ver": "1"})
j = read_json(ra)
check("reg_ok 返回", j.get("t") == "reg_ok", str(j))
rid = j.get("id", "")
check("ID 是 6 位数字", len(str(rid)) == 6 and str(rid).isdigit(), "id=%s" % rid)

# ---- 2. badid / 心跳 ----
mb = conn()
send_json(mb, {"t": "dial", "id": "000000", "device": "selftest"})
j = read_json(mb)
check("dial 未知 ID → badid", j.get("t") == "dial_fail" and j.get("reason") == "badid", str(j))
mb.close()

send_json(ra, {"t": "ping"})
j = read_json(ra)
check("ping → pong", j.get("t") == "pong", str(j))

# ---- 3. 拨通 + 透传 + 时序 ----
ma = conn()
send_json(ma, {"t": "dial", "id": rid, "device": "selftest-master"})
j = read_json(ma)
check("dial_ok 返回", j.get("t") == "dial_ok", str(j))
j = read_json(ra)
check("远程端收到 incoming", j.get("t") == "incoming" and j.get("app") == "selftest-master", str(j))

ma.sendall(b"HELLO-MASTER-TO-REMOTE")
data = recv_exact(ra, len(b"HELLO-MASTER-TO-REMOTE"))
check("透传 主→远", data == b"HELLO-MASTER-TO-REMOTE", repr(data))
ra.sendall(b"DATA-REMOTE-TO-MASTER")
data = recv_exact(ma, len(b"DATA-REMOTE-TO-MASTER"))
check("透传 远→主", data == b"DATA-REMOTE-TO-MASTER", repr(data))

# ---- 4. 会话中第二主端 → busy ----
mc = conn()
send_json(mc, {"t": "dial", "id": rid, "device": "second"})
j = read_json(mc)
check("会话中再拨 → busy", j.get("t") == "dial_fail" and j.get("reason") == "busy", str(j))
mc.close()

# ---- 5. 主端断开 → 远程端被拆除（EOF），注册摘除 ----
ma.close()
try:
    tail = ra.recv(4096)
    check("主端断开后远程端收到 EOF", tail == b"", repr(tail))
except socket.timeout:
    check("主端断开后远程端收到 EOF", False, "10s 未断开")

# ---- 6. 同 devid 重连 → ID 稳定；离线期间拨号 → offline ----
mo = conn()
send_json(mo, {"t": "dial", "id": rid, "device": "while-offline"})
j = read_json(mo)
check("离线拨号 → offline", j.get("t") == "dial_fail" and j.get("reason") == "offline", str(j))
mo.close()

ra2 = conn()
send_json(ra2, {"t": "reg", "devid": devid, "ver": "1"})
j = read_json(ra2)
check("重连后 ID 稳定", j.get("t") == "reg_ok" and j.get("id") == rid, "old=%s new=%s" % (rid, j.get("id")))
ra2.close()

# ---- 汇总 ----
fails = [n for n, ok in results if not ok]
print("\n===== %d/%d PASS%s =====" % (
    len(results) - len(fails), len(results),
    ("  FAILED: " + ", ".join(fails)) if fails else ""))
sys.exit(1 if fails else 0)
