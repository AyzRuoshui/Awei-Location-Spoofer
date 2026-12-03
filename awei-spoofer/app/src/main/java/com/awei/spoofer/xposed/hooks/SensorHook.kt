package com.awei.spoofer.xposed.hooks

import android.hardware.*
import android.os.*
import com.awei.spoofer.xposed.HookState
import de.robv.android.xposed.*
import java.lang.reflect.Proxy
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.*

object SensorHook {
    private const val T_ACCELEROMETER = 1; private const val T_MAGNETIC_FIELD = 2
    private const val T_ORIENTATION = 3
    private const val T_GYROSCOPE = 4
    private const val T_GRAVITY = 9; private const val T_LINEAR_ACCELERATION = 10
    private const val T_ROTATION_VECTOR = 11; private const val T_GAME_ROTATION_VECTOR = 15
    private const val T_GEOMAGNETIC_ROTATION_VECTOR = 20
    private const val T_STEP_DETECTOR = 18; private const val T_STEP_COUNTER = 19; private const val STRIDE_M = 1.18

    /**
     * 需要接管的传感器类型白名单。
     *
     * 1.1.88 补齐 [T_GYROSCOPE] 与 [T_MAGNETIC_FIELD]；
     * 1.1.129 补齐姿态/旋转矢量 [T_ROTATION_VECTOR] / [T_GAME_ROTATION_VECTOR] /
     * [T_GEOMAGNETIC_ROTATION_VECTOR] / [T_ORIENTATION] —— 对应宿主 DeviceMotion 监听，
     * 防止设备平放桌面静止放置时加速度/陀螺仪在动而姿态角 alpha/beta/gamma 死定不变穿帮。
     */
    private val HANDLED_TYPES = intArrayOf(
        T_ACCELEROMETER, T_MAGNETIC_FIELD, T_ORIENTATION, T_GYROSCOPE,
        T_STEP_DETECTOR, T_STEP_COUNTER, T_GRAVITY, T_LINEAR_ACCELERATION,
        T_ROTATION_VECTOR, T_GAME_ROTATION_VECTOR, T_GEOMAGNETIC_ROTATION_VECTOR
    )

    private val proxyMap = Collections.synchronizedMap(WeakHashMap<SensorEventListener, SensorEventListener>())
    private val registeredListeners = java.util.concurrent.CopyOnWriteArrayList<Pair<SensorEventListener, Sensor>>()
    private val pumpThread by lazy { HandlerThread("SensorEventQueue").apply { start() } }
    private val pumpHandler by lazy { Handler(pumpThread.looper) }
    @Volatile private var pumpActive = false; @Volatile private var lastHardwareAccelTs = 0L; @Volatile private var lastHardwareStepTs = 0L
    private var baseStepCount = -1; private var lastEmittedStep = -1; private var lastEmittedCounterValue = 0

    private val sensorEventConstructor by lazy {
        try {
            SensorEvent::class.java.getDeclaredConstructor(Int::class.javaPrimitiveType).apply { isAccessible = true }
        } catch (_: Throwable) { null }
    }

    fun hook() {
        val sm = SensorManager::class.java
        XposedBridge.hookAllMethods(sm, "registerListener", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val orig = param.args.firstOrNull() as? SensorEventListener ?: return
                if (Proxy.isProxyClass(orig.javaClass)) return
                if (orig.javaClass.name.startsWith("com.awei.spoofer")) return
                val sensor = param.args.filterIsInstance<Sensor>().firstOrNull() ?: return
                if (sensor.type in HANDLED_TYPES) {
                    if (registeredListeners.none { it.first === orig && it.second.type == sensor.type }) registeredListeners.add(orig to sensor)
                    if (!pumpActive) { pumpActive = true; pumpHandler.post(pumpRunnable) }
                }
                param.args[0] = proxyMap.getOrPut(orig) { createProxy(orig) }
            }
        })
        XposedBridge.hookAllMethods(sm, "unregisterListener", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val orig = param.args.firstOrNull() as? SensorEventListener ?: return
                if (Proxy.isProxyClass(orig.javaClass)) return
                val sensor = param.args.filterIsInstance<Sensor>().firstOrNull()
                if (sensor != null) registeredListeners.removeAll { it.first === orig && it.second.type == sensor.type } else registeredListeners.removeAll { it.first === orig }
                if (registeredListeners.isEmpty()) pumpActive = false
                proxyMap[orig]?.let { param.args[0] = it }
            }
        })
        XposedBridge.log("awei: SensorHook installed (SSOT Harmonic Engine)")
    }

    private fun createProxy(orig: SensorEventListener): SensorEventListener {
        val ifaces = if (orig is SensorEventListener2) arrayOf(SensorEventListener::class.java, SensorEventListener2::class.java) else arrayOf(SensorEventListener::class.java)
        return Proxy.newProxyInstance(orig.javaClass.classLoader ?: SensorEventListener::class.java.classLoader, ifaces) { proxy, method, args ->
            when (method.name) {
                // Object 方法必须回传真实值：透传给真实 registerListener 后，框架把本代理
                // 当 HashMap key 调 hashCode/equals（API 28 SystemSensorManager
                // registerListenerImpl 的 mSensorListeners.get(listener)），此前统一
                // 返 null → 拆箱 NPE 打死宿主进程（P016 某宿主启动即闪退根因）
                "hashCode" -> System.identityHashCode(proxy)
                "equals" -> proxy === args?.firstOrNull()
                "toString" -> "aweiSensorProxy@" + Integer.toHexString(System.identityHashCode(proxy))
                "onSensorChanged" -> {
                    val ev = args?.getOrNull(0) as? SensorEvent
                    if (ev != null && HookState.deliverable()) {
                        val type = ev.sensor.type
                        if (type == T_STEP_COUNTER && baseStepCount < 0) synchronized(this) { if (baseStepCount < 0) baseStepCount = (ev.values?.firstOrNull() ?: 0f).toInt() }
                        val holding = HookState.isHolding() || (HookState.current()?.speedMps ?: 0.0) <= 0.1
                        if (holding && type == T_STEP_DETECTOR) return@newProxyInstance null
                        // 1.1.43 回放模式：覆写值优先取真人录制样本（动态 RMS 6.4+ vs 合成 0.70）；
                        // 待命/站立停顿阶段强制回落手持微动合成（避免时间冻结期间重采样吐出死向量高G值引起 pedometer.js 异常）
                        val vals = if (HookState.isReplay() && type != T_STEP_DETECTOR && type != T_STEP_COUNTER) {
                            if (holding) synthesize(type) else (HookState.replayLatest(type) ?: synthesize(type))
                        } else synthesize(type)
                        if (vals != null && ev.values != null) System.arraycopy(vals, 0, ev.values, 0, minOf(vals.size, ev.values.size))
                        // 1.1.88：只有**加速度类**硬件事件才刷新 lastHardwareAccelTs。
                        // 旧实现把磁力计/陀螺仪/重力等所有类型都算进来：真机上这些传感器
                        // 是 SENSOR_DELAY_NORMAL 甚至 continuous 高频上报，时间戳被持续刷新，
                        // 泵里 `nowRt - lastHardwareAccelTs >= 35L` 永不成立 →
                        // **回放逐样本吐波形的分支整段饿死**（回放只剩硬件事件被覆写的那一条路，
                        // 而真机静止时根本没有加速度硬件事件）。
                        val ty = ev.sensor?.type ?: -1
                        if (ty == T_STEP_DETECTOR || ty == T_STEP_COUNTER) {
                            lastHardwareStepTs = SystemClock.elapsedRealtime()
                        } else if (ty == T_ACCELEROMETER || ty == T_GRAVITY || ty == T_LINEAR_ACCELERATION) {
                            lastHardwareAccelTs = SystemClock.elapsedRealtime()
                        }
                    }
                    try { orig.onSensorChanged(ev) } catch (_: Throwable) {}
                    null
                }
                "onAccuracyChanged" -> {
                    try { (args?.getOrNull(0) as? Sensor)?.let { s -> (args.getOrNull(1) as? Int)?.let { a -> orig.onAccuracyChanged(s, a) } } } catch (_: Throwable) {}
                    null
                }
                "onFlushCompleted" -> {
                    try { (args?.getOrNull(0) as? Sensor)?.let { if (orig is SensorEventListener2) orig.onFlushCompleted(it) } } catch (_: Throwable) {}
                    null
                }
                else -> try { method.invoke(orig, *(args ?: emptyArray())) } catch (_: Throwable) { null }
            }
        } as SensorEventListener
    }

    /**
     * 合成传感器值（未处于回放模式 / 回放样本缺失时的兜底）。
     *
     * 1.1.88 三处修复：
     * 1. **三轴独立噪声**：旧实现三个轴共用同一个 `n`，即 `[n, 8.5+n, 4.9+n]`，
     *    采样协方差矩阵完全退化（三轴噪声 100% 相关）。真实 MEMS 三轴噪声相互独立，
     *    做 PCA/相关性分析一眼能看出"三轴噪声一模一样"这种人造痕迹。
     * 2. **补陀螺仪**：按步态周期给角速度（跑动时躯干左右摆动 + 前后俯仰），
     *    静止时只留低幅漂移（真实陀螺仪静置也有零偏噪声，不是死 0）。
     * 3. **补磁力计**：地磁强度约 45-55 μT（中纬度），随航向小幅摆动。
     *
     * 步频一致性：所有周期性分量的相位都来自 `dist / STRIDE_M`，与步数/里程同源——
     * 步频、步幅、加速度节拍天然自洽，不会出现"GPS 在跑但步频为零"的矛盾。
     */
    private fun synthesize(type: Int): FloatArray? {
        val fp = HookState.current() ?: return null
        val dist = HookState.currentDistanceM()
        val holding = HookState.isHolding() || fp.speedMps <= 0.1
        val stepNum = (dist / STRIDE_M).toInt()
        val theta = 2.0 * PI * ((dist / STRIDE_M) % 1.0)
        // 三轴独立噪声：共用同一个 n 会让噪声协方差矩阵退化（100% 相关 = 人造特征）
        val nx = ((Math.random() * 2 - 1) * 0.03).toFloat()
        val ny = ((Math.random() * 2 - 1) * 0.03).toFloat()
        val nz = ((Math.random() * 2 - 1) * 0.03).toFloat()

        return when (type) {
            T_ACCELEROMETER -> if (holding) floatArrayOf(nx, 8.5f + ny, 4.9f + nz) else floatArrayOf(
                (0.25 * sin(theta / 2.0)).toFloat() + nx,
                (8.5 + 0.85 * sin(theta)).toFloat() + ny,
                (4.9 + 0.45 * cos(theta)).toFloat() + nz
            )
            T_GRAVITY -> floatArrayOf(0f, 8.5f, 4.9f)
            T_LINEAR_ACCELERATION -> if (holding) floatArrayOf(nx, ny, nz) else floatArrayOf(
                (0.25 * sin(theta / 2.0)).toFloat() + nx,
                (0.85 * sin(theta)).toFloat() + ny,
                (0.45 * cos(theta)).toFloat() + nz
            )
            // 陀螺仪（rad/s）：跑步躯干摆动 ±0.35、俯仰 ±0.2、偏航 ±0.15；
            // 静止时保留 ~0.002 的零偏漂移（真实 MEMS 静置也不是精确 0）
            T_GYROSCOPE -> if (holding) floatArrayOf(nx * 0.07f, ny * 0.07f, nz * 0.07f) else floatArrayOf(
                (0.35 * sin(theta)).toFloat() + nx * 0.07f,
                (0.20 * sin(2.0 * theta)).toFloat() + ny * 0.07f,
                (0.15 * cos(theta)).toFloat() + nz * 0.07f
            )
            // 磁力计（μT）：地磁水平分量约 20-25、垂直分量约 40-45（北半球中纬度）；
            // 随航向摆动 ±1.5，静止时为恒定地磁 + 噪声
            T_MAGNETIC_FIELD -> if (holding) floatArrayOf(22.0f + nx, 4.0f + ny, 43.0f + nz) else floatArrayOf(
                (22.0 + 1.5 * cos(theta)).toFloat() + nx,
                (4.0 + 1.5 * sin(theta)).toFloat() + ny,
                43.0f + nz
            )
            T_ROTATION_VECTOR, T_GAME_ROTATION_VECTOR, T_GEOMAGNETIC_ROTATION_VECTOR -> {
                val (yawDeg, pitchDeg, rollDeg) = poseEulerDeg(fp.bearing, theta, holding, nx, ny, nz)
                eulerToQuaternion(yawDeg, pitchDeg, rollDeg)
            }
            T_ORIENTATION -> {
                val (yawDeg, pitchDeg, rollDeg) = poseEulerDeg(fp.bearing, theta, holding, nx, ny, nz)
                floatArrayOf(yawDeg, pitchDeg, rollDeg)
            }
            T_STEP_COUNTER -> synchronized(this) {
                if (baseStepCount < 0) baseStepCount = (HookState.sessionSeed() and 0x7FFF).toInt() % 3000 + 500
                val total = baseStepCount + stepNum
                if (total < lastEmittedCounterValue) baseStepCount += (lastEmittedCounterValue - total)
                val finalTotal = baseStepCount + stepNum; lastEmittedCounterValue = finalTotal
                floatArrayOf(finalTotal.toFloat())
            }
            T_STEP_DETECTOR -> floatArrayOf(1.0f)
            else -> null
        }
    }

    private val pumpRunnable = object : Runnable {
        override fun run() {
            if (!pumpActive || registeredListeners.isEmpty()) { pumpActive = false; return }
            val nowRt = SystemClock.elapsedRealtime()
            if (HookState.deliverable()) {
                val dist = HookState.currentDistanceM(); val curStep = (dist / STRIDE_M).toInt()
                val holding = HookState.isHolding() || (HookState.current()?.speedMps ?: 0.0) <= 0.1
                if (curStep < lastEmittedStep) lastEmittedStep = curStep
                if (!holding && lastEmittedStep in 0 until curStep) {
                    val stepRange = (lastEmittedStep + 1)..curStep
                    for ((orig, sensor) in registeredListeners) {
                        try {
                            if (sensor.type == T_STEP_DETECTOR) {
                                for (s in stepRange) { createEvent(sensor, floatArrayOf(1f))?.let { orig.onSensorChanged(it) } ?: break }
                            } else if (sensor.type == T_STEP_COUNTER) {
                                synthesize(sensor.type)?.let { createEvent(sensor, it)?.let { ev -> orig.onSensorChanged(ev) } }
                            }
                        } catch (_: Throwable) {}
                    }
                }
                if (lastEmittedStep < 0 || !holding) lastEmittedStep = curStep
                if (nowRt - lastHardwareAccelTs >= 35L) {
                    // 1.1.43 回放模式：逐样本吐真人录制波形（游标增量，跨圈自动回卷）；
                    // 硬件事件被代理覆写时 lastHardwareAccelTs 持续刷新、本分支休眠——
                    // 两条路径互补，静止真机上的回放波形永不缺勤
                    val replaySamples = if (HookState.isReplay() && !holding) HookState.pollReplaySensors() else null
                    if (replaySamples != null) {
                        for ((orig, sensor) in registeredListeners) {
                            if (sensor.type == T_STEP_DETECTOR || sensor.type == T_STEP_COUNTER) continue
                            val list = replaySamples[sensor.type]
                            if (list != null && list.isNotEmpty()) {
                                list.forEach { v ->
                                    try {
                                        val ev = createEvent(sensor, v)
                                        if (ev != null) orig.onSensorChanged(ev)
                                    } catch (_: Throwable) {}
                                }
                            } else {
                                // 回放录屏里未收录的传感器（如 ROTATION_VECTOR/ORIENTATION）必须补发与步态同源姿态，不能停摆
                                try {
                                    synthesize(sensor.type)?.let { vals ->
                                        createEvent(sensor, vals)?.let { ev -> orig.onSensorChanged(ev) }
                                    }
                                } catch (_: Throwable) {}
                            }
                        }
                    } else {
                        for ((orig, sensor) in registeredListeners) {
                            if (sensor.type != T_STEP_DETECTOR && sensor.type != T_STEP_COUNTER) {
                                try { synthesize(sensor.type)?.let { vals -> createEvent(sensor, vals)?.let { ev -> orig.onSensorChanged(ev) } } } catch (_: Throwable) {}
                            }
                        }
                    }
                }
            }
            pumpHandler.postDelayed(this, 25)
        }
    }

    /** 根据 GPS 航向与步态相位生成自然手持跑步姿态欧拉角 (yawDeg, pitchDeg, rollDeg) */
    private fun poseEulerDeg(
        bearingDeg: Double,
        theta: Double,
        holding: Boolean,
        nx: Float,
        ny: Float,
        nz: Float
    ): Triple<Float, Float, Float> {
        val baseYaw = ((bearingDeg % 360.0) + 360.0) % 360.0
        return if (holding) {
            Triple(
                ((baseYaw + nx * 12.0) % 360.0 + 360.0).toFloat() % 360f,
                (-30.0 + ny * 10.0).toFloat(),
                (1.5 + nz * 10.0).toFloat()
            )
        } else {
            val yaw = ((baseYaw + 4.2 * sin(theta) + nx * 18.0) % 360.0 + 360.0) % 360.0
            val pitch = (-32.0 + 3.8 * sin(2.0 * theta) + ny * 15.0)
            val roll = (5.8 * cos(theta) + nz * 18.0)
            Triple(yaw.toFloat(), pitch.toFloat(), roll.toFloat())
        }
    }

    /** Z-X-Y 欧拉角转 Android RotationVector 四元数 [qx, qy, qz, qw] */
    private fun eulerToQuaternion(yawDeg: Float, pitchDeg: Float, rollDeg: Float): FloatArray {
        val hz = Math.toRadians((-yawDeg).toDouble()) * 0.5
        val hx = Math.toRadians((-pitchDeg).toDouble()) * 0.5
        val hy = Math.toRadians(rollDeg.toDouble()) * 0.5
        val cz = cos(hz); val sz = sin(hz)
        val cx = cos(hx); val sx = sin(hx)
        val cy = cos(hy); val sy = sin(hy)
        var qw = (cz * cx * cy - sz * sx * sy).toFloat()
        var qx = (cz * sx * cy - sz * cx * sy).toFloat()
        var qy = (cz * cx * sy + sz * sx * cy).toFloat()
        var qz = (sz * cx * cy + cz * sx * sy).toFloat()
        val norm = sqrt((qx * qx + qy * qy + qz * qz + qw * qw).toDouble()).toFloat().coerceAtLeast(1e-6f)
        qx /= norm; qy /= norm; qz /= norm; qw /= norm
        if (qw < 0f) {
            qx = -qx; qy = -qy; qz = -qz; qw = -qw
        }
        return floatArrayOf(qx, qy, qz, qw)
    }

    private fun createEvent(sensor: Sensor, values: FloatArray): SensorEvent? = try {
        (sensorEventConstructor?.newInstance(values.size) as? SensorEvent)?.apply {
            this.sensor = sensor; this.accuracy = 3; this.timestamp = SystemClock.elapsedRealtimeNanos()
            System.arraycopy(values, 0, this.values, 0, values.size)
        }
    } catch (_: Throwable) { null }
}
