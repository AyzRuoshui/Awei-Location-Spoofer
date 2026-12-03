package com.awei.spoofer.track

import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * GCJ-02（火星坐标）↔ WGS-84（GPS 物理坐标）转换。
 *
 * 高德/腾讯地图及其 SDK 使用 GCJ-02：SDK 拿到 GPS(WGS-84) 位置后会自动加偏显示。
 * 本 App 在高德瓦片上选点存的坐标是"视觉值"（即 GCJ-02 编码），若不转换直接注入，
 * SDK 会把它当 WGS-84 再加一次偏 → 显示位置偏离选点 300-500 米
 *（"既不是实际位置也不是模拟位置"的根因）。
 *
 * 因此约定：内部存储/配置/绘制统一用"视觉坐标"（跟随地图源：高德=GCJ-02，ArcGIS/OSM=WGS-84），
 * 注入前统一反算回 WGS-84。
 */
object CoordUtil {

    private const val A = 6378245.0
    private const val EE = 0.00669342162296594323

    fun outOfChina(lat: Double, lng: Double): Boolean =
        lng < 72.004 || lng > 137.8347 || lat < 0.8293 || lat > 55.8271

    /** WGS-84 → GCJ-02（正向加偏） */
    fun wgsToGcj(lat: Double, lng: Double): Pair<Double, Double> {
        if (outOfChina(lat, lng)) return Pair(lat, lng)
        val dLat = transformLat(lng - 105.0, lat - 35.0)
        val dLng = transformLng(lng - 105.0, lat - 35.0)
        val radLat = lat / 180.0 * Math.PI
        var magic = sin(radLat)
        magic = 1 - EE * magic * magic
        val sqrtMagic = sqrt(magic)
        val offsetLat = (dLat * 180.0) / ((A * (1 - EE)) / (magic * sqrtMagic) * Math.PI)
        val offsetLng = (dLng * 180.0) / (A / sqrtMagic * cos(radLat) * Math.PI)
        return Pair(lat + offsetLat, lng + offsetLng)
    }

    /** GCJ-02 → WGS-84（迭代反算至收敛，残差 <0.1m；上限 10 次防发散） */
    fun gcjToWgs(lat: Double, lng: Double): Pair<Double, Double> {
        if (outOfChina(lat, lng)) return Pair(lat, lng)
        var wLat = lat
        var wLng = lng
        // 1.1.17：固定 3 次迭代会留 1-2m 系统性单向残差（与正向不对称），改为收敛
        // 判定——残差平方和 <1e-12（约 0.1m 量级）即停，通常 3-5 次收敛
        repeat(10) {
            val (gLat, gLng) = wgsToGcj(wLat, wLng)
            val dLat = lat - gLat
            val dLng = lng - gLng
            wLat += dLat
            wLng += dLng
            if (dLat * dLat + dLng * dLng < 1e-12) return Pair(wLat, wLng)
        }
        return Pair(wLat, wLng)
    }

    /**
     * GCJ-02 → BD-09（百度坐标，标准 z-π 摆正变换）。
     * 百度定位 SDK 的 setCoorType("bd09ll") 输出是 BD-09，
     * hook 边界喂值前需从 WGS-84 经 GCJ-02 再转到这里。
     */
    fun gcjToBd09(lat: Double, lng: Double): Pair<Double, Double> {
        if (outOfChina(lat, lng)) return Pair(lat, lng)
        val xPi = Math.PI * 3000.0 / 180.0
        val z = sqrt(lng * lng + lat * lat) + 0.00002 * sin(lat * xPi)
        val theta = atan2(lat, lng) + 0.000003 * cos(lng * xPi)
        val bdLng = z * cos(theta) + 0.0065
        val bdLat = z * sin(theta) + 0.006
        return Pair(bdLat, bdLng)
    }

    // 百度墨卡托米制投影（BD-09MC）分段拟合系数矩阵
    private val MCBAND = doubleArrayOf(12890594.86, 8362377.87, 5591021.0, 3481989.83, 1678043.12, 0.0)
    private val LLBAND = doubleArrayOf(75.0, 60.0, 45.0, 30.0, 15.0, 0.0)

    private val LL2MC = arrayOf(
        doubleArrayOf(-0.0015702102444, 111320.7020616939, 1704480524535203.0, -10338987376042340.0, 26112667856603880.0, -35149669176653700.0, 26595700718403920.0, -10725012454188240.0, 1800819912950474.0, 82.5),
        doubleArrayOf(0.0008277824516172526, 111320.7020463578, 647795574.6671607, -4082003173.641316, 10774905663.51142, -15171875531.51559, 12053065338.62167, -5124939663.577472, 913311935.9512032, 67.5),
        doubleArrayOf(0.00337398766765, 111320.7020202162, 4481351.045890365, -23393751.19931662, 79682215.47186455, -115964993.2797253, 97236711.15602145, -43661946.33752821, 8477230.501135234, 52.5),
        doubleArrayOf(0.00220636496208, 111320.7020209128, 51751.86112841131, 3796837.749470245, 992013.7397791013, -1221952.21711287, 1340652.697009075, -620943.6990984312, 144416.9293806241, 37.5),
        doubleArrayOf(-0.0003441963504368392, 111320.7020576856, 278.2353980772752, 2485758.690035394, 6070.750963243378, 54821.18345352118, 9540.606633304236, -2710.55326746645, 1405.483844121726, 22.5),
        doubleArrayOf(-0.0003218135878613132, 111320.7020701615, 0.00369383431289, 823725.6402795718, 0.46104986909093, 2351.343141331292, 1.58060784298199, 8.77738589078284, 0.37238884252424, 7.45)
    )

    /**
     * BD-09LL（百度经纬度）→ BD-09MC（百度墨卡托平面米制坐标）。
     *
     * @return Pair(mcY, mcX)，其中 first 为纬度对应的墨卡托米制纵坐标 Y（northing），
     *         second 为经度对应的墨卡托米制横坐标 X（easting）。
     */
    fun bd09ToBd09mc(bdLat: Double, bdLng: Double): Pair<Double, Double> {
        var lng = bdLng
        while (lng > 180.0) lng -= 360.0
        while (lng < -180.0) lng += 360.0
        val lat = bdLat.coerceIn(-74.0, 74.0)

        val absLng = abs(lng)
        val absLat = abs(lat)

        var cE: DoubleArray? = null
        for (i in LLBAND.indices) {
            if (absLat >= LLBAND[i]) {
                cE = LL2MC[i]
                break
            }
        }
        if (cE == null) {
            cE = LL2MC[LL2MC.size - 1]
        }

        var mcX = cE[0] + cE[1] * absLng
        val cC = absLat / cE[9]
        var mcY = cE[2] + cE[3] * cC + cE[4] * cC * cC + cE[5] * cC * cC * cC +
                cE[6] * cC * cC * cC * cC + cE[7] * cC * cC * cC * cC * cC +
                cE[8] * cC * cC * cC * cC * cC * cC

        if (lng < 0) mcX = -mcX
        if (lat < 0) mcY = -mcY

        return Pair(mcY, mcX)
    }

    private fun transformLat(x: Double, y: Double): Double {
        var ret = -100.0 + 2.0 * x + 3.0 * y + 0.2 * y * y + 0.1 * x * y + 0.2 * sqrt(abs(x))
        ret += (20.0 * sin(6.0 * x * Math.PI) + 20.0 * sin(2.0 * x * Math.PI)) * 2.0 / 3.0
        ret += (20.0 * sin(y * Math.PI) + 40.0 * sin(y / 3.0 * Math.PI)) * 2.0 / 3.0
        ret += (160.0 * sin(y / 12.0 * Math.PI) + 320.0 * sin(y * Math.PI / 30.0)) * 2.0 / 3.0
        return ret
    }

    private fun transformLng(x: Double, y: Double): Double {
        var ret = 300.0 + x + 2.0 * y + 0.1 * x * x + 0.1 * x * y + 0.1 * sqrt(abs(x))
        ret += (20.0 * sin(6.0 * x * Math.PI) + 20.0 * sin(2.0 * x * Math.PI)) * 2.0 / 3.0
        ret += (20.0 * sin(x * Math.PI) + 40.0 * sin(x / 3.0 * Math.PI)) * 2.0 / 3.0
        ret += (150.0 * sin(x / 12.0 * Math.PI) + 300.0 * sin(x / 30.0 * Math.PI)) * 2.0 / 3.0
        return ret
    }
}
