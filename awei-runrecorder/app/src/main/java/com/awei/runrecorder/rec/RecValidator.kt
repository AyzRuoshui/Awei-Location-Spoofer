package com.awei.runrecorder.rec

import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.util.zip.GZIPInputStream

/**
 * 录制文件校验器（自满血版 awei-spoofer ReplayData.load() 剥离的自包含移植）：
 * 与回放引擎**同源解析逻辑**——本 app 录完当场跑一遍 load()，能解析出基线
 * （GPS ≥10 帧 + 传感器轨道）即证明该文件放入满血版 assets/baseline/ 或
 * records/ 后可直接被回放引擎消费，杜绝"录了 5 公里才发现格式有问题"。
 *
 * 与满血版 ReplayData 的差异（仅剥离适配，解析算法零改动）：
 * - 删除回放期专用 API（sampleAt/resolvePos/pollSensors 游标等），只保留
 *   load() 解析与统计口径；
 * - 原依赖 TrackMath.Pt/isLinearRoute 改为内联小函数（校验器不做路径回放，
 *   无需拖入整个轨迹引擎）。
 *
 * 校验统计（header 里逐项给出，用于判断"数据量是否足够"）：
 * - GPS 帧：回放引擎要求 ≥10，建议 ≥300（5 分钟 2Hz 采样）；
 * - 传感器：ACCEL/GYRO/GRAVITY/LIN_ACC 建议 50Hz、MAG 10Hz、STEP_COUNTER 1Hz；
 * - 里程与时长：够一次完整基线（建议 ≥2km / ≥5min）。
 */
object RecValidator {

    /** 一份录制文件的解析统计（全部字段来自与回放同源的解析路径） */
    data class Stats(
        val device: String,
        val gpsFrames: Int,
        val lapDurSec: Double,          // GPS 首尾跨度（回放的单圈时长口径）
        val lapDistM: Double,           // 接缝处理后的圈内累计里程（回放的单圈里程口径）
        val avgSpeedKmh: Double,        // 圈内平均速度（里程/时长）
        val sensorTypes: Map<Int, Int>, // ty → 样本数
        val sensorHz: Map<Int, Double>, // ty → 实测频率（样本数/时长）
        val errors: String,
        val warnings: List<String> = emptyList(),  // P2（2026-12-03）：低频/缺轨提示（不判失败）
    )

    /** null = 解析失败（格式/帧数问题），err 回填原因 */
    fun analyze(input: InputStream, err: StringBuilder? = null): Stats? {
        val rd = load(input, err) ?: return null
        val dur = rd.lapDurSec
        val hz = HashMap<Int, Double>()
        for ((ty, tr) in rd.sensors) hz[ty] = if (dur > 0) tr.t.size / dur else 0.0
        // P2（2026-12-03）：传感器低频/缺轨提示——校验通过≠数据质量合格。
        // 频率严重不足（如 50Hz 只录到 5Hz）不影响解析判定，但回放效果会差，
        // 在 UI 以 ⚠ 提示。Android Sensor 常量：1=ACCEL 2=MAG 4=GYRO 9=GRAVITY
        // 10=LIN_ACC 18=STEP_DETECTOR 19=STEP_COUNTER
        val warns = ArrayList<String>()
        val minHz = mapOf(1 to 20.0, 4 to 20.0, 9 to 20.0, 10 to 20.0, 2 to 5.0)
        for ((ty, min) in minHz) {
            val actual = hz[ty] ?: 0.0
            if (actual < min) {
                warns.add("传感器 ty=$ty 频率不足：%.1fHz < 建议 %.0fHz".format(actual, min))
            }
        }
        if (!rd.sensors.containsKey(18) && !rd.sensors.containsKey(19)) {
            warns.add("未录到计步传感器轨道（STEP_DETECTOR/STEP_COUNTER 均缺失）")
        }
        return Stats(
            device = rd.device,
            gpsFrames = rd.t.size,
            lapDurSec = dur,
            lapDistM = rd.lapDistM,
            avgSpeedKmh = if (dur > 0) rd.lapDistM / dur * 3.6 else 0.0,
            sensorTypes = rd.sensors.mapValues { it.value.t.size },
            sensorHz = hz,
            errors = "",
            warnings = warns,
        )
    }

    // ===== 以下为满血版 ReplayData.load() 的同源移植（解析算法零改动）=====

    private class SensorTrack(val t: DoubleArray, val x: FloatArray, val y: FloatArray, val z: FloatArray)

    private class Loaded(
        val t: DoubleArray, val la: DoubleArray, val lo: DoubleArray,
        val brg: DoubleArray, val sp: FloatArray, val ac: FloatArray, val alt: DoubleArray,
        val cum: DoubleArray, val lapDurSec: Double, val lapDistM: Double,
        val sensors: Map<Int, SensorTrack>, val device: String,
    )

    private const val SEAM_N = 30
    private const val R_EARTH = 6371000.0

    private fun load(input: InputStream, err: StringBuilder? = null): Loaded? {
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
                        l.contains("\"k\":\"hdr\"") -> {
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
            // 裁去录制头尾的静止/减速停步帧（与回放引擎同口径）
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

            // 接缝预弯：圈尾 SEAM_N 个 fix 的经纬、海拔、精度同步渐变弯向圈首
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
            val take = tArr.last()
            for ((ty, tt) in sT) {
                val xx = sX[ty]!!; val yy = sY[ty]!!; val zz = sZ[ty]!!
                // 传感器时间轴归一化到 [0, lap)（与回放引擎同口径）
                val keepT = ArrayList<Double>(tt.size)
                val keepX = ArrayList<Float>(xx.size)
                val keepY = ArrayList<Float>(yy.size)
                val keepZ = ArrayList<Float>(zz.size)
                for (i in tt.indices) {
                    var s = (tt[i] - t0) / 1e9
                    if (s < 0.0) continue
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
            Loaded(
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

    /** 从 key 后取数值（到非数字字符止）——行格式自产自销，不走 org.json（大文件解析提速） */
    private fun num(l: String, key: String, def: Double): Double {
        val i = l.indexOf(key)
        if (i < 0) return def
        var j = i + key.length
        val start = j
        while (j < l.length && (l[j].isDigit() || l[j] == '.' || l[j] == '-' || l[j] == '+' || l[j] == 'e' || l[j] == 'E')) j++
        return l.substring(start, j).toDoubleOrNull() ?: def
    }
}
