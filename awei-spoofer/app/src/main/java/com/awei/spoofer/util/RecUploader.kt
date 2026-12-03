package com.awei.spoofer.util

import android.content.Context
import android.os.Handler
import android.os.Looper
import com.awei.spoofer.data.SpLogger
import java.io.File
import java.io.FileInputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.concurrent.thread

/**
 * 运动录制上传（1.1.42）：把 records/ 目录下未上传的录制包逐个 POST 到自建中转服务器
 * /upload_rec（与 WxapkgExtractor 同款裸流上传：octet-stream + Content-Length 定长）。
 * 上传成功后落 .uploaded 标记文件，重复点击只传增量。
 *
 * 开源版说明：上传地址不内置任何服务器——上传前须在代码里配置你自己的
 * UPLOAD_URL_BASE（自建中转服务器部署见仓库 server/ 目录），否则上传功能不可用。
 */
object RecUploader {

    private const val TAG = "RecUp"
    // 开源版置空：自行部署中转服务器后填入你的地址（README 第五节）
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
     * 1.1.45：内置基线落盘。录制包原本只存在于录制那台机器的 records/ 私有目录，
     * 换机即失效——APK assets/baseline/ 内置一份通用基线（vivo 实录操场一圈），
     * records 目录为空时自动拷入，任何设备开箱即用。
     *
     * **1.1.46 修复（P017）**：AGP 的 aapt2 打包会把 `.gz` 资源**透明解压并把名字
     * 去掉 .gz 后缀**（1.1.45 实证：源 888KB gzip → APK 内 3.58MB 裸 jsonl）——旧
     * 实现按 `.jsonl.gz` 后缀过滤永远为空，静默不落任何文件。现改为内容嗅探：
     * 魔数 1F 8B = gzip 原样落盘，否则设备端 GZIP 重压缩；输出名一律还原
     * runrec_<时间戳>.jsonl.gz（过 SpooferProvider replay_baseline 白名单正则）。
     * 全程 SpLogger 留痕，远端可从导出日志诊断。
     */
    fun ensureBundledBaseline(context: Context) {
        try {
            if (sessions(context).isNotEmpty()) return
            val dir = recordsDir(context)
            val names = try {
                context.assets.list("baseline")?.filter { it.startsWith("runrec_") } ?: emptyList()
            } catch (_: Throwable) {
                emptyList()
            }
            if (names.isEmpty()) {
                SpLogger.w(TAG, "内置基线缺失：assets/baseline 下没有 runrec_* 文件")
                return
            }
            for (name in names) {
                // 后缀可能是 .jsonl.gz（未被处理）/ .jsonl（aapt2 解压后）/ 其他，统一剥到时间戳词干
                val stem = name.removeSuffix(".gz").removeSuffix(".jsonl").removeSuffix(".bin")
                val out = File(dir, "$stem.jsonl.gz")
                if (out.exists() && out.length() > 0) continue
                try {
                    val input = context.assets.open("baseline/$name")
                    val head = ByteArray(2)
                    var n = 0
                    while (n < 2) {
                        val r = input.read(head, n, 2 - n)
                        if (r < 0) break
                        n += r
                    }
                    val isGzip = n == 2 && head[0] == 0x1F.toByte() && head[1] == 0x8B.toByte()
                    val ins = java.io.SequenceInputStream(java.io.ByteArrayInputStream(head), input)
                    if (isGzip) {
                        java.io.FileOutputStream(out).use { ins.copyTo(it) }
                    } else {
                        java.util.zip.GZIPOutputStream(java.io.FileOutputStream(out)).use { ins.copyTo(it) }
                    }
                    ins.close()
                    SpLogger.i(TAG, "内置基线已落盘: ${out.name} (${out.length() / 1024} KB, 源=$name${if (isGzip) "" else "，aapt2已解压→设备端重压缩"})")
                } catch (t: Throwable) {
                    SpLogger.e(TAG, "内置基线落盘失败 $name: ${t.javaClass.simpleName}: ${t.message}")
                }
            }
        } catch (_: Throwable) {
        }
    }

    /**
     * 顺序上传所有未上传的录制包；全部成功或无待传 → callback(true)；任一失败 → callback(false)。
     * 工作线程跑网络，进度/结果经主线程回调（与 WxapkgExtractor 同款线程模型）。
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
