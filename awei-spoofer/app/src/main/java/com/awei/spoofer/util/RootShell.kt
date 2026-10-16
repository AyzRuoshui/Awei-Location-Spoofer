package com.awei.spoofer.util

import android.os.Handler
import android.os.Looper
import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.InputStreamReader

/**
 * Root 权限执行基础工具
 */
object RootShell {

    private val mainHandler = Handler(Looper.getMainLooper())

    /**
     * 执行 su 命令，返回 (exitCode, output)
     */
    fun exec(command: String): Pair<Int, String> {
        return try {
            val process = Runtime.getRuntime().exec("su")
            val os = DataOutputStream(process.outputStream)
            val reader = BufferedReader(InputStreamReader(process.inputStream))
            val errorReader = BufferedReader(InputStreamReader(process.errorStream))

            val exportCmd = "export PATH=/sbin:/system/sbin:/system/bin:/system/xbin:/odm/bin:/vendor/bin:/vendor/xbin:\$PATH\n"
            os.write(exportCmd.toByteArray(Charsets.UTF_8))
            os.write(command.toByteArray(Charsets.UTF_8))
            os.write("\nexit\n".toByteArray(Charsets.UTF_8))
            os.flush()

            val output = StringBuilder()
            val t1 = kotlin.concurrent.thread {
                try {
                    reader.forEachLine { synchronized(output) { output.append(it).append("\n") } }
                } catch (_: Throwable) {}
            }
            val t2 = kotlin.concurrent.thread {
                try {
                    errorReader.forEachLine { /* 消耗 stderr 防止管道阻塞，不混入 stdout */ }
                } catch (_: Throwable) {}
            }

            val finished = if (android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O) {
                process.waitFor(15, java.util.concurrent.TimeUnit.SECONDS)
            } else {
                process.waitFor()
                true
            }
            if (!finished) {
                try { process.destroy() } catch (_: Throwable) {}
            }
            t1.join(1000)
            t2.join(1000)

            val exitCode = if (finished) process.exitValue() else -1
            val out = output.toString().trim()
            com.awei.spoofer.data.SpLogger.i("Shell", "su(exit=$exitCode) ${command.take(160)}")
            Pair(exitCode, out)
        } catch (e: Exception) {
            Pair(-1, e.message ?: "执行失败")
        }
    }

    /** 验证 Root 可用（su id 返回 uid=0） */
    fun ensureRooted(): Boolean {
        val (rootCode, rootMsg) = exec("id")
        return rootCode == 0 && rootMsg.contains("uid=0")
    }

    internal fun postCallback(callback: (Boolean, String) -> Unit, success: Boolean, msg: String) {
        mainHandler.post { callback(success, msg) }
    }

    internal fun postToMain(action: () -> Unit) {
        mainHandler.post(action)
    }
}
