package com.awei.spoofer.xposed.hooks

import com.awei.spoofer.xposed.XLog
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedHelpers

/**
 * 堆栈帧隐藏：过滤 [Throwable.getStackTrace] / [Thread.getStackTrace] /
 * [Thread.getAllStackTraces] 中含 `de.robv.android.xposed` / `io.github.libxposed` /
 * `lsposed` / `com.android.xcel.Xposed` 的帧。
 *
 * 检测方常用手法：`new Throwable().getStackTrace()` 后扫描类名含 Xposed/LSPosed 的帧
 * 作为"被注入"铁证。本 hook 在 after 阶段过滤这些帧，让检测方看到干净堆栈（仅应用自身代码帧）。
 *
 * 局限：native 侧直接读 `Thread::GetStackTrace` 可绕过——本 hook 仅缓解 Java 层探测。
 * 低频调用（多数检测库只在检测点 new Throwable），性能开销可忽略。
 *
 * **1.1.16 激活语义改为常开（不看 deliverable）**："被注入"是独立于"是否在模拟"的存在性
 * 事实，用户尚未启动模拟的扫描窗口里透传真堆栈等于全暴露。主 App 自身进程不受影响
 *（SELF_PKG 分支不挂任何 hook，崩溃日志照常完整）。
 *
 * 挂载规范（vc37 铁律）：每个挂载独立 try/catch + 成功计数上浮日志。
 */
object StackHideHook {

    private var hooked = false

    /** 堆栈帧类名含这些子串的过滤掉 */
    private val FILTER_PATTERNS = arrayOf(
        "de.robv.android.xposed",
        "io.github.libxposed",
        "lsposed",
        "com.android.xcel.Xposed",
        // 1.1.17：本模块自身的 hook 回调帧（com.awei.spoofer.xposed.*）出现在目标 App
        // 堆栈里同样是"被注入"直接证据（检测方扫自有包名比扫框架名更直接）。
        // 目标 App 正常永远不会有我们的帧，过滤零误伤
        "com.awei.spoofer"
    )

    fun hook() {
        if (hooked) return
        hooked = true

        var ok = 0
        val total = 3

        runCatching { hookThrowableGetStackTrace() }.onSuccess { ok++ }
        runCatching { hookThreadGetStackTrace() }.onSuccess { ok++ }
        runCatching { hookThreadGetAllStackTraces() }.onSuccess { ok++ }

        XLog.i("StackHideHook 安装完成（$ok/$total 组，常开）")
    }

    private fun filterFrames(frames: Array<StackTraceElement>?): Array<StackTraceElement>? {
        if (frames == null) return null
        val filtered = frames.filterNot { e ->
            val cn = e.className ?: return@filterNot false
            FILTER_PATTERNS.any { cn.contains(it) }
        }
        // 帧数没变就不改 result（避免不必要的对象分配）
        return if (filtered.size == frames.size) null else filtered.toTypedArray()
    }

    private fun hookThrowableGetStackTrace() {
        XposedHelpers.findAndHookMethod(
            Throwable::class.java, "getStackTrace",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val filtered = filterFrames(param.result as? Array<StackTraceElement>)
                    if (filtered != null) param.result = filtered
                }
            }
        )
    }

    private fun hookThreadGetStackTrace() {
        XposedHelpers.findAndHookMethod(
            Thread::class.java, "getStackTrace",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val filtered = filterFrames(param.result as? Array<StackTraceElement>)
                    if (filtered != null) param.result = filtered
                }
            }
        )
    }

    /**
     * 1.1.88：过滤"挂钩子线程"。
     *
     * `Thread.getAllStackTraces()` 返回 Map 的 **key 是 Thread 对象本身**，检测方可以直接
     * `t.getName()` 读线程名。本模块往宿主进程里派生了多条常驻线程，旧命名 `awei-*`
     * 一眼就能看出"有外部注入"——堆栈帧过滤得再干净，线程名照样暴露。
     *
     * 两道防线：
     * 1. 源码里已把 Hook 侧线程名改成中性名（`pool-N-thread` / `SensorEventQueue` 等，
     *    见 XposedInit / HookState / SensorHook / StreamManager / RemoteCamSource）；
     * 2. 这里再兜一层：任何名字仍带本模块标识的线程，从结果 Map 中剔除
     *    （线程对象本身也一并消失，检测方连 `getName()` 都拿不到）。
     */
    private fun isOwnThread(t: Thread): Boolean {
        val n = try {
            t.name ?: return false
        } catch (e: Throwable) {
            return false
        }
        return n.contains("awei", ignoreCase = true) ||
            n.contains("spoofer", ignoreCase = true)
    }

    private fun hookThreadGetAllStackTraces() {
        XposedHelpers.findAndHookMethod(
            Thread::class.java, "getAllStackTraces",
            object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    val map = param.result as? Map<Thread, Array<StackTraceElement>> ?: return
                    // 每个 Thread 的堆栈都过滤一遍，并剔除本模块自己的线程
                    val filtered = LinkedHashMap<Thread, Array<StackTraceElement>>(map.size)
                    for ((t, frames) in map) {
                        if (isOwnThread(t)) continue
                        filtered[t] = filterFrames(frames) ?: frames
                    }
                    param.result = filtered
                }
            }
        )
    }

    /**
     * 1.1.88：`Thread.getStackTrace()` / `Throwable.getStackTrace()` 只能过滤帧；
     * 但检测方还能通过 `Thread.enumerate()` 拿到所有 Thread 对象并读名字。
     * 这条路径没有可过滤的返回值（void + 数组填充），故只能靠源码侧中性命名兜住。
     * 详见 [isOwnThread] 注释。
     */
}
