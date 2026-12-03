package com.awei.spoofer.provider

import android.content.ContentProvider
import android.content.ContentValues
import android.database.Cursor
import android.database.MatrixCursor
import android.graphics.Bitmap
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.awei.spoofer.data.HookConfigStore
import com.awei.spoofer.data.HookStatusStore
import com.awei.spoofer.data.SpLogger
import java.io.File

/**
 * 导出的配置 Provider：Hook 进程（目标 App uid）通过
 * content://com.awei.spoofer.config/current?k=__config__ 读取伪装配置全量 JSON；
 * content://com.awei.spoofer.config/current?k=cam_enabled 等单项键取具体字段；
 * content://com.awei.spoofer.config/video 获取视频文件描述符（虚拟摄像头帧源）；
 * insert content://com.awei.spoofer.config/log 接收 Hook 进程日志回传（汇入统一日志）；
 * insert content://com.awei.spoofer.config/status 接收 Hook 进程注入心跳（HookStatusStore）。
 *
 * 1.1.5 防探测：未带 ?k= 或 k 不在已知键集合（含 __config__ 特权键）→ query 返 null；
 * openFile 在 cam_enabled=false 时返 null。此前无 ?k= 时直接 dump 全量 JSON，第三方
 * App 仅 query 即证明模块存在 + 拿到全部轨迹坐标/配对码/视频路径。
 *
 * 残留风险：__config__ 键可被反编译 dex 看到，懂行的检测方仍可探到——根治需 caller
 * 鉴权（Hook 代码跑在目标 App 进程，与目标 App 自己的反作弊代码同 UID，无法区分）。
 * 当前方案是把"不带 ?k= 就 dump 全量"这个最糟分支堵掉，提高探测门槛，记入待办根治。
 */
class SpooferProvider : ContentProvider() {

    override fun onCreate(): Boolean = true

    override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor? {
        // 1.1.43 回放基线取流：Hook 进程经 content://.../replay_baseline?name=runrec_*.jsonl.gz
        // 拿录制包 fd。防探测三重门：文件名白名单 + 仅当当前配置 enabled 且 mode=回放 +
        // 名称与配置一致（第三方 App 探测/任意读取均落空）
        if (uri.path.orEmpty().contains("replay_baseline")) {
            val ctx = context ?: return null
            val name = uri.getQueryParameter("name") ?: return null
            if (!Regex("runrec_[0-9_]+\\.jsonl\\.gz").matches(name)) return null
            val c = HookConfigStore.parse(HookConfigStore.json(ctx))
            if (c == null || !c.enabled || c.mode != 2 || c.replayFile != name) return null
            val f = java.io.File(
                java.io.File(ctx.getExternalFilesDir(null) ?: ctx.filesDir, "records"), name
            )
            return try {
                if (f.isFile) ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY) else null
            } catch (_: Throwable) {
                null
            }
        }
        if (!uri.path.orEmpty().contains("video")) return null
        val ctx = context ?: return null
        // 1.1.5 防探测：cam_enabled=false 时直接返 null——检测方探
        // content://com.awei.spoofer.config/video 不再拿到 PFD（没开虚拟摄像头时
        // 本就不该有视频可拿）。Hook 代码只在 queryBoolean(cam_enabled)=true 后才
        // 调 openFile，故此分支不影响合法调用
        if (!HookConfigStore.cameraEnabled(ctx)) return null
        val videoUri = HookConfigStore.cameraVideoUri(ctx)
        val source = HookConfigStore.cameraSource(ctx)

        // 1. 优先尝试从原 videoUri 打开（支持 file://、绝对路径或 content://）
        var pfd: ParcelFileDescriptor? = null
        if (!videoUri.isNullOrBlank()) {
            pfd = try {
                val parsed = Uri.parse(videoUri)
                when (parsed.scheme) {
                    "file" -> {
                        val path = parsed.path
                        if (path != null) {
                            val f = File(path)
                            if (f.isFile && f.length() > 0) {
                                ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
                            } else null
                        } else null
                    }
                    "content" -> ctx.contentResolver.openFileDescriptor(parsed, "r")
                    else -> {
                        val f = File(videoUri)
                        if (f.isFile && f.length() > 0) {
                            ParcelFileDescriptor.open(f, ParcelFileDescriptor.MODE_READ_ONLY)
                        } else null
                    }
                }
            } catch (t: Throwable) {
                SpLogger.w("Cam", "SpooferProvider 从 videoUri 打开失败: $t, 准备回退私有目录")
                null
            }
        }
        if (pfd != null) return pfd

        // 2. 防爆回退：若原 URI 失效/相册被清理，自动从 App 私有目录寻找持久化文件
        val isImage = source == HookConfigStore.CAM_SOURCE_IMAGE
        val candidates = if (isImage) {
            listOf(
                File(ctx.filesDir, "camera_source.jpg"),
                File(ctx.filesDir, "camera_source.png"),
                File(ctx.filesDir, "camera_source.mp4")
            )
        } else {
            listOf(
                File(ctx.filesDir, "camera_source.mp4"),
                File(ctx.filesDir, "camera_source.jpg"),
                File(ctx.filesDir, "camera_source.png")
            )
        }

        for (cand in candidates) {
            if (cand.isFile && cand.length() > 0) {
                try {
                    val fallbackPfd = ParcelFileDescriptor.open(cand, ParcelFileDescriptor.MODE_READ_ONLY)
                    if (fallbackPfd != null) {
                        SpLogger.i("Cam", "SpooferProvider 回退私有目录恢复源: ${cand.name}")
                        // 自愈修复配置中的持久化 URI
                        HookConfigStore.setCamera(
                            ctx, enabled = true, videoUri = Uri.fromFile(cand).toString(),
                            mirror = HookConfigStore.cameraMirror(ctx)
                        )
                        return fallbackPfd
                    }
                } catch (t: Throwable) {
                    SpLogger.w("Cam", "打开私有回退文件 ${cand.name} 失败: $t")
                }
            }
        }

        // 3. 终极防露馅兜底：若私有目录亦无媒体，自动生成 1280x720 黑色占位帧，彻底杜绝返回 null 导致放行物理摄像头
        if (isImage) {
            try {
                val fallbackBmp = File(ctx.filesDir, "camera_source.jpg")
                val bmp = Bitmap.createBitmap(1280, 720, Bitmap.Config.RGB_565)
                fallbackBmp.outputStream().use { out ->
                    bmp.compress(Bitmap.CompressFormat.JPEG, 80, out)
                }
                bmp.recycle()
                if (fallbackBmp.isFile && fallbackBmp.length() > 0) {
                    SpLogger.w("Cam", "SpooferProvider 自动生成兜底黑屏照片，守卫物理相机防露馅")
                    HookConfigStore.setCamera(
                        ctx, enabled = true, videoUri = Uri.fromFile(fallbackBmp).toString(),
                        mirror = HookConfigStore.cameraMirror(ctx)
                    )
                    return ParcelFileDescriptor.open(fallbackBmp, ParcelFileDescriptor.MODE_READ_ONLY)
                }
            } catch (t: Throwable) {
                SpLogger.e("Cam", "生成兜底防露馅照片异常: $t")
            }
        }
        return null
    }

    override fun insert(uri: Uri, values: ContentValues?): Uri? {
        // Hook 进程日志回传：insert 到 /log，tag+msg 由 XLog 打包
        if (uri.path.orEmpty().contains("log")) {
            val ctx = context ?: return null
            SpLogger.ensureInit(ctx)
            val tag = values?.getAsString("tag") ?: "Hook"
            val msg = values?.getAsString("msg") ?: return null
            SpLogger.hookLine(tag, msg)
            return uri
        }
        // Hook 进程状态心跳：insert 到 /status（pkg+ver），供状态页"体检"判断模块注入是否活跃。
        // 注意 provider exported，写入方可被第三方伪造——这里只做引导展示，不作安全判定
        if (uri.path.orEmpty().contains("status")) {
            val ctx = context ?: return null
            val pkg = values?.getAsString("pkg")?.trim().orEmpty()
            if (pkg.isNotEmpty() && pkg != "com.awei.spoofer") {
                HookStatusStore.report(ctx, pkg, values?.getAsString("ver").orEmpty())
            }
            return uri
        }
        return null
    }

    override fun query(
        uri: Uri, projection: Array<out String>?, selection: String?,
        selectionArgs: Array<out String>?, sortOrder: String?
    ): Cursor? {
        val ctx = context ?: return null
        val key = uri.getQueryParameter("k")
        // 1.1.5 防探测：未带 ?k= 或 k 不在已知键集合 → 返 null（此前无 ?k= 时直接
        // 返 HookConfigStore.json(ctx) 全量 JSON，第三方 App 仅 query 即证明模块存在
        // + 拿到全部轨迹坐标/配对码/视频路径）。loadConfig 改用 ?k=__config__ 走特权分支
        val value: String? = when (key) {
            "cam_enabled" -> HookConfigStore.cameraEnabled(ctx).toString()
            "cam_video" -> HookConfigStore.cameraVideoUri(ctx)
            "cam_mirror" -> HookConfigStore.cameraMirror(ctx).toString()
            "cam_rotate_offset" -> HookConfigStore.cameraRotateOffset(ctx).toString()
            "cam_source" -> HookConfigStore.cameraSource(ctx)
            "cam_link_mode" -> HookConfigStore.cameraLinkMode(ctx)
            "cam_remote_addr" -> HookConfigStore.cameraRemoteAddr(ctx)
            "cam_remote_token" -> HookConfigStore.cameraRemoteToken(ctx)
            "cam_relay_server" -> HookConfigStore.cameraRelayServer(ctx)
            "wifi_ssid" -> HookConfigStore.wifiSsid(ctx)
            "wifi_bssid" -> HookConfigStore.wifiBssid(ctx)
            "wifi_rssi" -> HookConfigStore.wifiRssi(ctx).toString()
            "__config__" -> HookConfigStore.json(ctx)  // loadConfig 用
            else -> null  // 未知键或不带 ?k=：探测即落空
        } ?: return null
        val c = MatrixCursor(arrayOf("json"))
        c.addRow(arrayOf(value))
        return c
    }

    override fun getType(uri: Uri): String? = null
    override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
    override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
}
