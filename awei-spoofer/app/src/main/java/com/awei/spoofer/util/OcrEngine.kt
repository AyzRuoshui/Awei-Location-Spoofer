package com.awei.spoofer.util

import android.graphics.Bitmap
import com.awei.spoofer.data.SpLogger
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.text.Text
import com.google.mlkit.vision.text.TextRecognition
import com.google.mlkit.vision.text.TextRecognizer
import com.google.mlkit.vision.text.chinese.ChineseTextRecognizerOptions
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference

/**
 * 1.1.113：本地中文 OCR 引擎（ML Kit Text Recognition v2 / Chinese，bundled）。
 *
 * 为什么要它：屏幕自动化原先只能靠「像素色彩统计 + 硬编码坐标」定位按钮，
 * 目标应用一改版/换肤/换分辨率就静默点偏。OCR 能直接读屏幕上的文字，
 * 把「找含特定文本的那一行」变成可执行动作，这是**语义级定位**。
 *
 * 设计约束（都很关键）：
 *  1. **绝不抛异常给调用方**。初始化失败/识别超时/识别报错一律返回空列表，
 *     调用方回退到原有的像素/硬编码兜底路径 —— OCR 挂掉不能让整条流程挂掉。
 *  2. **同步阻塞 API**。调用方（自动化 worker 线程）顺序执行更易读，
 *     用 CountDownLatch 把 Task 回调转成同步返回。
 *  3. **坐标原样返回 Bitmap 像素坐标**，不做任何归一化。归一化/换算是调用方的事，
 *     避免这里和 tap 各算一遍导致口径不一致（历史 bug 的根源）。
 *  4. bundled 模型内置于 APK，**不依赖 GMS**，MIUI 等无 GMS 机型可用。
 */
object OcrEngine {

    private const val TAG = "Ocr"

    /** 单次识别超时。中文模型在低端机上首帧可能较慢，给足 8 秒。 */
    private const val TIMEOUT_MS = 8000L

    @Volatile
    private var client: TextRecognizer? = null

    /** 初始化失败后不再重试，避免每帧都踩一次异常拖慢主流程。 */
    @Volatile
    private var initFailed = false

    /** OCR 识别出的一行文本（坐标 = Bitmap 像素坐标，左上原点）。 */
    data class OcrLine(
        val text: String,
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int
    ) {
        val cx: Int get() = (left + right) / 2
        val cy: Int get() = (top + bottom) / 2
        val height: Int get() = bottom - top
        val width: Int get() = right - left
    }

    /**
     * 懒初始化识别器。
     * @return null 表示本机不可用（已记录日志，调用方直接走兜底）
     */
    private fun ensureClient(): TextRecognizer? {
        if (initFailed) return null
        client?.let { return it }
        synchronized(this) {
            client?.let { return it }
            if (initFailed) return null
            return try {
                val c = TextRecognition.getClient(ChineseTextRecognizerOptions.Builder().build())
                client = c
                SpLogger.i(TAG, "ML Kit 中文 OCR 初始化成功")
                c
            } catch (t: Throwable) {
                initFailed = true
                SpLogger.w(
                    TAG,
                    "ML Kit 初始化失败，OCR 功能永久降级为像素兜底: " +
                        "${t.javaClass.simpleName}: ${t.message}"
                )
                null
            }
        }
    }

    /** OCR 是否可用（不触发初始化，仅用于日志/UI 判断）。 */
    fun isAvailable(): Boolean = !initFailed

    /**
     * 同步识别一张截图，返回按 y 升序的文本行列表。
     *
     * @return 空列表 = 无文字 / OCR 不可用 / 超时 / 出错（调用方一律回退兜底）
     */
    fun recognize(bm: Bitmap): List<OcrLine> {
        val c = ensureClient() ?: return emptyList()
        if (bm.isRecycled) return emptyList()

        val latch = CountDownLatch(1)
        val result = AtomicReference<List<OcrLine>>(emptyList())
        val errMsg = AtomicReference<String?>(null)

        try {
            val image = InputImage.fromBitmap(bm, 0)
            c.process(image)
                .addOnSuccessListener { text -> result.set(flatten(text)) }
                .addOnFailureListener { e ->
                    errMsg.set("${e.javaClass.simpleName}: ${e.message}")
                }
                .addOnCompleteListener { latch.countDown() }

            if (!latch.await(TIMEOUT_MS, TimeUnit.MILLISECONDS)) {
                SpLogger.w(TAG, "OCR 超时 ${TIMEOUT_MS}ms，本帧放弃")
                return emptyList()
            }
            errMsg.get()?.let { SpLogger.w(TAG, "OCR 识别失败: $it") }
            val out = result.get()
            SpLogger.i(TAG, "OCR 识别到 ${out.size} 行文本")
            return out
        } catch (ie: InterruptedException) {
            // 急停：interrupt 会打断 await，按中止处理，不当作错误
            Thread.currentThread().interrupt()
            return emptyList()
        } catch (t: Throwable) {
            SpLogger.w(TAG, "OCR 调用异常: ${t.javaClass.simpleName}: ${t.message}")
            return emptyList()
        }
    }

    /** 把 ML Kit 的层级结构摊平成「一行一个 bbox」，行粒度比 block 更适合定位按钮文字。 */
    private fun flatten(text: Text): List<OcrLine> {
        val out = ArrayList<OcrLine>()
        for (block in text.textBlocks) {
            for (line in block.lines) {
                val b = line.boundingBox ?: continue
                val s = line.text.trim()
                if (s.isEmpty()) continue
                out.add(OcrLine(s, b.left, b.top, b.right, b.bottom))
            }
        }
        return out.sortedBy { it.top }
    }

    /**
     * 在识别结果里找第一行**包含任一关键词**的文本。
     *
     * @param keywords 关键词，按顺序优先匹配
     * @param minTop/maxTop 纵向过滤（Bitmap 像素坐标），用于排除标题栏/底部栏
     * @param minHeight 最小行高（Bitmap 像素），排除极小的杂字
     */
    fun findByKeyword(
        lines: List<OcrLine>,
        keywords: Array<String>,
        minTop: Int = 0,
        maxTop: Int = Int.MAX_VALUE,
        minHeight: Int = 0
    ): OcrLine? {
        for (k in keywords) {
            val hit = lines.firstOrNull { l ->
                l.text.contains(k) && l.top >= minTop && l.top <= maxTop && l.height >= minHeight
            }
            if (hit != null) return hit
        }
        return null
    }

    /** 找**全部**包含任一关键词的行（用于搜索结果多行场景）。 */
    fun findAllByKeyword(
        lines: List<OcrLine>,
        keywords: Array<String>,
        minTop: Int = 0,
        maxTop: Int = Int.MAX_VALUE,
        minHeight: Int = 0
    ): List<OcrLine> = lines.filter { l ->
        l.top >= minTop && l.top <= maxTop && l.height >= minHeight &&
            keywords.any { l.text.contains(it) }
    }

    /** 服务销毁时释放 native 资源。 */
    fun close() {
        try {
            client?.close()
        } catch (_: Throwable) {
        }
        client = null
    }
}
