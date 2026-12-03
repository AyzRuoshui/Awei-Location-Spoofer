package com.awei.remotecam.util

import android.os.Environment
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 轻量日志（远控 APK 自用）。
 *
 * 主 App 的 `SpLogger` 会写到它自己的私有目录，远控 APK 读不到（不同 uid）；
 * 这里写到**远控自己的** `getExternalFilesDir/logs/agent.log`，
 * 既方便 `adb pull`，也方便主 App 通过 `exec` 读（root 可读）。
 *
 * 只保留必要的三个级别，不做轮转（远控日志量很小：注册/鉴权/看门狗/异常）。
 */
object SpLogger {

    private const val MAX_BYTES = 512 * 1024L
    private val fmt = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US)

    @Volatile
    private var logFile: File? = null

    /** 由 Application/Service 启动时调用一次，指定落盘位置。 */
    fun init(dir: File?) {
        logFile = try {
            val d = dir ?: File(Environment.getExternalStorageDirectory(), "awei_remotecam")
            d.mkdirs()
            File(d, "agent.log")
        } catch (_: Throwable) {
            null
        }
    }

    fun i(tag: String, msg: String) = write("I", tag, msg)

    fun w(tag: String, msg: String) = write("W", tag, msg)

    fun e(tag: String, msg: String) = write("E", tag, msg)

    private fun write(level: String, tag: String, msg: String) {
        val line = "${fmt.format(Date())} $level/$tag: $msg"
        // logcat 也要有一份：真机排障时 logcat 比文件快
        when (level) {
            "E" -> android.util.Log.e(tag, msg)
            "W" -> android.util.Log.w(tag, msg)
            else -> android.util.Log.i(tag, msg)
        }
        try {
            val f = logFile ?: return
            if (f.length() > MAX_BYTES) {
                // 简单截断：留最后 1/4，避免无限增长
                val keep = (MAX_BYTES / 4).toInt()
                val all = f.readBytes()
                f.writeBytes(all.copyOfRange(all.size - keep, all.size))
            }
            f.appendText(line + "\n")
        } catch (_: Throwable) {
        }
    }
}