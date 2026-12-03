package com.awei.runrecorder.ui

import android.Manifest
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.awei.runrecorder.R
import com.awei.runrecorder.data.SpLogger
import com.awei.runrecorder.rec.RecValidator
import com.awei.runrecorder.rec.RunRecorderService
import com.awei.runrecorder.util.RecUploader
import java.io.File
import java.io.FileInputStream
import kotlin.concurrent.thread

/**
 * 主界面：录制控制 + 会话列表（校验/上传/删除）+ 崩溃/日志入口。
 *
 * 权限流（与满血版录制入口一致的顺序）：
 * 1. 定位（FINE+COARSE，运行时请求）；
 * 2. 通知（API 33+ 运行时请求，前台服务通知需要）；
 * 3. ACTIVITY_RECOGNITION（API 29+ 计步传感器需要）。
 * 全部到位后「开始录制」才真正可用。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var tvStatus: TextView
    private lateinit var btnStart: Button
    private lateinit var btnStop: Button
    private lateinit var btnUpload: Button
    private lateinit var tvUploadStatus: TextView
    private lateinit var recycler: RecyclerView
    private lateinit var adapter: SessionAdapter
    private lateinit var tvCrash: TextView
    private lateinit var crashCard: View
    private lateinit var tvLog: TextView

    private val uiHandler = Handler(Looper.getMainLooper())
    private val tick = object : Runnable {
        override fun run() {
            refreshStatus()
            refreshLog()
            uiHandler.postDelayed(this, 1000L)
        }
    }

    private fun refreshLog() {
        // 只渲染最近 30 条（避免长录制时主线程排版压力）
        val snap = SpLogger.snapshot()
        val sb = StringBuilder()
        for (e in snap.takeLast(30)) {
            sb.append(SpLogger.format(e)).append('\n')
        }
        tvLog.text = sb.toString()
    }

    // ---- 权限 ----
    private val locPerm = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        refreshPermState()
    }
    private val notifPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        refreshPermState()
    }
    private val arPerm = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        refreshPermState()
    }

    private var hasLoc = false
    private var hasNotif = true
    private var hasAr = true

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        tvStatus = findViewById(R.id.tv_status)
        btnStart = findViewById(R.id.btn_rec_start)
        btnStop = findViewById(R.id.btn_rec_stop)
        btnUpload = findViewById(R.id.btn_rec_upload)
        tvUploadStatus = findViewById(R.id.tv_upload_status)
        recycler = findViewById(R.id.recycler_sessions)
        tvCrash = findViewById(R.id.tv_crash)
        crashCard = findViewById(R.id.card_crash)
        tvLog = findViewById(R.id.tv_log)

        adapter = SessionAdapter()
        recycler.layoutManager = LinearLayoutManager(this)
        recycler.adapter = adapter

        btnStart.setOnClickListener {
            if (!permReady()) {
                requestPerms()
                Toast.makeText(this, R.string.perm_needed, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            SpLogger.i("Ui", "用户开始录制")
            RunRecorderService.start(this)
            uiHandler.postDelayed({ refreshStatus(); loadSessions() }, 500L)
        }
        btnStop.setOnClickListener {
            SpLogger.i("Ui", "用户停止录制")
            RunRecorderService.stop(this)
            // 停止后 1.5s 刷新列表（收尾写盘异步完成）
            uiHandler.postDelayed({ refreshStatus(); loadSessions() }, 1500L)
        }
        btnUpload.setOnClickListener {
            SpLogger.i("Ui", "用户触发上传")
            doUpload()
        }

        refreshPermState()
        refreshStatus()
        loadSessions()
        refreshCrashCard()
    }

    override fun onResume() {
        super.onResume()
        uiHandler.post(tick)
    }

    override fun onPause() {
        super.onPause()
        uiHandler.removeCallbacks(tick)
        refreshStatus()
    }

    override fun onDestroy() {
        // P1（2026-12-03）：tick 自循环在 onPause 的 removeCallbacks 与 run() 末尾
        // 的 postDelayed 之间存在竞态（tick 已出队时移除不到），Activity finish 后
        // tick 无限续跑持有 Activity 泄漏。销毁时清空队列彻底掐断。
        uiHandler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }

    private fun permReady() = hasLoc && hasNotif && hasAr

    private fun refreshPermState() {
        hasLoc = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) ==
                PackageManager.PERMISSION_GRANTED
        hasNotif = Build.VERSION.SDK_INT < 33 ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.POST_NOTIFICATIONS) ==
                PackageManager.PERMISSION_GRANTED
        hasAr = Build.VERSION.SDK_INT < 29 ||
                ContextCompat.checkSelfPermission(this, Manifest.permission.ACTIVITY_RECOGNITION) ==
                PackageManager.PERMISSION_GRANTED
        refreshStatus()
        if (permReady()) loadSessions()
    }

    private fun requestPerms() {
        val loc = arrayOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        )
        locPerm.launch(loc)
        if (Build.VERSION.SDK_INT >= 33) notifPerm.launch(Manifest.permission.POST_NOTIFICATIONS)
        if (Build.VERSION.SDK_INT >= 29) arPerm.launch(Manifest.permission.ACTIVITY_RECOGNITION)
    }

    private fun refreshStatus() {
        val recording = RunRecorderService.isRecording
        val elapsed = if (recording && RunRecorderService.startElapsedMs > 0)
            (android.os.SystemClock.elapsedRealtime() - RunRecorderService.startElapsedMs) / 1000 else 0
        val sb = StringBuilder()
        sb.append("录制服务：").append(if (recording) "进行中" else "空闲")
        if (recording) {
            sb.append(" · 已录 ").append(String.format(java.util.Locale.US, "%d:%02d", elapsed / 60, elapsed % 60))
            sb.append(" · GPS ").append(RunRecorderService.gpsCount).append(" 帧 · 传感器 ")
                .append(RunRecorderService.sensorCount).append(" 帧")
        }
        RunRecorderService.lastSummary?.let { sb.append('\n').append(it) }
        if (!permReady()) {
            sb.append("\n⚠ 权限未齐：")
            if (!hasLoc) sb.append("定位 ")
            if (!hasNotif) sb.append("通知 ")
            if (!hasAr) sb.append("活动识别 ")
        }
        tvStatus.text = sb.toString()
        btnStart.isEnabled = !recording
        btnStop.isEnabled = recording
        tvUploadStatus.text = "待上传 ${RecUploader.pendingCount(this)} 份"
    }

    private fun loadSessions() {
        val list = RecUploader.sessions(this)
        val items = list.map { f ->
            SessionItem(f, RecUploader.isUploaded(f), f.length())
        }
        runOnUiThread { adapter.submit(items) }
    }

    private fun doUpload() {
        btnUpload.isEnabled = false
        tvUploadStatus.text = getString(R.string.uploading)
        RecUploader.uploadPending(
            this,
            onProgress = { p -> runOnUiThread { tvUploadStatus.text = p } },
            callback = { ok, msg ->
                runOnUiThread {
                    btnUpload.isEnabled = true
                    tvUploadStatus.text = msg
                    if (ok) loadSessions()
                    Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                }
            }
        )
    }

    private fun refreshCrashCard() {
        val f = com.awei.runrecorder.App.crashLog(this)
        if (f != null) {
            crashCard.visibility = View.VISIBLE
            tvCrash.text = try { f.readText().take(2000) } catch (_: Throwable) { "?" }
        } else {
            crashCard.visibility = View.GONE
        }
    }

    // ---- 会话列表 ----

    data class SessionItem(val file: File, val uploaded: Boolean, val sizeBytes: Long)

    private inner class SessionAdapter : RecyclerView.Adapter<SessionAdapter.VH>() {

        private val items = ArrayList<SessionItem>()

        fun submit(list: List<SessionItem>) {
            items.clear()
            items.addAll(list)
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): VH {
            val v = layoutInflater.inflate(R.layout.item_session, parent, false)
            return VH(v)
        }

        override fun getItemCount() = items.size

        override fun onBindViewHolder(holder: VH, position: Int) {
            val it = items[position]
            holder.name.text = it.file.name
            holder.meta.text = String.format(
                java.util.Locale.US, "%,d KB · %s", it.sizeBytes / 1024,
                if (it.uploaded) "已上传 ✓" else "待上传"
            )
            holder.meta.setTextColor(
                ContextCompat.getColor(
                    this@MainActivity,
                    if (it.uploaded) com.awei.runrecorder.R.color.state_ok else com.awei.runrecorder.R.color.state_warn
                )
            )
            holder.btnVerify.setOnClickListener { _ -> verifySession(it) }
            holder.btnDelete.setOnClickListener { _ -> deleteSession(it) }
        }

        inner class VH(v: android.view.View) : RecyclerView.ViewHolder(v) {
            val name: TextView = v.findViewById(R.id.tv_session_name)
            val meta: TextView = v.findViewById(R.id.tv_session_meta)
            val btnVerify: Button = v.findViewById(R.id.btn_session_verify)
            val btnDelete: Button = v.findViewById(R.id.btn_session_delete)
        }
    }

    /** 用与满血版回放同源的解析器校验单个录制文件 */
    private var verifying = false
    private fun verifySession(item: SessionItem) {
        // P2（2026-12-03）：防连点——RecValidator.load 全量装载，3h 文件堆峰值
        // 可达 150-250MB，低端机连点多次校验有 OOM 风险。
        if (verifying) {
            Toast.makeText(this, "校验进行中，请稍候…", Toast.LENGTH_SHORT).show()
            return
        }
        verifying = true
        tvUploadStatus.text = "正在校验 ${item.file.name}..."
        thread(name = "rec-verify") {
            val err = StringBuilder()
            val stats: RecValidator.Stats? = try {
                RecValidator.analyze(FileInputStream(item.file), err)
            } catch (t: Throwable) {
                null
            }
            runOnUiThread {
                verifying = false
                val msg = if (stats != null) {
                    buildString {
                        append("校验通过 ✓（回放引擎可解析）\n")
                        append("设备 ${stats.device} · GPS ${stats.gpsFrames} 帧\n")
                        append(String.format(java.util.Locale.US, "圈时长 %.0fs · 圈里程 %.0fm · 平均 %.1f km/h\n", stats.lapDurSec, stats.lapDistM, stats.avgSpeedKmh))
                        val sb2 = StringBuilder()
                        for (ty in stats.sensorHz.keys.sorted()) {
                            val n = stats.sensorTypes[ty] ?: 0
                            val hz = stats.sensorHz[ty] ?: 0.0
                            sb2.append(String.format(java.util.Locale.US, "传感器 ty=%d %,d 帧 %.1fHz\n", ty, n, hz))
                        }
                        append(sb2)
                        // P2（2026-12-03）：低频/缺轨提示（不判失败，但回放效果打折）
                        if (stats.warnings.isNotEmpty()) {
                            append("⚠ 数据质量提示：\n")
                            for (w in stats.warnings) append("  · ").append(w).append('\n')
                        }
                    }
                } else {
                    // P2（2026-12-03）：err 与文件名之间补分隔，避免粘连
                    "校验失败 ✗：${err} | ${item.file.name}"
                }
                tvUploadStatus.text = msg
                Toast.makeText(this@MainActivity, if (stats != null) "校验通过 ✓" else "校验失败", Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun deleteSession(item: SessionItem) {
        // P1（2026-12-03）：二次确认 + 录制中保护 + 未上传强制确认。
        // 旧版点击即删且可删掉正在写的文件（writer fd 仍有效，停止后数据即失）。
        val active = RunRecorderService.isRecording && RunRecorderService.sessionFile == item.file
        if (active) {
            Toast.makeText(this, "该文件正在录制中，请先停止录制再删除", Toast.LENGTH_LONG).show()
            return
        }
        val warn = if (item.uploaded) "" else "\n⚠ 该文件尚未上传，删除后无法恢复！"
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("删除录制")
            .setMessage("确定删除 ${item.file.name}？$warn")
            .setPositiveButton("删除") { _, _ ->
                try {
                    item.file.delete()
                    File(item.file.parentFile, item.file.name + ".uploaded").delete()
                    SpLogger.i("Ui", "已删除录制 ${item.file.name}")
                } catch (t: Throwable) {
                    SpLogger.e("Ui", "删除失败: $t")
                }
                loadSessions()
                refreshStatus()
            }
            .setNegativeButton("取消", null)
            .show()
    }
}
