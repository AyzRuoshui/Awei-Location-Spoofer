package com.awei.remotecam.util

import java.io.BufferedReader
import java.io.DataOutputStream
import java.io.InputStreamReader

/**
 * Root 命令执行（远控版）。
 *
 * **实现方式必须与主 App 的 `com.awei.spoofer.util.RootShell.exec` 保持一致**：
 * `Runtime.exec("su")` 起一个**常驻交互式 su 会话**，把命令写进去再 `exit`。
 *
 * 为什么不能用 `ProcessBuilder("su", "-c", cmd)`：
 *   2026-12-01 实测——`su -c` 每次都是一次**独立的授权请求**。Magisk 在「每次询问」策略下
 *   会弹出授权框；在自动化场景（无人值守、屏幕熄灭）没人点，于是**每次调用都静默失败/超时**。
 *   表现就是远控 APK 里 `ensureDaemonRunning()` 永远失败 → 界面「守护进程：离线」、
 *   远程 ID 拿到了但 v2 通道起不来。
 *   交互式管道只在前几次走授权，之后 Magisk 记住该 uid 直接放行。
 *
 * 与主 App 版本的差别：**去掉所有平台业务逻辑**（凭据提取/解绑/绑定），只保留 exec。
 */
object RootShell {

    /**
     * 执行一条 root 命令。
     * @return (exitCode, 合并后的 stdout)。超时/异常返回 (-1, 错误描述)。
     */
    fun exec(command: String, timeoutSec: Int = 15): Pair<Int, String> {
        var process: Process? = null
        return try {
            process = Runtime.getRuntime().exec("su")
            val os = DataOutputStream(process.outputStream)
            val reader = BufferedReader(InputStreamReader(process.inputStream))
            val errorReader = BufferedReader(InputStreamReader(process.errorStream))

            // 与主 App 完全一致：先补 PATH（su 环境的 PATH 往往不含 /system/bin 的全部目录）
            val exportCmd =
                "export PATH=/sbin:/system/sbin:/system/bin:/system/xbin:/odm/bin:/vendor/bin:/vendor/xbin:\$PATH\n"
            os.write(exportCmd.toByteArray(Charsets.UTF_8))
            os.write(command.toByteArray(Charsets.UTF_8))
            os.write("\nexit\n".toByteArray(Charsets.UTF_8))
            os.flush()

            val output = StringBuilder()
            val t1 = kotlin.concurrent.thread {
                try {
                    reader.forEachLine { synchronized(output) { output.append(it).append("\n") } }
                } catch (_: Throwable) {
                }
            }
            val t2 = kotlin.concurrent.thread {
                try {
                    // 消耗 stderr 防止管道缓冲写满导致 su 卡死；内容拼到输出末尾便于排障
                    errorReader.forEachLine { synchronized(output) { output.append(it).append("\n") } }
                } catch (_: Throwable) {
                }
            }

            // 超时控制：主线程 join 有上限，超时直接 destroyForcibly
            t1.join(timeoutSec * 1000L)
            if (t1.isAlive) {
                try { process.destroyForcibly() } catch (_: Throwable) {}
                SpLogger.w("RootShell", "exec 超时 ${timeoutSec}s: ${command.take(80)}")
                return Pair(-1, "timeout(${timeoutSec}s)")
            }
            try { t2.join(500) } catch (_: Throwable) {}
            val code = try { process.waitFor() } catch (_: Throwable) { -1 }
            Pair(code, output.toString().trim())
        } catch (t: Throwable) {
            try { process?.destroyForcibly() } catch (_: Throwable) {}
            SpLogger.e("RootShell", "exec 异常: ${t.javaClass.simpleName}: ${t.message}")
            Pair(-1, t.message ?: "root exec error")
        }
    }

    /** 是否已获得 root（Magisk 已授权）。 */
    fun isRooted(): Boolean {
        val (code, out) = exec("id -u", 10)
        return code == 0 && out.trim().contains("0")
    }
}