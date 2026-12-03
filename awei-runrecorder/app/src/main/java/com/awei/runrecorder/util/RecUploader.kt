package com.awei.runrecorder.util

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.awei.runrecorder.data.SpLogger
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.concurrent.thread

/**
 * 运动录制上传（自满血版 awei-spoofer 1.1.42 RecUploader 剥离）：
 * 把 records/ 目录下未上传的录制包逐个 POST 到中转机 /upload_rec
 * （裸流上传：octet-stream + Content-Length 定长）。
 * 上传成功后落 .uploaded 标记文件，重复点击只传增量。
 * 服务器端 handler（download_server.py）零改动复用：文件名白名单 runrec_*.jsonl.gz、
 * 上限 300MB、落盘 /opt/download/rec/。
 */
object RecUploader {

    private const val TAG = "RecUp"
    // 开源版置空：自行部署中转服务器后填入你的地址（见 README 与仓库 server/）
    private const val UPLOAD_URL_BASE = ""
    private val mainHandler = Handler(Looper.getMainLooper())

    fun recordsDir(context: Context): File =
        File(context.getExternalFilesDir(null) ?: context.filesDir, "records").apply { mkdirs() }

    /** 全部录制会话（按时间正序） */
    fun sessions(context: Context): List<File> =
        recordsDir(context).listFiles { f ->
            f.isFile && f.name.startsWith("runrec_") && f.name.endsWith(".jsonl.gz")
        }?.sortedBy { it.name } ?: emptyList()

    private fun uploadedFlag(f: File) = File(f.parentFile, f.name + ".uploaded")
    fun isUploaded(f: File) = uploadedFlag(f).exists()

    fun pendingCount(context: Context): Int = sessions(context).count { !isUploaded(it) }

    /**
     * 顺序上传所有未上传的录制包；全部成功或无待传 → callback(true)；任一失败 → callback(false)。
     * 工作线程跑网络，进度/结果经主线程回调。
     */
    fun uploadPending(
        context: Context,
        onProgress: (String) -> Unit,
        callback: (Boolean, String) -> Unit
    ) {
        val pending = sessions(context).filter { !isUploaded(it) }
        if (pending.isEmpty()) {
            mainHandler.post { callback(true, "没有待上传的录制") }
            return
        }
        thread(name = "rec-upload") {
            var ok = 0
            val failed = ArrayList<String>()
            for (f in pending) {
                mainHandler.post { onProgress("正在上传 ${f.name}（${f.length() / 1024} KB）...") }
                if (uploadFile(f)) {
                    try {
                        uploadedFlag(f).createNewFile()
                    } catch (_: Throwable) {
                    }
                    ok++
                } else {
                    failed.add(f.name)
                }
            }
            val msg = when {
                failed.isEmpty() -> "上传成功 $ok 份 ✓"
                ok == 0 -> "上传失败（0/${pending.size}）"
                else -> "部分成功：$ok 成功，${failed.size} 失败"
            }
            val finalMsg = if (failed.isEmpty()) msg else "$msg\n失败：${failed.joinToString("\n")}"
            mainHandler.post { callback(failed.isEmpty(), finalMsg) }
        }
    }

    private fun uploadFile(file: File): Boolean {
        var conn: HttpURLConnection? = null
        return try {
            val url = URL("$UPLOAD_URL_BASE?name=${URLEncoder.encode(file.name, "UTF-8")}")
            conn = url.openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = 15000
            // 录制包几 MB 起步，弱网下读超时放宽
            conn.readTimeout = 120000
            conn.doOutput = true
            conn.setFixedLengthStreamingMode(file.length())
            conn.setRequestProperty("Content-Type", "application/octet-stream")
            conn.setRequestProperty("Connection", "close")
            val out = conn.outputStream
            FileInputStream(file).use { fin ->
                val buf = ByteArray(65536)
                while (true) {
                    val n = fin.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                }
            }
            out.flush()
            out.close()
            val code = conn.responseCode
            if (code in 200..299) {
                SpLogger.i(TAG, "上传成功 ${file.name} (${file.length()}B)")
                true
            } else {
                SpLogger.e(TAG, "上传失败 HTTP $code: ${file.name}")
                false
            }
        } catch (t: Throwable) {
            SpLogger.e(TAG, "上传异常 ${file.name}: ${t.javaClass.simpleName}: ${t.message}")
            false
        } finally {
            conn?.disconnect()
        }
    }
}
