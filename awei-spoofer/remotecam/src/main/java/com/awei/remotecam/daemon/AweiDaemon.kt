package com.awei.remotecam.daemon

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Point
import android.graphics.Rect
import android.hardware.input.InputManager
import android.os.Build
import android.os.Looper
import android.os.SystemClock
import android.view.InputDevice
import android.view.InputEvent
import android.view.KeyEvent
import android.view.MotionEvent
import com.awei.common.Proto
import org.json.JSONObject
import java.io.BufferedReader
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.FileOutputStream
import java.io.InputStreamReader
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import java.util.Locale

/**
 * 独立 Root 守护进程（app_process / uid=0）—— **远控 APK 版**。
 *
 * 2026-12-01 从主 App（com.awei.spoofer.daemon.AweiDaemon）拆分到远控 APK，
 * 目的：远控通道与「模拟位置 + Hook 摄像头」彻底解耦，任一侧崩溃不影响另一侧。
 *
 * 关键设计（拆分时**不能改**的两点）：
 *  1. `devid` 仍为 `awei-daemon-<机型>` —— relay 按 devid 保持远程 ID 稳定，
 *     拆分后设备 rid 由中转服务器映射分配，服务端 API 无需改动。
 *  2. `appPkg` 仍是主 App 包名 `com.awei.spoofer` —— 本进程是「操作手」，
 *     被操作对象是主 App（拉起 Autopilot、读它的日志、装它的新版）。
 *
 * 原始注释保留如下：
 *
 * 彻底解决旧版 RemoteAgentService 寄宿在 App 进程内的 5 大痛点：
 *  1. 独立进程生命周期：pm install -r 覆盖更新时绝不断线失联
 *  2. v2 持久多路复用：控制端断开/重连绝不踢掉守护端长连接，毫秒级接管
 *  3. 零 su fork：自身 uid=0 + 常驻交互式 sh 管道，命令延迟 <15ms
 *  4. 内存高速采图：优先走反射 SurfaceControl.screenshot 直取缩放 Bitmap 压 JPEG（~30ms/帧，不落盘），
 *     不可用时回退 stdout screencap 管道
 *  5. 真实触控注入：优先反射 InputManager.injectInputEvent 实现 <5ms 跟手滑动，失败回落 input tap/swipe
 */
object AweiDaemon {

    private const val LOCAL_IPC_PORT = 17529
    private const val FRAME_BIN = 0x10
    private const val PID_FILE = "/data/local/tmp/awei_daemon.pid"
    /** 与 remotecam 模块 versionCode 同步递增，供 RemoteAgentService 识别旧版残留 daemon 并自动替换 */
    private const val DAEMON_BUILD = 27

    private var relayAddr = Proto.RELAY_DEFAULT
    private var authToken = ""
    private var appPkg = "com.awei.spoofer"
    private var selfPkg = "com.awei.remotecam"

    @Volatile
    private var currentId = ""

    /**
     * 1.1.116（P0）：**最近一次成功向 relay 写出字节的时间**（elapsedRealtime 毫秒）。
     *
     * 供进程级看门狗 [watchdogLoop] 判定「本进程是否还在正常工作」。
     * 心跳线程每 20s 写一次 hb，所以正常运行时这个值最多 20s 更新一次；
     * 看门狗阈值取 75s（约 3.75 个心跳周期），避免误杀。
     */
    @Volatile
    private var lastTxOkAt = 0L

    /**
     * 2.0.5（P0）：**最近一次从 relay 读到完整帧的时间**（elapsedRealtime 毫秒）。
     *
     * relay 每 30s 必发一次 ping，因此只要主读循环存活，最多 35s 必然刷新。
     * 仅靠 [lastTxOkAt] 会被独立心跳线程欺骗（主读循环卡死时心跳线程仍在写 hb）。
     */
    @Volatile
    private var lastRxAt = 0L

    /** 看门狗连续判定「写出冻结」的次数，用于日志与防抖 */
    @Volatile
    private var watchdogStallCount = 0

    /** 看门狗连续判定「主读循环无收包」的次数 */
    @Volatile
    private var rxStallCount = 0

    /** 看门狗：串行队列 cmdExecutor 当前命令开始执行时间戳（0 表示空闲）与命令名 */
    @Volatile
    private var cmdRunningSince = 0L
    @Volatile
    private var cmdRunningName = ""
    @Volatile
    private var cmdStallCount = 0

    /** 当前连接句柄（主读循环假死时供看门狗强制 close 以尝试唤醒） */
    @Volatile
    private var activeSock: Socket? = null

    /**
     * 主 App 版本号缓存（如 `1.1.116(161)`）。
     *
     * 只在后台线程刷新，**主循环只读这个 volatile**，绝不在这里触发 shell。
     * 原因见 `auth` 分支的注释：`PersistentShell.exec` 是 @Synchronized，
     * 主循环一旦等锁，`auth` 就永远不回（表现为「ping 能回、auth 不回」的假在线）。
     * 为空串时 `auth_ok.ver` 就是空串，调用方自己容错，不影响鉴权本身。
     */
    @Volatile
    private var cachedAppVer = ""

    @Volatile
    private var sessionAuthed = false

    @Volatile
    private var streamOn = false

    @Volatile
    private var streamScale = 2

    @Volatile
    private var streamQuality = 55

    @Volatile
    private var streamFps = 12

    @Volatile
    private var screenW = 1080

    @Volatile
    private var screenH = 1920

    private val writeLock = Any()

    /**
     * 1.1.115（P0 修复）：**业务命令串行执行器**。
     *
     * 【为什么必须改】
     * 旧代码在主读循环里**同步**执行 `touch/tap/swipe/key`（L365-367）。
     * 而 `execute()` 内部走 `PersistentShell.exec`，`input tap` 最长 10s、
     * `input text` 15s、`sh` 命令 120s。执行期间主循环完全停止读帧：
     *   · relay 每 10s 发一次 `ping`，主循环读不到 → relay 端无响应累积；
     *   · 控制端此时发 `auth` → 排在慢命令后面 → 10~12 秒鉴权超时；
     *   · 表现为「拨号 dial_ok 但 auth 永远不返回」，即**假在线**。
     * 2026-12-01 实测复现：10 秒一次的状态轮询 + 一次 input tap 就能触发，
     * 之后整个 v2 通道哑掉，服务端全部 `relay closed` / `timed out`。
     *
     * 【为什么用单线程而不是每命令起线程】
     * 触控必须**严格保序**（先点 A 再点 B，颠倒就点错页面）。
     * 单线程 FIFO 既保证顺序，又不会因为高频点击创建大量线程。
     * 队列满时返回明确错误，让调用方能感知背压，而不是静默丢弃。
     */
    private val cmdExecutor: java.util.concurrent.ExecutorService =
        java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "daemon-cmd").apply { isDaemon = true }
        }

    /** 2.0.7：快通道线程池（shot / status / logs / pull_file），与耗时 exec/install 彻底解耦 */
    private val fastExecutor: java.util.concurrent.ExecutorService =
        java.util.concurrent.Executors.newFixedThreadPool(3) { r ->
            Thread(r, "daemon-fast").apply { isDaemon = true }
        }

    private fun isFastCmd(cmd: String): Boolean =
        cmd == "shot" || cmd == "status" || cmd == "logs" || cmd == "pull_file"

    /** 1.1.97：当前连接的心跳线程（重连时需先停旧的） */
    @Volatile
    private var hbThreadRef: Thread? = null

    @JvmStatic
    fun main(args: Array<String>) {
        try {
            if (Looper.getMainLooper() == null) {
                @Suppress("DEPRECATION")
                Looper.prepareMainLooper()
            }
        } catch (_: Throwable) {}

        var forceReplace = false
        var i = 0
        while (i < args.size) {
            when (args[i]) {
                "--relay" -> if (i + 1 < args.size) relayAddr = args[++i]
                "--token" -> if (i + 1 < args.size) authToken = args[++i]
                "--pkg" -> if (i + 1 < args.size) appPkg = args[++i]
                "--self-pkg" -> if (i + 1 < args.size) selfPkg = args[++i]
                "--force" -> forceReplace = true
            }
            i++
        }

        if (authToken.isBlank()) {
            System.err.println("[AweiDaemon] 缺少 --token 参数，退出")
            return
        }

        if (forceReplace) {
            killExistingInstance()
        }

        val ipcSocket = bindLocalIpc()
        if (ipcSocket == null) {
            System.err.println("[AweiDaemon] 本地 IPC 端口 $LOCAL_IPC_PORT 已被占用，守护进程已在运行，退出重复实例")
            return
        }

        writePidFile()
        hardenProcess()
        detectScreenSize()
        InputInjector.init()
        ScreenCapturer.init()

        // 本地状态探针线程：供主 App 查询守护进程是否存活以及 6 位远程 ID
        Thread({ serveLocalIpc(ipcSocket) }, "daemon-ipc").apply {
            isDaemon = true
            start()
        }

        // 1.1.116（P0）：进程级看门狗 —— 见 [lastTxOkAt] 与 [lastRxAt] 注释。
        // 不在冷启动时预置时间戳：只在 reg_ok 建连成功后才开始计时，防止断网期误杀。
        Thread({ watchdogLoop() }, "daemon-watchdog").apply {
            isDaemon = true
            start()
        }

        // 1.1.116：主 App 版本号缓存的后台刷新线程。
        // 主循环的 auth 分支只读 cachedAppVer，绝不在这里同步跑 dumpsys（那会堵住 auth）。
        Thread({
            while (true) {
                try {
                    val v = readInstalledAppVer()
                    if (v.isNotBlank()) cachedAppVer = v
                } catch (_: Throwable) {
                }
                try { Thread.sleep(60_000) } catch (_: InterruptedException) { break }
            }
        }, "daemon-ver-refresh").apply {
            isDaemon = true
            start()
        }

        println("[AweiDaemon] 启动成功 uid=${android.os.Process.myUid()} screen=${screenW}x${screenH} relay=$relayAddr")
        connectLoop()
    }

    /**
     * 1.1.116（P0）：看门狗 —— 「冻结即自杀，由 App 拉起」。
     *
     * 判定「冻结」的依据是 **本进程是否还能向 relay 写出字节**（[lastTxOkAt]），
     * 而不是「是否收到数据」：收到数据依赖对端，写出成功才证明本进程的线程还在跑、
     * socket 还没被谁堵死。正常运行时心跳线程每 20s 写一次 hb，阈值 75s 足够宽松。
     *
     * 为什么用 exit 而不是 reset socket / 重建线程：冻结时连线程自己为什么不跑都无从得知
     * （2026-12-01 那次所有线程同时停摆，无法从进程内诊断），最可靠的自愈就是让进程重来。
     * 退出后本地 IPC 端口（17529）随之关闭，App 的 RemoteAgentService.ensureDaemonRunning()
     * 在下一次查询时发现端口不通，800ms 内重新拉起本守护进程。
     *
     * 只在「已连上过 relay」后才开始计时（lastTxOkAt == 0 表示还没连过），避免冷启动误杀。
     */
    private fun watchdogLoop() {
        val txStallMs = 75_000L
        val rxStallMs = 110_000L
        while (true) {
            try {
                Thread.sleep(15_000)
            } catch (_: InterruptedException) {
                break
            }
            val now = SystemClock.elapsedRealtime()
            val lastTx = lastTxOkAt
            if (lastTx > 0L) {
                val txSince = now - lastTx
                if (txSince < txStallMs) {
                    watchdogStallCount = 0
                } else {
                    watchdogStallCount++
                    System.err.println(
                        "[AweiDaemon] 看门狗：已 ${txSince / 1000}s 未能向 relay 写出任何字节" +
                            "（连续第 $watchdogStallCount 次判定），疑似进程冻结"
                    )
                    if (watchdogStallCount >= 2) {
                        System.err.println("[AweiDaemon] 看门狗触发自愈：halt(3)，等待 App 重新拉起")
                        System.err.flush()
                        Runtime.getRuntime().halt(3)
                    }
                }
            } else {
                watchdogStallCount = 0
            }

            // 主读循环存活检查：relay 每 30s 发一次 ping，若 110s 无任何收包且连接未断开，
            // 说明主读循环卡死或对端半死，先关闭 socket 唤醒；若再过 15s 仍卡死则直接 halt(3)。
            val lastRx = lastRxAt
            if (lastRx > 0L) {
                val rxSince = now - lastRx
                if (rxSince < rxStallMs) {
                    rxStallCount = 0
                } else {
                    rxStallCount++
                    System.err.println(
                        "[AweiDaemon] 看门狗：主循环已 ${rxSince / 1000}s 未收到任何帧（第 $rxStallCount 次）"
                    )
                    if (rxStallCount == 1) {
                        try { activeSock?.close() } catch (_: Throwable) {}
                    } else if (rxStallCount >= 2) {
                        System.err.println("[AweiDaemon] 看门狗：主循环持续无响应，halt(3) 自愈")
                        System.err.flush()
                        Runtime.getRuntime().halt(3)
                    }
                }
            } else {
                rxStallCount = 0
            }

            // 2.0.7：业务执行器阻塞自检（防单条 shell/exec 异常卡死 cmdExecutor 时心跳仍假活）
            val cmdSince = cmdRunningSince
            if (cmdSince > 0L) {
                val cmdAge = now - cmdSince
                if (cmdAge >= 140_000L) {
                    cmdStallCount++
                    System.err.println(
                        "[AweiDaemon] 看门狗：命令 '${cmdRunningName}' 已持续阻塞 ${cmdAge / 1000}s（第 $cmdStallCount 次）"
                    )
                    if (cmdStallCount == 1) {
                        PersistentShell.forceResetForWatchdog()
                    } else if (cmdStallCount >= 2) {
                        System.err.println("[AweiDaemon] 看门狗：命令执行器仍未解锁，halt(3) 强制重建守护进程")
                        System.err.flush()
                        Runtime.getRuntime().halt(3)
                    }
                } else {
                    cmdStallCount = 0
                }
            } else {
                cmdStallCount = 0
            }
        }
    }

    private fun killExistingInstance() {
        try {
            val f = File(PID_FILE)
            if (f.isFile) {
                val oldPid = f.readText().trim().toIntOrNull()
                if (oldPid != null && oldPid != android.os.Process.myPid()) {
                    PersistentShell.exec("kill -9 $oldPid 2>/dev/null || true", 5)
                    Thread.sleep(400)
                }
            }
        } catch (_: Throwable) {}
    }

    private fun writePidFile() {
        try {
            File(PID_FILE).writeText(android.os.Process.myPid().toString())
        } catch (_: Throwable) {}
    }

    /**
     * 1.1.99：进程自保护。
     *
     * 实测掉线主因是 lowmemorykiller 连环杀进程（dmesg 铁证）：
     *   lowmemorykiller: Killing com.awei.spoofer (7445), adj 0, to free 530132kB
     * 本 daemon 以 app_process 启动、uid=0，默认 oom_score_adj 可能不够低，
     * 内存紧张时会被优先干掉，随后 relay 侧收到 RST → 掉线。
     *
     * 这里主动把 oom_score_adj 压到 -1000（等同系统关键进程，永不被 LMK 选中），
     * 并固化 TCP keepalive 参数——MIUI 默认 keepalive_time=7200s，
     * NAT 表项早过期而内核毫不知情，是「假在线」的另一半原因。
     */
    private fun hardenProcess() {
        val pid = android.os.Process.myPid()
        try {
            File("/proc/$pid/oom_score_adj").writeText("-1000")
        } catch (_: Throwable) {}
        // keepalive 提速：60s 空闲后开始探测，每 10s 一次，6 次无应答判定死链 → 约 120s 自愈
        for ((path, value) in listOf(
            "/proc/sys/net/ipv4/tcp_keepalive_time" to "60",
            "/proc/sys/net/ipv4/tcp_keepalive_intvl" to "10",
            "/proc/sys/net/ipv4/tcp_keepalive_probes" to "6"
        )) {
            try {
                File(path).writeText(value)
            } catch (_: Throwable) {}
        }
    }

    private fun bindLocalIpc(): ServerSocket? {
        return try {
            ServerSocket(LOCAL_IPC_PORT, 4, InetAddress.getByName("127.0.0.1"))
        } catch (_: Throwable) {
            null
        }
    }

    private fun serveLocalIpc(ss: ServerSocket) {
        while (true) {
            try {
                val s = ss.accept()
                s.soTimeout = 3000
                val line = BufferedReader(InputStreamReader(s.getInputStream())).readLine()?.trim()
                val out = s.getOutputStream()
                val resp = when (line) {
                    "STATUS" -> {
                        val rxAge = if (lastRxAt > 0L) (SystemClock.elapsedRealtime() - lastRxAt) / 1000 else -1L
                        JSONObject()
                            .put("alive", true)
                            .put("pid", android.os.Process.myPid())
                            .put("id", currentId)
                            .put("authed", sessionAuthed)
                            .put("stream", streamOn)
                            .put("selfPkg", selfPkg)
                            .put("appPkg", appPkg)
                            .put("daemonVer", DAEMON_BUILD)
                            .put("tokenSig", sha256Prefix(authToken))
                            .put("lastRxAgeSec", rxAge)
                            .toString()
                    }
                    "STOP" -> {
                        out.write("{\"ok\":true}\n".toByteArray())
                        out.flush()
                        s.close()
                        System.exit(0)
                        ""
                    }
                    else -> "{\"alive\":true}"
                }
                out.write((resp + "\n").toByteArray(Charsets.UTF_8))
                out.flush()
                s.close()
            } catch (_: Throwable) {}
        }
    }

    private fun connectLoop() {
        val addr = Proto.parseAddr(relayAddr) ?: return
        val devid = "awei-daemon-" + Build.MODEL.lowercase(Locale.US).filter { it.isLetterOrDigit() }
        var backoffMs = 1500L

        while (true) {
            var sock: Socket? = null
            var streamThread: Thread? = null
            try {
                sock = Socket()
                sock.tcpNoDelay = true
                sock.keepAlive = true
                // 1.1.99：显式开启内核层 TCP keepalive 探测，配合 hardenProcess() 里的
                // 60s/10s/6 参数，链路真死时约 2 分钟由内核判定并抛异常，触发重连。
                try {
                    sock.setKeepAlive(true)
                } catch (_: Throwable) {}
                // 1.1.99：1.1.97 曾把这里设为 0（永不超时）以避免长命令期间自断，
                // 但副作用是致命的：链路半死时（NAT 表项过期 / 对端 RST 丢失 / relay 已判死
                // 但 FIN 没送达），Proto.read 会永久阻塞，daemon 既不报错也不重连，
                // 表现为「假在线」——用户看到掉线，daemon 日志里却一条「链路断开」都没有。
                // 现改为 210s（> relay 的 CTRL_READ_TIMEOUT=150s），保证最迟 3.5 分钟必定自愈。
                // 长命令（exec / pm install）走独立线程，不阻塞主循环读帧，210s 足够宽裕。
                sock.soTimeout = 210_000
                sock.connect(InetSocketAddress(addr.first, addr.second), 15_000)
                activeSock = sock

                val dis = DataInputStream(sock.getInputStream().buffered())
                val dout = DataOutputStream(sock.getOutputStream().buffered())

                val reg = JSONObject()
                    .put("t", "reg_v2")
                    .put("devid", devid.take(64))
                    .put("ver", "daemon/2.0")
                synchronized(writeLock) { Proto.writeJson(dout, reg) }

                sessionAuthed = false
                streamOn = false

                // 1.1.97：独立心跳线程。执行 pm install / 长 shell 期间主线程阻塞在 read()，
                // 无法回应 relay 的 ping；此线程主动每 20s 发一次应用层心跳，
                // 让 relay 的 CTRL_READ_TIMEOUT(150s) 不会误判死链。
                val hbSock = sock
                val hbOut = dout
                val hbThread = Thread({
                    while (true) {
                        try {
                            Thread.sleep(20_000)
                        } catch (_: InterruptedException) {
                            break
                        }
                        try {
                            if (hbSock.isClosed) break
                            synchronized(writeLock) {
                                Proto.writeJson(hbOut, JSONObject().put("t", "hb"))
                            }
                            // 写成功 = 本进程线程还在跑、socket 没被堵死，喂狗
                            lastTxOkAt = SystemClock.elapsedRealtime()
                        } catch (_: Throwable) {
                            break
                        }
                    }
                }, "daemon-heartbeat").apply {
                    isDaemon = true
                    start()
                }
                hbThreadRef = hbThread

                while (true) {
                    val f = Proto.read(dis) ?: throw java.io.IOException("relay closed")
                    lastRxAt = SystemClock.elapsedRealtime()
                    rxStallCount = 0
                    if (f.first != Proto.TYPE_JSON) continue
                    val j = Proto.parseJson(f.second) ?: continue

                    val t = j.optString("t")
                    if (t.isNotEmpty()) {
                        when (t) {
                            "reg_ok" -> {
                                currentId = j.optString("id")
                                backoffMs = 1500L
                                // 连接已建立：从现在开始看门狗计时（断线重试期间不计时，见 watchdogLoop）
                                val nowReg = SystemClock.elapsedRealtime()
                                lastTxOkAt = nowReg
                                lastRxAt = nowReg
                                println("[AweiDaemon] v2 注册成功 ID=$currentId")
                            }
                            "ping" -> synchronized(writeLock) { Proto.writeJson(dout, Proto.pong()) }
                            "v2_incoming" -> {
                                // 新控制端接入：重置鉴权等待 auth 帧，关掉上一轮遗留推流
                                sessionAuthed = false
                                streamOn = false
                                println("[AweiDaemon] 新控制端拨入: ${j.optString("app")}")
                            }
                            "v2_ctrl_closed" -> {
                                // 控制端断开：停止推流省资源，长连接继续在线待命
                                sessionAuthed = false
                                streamOn = false
                                println("[AweiDaemon] 控制端已断开，保持长连接待命")
                            }
                            "auth" -> {
                                val tok = j.optString("token")
                                if (tok == authToken) {
                                    sessionAuthed = true
                                    val ok = JSONObject()
                                        .put("t", "auth_ok")
                                        .put("id", currentId)
                                        .put("device", "${Build.MANUFACTURER} ${Build.MODEL}")
                                        .put("sdk", Build.VERSION.SDK_INT)
                                        .put("w", screenW)
                                        .put("h", screenH)
                                        // P0（2026-12-01 拆分时修）：**主循环绝不碰 shell**。
                                        //
                                        // 旧代码这里是 `readInstalledAppVer()`，内部走
                                        // `PersistentShell.exec("dumpsys package …", 10)`。
                                        // `exec()` 是 @Synchronized，一旦 `daemon-cmd` 线程正持有
                                        // shell 锁（任何一条慢命令），主循环就会**阻塞在等锁上**，
                                        // 于是 `ping`（不碰 shell）照常回、`auth` 永远不回 ——
                                        // 这正是 2026-12-01 14:58 那次「装完 1.1.116 后 auth 不回」的成因。
                                        // 现在改用缓存值（启动后由后台线程异步刷新），主循环纯内存操作。
                                        .put("ver", cachedAppVer)
                                        .put("daemon", "2.0")
                                    synchronized(writeLock) { Proto.writeJson(dout, ok) }
                                    println("[AweiDaemon] 控制端鉴权通过")
                                } else {
                                    sessionAuthed = false
                                    System.err.println(
                                        "[AweiDaemon] 控制端鉴权失败: token 不匹配 (gotLen=${tok.length}, expectLen=${authToken.length})"
                                    )
                                    val fail = JSONObject().put("t", "auth_fail")
                                    synchronized(writeLock) { Proto.writeJson(dout, fail) }
                                }
                            }
                        }
                        continue
                    }

                    // 业务指令必须已鉴权
                    if (!sessionAuthed) continue
                    val id = j.optInt("id", 0)
                    val cmd = j.optString("cmd")
                    if (cmd.isEmpty()) continue

                    if (cmd == "stream") {
                        streamOn = j.optBoolean("on", false)
                        streamScale = j.optInt("scale", 2).coerceIn(1, 4)
                        streamQuality = j.optInt("q", 55).coerceIn(20, 90)
                        streamFps = j.optInt("fps", 12).coerceIn(1, 30)
                        if (streamOn && (streamThread == null || !streamThread!!.isAlive)) {
                            streamThread = Thread({ streamLoop(dout) }, "daemon-stream").apply {
                                isDaemon = true
                                start()
                            }
                        }
                        val ack = base(id, "stream", true)
                            .put("on", streamOn)
                            .put("scale", streamScale)
                            .put("fps", streamFps)
                        synchronized(writeLock) { Proto.writeJson(dout, ack) }
                        continue
                    }

                    // 2.0.7：快慢通道分离——只读轻量命令（shot / status / logs / pull_file）走 fastExecutor，
                    // 触控与 shell 命令（tap / swipe / exec / install 等）走单线程 cmdExecutor 严格保序。
                    val capturedId = id
                    val capturedCmd = cmd
                    val capturedJson = j
                    try {
                        if (isFastCmd(capturedCmd)) {
                            fastExecutor.execute {
                                try {
                                    val (resp, bin) = execute(capturedId, capturedCmd, capturedJson)
                                    sendReply(dout, resp, bin)
                                } catch (e: Throwable) {
                                    System.err.println(
                                        "[AweiDaemon] 快命令异常 cmd=$capturedCmd: " +
                                            "${e.javaClass.simpleName}: ${e.message}"
                                    )
                                }
                            }
                        } else {
                            cmdExecutor.execute {
                                cmdRunningName = capturedCmd
                                cmdRunningSince = SystemClock.elapsedRealtime()
                                try {
                                    val (resp, bin) = execute(capturedId, capturedCmd, capturedJson)
                                    sendReply(dout, resp, bin)
                                } catch (e: Throwable) {
                                    System.err.println(
                                        "[AweiDaemon] 命令执行异常 cmd=$capturedCmd: " +
                                            "${e.javaClass.simpleName}: ${e.message}"
                                    )
                                } finally {
                                    cmdRunningSince = 0L
                                    cmdRunningName = ""
                                }
                            }
                        }
                    } catch (e: java.util.concurrent.RejectedExecutionException) {
                        // 执行器已关闭（正常退出流程），不报错
                    }
                }
            } catch (_: SocketTimeoutException) {
                // 1.1.99：读超时即视为死链（对端无任何字节 >210s），主动重连自愈。
                // 必须打日志——否则「假在线」问题在 daemon 日志里完全不可见。
                System.err.println("[AweiDaemon] 读超时 ${210}s 无数据，判定死链，主动重连")
            } catch (t: Throwable) {
                System.err.println("[AweiDaemon] 链路断开: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                activeSock = null
                sessionAuthed = false
                streamOn = false
                // 连接已断：看门狗停止计时，直到下一次 reg_ok 重新开始。
                // 否则断网重试期间（没人写 socket）会被误判为「冻结」。
                lastTxOkAt = 0L
                lastRxAt = 0L
                watchdogStallCount = 0
                rxStallCount = 0
                try { hbThreadRef?.interrupt() } catch (_: Throwable) {}
                hbThreadRef = null
                try { streamThread?.interrupt() } catch (_: Throwable) {}
                try { sock?.close() } catch (_: Throwable) {}
            }
            currentId = ""
            try { Thread.sleep(backoffMs) } catch (_: InterruptedException) { break }
            backoffMs = (backoffMs * 2).coerceAtMost(20_000L)
        }
    }

    private fun sendReply(dout: DataOutputStream, resp: JSONObject, jpeg: ByteArray?) {
        try {
            synchronized(writeLock) {
                Proto.writeJson(dout, resp)
                if (jpeg != null) {
                    Proto.write(dout, FRAME_BIN, jpeg)
                }
            }
        } catch (_: Throwable) {}
    }

    private fun streamLoop(dout: DataOutputStream) {
        var seq = 0
        while (streamOn && sessionAuthed) {
            val t0 = SystemClock.elapsedRealtime()
            try {
                val shot = ScreenCapturer.capture(screenW, screenH, streamScale, streamQuality)
                if (shot != null && streamOn && sessionAuthed) {
                    val head = JSONObject()
                        .put("t", "stream")
                        .put("seq", seq++)
                        .put("w", shot.w).put("h", shot.h)
                        .put("vw", screenW).put("vh", screenH)
                    synchronized(writeLock) {
                        if (streamOn && sessionAuthed) {
                            Proto.writeJson(dout, head)
                            Proto.write(dout, FRAME_BIN, shot.jpeg)
                        }
                    }
                }
            } catch (_: Throwable) {
                break
            }
            val cost = SystemClock.elapsedRealtime() - t0
            val interval = (1000L / streamFps.coerceIn(1, 30))
            val wait = (interval - cost).coerceAtLeast(15L)
            try { Thread.sleep(wait) } catch (_: InterruptedException) { break }
        }
    }

    private fun execute(id: Int, cmd: String, j: JSONObject): Pair<JSONObject, ByteArray?> {
        return try {
            var resp: JSONObject
            var jpeg: ByteArray? = null
            when (cmd) {
                "shot" -> {
                    val scale = j.optInt("scale", 1).coerceIn(1, 4)
                    val q = j.optInt("q", 65).coerceIn(20, 95)
                    val shot = ScreenCapturer.capture(screenW, screenH, scale, q)
                        ?: throw java.io.IOException("capture returned null")
                    resp = base(id, "shot", true)
                        .put("w", shot.w).put("h", shot.h).put("vw", screenW).put("vh", screenH)
                    jpeg = shot.jpeg
                }
                "pull_file" -> {
                    val (r, bytes) = pullFileReply(id, j)
                    resp = r
                    jpeg = bytes
                }
                "touch" -> {
                    // 实时连续触控：action = down | move | up
                    val act = j.optString("action", "down")
                    val x = j.optDouble("x", 0.0).toFloat()
                    val y = j.optDouble("y", 0.0).toFloat()
                    val ok = InputInjector.injectTouch(act, x, y)
                    resp = base(id, cmd, ok, if (ok) null else "injectTouch failed")
                }
                "tap" -> {
                    val x = j.optDouble("x", 0.0).toFloat()
                    val y = j.optDouble("y", 0.0).toFloat()
                    val ok = InputInjector.tap(x, y)
                    resp = base(id, cmd, ok, if (ok) null else "tap failed")
                }
                "swipe" -> {
                    val x1 = j.optDouble("x1", 0.0).toFloat()
                    val y1 = j.optDouble("y1", 0.0).toFloat()
                    val x2 = j.optDouble("x2", 0.0).toFloat()
                    val y2 = j.optDouble("y2", 0.0).toFloat()
                    val dur = j.optInt("dur", 300).coerceIn(50, 5000)
                    val ok = InputInjector.swipe(x1, y1, x2, y2, dur)
                    resp = base(id, cmd, ok, if (ok) null else "swipe failed")
                }
                "key" -> {
                    val name = j.optString("name", "BACK")
                    val code = keyEventCode(name)
                    val ok = InputInjector.key(code)
                    resp = base(id, cmd, ok, if (ok) null else "key failed")
                }
                "text" -> {
                    val t = j.optString("t", "").replace("\\", "\\\\").replace(" ", "%s").replace("\"", "\\\"")
                    val (rc, out) = PersistentShell.exec("input text \"$t\"", 15)
                    resp = base(id, cmd, rc == 0, if (rc == 0) null else out)
                }
                "start" -> {
                    val pkg = j.optString("pkg", "")
                    val (rc, out) = PersistentShell.exec("monkey -p $pkg -c android.intent.category.LAUNCHER 1", 25)
                    resp = base(id, cmd, rc == 0, if (rc == 0) null else out.take(300))
                }
                "stop" -> {
                    val pkg = j.optString("pkg", "")
                    val (rc, out) = PersistentShell.exec("am force-stop $pkg", 15)
                    resp = base(id, cmd, rc == 0, if (rc == 0) null else out.take(200))
                }
                "install" -> {
                    // 守护进程独立于 App：pm install -r 期间不断线，安装完直接拉起新版 App！
                    resp = installReply(id, j.optString("name", ""), j.optString("pkg", ""))
                }
                "logs" -> resp = logsReply(id, j)
                "exec" -> {
                    val (code, out) = PersistentShell.exec(j.optString("sh", ""), 120)
                    resp = base(id, cmd, true).put("exit", code).put("out", out.take(48_000))
                }
                "status" -> resp = statusReply(id)
                "reboot" -> {
                    Thread { PersistentShell.exec("reboot", 20) }.start()
                    resp = base(id, cmd, true).put("note", "rebooting")
                }
                else -> resp = base(id, cmd, false, "unknown cmd")
            }
            if (cmd != "shot" && j.optBoolean("shot", false)) {
                ScreenCapturer.capture(screenW, screenH, j.optInt("scale", 2), 55)?.let { shot ->
                    resp.put("w", shot.w).put("h", shot.h).put("vw", screenW).put("vh", screenH)
                    jpeg = shot.jpeg
                }
            }
            Pair(resp, jpeg)
        } catch (t: Throwable) {
            Pair(base(id, cmd, false, "${t.javaClass.simpleName}: ${t.message}"), null)
        }
    }

    private fun installReply(id: Int, name: String, targetPkg: String = ""): JSONObject {
        if (!Regex("^[A-Za-z0-9._-]+\\.apk$").matches(name)) return base(id, "install", false, "bad name")
        val dst = File("/data/local/tmp/awei_dl.apk")
        // 开源版：文件上传地址不内置服务器。若需 pull_file 上传功能，
        // 请把下面置为你的自建中转服务器地址（见仓库 server/ 与 README 第五节）。
        val uploadBase = ""   // 例：http://your-host:36092/
        val url = uploadBase + URLEncoder.encode(name, "UTF-8")
        URL(url).openStream().use { ins -> FileOutputStream(dst).use { ins.copyTo(it) } }
        // 远控 APK 仅约 0.65MB，不能沿用 1MB 下限，否则装远控自身必报 download too small
        if (dst.length() < 200_000) {
            val sz = dst.length()
            dst.delete()
            return base(id, "install", false, "download too small: $sz")
        }
        val (code, out) = PersistentShell.exec("pm install -r ${dst.absolutePath}", 120)
        dst.delete()
        if (code == 0) {
            val isSelf = targetPkg == selfPkg || name.startsWith("AweiRemoteCam", ignoreCase = true)
            if (isSelf) {
                PersistentShell.exec(
                    "am start -n $selfPkg/.MainActivity >/dev/null 2>&1; " +
                        "am start-foreground-service -n $selfPkg/.agent.RemoteAgentService >/dev/null 2>&1",
                    15
                )
                return base(id, "install", true)
                    .put("ver", readPkgVer(selfPkg))
                    .put("note", "远控更新成功，新服务启动后将自动热替换守护进程")
            } else {
                PersistentShell.exec(
                    "am start -n $appPkg/com.awei.spoofer.ui.MainActivity >/dev/null 2>&1",
                    15
                )
                val v = readInstalledAppVer()
                if (v.isNotBlank()) cachedAppVer = v
                return base(id, "install", true)
                    .put("ver", v)
                    .put("note", "安装成功，守护连接保持在线")
            }
        }
        return base(id, "install", false, out.take(400))
    }

    private fun pullFileReply(id: Int, j: JSONObject): Pair<JSONObject, ByteArray?> {
        val path = j.optString("path", "").trim()
        if (path.isEmpty() || !path.startsWith("/")) {
            return Pair(base(id, "pull_file", false, "invalid path"), null)
        }
        val maxBytes = j.optInt("max_bytes", 8 * 1024 * 1024).coerceIn(1024, 16 * 1024 * 1024)
        val f = File(path)
        if (!f.isFile || !f.canRead()) {
            return Pair(base(id, "pull_file", false, "file not readable: $path"), null)
        }
        val len = f.length()
        if (len <= 0L || len > maxBytes) {
            return Pair(base(id, "pull_file", false, "file size invalid: $len (limit=$maxBytes)"), null)
        }
        val bytes = f.readBytes()
        val resp = base(id, "pull_file", true)
            .put("path", path)
            .put("size", bytes.size)
        return Pair(resp, bytes)
    }

    private fun logsReply(id: Int, j: JSONObject): JSONObject {
        val sb = StringBuilder()
        val appTail = j.optInt("app", 300).coerceIn(10, 3000)
        val logPathCandidates = listOf(
            "/sdcard/Android/data/$appPkg/files/logs/app.log",
            "/data/user/0/$appPkg/files/logs/app.log",
            "/data/data/$appPkg/files/logs/app.log"
        )
        var found = false
        for (p in logPathCandidates) {
            val f = File(p)
            if (f.isFile) {
                try {
                    val lines = f.readLines()
                    val slice = lines.takeLast(appTail)
                    sb.append("==== app.log (${slice.size}/${lines.size} 行) ====\n")
                        .append(slice.joinToString("\n").take(128_000))
                    found = true
                    break
                } catch (_: Throwable) {}
            }
        }
        if (!found) sb.append("==== app.log 未找到 ====")
        if (j.optBoolean("logcat", false)) {
            val (_, lc) = PersistentShell.execOneShot("logcat -d -t ${j.optInt("logcat_n", 200)}", 15)
            sb.append("\n\n==== logcat -d ====\n").append(lc.take(96_000))
        }
        return base(id, "logs", true).put("out", sb.toString())
    }

    private fun statusReply(id: Int): JSONObject {
        // 2.0.7：改走无锁 execOneShot 单次批量读取，彻底摆脱与慢 exec/install 的 PersistentShell 锁竞争
        val (_, combined) = PersistentShell.execOneShot(
            "echo '__BAT__'; dumpsys battery | grep -E 'level|AC powered|USB powered'; " +
                "echo '__FG__'; dumpsys activity activities | grep -E 'mResumedActivity|topResumedActivity' | head -n 2; " +
                "echo '__PWR__'; dumpsys power | grep -E 'Display Power: state=|mWakefulness=' | head -n 2",
            8
        )
        val batOut = combined.substringAfter("__BAT__", "").substringBefore("__FG__")
        val fgOut = combined.substringAfter("__FG__", "").substringBefore("__PWR__").trim()
        val pwrOut = combined.substringAfter("__PWR__", "").trim()
        val level = Regex("""level:\s*(\d+)""").find(batOut)?.groupValues?.get(1)?.toIntOrNull() ?: -1
        val plugged = batOut.contains("true")
        val screenOn = pwrOut.contains("ON", ignoreCase = true) || pwrOut.contains("Awake", ignoreCase = true)
        return base(id, "status", true)
            .put("battery", level)
            .put("plugged", plugged)
            .put("screen", screenOn)
            .put("foreground", fgOut.take(300))
            .put("ver", readInstalledAppVer())
            .put("w", screenW)
            .put("h", screenH)
            .put("daemon", "2.0")
    }

    private fun readInstalledAppVer(): String = readPkgVer(appPkg)

    private fun readPkgVer(pkg: String): String {
        val (_, out) = PersistentShell.execOneShot("dumpsys package $pkg | grep -E 'versionName|versionCode' | head -n 2", 8)
        val vn = Regex("""versionName=([^\s]+)""").find(out)?.groupValues?.get(1) ?: "?"
        val vc = Regex("""versionCode=(\d+)""").find(out)?.groupValues?.get(1) ?: "?"
        return "$vn($vc)"
    }

    private fun sha256Prefix(s: String): String = try {
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(s.toByteArray(Charsets.UTF_8))
            .take(6)
            .joinToString("") { "%02x".format(it) }
    } catch (_: Throwable) {
        ""
    }

    private fun detectScreenSize() {
        val (_, out) = PersistentShell.exec("wm size", 8)
        val lines = out.lines()
        val line = lines.firstOrNull { it.contains("Override size") }
            ?: lines.firstOrNull { it.contains("Physical size") }
            ?: out
        val m = Regex("""(\d+)\s*x\s*(\d+)""").find(line)
        if (m != null) {
            val w = m.groupValues[1].toIntOrNull() ?: 1080
            val h = m.groupValues[2].toIntOrNull() ?: 1920
            screenW = minOf(w, h)
            screenH = maxOf(w, h)
        }
    }

    private fun keyEventCode(name: String): Int = when (name.uppercase(Locale.US)) {
        "BACK" -> 4; "HOME" -> 3; "MENU" -> 82; "POWER" -> 26
        "VOLUP" -> 24; "VOLDOWN" -> 25; "ENTER" -> 66; "DEL" -> 67; "TAB" -> 61
        else -> name.toIntOrNull() ?: 4
    }

    private fun base(id: Int, cmd: String, ok: Boolean, err: String? = null): JSONObject {
        val o = JSONObject().put("id", id).put("ok", ok).put("cmd", cmd)
        if (!ok && err != null) o.put("err", err.take(600))
        return o
    }

    /** 常驻交互式 sh 管道（uid=0 进程内无 su 鉴权开销，2.0.7 加固防吞 marker + Future 硬超时 + 输出限流） */
    private object PersistentShell {
        private const val MAX_OUT_CHARS = 512_000
        @Volatile private var proc: Process? = null
        private var writer: java.io.Writer? = null
        private var reader: BufferedReader? = null
        private val readExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
            Thread(r, "daemon-shell-read").apply { isDaemon = true }
        }

        @Synchronized
        fun exec(cmd: String, timeoutSec: Int = 20): Pair<Int, String> {
            ensureAlive()
            val marker = "__AWEI_END_${System.nanoTime()}__"
            return try {
                val w = writer ?: return Pair(-1, "shell writer null")
                val r = reader ?: return Pair(-1, "shell reader null")
                // 2.0.7：强制在 marker 前补充空行，彻底杜绝无换行长输出（如 base64 -w 0）把 marker 粘在行尾导致 readLine 永久阻塞
                w.write("( $cmd )\necho \"\"\necho $marker\$?\n")
                w.flush()

                val future = readExecutor.submit(java.util.concurrent.Callable {
                    val sb = StringBuilder()
                    var truncated = false
                    while (true) {
                        val line = r.readLine() ?: throw java.io.IOException("shell EOF")
                        if (line.startsWith(marker)) {
                            val code = line.removePrefix(marker).trim().toIntOrNull() ?: 0
                            if (truncated) sb.append("\n...[输出已截断，超过 512KB 上限]")
                            return@Callable Pair(code, sb.toString().trim())
                        }
                        if (!truncated) {
                            if (sb.length + line.length + 1 <= MAX_OUT_CHARS) {
                                sb.append(line).append("\n")
                            } else {
                                val remain = (MAX_OUT_CHARS - sb.length).coerceAtLeast(0)
                                if (remain > 0) sb.append(line.take(remain))
                                truncated = true
                            }
                        }
                    }
                    @Suppress("UNREACHABLE_CODE")
                    Pair(-1, "")
                })

                try {
                    future.get(timeoutSec.toLong(), java.util.concurrent.TimeUnit.SECONDS)
                } catch (_: java.util.concurrent.TimeoutException) {
                    future.cancel(true)
                    reset()
                    Pair(-1, "timeout(${timeoutSec}s)")
                } catch (e: java.util.concurrent.ExecutionException) {
                    reset()
                    Pair(-1, e.cause?.message ?: e.message ?: "shell error")
                }
            } catch (t: Throwable) {
                reset()
                Pair(-1, t.message ?: "shell error")
            }
        }

        /** 无锁一次性独立子 shell（专供 status / logs / ver-refresh 快通道使用，不阻塞亦不被 exec 阻塞） */
        fun execOneShot(cmd: String, timeoutSec: Int = 10): Pair<Int, String> {
            var p: Process? = null
            return try {
                p = ProcessBuilder("/system/bin/sh", "-c", cmd).redirectErrorStream(true).start()
                val sb = StringBuilder()
                val readerThread = Thread({
                    try {
                        BufferedReader(InputStreamReader(p.inputStream, Charsets.UTF_8)).use { br ->
                            val buf = CharArray(4096)
                            while (true) {
                                val n = br.read(buf)
                                if (n < 0) break
                                if (sb.length < MAX_OUT_CHARS) {
                                    sb.append(buf, 0, minOf(n, MAX_OUT_CHARS - sb.length))
                                }
                            }
                        }
                    } catch (_: Throwable) {}
                }, "daemon-oneshot-read").apply { isDaemon = true; start() }

                val finished = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    p.waitFor(timeoutSec.toLong(), java.util.concurrent.TimeUnit.SECONDS)
                } else {
                    readerThread.join(timeoutSec * 1000L)
                    true
                }
                if (!finished) {
                    forceDestroy(p)
                    return Pair(-1, "timeout(${timeoutSec}s)")
                }
                readerThread.join(500)
                val exit = try { p.exitValue() } catch (_: Throwable) { -1 }
                Pair(exit, sb.toString().trim())
            } catch (t: Throwable) {
                Pair(-1, t.message ?: "oneshot error")
            } finally {
                forceDestroy(p)
            }
        }

        /** 供看门狗在单条命令长期阻塞时外部强杀底层 sh 进程，解除 readLine() 死锁 */
        fun forceResetForWatchdog() {
            forceDestroy(proc)
        }

        private fun ensureAlive() {
            val alive = try {
                proc?.let {
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) it.isAlive else {
                        it.exitValue(); false
                    }
                } ?: false
            } catch (_: IllegalThreadStateException) {
                true
            } catch (_: Throwable) {
                false
            }
            if (alive && writer != null && reader != null) return
            reset()
            val p = ProcessBuilder("/system/bin/sh").redirectErrorStream(true).start()
            proc = p
            // 读端同样显式 UTF-8，否则系统默认字符集会二次损坏中文输出
            writer = java.io.BufferedWriter(
                java.io.OutputStreamWriter(p.outputStream, Charsets.UTF_8)
            )
            reader = BufferedReader(InputStreamReader(p.inputStream, Charsets.UTF_8))
            writer?.write("export PATH=/sbin:/system/sbin:/system/bin:/system/xbin:/odm/bin:/vendor/bin:/vendor/xbin:\$PATH\n")
            writer?.flush()
        }

        private fun forceDestroy(p: Process?) {
            if (p == null) return
            try {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    p.destroyForcibly()
                } else {
                    p.destroy()
                }
            } catch (_: Throwable) {}
        }

        private fun reset() {
            try { writer?.close() } catch (_: Throwable) {}
            try { reader?.close() } catch (_: Throwable) {}
            forceDestroy(proc)
            proc = null; writer = null; reader = null
        }
    }

    /** 反射 InputManager.injectInputEvent 实现极低延迟真实触控与按键 */
    private object InputInjector {
        private var imInstance: Any? = null
        private var injectMethod: java.lang.reflect.Method? = null
        private var downTime = 0L

        fun init() {
            try {
                val cls = try {
                    Class.forName("android.hardware.input.InputManagerGlobal")
                } catch (_: Throwable) {
                    InputManager::class.java
                }
                imInstance = cls.getMethod("getInstance").invoke(null)
                injectMethod = cls.getMethod("injectInputEvent", InputEvent::class.java, Int::class.javaPrimitiveType)
                println("[AweiDaemon] InputInjector 初始化成功")
            } catch (t: Throwable) {
                System.err.println("[AweiDaemon] InputInjector 反射不可用，回落 shell input: ${t.message}")
            }
        }

        fun injectTouch(actionStr: String, x: Float, y: Float): Boolean {
            val act = when (actionStr) {
                "down" -> MotionEvent.ACTION_DOWN
                "move" -> MotionEvent.ACTION_MOVE
                "up" -> MotionEvent.ACTION_UP
                else -> return false
            }
            val now = SystemClock.uptimeMillis()
            if (act == MotionEvent.ACTION_DOWN) downTime = now
            val m = injectMethod
            val inst = imInstance
            if (m != null && inst != null) {
                return try {
                    val ev = MotionEvent.obtain(downTime, now, act, x, y, 0)
                    ev.source = InputDevice.SOURCE_TOUCHSCREEN
                    val ok = m.invoke(inst, ev, 0) as? Boolean ?: false
                    ev.recycle()
                    ok
                } catch (_: Throwable) {
                    false
                }
            }
            if (act == MotionEvent.ACTION_DOWN) {
                return PersistentShell.exec("input tap ${x.toInt()} ${y.toInt()}", 10).first == 0
            }
            return true
        }

        fun tap(x: Float, y: Float): Boolean {
            if (injectMethod != null && imInstance != null) {
                val ok1 = injectTouch("down", x, y)
                try { Thread.sleep(35) } catch (_: Throwable) {}
                val ok2 = injectTouch("up", x, y)
                if (ok1 && ok2) return true
            }
            return PersistentShell.exec("input tap ${x.toInt()} ${y.toInt()}", 10).first == 0
        }

        fun swipe(x1: Float, y1: Float, x2: Float, y2: Float, durMs: Int): Boolean {
            return PersistentShell.exec(
                "input swipe ${x1.toInt()} ${y1.toInt()} ${x2.toInt()} ${y2.toInt()} $durMs",
                15
            ).first == 0
        }

        fun key(keyCode: Int): Boolean {
            val m = injectMethod
            val inst = imInstance
            if (m != null && inst != null) {
                return try {
                    val now = SystemClock.uptimeMillis()
                    val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0)
                    down.source = InputDevice.SOURCE_KEYBOARD
                    val up = KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0)
                    up.source = InputDevice.SOURCE_KEYBOARD
                    val r1 = m.invoke(inst, down, 0) as? Boolean ?: false
                    val r2 = m.invoke(inst, up, 0) as? Boolean ?: false
                    r1 && r2
                } catch (_: Throwable) {
                    PersistentShell.exec("input keyevent $keyCode", 10).first == 0
                }
            }
            return PersistentShell.exec("input keyevent $keyCode", 10).first == 0
        }
    }

    /** 内存高速屏幕采集（反射 SurfaceControl.screenshot 直出 Bitmap → 失败回落 stdout screencap） */
    private object ScreenCapturer {
        class Frame(val jpeg: ByteArray, val w: Int, val h: Int)

        private var scClass: Class<*>? = null
        private var mShotRect: java.lang.reflect.Method? = null
        private var mShotWH: java.lang.reflect.Method? = null

        fun init() {
            try {
                val c = Class.forName("android.view.SurfaceControl")
                scClass = c
                // API 28 (Android 9): screenshot(Rect sourceCrop, int width, int height, int rotation)
                mShotRect = try {
                    c.getMethod(
                        "screenshot",
                        Rect::class.java,
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType,
                        Int::class.javaPrimitiveType
                    )
                } catch (_: Throwable) { null }
                // API 21-27: screenshot(int width, int height)
                mShotWH = try {
                    c.getMethod("screenshot", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
                } catch (_: Throwable) { null }
                println("[AweiDaemon] ScreenCapturer init: rect=${mShotRect != null}, wh=${mShotWH != null}")
            } catch (t: Throwable) {
                System.err.println("[AweiDaemon] SurfaceControl 不可用: ${t.message}")
            }
        }

        fun capture(fullW: Int, fullH: Int, scale: Int, quality: Int): Frame? {
            val s = scale.coerceIn(1, 4)
            val tw = (fullW / s).coerceAtLeast(180)
            val th = (fullH / s).coerceAtLeast(320)

            var bmp: Bitmap? = null
            try {
                val mR = mShotRect
                if (mR != null) {
                    bmp = mR.invoke(null, Rect(), tw, th, 0) as? Bitmap
                } else {
                    val mW = mShotWH
                    if (mW != null) {
                        bmp = mW.invoke(null, tw, th) as? Bitmap
                    }
                }
            } catch (_: Throwable) {
                bmp = null
            }

            if (bmp != null) {
                val baos = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.JPEG, quality, baos)
                val fw = bmp.width
                val fh = bmp.height
                bmp.recycle()
                return Frame(baos.toByteArray(), fw, fh)
            }

            // 回退方案：screencap -p 直接 stdout 管道读取（不写磁盘）
            return captureViaStdout(s, quality)
        }

        private fun captureViaStdout(scale: Int, quality: Int): Frame? {
            return try {
                val p = ProcessBuilder("screencap", "-p").start()
                // 后台排空 stderr，防止子进程写满管道缓冲阻塞
                Thread({
                    try { p.errorStream.readBytes() } catch (_: Throwable) {}
                }, "screencap-err").apply { isDaemon = true; start() }
                val raw = p.inputStream.readBytes()
                p.waitFor()
                if (raw.isEmpty()) return null
                val opts = BitmapFactory.Options().apply {
                    if (scale > 1) inSampleSize = scale
                }
                val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size, opts) ?: return null
                val baos = ByteArrayOutputStream()
                bmp.compress(Bitmap.CompressFormat.JPEG, quality, baos)
                val f = Frame(baos.toByteArray(), bmp.width, bmp.height)
                bmp.recycle()
                f
            } catch (_: Throwable) {
                null
            }
        }
    }
}
