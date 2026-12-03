#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""AWei Download & Package Upload Server (port 7777, mapped to 36092)

Endpoints:
  GET  /*                          - static files from /opt/download
  GET  /remote                     - 云端 Web 远控控制台（HTML）
  GET  /remote/ws                  - 云端 Web 远控 WebSocket 桥接（→ 127.0.0.1:1234 relay）
  POST /upload_wxapkg?name=<file>  - WeChat mini-program package upload (<=50MB) -> /opt/download/wxapkg/
  POST /upload_rec?name=<file>     - run-recording upload (<=300MB, runrec_*.jsonl.gz) -> /opt/download/rec/

为什么 /remote 挂在这里：外网只映射了 36092→7777 与 27184→1234，
新增端口需要供应商改映射；把控制台并入 7777 即可零配置对外，
手机/平板/任何电脑打开 http://<本机地址>:<端口>/remote 就能操控手机，
完全不依赖本机。
"""
import base64
import hashlib
import http.server
import json
import os
import re
import socketserver
import sys
import threading
import urllib.parse

# 1.0 可移植改造：所有路径都可以用环境变量覆盖，默认相对本文件目录，
# 换服务器/换目录/换端口都不需要改代码。
PORT = int(os.environ.get("AWEL_HTTP_PORT", "7777"))
_BASE_DIR = os.path.dirname(os.path.abspath(__file__))
SERVE_DIR = os.environ.get("AWEL_SERVE_DIR", _BASE_DIR)
UPLOAD_DIR = os.path.join(SERVE_DIR, "wxapkg")
REC_DIR = os.path.join(SERVE_DIR, "rec")
os.makedirs(UPLOAD_DIR, exist_ok=True)
os.makedirs(REC_DIR, exist_ok=True)

MAX_WXAPKG = 50 * 1024 * 1024
MAX_REC = 300 * 1024 * 1024

# 模块搜索路径：默认本文件同级目录，可用 AWEL_WEB_DIR 覆盖（老部署是 /opt/web）
_WEB_DIR = os.environ.get("AWEL_WEB_DIR", _BASE_DIR)
if _WEB_DIR not in sys.path:
    sys.path.insert(0, _WEB_DIR)
try:
    from remote_web_server import (  # noqa: E402
        HTML_PAGE,
        LOGIN_HTML,
        RelayBridge,
        WS_GUID,
        ws_recv,
        ws_send,
        DEFAULT_ID,
        DEFAULT_TOKEN,
        check_remote_auth,
        handle_login,
        make_logout_cookie_header,
    )
    CONSOLE_OK = True
except Exception as _e:  # 模块缺失时仅影响 /remote，不影响 APK 分发
    CONSOLE_OK = False
    CONSOLE_ERR = str(_e)

# 一键起跑 REST API（可选；缺失时仅 /api/* 不可用）
try:
    import awei_api  # noqa: E402
    API_OK = True
except Exception as _e2:
    API_OK = False
    API_ERR = str(_e2)

# 任务提交页（可选；缺失时仅 /run 不可用）
try:
    import awei_run  # noqa: E402
    RUN_OK = True
except Exception as _e3:
    RUN_OK = False
    RUN_ERR = str(_e3)


class DualHandler(http.server.SimpleHTTPRequestHandler):
    def __init__(self, *args, **kwargs):
        super().__init__(*args, directory=SERVE_DIR, **kwargs)

    def log_message(self, fmt, *args):
        # 静默常规请求，避免 journalctl 被视频帧日志刷爆
        pass

    # ---------- 云端 Web 远控 ----------

    def _serve_console(self):
        if not CONSOLE_OK:
            self.send_error(503, "Console module missing: %s" % CONSOLE_ERR)
            return
        if not check_remote_auth(self.headers):
            data = LOGIN_HTML.encode("utf-8")
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(data)
            return
        html = HTML_PAGE.replace("__DEFAULT_ID__", DEFAULT_ID).replace(
            "__DEFAULT_TOKEN__", DEFAULT_TOKEN
        )
        data = html.encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(data)

    def _serve_remote_login(self):
        if not CONSOLE_OK:
            self.send_error(503, "Console module missing")
            return
        try:
            length = int(self.headers.get("Content-Length", "0") or 0)
        except ValueError:
            length = 0
        if length <= 0 or length > 4096:
            self.send_error(400, "Invalid login payload")
            return
        body = self.rfile.read(length)
        status, obj, cookie = handle_login(body)
        payload = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(payload)))
        self.send_header("Cache-Control", "no-store")
        if cookie:
            self.send_header("Set-Cookie", cookie)
        self.end_headers()
        self.wfile.write(payload)

    def _serve_remote_logout(self, redirect=False):
        cookie = make_logout_cookie_header() if CONSOLE_OK else ""
        if redirect:
            self.send_response(302)
            if cookie:
                self.send_header("Set-Cookie", cookie)
            self.send_header("Location", "/remote")
            self.end_headers()
            return
        payload = b'{"ok":true}'
        self.send_response(200)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(payload)))
        if cookie:
            self.send_header("Set-Cookie", cookie)
        self.end_headers()
        self.wfile.write(payload)

    def _serve_ws(self):
        if not CONSOLE_OK:
            self.send_error(503, "Console module missing")
            return
        if not check_remote_auth(self.headers):
            self.send_error(401, "Unauthorized")
            return
        key = self.headers.get("Sec-WebSocket-Key", "")
        accept = base64.b64encode(
            hashlib.sha1((key + WS_GUID).encode("ascii")).digest()
        ).decode("ascii")
        conn = self.connection
        conn.sendall(
            (
                "HTTP/1.1 101 Switching Protocols\r\n"
                "Upgrade: websocket\r\n"
                "Connection: Upgrade\r\n"
                "Sec-WebSocket-Accept: %s\r\n\r\n" % accept
            ).encode("ascii")
        )
        self.close_connection = True
        ws_lock = threading.Lock()
        bridge = RelayBridge(conn, ws_lock)
        try:
            while True:
                op, pl = ws_recv(conn)
                if op == 0x8:
                    break
                if op == 0x9:
                    ws_send(conn, ws_lock, 0xA, pl)
                    continue
                if op == 0x1:
                    try:
                        j = json.loads(pl.decode("utf-8"))
                    except Exception:
                        continue
                    if j.get("_ctl") == "connect":
                        threading.Thread(
                            target=bridge.connect,
                            args=(j.get("id", ""), j.get("token", ""),
                                  bool(j.get("force", False)), j.get("cid", "")),
                            daemon=True,
                        ).start()
                    else:
                        bridge.send_to_relay(j)
        except Exception:
            pass
        finally:
            bridge.close()

    # ---------- 上传 ----------

    def _read_body_to_file(self, dest, max_len):
        try:
            length = int(self.headers.get("Content-Length", "0"))
        except ValueError:
            length = 0
        if length <= 0 or length > max_len:
            self.send_error(400, "Invalid length or payload too large (>{0}B)".format(max_len))
            return -1
        read_bytes = 0
        with open(dest, "wb") as f:
            remain = length
            while remain > 0:
                chunk = self.rfile.read(min(remain, 65536))
                if not chunk:
                    break
                f.write(chunk)
                remain -= len(chunk)
                read_bytes += len(chunk)
        return read_bytes

    def _respond_ok(self, filename, read_bytes, dest):
        self.send_response(200)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Access-Control-Allow-Origin", "*")
        self.end_headers()
        resp = json.dumps({"ok": True, "filename": filename, "bytes": read_bytes}).encode("utf-8")
        self.wfile.write(resp)
        print("[Upload] Saved {} ({} bytes) to {}".format(filename, read_bytes, dest), flush=True)

    def do_POST(self):
        parsed = urllib.parse.urlparse(self.path)
        if parsed.path == "/remote/login":
            self._serve_remote_login()
            return
        if parsed.path == "/remote/logout":
            self._serve_remote_logout(redirect=False)
            return
        if parsed.path.startswith("/api/"):
            self._serve_api("POST")
            return
        if parsed.path.startswith("/run/"):
            self._serve_run("POST")
            return
        if parsed.path == "/upload_wxapkg":
            qs = urllib.parse.parse_qs(parsed.query)
            filename = os.path.basename(qs.get("name", ["unnamed.wxapkg"])[0]) or "pkg.wxapkg"
            dest = os.path.join(UPLOAD_DIR, filename)
            n = self._read_body_to_file(dest, MAX_WXAPKG)
            if n >= 0:
                self._respond_ok(filename, n, dest)
        elif parsed.path == "/upload_rec":
            qs = urllib.parse.parse_qs(parsed.query)
            filename = os.path.basename(qs.get("name", ["unnamed.jsonl.gz"])[0])
            if not (filename.startswith("runrec_") and filename.endswith(".jsonl.gz")):
                self.send_error(400, "Bad filename (expect runrec_*.jsonl.gz)")
                return
            dest = os.path.join(REC_DIR, filename)
            n = self._read_body_to_file(dest, MAX_REC)
            if n >= 0:
                self._respond_ok(filename, n, dest)
        else:
            self.send_error(404, "Not Found")

    def do_OPTIONS(self):
        self.send_response(204)
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Access-Control-Allow-Methods", "GET, POST, OPTIONS")
        self.send_header("Access-Control-Allow-Headers", "*")
        self.end_headers()

    # ---------- 任务提交页（面向人，需任务密钥） ----------

    def _serve_run(self, method):
        if not RUN_OK:
            self.send_error(503, "Run page module missing: %s" % RUN_ERR)
            return
        # 表单提交时也要把对外地址传下去，否则照片 URL 会退回兜底值
        try:
            awei_api.set_request_public_base(self._guess_public_base())
        except Exception:
            pass
        parsed = urllib.parse.urlparse(self.path)
        path = parsed.path
        query = urllib.parse.parse_qs(parsed.query)

        if method == "GET" and path in ("/run", "/run/"):
            data = awei_run.page_html()
            self.send_response(200)
            self.send_header("Content-Type", "text/html; charset=utf-8")
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Cache-Control", "no-store")
            self.end_headers()
            self.wfile.write(data)
            return

        if method == "GET" and path == "/run/status":
            status, obj = awei_run.handle_status(query)
        elif method == "GET" and path == "/run/queue":
            status, obj = awei_run.handle_queue(query)
        elif method == "POST" and path == "/run/abort":
            try:
                length = int(self.headers.get("Content-Length", "0") or 0)
            except ValueError:
                length = 0
            if length < 0 or length > 4096:
                # JSON 错误（前端按 r.json() 解析，HTML 会报解析错误）
                payload = json.dumps({"ok": False, "error": "abort payload too large"}).encode("utf-8")
                self.send_response(413)
                self.send_header("Content-Type", "application/json; charset=utf-8")
                self.send_header("Content-Length", str(len(payload)))
                self.end_headers()
                self.wfile.write(payload)
                return
            raw = self.rfile.read(length) if length else b""
            try:
                data = json.loads(raw.decode("utf-8")) if raw else {}
                if not isinstance(data, dict):
                    raise ValueError("JSON 顶层必须是对象")
            except (UnicodeDecodeError, json.JSONDecodeError, ValueError) as e:
                status, obj = 400, {"ok": False, "error": "请求体必须是有效 JSON 对象: %s" % e}
            else:
                job = str(data.get("job") or (query.get("job") or [""])[0])
                token = str(data.get("token") or "")
                action = str(data.get("action") or "")
                status, obj = awei_run.handle_abort(job, token, action)
        elif method == "POST" and path == "/run/submit":
            try:
                length = int(self.headers.get("Content-Length", "0") or 0)
            except ValueError:
                length = 0
            if length <= 0 or length > 16 * 1024 * 1024:
                self.send_error(413, "payload too large")
                return
            body = self.rfile.read(length)
            status, obj = awei_run.handle_submit(self.headers.get("Content-Type", ""), body)
        else:
            self.send_error(404, "Not Found")
            return

        payload = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(payload)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(payload)

    # ---------- 一键起跑 REST API ----------

    def _guess_public_base(self):
        """
        从请求头推断本次请求的对外基地址，供手机下载照片用。
        优先级：X-Forwarded-Proto/Host（反代场景） > Host 头 > 环境变量兜底。

        P0 安全（2026-12-03）：Host/Forwarded 头是客户端可控输入，而 awei_api 会把
        拼出的 URL 塞进手机端 root shell 的 curl 命令（单引号包裹）。若不校验字符
        白名单，恶意 Host（含单引号/分号/反引号）可造成 shell 注入。此处只放行
        合法 host[:port] 字符集；非法输入一律返回空串（走环境变量/内网兜底）。
        """
        proto = (self.headers.get("X-Forwarded-Proto") or "").strip().lower()
        if proto not in ("http", "https"):
            proto = "https" if self.headers.get("X-Forwarded-Ssl") == "on" else "http"
        host = (self.headers.get("X-Forwarded-Host") or self.headers.get("Host") or "").strip()
        if not host:
            return ""
        # 严格白名单：字母数字、点、连字符、冒号（IPv6 方括号也放行）、可选端口
        if not re.fullmatch(r"\[?[A-Za-z0-9._\-:]+\]?(:[0-9]{1,5})?", host):
            return ""
        return "%s://%s" % (proto, host)

    def _serve_api(self, method):
        if not API_OK:
            self.send_error(503, "API module missing: %s" % API_ERR)
            return
        parsed = urllib.parse.urlparse(self.path)
        try:
            length = int(self.headers.get("Content-Length", "0") or 0)
        except ValueError:
            length = 0
        body = b""
        if method == "POST" and length > 0:
            if parsed.path == "/api/token/issue" and length > 4096:
                self.send_error(413, "token issue payload too large")
                return
            # 照片 base64 可能较大，上限 16MB
            if length > 16 * 1024 * 1024:
                self.send_error(413, "payload too large")
                return
            body = self.rfile.read(length)

        query = urllib.parse.parse_qs(parsed.query)
        headers = {k: v for k, v in self.headers.items()}
        # 把本次请求的对外地址告诉 awei_api，照片 URL 会自动使用它（无需配 PUBLIC_BASE）
        try:
            awei_api.set_request_public_base(self._guess_public_base())
        except Exception:
            pass
        try:
            if parsed.path == "/api/token/issue":
                if not RUN_OK:
                    result = (503, {"ok": False, "error": "Token module missing: %s" % RUN_ERR})
                elif method != "POST":
                    result = (405, {"ok": False, "error": "Method Not Allowed"})
                else:
                    # 独立签发接口只认 AWEL_TOKEN_ADMIN_PASSWORD，不使用普通 API Key。
                    result = awei_run.handle_token_issue(headers, body)
            else:
                result = awei_api.handle(method, parsed.path, query, headers, body)
        except Exception as e:
            import traceback
            traceback.print_exc()
            result = (500, {"ok": False, "error": "server error: %s" % e})

        # 照片或二进制端点返回 (status, bytes, content_type[, extra_headers])
        if len(result) in (3, 4):
            status, data, ctype = result[0], result[1], result[2]
            extra_headers = result[3] if len(result) == 4 else None
            if data is None:
                self.send_error(status)
                return
            self.send_response(status)
            self.send_header("Content-Type", ctype)
            self.send_header("Content-Length", str(len(data)))
            self.send_header("Cache-Control", "no-store")
            if extra_headers:
                for hk, hv in extra_headers.items():
                    self.send_header(hk, hv)
            self.end_headers()
            self.wfile.write(data)
            return

        status, obj = result
        payload = json.dumps(obj, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(payload)))
        self.send_header("Access-Control-Allow-Origin", "*")
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(payload)

    # ---------- GET 路由 ----------

    def do_GET(self):
        path = self.path.split("?")[0]
        if path == "/remote/logout":
            self._serve_remote_logout(redirect=True)
            return
        if path == "/remote/ws" and self.headers.get("Upgrade", "").lower() == "websocket":
            self._serve_ws()
            return
        if path in ("/remote", "/remote/"):
            self._serve_console()
            return
        if path.startswith("/api/"):
            self._serve_api("GET")
            return
        if path == "/run" or path.startswith("/run/"):
            self._serve_run("GET")
            return
        if path == "/":
            # 根路径跳转到控制台，方便直接打开 36092
            self.send_response(302)
            self.send_header("Location", "/remote")
            self.end_headers()
            return
        # 密钥文件即使位于静态目录内，也绝不能通过普通静态文件路由下载。
        if RUN_OK:
            requested_file = os.path.normcase(os.path.realpath(self.translate_path(self.path)))
            protected_files = {
                os.path.normcase(os.path.realpath(awei_run.TOKEN_FILE)),
                os.path.normcase(os.path.realpath(awei_run.TOKEN_FILE + ".tmp")),
                os.path.normcase(os.path.realpath(awei_run.QUEUE_FILE)),
                os.path.normcase(os.path.realpath(awei_run.QUEUE_FILE + ".tmp")),
            }
            if requested_file in protected_files:
                self.send_error(404, "Not Found")
                return
        # P0 安全（2026-12-03）：静态路由隔离敏感数据 ——
        #   api_jobs.json（明文姓名等敏感字段）、api_photo/（用户照片）、*.py 源码、
        #   隐藏文件，以及目录浏览，一律拒绝。单目录部署时不再裸奔。
        try:
            real = os.path.realpath(self.translate_path(self.path))
            root_real = os.path.realpath(SERVE_DIR)
        except Exception:
            self.send_error(404, "Not Found")
            return
        norm = os.path.normcase(real)
        base = os.path.basename(norm)
        if (
            norm.endswith(".json.tmp")
            or base in ("api_jobs.json", "api_jobs.json.tmp", "run_tokens.json", "run_tokens.json.tmp")
            or norm.endswith(".py")
            or base.startswith(".")
            or os.path.isdir(real)          # 禁用目录列表
            or os.path.normcase(os.path.dirname(real)) == os.path.normcase(
                os.path.join(root_real, "api_photo")
            )
        ):
            self.send_error(404, "Not Found")
            return
        super().do_GET()


class ThreadedTCPServer(socketserver.ThreadingMixIn, socketserver.TCPServer):
    daemon_threads = True
    allow_reuse_address = True
    # 提高并发 backlog（默认 5 在多客户端同时提交时会拒连）
    request_queue_size = 64


if __name__ == "__main__":
    with ThreadedTCPServer(("0.0.0.0", PORT), DualHandler) as httpd:
        print(
            "Serving multithreaded HTTP on 0.0.0.0:{} from {} "
            "(console={}, uploads enabled)".format(PORT, SERVE_DIR, CONSOLE_OK),
            flush=True,
        )
        httpd.serve_forever()
