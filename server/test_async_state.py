# -*- coding: utf-8 -*-
"""
awei_api 任务状态机离线自测（不联网、不碰服务器、不碰手机）

覆盖：
  1. 同步模式行为与旧版一致（200 / status=running / 落盘）
  2. 异步模式立刻返回 202 + queued，后台线程推进到 running
  3. 幂等：有在途任务时第二次调用 409
  4. 收尾：手机服务消失 + 过宽限期 → running 转 finished，幂等锁释放
  5. 失败路径：照片下发失败 → failed + error 落盘
  6. _cleanup_jobs 不清理在途任务
  7. 重启恢复：_load_jobs 能读回状态

运行：python _tmp/relay/test_async_state.py
"""
import io
import json
import os
import sys
import tempfile
import time
import types

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)

# ------------------------------------------------------------------ 打桩环境
# 照片目录与 jobs 文件都指到临时目录，绝不污染线上文件
TMP = tempfile.mkdtemp(prefix="awei_state_test_")
os.environ["AWEL_API_PHOTO_DIR"] = os.path.join(TMP, "photo")
os.environ["AWEL_API_JOBS_FILE"] = os.path.join(TMP, "api_jobs.json")
os.makedirs(os.environ["AWEL_API_PHOTO_DIR"], exist_ok=True)

try:
    import awei_api  # noqa: E402
except ImportError:  # 开源库不含一键跑服务端（awei_api 属私有组件）
    print("SKIP: awei_api not available in the open-source tree")
    raise SystemExit(0)

FAILS = []
PASSES = []


def check(name, cond, detail=""):
    if cond:
        PASSES.append(name)
        print("  PASS  %s" % name)
    else:
        FAILS.append("%s %s" % (name, detail))
        print("  FAIL  %s  %s" % (name, detail))


# 一张最小合法 JPEG（SOI + 最小数据 + EOI），够过 _is_jpeg
JPEG = b"\xff\xd8" + b"\x00" * 64 + b"\xff\xd9"

# 打桩：手机侧永远「照片下载成功 + am 启动成功」
CALLS = []


def fake_sh(cmd, timeout=200.0, seq=1):
    CALLS.append(cmd)
    # 顺序要紧：start_cmd 里也带 photo_path（含 camera_source），必须先判 START
    if "MOCK_TASK_START" in cmd:
        return 0, "Starting service: Intent { act=com.awei.spoofer.MOCK_TASK_START }"
    if "camera_source" in cmd:
        return 0, "PHOTO_OK size=1024 owner=10000:10000"
    return 0, ""


awei_api.sh = fake_sh

# 打桩：手机侧服务是否在跑（供 get_status 用）
STATE = {"svc_running": False, "stage": "[MockTask] 测试用阶段"}


def fake_device_rpc(payload, timeout=200.0):
    raise AssertionError("不应该走真实 device_rpc")


awei_api.device_rpc = fake_device_rpc

_orig_get_status = awei_api.get_status


def fake_get_status(query):
    """只模拟手机那段 shell，其余复用真实现（这样才能测到收尾逻辑）。"""
    running = STATE["svc_running"]
    out = "===SVC===\n%d\n===STAGE===\n%s\n===TAIL===\n%s\n" % (
        1 if running else 0, STATE["stage"], STATE["stage"]
    )
    # 直接走真实现的解析段：构造等价路径
    return _orig_get_status.__wrapped__(query) if hasattr(_orig_get_status, "__wrapped__") else (200, {
        "ok": True, "running": running, "stage": STATE["stage"],
    })


# 简化：直接替换 get_status 内部的 sh 结果
def patch_status_source(running, stage):
    STATE["svc_running"] = running
    STATE["stage"] = stage
    awei_api.sh = lambda cmd, timeout=200.0, seq=1: (
        (0, "===SVC===\n%d\n===STAGE===\n%s\n===TAIL===\n%s" % (
            1 if STATE["svc_running"] else 0, STATE["stage"], STATE["stage"]))
        if "===SVC===" in cmd or "dumpsys" in cmd
        else fake_sh(cmd, timeout, seq)
    )


def body(async_mode=False, job=None):
    b = {
        "name": "测试同学",
        "card": "20230001",
        "target_m": 3100,
        "auto_submit": False,
        "do_bind": True,
        "photo_base64": __import__("base64").b64encode(JPEG).decode(),
    }
    if async_mode:
        b["async"] = True
    if job:
        b["_job"] = job
    return b


print("\n=== 1. 同步模式（默认，行为应与旧版一致）===")
patch_status_source(False, "")
code, payload = awei_api.start_run(body(job="aaaa1111"))
check("同步返回 200", code == 200, "got %s %s" % (code, payload))
check("status=running", payload.get("status") == "running", str(payload.get("status")))
check("job 回显正确", payload.get("job") == "aaaa1111")
rec = awei_api._jobs.get("aaaa1111", {})
check("落盘 status=running", rec.get("status") == "running", str(rec.get("status")))

print("\n=== 2. 幂等：有在途任务时第二次 409 ===")
code2, payload2 = awei_api.start_run(body(job="bbbb2222"))
check("第二次 409", code2 == 409, "got %s %s" % (code2, payload2))
check("照片未被覆盖（bbbb2222 不存在）", "bbbb2222" not in awei_api._jobs)

print("\n=== 3. 收尾：服务消失 + 过宽限期 → finished，锁释放 ===")
# 把 running_since 往前推，模拟「已跑很久」
with awei_api._jobs_lock:
    awei_api._jobs["aaaa1111"]["running_since"] = time.time() - 9999
patch_status_source(False, "[MockTask] 已为你停在安全位置")
code3, st3 = awei_api.get_status({"job": ["aaaa1111"]})
check("get_status 200", code3 == 200)
check("job_status=finished", st3.get("job_status") == "finished", str(st3.get("job_status")))
check("内存已转 finished", awei_api._jobs["aaaa1111"].get("status") == "finished")

print("\n=== 4. 锁已释放：新任务可以下发 ===")
patch_status_source(False, "")
code4, payload4 = awei_api.start_run(body(job="cccc3333"))
check("新任务 200", code4 == 200, "got %s %s" % (code4, payload4))

print("\n=== 5. 宽限期内不误判结束 ===")
awei_api._set_job_status("cccc3333", "running", stage="刚开始跑")
patch_status_source(False, "")  # 服务还没出现（am 刚返回）
code5, st5 = awei_api.get_status({"job": ["cccc3333"]})
check("宽限期内仍 running", st5.get("job_status") == "running", str(st5.get("job_status")))

print("\n=== 6. 异步模式：立刻 202，后台推进 ===")
# 先让 cccc3333 结束
with awei_api._jobs_lock:
    awei_api._jobs["cccc3333"]["running_since"] = time.time() - 9999
awei_api.get_status({"job": ["cccc3333"]})
patch_status_source(False, "")
code6, payload6 = awei_api.start_run(body(async_mode=True, job="dddd4444"))
check("异步返回 202", code6 == 202, "got %s %s" % (code6, payload6))
check("异步 status=queued", payload6.get("status") == "queued", str(payload6.get("status")))
time.sleep(0.8)   # 等后台线程跑完 fake_sh
with awei_api._jobs_lock:
    st6 = awei_api._jobs.get("dddd4444", {}).get("status")
check("后台已推进到 running", st6 == "running", str(st6))

print("\n=== 7. 失败路径：照片下发失败 → failed + error ===")
with awei_api._jobs_lock:
    awei_api._jobs["dddd4444"]["running_since"] = time.time() - 9999
awei_api.get_status({"job": ["dddd4444"]})


def fail_sh(cmd, timeout=200.0, seq=1):
    if "MOCK_TASK_START" in cmd:
        return 0, "Starting service: Intent { }"
    if "camera_source" in cmd:
        return 3, "DOWNLOAD_FAIL size=0"
    return 0, ""


patch_status_source(False, "")
awei_api.sh = lambda cmd, timeout=200.0, seq=1: (
    (0, "===SVC===\n0\n===STAGE===\n\n===TAIL===\n") if "===SVC===" in cmd or "dumpsys" in cmd
    else fail_sh(cmd, timeout, seq)
)
code7, payload7 = awei_api.start_run(body(job="eeee5555"))
check("失败返 502", code7 == 502, "got %s %s" % (code7, payload7))
rec7 = awei_api._jobs.get("eeee5555", {})
check("落盘 status=failed", rec7.get("status") == "failed", str(rec7.get("status")))
check("带 error 字段", bool(rec7.get("error")), str(rec7.get("error")))
check("failed 不占幂等锁", awei_api._has_active_job() is None, str(awei_api._has_active_job()))

print("\n=== 8. _cleanup_jobs 不清理在途任务 ===")
old_keep = awei_api.JOBS_KEEP
awei_api.JOBS_KEEP = 2
# 直接建一条真实记录再置 running（_set_job_status 对不存在的 job 按设计静默跳过）
with awei_api._jobs_lock:
    awei_api._jobs["ffff6666"] = {"job": "ffff6666", "ts": time.time(), "status": "queued"}
awei_api._set_job_status("ffff6666", "running", stage="在跑")
awei_api._cleanup_jobs()
check("在途任务未被清理", "ffff6666" in awei_api._jobs)
awei_api.JOBS_KEEP = old_keep

print("\n=== 9. 落盘文件可回读 ===")
with open(os.environ["AWEL_API_JOBS_FILE"], encoding="utf-8") as f:
    disk = json.load(f)
check("磁盘含 ffff6666", "ffff6666" in disk)
check("磁盘状态为 running", disk["ffff6666"]["status"] == "running", str(disk["ffff6666"].get("status")))
check("磁盘含 failed 记录", disk.get("eeee5555", {}).get("status") == "failed")

# ------------------------------------------------------------------
print("\n=== 10. 下发通道锁必然释放（失败路径也不例外）===")
# 先清掉在途任务，保证能进到下发
with awei_api._jobs_lock:
    awei_api._jobs.pop("ffff6666", None)
patch_status_source(False, "")


def boom_sh(cmd, timeout=200.0, seq=1):
    if "===SVC===" in cmd or "dumpsys" in cmd:
        return 0, "===SVC===\n0\n===STAGE===\n\n===TAIL===\n"
    raise RuntimeError("模拟底层 RPC 崩溃")


awei_api.sh = boom_sh
code10, payload10 = awei_api.start_run(body(job="9999aaaa"))
check("异常路径返回 503/502", code10 in (502, 503), "got %s %s" % (code10, payload10))
check("异常路径也落 failed", awei_api._jobs.get("9999aaaa", {}).get("status") == "failed",
      str(awei_api._jobs.get("9999aaaa", {}).get("status")))
check("下发锁已释放（可再次获取）", awei_api._dispatch_lock.acquire(timeout=0.1))
awei_api._dispatch_lock.release()

print("\n=== 11. 队列路径 _skip_guard 不被内存幂等锁挡住 ===")
patch_status_source(False, "")
awei_api.sh = fake_sh
# 造一个在途任务，模拟「上一单还没被 get_status 收尾」
with awei_api._jobs_lock:
    awei_api._jobs["aaaa0000"] = {
        "job": "aaaa0000", "ts": time.time(), "status": "running",
        "running_since": time.time(),
    }
code11a, p11a = awei_api.start_run(body(job="bbbb1111"))
check("普通路径被幂等锁拒绝 409", code11a == 409, "got %s" % code11a)
b11 = body(job="bbbb1111")
b11["_skip_guard"] = True
code11b, p11b = awei_api.start_run(b11)
check("队列路径跳过内存锁并成功", code11b == 200, "got %s %s" % (code11b, p11b))

print("\n=== 12. H16 兜底：未轮询 ?job= 时上一单已过宽限期，发第二单自动收尾不 409 ===")
with awei_api._jobs_lock:
    awei_api._jobs.pop("aaaa0000", None)
    awei_api._jobs["bbbb1111"]["running_since"] = time.time() - 9999
patch_status_source(False, "[MockTask] 已为你停在安全位置")
code12, p12 = awei_api.start_run(body(job="cccc2222"))
check("自动收尾上一单并放行第二单 200", code12 == 200, "got %s %s" % (code12, p12))
check("上一单已被收尾为 finished", awei_api._jobs["bbbb1111"].get("status") == "finished",
      str(awei_api._jobs["bbbb1111"].get("status")))

print("\n" + "=" * 60)
print("PASS %d / FAIL %d" % (len(PASSES), len(FAILS)))
if FAILS:
    print("失败项：")
    for f in FAILS:
        print("  - " + f)
    sys.exit(1)
print("全部通过")
