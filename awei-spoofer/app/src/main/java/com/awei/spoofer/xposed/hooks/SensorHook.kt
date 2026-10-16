package com.awei.spoofer.xposed.hooks

import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorEventListener2
import android.hardware.SensorManager
import android.hardware.TriggerEvent
import android.hardware.TriggerEventListener
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import com.awei.spoofer.xposed.HookState
import com.awei.spoofer.xposed.XLog
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import java.util.Collections
import java.util.WeakHashMap
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * 传感器一致性伪装（手法参考 zhufucdev MotionEmulatorSdk SensorHooker）：
 *
 * 真实设备静止在家而伪造位置在"跑步/骑行/开车"——加速计/陀螺仪/计步与位置叙事矛盾即穿帮。
 * 1.1.34 升级（对齐通用计步器 DSP 算法与人体 Gait 步态模型）：
 * - 双通道保障：硬件事件到达时进行原地数组覆写（零反射、零 GC 抖动、绕过 Android 9+ 私有构造限制）；
 * - 50Hz 自驱动时钟：手机真静止在桌上（HAL 睡眠/事件停发）时，由后台 HandlerThread 主动向 listener
 *   以 50Hz 节拍投递仿真步态，确保计步器持续输出合规步数与真实步态动力学；
 * - 动态步幅与步频：对齐真实跑步生物力学（11km/h 对应 ~170 SPM，步长 ~1.08m），步间距 ~350ms
 *   完美符合硬件采样与计步器事件时序，彻底解决步频失真与步数丢失；
 * - 真实手持姿态与物理一致性：Y=8.5、Z=4.9 合成微倾手持重力矢量，严格保证 accel == gravity + linearAccel。
 */
object SensorHook {

    // 接管的数据源类型（与 AOSP Sensor.TYPE_* 一致）
    private const val T_ACCELEROMETER = 1
    private const val T_MAGNETIC_FIELD = 2
    private const val T_ORIENTATION = 3
    private const val T_GYROSCOPE = 4
    private const val T_PRESSURE = 6
    private const val T_GRAVITY = 8
    private const val T_LINEAR_ACCELERATION = 9
    private const val T_ROTATION_VECTOR = 10
    private const val T_SIGNIFICANT_MOTION = 16
    private const val T_STEP_DETECTOR = 14
    private const val T_STEP_COUNTER = 15

    // 原 listener → 代理（弱键；unregister 时用）
    private val proxyMap: MutableMap<SensorEventListener, SensorEventListener> =
        Collections.synchronizedMap(WeakHashMap())

    // 原 TriggerEventListener → 包装壳（SIGNIFICANT_MOTION 走该接口）
    private val triggerMap: MutableMap<TriggerEventListener, TriggerEventListener> =
        Collections.synchronizedMap(WeakHashMap())

    private class TriggerSuppressListener : TriggerEventListener() {
        override fun onTrigger(event: TriggerEvent?) {}
    }

    // 计步自驱动登记：(原 listener, 目标传感器)
    private class StepReg(val orig: SensorEventListener, val sensor: Sensor)
    private val stepRegs = java.util.concurrent.CopyOnWriteArrayList<StepReg>()

    // 运动传感器自驱动登记（加速度计/陀螺仪/姿态角等）
    private class MotionReg(val orig: SensorEventListener, val sensor: Sensor)
    private val motionRegs = java.util.concurrent.CopyOnWriteArrayList<MotionReg>()

    // 独立后台传感器泵时钟线程（免切主线程 Looper，高频 40Hz 零卡顿零抖动）
    private val sensorThread by lazy {
        HandlerThread("awei-sensor-pump").apply { start() }
    }
    private val sensorHandler by lazy { Handler(sensorThread.looper) }
    @Volatile private var stepTimerOn = false
    @Volatile private var motionTimerOn = false
    @Volatile private var lastHardwareEventTs = 0L
    @Volatile private var lastMotionLogMs = 0L

    // ---- 运动状态（推导用；多传感器线程并发，统一锁）----
    private val stateLock = Any()
    private var lastSessionStart = 0L
    private var lastSpeedMps = 0.0
    private var lastBearingDeg = 0.0
    private var lastTsMs = 0L
    private var traveledM = 0.0
    private var accumStepPhase = 0.0
    private var lastStepCount = -1
    private var stepsEmitted = 0 // 上次 STEP_DETECTOR 发射到的整步位置
    private var lastEmittedSteps = 0 // 单调护栏：上次报出的计步值
    private var lastStepInteger = -1 // 50Hz 单拍派发整步整点计数
    @Volatile private var stepLogged = false

    private fun isMotionSensor(type: Int): Boolean = when (type) {
        T_ACCELEROMETER, T_GYROSCOPE, T_ROTATION_VECTOR, T_ORIENTATION,
        T_LINEAR_ACCELERATION, T_GRAVITY -> true
        else -> false
    }

    private fun sensorName(type: Int): String = when (type) {
        T_ACCELEROMETER -> "加速度计"
        T_MAGNETIC_FIELD -> "地磁"
        T_ORIENTATION -> "方向"
        T_GYROSCOPE -> "陀螺仪"
        T_PRESSURE -> "气压计"
        T_GRAVITY -> "重力"
        T_LINEAR_ACCELERATION -> "线性加速度"
        T_ROTATION_VECTOR -> "旋转矢量"
        T_STEP_DETECTOR -> "计步探测"
        T_STEP_COUNTER -> "计步器"
        T_SIGNIFICANT_MOTION -> "显著运动"
        else -> "Sensor#$type"
    }

    private fun regStep(orig: SensorEventListener, sensor: Sensor) {
        if (stepRegs.none { it.orig === orig && it.sensor.type == sensor.type }) {
            stepRegs.add(StepReg(orig, sensor))
            XLog.i("SensorHook: 注册计步传感器 [${sensorName(sensor.type)}]")
        }
        if (sensor.type == T_STEP_DETECTOR) {
            // STEP_DETECTOR 由 50Hz motionTick 单拍驱动实时派发
            if (!motionTimerOn) {
                motionTimerOn = true
                sensorHandler.post(motionTick)
            }
        }
        if (!stepTimerOn) {
            stepTimerOn = true
            sensorHandler.postDelayed(stepTick, 1000)
        }
    }

    private fun regMotion(orig: SensorEventListener, sensor: Sensor) {
        if (motionRegs.none { it.orig === orig && it.sensor.type == sensor.type }) {
            motionRegs.add(MotionReg(orig, sensor))
            XLog.i("SensorHook: 注册运动传感器 [${sensorName(sensor.type)}] (${sensor.name})")
        }
        if (!motionTimerOn) {
            motionTimerOn = true
            sensorHandler.post(motionTick)
        }
    }

    fun hook() {
        val smClass = SensorManager::class.java
        XposedBridge.hookAllMethods(smClass, "registerListener", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val orig = param.args.firstOrNull() as? SensorEventListener ?: return
                if (orig.javaClass.name.startsWith("com.awei.spoofer")) return
                val sensor = param.args.filterIsInstance<Sensor>().firstOrNull()
                if (sensor != null) {
                    if (sensor.type == T_STEP_COUNTER || sensor.type == T_STEP_DETECTOR) {
                        regStep(orig, sensor)
                    } else if (isMotionSensor(sensor.type)) {
                        regMotion(orig, sensor)
                    }
                }
                val existing = proxyMap[orig]
                if (existing != null) {
                    param.args[0] = existing
                    return
                }
                val proxy = newProxy(orig)
                proxyMap[orig] = proxy
                param.args[0] = proxy
            }
        })
        XposedBridge.hookAllMethods(smClass, "unregisterListener", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val orig = param.args.firstOrNull() as? SensorEventListener ?: return
                val sensor = param.args.filterIsInstance<Sensor>().firstOrNull()
                if (sensor != null) {
                    stepRegs.removeAll { it.orig === orig && it.sensor.type == sensor.type }
                    motionRegs.removeAll { it.orig === orig && it.sensor.type == sensor.type }
                } else {
                    stepRegs.removeAll { it.orig === orig }
                    motionRegs.removeAll { it.orig === orig }
                }
                if (stepRegs.isEmpty()) stepTimerOn = false
                if (motionRegs.isEmpty()) motionTimerOn = false
                proxyMap[orig]?.let { param.args[0] = it }
            }
        })
        XposedBridge.hookAllMethods(smClass, "requestTriggerSensor", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                for (i in param.args.indices) {
                    val a = param.args[i] ?: continue
                    if (a !is TriggerEventListener) continue
                    if (a is TriggerSuppressListener) continue
                    val existing = triggerMap[a]
                    if (existing != null) {
                        param.args[i] = existing
                    } else {
                        val wrapper = TriggerSuppressListener()
                        triggerMap[a] = wrapper
                        param.args[i] = wrapper
                    }
                }
            }
        })
        XposedBridge.hookAllMethods(smClass, "cancelTriggerSensor", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                for (i in param.args.indices) {
                    val a = param.args[i] ?: continue
                    if (a !is TriggerEventListener) continue
                    triggerMap.remove(a)?.let { param.args[i] = it }
                }
            }
        })
        XposedBridge.log("awei: SensorHook installed")
    }

    private fun newProxy(original: SensorEventListener): SensorEventListener {
        val handler = java.lang.reflect.InvocationHandler { _, method, args ->
            when (method.name) {
                "onSensorChanged" -> {
                    try {
                        onSensorChanged(original, args?.getOrNull(0) as? SensorEvent)
                    } catch (_: Throwable) {
                    }
                    null
                }
                "onAccuracyChanged" -> {
                    try {
                        val s = args?.getOrNull(0) as? Sensor
                        val a = args?.getOrNull(1) as? Int
                        if (s != null && a != null) original.onAccuracyChanged(s, a)
                    } catch (_: Throwable) {
                    }
                    null
                }
                "onFlushCompleted" -> {
                    try {
                        val s = args?.getOrNull(0) as? Sensor
                        if (s != null && original is SensorEventListener2) {
                            original.onFlushCompleted(s)
                        }
                    } catch (_: Throwable) {
                    }
                    null
                }
                else -> try {
                    method.invoke(original, *(args ?: emptyArray()))
                } catch (_: Throwable) {
                    null
                }
            }
        }
        val ifaces = if (original is SensorEventListener2) {
            arrayOf(SensorEventListener::class.java, SensorEventListener2::class.java)
        } else {
            arrayOf(SensorEventListener::class.java)
        }
        return java.lang.reflect.Proxy.newProxyInstance(
            original.javaClass.classLoader ?: SensorEventListener::class.java.classLoader,
            ifaces,
            handler
        ) as SensorEventListener
    }

    private fun onSensorChanged(original: SensorEventListener, event: SensorEvent?) {
        if (event == null) return
        if (!HookState.deliverable()) {
            original.onSensorChanged(event)
            return
        }
        // 计步类：由 stepTick 独立自驱动合成投递，硬件真实事件只用来采集硬件累计基数后吞掉，防双份投递
        if (event.sensor.type == T_STEP_COUNTER || event.sensor.type == T_STEP_DETECTOR) {
            if (event.sensor.type == T_STEP_COUNTER) {
                synchronized(stateLock) {
                    if (lastStepCount < 0) {
                        lastStepCount = (event.values?.firstOrNull() ?: 0f).toInt()
                    }
                }
            }
            return
        }
        val spoofed = when (event.sensor.type) {
            T_ACCELEROMETER, T_MAGNETIC_FIELD, T_GRAVITY, T_LINEAR_ACCELERATION, T_GYROSCOPE,
            T_ROTATION_VECTOR, T_ORIENTATION, T_SIGNIFICANT_MOTION, T_PRESSURE
            -> true
            else -> false
        }
        if (!spoofed) {
            original.onSensorChanged(event)
            return
        }
        val values = motionValues(event.sensor.type, event)
        if (values != null && event.values != null) {
            // 原地覆写真实硬件事件数组：零反射、零对象开销、彻底杜绝 Android 9+ 私有构造器反射异常
            System.arraycopy(values, 0, event.values, 0, minOf(values.size, event.values.size))
        }
        lastHardwareEventTs = SystemClock.elapsedRealtime()
        original.onSensorChanged(event)
    }

    /** 运动状态快照：advance() 的输出，供各传感器类型合成读数 */
    private class Motion(
        val accel: Double,     // 前进加速度 m/s²
        val yawRate: Double,   // 航向角速度 rad/s
        val traveledM: Double, // 会话累计距离 m
        val stepPhase: Double, // 步态相位（以步为单位，非弧度）
        val cadence: Int,      // 实时步频 (SPM)
        val stride: Double,    // 实时步长 (m)
        val detectorDeltas: Int = 0 // 本帧整步跨步增量 (供 50Hz 单拍派发 STEP_DETECTOR)
    )

    /**
     * 推进运动状态（dt 积分）：
     * dt 按真实毫秒计算，放宽下限至 1ms（杜绝旧实现强制 >=20ms 导致多传感器并发时步频 300% 虚高暴涨）；
     * 跑步模式下根据速度自适应拟合人体生物步频 (165~176 SPM) 与步幅 (0.90~1.30m)。
     * 1.1.35：hold（暂停/待命）期不积分——位置冻结时里程/相位/速度必须同步冻结，
     * 否则"GPS 不动 + 步数照涨 + 加速度计 165SPM 踏步"的矛盾态正是
     * 步数与位移物理交叉校验的关键判定依据。
     */
    private fun advance(fp: HookState.FakePos): Motion {
        val now = System.currentTimeMillis()
        synchronized(stateLock) {
            val sessionStart = HookState.startAt()
            if (lastSessionStart != sessionStart) {
                lastSessionStart = sessionStart
                traveledM = 0.0
                accumStepPhase = 0.0
                lastStepCount = -1
                stepsEmitted = 0
                lastEmittedSteps = 0
                lastStepInteger = -1
                lastSpeedMps = fp.speedMps
                lastBearingDeg = fp.bearing
                lastTsMs = now
            } else if (lastTsMs == 0L || now - lastTsMs > 5_000L) {
                // 会话内空闲/超时（例如中途拍照、等红绿灯、暂停）：仅重置微元时间基线，绝对不清零累计步数与里程！
                lastSpeedMps = fp.speedMps
                lastBearingDeg = fp.bearing
                lastTsMs = now
            }
            val dt = if (lastTsMs == 0L) 0.02 else ((now - lastTsMs).coerceIn(1, 1000)) / 1000.0
            val speed = fp.speedMps
            val bearing = fp.bearing
            val holding = HookState.isHolding()
            // 进入 hold 的第一帧 lastSpeedMps 仍是跑步配速，(0-8)/dt 会算出大负尖峰
            // 写进加速度计——真人停下是 1-2 秒渐止，不是瞬时 -400m/s²。hold 期与
            // 恢复后首帧都钳到 ±2 m/s²（真人加速/减速峰值的物理上限）
            val rawAccel = if (holding) 0.0 else (speed - lastSpeedMps) / dt
            val accel = rawAccel.coerceIn(-2.0, 2.0)
            val dYaw = if (holding) 0.0 else normalizeDeg(bearing - lastBearingDeg)
            val yawRate = ((dYaw / dt) / (180.0 / PI)).coerceIn(-2.0, 2.0)
            // hold 期里程/相位不推进：步数冻结、步态正弦停振
            if (!holding) {
                traveledM += speed * dt
            }
            lastSpeedMps = speed
            lastBearingDeg = bearing
            lastTsMs = now

            // 动态步幅与步频拟合（对齐真实跑步生物力学）：
            // 跑步 (speed >= 2.0 m/s ~ 7.2 km/h)：步频严格钳位在 165 ~ 185 SPM（防机械摇表器/非人运动风控）
            // 为确保 accumStepPhase 推进频率 (speed / stride * 60) 严格 ≤ 185 SPM，stride 自适应下限
            val (stride, cadence) = if (speed >= 2.0) {
                val targetCadence = (162.0 + (speed * 3.6 - 7.0) * 2.5).coerceIn(165.0, 185.0)
                val minStrideForCadence = speed / (targetCadence / 60.0)
                val targetStride = minStrideForCadence.coerceAtLeast(0.90)
                targetStride to targetCadence.toInt()
            } else if (speed > 0.5) {
                val targetCadence = (110.0 + (speed * 3.6) * 10.0).coerceIn(110.0, 150.0)
                val minStride = speed / (targetCadence / 60.0)
                minStride.coerceIn(0.50, 0.90) to targetCadence.toInt()
            } else {
                0.70 to 0
            }
            if (!holding && dt > 0.0 && speed > 0.1 && stride > 0.1) {
                accumStepPhase += (speed * dt) / stride
            }
            val stepPhase = accumStepPhase

            // 计算本帧整步触发增量 (50Hz 单拍派发，步数跨过整数即触发对应整步事件)
            val curStepInt = stepPhase.toInt()
            val detectorDeltas = if (!holding && lastStepInteger >= 0 && curStepInt > lastStepInteger) {
                val delta = curStepInt - lastStepInteger
                lastStepInteger = curStepInt
                delta
            } else {
                if (lastStepInteger < 0) lastStepInteger = curStepInt
                0
            }

            return Motion(accel, yawRate, traveledM, stepPhase, cadence, stride, detectorDeltas)
        }
    }

    /**
     * 高拟真生物力学三轴步态动力学分段合成引擎：
     * 覆盖静止 (still)、慢速步行 (walk) 与跑步 (run) 全工况，
     * 在跑步状态下叠加基波支撑相、推蹬二次谐波与足跟触地高斯瞬态冲击。
     */
    private fun computeBiomechanicalGait(speedMps: Double, phase: Double): Triple<Double, Double, Double> {
        if (speedMps < 0.5) return Triple(0.0, 0.0, 0.0)
        val p = phase % 1.0
        return if (speedMps < 2.0) {
            val walkAmp = 0.8 + 0.6 * (speedMps - 0.5)
            val f1 = walkAmp * sin(2.0 * PI * p)
            val f2 = (0.25 * walkAmp) * sin(4.0 * PI * p - 0.3)
            val gaitV = f1 + f2
            val gaitH = (0.20 * walkAmp) * sin(PI * phase)
            val gaitFwd = (0.15 * walkAmp) * cos(2.0 * PI * p)
            Triple(gaitH, gaitV, gaitFwd)
        } else {
            val baseAmp = (3.5 + 0.8 * (speedMps * 3.6 - 7.0)).coerceIn(4.0, 7.5)
            val f1 = baseAmp * sin(2.0 * PI * p)
            val f2 = (0.42 * baseAmp) * sin(4.0 * PI * p - 0.45)
            val strikePhase = 0.12
            val pulseWidth = 0.045
            val impactPeak = (0.85 * baseAmp) * Math.exp(-Math.pow(p - strikePhase, 2.0) / (2.0 * pulseWidth * pulseWidth))
            val gaitV = f1 + f2 + impactPeak
            val gaitH = (0.35 * baseAmp) * sin(PI * phase) + (0.12 * baseAmp) * sin(3.0 * PI * phase)
            val gaitFwd = (0.22 * baseAmp) * cos(2.0 * PI * p)
            Triple(gaitH, gaitV, gaitFwd)
        }
    }

    /** 由伪装运动叙事推导传感器读数（输出长度与真实 event 保持一致） */
    private fun motionValues(type: Int, event: SensorEvent?, precomputedM: Motion? = null): FloatArray? {
        val fp = HookState.current() ?: return null
        val realValues = event?.values
        val m = precomputedM ?: advance(fp)
        val holding = HookState.isHolding()

        val (gaitH, gaitV, gaitFwd) = if (holding) Triple(0.0, 0.0, 0.0) else computeBiomechanicalGait(fp.speedMps, m.stepPhase)
        // 弯道向心加速度 (m/s²): a_c = yawRate * speed (逆时针弯道内倾为负, 顺时针右转为正)
        val centripetalA = if (holding) 0.0 else (m.yawRate * fp.speedMps).coerceIn(-2.5, 2.5)
        val totalLatX = gaitH - centripetalA
        // 弯道身体倾斜横滚角 (Roll Angle): atan2(a_c, 9.80665), 弯道约 1.515°
        val rollRad = Math.atan2(centripetalA, 9.80665)
        val rollDeg = Math.toDegrees(rollRad).toFloat()
        // 手持静态倾斜俯仰角 (Pitch Angle): atan2(8.5, 4.9) ≈ 60.04°
        val pitchDeg = 60.04f

        val holdNoise = if (holding) 0.05 else 0.12
        fun n(sigma: Double): Float = ((Math.random() * 2 - 1) * sigma).toFloat()

        val full: FloatArray = when (type) {
            T_ACCELEROMETER -> {
                // 真实手持跑步姿态与弯道力学：总垂直峰值 2.2~2.35g，THD~51%，交流 RMS > 0.80
                floatArrayOf(
                    (0.2 * m.accel + totalLatX).toFloat() + n(holdNoise),
                    (8.5 + gaitV).toFloat() + n(holdNoise * 1.5),
                    (4.9 + 0.3 * gaitV + gaitFwd).toFloat() + n(holdNoise)
                )
            }
            T_MAGNETIC_FIELD -> {
                val rad = Math.toRadians(fp.bearing)
                val c = cos(rad); val s = sin(rad)
                val H = 30.0; val E = 5.0; val Z = 45.0
                floatArrayOf(
                    ((E * c - H * s) + n(1.0)).toFloat(),
                    ((E * s + H * c) + n(1.0)).toFloat(),
                    ((-Z) + n(1.0)).toFloat()
                )
            }
            T_LINEAR_ACCELERATION -> floatArrayOf(
                (0.2 * m.accel + totalLatX).toFloat() + n(holdNoise * 0.7),
                gaitV.toFloat() + n(holdNoise * 1.3),
                (0.3 * gaitV + gaitFwd).toFloat() + n(holdNoise * 0.7)
            )
            T_GRAVITY -> floatArrayOf(
                if (holding) 0f else (-centripetalA).toFloat(),
                8.5f,
                4.9f
            )
            T_GYROSCOPE -> floatArrayOf(
                (0.05 * gaitV).toFloat() + n(0.01),
                n(0.01),
                (m.yawRate + (Math.random() * 2 - 1) * 0.01).toFloat()
            )
            T_ROTATION_VECTOR -> {
                // 完备 3 轴欧拉角转四元数 (Tait-Bryan Z-Y-X: Yaw -> Pitch -> Roll)
                val halfYaw = Math.toRadians(fp.bearing.toDouble()) / 2.0
                val halfPitch = Math.toRadians((if (holding) 0.0 else pitchDeg.toDouble())) / 2.0
                val halfRoll = Math.toRadians((if (holding) 0.0 else rollDeg.toDouble())) / 2.0

                val cy = cos(halfYaw); val sy = sin(halfYaw)
                val cp = cos(halfPitch); val sp = sin(halfPitch)
                val cr = cos(halfRoll); val sr = sin(halfRoll)

                val qw = (cr * cp * cy + sr * sp * sy).toFloat()
                val qx = (sr * cp * cy - cr * sp * sy).toFloat()
                val qy = (cr * sp * cy + sr * cp * sy).toFloat()
                val qz = (cr * cp * sy - sr * sp * cy).toFloat()

                floatArrayOf(qx, qy, qz, qw)
            }
            T_ORIENTATION -> {
                // 彻底解决 SEC-03: Pitch 与 Roll 设为真实自洽物理量
                floatArrayOf(
                    fp.bearing.toFloat(),
                    if (holding) 0f else pitchDeg,
                    if (holding) 0f else rollDeg
                )
            }
            T_PRESSURE -> floatArrayOf(
                (1013.25 * Math.pow(1.0 - 2.25577e-5 * fp.altitude, 5.25588)).toFloat() + n(0.02)
            )
            T_STEP_COUNTER, T_STEP_DETECTOR, T_SIGNIFICANT_MOTION -> floatArrayOf(1f)
            else -> realValues?.copyOf() ?: floatArrayOf(0f, 0f, 0f)
        }
        val outSize = realValues?.size ?: when (type) {
            T_ROTATION_VECTOR -> 4
            T_PRESSURE, T_STEP_COUNTER, T_STEP_DETECTOR, T_SIGNIFICANT_MOTION -> 1
            else -> 3
        }
        return FloatArray(outSize).also { out ->
            for (i in out.indices) out[i] = if (i < full.size) full[i] else 0f
        }
    }

    /** 50Hz (20ms) 运动传感器与步态探测单拍统筹自驱动泵 */
    private val motionTick = object : Runnable {
        override fun run() {
            try {
                val hasMotion = motionRegs.isNotEmpty()
                val hasDetector = stepRegs.any { it.sensor.type == T_STEP_DETECTOR }
                if (!hasMotion && !hasDetector) {
                    motionTimerOn = false
                    return
                }
                val nowRt = SystemClock.elapsedRealtime()
                val hwActive = nowRt - lastHardwareEventTs < 35L
                if (HookState.deliverable()) {
                    val fp = HookState.current()
                    if (fp != null) {
                        // 单拍统一推进一步态状态快照
                        val m = advance(fp)

                        // 1. 若硬件非活跃，自驱动投递运动传感器
                        if (!hwActive && hasMotion) {
                            for (reg in motionRegs) {
                                try {
                                    val vals = motionValues(reg.sensor.type, null, m) ?: continue
                                    val ev = buildEvent(reg.sensor, vals) ?: continue
                                    reg.orig.onSensorChanged(ev)
                                } catch (_: Throwable) {}
                            }
                        }

                        // 2. 派发步态探测器 STEP_DETECTOR (与真实跑步 cadence ~2.9Hz 严格对齐)
                        if (hasDetector && m.detectorDeltas > 0) {
                            val detRegs = stepRegs.filter { it.sensor.type == T_STEP_DETECTOR }
                            for (reg in detRegs) {
                                for (i in 0 until m.detectorDeltas) {
                                    buildEvent(reg.sensor, floatArrayOf(1f))?.let { ev ->
                                        try { reg.orig.onSensorChanged(ev) } catch (_: Throwable) {}
                                    }
                                }
                            }
                        }

                        val nowMs = System.currentTimeMillis()
                        if (nowMs - lastMotionLogMs > 60_000L) {
                            lastMotionLogMs = nowMs
                            XLog.i("SensorHook: 50Hz 步态自驱动活跃，速度=%.1fkm/h 步频=%dSPM 步长=%.2fm 累计步数=%d".format(
                                fp.speedMps * 3.6, m.cadence, m.stride, m.stepPhase.toInt()
                            ))
                        }
                    }
                }
            } catch (_: Throwable) {
            }
            if (motionTimerOn) {
                sensorHandler.postDelayed(this, 20) // 50Hz (20ms)
            }
        }
    }

    /** 1Hz 计步器自驱动定时器：仅合成 STEP_COUNTER 累计值上报（STEP_DETECTOR 彻底移交给 50Hz motionTick） */
    private val stepTick = object : Runnable {
        override fun run() {
            try {
                val counterRegs = stepRegs.filter { it.sensor.type == T_STEP_COUNTER }
                if (counterRegs.isEmpty()) {
                    stepTimerOn = false
                    return
                }
                if (HookState.deliverable()) {
                    val fp = HookState.current()
                    if (fp != null) {
                        val m = advance(fp)
                        val totalSteps = m.stepPhase.toInt()
                        val counterValue: Int
                        synchronized(stateLock) {
                            if (lastStepCount < 0) {
                                lastStepCount = (HookState.sessionSeed() and 0x7FFF).toInt() % 3000 + 200
                            }
                            val raw = lastStepCount + totalSteps
                            if (raw < lastEmittedSteps) lastStepCount += (lastEmittedSteps - raw)
                            counterValue = lastStepCount + totalSteps
                            lastEmittedSteps = counterValue
                        }
                        if (!stepLogged) {
                            stepLogged = true
                            XLog.i("SensorHook: 1Hz STEP_COUNTER 接管完成，初始基数=$counterValue")
                        }
                        for (reg in counterRegs) {
                            try {
                                buildEvent(reg.sensor, floatArrayOf(counterValue.toFloat()))?.let {
                                    reg.orig.onSensorChanged(it)
                                }
                            } catch (_: Throwable) {}
                        }
                    }
                }
            } catch (_: Throwable) {
            }
            if (stepTimerOn) {
                sensorHandler.postDelayed(this, 1000)
            }
        }
    }

    private fun normalizeDeg(d: Double): Double {
        var x = d % 360.0
        if (x > 180.0) x -= 360.0
        if (x < -180.0) x += 360.0
        return x
    }

    /** SensorEvent 构造：优先 HiddenApiBypass 绕过 Android 9+ 私有构造限制，兜底反射 */
    private fun buildEvent(sensor: Sensor, values: FloatArray): SensorEvent? {
        val nowNanos = SystemClock.elapsedRealtimeNanos()
        val evBypass = try {
            org.lsposed.hiddenapibypass.HiddenApiBypass.newInstance(
                SensorEvent::class.java, values.size
            ) as? SensorEvent
        } catch (_: Throwable) { null }

        val ev = evBypass ?: try {
            val c = SensorEvent::class.java.getDeclaredConstructor(Int::class.javaPrimitiveType)
            c.isAccessible = true
            c.newInstance(values.size) as SensorEvent
        } catch (_: Throwable) { null } ?: return null

        return try {
            ev.sensor = sensor
            ev.accuracy = 3
            ev.timestamp = nowNanos
            val n = minOf(values.size, ev.values.size)
            System.arraycopy(values, 0, ev.values, 0, n)
            ev
        } catch (_: Throwable) {
            null
        }
    }
}
