package com.awei.spoofer.engine.rec

import android.content.Context
import android.location.Location
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import com.awei.spoofer.data.MockConfig
import com.awei.spoofer.data.Prefs
import com.awei.spoofer.data.SpLogger
import com.awei.spoofer.track.ReplayData
import com.awei.spoofer.track.TrackMath
import java.io.File

/**
 * 回放驱动器（1.1.43 路线B）：App 侧系统级 mock 注入的换源驱动。
 * 与 TrackEngine 平行的轨迹来源——不发合成轨迹，而是把 [ReplayData] 的真人录制
 * GPS 流按 warp 因子圈回放，经 onPoint 回调送 MockLocationEngine 注入；
 * Hook 进程侧由 HookState.current() 的 replay 分支消费同一份基线（经 Provider 取流），
 * 两进程时间锚同为 HookConfigStore.startAt、hold 状态同读 Prefs——两边严格同步。
 *
 * 时间线：elapsed = TrackMath.elapsedMs（hold 感知），warped = elapsed × factor；
 * 达到目标里程后冻结在目标点继续注入（terminalHold 语义，与路线模式到终点一致）。
 */
class ReplayDriver(private val context: Context) {

    var onPoint: ((Location) -> Unit)? = null
    var onTargetReached: (() -> Unit)? = null

    @Volatile var currentDistM: Double = 0.0
        private set

    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null
    @Volatile private var running = false
    private var cfg: MockConfig? = null
    private var rd: ReplayData? = null
    private var startAtMs = 0L
    @Volatile private var targetReached = false

    private var routePts: List<TrackMath.Pt>? = null

    fun start(cfg: MockConfig, startAtMs: Long) {
        stop()
        this.cfg = cfg
        this.startAtMs = startAtMs
        this.routePts = if (cfg.replayRoute.size >= 2) TrackMath.densify(cfg.replayRoute) else null
        targetReached = false
        running = true
        handlerThread = HandlerThread("awei-replay").also { it.start() }
        handler = Handler(handlerThread!!.looper)
        // 1.1.48：基线解析（实测 ~3s）移到本驱动线程——此前在服务主线程同步解析，
        // 「启动回放」点击后 App 整个冻 3 秒（有 ANR 风险）
        handler?.post {
            if (!running) return@post
            val file = File(com.awei.spoofer.util.RecUploader.recordsDir(context), cfg.replayFile)
            if (!file.isFile) {
                SpLogger.e(TAG, "回放基线加载失败: ${cfg.replayFile}（records 目录无此文件，先到设置页「运动回放→选择基线」）")
                running = false
                return@post
            }
            val err = StringBuilder()
            val data = ReplayData.load(file.inputStream(), err)
            if (data == null || !running) {
                if (data == null) {
                    SpLogger.e(TAG, "回放基线加载失败: ${cfg.replayFile}（${if (err.isEmpty()) "未知原因" else err}）")
                    running = false
                }
                return@post
            }
            rd = data
            SpLogger.i(TAG, "回放启动 基线=${cfg.replayFile}(${data.device}) 单圈=%.0fm/%.0fs ×%.2f 目标=%.0fm 几何=%s".format(
                data.lapDistM, data.lapDurSec, cfg.replayFactor, cfg.replayTargetM,
                if (routePts != null) "画线路径${routePts!!.size}点" else "纯圈循环"))
            handler?.post(tick)
        }
    }

    private val tick = object : Runnable {
        override fun run() {
            if (!running) return
            val c = cfg ?: return
            val r = rd ?: return
            try {
                val elapsedMs = TrackMath.elapsedMs(
                    System.currentTimeMillis(), startAtMs, Prefs.holdAtMs, Prefs.holdAccumMs
                ).coerceAtLeast(0.0)
                var warped = elapsedMs / 1000.0 * c.replayFactor
                val dist = r.distanceAt(warped)
                // 冻结条件：目标里程，或线性画线路径走到头（比目标短时以路径终点为准）
                val linearTotal = routePts?.takeIf { !c.loopRoute }?.last()?.cumDistM
                val capM = if (linearTotal != null) minOf(c.replayTargetM, linearTotal) else c.replayTargetM
                currentDistM = minOf(dist, capM)
                if (dist >= capM) {
                    if (!targetReached) {
                        targetReached = true
                        SpLogger.i(TAG, "回放冻结点 %.0fm 达成，原地保持".format(capM))
                        onTargetReached?.invoke()
                    }
                    warped = r.timeAtDistance(capM)
                }
                val frozen = targetReached || Prefs.holdAtMs > 0
                val s = r.resolvePos(routePts, c.loopRoute, warped, frozen)
                val speedMps = if (frozen) 0f else s.speedMps.toFloat()
                // 1.1.51：手绘路线在高德底图上是 GCJ-02 视觉坐标，系统级 Mock (TestProvider) 注入前需反算 WGS-84
                val (wLat, wLng) = if (routePts != null && c.gcjSource) {
                    com.awei.spoofer.track.CoordUtil.gcjToWgs(s.lat, s.lng)
                } else {
                    Pair(s.lat, s.lng)
                }
                val loc = Location("gps").apply {
                    latitude = wLat
                    longitude = wLng
                    altitude = s.altitude
                    speed = speedMps
                    bearing = s.bearing.toFloat()
                    accuracy = s.accuracy
                    time = System.currentTimeMillis()
                    elapsedRealtimeNanos = SystemClock.elapsedRealtimeNanos()
                }
                Prefs.updateCurrent(s.lat, s.lng, speedMps * 3.6f)
                onPoint?.invoke(loc)
            } catch (t: Throwable) {
                SpLogger.e(TAG, "回放 tick 异常: ${t.javaClass.simpleName}: ${t.message}")
            }
            handler?.postDelayed(this, 500L)
        }
    }

    fun stop() {
        running = false
        handler?.removeCallbacksAndMessages(null)
        handlerThread?.quitSafely()
        handler = null
        handlerThread = null
    }

    private companion object {
        const val TAG = "Replay"
    }
}
