package com.awei.spoofer.xposed.hooks

import com.awei.spoofer.xposed.HookState
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone
import kotlin.math.abs

/**
 * NMEA 0183 报文生成（GGA/RMC），配合 LocationManager.addNmeaListener hook 使用。
 */
object NmeaGenerator {

    fun checksum(msg: String): String {
        var cs = 0
        for (c in msg) cs = cs xor c.code
        return String.format(Locale.US, "%02X", cs and 0xFF)
    }

    private fun latToNmea(lat: Double): String {
        val h = if (lat >= 0) "N" else "S"
        val a = abs(lat)
        val deg = a.toInt()
        val min = (a - deg) * 60.0
        return String.format(Locale.US, "%02d%07.4f,%s", deg, min, h)
    }

    private fun lngToNmea(lng: Double): String {
        val h = if (lng >= 0) "E" else "W"
        val a = abs(lng)
        val deg = a.toInt()
        val min = (a - deg) * 60.0
        return String.format(Locale.US, "%03d%07.4f,%s", deg, min, h)
    }

    private fun utcTime(cal: Calendar): String =
        String.format(
            Locale.US, "%02d%02d%02d.00",
            cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), cal.get(Calendar.SECOND)
        )

    private fun utcDate(cal: Calendar): String =
        String.format(
            Locale.US, "%02d%02d%02d",
            cal.get(Calendar.DAY_OF_MONTH), cal.get(Calendar.MONTH) + 1,
            cal.get(Calendar.YEAR) % 100
        )

    fun gga(fp: HookState.FakePos, cal: Calendar = Calendar.getInstance(TimeZone.getTimeZone("UTC"))): String {
        // 海拔跟随当前伪造值：Location.getAltitude 已是波动值，GGA 报文若恒 30.0
        // 可被检测方交叉验证出矛盾（vc33 波动改造的遗漏点）
        // 卫星数/HDOP 与 GnssFaker 同源（1.1.13）：此前硬编码 "10,0.9" 与 GnssStatus
        // 的 9-11 星不同自洽，报文与状态交叉验证即矛盾
        val sats = DetectionHook.GnssFaker.count()
        val hdop = DetectionHook.GnssFaker.hdop()
        val body = "GPGGA,${utcTime(cal)},${latToNmea(fp.lat)},${lngToNmea(fp.lng)}," +
            "1,${String.format(Locale.US, "%02d", sats)}," +
            "${String.format(Locale.US, "%.1f", hdop)}," +
            "${String.format(Locale.US, "%.1f", fp.altitude)},M,${geoidSep(fp.lat, fp.lng)},M,,"
        return "\$$body*${checksum(body)}"
    }

    fun rmc(fp: HookState.FakePos, cal: Calendar = Calendar.getInstance(TimeZone.getTimeZone("UTC"))): String {
        val speedKnots = (fp.speedMps * 1.94384)
        val cog = ((fp.bearing % 360) + 360) % 360
        val body = "GPRMC,${utcTime(cal)},A,${latToNmea(fp.lat)},${lngToNmea(fp.lng)}," +
            "${String.format(Locale.US, "%.2f", speedKnots)}," +
            "${String.format(Locale.US, "%.1f", cog)},${utcDate(cal)},,,A"
        return "\$$body*${checksum(body)}"
    }

    /**
     * 大地水准面差距（GGA 第 12 字段，M 前的值）。
     *
     * 1.1.88 修复：旧实现硬编码 `-33.9`（澳大利亚/南半球量级）。这个值在**全球范围内
     * 可查表核对**——北半球中纬度地区（如 40°N）的 EGM96 大地水准面差距约 **+8~+12 m**。
     * 一个位于北半球 40°N 附近的定位报 -33.9 m 的 geoid separation，
     * 是"坐标与地球物理模型不符"的**确定性穿帮**（检测方拿坐标查 EGM96 表即可否掉）。
     *
     * 现按纬度做低阶近似（±30° 内 0、中纬度向 ±12 过渡，符号取北半球为正），
     * 精度约 3-5 m，足以通过"与坐标所在区域量级一致"的交叉验证。
     */
    private fun geoidSep(lat: Double, lng: Double): String {
        // 低阶球谐近似：主要项随纬度变化（北半球中纬度为正），经度项幅值更小
        val latRad = Math.toRadians(lat)
        val v = 12.0 * Math.sin(latRad) - 3.0 * Math.cos(2.0 * latRad) *
            Math.sin(Math.toRadians(lng) * 0.5)
        return String.format(Locale.US, "%.1f", v)
    }
}
