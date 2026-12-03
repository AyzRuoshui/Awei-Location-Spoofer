package com.awei.runrecorder

import android.app.Application
import android.util.Log
import com.awei.runrecorder.data.SpLogger
import java.io.File

/**
 * 运动基线采集器 Application：崩溃日志捕获 + SpLogger 初始化。
 * （结构沿袭 awei 系工程：崩溃堆栈写 crash.log 便于截图反馈）
 */
class App : Application() {

    override fun onCreate() {
        super.onCreate()
        installCrashLogger()
        SpLogger.init(this)
    }

    /** 崩溃堆栈写入 crash.log，主界面展示，便于用户截图反馈 */
    private fun installCrashLogger() {
        val default = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            try {
                SpLogger.e("Crash", Log.getStackTraceString(e).take(800))
                val f = File(getExternalFilesDir(null) ?: filesDir, "crash.log")
                val ver = try {
                    val pi = packageManager.getPackageInfo(packageName, 0)
                    @Suppress("DEPRECATION")
                    "ver=${pi.versionName}(${pi.versionCode})\n"
                } catch (_: Throwable) {
                    ""
                }
                f.writeText(
                    "time=${java.text.SimpleDateFormat("MM-dd HH:mm:ss", java.util.Locale.US).format(java.util.Date())}\n" +
                            "sdk=${android.os.Build.VERSION.SDK_INT} model=${android.os.Build.MODEL}\n" +
                            ver +
                            Log.getStackTraceString(e)
                )
            } catch (_: Throwable) {
            }
            default?.uncaughtException(t, e)
        }
    }

    companion object {
        fun crashLog(context: android.content.Context): File? {
            val f = File(context.getExternalFilesDir(null) ?: context.filesDir, "crash.log")
            return if (f.exists()) f else null
        }

        fun clearCrashLog(context: android.content.Context) {
            try {
                crashLog(context)?.delete()
            } catch (_: Throwable) {
            }
        }
    }
}
