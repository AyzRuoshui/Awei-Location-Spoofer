package com.awei.remotecam.agent

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import com.awei.common.Proto
import com.awei.remotecam.Settings
import com.awei.remotecam.util.RootShell
import com.awei.remotecam.util.SpLogger
import org.json.JSONObject
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.net.InetSocketAddress
import java.net.Socket

/**
 * 远程控制前台服务（2.0.5+ 纯 v2 守护保活版）。
 *
 * 历史上的 v1 直连通道（awei-agent-<机型>，rid=384735）已于 2.0.4 实证并淘汰；
 * 本服务只负责：
 *  1. 维持前台通知与 WakeLock / 电池优化白名单，防止后台被系统杀掉；
 *  2. 启动并每 20s 巡检独立的 uid=0 守护进程 [com.awei.remotecam.daemon.AweiDaemon]；
 *  3. 校验本地 IPC（127.0.0.1:17529）返回的版本/包名/token 摘要：
 *     一旦发现旧包名（如 com.awei.spoofer 残留）或旧版本/旧 Token 守护进程占住端口，
 *     立即发 STOP / kill -9 清理并以 --force 热替换为当前版本。
 */
class RemoteAgentService : Service() {

    private lateinit var wakelock: PowerManager.WakeLock
    @Volatile private var running = false
    @Volatile private var svcAlive = true

    override fun onCreate() {
        super.onCreate()
        isRunning = true
        SpLogger.init(getExternalFilesDir(null)?.let { File(it, "logs") } ?: File(filesDir, "logs"))
        SpLogger.i(TAG, "onCreate：服务启动，开始拉起守护进程")
        if (Build.VERSION.SDK_INT >= 26) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(CHANNEL_ID, "远程控制", NotificationManager.IMPORTANCE_LOW)
            )
        }
        wakelock = (getSystemService(Context.POWER_SERVICE) as PowerManager)
            .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "awei:agent_wakelock")
        wakelock.setReferenceCounted(false)
        wakelock.acquire()

        // root 自检与电池优化白名单放后台线程，避免阻塞 onStartCommand 触发前台超时
        Thread({
            val (wc, wo) = RootShell.exec("dumpsys deviceidle whitelist +$packageName", 15)
            SpLogger.i(TAG, "电池白名单 rc=$wc ${wo.take(80)}")
            val rooted = RootShell.isRooted()
            SpLogger.i(TAG, "root 自检：${if (rooted) "已授权" else "未授权 / su 不可用"}")
        }, "root-check").apply { isDaemon = true; start() }
        Thread({ ensureDaemonRunning(this) }, "daemon-boot").start()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        return try {
            val nb = if (Build.VERSION.SDK_INT >= 26) {
                android.app.Notification.Builder(this, CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                android.app.Notification.Builder(this)
            }
            val notif = nb
                .setSmallIcon(android.R.drawable.ic_menu_manage)
                .setContentTitle("远程控制运行中")
                .setContentText("ID=${currentId.ifBlank { "注册中…" }} · $sessionState")
                .setOngoing(true)
                .build()
            if (Build.VERSION.SDK_INT >= 34) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
            } else {
                @Suppress("DEPRECATION")
                startForeground(NOTIF_ID, notif)
            }
            if (!running) {
                running = true
                startDaemonWatchdogLoop()
            }
            START_STICKY
        } catch (_: Throwable) {
            try {
                if (!running) {
                    running = true
                    startDaemonWatchdogLoop()
                }
            } catch (_: Throwable) {}
            START_STICKY
        }
    }

    /**
     * 保活 v2 daemon 的唯一循环（每 20s 巡检本地 IPC 17529）。
     * 仅在守护进程离线或版本/包名/Token 不匹配时触发 ensureDaemonRunning。
     */
    private fun startDaemonWatchdogLoop() {
        synchronized(daemonLoopLock) {
            if (daemonLoopActive) {
                SpLogger.i(TAG, "保活循环已在运行，跳过重复启动")
                return
            }
            daemonLoopActive = true
        }
        Thread({
            try {
                while (svcAlive) {
                    try {
                        val ok = queryDaemonStatus(this)
                        if (ok) {
                            if (daemonId.isNotBlank() && currentId != daemonId) {
                                currentId = daemonId
                                sessionState = "守护进程在线"
                                updateNotification()
                            }
                        } else {
                            sessionState = "拉起守护进程…"
                            SpLogger.w(TAG, "守护进程离线或版本不匹配，重新拉起")
                            ensureDaemonRunning(this)
                            if (daemonId.isNotBlank()) {
                                currentId = daemonId
                                sessionState = "守护进程在线"
                                updateNotification()
                            }
                        }
                    } catch (_: Throwable) {
                    }
                    try { Thread.sleep(20_000) } catch (_: InterruptedException) { break }
                }
            } finally {
                synchronized(daemonLoopLock) {
                    daemonLoopActive = false
                }
            }
        }, "daemon-watchdog").apply { isDaemon = true; start() }
    }

    override fun onDestroy() {
        running = false
        svcAlive = false
        isRunning = false
        currentId = ""
        sessionState = "已停止"
        try { wakelock.release() } catch (_: Throwable) {}
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun updateNotification() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val nb = if (Build.VERSION.SDK_INT >= 26) {
                android.app.Notification.Builder(this, CHANNEL_ID)
            } else {
                @Suppress("DEPRECATION")
                android.app.Notification.Builder(this)
            }
            val notif = nb.setSmallIcon(android.R.drawable.ic_menu_manage)
                .setContentTitle("远程控制运行中")
                .setContentText("ID=${currentId.ifBlank { "注册中…" }} · $sessionState")
                .setOngoing(true)
                .build()
            nm.notify(NOTIF_ID, notif)
        } catch (_: Throwable) {}
    }

    companion object {
        private const val TAG = "Agent"
        private const val CHANNEL_ID = "remote_agent"
        private const val NOTIF_ID = 1003
        private const val LOCAL_IPC_PORT = 17529

        /** 被操作的目标主 App 包名（必须指向 com.awei.spoofer，绝不可传入本远控包名） */
        private const val TARGET_APP_PKG = "com.awei.spoofer"
        /** 与 AweiDaemon.DAEMON_BUILD 及模块 versionCode 同步递增 */
        private const val DAEMON_BUILD = 27

        @Volatile var isRunning: Boolean = false; private set
        @Volatile var currentId: String = ""; private set
        @Volatile var sessionState: String = "待拨入"; private set
        @Volatile var daemonRunning: Boolean = false; private set
        @Volatile var daemonId: String = ""; private set

        private val daemonLoopLock = Any()
        @Volatile private var daemonLoopActive = false
        private val daemonLaunchLock = Any()

        /** UI 用：守护进程（uid=0 的 app_process）是否在线。 */
        val daemonAlive: Boolean get() = daemonRunning

        private fun sha256Prefix(s: String): String = try {
            java.security.MessageDigest.getInstance("SHA-256")
                .digest(s.toByteArray(Charsets.UTF_8))
                .take(6)
                .joinToString("") { "%02x".format(it) }
        } catch (_: Throwable) {
            ""
        }

        private class DaemonProbe(
            val alive: Boolean,
            val pid: Int = 0,
            val id: String = "",
            val selfPkg: String = "",
            val appPkg: String = "",
            val daemonVer: Int = 0,
            val tokenSig: String = "",
        )

        private fun probeDaemonRaw(): DaemonProbe {
            return try {
                val s = Socket()
                s.connect(InetSocketAddress("127.0.0.1", LOCAL_IPC_PORT), 600)
                s.soTimeout = 1000
                s.getOutputStream().write("STATUS\n".toByteArray())
                s.getOutputStream().flush()
                val line = BufferedReader(InputStreamReader(s.getInputStream())).readLine()
                s.close()
                if (line.isNullOrBlank()) return DaemonProbe(false)
                val j = JSONObject(line)
                DaemonProbe(
                    alive = j.optBoolean("alive", false),
                    pid = j.optInt("pid", 0),
                    id = j.optString("id", ""),
                    selfPkg = j.optString("selfPkg", ""),
                    appPkg = j.optString("appPkg", ""),
                    daemonVer = j.optInt("daemonVer", 0),
                    tokenSig = j.optString("tokenSig", ""),
                )
            } catch (_: Throwable) {
                DaemonProbe(false)
            }
        }

        private fun matchesCurrentSpec(p: DaemonProbe, context: Context?): Boolean {
            if (!p.alive) return false
            if (p.daemonVer != DAEMON_BUILD) return false
            if (p.appPkg != TARGET_APP_PKG) return false
            if (context != null) {
                if (p.selfPkg != context.packageName) return false
                val expectSig = sha256Prefix(Settings.agentToken(context))
                if (expectSig.isNotEmpty() && p.tokenSig != expectSig) return false
            }
            return true
        }

        fun queryDaemonStatus(context: Context? = null): Boolean {
            val p = probeDaemonRaw()
            val ok = matchesCurrentSpec(p, context)
            daemonRunning = p.alive && ok
            if (ok && p.id.isNotBlank()) {
                daemonId = p.id
            } else if (!p.alive) {
                daemonId = ""
            }
            return ok
        }

        /**
         * 串行拉起守护进程（加锁防止 daemon-boot 与 daemon-watchdog 并发启动截断 awei_daemon.log）。
         * 若 17529 端口已被旧包名/旧版本/旧 Token 的守护进程占用，先淘汰旧进程再 --force 拉起新版。
         */
        fun ensureDaemonRunning(context: Context) {
            synchronized(daemonLaunchLock) {
                val probe = probeDaemonRaw()
                if (matchesCurrentSpec(probe, context)) {
                    daemonRunning = true
                    if (probe.id.isNotBlank()) daemonId = probe.id
                    if (daemonId.isBlank()) {
                        try { Thread.sleep(1500) } catch (_: Throwable) {}
                        queryDaemonStatus(context)
                    }
                    return
                }

                if (probe.alive) {
                    SpLogger.w(
                        TAG,
                        "发现不匹配/旧版守护进程 pid=${probe.pid} selfPkg=${probe.selfPkg} " +
                            "appPkg=${probe.appPkg} ver=${probe.daemonVer}(期望$DAEMON_BUILD)，正在淘汰重建"
                    )
                    sendStopIpc()
                    var gone = false
                    for (i in 1..6) {
                        try { Thread.sleep(250) } catch (_: Throwable) { break }
                        if (!probeDaemonRaw().alive) {
                            gone = true
                            break
                        }
                    }
                    if (!gone) {
                        val killTarget = if (probe.pid > 0) "${probe.pid}" else "\$(cat /data/local/tmp/awei_daemon.pid 2>/dev/null)"
                        RootShell.exec("kill -9 $killTarget 2>/dev/null || true", timeoutSec = 5)
                        try { Thread.sleep(300) } catch (_: Throwable) {}
                    }
                }

                val selfPkg = context.packageName
                val token = Settings.agentToken(context)
                // 1.1.92：必须 export CLASSPATH（未 export 时内层 sh 拿不到变量导致 app_process Aborted）。
                // 2.0.5：--pkg 固定传 TARGET_APP_PKG(com.awei.spoofer)，--self-pkg 传远控自身包名。
                val cmd = "export CLASSPATH=\$(pm path $selfPkg | head -n1 | cut -d: -f2); " +
                    "setsid app_process /system/bin com.awei.remotecam.daemon.AweiDaemon " +
                    "--relay ${Proto.RELAY_DEFAULT} --token $token " +
                    "--pkg $TARGET_APP_PKG --self-pkg $selfPkg --force " +
                    ">/data/local/tmp/awei_daemon.log 2>&1 </dev/null &"
                RootShell.exec(cmd, timeoutSec = 10)
                for (i in 1..8) {
                    try { Thread.sleep(700) } catch (_: Throwable) { break }
                    if (queryDaemonStatus(context) && daemonId.isNotBlank()) {
                        currentId = daemonId
                        SpLogger.i(TAG, "独立守护进程已就绪 v2_ID=$daemonId (build=$DAEMON_BUILD)")
                        break
                    }
                }
            }
        }

        private fun sendStopIpc() {
            try {
                val s = Socket()
                s.connect(InetSocketAddress("127.0.0.1", LOCAL_IPC_PORT), 600)
                s.soTimeout = 1000
                s.getOutputStream().write("STOP\n".toByteArray())
                s.getOutputStream().flush()
                s.close()
            } catch (_: Throwable) {}
        }

        fun stopDaemon() {
            Thread {
                sendStopIpc()
                daemonRunning = false
                daemonId = ""
                currentId = ""
            }.start()
        }

        fun start(context: Context) {
            val i = Intent(context, RemoteAgentService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                context.startForegroundService(i)
            } else {
                context.startService(i)
            }
        }

        fun stop(context: Context) {
            stopDaemon()
            context.stopService(Intent(context, RemoteAgentService::class.java))
        }
    }
}

/** 开机自启与覆盖更新自愈：断电来电或应用升级后自动恢复远控通道（开关开启时） */
class AgentBootReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        if (!Settings.agentEnabled(context)) return
        try {
            RemoteAgentService.start(context)
            SpLogger.i("Agent", "自愈拉起($action)：远程调试 Agent 已恢复运行")
        } catch (_: Throwable) {}
    }
}
