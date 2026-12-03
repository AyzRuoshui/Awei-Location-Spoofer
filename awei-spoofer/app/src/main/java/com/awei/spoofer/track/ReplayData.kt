package com.awei.spoofer.track

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.util.zip.GZIPInputStream

/**
 * 真数据回放（1.1.43 路线B）：解析 1.1.42 运动录制产物 runrec_*.jsonl.gz，提供圈回放采样。
 * App 进程（ReplayDriver→系统级 mock 注入）与 Hook 进程（HookState→Location/SensorHook）
 * 共用本类：各自实例化，Hook 侧经 SpooferProvider openFile(replay_baseline?name=) 取流。
 *
 * 设计要点（Python 原型 _tmp\rec\proto_replay.py 已真数据验证）：
 * - 单一时间轴：GPS 与传感器共享录制跨度，按 warp 因子整体缩放——步态与位置天然同步；
 * - 圈回放：warped 对圈时长取模；累计里程 = 圈数×单圈净里程 + 圈内里程；
 * - 接缝预弯：加载时把圈尾 SEAM_N 个 fix 渐变弯向圈首（跨圈零瞬移）；
 * - GPS 重复时间戳（真机 2Hz 采样/1Hz 量化的原生行为）原样保留，采样用"≤t 的最近 fix"步进；
 * - 传感器游标：pollSensors(uptoSec) 增量吐窗内样本，检测到时间回卷（跨圈）先复位游标。
 */
class ReplayData private constructor(
    private val t: DoubleArray,        // 圈内相对秒（首 fix=0）
    private val la: DoubleArray,
    private val lo: DoubleArray,
    private val brg: DoubleArray,
    private val sp: FloatArray,
    private val acc: FloatArray,
    private val alt: DoubleArray,
    private val cum: DoubleArray,      // 圈内累计里程 m（接缝弯曲后）
    val lapDurSec: Double,
    val lapDistM: Double,
    private val sensors: Map<Int, SensorTrack>,
    val device: String,
) {

    class SensorTrack(val t: DoubleArray, val x: FloatArray, val y: FloatArray, val z: FloatArray)

    class GpsSample(
        val lat: Double, val lng: Double, val bearing: Double,
        val speedMps: Double, val accuracy: Float, val altitude: Double,
    )

    /** ≤f 的最近 fix 下标（t 严格升序除外可能存在 0 间隔重复，步进采样天然兼容） */
    private fun idxAt(f: Double): Int {
        var lo = 0
        var hi = t.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (t[mid] <= f) lo = mid else hi = mid - 1
        }
        return lo
    }

    fun sampleAt(warpedSec: Double): GpsSample {
        val f = ((warpedSec % lapDurSec) + lapDurSec) % lapDurSec
        val i = idxAt(f)
        return GpsSample(la[i], lo[i], brg[i], sp[i].toDouble(), acc[i], alt[i])
    }

    /**
     * 回放位置解析（1.1.44 几何×动力学解耦核心）：
     * - route 为空 = 纯圈回放（实录几何，操场圈循环）；
     * - route 非空（densify 后）= 沿画线/目标点路径按实录速度曲线推进——
     *   progress = 实录累计里程（基线每循环一圈即在路径上推进 lapDistM 米），
     *   走/跑步段的推进速度就是实录里那段的真实速度；loop=false 到路径终点冻结。
     * 朝向：画线模式取路径切线（实录朝向属于操场圈）；速度/精度/海拔恒取实录。
     * zeroSpeed=true（目标达成/路径到头/暂停）时速度归零。
     */
    fun resolvePos(route: List<TrackMath.Pt>?, loop: Boolean, warpedSec: Double, zeroSpeed: Boolean): GpsSample {
        val s = sampleAt(warpedSec)
        if (route == null || route.size < 2) {
            return if (zeroSpeed) GpsSample(s.lat, s.lng, s.bearing, 0.0, s.accuracy, s.altitude) else s
        }
        val total = route.last().cumDistM
        val effectiveLoop = loop && !TrackMath.isLinearRoute(route)
        val progress = distanceAt(warpedSec)
        val spd = if (zeroSpeed) 0.0 else s.speedMps
        if (!effectiveLoop && progress >= total) {
            val p = TrackMath.positionAt(route, total, false)
                ?: return GpsSample(s.lat, s.lng, s.bearing, 0.0, s.accuracy, s.altitude)
            return GpsSample(p.first, p.second, p.third, 0.0, s.accuracy, s.altitude)
        }
        val d = if (effectiveLoop) progress else progress.coerceAtMost(total)
        val p = TrackMath.positionAt(route, d, effectiveLoop)
            ?: return GpsSample(s.lat, s.lng, s.bearing, spd, s.accuracy, s.altitude)
        return GpsSample(p.first, p.second, p.third, spd, s.accuracy, s.altitude)
    }

    /** 圈回放累计里程（米）——SensorHook 步数与"满目标里程停"的唯一真理源投影 */
    fun distanceAt(warpedSec: Double): Double {
        if (warpedSec <= 0.0) return 0.0
        val laps = (warpedSec / lapDurSec).toInt()
        val f = warpedSec - laps * lapDurSec
        return laps * lapDistM + cum[idxAt(f)]
    }

    /** 里程→时间反查（目标里程截断用；线性扫描，仅在到达目标后的冻结分支调用） */
    fun timeAtDistance(targetM: Double): Double {
        if (targetM <= 0.0) return 0.0
        var laps = (targetM / lapDistM).toInt()
        var rem = targetM - laps * lapDistM
        if (rem <= 0.0 && laps > 0) { laps -= 1; rem = lapDistM }
        for (i in t.indices) {
            if (cum[i] >= rem) return laps * lapDurSec + t[i]
        }
        return laps * lapDurSec
    }

    /** 无状态取"≤warped 的最近样本"（SensorHook 代理覆写硬件事件用，不动游标） */
    fun latestSensor(type: Int, warpedSec: Double): FloatArray? {
        val tr = sensors[type] ?: return null
        val f = ((warpedSec % lapDurSec) + lapDurSec) % lapDurSec
        var lo = 0
        var hi = tr.t.size - 1
        while (lo < hi) {
            val mid = (lo + hi + 1) ushr 1
            if (tr.t[mid] <= f) lo = mid else hi = mid - 1
        }
        return floatArrayOf(tr.x[lo], tr.y[lo], tr.z[lo])
    }

    /**
     * 增量吐 (上次, upto] 窗内样本（SensorHook 泵逐样本回放用）。
     * upto < 上次 = 跨圈回卷 → 游标复位到 0 重放本圈窗。仅支持类型 1/2/4/9/10。
     *
     * 1.1.88 修复跨圈永久断流（原实现 `uptoSec < lastPollUpto` 永远不成立）：
     * 只有 uptoSec 单调递增才可能回卷，因此改为**检测圈内相位 f 回卷**（f < 上次的 f）
     * 与 `uptoSec` 回卷双条件。这两个条件任一成立都说明进入了新一圈，游标必须复位；
     * 否则第一圈跑完游标停在轨道尾，此后 `tr.t[cur] <= f` 永不成立，传感器波形
     * 整段消失（步频/加速度全归零 = 最典型的"假跑步"检测向量）。
     *
     * 同时把"窗尾贴圈尾就复位"的判据从 `f >= tr.t.last()` 改成 `cur >= tr.t.size`
     * ——原判据要求圈内相位越过轨道最后一个样本时间，而当轨道末样本被裁剪到
     * `lapDurSec` 边界外（见 load()）时该条件可能永远不满足，同样导致断流。
     */
    @Synchronized
    fun pollSensors(uptoSec: Double): Map<Int, List<FloatArray>> {
        val f = ((uptoSec % lapDurSec) + lapDurSec) % lapDurSec
        // 圈内相位回卷（f 变小）或外部时间回卷：两者都代表进入新一圈，游标必须复位
        if (uptoSec < lastPollUpto || f < lastPollPhase) sensorCursors.clear()
        lastPollUpto = uptoSec
        lastPollPhase = f
        val out = HashMap<Int, List<FloatArray>>()
        for ((ty, tr) in sensors) {
            var cur = sensorCursors.getOrDefault(ty, 0)
            val list = ArrayList<FloatArray>(8)
            while (cur < tr.t.size && tr.t[cur] <= f) {
                list.add(floatArrayOf(tr.x[cur], tr.y[cur], tr.z[cur]))
                cur++
            }
            // 整圈吐尽：下一圈从 0 起（不再依赖 f 与末样本时间的比较）
            if (cur >= tr.t.size) cur = 0
            sensorCursors[ty] = cur
            if (list.isNotEmpty()) out[ty] = list
        }
        return out
    }

    private var sensorCursors = HashMap<Int, Int>()
    private var lastPollUpto = -1.0
    private var lastPollPhase = -1.0

    companion object {
        const val SEAM_N = 30
        private const val R_EARTH = 6371000.0

        /**
         * 解析 runrec gz 流；GPS 不足 10 帧视为无效返 null。
         * err 非空时回填失败原因（ReplayDriver/HookState 落日志用）。
         * 行分发按首键 "k" 的取值匹配（录制端每行都是 {"k":"g"/"s"/"hdr"/"end",...}，
         * 1.1.46 及以前按 l[2] 判 'g'/'s'/'h' 永不命中 → 基线永远解析失败）。
         */
        fun load(input: InputStream, err: StringBuilder? = null): ReplayData? {
            return try {
            val gpsT = ArrayList<Double>(); val gpsLa = ArrayList<Double>(); val gpsLo = ArrayList<Double>()
            val gpsBrg = ArrayList<Double>(); val gpsSp = ArrayList<Double>(); val gpsAc = ArrayList<Double>(); val gpsAl = ArrayList<Double>()
            val sT = HashMap<Int, ArrayList<Double>>(); val sX = HashMap<Int, ArrayList<Float>>()
            val sY = HashMap<Int, ArrayList<Float>>(); val sZ = HashMap<Int, ArrayList<Float>>()
            var device = "?"
            BufferedReader(InputStreamReader(GZIPInputStream(input), Charsets.UTF_8)).use { br ->
                var line: String?
                while (br.readLine().also { line = it } != null) {
                    val l = line ?: continue
                    when {
                        l.length < 9 -> {}
                        l.contains("\"k\":\"hdr\"") -> { // {"k":"hdr","dev":...}
                            val di = l.indexOf("\"dev\":\"")
                            if (di >= 0) {
                                val ds = di + 7
                                val de = l.indexOf('"', ds)
                                if (de > ds) device = l.substring(ds, de)
                            }
                        }
                        l.contains("\"k\":\"g\"") && l.contains("\"p\":\"gps\"") -> {
                            gpsT.add(num(l, "\"t\":", 20.0)); gpsLa.add(num(l, "\"la\":", 0.0))
                            gpsLo.add(num(l, "\"lo\":", 0.0)); gpsBrg.add(num(l, "\"br\":", 0.0))
                            gpsSp.add(num(l, "\"sp\":", 0.0)); gpsAc.add(num(l, "\"ac\":", 10.0))
                            gpsAl.add(num(l, "\"al\":", 0.0))
                        }
                        l.contains("\"k\":\"s\"") -> {
                            val ty = num(l, "\"ty\":", -1.0).toInt()
                            val vi = l.indexOf("\"v\":[")
                            if (ty in intArrayOf(1, 2, 4, 9, 10) && vi >= 0) {
                                // 游标式解析三元数组（原文是全精度数字，不能靠 toString 反查）
                                var j = vi + 5
                                val vals = DoubleArray(3)
                                var k = 0
                                while (k < 3) {
                                    val start = j
                                    while (j < l.length && (l[j].isDigit() || l[j] == '.' || l[j] == '-' || l[j] == '+' || l[j] == 'e' || l[j] == 'E')) j++
                                    vals[k] = l.substring(start, j).toDoubleOrNull() ?: 0.0
                                    if (j < l.length && l[j] == ',') j++
                                    k++
                                }
                                val tt = sT.getOrPut(ty) { ArrayList() }
                                val xx = sX.getOrPut(ty) { ArrayList() }
                                val yy = sY.getOrPut(ty) { ArrayList() }
                                val zz = sZ.getOrPut(ty) { ArrayList() }
                                tt.add(num(l, "\"t\":", 0.0))
                                xx.add(vals[0].toFloat()); yy.add(vals[1].toFloat()); zz.add(vals[2].toFloat())
                            }
                        }
                    }
                }
            }
            if (gpsT.size < 10) {
                err?.append("GPS帧不足(${gpsT.size})")
                return null
            }
            // 1.1.129：裁去录制头尾的静止/减速停步帧（避免跨圈接缝强拽拉伸后出现“GPS speed=0~1km/h 但坐标与步数 14km/h 狂飙”）
            var trimStart = 0
            while (trimStart < gpsSp.size - 60 && gpsSp[trimStart] < 2.2) trimStart++
            var trimEnd = gpsSp.size - 1
            while (trimEnd > trimStart + 59 && gpsSp[trimEnd] < 2.5) trimEnd--
            if (trimStart > 0 || trimEnd < gpsSp.size - 1) {
                fun <T> sliceList(src: MutableList<T>) {
                    val sub = src.subList(trimStart, trimEnd + 1).toList()
                    src.clear()
                    src.addAll(sub)
                }
                sliceList(gpsT); sliceList(gpsLa); sliceList(gpsLo)
                sliceList(gpsBrg); sliceList(gpsSp); sliceList(gpsAc); sliceList(gpsAl)
            }

            val t0 = gpsT.first()
            val tArr = DoubleArray(gpsT.size) { (gpsT[it] - t0) / 1e9 }
            val laA = gpsLa.toDoubleArray(); val loA = gpsLo.toDoubleArray()
            val brgA = gpsBrg.toDoubleArray()
            val spA = FloatArray(gpsSp.size) { gpsSp[it].toFloat() }
            val acA = FloatArray(gpsAc.size) { gpsAc[it].toFloat() }
            val alA = gpsAl.toDoubleArray()

            // 接缝预弯：圈尾 SEAM_N 个 fix 的经纬、海拔、精度同步渐变弯向圈首，并重算速度与航向保证物理自洽
            val n = minOf(SEAM_N, tArr.size - 1)
            val mLat = 111320.0
            val mLng = 111320.0 * Math.cos(Math.toRadians(laA.first()))
            val dxM = (laA.first() - laA.last()) * mLat
            val dyM = (loA.first() - loA.last()) * mLng
            val dAlt = alA.first() - alA.last()
            val dAcc = acA.first() - acA.last()
            for (j in 0 until n) {
                val w = j.toDouble() / (n - 1).coerceAtLeast(1)
                val i = tArr.size - n + j
                laA[i] += dxM / mLat * w
                loA[i] += dyM / mLng * w
                alA[i] += dAlt * w
                acA[i] = (acA[i] + dAcc * w).toFloat().coerceAtLeast(3.0f)
            }
            for (j in 0 until n) {
                val i = tArr.size - n + j
                if (i > 0) {
                    val dt = (tArr[i] - tArr[i - 1]).coerceAtLeast(0.2)
                    val segM = havM(laA[i - 1], loA[i - 1], laA[i], loA[i])
                    spA[i] = (segM / dt).coerceIn(1.8, 5.2).toFloat()
                    if (segM > 0.2) {
                        val dLon = Math.toRadians(loA[i] - loA[i - 1])
                        val p1 = Math.toRadians(laA[i - 1]); val p2 = Math.toRadians(laA[i])
                        val y = Math.sin(dLon) * Math.cos(p2)
                        val x = Math.cos(p1) * Math.sin(p2) - Math.sin(p1) * Math.cos(p2) * Math.cos(dLon)
                        brgA[i] = ((Math.toDegrees(Math.atan2(y, x)) + 360.0) % 360.0)
                    }
                }
            }
            val cumArr = DoubleArray(tArr.size)
            for (i in 1 until tArr.size) {
                cumArr[i] = cumArr[i - 1] + havM(laA[i - 1], loA[i - 1], laA[i], loA[i])
            }
            val smap = HashMap<Int, SensorTrack>()
            val take = tArr.last() // 单圈时长（GPS 首尾跨度），传感器轴按它归一化
            for ((ty, tt) in sT) {
                val xx = sX[ty]!!; val yy = sY[ty]!!; val zz = sZ[ty]!!
                // 1.1.88：传感器时间轴归一化到 [0, lap)。录制跨度通常比 GPS 首尾各多出
                // 一两秒（实测 ty=1 从 -2.37s 到 310.44s，而 lap=310.02s），旧实现原样保留：
                //  - t<0 的样本永远吐不出来（圈内相位 f 恒 ≥0），白占数组；
                //  - t≥lap 的样本同样永远吐不出来，圈尾波形整段缺失（加速度/陀螺仪空洞）。
                // 现丢弃 t<0 的启动前样本，把 t≥lap 的折回圈首，并重排保证时间升序
                //（latestSensor 的二分查找依赖升序）。
                val keepT = ArrayList<Double>(tt.size)
                val keepX = ArrayList<Float>(xx.size)
                val keepY = ArrayList<Float>(yy.size)
                val keepZ = ArrayList<Float>(zz.size)
                for (i in tt.indices) {
                    var s = (tt[i] - t0) / 1e9
                    if (s < 0.0) continue
                    // 仅允许圈尾 0.5s 采样对齐误差折回；已裁掉的末尾停步静止期波形直接丢弃，勿污染圈首跑步段
                    if (s >= take + 0.5) continue
                    if (s >= take) s -= take
                    if (s < 0.0 || s >= take) continue
                    keepT.add(s); keepX.add(xx[i]); keepY.add(yy[i]); keepZ.add(zz[i])
                }
                if (keepT.size < 2) continue
                val order = keepT.indices.sortedBy { keepT[it] }
                smap[ty] = SensorTrack(
                    DoubleArray(order.size) { keepT[order[it]] },
                    FloatArray(order.size) { keepX[order[it]] },
                    FloatArray(order.size) { keepY[order[it]] },
                    FloatArray(order.size) { keepZ[order[it]] },
                )
            }
            ReplayData(
                tArr, laA, loA, brgA, spA,
                acA, alA, cumArr,
                tArr.last(), cumArr.last(), smap, device,
            )
            } catch (t: Throwable) {
                err?.append(t.javaClass.simpleName)?.append(": ")?.append(t.message)
                null
            }
        }

        private fun havM(a1: Double, o1: Double, a2: Double, o2: Double): Double {
            val p1 = Math.toRadians(a1); val p2 = Math.toRadians(a2)
            val x = Math.sin((p2 - p1) / 2).let { it * it } +
                Math.cos(p1) * Math.cos(p2) * Math.sin(Math.toRadians(o2 - o1) / 2).let { it * it }
            return 2 * R_EARTH * Math.asin(Math.sqrt(x))
        }

        /** 从 key 后取数值（到非数字字符止）——行格式自产自销，不走 org.json（260k 行解析提速） */
        private fun num(l: String, key: String, def: Double): Double {
            val i = l.indexOf(key)
            if (i < 0) return def
            var j = i + key.length
            val start = j
            while (j < l.length && (l[j].isDigit() || l[j] == '.' || l[j] == '-' || l[j] == '+' || l[j] == 'e' || l[j] == 'E')) j++
            return l.substring(start, j).toDoubleOrNull() ?: def
        }
    }
}
