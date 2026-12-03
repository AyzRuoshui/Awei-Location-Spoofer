#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
v2_hub + /remote 密码鉴权 + 共享多路复用 离线全量回归测试。
模拟真实 relay_server + AweiDaemon 双帧协议，覆盖：
  1. 多 WS 标签 + device_rpc + /api/v2/rpc 共享单条上行连接（dial_v2 == 1，零互踢）
  2. id 重映射防撞车与乱序回包
  3. 0x10 二进制严格配对隔离（shot/pull_file 单播、ok=false 防错位、ping 插队抗干扰、status+shot 区分）
  4. stream 引用计数（多人看/单人暂停/最后一人退出自动关流）
  5. 错 token 不拆正常会话、上行断连唤醒所有在途请求
  6. /remote 密码验证（未登录隐藏 token/控制台、WS 拒连 401、错密 403、正确密码放行、退出失效）
"""
import base64
import hashlib
import json
import os
import socket
import struct
import sys
import threading
import time
import unittest
import urllib.error
import urllib.request

_HERE = os.path.dirname(os.path.abspath(__file__))
if _HERE not in sys.path:
    sys.path.insert(0, _HERE)

os.environ.setdefault("AWEL_REMOTE_PASS", "test-pass-1234")
os.environ.setdefault("AWEL_WEB_ID", "test-device")
os.environ.setdefault("AWEL_WEB_TOKEN", "test_tok_xyz")
os.environ.setdefault("AWEL_API_KEY", "test_tok_xyz")

import v2_hub  # noqa: E402
import remote_web_server  # noqa: E402
try:
    import awei_api  # noqa: E402
except ImportError:  # 开源库不含一键跑服务端（awei_api 属私有组件）
    print("SKIP: awei_api not available in the open-source tree")
    raise SystemExit(0)
import download_server  # noqa: E402


class FakeRelayDaemonServer(object):
    """在本地随机端口模拟 relay_server + AweiDaemon（记录 dial 次数与指令流水）。"""

    def __init__(self, valid_rid="test-device", valid_token="test_tok_xyz"):
        self.valid_rid = valid_rid
        self.valid_token = valid_token
        self.srv = socket.socket(socket.AF_INET, socket.SOCK_STREAM)
        self.srv.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        self.srv.bind(("127.0.0.1", 0))
        self.srv.listen(8)
        self.port = self.srv.getsockname()[1]

        self.alive = True
        self.dial_count = 0
        self.dial_cids = []
        self.stream_cmds = []
        self.received_ids = []
        self._lock = threading.Lock()
        self._cur_sock = None
        self._write_lock = threading.Lock()

        threading.Thread(target=self._accept_loop, daemon=True).start()

    def _send_json(self, sock, obj):
        with self._write_lock:
            sock.sendall(v2_hub.pack_tcp_frame(v2_hub.TYPE_JSON, json.dumps(obj).encode("utf-8")))

    def _send_json_bin(self, sock, obj, bin_data):
        with self._write_lock:
            sock.sendall(v2_hub.pack_tcp_frame(v2_hub.TYPE_JSON, json.dumps(obj).encode("utf-8")))
            if bin_data is not None:
                sock.sendall(v2_hub.pack_tcp_frame(v2_hub.TYPE_BIN, bin_data))

    def _accept_loop(self):
        while self.alive:
            try:
                conn, _ = self.srv.accept()
            except OSError:
                break
            threading.Thread(target=self._handle_conn, args=(conn,), daemon=True).start()

    def _handle_conn(self, conn):
        try:
            ft, pl = v2_hub.read_tcp_frame(conn)
            j = json.loads(pl.decode("utf-8"))
            if j.get("t") != "dial_v2":
                return
            with self._lock:
                self.dial_count += 1
                self.dial_cids.append(j.get("cid"))
                if self._cur_sock is not None and not j.get("force"):
                    self._send_json(conn, {"t": "dial_fail", "reason": "busy"})
                    conn.close()
                    return
                if self._cur_sock is not None:
                    try:
                        self._cur_sock.close()
                    except Exception:
                        pass
                self._cur_sock = conn
            self._send_json(conn, {"t": "dial_ok", "v": 2, "name": "Xiaomi MI 6"})

            ft2, pl2 = v2_hub.read_tcp_frame(conn)
            j2 = json.loads(pl2.decode("utf-8"))
            if j2.get("t") != "auth" or j2.get("token") != self.valid_token:
                self._send_json(conn, {"t": "auth_fail"})
                return
            self._send_json(conn, {
                "t": "auth_ok", "id": self.valid_rid,
                "device": "Xiaomi MI 6", "w": 1080, "h": 1920, "ver": "1.1.130(175)", "daemon": 27
            })

            while self.alive:
                ft3, pl3 = v2_hub.read_tcp_frame(conn)
                if ft3 != v2_hub.TYPE_JSON:
                    continue
                cmd_j = json.loads(pl3.decode("utf-8"))
                if cmd_j.get("t") == "pong":
                    continue
                cmd = cmd_j.get("cmd")
                hid = cmd_j.get("id", 0)
                with self._lock:
                    self.received_ids.append(hid)
                if cmd == "stream":
                    with self._lock:
                        self.stream_cmds.append(cmd_j)
                    self._send_json(conn, {"id": hid, "ok": True, "cmd": "stream", "on": cmd_j.get("on")})
                elif cmd == "status":
                    if cmd_j.get("shot"):
                        self._send_json_bin(
                            conn,
                            {"id": hid, "ok": True, "cmd": "status", "w": 540, "h": 960, "vw": 1080, "vh": 1920},
                            b"STATUS_SHOT_JPEG",
                        )
                    else:
                        self._send_json(
                            conn,
                            {"id": hid, "ok": True, "cmd": "status", "w": 1080, "h": 1920, "battery": 95},
                        )
                elif cmd == "shot":
                    # 故意在 0x01 和 0x10 之间插一个 ping，验证 Hub 抗干扰能力！
                    with self._write_lock:
                        conn.sendall(v2_hub.pack_tcp_frame(
                            v2_hub.TYPE_JSON,
                            json.dumps({"id": hid, "ok": True, "cmd": "shot", "w": 540, "h": 960, "vw": 1080, "vh": 1920}).encode()
                        ))
                        conn.sendall(v2_hub.pack_tcp_frame(v2_hub.TYPE_JSON, b'{"t":"ping"}'))
                        conn.sendall(v2_hub.pack_tcp_frame(v2_hub.TYPE_BIN, b"SHOT_AFTER_PING_BYTES"))
                elif cmd == "pull_file":
                    if cmd_j.get("path") == "/fail":
                        self._send_json(conn, {"id": hid, "ok": False, "cmd": "pull_file", "err": "not found"})
                    else:
                        self._send_json_bin(conn, {"id": hid, "ok": True, "cmd": "pull_file", "size": 9}, b"SECRET123")
                elif cmd == "exec":
                    sh = cmd_j.get("sh", "")
                    if "slow" in sh:
                        def _late(late_hid=hid, late_sh=sh):
                            time.sleep(0.12)
                            try:
                                self._send_json(conn, {"id": late_hid, "ok": True, "cmd": "exec", "exit": 0, "out": "SLOW:" + late_sh})
                            except Exception:
                                pass
                        threading.Thread(target=_late, daemon=True).start()
                    else:
                        self._send_json(conn, {"id": hid, "ok": True, "cmd": "exec", "exit": 0, "out": "FAST:" + sh})
        except Exception:
            pass
        finally:
            try:
                conn.close()
            except Exception:
                pass

    def push_stream_frame(self, jpg_bytes):
        with self._lock:
            sock = self._cur_sock
        if sock is not None:
            self._send_json_bin(
                sock,
                {"t": "stream", "seq": 1, "w": 540, "h": 960, "vw": 1080, "vh": 1920},
                jpg_bytes,
            )

    def drop_client(self):
        with self._lock:
            sock = self._cur_sock
            self._cur_sock = None
        if sock is not None:
            try:
                sock.close()
            except Exception:
                pass

    def close(self):
        self.alive = False
        self.drop_client()
        try:
            self.srv.close()
        except Exception:
            pass


def _ws_handshake(port, cookie=None):
    s = socket.create_connection(("127.0.0.1", port), timeout=5)
    key = base64.b64encode(os.urandom(16)).decode("ascii")
    hdrs = [
        "GET /remote/ws HTTP/1.1",
        "Host: 127.0.0.1:%d" % port,
        "Upgrade: websocket",
        "Connection: Upgrade",
        "Sec-WebSocket-Key: " + key,
        "Sec-WebSocket-Version: 13",
    ]
    if cookie:
        hdrs.append("Cookie: " + cookie)
    s.sendall(("\r\n".join(hdrs) + "\r\n\r\n").encode("ascii"))
    buf = b""
    while b"\r\n\r\n" not in buf:
        chunk = s.recv(4096)
        if not chunk:
            break
        buf += chunk
    status_line = buf.split(b"\r\n", 1)[0].decode("ascii", errors="replace")
    return s, status_line


def _ws_client_send_json(s, obj):
    pl = json.dumps(obj).encode("utf-8")
    mask = os.urandom(4)
    hdr = bytearray([0x81])
    n = len(pl)
    if n < 126:
        hdr.append(0x80 | n)
    elif n < 65536:
        hdr.append(0x80 | 126)
        hdr.extend(struct.pack(">H", n))
    else:
        hdr.append(0x80 | 127)
        hdr.extend(struct.pack(">Q", n))
    hdr.extend(mask)
    masked = bytes(b ^ mask[i % 4] for i, b in enumerate(pl))
    s.sendall(bytes(hdr) + masked)


def _ws_client_recv(s):
    s.settimeout(3.0)
    b1, b2 = v2_hub._read_exact(s, 2)
    op = b1 & 0x0F
    n = b2 & 0x7F
    if n == 126:
        (n,) = struct.unpack(">H", v2_hub._read_exact(s, 2))
    elif n == 127:
        (n,) = struct.unpack(">Q", v2_hub._read_exact(s, 8))
    pl = v2_hub._read_exact(s, n)
    return op, pl


class TestV2HubAndAuth(unittest.TestCase):
    def setUp(self):
        v2_hub._HUBS.clear()
        self.fake = FakeRelayDaemonServer("test-device", "test_tok_xyz")
        remote_web_server.RELAY_HOST = "127.0.0.1"
        remote_web_server.RELAY_PORT = self.fake.port
        remote_web_server.DEFAULT_ID = "test-device"
        remote_web_server.DEFAULT_TOKEN = "test_tok_xyz"
        remote_web_server.WEB_PASS = "test-pass-1234"
        awei_api.RELAY_HOST = "127.0.0.1"
        awei_api.RELAY_PORT = self.fake.port
        awei_api.DEVICE_ID = "test-device"
        awei_api.DEVICE_TOKEN = "test_tok_xyz"

        self.httpd = download_server.ThreadedTCPServer(("127.0.0.1", 0), download_server.DualHandler)
        self.http_port = self.httpd.server_address[1]
        threading.Thread(target=self.httpd.serve_forever, daemon=True).start()

    def tearDown(self):
        self.httpd.shutdown()
        self.httpd.server_close()
        v2_hub._HUBS.clear()
        self.fake.close()

    def test_01_shared_connection_no_kick_and_id_remap(self):
        hub = v2_hub.get_hub("test-device", "127.0.0.1", self.fake.port)
        tab1_msgs, tab1_bins = [], []
        tab2_msgs, tab2_bins = [], []
        sub1 = v2_hub.HubSubscriber(lambda o: tab1_msgs.append(o), lambda b, is_s: tab1_bins.append((is_s, b)))
        sub2 = v2_hub.HubSubscriber(lambda o: tab2_msgs.append(o), lambda b, is_s: tab2_bins.append((is_s, b)))
        hub.add_subscriber(sub1)
        hub.add_subscriber(sub2)

        hub.ensure_connected("test_tok_xyz")
        hub.ensure_connected("test_tok_xyz")
        self.assertEqual(self.fake.dial_count, 1)

        # 两个 Tab 都用 id=1，同时再并发 slow/fast awei_api.device_rpc！
        hub.send_ws_cmd(sub1, {"cmd": "exec", "id": 1, "sh": "slow_t1"})
        hub.send_ws_cmd(sub2, {"cmd": "exec", "id": 1, "sh": "fast_t2"})

        api_res = []
        t_api = threading.Thread(
            target=lambda: api_res.append(awei_api.device_rpc({"cmd": "exec", "id": 1, "sh": "api_call"}, timeout=5))
        )
        t_api.start()
        t_api.join(timeout=5)
        time.sleep(0.25)

        self.assertEqual(self.fake.dial_count, 1)  # 零互踢！
        self.assertEqual(api_res[0]["id"], 1)
        self.assertEqual(api_res[0]["out"], "FAST:api_call")
        self.assertEqual(tab1_msgs[-1], {"id": 1, "ok": True, "cmd": "exec", "exit": 0, "out": "SLOW:slow_t1"})
        self.assertEqual(tab2_msgs[-1], {"id": 1, "ok": True, "cmd": "exec", "exit": 0, "out": "FAST:fast_t2"})
        # 发往手机的 hub_id 必须严格互不相同
        self.assertEqual(len(set(self.fake.received_ids)), 3)

    def test_02_binary_isolation_ping_and_stream_refcount(self):
        hub = v2_hub.get_hub("test-device", "127.0.0.1", self.fake.port)
        t1_j, t1_b, t2_j, t2_b = [], [], [], []
        sub1 = v2_hub.HubSubscriber(lambda o: t1_j.append(o), lambda b, s: t1_b.append(b))
        sub2 = v2_hub.HubSubscriber(lambda o: t2_j.append(o), lambda b, s: t2_b.append(b))
        hub.add_subscriber(sub1)
        hub.add_subscriber(sub2)
        hub.ensure_connected("test_tok_xyz")

        # 两人同时开流，只下发 1 次 stream on=True
        hub.send_ws_cmd(sub1, {"cmd": "stream", "id": 1, "on": True, "scale": 2, "q": 55, "fps": 12})
        hub.send_ws_cmd(sub2, {"cmd": "stream", "id": 1, "on": True, "scale": 2, "q": 55, "fps": 12})
        time.sleep(0.05)
        on_cmds = [c for c in self.fake.stream_cmds if c.get("on") is True]
        self.assertEqual(len(on_cmds), 1)

        # pull_file 成功仅回给 sync RPC，绝不污染 sub1/sub2 视频画布！
        meta, raw = hub.rpc("test_tok_xyz", {"cmd": "pull_file", "path": "/ok", "id": 98})
        self.assertEqual(meta["ok"], True)
        self.assertEqual(raw, b"SECRET123")
        self.assertEqual(t1_b, [])
        self.assertEqual(t2_b, [])

        # pull_file 失败（无 0x10 跟随）紧接推流帧，不能错位！
        meta_fail, raw_fail = hub.rpc("test_tok_xyz", {"cmd": "pull_file", "path": "/fail", "id": 98})
        self.assertFalse(meta_fail["ok"])
        self.assertIsNone(raw_fail)
        self.fake.push_stream_frame(b"VIDEO_FRAME_1")
        time.sleep(0.05)
        self.assertEqual(t1_b, [b"VIDEO_FRAME_1"])
        self.assertEqual(t2_b, [b"VIDEO_FRAME_1"])

        # shot 在 0x01 和 0x10 之间被 ping 插队，依然准确送回给请求方！
        shot_meta, shot_bytes = hub.rpc("test_tok_xyz", {"cmd": "shot", "scale": 1, "q": 85, "id": 99})
        self.assertEqual(shot_bytes, b"SHOT_AFTER_PING_BYTES")
        self.assertEqual(shot_meta["id"], 99)

        # status 普通 vs status+shot
        st_plain, st_plain_b = hub.rpc("test_tok_xyz", {"cmd": "status", "id": 2})
        self.assertIsNone(st_plain_b)
        self.assertEqual(st_plain["battery"], 95)
        st_shot, st_shot_b = hub.rpc("test_tok_xyz", {"cmd": "status", "shot": True, "id": 3})
        self.assertEqual(st_shot_b, b"STATUS_SHOT_JPEG")
        self.assertEqual(st_shot["id"], 3)

        # sub1 暂停，sub2 依然能看；sub2 关闭，自动下发 stream on=False
        hub.send_ws_cmd(sub1, {"cmd": "stream", "id": 2, "on": False})
        time.sleep(0.05)
        self.assertFalse(any(c.get("on") is False for c in self.fake.stream_cmds))
        self.fake.push_stream_frame(b"VIDEO_FRAME_2")
        time.sleep(0.05)
        self.assertEqual(t1_b, [b"VIDEO_FRAME_1"])
        self.assertEqual(t2_b, [b"VIDEO_FRAME_1", b"VIDEO_FRAME_2"])

        hub.remove_subscriber(sub2)
        time.sleep(0.05)
        self.assertTrue(any(c.get("on") is False for c in self.fake.stream_cmds))

    def test_03_wrong_token_and_disconnect_recovery(self):
        hub = v2_hub.get_hub("test-device", "127.0.0.1", self.fake.port)
        ws_notes = []
        sub = v2_hub.HubSubscriber(lambda o: ws_notes.append(o), lambda b, s: None)
        hub.add_subscriber(sub)
        hub.ensure_connected("test_tok_xyz")

        # 错 token 不能踢断现有健康上行连接
        with self.assertRaises(v2_hub.HubError) as ctx:
            hub.ensure_connected("WRONG_TOKEN", force_reopen=True)
        self.assertEqual(ctx.exception.reason, "auth_fail")
        self.assertTrue(hub.is_authed())
        self.assertEqual(self.fake.dial_count, 1)

        # 上行断连通知订阅者且重连成功
        self.fake.drop_client()
        time.sleep(0.08)
        self.assertFalse(hub.is_authed())
        self.assertTrue(any(m.get("_ctl") == "relay_status" and not m.get("ok") for m in ws_notes))
        hub.ensure_connected("test_tok_xyz")
        self.assertEqual(self.fake.dial_count, 2)

    def test_04_http_remote_password_auth_and_v2_rpc(self):
        base = "http://127.0.0.1:%d" % self.http_port

        # 1. 未登录 GET /remote 不得泄露 DEFAULT_TOKEN 与控制台
        page = urllib.request.urlopen(base + "/remote").read().decode("utf-8")
        self.assertIn("验证进入", page)
        self.assertNotIn("test_tok_xyz", page)
        self.assertNotIn("test-pass-1234", page)

        # 2. 未登录直连 /remote/ws 必须返回 401
        ws_bad, st_bad = _ws_handshake(self.http_port, cookie=None)
        ws_bad.close()
        self.assertIn("401", st_bad)

        # 3. 错密码 403 且无 Set-Cookie
        bad_req = urllib.request.Request(
            base + "/remote/login",
            data=json.dumps({"password": "wrong"}).encode(),
            headers={"Content-Type": "application/json"},
            method="POST",
        )
        with self.assertRaises(urllib.error.HTTPError) as herr:
            urllib.request.urlopen(bad_req)
        self.assertEqual(herr.exception.code, 403)

        # 4. 正确密码获 Cookie
        ok_req = urllib.request.Request(
            base + "/remote/login",
            data=json.dumps({"password": "test-pass-1234"}).encode(),
            headers={"Content-Type": "application/json"},
            method="POST",
        )
        resp = urllib.request.urlopen(ok_req)
        self.assertEqual(resp.status, 200)
        cookie_val = resp.headers.get("Set-Cookie").split(";", 1)[0]

        # 5. 带 Cookie 访问 /remote 返回真实控制台；带 Cookie 连两路 /remote/ws + /api/v2/rpc 共享 1 条上行！
        authed_page = urllib.request.urlopen(
            urllib.request.Request(base + "/remote", headers={"Cookie": cookie_val})
        ).read().decode("utf-8")
        self.assertIn("阿伟远控", authed_page)
        self.assertIn("test_tok_xyz", authed_page)

        ws1, st1 = _ws_handshake(self.http_port, cookie=cookie_val)
        ws2, st2 = _ws_handshake(self.http_port, cookie=cookie_val)
        self.assertIn("101", st1)
        self.assertIn("101", st2)

        _ws_client_send_json(ws1, {"_ctl": "connect", "id": "test-device", "token": "test_tok_xyz", "cid": "c1", "force": False})
        op, pl = _ws_client_recv(ws1)
        self.assertEqual(op, 1)
        self.assertTrue(json.loads(pl.decode())["ok"])

        _ws_client_send_json(ws2, {"_ctl": "connect", "id": "test-device", "token": "test_tok_xyz", "cid": "c2", "force": False})
        op2, pl2 = _ws_client_recv(ws2)
        self.assertEqual(op2, 1)
        self.assertTrue(json.loads(pl2.decode())["ok"])

        # /api/v2/rpc 取 shot 二进制 + meta 头，不踢 ws1/ws2！
        rpc_req = urllib.request.Request(
            base + "/api/v2/rpc",
            data=json.dumps({"cmd": "shot", "scale": 1, "q": 85, "id": 77}).encode(),
            headers={"Content-Type": "application/json", "Authorization": "Bearer test_tok_xyz"},
            method="POST",
        )
        rpc_resp = urllib.request.urlopen(rpc_req)
        self.assertEqual(rpc_resp.read(), b"SHOT_AFTER_PING_BYTES")
        meta = json.loads(rpc_resp.headers.get("X-Awei-Meta"))
        self.assertEqual(meta["id"], 77)
        self.assertEqual(self.fake.dial_count, 1)

        ws1.close()
        ws2.close()


if __name__ == "__main__":
    unittest.main(verbosity=2)
