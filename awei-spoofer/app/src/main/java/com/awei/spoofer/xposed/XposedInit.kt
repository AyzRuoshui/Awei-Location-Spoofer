package com.awei.spoofer.xposed

import android.app.Application
import android.content.Context
import android.net.Uri
import android.os.Handler
import android.os.Looper
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.XposedHelpers
import de.robv.android.xposed.callbacks.XC_LoadPackage
import com.awei.spoofer.camera.StreamManager
import com.awei.spoofer.data.HookConfigStore
import com.awei.spoofer.data.HookStatusStore
import com.awei.spoofer.xposed.hooks.CnSdkHook
import com.awei.spoofer.xposed.hooks.DetectionHook
import com.awei.spoofer.xposed.hooks.DetectionHideHook
import com.awei.spoofer.xposed.hooks.LocationHook
import com.awei.spoofer.xposed.hooks.Camera1Hook
import com.awei.spoofer.xposed.hooks.Camera2Hook
import com.awei.spoofer.xposed.hooks.RecordingHook
import com.awei.spoofer.xposed.hooks.ImageHook
import com.awei.spoofer.xposed.hooks.SensorHook
import com.awei.spoofer.xposed.hooks.WifiCellHook
import com.awei.spoofer.xposed.hooks.CameraXPhotoHook
import com.awei.spoofer.xposed.hooks.ActivityRecognitionHook
import com.awei.spoofer.xposed.hooks.PackageHideHook
import com.awei.spoofer.xposed.hooks.StackHideHook
import com.awei.spoofer.xposed.hooks.TencentLocationHook

class XposedInit : IXposedHookLoadPackage {

    // 必须 lazy：LSPosed 在 Zygote fork 后立即 Class.newInstance 实例化模块类，
    // 早于 ActivityThread.main 的 Looper.prepareMainLooper()——构造期 getMainLooper()
    // 为 null，Handler(null) 抛 NPE 会让整个类加载失败，所有 hook 一个都装不上
    // （1.1.10 实测：LSPosed 日志 88 次 "Failed to load class" 全是这个 NPE，
    // 宿主进程同样失败 → 模拟位置在该宿主永远不生效）。首次使用在 Application.attach
    // 之后（loadAndSchedule），此时主线程 Looper 必已就绪
    private val handler by lazy { Handler(Looper.getMainLooper()) }

    override fun handleLoadPackage(lpp: XC_LoadPackage.LoadPackageParam) {
        // 1.1.31：Hook 日志 tag 带完整进程名（主进程=包名不变；子进程=
        // <包名>:<子进程名>），多进程日志在导出里可分辨
        XLog.processName = lpp.processName
        // 1.1.45 崩溃栈自捕获：目标进程闪退时把未捕获异常栈同步写进主 App 日志
        //（导日志即得崩溃现场），再链回系统默认 handler 照常结束进程
        // 1.1.47：进程级只装一次——LSPosed 因宿主热修复重分发时不再叠 handler
        //（否则一次崩溃写多份"崩溃捕获"，混淆现场）
        installCrashCapture()
        // 不 hook 自身；但若 LSPosed 作用域勾选了本 App，LSPosed 会把模块注入自身进程——
        // 等 Application.attach 拿到 Context 后同进程直写"已注入"标记（HookStatusStore），
        // 供主 App 状态页体检确认"模块已启用+勾选了本 App"。不安装任何 hook，行为零影响
        if (lpp.packageName == SELF_PKG) {
            // 能走到这里 = LSPosed 已把本模块加载进本 App 进程。进程内静态标志，
            // 供体检区分"没注入(作用域/强停)" vs "注入了但自标记没写(异常)"
            HookStatusStore.selfLoadedInProcess = true
            XposedHelpers.findAndHookMethod(
                Application::class.java, "attach", Context::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        try {
                            HookStatusStore.selfRecord((param.args[0] as Context).applicationContext)
                        } catch (t: Throwable) {
                        }
                    }
                }
            )
            return
        }
        if (lpp.appInfo == null) return

        // 系统核心进程不动
        if (lpp.packageName == "android" || lpp.processName == "system_server") return

        // 每模块独立 try/catch：单个模块挂载失败（如 hookAllMethods 命中抽象方法声明、
        // ROM 差异缺方法）不得拖垮其余模块——旧的单 try 包全部会在第一个失败点中断，
        // 后面的模块一个都装不上。成功数上浮日志：自检"hook 装了几个"不用猜
        var ok = 0
        val modules = arrayOf(
            "LocationHook" to { LocationHook.hook(lpp.classLoader) },
            "CnSdkHook" to { CnSdkHook.hook(lpp.classLoader) },
            "DetectionHook" to { DetectionHook.hook() },
            "WifiCellHook" to { WifiCellHook.hook() },
            "SensorHook" to { SensorHook.hook() },
            "Camera2Hook" to { Camera2Hook.hook() },
            "Camera1Hook" to { Camera1Hook.hook() },
            "ImageHook" to { ImageHook.hook() },
            "RecordingHook" to { RecordingHook.hook() },
            "CameraXPhotoHook" to { CameraXPhotoHook.hook(lpp.classLoader) },
            "DetectionHideHook" to { DetectionHideHook.hook() },
            "ActivityRecognitionHook" to { ActivityRecognitionHook.hook(lpp.classLoader) },
            // 1.1.5 存在性反检测：PackageManager 侧门全堵 + 堆栈帧过滤
            "PackageHideHook" to { PackageHideHook.hook() },
            "StackHideHook" to { StackHideHook.hook() },
            // 1.1.9 腾讯位置服务 SDK：部分宿主应用的定位主路径
            "TencentLocationHook" to { TencentLocationHook.hook(lpp.classLoader) },
        )
        for ((name, fn) in modules) {
            try {
                fn()
                ok++
            } catch (t: Throwable) {
                XposedBridge.log("awei: $name hook failed: $t")
                XLog.e("模块 $name 安装失败: ${t.javaClass.simpleName}")
            }
        }
        XLog.i("进程 ${lpp.processName} hook 安装完成（$ok/${modules.size} 模块）")

        // Application.attach 拿到 context 后读配置（进程级只挂一次：
        // LSPosed 热修复重分发时 attach 早已发生，重复挂只会让 attach 后配置加载多份）
        if (attachHookInstalled.compareAndSet(false, true)) {
            XposedHelpers.findAndHookMethod(
                Application::class.java, "attach", Context::class.java,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        try {
                            val app = param.thisObject as Application
                            if (app.packageName != lpp.packageName) return
                            val ctx = param.args[0] as Context
                            // 1.1.32：子进程准确进程名识别（如 <包名>:<子进程名>）
                            try {
                                val curProc = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) {
                                    Application.getProcessName()
                                } else {
                                    java.io.File("/proc/self/cmdline").readText().trim().trimEnd(0.toChar())
                                }
                                if (!curProc.isNullOrBlank()) {
                                    XLog.processName = curProc
                                }
                            } catch (t: Throwable) {
                            }
                            XLog.attach(ctx)
                            XLog.i("目标进程 Application attach，开始加载配置")
                            TencentLocationHook.hook(ctx.classLoader)
                            reportStatus(ctx)
                            loadAndSchedule(ctx)
                        } catch (t: Throwable) {
                            XposedBridge.log("awei: attach hook failed: $t")
                        }
                    }
                }
            )
        }
    }

    /**
     * 1.1.45：进程未捕获异常栈捕获。某 Android 9 宿主上"启动即闪退"
     *（子进程/主进程崩溃循环）静态审计未能定位根因——与其盲改，装上崩溃
     * 现场采集，下一次复现即得精确堆栈（XLog.syncWrite 同步落盘，绕开异步池
     * 的进程死亡竞态）。必须链回前 handler：系统的 KillApplicationHandler 负责
     * 真正结束进程，吞掉异常进程反而会挂死。栈文本上限 6KB（binder/日志安全）。
     */
    private fun installCrashCapture() {
        if (!crashCaptureInstalled.compareAndSet(false, true)) return
        try {
            val prev = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler { t, e ->
                try {
                    val sb = StringBuilder(2048)
                    sb.append("未捕获异常（进程=").append(XLog.processName)
                        .append(" 线程=").append(t.name).append("）: ")
                        .append(e.javaClass.name).append(": ").append(e.message)
                    var c: Throwable? = e
                    var depth = 0
                    while (c != null && depth < 6 && sb.length < 6144) {
                        if (depth > 0) sb.append("\nCaused by: ").append(c.javaClass.name)
                            .append(": ").append(c.message)
                        sb.append('\n')
                        for (el in c.stackTrace) {
                            sb.append("  at ").append(el.toString()).append('\n')
                            if (sb.length > 6144) break
                        }
                        c = c.cause
                        depth++
                    }
                    XLog.syncWrite('E', "崩溃捕获\n$sb")
                } catch (_: Throwable) {
                }
                prev?.uncaughtException(t, e)
            }
        } catch (_: Throwable) {
        }
    }

    /** 1.1.16：后台小任务统一入口（此前 15s 刷新周期每次裸建 4 条 Thread，churn 无谓）；daemon */
    private fun bg(block: () -> Unit) {
        val t = Thread(block, "bg-worker")
        t.isDaemon = true
        t.start()
    }

    private var scheduled = false

    private fun loadAndSchedule(ctx: Context) {
        loadConfig(ctx)
        loadCameraVideo(ctx)
        loadWifiIdentity(ctx)
        // 1.1.14 配置即时推送：HookConfigStore.save 写入后 notifyChange，此处 observer
        // 秒级触发 loadConfig（15s 轮询降为兜底）——待命/起跑/暂停切换若靠轮询，
        // 两 App 会出现最长 15s 的"一个在走一个站着"不同步窗口
        try {
            val obs = object : android.database.ContentObserver(handler) {
                override fun onChange(selfChange: Boolean) {
                    bg { loadConfig(ctx) }
                }
            }
            ctx.contentResolver.registerContentObserver(
                Uri.parse("content://$SELF_PKG.config/current"), true, obs
            )
        } catch (t: Throwable) {
            XposedBridge.log("awei: config observer register failed: $t")
        }
        if (scheduled) return
        scheduled = true
        // 定期刷新配置（开关/参数变更）+ 心跳上报（主 App 体检页判断注入活跃度）。
        // 15s 周期：停止伪装/改配置最迟 15s 生效（60s 时用户会以为"关了没用"）；
        // IPC 成本为单条 provider 查询，可忽略
        val refresh = object : Runnable {
            override fun run() {
                loadConfig(ctx)
                loadCameraVideo(ctx)
                loadWifiIdentity(ctx)
                reportStatus(ctx)
                handler.postDelayed(this, 15_000L)
            }
        }
        handler.postDelayed(refresh, 15_000L)
    }

    /** WiFi 身份（假 AP）配置下发到 WifiCellHook。
     *  contentResolver 查询是 IPC：15s 周期在目标 App 主线程上同步执行会卡顿，移入后台 */
    private fun loadWifiIdentity(ctx: Context) {
        bg {
            try {
                val ssid = queryString(ctx, "wifi_ssid")
                val bssid = queryString(ctx, "wifi_bssid")
                val rssi = queryString(ctx, "wifi_rssi")?.toIntOrNull()
                if (ssid != null || bssid != null || rssi != null) {
                    WifiCellHook.applyIdentity(
                        ssid ?: WifiCellHook.fakeSsid,
                        bssid ?: WifiCellHook.fakeBssid,
                        rssi ?: WifiCellHook.fakeRssi
                    )
                }
            } catch (t: Throwable) {
            }
        }
    }

    @Volatile
    private var lastVideoUri: String? = null

    @Volatile
    private var lastImageUri: String? = null

    // 远程/网络源的状态描述只在变化时打日志：15s 刷新周期无变化也打会把目标 App 日志刷屏
    @Volatile
    private var lastRemoteDesc: String? = null

    private fun loadCameraVideo(ctx: Context) {
        bg {
            try {
                val enabled = queryBoolean(ctx, "cam_enabled") ?: false
                val source = queryString(ctx, "cam_source") ?: "file"
                val mirror = queryBoolean(ctx, "cam_mirror") ?: false
                // 1.1.66：画面补偿角（0/90/180/270）——随配置轮询热生效，无需重启宿主
                val rotOff = (queryInt(ctx, "cam_rotate_offset") ?: 0).let { ((it % 360) + 360) % 360 }
                if (rotOff != StreamManager.rotateOffset) {
                    XLog.i("画面补偿角度 ${StreamManager.rotateOffset}° → ${rotOff}°")
                    StreamManager.rotateOffset = rotOff
                }
                var mirrorChanged = false
                val wasActive = StreamManager.cameraActive
                if (mirror != StreamManager.mirror) {
                    // 镜像模式切换：直连/中转/远程绘制是不同渲染路径，停流强制按新模式重建
                    XLog.i("镜像模式切换 ${StreamManager.mirror} → $mirror")
                    StreamManager.mirror = mirror
                    StreamManager.stopAll()
                    mirrorChanged = true
                }
                if (!enabled) {
                    // 彻底卸载视频源（停流 + 释放 retriever/pfd / 断开远程）
                    StreamManager.detachVideo()
                    lastVideoUri = null
                    lastRemoteDesc = null
                    if (mirrorChanged || wasActive) XLog.i("虚拟摄像头已关闭")
                    return@bg
                }
                // 2026-12-01：`remote`（另一台手机推流）与 `network`（网络直播流）两种源
                // 随远控拆分一并删除——它们的实现类 RemoteCamSource 已移到独立远控 APK 且不再使用。
                // 现在只支持两种源：本地照片（image）与本地视频（video/mp4）。
                if (source == "remote" || source == "network") {
                    XLog.w("远程/网络摄像头源已下线（2026-12-01 拆分），请改用本地照片或视频源")
                    StreamManager.detachVideo()
                    lastRemoteDesc = null
                    return@bg
                }
                run {
                    // 本地视频/照片源：经 provider PFD 中转
                    val mediaUri = queryString(ctx, "cam_video") ?: "fallback_source"
                    val isImage = source == "image"
                    val lastUri = if (isImage) lastImageUri else lastVideoUri
                    val otherUri = if (isImage) lastVideoUri else lastImageUri
                    // URI 变了、源类型变了（otherUri 非空说明之前是另一种本地源）、或未激活 → 重新 attach
                    if (mediaUri != lastUri || otherUri != null || !StreamManager.cameraActive) {
                        val pfd = ctx.contentResolver.openFileDescriptor(
                            Uri.parse("content://$SELF_PKG.config/video"), "r"
                        )
                        if (pfd != null) {
                            val ok = if (isImage) StreamManager.attachImage(pfd)
                                     else StreamManager.attachVideo(pfd)
                            if (ok) {
                                if (isImage) { lastImageUri = mediaUri; lastVideoUri = null }
                                else { lastVideoUri = mediaUri; lastImageUri = null }
                                XLog.i("虚拟摄像头就绪${if (isImage) "（照片源）" else ""} ${StreamManager.videoWidth}x${StreamManager.videoHeight} mirror=$mirror")
                            } else {
                                XLog.e("${if (isImage) "照片源" else "视频源"} attach 失败")
                            }
                        } else {
                            XLog.e("获取虚拟摄像头 PFD 失败 (openFileDescriptor 返回 null)")
                        }
                    }
                }
            } catch (t: Throwable) {
                XposedBridge.log("awei: camera video load failed: $t")
            }
        }
    }

    /** 目标 App 展示名（远程授权弹窗显示用） */
    private fun appLabel(ctx: Context): String = try {
        val pm = ctx.packageManager
        pm.getApplicationLabel(pm.getApplicationInfo(ctx.packageName, 0)).toString()
    } catch (t: Throwable) {
        ctx.packageName
    }

    /**
     * 注入心跳上报：经 provider /status 告知主 App"本进程仍被 hook 着"。
     * 主 App 未装/provider 不可达时静默失败（此时主 App 自己也看不到体检页）
     */
    private fun reportStatus(ctx: Context) {
        bg {
            try {
                val ver = try {
                    ctx.packageManager.getPackageInfo(ctx.packageName, 0)?.versionName ?: ""
                } catch (t: Throwable) {
                    ""
                }
                val cv = android.content.ContentValues().apply {
                    put("pkg", ctx.packageName)
                    put("ver", ver)
                }
                ctx.contentResolver.insert(Uri.parse("content://$SELF_PKG.config/status"), cv)
            } catch (t: Throwable) {
                XLog.w("心跳上报失败: ${t.message}")
            }
        }
    }

    private fun queryString(ctx: Context, key: String): String? = try {
        ctx.contentResolver.query(
            Uri.parse("content://$SELF_PKG.config/current?k=$key"), null, null, null, null
        )?.use { c ->
            if (c.moveToFirst()) c.getString(0) else null
        }
    } catch (t: Throwable) {
        null
    }

    private fun queryBoolean(ctx: Context, key: String): Boolean? = queryString(ctx, key)?.toBooleanStrictOrNull()

    private fun queryInt(ctx: Context, key: String): Int? = queryString(ctx, key)?.trim()?.toIntOrNull()

    @Volatile
    private var lastCfgJson: String? = null

    private fun loadConfig(ctx: Context) {
        bg {
            try {
                // 1.1.5：SpooferProvider.query 不带 ?k= 已返 null（防探测），改用 ?k=__config__
                // 特权键取全量 JSON。XposedInit 之外无人用此键——第三方探测只能凭 ?k=cam_*
                // 等单项键或猜中 __config__（dex 反编译可见，已记入 SpooferProvider 待办根治）
                val uri = Uri.parse("content://$SELF_PKG.config/current?k=__config__")
                val cur = ctx.contentResolver.query(uri, null, null, null, null)
                if (cur == null) {
                    // 1.1.88 修复 fail-open：查询返回 null 只代表"这次没读到"（主 App 正在
                    // 重启/被冻结/被用户强行停止），**不等于伪装配置被关掉**。旧实现直接
                    // HookState.apply(null) 会把 cfg 清空 → deliverable() 立刻 false →
                    // 所有 Hook 放行真实定位/真实相机。目标 App 只要等到这个窗口就能拿到
                    // 真值，甚至专门制造它（强杀主 App 再立即打开目标 App）。
                    // 现改为保留上次有效配置（lastCfgJson 不动），仅记日志。
                    XLog.w("配置查询返回 null（主 App 可能重启中），保留上次有效配置")
                    return@bg
                }
                cur.use { c ->
                    if (c.moveToFirst()) {
                        val json = c.getString(0)
                        // 15s 周期刷新：配置未变时跳过 apply 与日志（apply 内部有同配置
                        // 幂等保护，这里跳过避免重复走 JSON 解析与日志刷屏）
                        if (json != lastCfgJson) {
                            lastCfgJson = json
                            HookState.apply(json)
                            val h = HookConfigStore.parse(json)
                            if (h?.enabled == true) {
                                val modeLabel = when (h.mode) {
                                    1 -> "轨迹(${h.route.size}点)"
                                    2 -> "回放"
                                    else -> "固定点"
                                }
                                XLog.i(
                                    "伪装配置生效 mode=$modeLabel " +
                                        "lat=%.5f lng=%.5f speed=${h.speedKmh}".format(h.lat, h.lng)
                                )
                            } else {
                                XLog.i("伪装配置读取成功（当前未启用伪装）")
                            }
                        }
                    } else {
                        // 游标为空：主 App 提供了 provider 但当前无配置行。这是**明确的**
                        // "没有配置"语义（与查询失败不同），可以安全地清空。
                        if (lastCfgJson != null) {
                            lastCfgJson = null
                            HookState.apply(null)
                            XLog.i("配置行已消失（伪装已关闭）")
                        }
                    }
                }
            } catch (t: Throwable) {
                // 1.1.88 修复 fail-open：同上——IPC 异常（主 App 被冻结/进程死亡/
                // binder 超时）是**瞬时不可达**，不是"用户关了伪装"。保留上次有效配置，
                // 避免目标 App 靠制造这个异常窗口拿到真实定位。
                XposedBridge.log("awei: config load failed (kept last): $t")
                XLog.w("配置读取失败（保留上次有效配置）: ${t.javaClass.simpleName}")
            }
        }
    }

    companion object {
        const val SELF_PKG = "com.awei.spoofer"

        // 进程级一次性副作用护栏：LSPosed 因宿主热修复（Tinker）会在同一进程多次
        // 分发 handleLoadPackage（实测某些宿主主进程 2~3 次）。崩溃捕获/attach 配置
        // 钩子只装一次；模块级 hook 保留按 classLoader 重装（新类加载器里的宿主类要重新挂）
        private val crashCaptureInstalled = java.util.concurrent.atomic.AtomicBoolean(false)
        private val attachHookInstalled = java.util.concurrent.atomic.AtomicBoolean(false)
    }
}
