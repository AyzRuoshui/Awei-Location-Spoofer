package com.awei.spoofer.track

import kotlin.math.*

/**
 * 1.1.54 自动路线路线规划：**【跑圈 N 圈】+【收尾走到目标点】**，终点精确落在目标点上。
 *
 * ## 为什么不做"把圈拉到穿过目标点"
 * 1.1.54 首版试过按距离/弧长做高斯 warp，Python 交叉校验实测两种都失败：
 * - 按"顶点到点位距离"加权：目标点落在环线内部时（点在山顶/操场中央，环线绕它一圈），
 *   所有顶点距离相近，高斯只能把整个环等比缩小——110m 半径的环缩到 103m 就停住，
 *   一次也穿不过点位。
 * - 按"弧长"加权能穿过，但把路线拽成 75°~150° 的折返尖角；起终点两点路线更极端（180°）。
 *   瞬时位置虽然连续，但"先冲过去再折回来"的轨迹形态是不符合真实运动的特征。
 *
 * ## 现在的做法
 * 跑圈完全不动（保留原始路网形状，无任何变形），跑够里程后追加一条 Hermite 曲线
 * 平滑走到目标点，**路线末点就是目标点坐标**。引擎 loop=false 时到终点自动
 * terminalHold，位置钉在末点（=目标点），配合 service 侧冻结时间轴，
 * 平均配速不再被"原地等待"拖坏——这正是上一轮提交被"配速不符合最低要求"拦下的根因。
 *
 * ## 与 TrackMath 对齐的两个口径
 * - 回卷周期 = total + gap（`positionAt` 把"末点→首点"闭合段计入里程），
 *   故 lapLen 必须在补环后取 polylineLength，此时 gap≈0、lapLen≈周长。
 * - 补环（out-and-back 回首点）会让 gap≈0，`isLinearRoute` 判定失效，
 *   引擎不会在原点提前 terminalHold。
 */
object RouteWarp {

    private const val EARTH_R = 6371000.0
    /** 首尾距小于该值视为已闭合（米） */
    private const val CLOSE_GAP_M = 5.0
    /** 收尾支路采样点数（Hermite 曲线） */
    private const val SPUR_SAMPLES = 24
    /** 环线长度上限保护：超过视为异常数据（米） */
    private const val MAX_LAP_M = 30000.0

    /** 自动路线规划结果：path 末点 = 目标点坐标 */
    data class Plan(
        val path: List<Pair<Double, Double>>,
        /** 路线总长（米），= 目标里程；引擎跑到这里即到目标点 */
        val totalM: Double,
        /** 跑圈圈数（不含收尾段） */
        val laps: Int,
        /** 收尾支路长度（米）：从最后一个圈点走到目标点 */
        val spurM: Double,
        /** 补环后单圈长度（米） */
        val lapLenM: Double,
        /** 原路线到目标点的最近距离（米），用于日志与失败诊断 */
        val ringMinDistM: Double
    )

    fun haversineM(lat1: Double, lng1: Double, lat2: Double, lng2: Double): Double {
        val dLat = Math.toRadians(lat2 - lat1)
        val dLng = Math.toRadians(lng2 - lng1)
        val a = sin(dLat / 2).pow(2) +
            cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLng / 2).pow(2)
        return 2 * EARTH_R * asin(sqrt(a.coerceAtMost(1.0)))
    }

    private fun dist(a: Pair<Double, Double>, b: Pair<Double, Double>): Double =
        haversineM(a.first, a.second, b.first, b.second)

    /** 折线总长（米） */
    fun polylineLength(route: List<Pair<Double, Double>>): Double {
        var s = 0.0
        for (i in 1 until route.size) s += dist(route[i - 1], route[i])
        return s
    }

    private fun cumDist(route: List<Pair<Double, Double>>): DoubleArray {
        val cum = DoubleArray(route.size)
        for (i in 1 until route.size) cum[i] = cum[i - 1] + dist(route[i - 1], route[i])
        return cum
    }

    /** 首尾 gap（米） */
    fun gapM(route: List<Pair<Double, Double>>): Double =
        if (route.size < 2) 0.0 else dist(route.last(), route.first())

    /**
     * 补成真环：首尾未闭合时自动封闭。
     * 1.1.55 修复：若路线点数 >= 3（手绘或多边形环线）且首尾间距在合理封口跨度内（<= 150m），
     * 直接追加首点首尾相连封闭，严禁原路反向追加（reversed 会在端点形成 180° 绝对掉头，
     * 导致随后的折角门禁误杀所有未贴合的手绘跑道）。
     * 仅当点数 < 3 时才反向追加，后续由 plan 判为折返路线如期拒绝。
     */
    fun ensureClosedLoop(route: List<Pair<Double, Double>>): List<Pair<Double, Double>> {
        if (route.size < 2) return route
        if (gapM(route) <= CLOSE_GAP_M) return route
        if (route.size >= 3 && gapM(route) <= 150.0) {
            return route + listOf(route[0])
        }
        val back = route.subList(0, route.size - 1).reversed().map { Pair(it.first, it.second) }
        return route + back
    }

    /**
     * 到目标点的最近点：返回 (最近距离米, 弧长偏移米, 该处坐标)。
     * 逐段取投影（局部平面近似，几百米内球面误差可忽略）。
     */
    fun nearestOnRoute(
        route: List<Pair<Double, Double>>, ckptLat: Double, ckptLng: Double
    ): Triple<Double, Double, Pair<Double, Double>> {
        if (route.size < 2) return Triple(Double.MAX_VALUE, 0.0, Pair(ckptLat, ckptLng))
        val cum = cumDist(route)
        val latM = 111320.0
        val lngM = 111320.0 * cos(Math.toRadians(ckptLat))
        var bestD = Double.MAX_VALUE
        var bestOff = 0.0
        var bestPt = route[0]
        for (i in 0 until route.size - 1) {
            val a = route[i]
            val b = route[i + 1]
            val ax = (a.second - ckptLng) * lngM
            val ay = (a.first - ckptLat) * latM
            val bx = (b.second - ckptLng) * lngM
            val by = (b.first - ckptLat) * latM
            val dx = bx - ax
            val dy = by - ay
            val seg2 = dx * dx + dy * dy
            val t = if (seg2 < 1e-9) 0.0 else (-(ax * dx + ay * dy) / seg2).coerceIn(0.0, 1.0)
            val d = hypot(ax + dx * t, ay + dy * t)
            if (d < bestD) {
                bestD = d
                bestOff = cum[i] + (cum[i + 1] - cum[i]) * t
                bestPt = Pair(a.first + (b.first - a.first) * t, a.second + (b.second - a.second) * t)
            }
        }
        return Triple(bestD, bestOff, bestPt)
    }

    /** 折线最大转折角（度）：>100° 视为折返型路线（原地掉头，现实中不存在） */
    fun maxTurnDeg(route: List<Pair<Double, Double>>): Double {
        if (route.size < 3) return 0.0
        var worst = 0.0
        val latM = 111320.0
        val lngM = 111320.0 * cos(Math.toRadians(route[0].first))
        for (i in 1 until route.size - 1) {
            val a = route[i - 1]
            val b = route[i]
            val c = route[i + 1]
            val v1x = (b.first - a.first) * latM
            val v1y = (b.second - a.second) * lngM
            val v2x = (c.first - b.first) * latM
            val v2y = (c.second - b.second) * lngM
            val n1 = hypot(v1x, v1y).coerceAtLeast(1e-9)
            val n2 = hypot(v2x, v2y).coerceAtLeast(1e-9)
            val cosv = ((v1x * v2x + v1y * v2y) / (n1 * n2)).coerceIn(-1.0, 1.0)
            worst = max(worst, Math.toDegrees(acos(cosv)))
        }
        return worst
    }

    /** 弧长 s 处的坐标（段内线性插值，与 TrackMath.positionAt 同口径） */    private fun pointAt(
        route: List<Pair<Double, Double>>, cum: DoubleArray, s: Double
    ): Pair<Double, Double> {
        val total = cum.last()
        val d = s.coerceIn(0.0, total)
        var i = 0
        while (i < route.size - 2 && cum[i + 1] < d) i++
        val seg = (cum[i + 1] - cum[i]).coerceAtLeast(1e-6)
        val t = ((d - cum[i]) / seg).coerceIn(0.0, 1.0)
        return Pair(
            route[i].first + (route[i + 1].first - route[i].first) * t,
            route[i].second + (route[i + 1].second - route[i].second) * t
        )
    }

    /** 弧长 s 处的切向单位向量（局部平面 x=东 y=北，用于 Hermite 起始切线） */
    private fun tangentAt(
        route: List<Pair<Double, Double>>, cum: DoubleArray, s: Double
    ): Pair<Double, Double> {
        val total = cum.last()
        val d = s.coerceIn(0.0, total)
        var i = 0
        while (i < route.size - 2 && cum[i + 1] < d) i++
        val a = route[i]
        val b = route[i + 1]
        // 段退化时向前/向后找第一个不重合的点
        var j = i + 1
        while (j < route.size && dist(a, route[j]) < 0.05) j++
        val e = if (j < route.size) route[j] else b
        val x = (e.second - a.second) * cos(Math.toRadians(a.first))
        val y = e.first - a.first
        val n = hypot(x, y)
        return if (n < 1e-9) Pair(0.0, 1.0) else Pair(x / n, y / n)
    }

    /**
     * 从 ring 上 s0 处平滑走到目标点的 Hermite 三次曲线。
     * 起始切线沿用环线切线（C1 连续，接缝不出现折角），到达端切线取
     * "从起点指向目标点"的方向（末段近乎直线走近，符合人走到点位的动作）。
     */
    private fun buildSpur(
        route: List<Pair<Double, Double>>, cum: DoubleArray, s0: Double,
        ckptLat: Double, ckptLng: Double
    ): List<Pair<Double, Double>> {
        val p0 = pointAt(route, cum, s0)
        val p1 = Pair(ckptLat, ckptLng)
        val chord = dist(p0, p1)
        if (chord < 0.5) return listOf(p1) // 已在点位上

        val latM = 111320.0
        val lngM = 111320.0 * cos(Math.toRadians(ckptLat))
        // 转局部平面：x=东(米) y=北(米)
        val x0 = 0.0
        val y0 = 0.0
        val x1 = (p1.second - p0.second) * lngM
        val y1 = (p1.first - p0.first) * latM

        val (tx, ty) = tangentAt(route, cum, s0)
        // 切线模长取弦长的 0.55 倍：太小贴合环线后急转，太大冲过点位再拐回
        val m0 = chord * 0.55
        val dx0 = tx * m0
        val dy0 = ty * m0
        // 末切线：指向点位方向，模长 0.35 弦长（末段平缓落下，不冲过头）
        val ux = x1 / chord
        val uy = y1 / chord
        val m1 = chord * 0.35
        val dx1 = ux * m1
        val dy1 = uy * m1

        val out = ArrayList<Pair<Double, Double>>(SPUR_SAMPLES)
        for (k in 1..SPUR_SAMPLES) {
            val t = k.toDouble() / SPUR_SAMPLES
            val t2 = t * t
            val t3 = t2 * t
            val h00 = 2 * t3 - 3 * t2 + 1
            val h10 = t3 - 2 * t2 + t
            val h01 = -2 * t3 + 3 * t2
            val h11 = t3 - t2
            val x = h00 * x0 + h10 * dx0 + h01 * x1 + h11 * dx1
            val y = h00 * y0 + h10 * dy0 + h01 * y1 + h11 * dy1
            out.add(Pair(p0.first + y / latM, p0.second + x / lngM))
        }
        // 末端强制对齐目标点（消除浮点误差，保证末点严格落在点位上）
        out[out.size - 1] = p1
        return out
    }

    /**
     * 规划自动路线路线。
     *
     * @param base 原始路线（手绘或起终点），会自动补成真环
     * @param minTotalM 最小总里程（达成目标下限，含收尾支路）
     * @return null = 无法规划（路线过短/异常），调用方按拒绝处理
     */
    fun plan(
        base: List<Pair<Double, Double>>,
        ckptLat: Double, ckptLng: Double,
        minTotalM: Double
    ): Plan? {
        if (base.size < 2) return null
        val ring = ensureClosedLoop(base)
        if (ring.size < 3) return null

        val lapLen = polylineLength(ring)
        if (lapLen < 50.0 || lapLen > MAX_LAP_M) return null
        // 折返型环线（起终点两点、或路线本身在一条直线上来回）绕圈时必然出现
        // 接近 180° 的掉头——现实中不存在这种跑步动作，是不符合真实运动的强特征。
        // 直接拒绝，让用户去生成真正的环线。手绘多边形局部抖动内角可能达到 120°~130°，
        // 这里阈值定为 150.0°，只拦截真正的 180° 原地掉头，杜绝误杀正常手绘环线。
        if (maxTurnDeg(ring) > 150.0) return null

        val cum = cumDist(ring)
        val (minDist, s0, _) = nearestOnRoute(ring, ckptLat, ckptLng)
        if (minDist == Double.MAX_VALUE) return null

        // 收尾支路先建出来（长度参与里程预算）
        val spur = buildSpur(ring, cum, s0, ckptLat, ckptLng)
        val spurM = polylineLength(listOf(pointAt(ring, cum, s0)) + spur)

        // 圈数：跑完 N 整圈 + 走到 s0 处的前缀 + 支路，总里程 ≥ 达成目标下限。
        // 前缀长度就是 s0（从圈起点跑到离目标点最近的位置）
        var laps = 0
        var total = s0 + spurM
        while (total < minTotalM && laps < 200) {
            laps++
            total += lapLen
        }
        if (laps >= 200) return null

        // 组装：N 整圈（每圈去掉重复的末点） + 最后半圈前缀 + 支路
        val body = ring.dropLast(1) // 去掉与首点重复的末点，变成纯周期序列
        if (body.size < 2) return null
        val path = ArrayList<Pair<Double, Double>>(body.size * laps + SPUR_SAMPLES + 8)
        // 起点
        path.add(body[0])
        for (l in 0 until laps) {
            for (i in 1 until body.size) path.add(body[i])
            path.add(body[0]) // 回到圈起点，完成这一圈
        }
        // 最后前缀：从圈起点沿 ring 走到 s0
        for (i in 1 until ring.size) {
            if (cum[i] > s0) break
            path.add(ring[i])
        }
        // 支路（首点与当前末点重复则跳过）
        val lastBefore = path.last()
        val spurStart = pointAt(ring, cum, s0)
        if (dist(lastBefore, spurStart) > 0.3) path.add(spurStart)
        for (p in spur) {
            if (dist(path.last(), p) > 0.05) path.add(p)
        }
        // 末点必为目标点
        if (dist(path.last(), Pair(ckptLat, ckptLng)) > 0.05) path.add(Pair(ckptLat, ckptLng))

        val realTotal = polylineLength(path)
        if (realTotal < minTotalM * 0.98) return null

        return Plan(
            path = path,
            totalM = realTotal,
            laps = laps,
            spurM = spurM,
            lapLenM = lapLen,
            ringMinDistM = minDist
        )
    }
}
