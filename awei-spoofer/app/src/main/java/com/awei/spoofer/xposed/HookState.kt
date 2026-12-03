package com.awei.spoofer.xposed

import com.awei.spoofer.data.HookConfigStore
import com.awei.spoofer.track.GpsJitter
import com.awei.spoofer.track.ReplayData
import com.awei.spoofer.track.RoutePlanner
import com.awei.spoofer.track.TrackMath

/**
 * Hook 进程内状态：配置加载 + 当前伪造位置计算。
 * 线程安全：apply 在后台线程调用，current 在任意线程调用。
 */
object HookState {

    @Volatile
    var active: Boolean = false
        private set

    /**
     * 伪装是否真正可交付（enabled 且当前能算出伪造位置）——全部叙事类 hook 的统一门禁。
     * 判"是否伪装"一律用本函数：裸 enabled 标志会在路线缺失等场景形成
     * "真实 GPS + 自洽假环境"的半伪装矛盾态（交叉验证即穿帮）。
     * current() 有秒级缓存，高频 hook 调用开销可忽略。
     */
    fun deliverable(): Boolean = try {
        current() != null
    } catch (t: Throwable) {
        false
    }

    fun startAt(): Long = cfg?.startAt ?: 0L
    fun isGcjSource(): Boolean = cfg?.gcj != false
    val currentCfg: HookConfigStore.HookCfg? get() = cfg

    @Volatile
    private var cfg: HookConfigStore.HookCfg? = null

    @Volatile
    private var route: List<TrackMath.Pt> = emptyList()

    // 1.1.43 回放模式（路线B 真数据基线）：Hook 进程内懒加载的录制基线
    // （经 SpooferProvider openFile(replay_baseline?name=) 取流），按文件名缓存
    @Volatile
    private var replayData: ReplayData? = null
    @Volatile
    private var replayFileLoaded: String? = null

    // Hook 端漂移模拟：seed 随机——此前固定 42L，每个会话/每个进程的漂移序列完全相同，
    // 风控做跨会话统计能看出"噪声轨迹一模一样"；同秒位置一致性由秒级缓存保证，不依赖 seed
    private var jitter = GpsJitter(0L)

    // 防自爆生理学硬熔断网关状态（进程内单例守护）
    private var lastDeliveredPos: FakePos? = null
    private var lastDeliveredTsMs: Long = 0L
    private var lastSessionStartAt: Long = 0L

    fun apply(json: String?) {
        val c = HookConfigStore.parse(json)
        synchronized(this) {
            // 周期刷新读到完全相同的配置时跳过：否则 AR(1) 漂移随每次刷新重置，
            // 伪造位置在精度圈内跳一下（真机 GPS 不会这样跳），缓存也随之失效
            if (c == cfg) return
            cfg = c
            // 1.1.44 起 mode=2（回放）也可带路线：画线路径作为几何覆盖，
            // 实录基线只出动力学（速度曲线+传感器波形）——几何×动力学解耦
            route = if ((c?.mode == 1 || c?.mode == 2) && c.route.size >= 2) TrackMath.densify(c.route) else emptyList()
            active = c?.enabled == true
            // 1.1.48：基线文件名变更也清缓存（A→B 切换不再短暂吐旧基线）
            if (c == null || c.mode != 2 || c.replayFile != replayFileLoaded) {
                replayData = null
                replayFileLoaded = null
            }
            if (c?.mode == 2 && c.enabled && replayData == null) {
                preloadReplay(c) // 配置落地即后台预热（新配置/缓存刚清都覆盖），不等首个 getter 进来
            }
            // 1.1.14 纯函数漂移：seed=startAt（与主 App TrackEngine 同源同序列——
            // 旧随机种子两进程各一条 AR(1) 序列 = 两 App 显示点错位的根因）
            jitter = GpsJitter(c?.startAt ?: System.currentTimeMillis())
            // 配置变更后位置缓存失效
            cacheElapsed = Double.NaN
            cachePos = null
            if (c?.startAt != lastSessionStartAt) {
                lastDeliveredPos = null
                lastDeliveredTsMs = 0L
                lastSessionStartAt = c?.startAt ?: 0L
            }
        }
    }

    data class FakePos(
        val lat: Double,
        val lng: Double,
        val bearing: Double,
        val speedMps: Double,
        val altitude: Double,
    )

    // 位置计算缓存：getLatitude 等被目标 App 高频调用（每帧多次），
    // dist 在同一秒内不变，缓存避免每帧 O(n) 插值
    @Volatile
    private var cacheElapsed: Double = Double.NaN

    @Volatile
    private var cachePos: FakePos? = null

    // 整体同步：多个线程同时进缓存未命中分支会各自推进 AR(1) 漂移状态，
    // 同一秒内不同线程拿到不同坐标（自相矛盾）。锁开销远小于插值计算
    @Synchronized
    fun current(): FakePos? {
        val c = cfg ?: return null
        if (!active) return null
        val nowMs = System.currentTimeMillis()
        val elapsedMs = com.awei.spoofer.track.TrackMath.elapsedMs(
            nowMs, c.startAt, c.holdAtMs, c.holdAccumMs
        ).coerceAtLeast(0.0)
        val phase = c.startAt / 1000.0
        val tSec = elapsedMs / 1000.0
        val altitude = TrackMath.altitudeAt(tSec, phase)
        if (c.mode == 2) {
            // 回放模式（1.1.43 路线B / 1.1.44 几何×动力学解耦）：
            // 纯圈回放（实录几何）或沿画线路径按实录速度曲线推进（resolvePos）。
            // 1.1.51：解耦模式下手绘路线若为 GCJ-02 需走 toWgs 反算真实 GPS 物理坐标；
            // 纯圈回放（无手绘路线）坐标来自设备 GPS 原生 WGS-84，直接吐出。
            // 目标里程/线性路径到头 冻结在终点（terminalHold 语义）。漂移仍走既有 AR(1)
            // 1.1.78：**消灭兜底，坐标只认实录基线一条路**（回到 1.1.72 语义）。
            // 11-20（1.1.72）与 11-22（1.1.76）同机对比是决定性证据：
            //   11-20 含 3 次暂停仍通过，`回放基线未就绪` 出现 **0 次**（1.1.72 无此分支）；
            //   11-22 `回放基线未就绪` 出现 **31 次**，每次暂停命中 → 位置跳变 → 判定失败。
            // 1.1.73~1.1.77 五轮都在调兜底参数（速度 10→12.5、hold 走兜底/走实录、加锚点），
            // 但**只要兜底存在就有切换时刻，就一定跳**。兜底是 1.1.73 为了修一个
            // 实际不存在的问题（空窗丢定位）而引入的——11-16 那次 14s 空窗整跑照样
            // 完成既定里程且过了路径终点，因为 App 侧 MockLocationEngine 全程 2Hz
            // 向系统 test provider 注入，腾讯 SDK 的 GPS 支路读的就是它。
            // 故此处未就绪时只吐缓存（同源、位置冻结）或 null，绝不自行推进。
            val rd = ensureReplay(c) ?: return cachePos
            if (elapsedMs == cacheElapsed && cachePos != null) return cachePos
            val warped = replayWarpedSecOf(c, elapsedMs)
            val progress = rd.distanceAt(warped)
            val atTarget = progress >= c.replayTargetM
            val routeEnd = route.size >= 2 && !c.loop && progress >= route.last().cumDistM
            val frozen = atTarget || routeEnd || isHolding()
            val s = rd.resolvePos(route.takeIf { it.size >= 2 }, c.loop, warped, frozen)
            // 1.1.74：冻结态漂移归零——GpsJitter 用壁钟 tSec()，身份核验致
            // 宿主子进程重启后缓存清空、漂移重算出不同偏移 → 位置跳 1~3m
            // → 宿主路线断层。静止就静止到底（踩坑 #104 同源），行进态照常有漂移
            val (dLat, dLng) = if (frozen) Pair(0.0, 0.0) else jitter.offsetMeters(6.0, s.lat)
            val rawPos = if (route.size >= 2) {
                toWgs(c, s.lat + dLat, s.lng + dLng, s.bearing, s.speedMps, s.altitude)
            } else {
                FakePos(s.lat + dLat, s.lng + dLng, s.bearing, s.speedMps, s.altitude)
            }
            var firewalled = applyFirewall(rawPos, nowMs, frozen)
            cacheElapsed = elapsedMs
            cachePos = firewalled
            return firewalled
        }
        if (c.mode == 1) {
            // 路线模式但路线缺失（解析失败/点数不足）：不伪装，
            // 避免 fallback 到 lat/lng=0 的 (0,0) 海上坐标
            if (route.isEmpty()) return null
            if (elapsedMs == cacheElapsed && cachePos != null) return cachePos
            val baseMps = c.speedKmh / 3.6
            val dist = TrackMath.distanceTraveled(baseMps, c.variable, tSec, phase) + c.distOffsetM
            val total = route.last().cumDistM
            // 1.1.16 线形单向（单向路径场景）：首尾差距极大的"一条线"不回卷，到终点
            // 原地保持；判定压过 loop 开关（TrackMath.isLinearRoute 纯函数，与
            // TrackEngine.emit 同源同判定——两 App 看到的都是"到头停住"）
            val effectiveLoop = c.loop && !TrackMath.isLinearRoute(route)
            val isTerminalStop = !effectiveLoop && dist >= total
            val rawPos: FakePos = if (isTerminalStop) {
                // 轨迹完成：保持终点（静态），不停止 hook
                val p = TrackMath.positionAt(route, total, loop = false) ?: return null
                val (dLat, dLng) = Pair(0.0, 0.0) // 1.1.74 冻结态漂移归零
                toWgs(c, p.first + dLat, p.second + dLng, p.third, 0.0, altitude)
            } else {
                val p = TrackMath.positionAt(route, dist, loop = effectiveLoop) ?: return null
                val (dLat, dLng) = if (isHolding()) Pair(0.0, 0.0) else jitter.offsetMeters(6.0, p.first)
                toWgs(
                    c, p.first + dLat, p.second + dLng, p.third,
                    jitter.jitterSpeed(TrackMath.speedNow(baseMps, c.variable, tSec, phase, c.holdAtMs)),
                    altitude
                )
            }
            val firewalled = applyFirewall(rawPos, nowMs, isHolding() || isTerminalStop)
            cacheElapsed = elapsedMs
            cachePos = firewalled
            return firewalled
        } else {
            if (cachePos != null && cacheElapsed == elapsedMs) return cachePos
            // 1.1.74 固定点模式同样冻结态漂移归零（holdingOrStopped 恒 true）
            val rawPos = toWgs(c, c.lat, c.lng, 0.0, 0.0, altitude)
            val firewalled = applyFirewall(rawPos, nowMs, holdingOrStopped = true)
            cacheElapsed = elapsedMs
            cachePos = firewalled
            return firewalled
        }
    }

    private fun applyFirewall(cand: FakePos, nowMs: Long, holdingOrStopped: Boolean): FakePos {
        val finalSpeed = if (holdingOrStopped || cand.speedMps <= 0.1) 0.0 else cand.speedMps
        val last = lastDeliveredPos
        val lastTs = lastDeliveredTsMs
        val cStartAt = cfg?.startAt ?: 0L

        if (last == null || lastTs == 0L || cStartAt != lastSessionStartAt) {
            val safePos = cand.copy(speedMps = finalSpeed)
            lastDeliveredPos = safePos
            lastDeliveredTsMs = nowMs
            lastSessionStartAt = cStartAt
            return safePos
        }

        val dt = ((nowMs - lastTs).coerceAtLeast(0L)) / 1000.0
        val maxDist = 50.0 + 7.78 * dt
        val deltaD = RoutePlanner.haversineM(last.lat, last.lng, cand.lat, cand.lng)

        val clampedPos = if (deltaD > maxDist && deltaD > 1e-4) {
            val ratio = (maxDist / deltaD).coerceIn(0.0, 1.0)
            val safeLat = last.lat + (cand.lat - last.lat) * ratio
            val safeLng = last.lng + (cand.lng - last.lng) * ratio
            val safeBearing = RoutePlanner.bearingDeg(last.lat, last.lng, cand.lat, cand.lng).toDouble()
            val safeSpeed = if (holdingOrStopped) 0.0 else minOf(finalSpeed, 7.78)
            FakePos(safeLat, safeLng, safeBearing, safeSpeed, cand.altitude)
        } else {
            cand.copy(speedMps = finalSpeed)
        }

        lastDeliveredPos = clampedPos
        lastDeliveredTsMs = nowMs
        return clampedPos
    }

    /**
     * SSOT 统一连续累计里程（米）：
     * 与 TrackEngine.emit 同源同公式，供 SensorHook 及各外发渠道作为唯一真理源投影步数与相位。
     */
    fun currentDistanceM(): Double {
        val c = cfg ?: return 0.0
        if (!active) return 0.0
        val elapsedMs = TrackMath.elapsedMs(
            System.currentTimeMillis(), c.startAt, c.holdAtMs, c.holdAccumMs
        ).coerceAtLeast(0.0)
        if (c.mode == 2) {
            val rd = replayData ?: return 0.0
            var d = rd.distanceAt(replayWarpedSecOf(c, elapsedMs))
            // 线性画线路径比目标短：进度到路径终点封顶（位置已冻结，里程不能继续空涨）
            if (route.size >= 2 && !c.loop) d = minOf(d, route.last().cumDistM)
            return minOf(d, c.replayTargetM)
        }
        if (c.mode != 1) return 0.0
        val phase = c.startAt / 1000.0
        val tSec = elapsedMs / 1000.0
        val baseMps = c.speedKmh / 3.6
        val dist = TrackMath.distanceTraveled(baseMps, c.variable, tSec, phase) + c.distOffsetM
        if (route.isNotEmpty()) {
            val total = route.last().cumDistM
            val effectiveLoop = c.loop && !TrackMath.isLinearRoute(route)
            if (!effectiveLoop && dist >= total) return total
        }
        return dist
    }

    /**
     * 伪随机种子时间锚：随会话不同（startAt 不同）、随整秒变化（elapsedSec 不同）、
     * 同秒内一致——供 GnssStatus 等需要"确定性但去指纹"的伪造共享同一时间基准，
     * 避免各 getter 各自 Math.random() 导致同一次读数内卫星字段不自洽。未激活或
     * 无配置时返 0（调用方应已被 deliverable() 门禁挡住）。
     */
    fun fakerSeed(): Long {
        val c = cfg ?: return 0L
        if (!active) return 0L
        val elapsedSec = (com.awei.spoofer.track.TrackMath.elapsedMs(
            System.currentTimeMillis(), c.startAt, c.holdAtMs, c.holdAccumMs
        ) / 1000.0).toLong().coerceAtLeast(0L)
        return c.startAt.toLong() xor (elapsedSec * 0x9E3779B1L)
    }

    /**
     * 会话时间锚（startAt）：供"会话内必须恒定、跨会话/跨用户必须不同"的派生值使用
     * （四源偏移、假 AP/BSSID/MAC、基站 LAC/CID 等结构性身份）。与 fakerSeed() 的区别：
     * fakerSeed 每秒变（卫星等数据要逐秒抖动去指纹），sessionSeed 整场会话恒定
     * （结构身份逐秒变反而是指纹）。未配置时返 0。
     */
    fun sessionSeed(): Long = cfg?.startAt ?: 0L

    /**
     * 暂停/待命中（holdAtMs>0）或终点保持中：
     * SensorHook 等状态型合成器据此停发运动波形、冻结步数。
     * 纯函数/读取 cfg 快照，任意线程安全。
     */
    fun isHolding(): Boolean {
        val c = cfg ?: return false
        if (c.holdAtMs > 0L) return true
        if (c.mode == 2) {
            val rd = replayData ?: return false
            val elapsedMs = TrackMath.elapsedMs(
                System.currentTimeMillis(), c.startAt, c.holdAtMs, c.holdAccumMs
            ).coerceAtLeast(0.0)
            val d = rd.distanceAt(replayWarpedSecOf(c, elapsedMs))
            return d >= c.replayTargetM ||
                (route.size >= 2 && !c.loop && d >= route.last().cumDistM)
        }
        if (c.mode == 1 && route.isNotEmpty()) {
            val elapsedMs = TrackMath.elapsedMs(
                System.currentTimeMillis(), c.startAt, c.holdAtMs, c.holdAccumMs
            ).coerceAtLeast(0.0)
            val phase = c.startAt / 1000.0
            val tSec = elapsedMs / 1000.0
            val baseMps = c.speedKmh / 3.6
            val dist = TrackMath.distanceTraveled(baseMps, c.variable, tSec, phase) + c.distOffsetM
            val total = route.last().cumDistM
            val effectiveLoop = c.loop && !TrackMath.isLinearRoute(route)
            if (!effectiveLoop && dist >= total) return true
        }
        return false
    }

    // ---- 回放模式公共 API（1.1.43，SensorHook 换源等消费方）----

    /** 当前配置是否为回放模式（基线未必已加载完成，未加载时消费方回落既有合成路径） */
    fun isReplay(): Boolean = cfg?.mode == 2 && active

    /** 当前 warped 回放秒（hold 感知 + 目标里程冻结）——与 current() 严格同一时间轴 */
    fun replayWarpedSec(): Double {
        val c = cfg ?: return 0.0
        val elapsedMs = TrackMath.elapsedMs(
            System.currentTimeMillis(), c.startAt, c.holdAtMs, c.holdAccumMs
        ).coerceAtLeast(0.0)
        return replayWarpedSecOf(c, elapsedMs)
    }

    private fun replayWarpedSecOf(c: HookConfigStore.HookCfg, elapsedMs: Double): Double {
        val rd = replayData ?: return 0.0
        var warped = elapsedMs / 1000.0 * c.replayFactor
        if (rd.distanceAt(warped) >= c.replayTargetM) warped = rd.timeAtDistance(c.replayTargetM)
        return warped
    }

    /** 无状态取 ≤当前 warped 的最近传感器样本（SensorHook 代理覆写硬件事件用） */
    fun replayLatest(type: Int): FloatArray? =
        replayData?.latestSensor(type, replayWarpedSec())

    /** 增量吐 (上次, 当前 warped] 窗内传感器样本（SensorHook 泵逐样本回放用） */
    fun pollReplaySensors(): Map<Int, List<FloatArray>>? =
        replayData?.pollSensors(replayWarpedSec())

    // ---- 回放基线装载（1.1.48 重构：后台单飞，绝不占用调用线程）----
    // 1.1.47 实测（小米6）：current() 会被目标 App 主线程高频调用（地图渲染每帧多次
    // getter），而装载 = provider IPC（挂后台时叠加系统对后台进程的调度延迟，单次 2~3s）
    // + gzip 全量解析——同步做直接把宿主主线程卡成 ANR（"宿主无响应"，主进程/子进程
    // 每 25~30s 死一轮，日志 242 次重试风暴）。另修 PFD 生命周期坑：
    // FileInputStream(pfd.fileDescriptor) 不持有 pfd 引用，秒级解析期间 pfd 被 GC
    // 终结器 close → read EBADF（App 侧不走 PFD 所以无此问题）——改
    // AutoCloseInputStream（持有 pfd 引用，随流关闭恰好一次）。
    private val replayLoaderHandler by lazy {
        android.os.HandlerThread("pool-2-thread").apply { start() }
            .let { android.os.Handler(it.looper) }
    }
    @Volatile private var replayLoading = false
    @Volatile private var replayLastFailElapsed = 0L

    /** 预热：mode=2 配置落地即触发后台装载，首个 getter 进来时多半已就绪 */
    fun preloadReplay(c: HookConfigStore.HookCfg) {
        scheduleReplayLoad(c.replayFile)
    }

    private fun scheduleReplayLoad(name: String) {
        if (name.isBlank()) return
        if (replayData != null || replayLoading) return
        if (android.os.SystemClock.elapsedRealtime() - replayLastFailElapsed < 30_000L) return
        replayLoading = true
        replayLoaderHandler.post {
            try {
                if (replayData != null) return@post
                if (cfg?.replayFile != name) return@post // 配置已切走：丢弃过期装载
                // 目标 App 进程内取 Context：走 ActivityThread.currentApplication 反射
                //（AndroidAppHelper 在本编译环境下解析不到，反射等价且不引额外依赖）
                val ctx = Class.forName("android.app.ActivityThread")
                    .getDeclaredMethod("currentApplication").let { m ->
                        m.isAccessible = true
                        m.invoke(null) as? android.content.Context
                    }
                if (ctx == null) {
                    replayLastFailElapsed = android.os.SystemClock.elapsedRealtime()
                    return@post
                }
                val uri = android.net.Uri.parse(
                    "content://${HookConfigStore.AUTHORITY}/replay_baseline?name=$name"
                )
                val pfd = ctx.contentResolver.openFileDescriptor(uri, "r")
                if (pfd == null) {
                    replayLastFailElapsed = android.os.SystemClock.elapsedRealtime()
                    XLog.w("回放基线取流失败 $name（provider 未返回 fd）")
                    return@post
                }
                val err = StringBuilder()
                val rd = ReplayData.load(
                    android.os.ParcelFileDescriptor.AutoCloseInputStream(pfd), err
                )
                if (rd != null && cfg?.replayFile == name) {
                    replayData = rd
                    replayFileLoaded = name
                    XLog.i("回放基线装载完成 $name（后台单飞）")
                } else if (rd == null) {
                    replayLastFailElapsed = android.os.SystemClock.elapsedRealtime()
                    XLog.w("回放基线解析失败 $name: ${if (err.isEmpty()) "GPS帧不足" else err}")
                }
            } catch (t: Throwable) {
                replayLastFailElapsed = android.os.SystemClock.elapsedRealtime()
                XLog.w("回放基线装载异常 $name: ${t.javaClass.simpleName}: ${t.message}")
            } finally {
                replayLoading = false
            }
        }
    }

    /**
     * current() 的回放取数门：只读缓存并按需触发后台装载，**绝不在调用线程装载**
     * （装载含 provider IPC + 秒级解析，主线程同步做=宿主 ANR）。
     * 未就绪返 null（fail-closed：不回落合成；系统级 test provider 注入仍在，
     * 短暂窗口由 App 侧注入兜位）。
     */
    private fun ensureReplay(c: HookConfigStore.HookCfg): ReplayData? {
        val name = c.replayFile
        if (name.isBlank()) return null
        replayData?.let { return it }
        scheduleReplayLoad(name)
        return null
    }

    /** 配置里的坐标是"视觉坐标"（高德源=GCJ-02），输出给 App 前统一反算 WGS-84 */
    private fun toWgs(c: HookConfigStore.HookCfg, lat: Double, lng: Double,
                      bearing: Double, speedMps: Double, altitude: Double): FakePos {
        if (!c.gcj) return FakePos(lat, lng, bearing, speedMps, altitude)
        val (wLat, wLng) = try {
            com.awei.spoofer.track.CoordUtil.gcjToWgs(lat, lng)
        } catch (t: Throwable) {
            Pair(lat, lng)
        }
        return FakePos(wLat, wLng, bearing, speedMps, altitude)
    }
}
