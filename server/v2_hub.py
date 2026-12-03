#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
v2 控制通道多路复用中心（DeviceHub）：
  让同一进程内的 /remote（多浏览器标签）、/api/*（任务与运维 RPC）、
  /run/*（排队服务）以及走 /api/v2/rpc 的命令行工具共享同一条与 relay_server 的 v2 TCP 长连接，
  彻底消除「互踢断开 / busy 重试」冲突。

核心不变量：
  1. AweiDaemon 的 id 只认 32 位整型（optInt）：Hub 为每条上行指令分配唯一整型 hub_id，
     收到响应后映射回调用方的 orig_id。
  2. v2 二进制帧（0x10）无帧头无 id，在手机侧 synchronized(writeLock) 内紧随 JSON 帧发出：
     - {"t": "stream", ...}            -> 紧随 0x10 广播给所有开启推流的 WS 客户端；
     - {"cmd": "shot"|"pull_file", ok} -> 紧随 0x10 仅单播给对应请求方；
     - want_shot 且 ok 且含 vw/vh      -> 紧随 0x10 仅单播给对应请求方；
     - ok=false 时绝不等待 0x10；ping/pong 透传绝不破坏正在等待的配对状态。
  3. stream 是手机全局单态：Hub 对 WS 订阅者做引用计数，0->1 开流、1->0 关流；
     单标签暂停仅停自身转发，不关断其他在线观看端。
"""
import json
import os
import socket
import struct
import threading

TYPE_JSON = 0x01
TYPE_BIN = 0x10
MAX_FRAME = 16 * 1024 * 1024


class HubError(RuntimeError):
    """Hub 连接或 RPC 调用失败。"""

    def __init__(self, message, reason="hub_error", busy=False):
        super(HubError, self).__init__(message)
        self.reason = reason
        self.busy = busy


def pack_tcp_frame(ftype, payload):
    return struct.pack(">IB", 1 + len(payload), ftype) + payload


def _read_exact(sock, n):
    buf = bytearray()
    while len(buf) < n:
        chunk = sock.recv(n - len(buf))
        if not chunk:
            raise ConnectionError("relay socket closed")
        buf.extend(chunk)
    return bytes(buf)


def read_tcp_frame(sock):
    hdr = _read_exact(sock, 4)
    length = struct.unpack(">I", hdr)[0]
    if length < 1 or length > MAX_FRAME:
        raise ValueError("invalid frame length: %d" % length)
    body = _read_exact(sock, length)
    return body[0], body[1:]


class _PendingCall(object):
    __slots__ = ("orig_id", "cmd", "want_bin", "ws_sub", "event", "reply_json", "reply_bin", "error")

    def __init__(self, orig_id, cmd, want_bin, ws_sub=None):
        self.orig_id = orig_id
        self.cmd = cmd
        self.want_bin = want_bin
        self.ws_sub = ws_sub
        self.event = threading.Event() if ws_sub is None else None
        self.reply_json = None
        self.reply_bin = None
        self.error = None


class HubSubscriber(object):
    """一个 /remote WS 订阅端。"""

    def __init__(self, send_json_fn, send_bin_fn):
        self._send_json_fn = send_json_fn
        self._send_bin_fn = send_bin_fn
        self.want_stream = False
        self.stream_cfg = {"scale": 2, "q": 65, "fps": 10}
        self.alive = True

    def send_json(self, obj):
        if not self.alive:
            return False
        try:
            res = self._send_json_fn(obj)
            return True if res is None else bool(res)
        except Exception:
            return False

    def send_bin(self, data, is_stream=False):
        if not self.alive:
            return False
        try:
            res = self._send_bin_fn(data, is_stream)
            return True if res is None else bool(res)
        except Exception:
            return False


class DeviceHub(object):
    """单台设备（按 rid 唯一）的共享 v2 复用连接。"""

    def __init__(self, rid, host=None, port=None):
        self.rid = str(rid).strip()
        self.host = host or os.environ.get("AWEL_RELAY_HOST", "127.0.0.1")
        self.port = int(port or os.environ.get("AWEL_RELAY_PORT", "1234"))
        self.hub_cid = ("awei-hub-%s" % self.rid)[:32]

        self._connect_lock = threading.Lock()
        self._state_lock = threading.Lock()
        self._write_lock = threading.Lock()
        self._pending_lock = threading.Lock()
        self._sub_lock = threading.Lock()

        self._sock = None
        self._authed = False
        self._auth_token = ""
        self._device_info = {}

        self._next_id = 1000
        self._pending = {}          # hub_id -> _PendingCall
        self._expect_bin = None     # 仅在 _rx_loop 线程内读写

        self._subscribers = []      # list[HubSubscriber]，保序便于取最新流参数
        self._active_stream_cfg = None  # None 或 {"scale":..., "q":..., "fps":...}

    def is_authed(self):
        with self._state_lock:
            return self._authed and self._sock is not None

    def device_info(self):
        with self._state_lock:
            return dict(self._device_info)

    def _alloc_id(self):
        # 在 _pending_lock 内调用
        hid = self._next_id
        self._next_id = 1000 if hid >= 2000000000 else hid + 1
        return hid

    def _send_upstream_json(self, sock, obj):
        frame = pack_tcp_frame(TYPE_JSON, json.dumps(obj, separators=(",", ":")).encode("utf-8"))
        with self._write_lock:
            sock.sendall(frame)

    def _teardown_upstream(self, err_msg="设备已断开", notify_subs=False):
        with self._state_lock:
            old_sock = self._sock
            self._sock = None
            self._authed = False
            self._active_stream_cfg = None

        if old_sock is not None:
            try:
                old_sock.shutdown(socket.SHUT_RDWR)
            except Exception:
                pass
            try:
                old_sock.close()
            except Exception:
                pass

        with self._pending_lock:
            pending_list = list(self._pending.values())
            self._pending.clear()

        for pend in pending_list:
            if pend.event is not None:
                pend.error = err_msg
                pend.event.set()
            elif pend.ws_sub is not None and pend.orig_id is not None:
                pend.ws_sub.send_json({
                    "id": pend.orig_id, "ok": False, "cmd": pend.cmd, "err": err_msg
                })

        if notify_subs:
            with self._sub_lock:
                subs = list(self._subscribers)
            for sub in subs:
                sub.send_json({"_ctl": "relay_status", "ok": False, "msg": err_msg})

    def ensure_connected(self, token, force_reopen=False, dial_force=True, timeout=15.0):
        """
        确保共享上行连接就绪并返回设备信息。
        - 已连且未要求 force_reopen 时复用连接（仅校 token 与当前活跃会话一致，不打断推流）；
        - 未连或 force_reopen=True 时在 _connect_lock 下串行建连/重连。
        """
        token = str(token or "")
        if not force_reopen:
            with self._state_lock:
                if self._authed and self._sock is not None:
                    if token != self._auth_token:
                        raise HubError("Token 鉴权失败", reason="auth_fail")
                    return dict(self._device_info)

        with self._connect_lock:
            if not force_reopen:
                with self._state_lock:
                    if self._authed and self._sock is not None:
                        if token != self._auth_token:
                            raise HubError("Token 鉴权失败", reason="auth_fail")
                        return dict(self._device_info)
            else:
                # 显式重连且当前已有活跃会话：先校验 token 再替换，防止错 token 破坏健康连接
                with self._state_lock:
                    if self._authed and self._sock is not None and token != self._auth_token:
                        raise HubError("Token 鉴权失败", reason="auth_fail")
                self._teardown_upstream("连接重连中", notify_subs=False)

            s = None
            try:
                s = socket.create_connection((self.host, self.port), timeout=timeout)
                s.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
                s.setsockopt(socket.SOL_SOCKET, socket.SO_KEEPALIVE, 1)
                for opt, val in (("TCP_KEEPIDLE", 30), ("TCP_KEEPINTVL", 10), ("TCP_KEEPCNT", 3)):
                    if hasattr(socket, opt):
                        try:
                            s.setsockopt(socket.IPPROTO_TCP, getattr(socket, opt), val)
                        except Exception:
                            pass

                s.sendall(pack_tcp_frame(TYPE_JSON, json.dumps({
                    "t": "dial_v2",
                    "id": self.rid,
                    "device": "awei-hub",
                    "cid": self.hub_cid,
                    "force": bool(dial_force),
                }).encode("utf-8")))

                while True:
                    ft, pl = read_tcp_frame(s)
                    if ft != TYPE_JSON:
                        continue
                    j = json.loads(pl.decode("utf-8"))
                    t = j.get("t")
                    if t == "ping":
                        s.sendall(pack_tcp_frame(TYPE_JSON, b'{"t":"pong"}'))
                        continue
                    if t == "dial_ok":
                        break
                    if t == "dial_fail":
                        reason = str(j.get("reason"))
                        s.close()
                        if reason == "busy":
                            raise HubError("已有其他控制端在线", reason="busy", busy=True)
                        raise HubError("拨号失败: " + reason, reason=reason)

                s.sendall(pack_tcp_frame(TYPE_JSON, json.dumps({
                    "t": "auth", "token": token
                }).encode("utf-8")))

                while True:
                    ft2, pl2 = read_tcp_frame(s)
                    if ft2 != TYPE_JSON:
                        continue
                    j2 = json.loads(pl2.decode("utf-8"))
                    t2 = j2.get("t")
                    if t2 == "ping":
                        s.sendall(pack_tcp_frame(TYPE_JSON, b'{"t":"pong"}'))
                        continue
                    if t2 == "auth_ok":
                        s.settimeout(None)
                        info = {
                            "device": j2.get("device"),
                            "w": j2.get("w"),
                            "h": j2.get("h"),
                            "ver": j2.get("ver"),
                            "daemon": j2.get("daemon"),
                        }
                        with self._state_lock:
                            self._sock = s
                            self._authed = True
                            self._auth_token = token
                            self._device_info = info
                            self._active_stream_cfg = None
                        threading.Thread(target=self._rx_loop, args=(s,), daemon=True).start()
                        self._sync_stream_desired()
                        return dict(info)
                    if t2 == "auth_fail":
                        s.close()
                        raise HubError("Token 鉴权失败", reason="auth_fail")
            except HubError:
                raise
            except Exception as e:
                if s is not None:
                    try:
                        s.close()
                    except Exception:
                        pass
                raise HubError("连接异常: %s" % e, reason="connect_error")

    def add_subscriber(self, sub):
        with self._sub_lock:
            if sub not in self._subscribers:
                self._subscribers.append(sub)

    def remove_subscriber(self, sub):
        sub.alive = False
        with self._sub_lock:
            try:
                self._subscribers.remove(sub)
            except ValueError:
                pass
        with self._pending_lock:
            for pend in list(self._pending.values()):
                if pend.ws_sub is sub:
                    pend.ws_sub = None
        self._sync_stream_desired()

    def _sync_stream_desired(self, preferred_cfg=None):
        """按活跃 WS 订阅者计算手机侧目标推流参数，变化时才下发 stream 指令。"""
        with self._sub_lock:
            active = [s for s in self._subscribers if s.alive and s.want_stream]
            if not active:
                desired = None
            elif preferred_cfg is not None:
                desired = dict(preferred_cfg)
            else:
                desired = dict(active[-1].stream_cfg)

        with self._state_lock:
            sock = self._sock if self._authed else None
            if sock is None:
                self._active_stream_cfg = None
                return False
            if desired == self._active_stream_cfg:
                return False
            self._active_stream_cfg = dict(desired) if desired is not None else None

        with self._pending_lock:
            hid = self._alloc_id()

        if desired is None:
            cmd_obj = {"cmd": "stream", "id": hid, "on": False}
        else:
            cmd_obj = {
                "cmd": "stream",
                "id": hid,
                "on": True,
                "scale": int(desired.get("scale", 2)),
                "q": int(desired.get("q", 65)),
                "fps": int(desired.get("fps", 10)),
            }
        try:
            self._send_upstream_json(sock, cmd_obj)
            return True
        except Exception:
            return False

    def send_ws_cmd(self, sub, obj):
        """处理来自 /remote WS 客户端的控制指令。"""
        if not isinstance(obj, dict):
            return
        cmd = obj.get("cmd", "")
        orig_id = obj.get("id")

        if cmd == "stream":
            on = bool(obj.get("on", False))
            with self._sub_lock:
                sub.want_stream = on
                if on:
                    sub.stream_cfg = {
                        "scale": int(obj.get("scale", 2)),
                        "q": int(obj.get("q", 65)),
                        "fps": int(obj.get("fps", 10)),
                    }
                    # 移至末尾使其成为最新清晰度配置来源
                    if sub in self._subscribers:
                        self._subscribers.remove(sub)
                        self._subscribers.append(sub)
            self._sync_stream_desired(preferred_cfg=sub.stream_cfg if on else None)
            if orig_id is not None:
                sub.send_json({"id": orig_id, "ok": True, "cmd": "stream", "on": on})
            return

        with self._state_lock:
            sock = self._sock if self._authed else None
        if sock is None:
            return

        want_bin = (cmd in ("shot", "pull_file")) or bool(obj.get("shot", False))
        pend = _PendingCall(orig_id=orig_id, cmd=cmd, want_bin=want_bin, ws_sub=sub)
        with self._pending_lock:
            hid = self._alloc_id()
            self._pending[hid] = pend

        out_obj = dict(obj)
        out_obj["id"] = hid
        try:
            self._send_upstream_json(sock, out_obj)
        except Exception:
            with self._pending_lock:
                self._pending.pop(hid, None)

    def rpc(self, token, payload, timeout=200.0, dial_force=True):
        """
        同步 RPC：复用共享连接发送指令并等待对应 id 回包（及可选 0x10 二进制载荷）。
        返回 (reply_json, reply_bin_or_None)。
        """
        self.ensure_connected(token, force_reopen=False, dial_force=dial_force, timeout=15.0)
        with self._state_lock:
            sock = self._sock if self._authed else None
        if sock is None:
            raise HubError("设备未连接", reason="disconnected")

        cmd = str(payload.get("cmd", ""))
        orig_id = payload.get("id", 1)
        want_bin = (cmd in ("shot", "pull_file")) or bool(payload.get("shot", False))
        pend = _PendingCall(orig_id=orig_id, cmd=cmd, want_bin=want_bin, ws_sub=None)

        with self._pending_lock:
            hid = self._alloc_id()
            self._pending[hid] = pend

        out_obj = dict(payload)
        out_obj["id"] = hid
        try:
            self._send_upstream_json(sock, out_obj)
        except Exception as e:
            with self._pending_lock:
                self._pending.pop(hid, None)
            self._teardown_upstream("发送指令失败: %s" % e, notify_subs=True)
            raise HubError("发送指令失败: %s" % e, reason="send_error")

        if not pend.event.wait(timeout):
            with self._pending_lock:
                self._pending.pop(hid, None)
            raise HubError("等待 %s 响应超时(%ss)" % (cmd or "rpc", timeout), reason="timeout")

        if pend.error:
            raise HubError(pend.error, reason="disconnected")
        return pend.reply_json, pend.reply_bin

    def _deliver_rpc_reply(self, pend, out_j, bin_data):
        if pend.ws_sub is not None:
            pend.ws_sub.send_json(out_j)
            if bin_data is not None:
                pend.ws_sub.send_bin(bin_data, is_stream=False)
        else:
            pend.reply_json = out_j
            pend.reply_bin = bin_data
            pend.event.set()

    def _rx_loop(self, s):
        expect_bin = None
        try:
            while True:
                with self._state_lock:
                    if self._sock is not s:
                        return
                ft, pl = read_tcp_frame(s)
                if ft == TYPE_JSON:
                    try:
                        j = json.loads(pl.decode("utf-8"))
                    except Exception:
                        expect_bin = None
                        continue
                    msg_t = j.get("t")
                    # 心跳帧可能在任意位置插队，绝不能打断上一条帧对 0x10 的配对预期
                    if msg_t == "ping":
                        try:
                            self._send_upstream_json(s, {"t": "pong"})
                        except Exception:
                            break
                        continue
                    if msg_t == "pong":
                        continue
                    if msg_t in ("v2_incoming", "v2_ctrl_closed"):
                        continue

                    if msg_t == "stream":
                        expect_bin = ("stream", j)
                        with self._sub_lock:
                            subs = [c for c in self._subscribers if c.alive and c.want_stream]
                        for sub in subs:
                            sub.send_json(j)
                        continue

                    # 指令回包
                    expect_bin = None
                    hid = j.get("id")
                    with self._pending_lock:
                        pend = self._pending.pop(hid, None) if hid is not None else None
                    if pend is None:
                        continue

                    out_j = dict(j)
                    if pend.orig_id is not None:
                        out_j["id"] = pend.orig_id
                    else:
                        out_j.pop("id", None)

                    ok = bool(j.get("ok"))
                    cmd = j.get("cmd", pend.cmd)
                    expects_bin = ok and (
                        cmd in ("shot", "pull_file")
                        or (pend.want_bin and "vw" in j and "vh" in j)
                    )
                    if expects_bin:
                        expect_bin = ("rpc", pend, out_j)
                    else:
                        self._deliver_rpc_reply(pend, out_j, None)

                elif ft == TYPE_BIN:
                    target = expect_bin
                    expect_bin = None
                    if target is None:
                        # 孤立二进制帧直接丢弃，防止文件字节污染视频画布
                        continue
                    if target[0] == "stream":
                        with self._sub_lock:
                            subs = [c for c in self._subscribers if c.alive and c.want_stream]
                        for sub in subs:
                            sub.send_bin(pl, is_stream=True)
                    elif target[0] == "rpc":
                        _, pend, out_j = target
                        self._deliver_rpc_reply(pend, out_j, pl)
        except Exception:
            pass
        finally:
            with self._state_lock:
                is_current = (self._sock is s)
            if is_current:
                self._teardown_upstream("设备已断开", notify_subs=True)


_HUBS_LOCK = threading.Lock()
_HUBS = {}


def get_hub(rid, host=None, port=None):
    key = (str(rid).strip(), host or os.environ.get("AWEL_RELAY_HOST", "127.0.0.1"),
           int(port or os.environ.get("AWEL_RELAY_PORT", "1234")))
    with _HUBS_LOCK:
        hub = _HUBS.get(key)
        if hub is None:
            hub = DeviceHub(key[0], host=key[1], port=key[2])
            _HUBS[key] = hub
        return hub
