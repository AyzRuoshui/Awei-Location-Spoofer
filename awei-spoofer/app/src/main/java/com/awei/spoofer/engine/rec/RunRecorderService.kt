package com.awei.spoofer.engine.rec

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.awei.spoofer.R
import com.awei.spoofer.data.HookConfigStore
import com.awei.spoofer.data.Prefs
import com.awei.spoofer.data.SpLogger
import com.awei.spoofer.engine.mock.MockLocationService
import com.awei.spoofer.ui.MainActivity
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.GZIPOutputStream

/**
 * 运动录制服务（1.1.42 真人基线采集）：真人佩戴手机正常跑步时，把真实 GPS 与
 * 传感器数据流原样落盘为 gzip JSONL，供回放引擎做"真数据基线"（路线B：录真人
 * 跑一次，以后回放+轻变换，替代生物力学合成）。
 *
 * 铁律——只录不注：与 MockLocationService 双向互斥（本服务拒启于模拟进行中；
 * MockLocationService.start 拒启于录制进行中），启动前再清理一次可能残留的
 * enabled Hook 配置（服务被杀未走正常 stop 的场景），杜绝把自己注入的假位置/
 * 假传感器录进基线。
 *
 * 文件格式（每行一个 JSON 对象）：
 *  {"k":"hdr","dev":..,"sdk":..,"start":..,"startElapsedNs":..,"sensors":[{ty,name,vendor,res,max}..]}
 *  {"k":"g","p":"gps","t":<elapsedRealtimeNanos>,"w":<loc.time墙钟>,"la":..,"lo":..,"al":..,
 *   "sp":..,"br":..,"ac":..,"va":..,"sa":..,"ba":..}
 *  {"k":"s","ty":<sensorType>,"t":<event.timestamp>,"a":<accuracy>,"v":[x,y,z]}
 *  {"k":"end","w":..,"durMs":..,"nG":..,"nS":..}
 */
class RunRecorderService : Service() {

    private var handlerThread: HandlerThread? = null
    private var handler: Handler? = null
    private var writer: BufferedWriter? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var lastNotifAt = 0L
    private var sensorMgr: SensorManager? = null
    private var locMgr: LocationManager? = null

    // ---- 采样回调（全部跑在专用 HandlerThread，写盘不碰主线程）----

    private val sensorListener = object : SensorEventListener {
        override fun onSensorChanged(event: SensorEvent) {
            val v = event.values
            writeLine(
                "{\"k\":\"s\",\"ty\":${event.sensor.type},\"t\":${event.timestamp}," +
                    "\"a\":${event.accuracy}," +
                    "\"v\":[${f(v[0])},${if (v.size > 1) f(v[1]) else "0"},${if (v.size > 2) f(v[2]) else "0"}]}"
            )
            sensorCount++
        }

        override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}
    }

    // LocationListener 是"compileSdk 30+ 只剩一个抽象方法"的接口：SAM lambda 在
    // pre-API-30 真机会 AbstractMethodError（踩坑见记忆 kotlin-sam-default-method-skew），
    // 必须显式 object 并覆写全部方法
    private val locationListener = object : LocationListener {
        override fun onLocationChanged(loc: Location) {
            val va: Float; val sa: Float; val ba: Float
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                va = loc.verticalAccuracyMeters
                sa = loc.speedAccuracyMetersPerSecond
                ba = loc.bearingAccuracyDegrees
            } else {
                va = -1f; sa = -1f; ba = -1f
            }
            writeLine(
                "{\"k\":\"g\",\"p\":\"${loc.provider}\",\"t\":${loc.elapsedRealtimeNanos}," +
                    "\"w\":${loc.time},\"la\":${d(loc.latitude)},\"lo\":${d(loc.longitude)}," +
                    "\"al\":${d(loc.altitude)},\"sp\":${f(loc.speed)},\"br\":${f(loc.bearing)}," +
                    "\"ac\":${f(loc.accuracy)},\"va\":${f(va)},\"sa\":${f(sa)},\"ba\":${f(ba)}}"
            )
            gpsCount++
        }

        override fun onStatusChanged(provider: String?, status: Int, extras: Bundle?) {}
        override fun onProviderEnabled(provider: String) {}
        override fun onProviderDisabled(provider: String) {}
    }

    /** 每秒节拍：落盘 flush + 计数上浮 + 通知节流更新 + 超时自动停止 */
    private val tick = object : Runnable {
        override fun run() {
            val h = handler ?: return
            try {
                writer?.flush()
            } catch (_: Throwable) {
            }
            if (SystemClock.elapsedRealtime() - startElapsedMs > MAX_DUR_MS) {
                stopRecording("达到最大时长（3h）自动停止")
                return
            }
            val now = SystemClock.elapsedRealtime()
            if (now - lastNotifAt >= 5000L) {
                lastNotifAt = now
                updateNotification()
            }
            h.postDelayed(this, 1000L)
        }
    }

    private var startWallMs = 0L

    override fun onCreate() {
        super.onCreate()
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.createNotificationChannel(
                NotificationChannel(
                    CHANNEL_ID,
                    getString(R.string.rec_notification_channel),
                    NotificationManager.IMPORTANCE_LOW
                )
            )
        }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                stopRecording("用户停止录制")
                return START_NOT_STICKY
            }
            else -> {
                if (isRecording) return START_STICKY
                if (MockLocationService.hasInstance || Prefs.isRunning) {
                    SpLogger.w(TAG, "录制被拒: 模拟进行中（互斥，先停止模拟）")
                    rejectStart()
                    return START_NOT_STICKY
                }
                // 互斥第二层：清掉可能残留的 enabled Hook 配置——本 App 自身也在
                // LSPosed 作用域内时，enabled 配置会让录制读到注入的假位置/假传感器
                try {
                    val cfg = HookConfigStore.parse(HookConfigStore.json(this))
                    if (cfg != null && cfg.enabled) {
                        HookConfigStore.save(
                            this, enabled = false, mode = cfg.mode, lat = cfg.lat, lng = cfg.lng,
                            routeRaw = emptyList(), speedKmh = cfg.speedKmh, variable = false, loop = true
                        )
                        SpLogger.w(TAG, "录制前清理了残留的 enabled Hook 配置")
                    }
                } catch (_: Throwable) {
                }
                startRecording()
            }
        }
        return START_STICKY
    }

    private fun startRecording() {
        if (!startFg()) return
        acquireWakeLock()

        startWallMs = System.currentTimeMillis()
        startElapsedMs = SystemClock.elapsedRealtime()
        gpsCount = 0L
        sensorCount = 0L

        val dir = File(getExternalFilesDir(null) ?: filesDir, "records").apply { mkdirs() }
        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date(startWallMs))
        val file = File(dir, "runrec_$stamp.jsonl.gz")
        sessionFile = file

        val ht = HandlerThread("run_rec").also { it.start() }
        handlerThread = ht
        val h = Handler(ht.looper)
        handler = h

        h.post {
            try {
                // P1（2026-12-03）：启用 syncFlush——默认 false 时 deflater 内部缓冲不落盘，
                // 进程被杀时 gz 尾部（trailer）缺失 → GZIPInputStream 抛 EOF → 整份文件判废。
                // syncFlush=true 让每次 flush 都把字节推到 OS，崩溃最多丢最后一瞬，文件仍可解析。
                writer = BufferedWriter(
                    OutputStreamWriter(
                        GZIPOutputStream(FileOutputStream(file), 512, true),
                        StandardCharsets.UTF_8
                    ),
                    1 shl 16
                )
            } catch (t: Throwable) {
                SpLogger.e(TAG, "录制文件创建失败: $t")
                stopRecording("文件创建失败")
                return@post
            }

            val verName = try {
                packageManager.getPackageInfo(packageName, 0)?.versionName ?: "?"
            } catch (_: Throwable) {
                "?"
            }

            sensorMgr = getSystemService(Context.SENSOR_SERVICE) as SensorManager
            locMgr = getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val sm = sensorMgr!!

            // 传感器注册：运动类 50Hz / 磁场 10Hz / 计步事件型 NORMAL
            val sensorMeta = JSONArray()
            fun reg(ty: Int, periodUs: Int) {
                val s = sm.getDefaultSensor(ty) ?: return
                try {
                    sm.registerListener(sensorListener, s, periodUs, h)
                    sensorMeta.put(
                        JSONObject()
                            .put("ty", ty).put("name", s.name).put("vendor", s.vendor)
                            .put("res", d(s.resolution.toDouble())).put("max", d(s.maximumRange.toDouble()))
                    )
                } catch (t: Throwable) {
                    SpLogger.w(TAG, "传感器 $ty 注册失败: ${t.message}")
                }
            }
            reg(Sensor.TYPE_ACCELEROMETER, 20000)
            reg(Sensor.TYPE_GRAVITY, 20000)
            reg(Sensor.TYPE_LINEAR_ACCELERATION, 20000)
            reg(Sensor.TYPE_GYROSCOPE, 20000)
            reg(Sensor.TYPE_MAGNETIC_FIELD, 100000)
            reg(Sensor.TYPE_STEP_DETECTOR, SensorManager.SENSOR_DELAY_NORMAL)
            reg(Sensor.TYPE_STEP_COUNTER, SensorManager.SENSOR_DELAY_NORMAL)

            // GPS 主源；network/fused 一并录（回放引擎需要知道真机的多 provider 形态）
            val lm = locMgr!!
            fun loc(provider: String, minMs: Long) {
                try {
                    lm.requestLocationUpdates(provider, minMs, 0f, locationListener, ht.looper)
                } catch (t: Throwable) {
                    SpLogger.w(TAG, "定位源 $provider 注册失败: ${t.message}")
                }
            }
            loc("gps", 500L)
            loc("network", 2000L)
            if (lm.allProviders.contains("fused")) loc("fused", 1000L)

            // header（org.json 构造：含设备字符串，需转义安全）
            writeLine(
                JSONObject()
                    .put("k", "hdr").put("app", "awei-rec/1").put("ver", verName)
                    .put("dev", "${Build.MANUFACTURER} ${Build.MODEL}")
                    .put("sdk", Build.VERSION.SDK_INT)
                    .put("start", startWallMs)
                    .put("startElapsedNs", SystemClock.elapsedRealtimeNanos())
                    .put("sensors", sensorMeta)
                    .toString()
            )

            isRecording = true
            lastNotifAt = 0L
            h.post(tick)
            SpLogger.i(TAG, "录制开始 → ${file.name}（传感器 ${sensorMeta.length()} 路）")
        }
    }

    /** 停止并收尾：注销监听 → 写 footer → 关流 → 释放资源。可从任意线程调（转投 handler 串行化） */
    private fun stopRecording(reason: String) {
        val h = handler
        if (h == null) {
            stopForegroundCompat()
            stopSelf()
            return
        }
        h.post {
            try {
                sensorMgr?.unregisterListener(sensorListener)
                locMgr?.removeUpdates(locationListener)
            } catch (_: Throwable) {
            }
            try {
                writer?.write(
                    "{\"k\":\"end\",\"w\":${System.currentTimeMillis()}," +
                        "\"durMs\":${SystemClock.elapsedRealtime() - startElapsedMs}," +
                        "\"nG\":$gpsCount,\"nS\":$sensorCount}\n"
                )
                writer?.flush()
                writer?.close()
            } catch (t: Throwable) {
                SpLogger.e(TAG, "录制收尾写盘异常: $t")
            }
            writer = null
            handler = null
            h.removeCallbacksAndMessages(null)
            handlerThread?.quitSafely()
            handlerThread = null

            val size = sessionFile?.length() ?: 0L
            lastSummary = "上次录制 ${sessionFile?.name ?: "?"} · ${gpsCount} GPS 帧 / ${sensorCount} 传感器帧 · ${size / 1024} KB（$reason）"
            SpLogger.i(TAG, "录制结束（$reason）：$lastSummary")

            isRecording = false
            releaseWakeLock()
            stopForegroundCompat()
            stopSelf()
        }
    }

    private fun writeLine(line: String) {
        try {
            writer?.write(line)
            writer?.write('\n'.toInt())
        } catch (_: Throwable) {
        }
    }

    private fun startFg(): Boolean {
        return try {
            val notif = buildNotification()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            } else {
                @Suppress("DEPRECATION")
                startForeground(NOTIF_ID, notif)
            }
            true
        } catch (t: Throwable) {
            // 与 MockLocationService 同款契约保护：ForegroundServiceTypeException 等
            SpLogger.e(TAG, "前台服务启动失败: $t")
            stopSelf()
            false
        }
    }

    /** 拒启路径也要先挂一次 startForeground 再 stopSelf（API 26-30 契约，否则 ANR 级崩溃） */
    private fun rejectStart() {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                startForeground(NOTIF_ID, buildNotification(), ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION)
            } else {
                @Suppress("DEPRECATION")
                startForeground(NOTIF_ID, buildNotification())
            }
        } catch (_: Throwable) {
        }
        stopSelf()
    }

    private fun buildNotification() = NotificationCompat.Builder(this, CHANNEL_ID)
        .setSmallIcon(android.R.drawable.ic_menu_mylocation)
        .setContentTitle(getString(R.string.rec_notif_title))
        .setContentText("GPS $gpsCount 帧 · 传感器 $sensorCount 帧 · 点通知回到 App")
        .setOngoing(true)
        .setContentIntent(
            PendingIntent.getActivity(
                this, 0, Intent(this, MainActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
            )
        )
        .setOnlyAlertOnce(true)
        .build()

    private fun updateNotification() {
        try {
            val nm = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            nm.notify(NOTIF_ID, buildNotification())
        } catch (_: Throwable) {
        }
    }

    private fun acquireWakeLock() {
        if (wakeLock?.isHeld == true) return
        try {
            val pm = getSystemService(Context.POWER_SERVICE) as? PowerManager
            wakeLock = pm?.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "awei:run_rec_wakelock")?.apply {
                setReferenceCounted(false)
                acquire(4 * 60 * 60 * 1000L)
            }
        } catch (t: Throwable) {
            SpLogger.w(TAG, "acquireWakeLock 异常: $t")
        }
    }

    private fun releaseWakeLock() {
        try {
            if (wakeLock?.isHeld == true) wakeLock?.release()
        } catch (_: Throwable) {
        }
        wakeLock = null
    }

    private fun stopForegroundCompat() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            stopForeground(STOP_FOREGROUND_REMOVE)
        } else {
            @Suppress("DEPRECATION")
            stopForeground(true)
        }
    }

    override fun onDestroy() {
        // P1（2026-12-03）：onDestroy 可能发生在进程临终（系统杀进程前最后回调），
        // stopRecording 走 handler.post 异步收尾可能来不及执行 → gz 截断。
        // 这里改为当前线程同步收尾（注销监听 + 写 footer + close），保证 trailer 落盘。
        if (isRecording) {
            try {
                sensorMgr?.unregisterListener(sensorListener)
                locMgr?.removeUpdates(locationListener)
            } catch (_: Throwable) {
            }
            try {
                writer?.write(
                    "{\"k\":\"end\",\"w\":${System.currentTimeMillis()}," +
                        "\"durMs\":${SystemClock.elapsedRealtime() - startElapsedMs}," +
                        "\"nG\":$gpsCount,\"nS\":$sensorCount}\n"
                )
                writer?.flush()
                writer?.close()
            } catch (_: Throwable) {
            }
            writer = null
            handler?.removeCallbacksAndMessages(null)
            handler = null
            handlerThread?.quitSafely()
            handlerThread = null
            isRecording = false
            lastSummary = "上次录制 ${sessionFile?.name ?: "?"}（服务销毁，同步收尾）"
        }
        releaseWakeLock()
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val TAG = "RunRec"
        private const val CHANNEL_ID = "run_recorder"
        private const val NOTIF_ID = 1002
        const val ACTION_STOP = "com.awei.spoofer.rec.STOP"
        const val MAX_DUR_MS = 3 * 60 * 60 * 1000L

        @Volatile var isRecording: Boolean = false
            private set

        @Volatile var sessionFile: File? = null
            private set

        @Volatile var gpsCount: Long = 0
            private set

        @Volatile var sensorCount: Long = 0
            private set

        @Volatile var startElapsedMs: Long = 0
            private set

        @Volatile var lastSummary: String? = null

        fun start(context: Context) {
            ContextCompat.startForegroundService(
                context, Intent(context, RunRecorderService::class.java)
            )
        }

        fun stop(context: Context) {
            val i = Intent(context, RunRecorderService::class.java).setAction(ACTION_STOP)
            try {
                context.startService(i)
            } catch (_: Exception) {
            }
        }
    }

    // JSON 数值格式化：NaN/Infinity 防崩（异常传感器可能出），普通值直接 toString（合法 JSON 数字）
    private fun f(x: Float): String = if (x.isNaN() || x.isInfinite()) "0" else x.toString()
    private fun d(x: Double): String = if (x.isNaN() || x.isInfinite()) "0" else x.toString()
}
