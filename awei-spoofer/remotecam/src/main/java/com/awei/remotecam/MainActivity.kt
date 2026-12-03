package com.awei.remotecam

import android.app.Activity
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import android.widget.Toast
import com.awei.common.Proto
import com.awei.remotecam.agent.RemoteAgentService

/**
 * 远控 APK 主界面（2026-12-01 从主 App 拆出）。
 *
 * 本 APK 只做「远程的手和眼」：截图 / 触控 / 按键 / shell / 装包 / 日志。
 * **不含**任何模拟位置、摄像头 Hook 或平台业务逻辑 —— 那些仍在主 App（com.awei.spoofer）。
 *
 * 界面只有三块：远控开关、连接状态（远程 ID / 守护进程）、鉴权 Token。
 * 零第三方依赖，UI 用代码构建（与拆分前保持一致，避免引入 layout 编译问题）。
 */
class MainActivity : Activity() {

    private val handler = Handler(Looper.getMainLooper())
    private lateinit var tvStatus: TextView
    private lateinit var tvId: TextView
    private lateinit var tvToken: TextView
    private lateinit var tvLog: TextView
    private lateinit var swAgent: Switch
    private var suppress = false

    private val poll = object : Runnable {
        override fun run() {
            refresh()
            handler.postDelayed(this, 2000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(buildUi())
        requestNotifPermission()
    }

    override fun onResume() {
        super.onResume()
        handler.post(poll)
    }

    override fun onPause() {
        super.onPause()
        handler.removeCallbacks(poll)
    }

    private fun buildUi(): View {
        val ctx = this
        val pad = dp(16)
        val root = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, pad, pad, pad)
        }
        val scroll = ScrollView(ctx).apply { addView(root) }

        fun title(s: String) = TextView(ctx).apply {
            text = s
            textSize = 20f
            paint.isFakeBoldText = true
            setPadding(0, dp(14), 0, dp(4))
        }

        fun hint(s: String) = TextView(ctx).apply {
            text = s
            textSize = 13f
            setPadding(0, dp(4), 0, dp(8))
        }

        // ---- 远控开关 ----
        swAgent = Switch(ctx).apply {
            text = "启用远控（远程调试通道）"
            textSize = 16f
            isChecked = Settings.agentEnabled(ctx)
            setOnCheckedChangeListener { _, checked ->
                if (suppress) return@setOnCheckedChangeListener
                Settings.setAgentEnabled(ctx, checked)
                if (checked) {
                    RemoteAgentService.start(ctx)
                    toast("远控已开启，连接服务器中…")
                } else {
                    RemoteAgentService.stop(ctx)
                    toast("远控已关闭")
                }
                refresh()
            }
        }
        root.addView(swAgent)
        root.addView(hint("开启后本机向中转服务器注册，PC 端可用远程 ID 拨入操作本机（截图/点击/滑动/输入/shell/装包）。关闭后不消耗流量。"))

        // ---- 状态 ----
        tvStatus = TextView(ctx).apply {
            textSize = 15f
            setPadding(0, dp(12), 0, dp(6))
        }
        root.addView(tvStatus)

        tvId = TextView(ctx).apply {
            textSize = 22f
            gravity = Gravity.CENTER
            paint.isFakeBoldText = true
            setPadding(0, dp(8), 0, dp(8))
        }
        root.addView(tvId)
        root.addView(hint("上面 6 位数字是远程 ID。PC 端脚本/网页按此 ID 拨入即可跨网络操作本机，无需同一 WiFi。"))

        // ---- Token ----
        root.addView(title("鉴权 Token"))
        tvToken = TextView(ctx).apply {
            textSize = 15f
            setTextIsSelectable(true)
            setPadding(0, dp(4), 0, dp(8))
        }
        root.addView(tvToken)
        root.addView(Button(ctx).apply {
            text = "重新生成 Token"
            setOnClickListener {
                val t = Settings.regenAgentToken(ctx)
                toast("Token 已更新（服务端需同步修改）")
                tvToken.text = t
                // Token 变了必须重启服务才会生效
                if (Settings.agentEnabled(ctx)) {
                    RemoteAgentService.stop(ctx)
                    handler.postDelayed({ RemoteAgentService.start(ctx) }, 1200)
                }
            }
        })
        root.addView(hint("Token 用于拨入鉴权：relay 本身不做鉴权，任何知道 ID 的人都能拨入，靠这里补一道。改了 Token 必须同步改服务端 AWEL_WEB_TOKEN，否则 /api/run 会鉴权失败。"))

        // ---- 说明 ----
        root.addView(title("说明"))
        root.addView(hint(
            "本 APK 只做远程控制，不含模拟位置与摄像头 Hook。\n" +
                "模拟位置 / 虚拟摄像头 全部在主 App「阿伟定位摄像头伪装」（com.awei.spoofer）。\n" +
                "两个 APK 可独立安装、独立升级：本 APK 更新时主 App 不受影响，反之亦然。"
        ))

        // ---- 运行日志（排障用）----
        // 手机上直接可见，不需要 adb / 连电脑。出问题时先看这里。
        root.addView(title("运行日志").apply { setPadding(0, dp(16), 0, dp(4)) })
        tvLog = TextView(ctx).apply {
            textSize = 11f
            setTextIsSelectable(true)
            setPadding(0, dp(4), 0, 0)
            text = "（暂无日志）"
        }
        root.addView(tvLog, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
        ))
        root.addView(Button(ctx).apply {
            text = "刷新日志"
            setOnClickListener { refreshLog() }
        })

        return scroll
    }

    /** 读 SpLogger 落盘的最后若干行。文件路径与 RemoteAgentService 的 init 一致。 */
    private fun refreshLog() {
        try {
            val dir = getExternalFilesDir(null)?.let { java.io.File(it, "logs") }
                ?: java.io.File(filesDir, "logs")
            val f = java.io.File(dir, "agent.log")
            if (!f.isFile) {
                tvLog.text = "（日志文件不存在：${f.absolutePath}）"
                return
            }
            val lines = f.readLines()
            val tail = lines.takeLast(30).toMutableList()
            // 2026-12-01：把 uid=0 守护进程（app_process）的 stdout 也并进来。
            // daemon 起不来时，Agent 侧只能看到「守护进程不在线」，真正原因
            // （app_process Aborted / CLASSPATH 为空 / 类找不到）全在这个文件里。
            try {
                val dl = java.io.File("/data/local/tmp/awei_daemon.log")
                if (dl.isFile && dl.length() > 0) {
                    tail.add("──────── awei_daemon.log ────────")
                    tail.addAll(dl.readLines().takeLast(20))
                } else {
                    tail.add("──────── awei_daemon.log 不存在（daemon 从未启动成功）───────")
                }
            } catch (t: Throwable) {
                tail.add("（读 awei_daemon.log 失败：${t.javaClass.simpleName}）")
            }
            tvLog.text = if (tail.isEmpty()) "（日志为空）" else tail.joinToString("\n")
        } catch (t: Throwable) {
            tvLog.text = "读取日志失败: ${t.javaClass.simpleName}: ${t.message}"
        }
    }

    private fun refresh() {
        val enabled = Settings.agentEnabled(this)
        val running = RemoteAgentService.isRunning
        val id = RemoteAgentService.currentId
        val daemonOk = RemoteAgentService.daemonAlive

        tvStatus.text = buildString {
            append("服务：")
            append(if (running) "运行中" else "未启动")
            append("　守护进程：")
            append(if (daemonOk) "在线" else "离线")
            append("\n中转：")
            append(Proto.RELAY_DEFAULT)
        }
        tvId.text = when {
            id.isNotBlank() -> id
            enabled -> "注册中…"
            else -> "——"
        }
        tvToken.text = Settings.agentToken(this)

        // 2026-12-01（P0）：**绝对不要在轮询里回写开关状态**。
        //
        // 缺陷现场：日志里 `onCreate: 服务启动` 每隔 2 秒出现一次，relay 侧则每 2 秒
        // 一条「注册 #N / 顶掉旧连接 #N-1」，手机上表现为 `relay closed (read null)`
        // 无限重连（服务刚建好连接就被自己停掉重建）。
        //
        // 根因：旧代码在 refresh() 里做
        //     if (swAgent.isChecked != enabled) { suppress = true; swAgent.isChecked = enabled; ... }
        // 一旦 Settings 与开关状态在某个瞬间不一致（用户点击 → Settings 写入 → 本函数被
        // 2 秒轮询再次触发），setChecked 就会触发 OnCheckedChangeListener → stop()/start()
        // → 服务重建 → connectLoop 重来 → 再注册。`suppress` 标志在跨线程/多次重入下
        // 并不可靠，而且这种「UI 反向驱动服务状态」本身就是错误设计。
        //
        // 现在：开关只由用户点击驱动，refresh() 只读不写。若确需同步（例如服务被系统停止），
        // 由用户手动操作，或后续用不触发 listener 的方式更新。
        // 日志随轮询一起刷新，出问题时不用手动点
        if (::tvLog.isInitialized) refreshLog()
    }

    private fun requestNotifPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            try {
                if (checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                    android.content.pm.PackageManager.PERMISSION_GRANTED
                ) {
                    requestPermissions(arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), 1)
                }
            } catch (_: Throwable) {
            }
        }
    }

    private fun dp(v: Int): Int = (resources.displayMetrics.density * v).toInt()

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}