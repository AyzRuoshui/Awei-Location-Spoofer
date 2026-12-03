#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""
阿伟远控 v2 · 服务端 Web 控制台（remote_web_server.py）

与 _tmp/tools/remote_web.py 的区别：
  - 旧版跑在**本机**，浏览器连 127.0.0.1:18080，由本机 Python 桥接到中转。
  - 本版跑在**中转服务器**上（与 relay 同机），浏览器直接访问 http://<服务器>:<端口>/，
    不需要本机装任何东西、不需要本机开机。任何能上网的设备（手机/平板/别人电脑）都能操控。

架构：
  浏览器 (Canvas + WebSocket) ──WS──> 本服务 (0.0.0.0:18080) ──TCP v2──> 127.0.0.1:1234 relay ──> 手机 AweiDaemon

部署：
  scp remote_web_server.py awei-relay:/opt/web/
  systemctl restart awei-web
外网需供应商把 TCP 端口映射到本机 18080（当前映射表见交接文档）。
"""
import argparse
import base64
import hashlib
import hmac
import json
import os
import socket
import struct
import sys
import threading
import time
import uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

_HERE = os.path.dirname(os.path.abspath(__file__))
if _HERE not in sys.path:
    sys.path.insert(0, _HERE)
import v2_hub  # noqa: E402

RELAY_HOST = os.environ.get("AWEL_RELAY_HOST", "127.0.0.1")
RELAY_PORT = int(os.environ.get("AWEL_RELAY_PORT", "1234"))
TYPE_JSON = 0x01
TYPE_BIN = 0x10
WS_GUID = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"

DEFAULT_ID = os.environ.get("AWEL_WEB_ID", "")
DEFAULT_TOKEN = os.environ.get("AWEL_WEB_TOKEN", "")
API_KEY = os.environ.get("AWEL_API_KEY", DEFAULT_TOKEN)
WEB_PASS = os.environ.get("AWEL_REMOTE_PASS", "")
AUTH_COOKIE_NAME = "awei_remote_auth"
AUTH_TTL_SEC = 7 * 86400

HTML_PAGE = r"""<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>阿伟远控 v2 · 云端桌面</title>
<style>
  * { box-sizing: border-box; margin: 0; padding: 0; }
  body { background: #0f131a; color: #e6edf3; font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif; height: 100vh; display: flex; flex-direction: column; overflow: hidden; }
  .topbar { background: #161b22; border-bottom: 1px solid #30363d; padding: 8px 16px; display: flex; align-items: center; gap: 10px; flex-wrap: wrap; }
  .brand { font-weight: 700; font-size: 15px; color: #58a6ff; margin-right: 8px; }
  .topbar input { background: #0d1117; border: 1px solid #30363d; color: #e6edf3; padding: 5px 8px; border-radius: 6px; font-size: 13px; }
  .btn { background: #21262d; border: 1px solid #30363d; color: #e6edf3; padding: 5px 11px; border-radius: 6px; cursor: pointer; font-size: 13px; transition: .15s; }
  .btn:hover { background: #30363d; }
  .btn.primary { background: #1f6feb; border-color: #388bfd; color: #fff; }
  .btn.primary:hover { background: #388bfd; }
  .pill { font-size: 12px; padding: 3px 9px; border-radius: 99px; background: #21262d; color: #8b949e; }
  .pill.ok { background: #123624; color: #3fb950; }
  .pill.err { background: #3d181a; color: #f85149; }
  .main { flex: 1; display: flex; min-height: 0; }
  .left { flex: 0 0 460px; display: flex; flex-direction: column; align-items: center; justify-content: center; background: #090c10; border-right: 1px solid #30363d; padding: 12px; }
  .screen-wrap { flex: 1; display: flex; align-items: center; justify-content: center; min-height: 0; width: 100%; }
  #screen { max-height: 100%; max-width: 100%; border-radius: 10px; box-shadow: 0 0 24px rgba(0,0,0,.8); cursor: crosshair; background: #000; touch-action: none; }
  .nav-bar { display: flex; gap: 8px; margin-top: 10px; flex-wrap: wrap; justify-content: center; }
  .right { flex: 1; display: flex; flex-direction: column; padding: 14px; gap: 12px; overflow-y: auto; min-width: 0; }
  .card { background: #161b22; border: 1px solid #30363d; border-radius: 8px; padding: 12px; }
  .card h3 { font-size: 13px; color: #8b949e; margin-bottom: 8px; font-weight: 600; }
  .row { display: flex; gap: 8px; align-items: center; flex-wrap: wrap; }
  .row input[type=text] { flex: 1; background: #0d1117; border: 1px solid #30363d; color: #e6edf3; padding: 6px 10px; border-radius: 6px; font-size: 13px; }
  .info-grid { display: grid; grid-template-columns: repeat(auto-fill, minmax(180px, 1fr)); gap: 6px; font-size: 12px; color: #c9d1d9; }
  .term { background: #0d1117; border: 1px solid #30363d; border-radius: 6px; padding: 10px; font-family: Consolas, monospace; font-size: 12px; color: #c9d1d9; height: 260px; overflow-y: auto; white-space: pre-wrap; word-break: break-all; line-height: 1.45; }
  .ops-only { display: none !important; }
  body.ops #opsTop { display: flex !important; }
  body.ops .right { display: flex !important; }
  body.ops .left { flex: 0 0 460px; border-right: 1px solid #30363d; border-bottom: none; }
  body.ops .nav-bar { margin-top: 10px; }
  /* 极简模式：画面占满整屏，按钮更大更好按 */
  body:not(.ops) .left { flex: 1 1 auto; width: 100%; padding: 8px; }
  body:not(.ops) .nav-bar { gap: 10px; margin-top: 8px; }
  body:not(.ops) .nav-bar .btn { padding: 11px 20px; font-size: 15px; }
  @media (max-width: 900px) {
    .main { flex-direction: column; }
    .left { flex: 0 0 auto; max-height: 58vh; border-right: none; border-bottom: 1px solid #30363d; }
    .right { flex: 1; }
    body:not(.ops) .left { max-height: none; flex: 1 1 auto; }
  }
</style>
</head>
<body>
<div class="topbar">
  <span class="brand">⚡ 阿伟远控</span>
  <div id="opsTop" class="ops-only" style="display:none; align-items:center; gap:10px; flex-wrap:wrap;">
    <label style="font-size:12px">ID <input id="rid" style="width:82px" placeholder="6位ID"></label>
    <label style="font-size:12px">Token <input id="rtok" style="width:185px" placeholder="Token"></label>
    <button class="btn primary" onclick="connectRelay(true)">连接 / 重连</button>
    <button class="btn" onclick="toggleStream()" id="btnStream">推流: 开</button>
    <select id="quality" class="btn" onchange="applyStream()">
      <option value="2,55,12" selected>流畅 (540p · 12fps)</option>
      <option value="2,70,18">顺滑 (540p · 18fps)</option>
      <option value="1,60,8">高清 (1080p · 8fps)</option>
    </select>
  </div>
  <span id="connPill" class="pill">未连接</span>
  <span id="fpsPill" class="pill">0 fps</span>
  <button class="btn" style="margin-left:auto" onclick="logoutRemote()" title="退出登录">🔒 退出</button>
</div>

<div class="main">
  <div class="left">
    <div class="screen-wrap">
      <canvas id="screen" width="540" height="960"></canvas>
    </div>
    <div class="nav-bar">
      <button class="btn" onclick="sendKey('BACK')">◀ 返回</button>
      <button class="btn" onclick="sendKey('HOME')">● 主页</button>
      <button class="btn" onclick="sendKey('APP_SWITCH')">▢ 多任务</button>
      <button class="btn" onclick="wakeScreen()">☀ 亮屏</button>
      <button class="btn ops-only" onclick="sendCmd({cmd:'shot',scale:1,q:85})">📷 高清抓拍</button>
    </div>
  </div>

  <div class="right ops-only" style="display:none">
    <div class="card">
      <h3>设备状态（点击实时刷新）</h3>
      <div class="info-grid" id="devInfo">等待连接...</div>
    </div>

    <div class="card">
      <h3>快捷控制 &amp; 文本输入</h3>
      <div class="row" style="margin-bottom:8px">
        <button class="btn" onclick="sendCmd({cmd:'start',pkg:'com.awei.spoofer'})">🚀 打开阿伟</button>
        <button class="btn" onclick="sendCmd({cmd:'start',pkg:'com.example.app'})">💬 打开目标应用</button>
        <button class="btn primary" onclick="installLatest()">📦 一键升级 最新版 APK</button>
        <button class="btn" onclick="sendCmd({cmd:'logs',app:200})">📄 看 App 日志</button>
        <button class="btn" onclick="sendCmd({cmd:'status'})">🔄 刷新状态</button>
      </div>
      <div class="row">
        <input type="text" id="txtInput" placeholder="输入 ASCII 文本发送到手机当前焦点框（回车发送）" onkeydown="if(event.key==='Enter')sendText()">
        <button class="btn" onclick="sendText()">发送文本</button>
        <button class="btn" onclick="sendKey('ENTER')">回车</button>
        <button class="btn" onclick="sendKey('DEL')">退格</button>
      </div>
    </div>

    <div class="card" style="flex:1; display:flex; flex-direction:column; min-height:220px;">
      <h3>Root Shell 实时终端（uid=0 零延迟执行）</h3>
      <div id="term" class="term" style="flex:1; margin-bottom:8px;">准备就绪。\n</div>
      <div class="row">
        <input type="text" id="shInput" placeholder="输入 Shell 命令（如 dumpsys package com.awei.spoofer | grep versionName）" onkeydown="if(event.key==='Enter')sendShell()">
        <button class="btn primary" onclick="sendShell()">执行</button>
        <button class="btn" onclick="document.getElementById('term').textContent=''">清屏</button>
      </div>
    </div>
  </div>
</div>

<script>
let ws = null;
let streamOn = true;
let vw = 1080, vh = 1920;
let seq = 1;
let fpsCount = 0;
let lastFrameTs = Date.now();
// 控制端身份（relay 用它区分「本标签页重连」与「另一个控制端」）。
// 用 sessionStorage 而非内存变量：F5 刷新后仍是同一个 cid，能立即接管自己的旧连接，
// 不会因为刷新被当成「别人占用」而卡在 busy。新开标签页 = 新 cid = 不抢占。
const CID = (() => {
  let c = sessionStorage.getItem('awei_cid');
  if (!c) {
    c = (crypto.randomUUID ? crypto.randomUUID().replace(/-/g, '') : String(Math.random()).slice(2)).slice(0, 16);
    sessionStorage.setItem('awei_cid', c);
  }
  return c;
})();
let isDragging = false;
let lastMoveTs = 0;

const canvas = document.getElementById('screen');
const ctx = canvas.getContext('2d');

// ?ops=1 才显示运维面板（ID/Token/推流参数/设备状态/快捷控制/终端）
const OPS = new URLSearchParams(location.search).get('ops') === '1';
if (OPS) document.body.classList.add('ops');

document.getElementById('rid').value = localStorage.getItem('awei_rid') || '__DEFAULT_ID__';
document.getElementById('rtok').value = localStorage.getItem('awei_tok') || '__DEFAULT_TOKEN__';

setInterval(() => {
  document.getElementById('fpsPill').textContent = fpsCount + ' fps';
  fpsCount = 0;
}, 1000);

// 画面假死看门狗：链路可能被 NAT / 中间设备静默掐断，TCP 层不报错，
// 表现为「状态显示已连接、fps 归零、画面冻结」——用户看到的「莫名断开」。
// 每 3s 巡检：超过 12s 无新帧 → 先重发推流指令；再一个周期仍无帧 → 强制重连 WS。
let staleStrikes = 0;
setInterval(() => {
  if (!ws || ws.readyState !== 1 || !streamOn) return;
  const gap = Date.now() - lastFrameTs;
  if (gap < 12000) { staleStrikes = 0; return; }
  staleStrikes++;
  if (staleStrikes === 1) {
    logTerm('[watchdog] 画面冻结 ' + Math.round(gap / 1000) + 's，重发推流指令');
    applyStream();
    sendCmd({ cmd: 'status' });
  } else {
    logTerm('[watchdog] 画面仍无响应，强制重连桥接');
    staleStrikes = 0;
    try { ws.close(); } catch (e) {}
  }
  lastFrameTs = Date.now();
}, 3000);

function logTerm(s) {
  const el = document.getElementById('term');
  el.textContent += s + '\n';
  el.scrollTop = el.scrollHeight;
}

function setStatus(txt, cls) {
  const p = document.getElementById('connPill');
  p.textContent = txt;
  p.className = 'pill ' + (cls || '');
}

function logoutRemote() {
  const url = location.pathname.indexOf('/remote') === 0 ? '/remote/logout' : '/logout';
  fetch(url, { method: 'POST', credentials: 'same-origin' })
    .finally(() => location.reload());
}

function initWs() {
  const proto = location.protocol === 'https:' ? 'wss://' : 'ws://';
  // 本页有两种部署形态，WS 路径随之不同：
  //   ① 独立服务（awei-web.service, :18080）自己处理 /ws
  //   ② 挂在 download_server.py 下（:36092/remote）由它处理 /remote/ws
  // 早期写死 '/ws' 导致形态②永远 404 → 前端 2 秒无限重连（黑屏 0fps）
  const WSPATH = location.pathname.indexOf('/remote') === 0 ? '/remote/ws' : '/ws';
  ws = new WebSocket(proto + location.host + WSPATH);
  ws.binaryType = 'arraybuffer';
  ws.onopen = () => {
    setStatus('桥接已通，拨号中…', '');
    connectRelay();
  };
  ws.onclose = () => {
    setStatus('云端桥接断开，重连中…', 'err');
    setTimeout(initWs, 2000);
  };
  ws.onmessage = async (ev) => {
    if (typeof ev.data === 'string') {
      handleJson(JSON.parse(ev.data));
    } else {
      const blob = new Blob([ev.data], { type: 'image/jpeg' });
      const bmp = await createImageBitmap(blob);
      if (canvas.width !== bmp.width || canvas.height !== bmp.height) {
        canvas.width = bmp.width;
        canvas.height = bmp.height;
      }
      ctx.drawImage(bmp, 0, 0);
      bmp.close();
      fpsCount++;
      lastFrameTs = Date.now();
    }
  };
}

// 拨号重试状态：relay 是「单控制端」设计，任何新控制端拨入都会踢掉旧的，
// 且手机侧重连时会先拆除旧会话再重新注册，这段时间内拨号会返回「设备已断开」。
// 旧代码收到 ok=false 就停在那里，必须手动点「连接/重连」——这正是用户感知到的
// 「莫名其妙断开」。改为指数退避自动重拨，直到成功为止。
let redialTimer = null;
let redialDelay = 1000;

function scheduleRedial() {
  if (redialTimer) return;
  redialTimer = setTimeout(() => {
    redialTimer = null;
    if (!ws || ws.readyState !== 1) return;
    connectRelay();
  }, redialDelay);
  redialDelay = Math.min(redialDelay * 2, 5000);
}

function connectRelay(force) {
  const id = document.getElementById('rid').value.trim();
  const token = document.getElementById('rtok').value.trim();
  localStorage.setItem('awei_rid', id);
  localStorage.setItem('awei_tok', token);
  if (!ws || ws.readyState !== 1) return;
  ws.send(JSON.stringify({ _ctl: 'connect', id, token, cid: CID, force: !!force }));
}

function sendCmd(obj) {
  if (!ws || ws.readyState !== 1) return;
  obj.id = seq++;
  ws.send(JSON.stringify(obj));
}

function applyStream() {
  const parts = document.getElementById('quality').value.split(',').map(Number);
  sendCmd({ cmd: 'stream', on: streamOn, scale: parts[0], q: parts[1], fps: parts[2] });
}

function toggleStream() {
  streamOn = !streamOn;
  document.getElementById('btnStream').textContent = '推流: ' + (streamOn ? '开' : '关');
  applyStream();
}

function handleJson(m) {
  if (m._ctl === 'relay_status') {
    if (m.ok) {
      redialDelay = 1000;   // 拨通即重置退避
      setStatus('已连接 (' + (m.device || 'Android') + ')', 'ok');
      if (m.w && m.h) { vw = m.w; vh = m.h; }
      applyStream();
      sendCmd({ cmd: 'status' });
    } else {
      // 「设备已断开」多为手机侧短暂重连（relay 会先拆旧会话再重新注册）。
      // 旧代码只显示错误就停住 → 用户以为连接坏了。改为自动指数退避重拨。
      if (m.busy) {
        // 另一个控制端（别的标签页/别人）正占用手机：**不能快速重拨**，
        // 否则两个控制端会互相踢、每个只活 2 秒，表现为「一直断开」。
        // 改为 15 秒慢速重试，对方释放后能自动接上，且不会造成震荡。
        setStatus('已有其他控制端在线，15s 后重试', 'err');
        if (redialTimer) clearTimeout(redialTimer);
        redialTimer = setTimeout(() => {
          redialTimer = null;
          if (ws && ws.readyState === 1) connectRelay();
        }, 15000);
        return;
      }
      setStatus((m.msg || '未连接') + '，自动重试中…', 'err');
      scheduleRedial();
    }
    return;
  }
  if (m.vw && m.vh) { vw = m.vw; vh = m.vh; }
  if (m.cmd === 'status' && m.ok) {
    document.getElementById('devInfo').innerHTML =
      `<div>电量: <b>${m.battery}%</b> ${m.plugged ? '⚡充电中' : ''}</div>` +
      `<div>屏幕: <b>${m.screen ? '☀ 亮屏' : '🌙 息屏'}</b> (${m.w}x${m.h})</div>` +
      `<div>App版本: <b>${m.ver || '?'}</b></div>` +
      `<div>守护: <b>v${m.daemon || '?'}</b></div>` +
      `<div style="grid-column:1/-1; color:#8b949e">前台: ${(m.foreground || '').replace(/</g,'&lt;')}</div>`;
    return;
  }
  if (m.cmd === 'exec' || m.cmd === 'logs' || m.cmd === 'install') {
    if (m.out) logTerm(m.out);
    else logTerm(JSON.stringify(m));
    return;
  }
  if (m.ok === false && m.err) {
    logTerm('[ERR] ' + m.cmd + ': ' + m.err);
  }
}

function mapCoords(ev) {
  const rect = canvas.getBoundingClientRect();
  const rx = (ev.clientX - rect.left) / rect.width;
  const ry = (ev.clientY - rect.top) / rect.height;
  return [
    Math.max(0, Math.min(vw, Math.round(rx * vw))),
    Math.max(0, Math.min(vh, Math.round(ry * vh)))
  ];
}

canvas.addEventListener('pointerdown', (ev) => {
  if (ev.button === 2) return;
  canvas.setPointerCapture(ev.pointerId);
  isDragging = true;
  const [x, y] = mapCoords(ev);
  sendCmd({ cmd: 'touch', action: 'down', x, y });
});

canvas.addEventListener('pointermove', (ev) => {
  if (!isDragging) return;
  const now = performance.now();
  if (now - lastMoveTs < 25) return;
  lastMoveTs = now;
  const [x, y] = mapCoords(ev);
  sendCmd({ cmd: 'touch', action: 'move', x, y });
});

canvas.addEventListener('pointerup', (ev) => {
  if (!isDragging) return;
  isDragging = false;
  const [x, y] = mapCoords(ev);
  sendCmd({ cmd: 'touch', action: 'up', x, y });
});

canvas.addEventListener('contextmenu', (ev) => {
  ev.preventDefault();
  sendKey('BACK');
});

canvas.addEventListener('wheel', (ev) => {
  ev.preventDefault();
  const [x, y] = mapCoords(ev);
  const dy = ev.deltaY > 0 ? -360 : 360;
  sendCmd({ cmd: 'swipe', x1: x, y1: y, x2: x, y2: Math.max(100, Math.min(vh - 100, y + dy)), dur: 220 });
}, { passive: false });

function sendKey(name) {
  if (name === 'APP_SWITCH') sendCmd({ cmd: 'key', name: '187' });
  else sendCmd({ cmd: 'key', name });
}

function wakeScreen() {
  sendCmd({ cmd: 'exec', sh: 'input keyevent 224; input swipe 540 1600 540 600 220' });
}

function sendText() {
  const el = document.getElementById('txtInput');
  if (!el.value) return;
  sendCmd({ cmd: 'text', t: el.value });
  el.value = '';
}

function sendShell() {
  const el = document.getElementById('shInput');
  const sh = el.value.trim();
  if (!sh) return;
  logTerm('$ ' + sh);
  sendCmd({ cmd: 'exec', sh });
  el.value = '';
}

function installLatest() {
  if (!confirm('确认让手机从服务器下载并覆盖安装 AweiSpoofer-latest.apk？（v2守护进程不断线）')) return;
  logTerm('[安装] 开始下载安装 AweiSpoofer-latest.apk...');
  sendCmd({ cmd: 'install', name: 'AweiSpoofer-latest.apk' });
}

initWs();
</script>
</body>
</html>
"""

LOGIN_HTML = r"""<!DOCTYPE html>
<html lang="zh-CN">
<head>
<meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>阿伟远控 v2 · 登录验证</title>
<style>
  * { box-sizing: border-box; margin: 0; padding: 0; }
  body { background: #0f131a; color: #e6edf3; font-family: -apple-system, BlinkMacSystemFont, "Segoe UI", sans-serif; min-height: 100vh; display: flex; align-items: center; justify-content: center; padding: 20px; }
  .card { width: 100%; max-width: 360px; background: #161b22; border: 1px solid #30363d; border-radius: 12px; padding: 26px 22px; box-shadow: 0 12px 32px rgba(0,0,0,.5); }
  .brand { font-size: 18px; font-weight: 700; color: #58a6ff; margin-bottom: 6px; }
  .sub { font-size: 13px; color: #8b949e; margin-bottom: 18px; }
  input[type=password] { width: 100%; background: #0d1117; border: 1px solid #30363d; color: #e6edf3; padding: 11px 12px; border-radius: 8px; font-size: 16px; outline: none; margin-bottom: 12px; }
  input[type=password]:focus { border-color: #388bfd; }
  button { width: 100%; background: #1f6feb; border: 1px solid #388bfd; color: #fff; padding: 11px; border-radius: 8px; font-size: 15px; font-weight: 600; cursor: pointer; }
  button:hover { background: #388bfd; }
  button:disabled { opacity: .6; cursor: not-allowed; }
  .err { margin-top: 10px; font-size: 13px; color: #f85149; min-height: 18px; }
</style>
</head>
<body>
<form class="card" onsubmit="doLogin(event)">
  <div class="brand">⚡ 阿伟远控 v2</div>
  <div class="sub">请输入访问密码后进入云端控制台</div>
  <input id="pw" type="password" placeholder="访问密码" autocomplete="current-password" autofocus required>
  <button id="btn" type="submit">验证进入</button>
  <div id="err" class="err"></div>
</form>
<script>
async function doLogin(e) {
  e.preventDefault();
  const btn = document.getElementById('btn');
  const err = document.getElementById('err');
  const pw = document.getElementById('pw').value;
  err.textContent = '';
  btn.disabled = true;
  try {
    const url = location.pathname.indexOf('/remote') === 0 ? '/remote/login' : '/login';
    const r = await fetch(url, {
      method: 'POST',
      headers: { 'Content-Type': 'application/json' },
      credentials: 'same-origin',
      body: JSON.stringify({ password: pw })
    });
    const j = await r.json().catch(() => ({}));
    if (r.ok && j.ok) {
      location.reload();
      return;
    }
    err.textContent = j.error || ('登录失败 (' + r.status + ')');
  } catch (ex) {
    err.textContent = '网络异常: ' + ex.message;
  } finally {
    btn.disabled = false;
  }
}
</script>
</body>
</html>
"""


def _auth_hmac_key():
    seed = ("%s:%s:awei-remote-v2" % (WEB_PASS, DEFAULT_TOKEN)).encode("utf-8")
    return hashlib.sha256(seed).digest()


def _sign_auth_token(ts_int):
    ts_hex = "%x" % ts_int
    sig = hmac.new(_auth_hmac_key(), ts_hex.encode("ascii"), hashlib.sha256).hexdigest()
    return "%s.%s" % (ts_hex, sig)


def _verify_auth_token(val):
    if not WEB_PASS:
        return True
    if not val or "." not in val:
        return False
    parts = val.split(".", 1)
    if len(parts) != 2:
        return False
    ts_hex, sig = parts
    try:
        ts_int = int(ts_hex, 16)
    except ValueError:
        return False
    if ts_int + AUTH_TTL_SEC < int(time.time()):
        return False
    expected = hmac.new(_auth_hmac_key(), ts_hex.encode("ascii"), hashlib.sha256).hexdigest()
    return hmac.compare_digest(sig, expected)


def make_auth_cookie_header():
    tok = _sign_auth_token(int(time.time()))
    return "%s=%s; Path=/; HttpOnly; SameSite=Lax; Max-Age=%d" % (
        AUTH_COOKIE_NAME, tok, AUTH_TTL_SEC
    )


def make_logout_cookie_header():
    return "%s=; Path=/; HttpOnly; SameSite=Lax; Max-Age=0" % AUTH_COOKIE_NAME


def check_remote_auth(headers):
    """校验 Cookie 签名或 Bearer API Key（AWEL_REMOTE_PASS 为空时放行）。"""
    if not WEB_PASS:
        return True
    auth = headers.get("Authorization") or headers.get("authorization") or ""
    if auth.startswith("Bearer ") and hmac.compare_digest(auth[7:].strip(), API_KEY):
        return True
    cookie_hdr = headers.get("Cookie") or headers.get("cookie") or ""
    for item in cookie_hdr.split(";"):
        k, sep, v = item.strip().partition("=")
        if sep and k == AUTH_COOKIE_NAME:
            if _verify_auth_token(v.strip()):
                return True
    return False


def handle_login(body_bytes):
    """校验密码并签发 HttpOnly Cookie。返回 (status, json_obj, set_cookie_or_None)。"""
    pw = ""
    try:
        raw = body_bytes.decode("utf-8")
        if raw.lstrip().startswith("{"):
            pw = str(json.loads(raw).get("password") or "")
        else:
            import urllib.parse
            qs = urllib.parse.parse_qs(raw)
            pw = str((qs.get("password") or [""])[0])
    except Exception:
        return 400, {"ok": False, "error": "请求格式错误"}, None
    if not hmac.compare_digest(pw, WEB_PASS):
        time.sleep(0.3)
        return 403, {"ok": False, "error": "密码错误"}, None
    return 200, {"ok": True}, make_auth_cookie_header()


def pack_tcp_frame(ftype, payload):
    return v2_hub.pack_tcp_frame(ftype, payload)


def read_exact(sock, n):
    buf = b""
    while len(buf) < n:
        c = sock.recv(n - len(buf))
        if not c:
            raise ConnectionError("closed")
        buf += c
    return buf


def read_tcp_frame(sock):
    return v2_hub.read_tcp_frame(sock)


def ws_send(ws_sock, lock, opcode, data):
    header = bytearray()
    header.append(0x80 | opcode)
    length = len(data)
    if length < 126:
        header.append(length)
    elif length < 65536:
        header.append(126)
        header.extend(struct.pack(">H", length))
    else:
        header.append(127)
        header.extend(struct.pack(">Q", length))
    with lock:
        ws_sock.sendall(bytes(header) + data)


def ws_recv(ws_sock):
    b1, b2 = read_exact(ws_sock, 2)
    opcode = b1 & 0x0F
    masked = (b2 & 0x80) != 0
    length = b2 & 0x7F
    if length == 126:
        (length,) = struct.unpack(">H", read_exact(ws_sock, 2))
    elif length == 127:
        (length,) = struct.unpack(">Q", read_exact(ws_sock, 8))
    mask = read_exact(ws_sock, 4) if masked else b"\x00\x00\x00\x00"
    payload = bytearray(read_exact(ws_sock, length))
    if masked:
        for i in range(length):
            payload[i] ^= mask[i % 4]
    return opcode, bytes(payload)


class RelayBridge(object):
    """单个 /remote WS 连接的轻量适配器，底层复用到共享 v2_hub.DeviceHub。"""

    def __init__(self, ws_sock, ws_lock):
        self.ws_sock = ws_sock
        self.ws_lock = ws_lock
        self.alive = True
        self.cid = ""
        self._hub = None
        self._sub = v2_hub.HubSubscriber(self._hub_send_json, self._hub_send_bin)

    def _hub_send_json(self, obj):
        if not self.alive:
            return False
        data = json.dumps(obj).encode("utf-8")
        try:
            ws_send(self.ws_sock, self.ws_lock, 0x1, data)
            return True
        except Exception:
            self.alive = False
            return False

    def _hub_send_bin(self, data, is_stream=False):
        if not self.alive:
            return False
        header = bytearray()
        header.append(0x80 | 0x2)
        length = len(data)
        if length < 126:
            header.append(length)
        elif length < 65536:
            header.append(126)
            header.extend(struct.pack(">H", length))
        else:
            header.append(127)
            header.extend(struct.pack(">Q", length))
        pkt = bytes(header) + data
        if is_stream:
            # 若某浏览器标签正在阻塞发送，直接丢弃多余视频帧，绝不卡死共享 Hub 读取循环
            if not self.ws_lock.acquire(blocking=False):
                return True
            try:
                self.ws_sock.sendall(pkt)
                return True
            except Exception:
                self.alive = False
                return False
            finally:
                self.ws_lock.release()
        try:
            with self.ws_lock:
                self.ws_sock.sendall(pkt)
            return True
        except Exception:
            self.alive = False
            return False

    def send_ws_json(self, obj):
        self._hub_send_json(obj)

    def connect(self, rid, token, force=False, cid=""):
        self.cid = (cid or "")[:32]
        rid = str(rid or "").strip()
        hub = v2_hub.get_hub(rid, RELAY_HOST, RELAY_PORT)
        if self._hub is not None and self._hub is not hub:
            self._hub.remove_subscriber(self._sub)
            self._sub.alive = self.alive
        self._hub = hub
        hub.add_subscriber(self._sub)
        try:
            info = hub.ensure_connected(
                token,
                force_reopen=bool(force),
                dial_force=bool(force),
                timeout=15.0,
            )
            self.send_ws_json({
                "_ctl": "relay_status",
                "ok": True,
                "device": info.get("device"),
                "w": info.get("w"),
                "h": info.get("h"),
            })
        except v2_hub.HubError as e:
            if e.busy:
                self.send_ws_json({"_ctl": "relay_status", "ok": False,
                                   "busy": True, "msg": "已有其他控制端在线"})
            else:
                self.send_ws_json({"_ctl": "relay_status", "ok": False, "msg": str(e)})
        except Exception as e:
            self.send_ws_json({"_ctl": "relay_status", "ok": False, "msg": "连接异常: %s" % e})

    def send_to_relay(self, obj):
        hub = self._hub
        if hub is None or not self.alive:
            return
        hub.send_ws_cmd(self._sub, obj)

    def close(self):
        self.alive = False
        hub = self._hub
        self._hub = None
        if hub is not None:
            hub.remove_subscriber(self._sub)


class Handler(BaseHTTPRequestHandler):
    default_id = DEFAULT_ID
    default_token = DEFAULT_TOKEN

    def log_message(self, fmt, *args):
        pass

    def do_POST(self):
        path = self.path.split("?")[0]
        if path in ("/login", "/remote/login"):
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
            if cookie:
                self.send_header("Set-Cookie", cookie)
            self.end_headers()
            self.wfile.write(payload)
            return
        if path in ("/logout", "/remote/logout"):
            self.send_response(200)
            self.send_header("Content-Type", "application/json; charset=utf-8")
            self.send_header("Set-Cookie", make_logout_cookie_header())
            self.end_headers()
            self.wfile.write(b'{"ok":true}')
            return
        self.send_error(404, "Not Found")

    def do_GET(self):
        path = self.path.split("?")[0]
        if path in ("/logout", "/remote/logout"):
            self.send_response(302)
            self.send_header("Set-Cookie", make_logout_cookie_header())
            self.send_header("Location", "/")
            self.end_headers()
            return
        if path == "/ws" and self.headers.get("Upgrade", "").lower() == "websocket":
            if not check_remote_auth(self.headers):
                self.send_error(401, "Unauthorized")
                return
            key = self.headers.get("Sec-WebSocket-Key", "")
            accept = base64.b64encode(
                hashlib.sha1((key + WS_GUID).encode("ascii")).digest()).decode("ascii")
            self.send_response(101, "Switching Protocols")
            self.send_header("Upgrade", "websocket")
            self.send_header("Connection", "Upgrade")
            self.send_header("Sec-WebSocket-Accept", accept)
            self.end_headers()
            ws_lock = threading.Lock()
            bridge = RelayBridge(self.connection, ws_lock)
            try:
                while True:
                    op, pl = ws_recv(self.connection)
                    if op == 0x8:
                        break
                    if op == 0x9:
                        ws_send(self.connection, ws_lock, 0xA, pl)
                        continue
                    if op == 0x1:
                        j = json.loads(pl.decode("utf-8"))
                        if j.get("_ctl") == "connect":
                            threading.Thread(
                                target=bridge.connect,
                                args=(j.get("id", ""), j.get("token", ""),
                                      bool(j.get("force", False)), j.get("cid", "")),
                                daemon=True
                            ).start()
                        else:
                            bridge.send_to_relay(j)
            except Exception:
                pass
            finally:
                bridge.close()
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

        html = HTML_PAGE.replace("__DEFAULT_ID__", self.default_id).replace(
            "__DEFAULT_TOKEN__", self.default_token)
        data = html.encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "text/html; charset=utf-8")
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.end_headers()
        self.wfile.write(data)


def main():
    ap = argparse.ArgumentParser(description="阿伟远控 v2 服务端 Web 控制台")
    ap.add_argument("--id", default=DEFAULT_ID, help="手机端 v2 守护进程 6 位远程 ID")
    ap.add_argument("--token", default=DEFAULT_TOKEN, help="配对 Token")
    ap.add_argument("--port", type=int, default=18080, help="对外监听端口")
    ap.add_argument("--host", default="0.0.0.0", help="监听地址")
    args = ap.parse_args()

    Handler.default_id = args.id
    Handler.default_token = args.token
    server = ThreadingHTTPServer((args.host, args.port), Handler)
    print("[AweiWeb] 云端控制台监听 %s:%d → relay %s:%d (默认 ID=%s)" % (
        args.host, args.port, RELAY_HOST, RELAY_PORT, args.id), flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass


if __name__ == "__main__":
    main()
