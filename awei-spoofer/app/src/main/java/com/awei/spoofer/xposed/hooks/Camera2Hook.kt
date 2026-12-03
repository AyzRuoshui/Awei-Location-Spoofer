package com.awei.spoofer.xposed.hooks

import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.media.ImageReader
import android.view.Surface
import com.awei.spoofer.camera.StreamManager
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import java.util.Collections
import java.util.WeakHashMap

/**
 * Camera2 Hook v2（中转方案）：
 *
 * BufferQueue 的 Surface 只允许一个 producer：真实相机在 createCaptureSession 时
 * 就会连接 app 传入的输出面，我们再直接往同一 Surface 解码渲染必然失败。
 *
 * 因此 createCaptureSession 时对输出面分类处理：
 * - ImageReader 创建的 surface（拍照 JPEG / 分析 YUV）：保持原样交给真实相机，
 *   帧内容由 ImageHook 在读取端替换（避免真实取景画面泄露）
 * - 其余 surface（SurfaceTexture 预览、编码输入等）：替换为自建 RGBA 中转面，
 *   真实相机渲染到中转面（被我们占用），视频帧经中转线程绘制到原目标面
 */
object Camera2Hook {

    // 目标 App 自建的 ImageReader 输出面（弱引用防泄漏）
    private val readerSurfaces: MutableMap<Surface, Boolean> =
        Collections.synchronizedMap(WeakHashMap())

    // 1.1.88：**JPEG** 类型的 reader 面（读取端由 ImageHook 换 buffer，可安全直连真实相机），
    // 与 YUV/PRIVATE 分析流区分开——后者读取端不换 buffer，直连就等于把真实画面交给 App。
    private val jpegReaderSurfaces: MutableMap<Surface, Boolean> =
        Collections.synchronizedMap(WeakHashMap())

    // 我们自建的 drain reader 输出面（真实相机渲入、帧丢弃）。
    // ImageHook 据此跳过抽帧（drain 每帧都 acquire，若触发 JPEG 抽帧会拖垮中转线程）
    private val drainSurfaces: MutableMap<Surface, Boolean> =
        Collections.synchronizedMap(WeakHashMap())

    // 内部自建的解码/中转 reader 输出面（视频解码渲入、我们自己的线程读帧）：
    // 与 drain 同理，ImageHook 的 ensureJpeg 对它们是纯浪费（每帧一次 10-30ms
    // JPEG 压缩白做，还占 frameLock 挤掉绘制帧）。建成后由持有方登记进来
    private val internalSurfaces: MutableMap<Surface, Boolean> =
        Collections.synchronizedMap(WeakHashMap())

    // 原预览 Surface 到中转虚拟 Surface 映射（弱引用），供 CaptureRequest.Builder 对称替换
    private val surfaceProxyMap: MutableMap<Surface, Surface> =
        Collections.synchronizedMap(WeakHashMap())

    fun isDrainSurface(s: Surface): Boolean = try {
        drainSurfaces.containsKey(s)
    } catch (t: Throwable) {
        false
    }

    fun registerInternalSurface(s: Surface) {
        try {
            internalSurfaces[s] = true
        } catch (t: Throwable) {
        }
    }

    /** drain 面 + 内部解码/中转面：ImageHook 的 acquire 抽帧全部跳过 */
    fun isInternalSurface(s: Surface): Boolean = try {
        internalSurfaces.containsKey(s) || drainSurfaces.containsKey(s)
    } catch (t: Throwable) {
        false
    }

    // 建会话家族统一处理（抽象类声明与运行时 impl 类共用同一 hook 实例；
    // 重复触发无害——输出面替换是幂等的：drain/reader 面第二次进来原样保留）
    // 1.1.88：补 createExtensionSession（API 31+ 扩展会话，走同一 Surface 家族，
    // 漏掉时相机可绕过替换直连真实输出面）
    private val sessionNames = arrayOf(
        "createCaptureSession",
        "createCaptureSessionByOutputConfigurations",
        "createConstrainedHighSpeedCaptureSession",
        "createReprocessableCaptureSession",
        "createReprocessableCaptureSessionByConfigurations",
        "createExtensionSession"
    )

    private val sessionHook = object : XC_MethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) {
            if (!StreamManager.cameraActive) return
            for (i in param.args.indices) {
                val a = param.args[i] ?: continue
                when (a) {
                    is List<*> -> param.args[i] = replaceOutputs(a)
                    is android.hardware.camera2.params.SessionConfiguration -> replaceSessionConfig(a)
                }
            }
        }
    }

    private val deviceCloseHook = object : XC_MethodHook() {
        override fun beforeHookedMethod(param: MethodHookParam) {
            StreamManager.stopAll()
            surfaceProxyMap.clear()
        }
    }

    // 已补挂运行时 hook 的设备类（防重复 hook 导致回调翻倍）
    private val hookedDeviceClasses: MutableSet<Class<*>> = Collections.synchronizedSet(HashSet())

    fun hook() {
        hookNewReader()
        hookCreateCaptureSession()
        hookCaptureRequest()
        hookClose()
        hookDeviceImplByName()
        hookSessionImplByName()
        hookOpenCamera()
        XposedBridge.log("awei: Camera2Hook v2 installed")
    }

    private fun hookCaptureRequest() {
        val crb = android.hardware.camera2.CaptureRequest.Builder::class.java
        for (name in arrayOf("addTarget", "removeTarget")) {
            try {
                XposedBridge.hookAllMethods(crb, name, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val s = param.args.firstOrNull() as? Surface ?: return
                        surfaceProxyMap[s]?.let { proxy ->
                            param.args[0] = proxy
                        }
                    }
                })
            } catch (t: Throwable) {
            }
        }
    }

    private fun hookCreateCaptureSession() {
        // 全部建会话入口：普通/List、旧版 ByOutputConfigurations、慢动作 HighSpeed、
        // 重处理 Reprocessable（含旧签名）——漏掉任何一条都会让该场景走真相机（穿帮）。
        // CameraDevice 的这些方法是 abstract 声明：主流 LSPosed hookAllMethods 会直接抛
        // IllegalArgumentException，必须逐条 try/catch（运行时实际类由 hookDeviceImplByName
        // 与 openCamera 动态补挂兜住，此处挂上了是锦上添花，挂不上不影响功能）
        for (name in sessionNames) {
            try {
                XposedBridge.hookAllMethods(CameraDevice::class.java, name, sessionHook)
            } catch (t: Throwable) {
            }
        }
    }

    /**
     * 加固（参考 android_virtual_cam）：部分 ROM 上只挂抽象类声明不触发，
     * 直接挂 framework 的 CameraDeviceImpl；OEM 自定义子类由 openCamera 后动态补挂
     */
    private fun hookDeviceImplByName() {
        val impl = try {
            de.robv.android.xposed.XposedHelpers.findClass(
                "android.hardware.camera2.impl.CameraDeviceImpl", CameraDevice::class.java.classLoader
            )
        } catch (t: Throwable) {
            null
        } ?: return
        hookDeviceClass(impl)
    }

    /** 会话关闭走的是 CameraCaptureSessionImpl（抽象类 CameraCaptureSession.close 挂不上）：
     *  直接挂 framework impl 类，设备关闭已有 hookDeviceClass 的 close 兜底 */
    private fun hookSessionImplByName() {
        val impl = try {
            de.robv.android.xposed.XposedHelpers.findClass(
                "android.hardware.camera2.impl.CameraCaptureSessionImpl", CameraCaptureSession::class.java.classLoader
            )
        } catch (t: Throwable) {
            null
        } ?: return
        try {
            XposedBridge.hookAllMethods(impl, "close", deviceCloseHook)
        } catch (t: Throwable) {
        }
    }

    private fun hookDeviceClass(clazz: Class<*>) {
        if (!hookedDeviceClasses.add(clazz)) return
        for (name in sessionNames) {
            try {
                XposedBridge.hookAllMethods(clazz, name, sessionHook)
            } catch (t: Throwable) {
            }
        }
        try {
            XposedBridge.hookAllMethods(clazz, "close", deviceCloseHook)
        } catch (t: Throwable) {
        }
    }

    private fun hookOpenCamera() {
        val cmClass = android.hardware.camera2.CameraManager::class.java
        // 回调式 openCamera：包一层 StateCallback，在 onOpened 里对运行时实际类动态补挂
        //（OEM 常改 impl 类/子类化 CameraDeviceImpl，只挂已知类名会整类 ROM 失效）
        XposedBridge.hookAllMethods(cmClass, "openCamera", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                for (i in param.args.indices) {
                    val a = param.args[i] ?: continue
                    if (a is android.hardware.camera2.CameraDevice.StateCallback) {
                        param.args[i] = wrapStateCallback(a)
                    }
                }
            }
        })
    }

    private fun wrapStateCallback(original: android.hardware.camera2.CameraDevice.StateCallback)
        : android.hardware.camera2.CameraDevice.StateCallback {
        return object : android.hardware.camera2.CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                try {
                    hookDeviceClass(camera.javaClass)
                } catch (t: Throwable) {
                }
                try {
                    original.javaClass.methods.firstOrNull { it.name == "onOpened" }?.let { m ->
                        m.isAccessible = true
                        m.invoke(original, camera)
                    }
                } catch (t: Throwable) {
                }
            }

            override fun onDisconnected(camera: CameraDevice) {
                forward(original, "onDisconnected", camera, 0)
            }

            override fun onError(camera: CameraDevice, error: Int) {
                forward(original, "onError", camera, error)
            }

            override fun onClosed(camera: CameraDevice) {
                forward(original, "onClosed", camera, 0)
            }
        }
    }

    private fun forward(original: android.hardware.camera2.CameraDevice.StateCallback,
                        name: String, camera: CameraDevice, error: Int) {
        try {
            original.javaClass.methods.firstOrNull { it.name == name }?.let { m ->
                // App 的回调多是匿名类（类本身包私有）：不 setAccessible 会 IllegalAccessException
                m.isAccessible = true
                if (m.parameterTypes.size >= 2) m.invoke(original, camera, error)
                else m.invoke(original, camera)
            }
        } catch (t: Throwable) {
        }
    }

    private fun hookNewReader() {
        // 1.1.88：必须按 ImageReader 的**格式**分类。ImageHook 只在 `image.format == JPEG`
        // 时换 plane 缓冲；YUV_420_888 / PRIVATE 的分析流读取端完全不换内容。
        //
        // 旧实现把所有 reader 面一律保留原样交给真实相机，于是
        //   CameraX ImageAnalysis(Analyzer) / 任何 YUV ImageReader
        // 拿到的是**真实世界画面**——这正是"摄像头伪装"最容易被识破的路径
        // （很多 App 用分析流做活体检测 / 场景判断，根本不读 JPEG）。
        //
        // 现只让 JPEG reader 直连（ImageHook 会换）；YUV/PRIVATE reader 与普通
        // 预览面走同一条替换路径（中转/黑屏 drain），真实画面不进入 App 可读面。
        XposedBridge.hookAllMethods(ImageReader::class.java, "newInstance", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                val reader = param.result as? ImageReader ?: return
                try {
                    val s = reader.surface
                    // 注意：ImageReader 没有 getFormat()，公开 API 是 getImageFormat()
                    // （getFormat() 是内部 @hide 方法，编译期会报 Unresolved reference）
                    val fmt = try {
                        reader.imageFormat
                    } catch (t: Throwable) {
                        -1
                    }
                    readerSurfaces[s] = true
                    if (fmt == android.graphics.ImageFormat.JPEG) jpegReaderSurfaces[s] = true
                } catch (t: Throwable) {
                }
            }
        })
    }

    private fun replaceOutputs(original: List<*>): List<*> {
        return original.map { item ->
            when (item) {
                is Surface -> replaceSurface(item)
                is android.hardware.camera2.params.OutputConfiguration -> replaceOutputConfig(item)
                else -> item
            }
        }
    }

    private fun replaceSessionConfig(config: android.hardware.camera2.params.SessionConfiguration) {
        try {
            val outputs = config.outputConfigurations
            var changed = false
            val newList = ArrayList<android.hardware.camera2.params.OutputConfiguration>(outputs.size)
            for (idx in outputs.indices) {
                val orig = outputs[idx]
                val replaced = replaceOutputConfig(orig)
                if (replaced !== orig) {
                    changed = true
                }
                newList.add(replaced)
            }
            if (changed) {
                var setSuccess = false
                try {
                    val field = config.javaClass.getDeclaredField("mOutputConfigurations")
                    field.isAccessible = true
                    field.set(config, newList)
                    setSuccess = true
                } catch (t: Throwable) {
                }
                if (!setSuccess) {
                    try {
                        val list = outputs as? java.util.List<android.hardware.camera2.params.OutputConfiguration>
                        if (list != null) {
                            for (idx in outputs.indices) {
                                if (newList[idx] !== outputs[idx]) {
                                    list[idx] = newList[idx]
                                }
                            }
                        }
                    } catch (t2: Throwable) {
                    }
                }
            }
        } catch (t: Throwable) {
        }
    }

    private fun replaceOutputConfig(oc: android.hardware.camera2.params.OutputConfiguration): android.hardware.camera2.params.OutputConfiguration {
        return try {
            val s = oc.surface
            if (s == null || jpegReaderSurfaces.containsKey(s) || drainSurfaces.containsKey(s)) {
                // JPEG reader 面由 ImageHook 换 buffer（安全）；drain 面是我们自己换上去的（重复处理防御）
                oc
            } else if (readerSurfaces.containsKey(s)) {
                // 1.1.88：非 JPEG 的 reader 面（YUV_420_888 / PRIVATE 分析流）。读取端不会
                // 换内容，直连真实相机等于把真实画面交给 App（CameraX ImageAnalysis 正是
                // 这条路）。改为黑屏 drain：App 仍能正常 acquire 到帧（尺寸/格式不变），
                // 但内容是相机渲入后被我们丢弃、由自己填充的占位帧。
                replaceNonJpegReader(s, oc)
            } else {
                val relay = StreamManager.startRelay(s)
                if (relay != null && relay !== s) {
                    drainSurfaces[relay] = true
                    surfaceProxyMap[s] = relay
                    android.hardware.camera2.params.OutputConfiguration(relay)
                } else if (StreamManager.cameraActive) {
                    // startRelay 失败但伪装已开启：自建黑屏 drain 防真实画面泄露
                    val black = StreamManager.createBlackDrain(s)
                    if (black != null) {
                        drainSurfaces[black] = true
                        surfaceProxyMap[s] = black
                        android.hardware.camera2.params.OutputConfiguration(black)
                    } else {
                        oc
                    }
                } else {
                    oc
                }
            }
        } catch (t: Throwable) {
            oc
        }
    }

    /**
     * 1.1.88：非 JPEG 的 ImageReader 面（YUV 分析流）替换为同规格黑屏 drain。
     *
     * 尺寸/格式必须与原 reader 匹配（drain 内部按目标 Surface 实测尺寸建），否则真实
     * 相机会因输出规格不符拒绝配置会话（App 侧直接报 configureStreams 失败）。
     */
    private fun replaceNonJpegReader(
        s: Surface,
        oc: android.hardware.camera2.params.OutputConfiguration
    ): android.hardware.camera2.params.OutputConfiguration {
        if (!StreamManager.cameraActive) return oc
        val black = StreamManager.createBlackDrain(s) ?: return oc
        drainSurfaces[black] = true
        surfaceProxyMap[s] = black
        return android.hardware.camera2.params.OutputConfiguration(black)
    }

    private fun replaceSurface(s: Surface): Surface {
        if (jpegReaderSurfaces.containsKey(s) || drainSurfaces.containsKey(s)) {
            return s
        }
        if (readerSurfaces.containsKey(s)) {
            // 1.1.88：非 JPEG reader 面 → 黑屏 drain（同 replaceOutputConfig 的处理）
            if (StreamManager.cameraActive) {
                val black = StreamManager.createBlackDrain(s)
                if (black != null) {
                    drainSurfaces[black] = true
                    surfaceProxyMap[s] = black
                    return black
                }
            }
            return s
        }
        val relay = StreamManager.startRelay(s)
        if (relay != null) {
            drainSurfaces[relay] = true
            surfaceProxyMap[s] = relay
            return relay
        }
        // startRelay 失败但伪装已开启：自建黑屏 drain 防真实画面泄露（视频/照片源未就绪或尺寸异常时）
        if (StreamManager.cameraActive) {
            val black = StreamManager.createBlackDrain(s)
            if (black != null) {
                drainSurfaces[black] = true
                surfaceProxyMap[s] = black
                return black
            }
        }
        return s
    }

    private fun hookClose() {
        // 两个 close 都是 abstract 声明：逐个 try/catch（真实关闭路径由 impl 类挂载兜住）
        try {
            XposedBridge.hookAllMethods(CameraCaptureSession::class.java, "close", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    // v1 简化：app 关闭任一 session 时停止全部流（多 session 场景少见）
                    StreamManager.stopAll()
                }
            })
        } catch (t: Throwable) {
        }
        try {
            XposedBridge.hookAllMethods(CameraDevice::class.java, "close", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    StreamManager.stopAll()
                }
            })
        } catch (t: Throwable) {
        }
    }
}
