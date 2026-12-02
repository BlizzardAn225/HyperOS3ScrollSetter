package com.blizzard225.wallpapersetter

import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Rect
import android.net.Uri
import android.os.Bundle
import android.view.MotionEvent
import android.view.inputmethod.InputMethodManager
import android.widget.Button
import android.widget.EditText
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.DynamicColors
import io.github.libxposed.service.XposedService
import java.io.File

/**
 * 主界面接线层：装配 [ModeWallpaperController]（壁纸来源/裁剪预览/视频模式+分模式写入）、
 * [ShizukuModuleController]（模块状态+Shizuku+命令卡片）、[EffectCardController]
 * （壁纸效果卡片）与 [HostSystemConfig]（宿主设备）；持有 Shizuku 免Root 图片路径
 * （裁剪→条件化逆运算→OS4 扩展→setBitmap）、视频应用分发（宿主链/免 root 直调链）
 * 与「重启壁纸」按钮（宿主自杀优先，Shizuku/Root 降级）。
 * 模块模式由宿主 Hook 防压暗。免 Root 图片逆运算由应用壁纸卡片的开关控制。
 */
class MainActivity : AppCompatActivity() {

    private lateinit var modeController: ModeWallpaperController
    private lateinit var shizukuController: ShizukuModuleController
    private lateinit var effectController: EffectCardController
    private lateinit var hostConfig: HostSystemConfig
    private lateinit var btnRestartWallpaper: MaterialButton
    private val onModuleConnectionChanged: (XposedService?) -> Unit = { service ->
        effectController.onModeServiceChanged(service)
        // 状态变化时的 UI 联动由 refresh() → onStatusApplied 统一触发，此处不重复调用
        shizukuController.refresh()
    }

    private val ACTION_RESTART_WALLPAPER =
        "com.blizzard225.wallpapersetter.ACTION_RESTART_WALLPAPER"

    private val contentPicker =
        registerForActivityResult(ActivityResultContracts.StartActivityForResult()) { result ->
            // 相册 picker 一次性回传 uri（无需 takePersistableUriPermission，读完即用）；
            // 组合选择器按返回内容分流：图片 → 图片分支，视频 → 视频分支
            if (result.resultCode == RESULT_OK) {
                result.data?.data?.let { uri ->
                    val mime = try {
                        contentResolver.getType(uri) ?: ""
                    } catch (_: Exception) {
                        ""
                    }
                    if (mime.startsWith("video/")) {
                        modeController.onVideoPicked(uri)
                    } else {
                        WallpaperBitmap.decodeUri(this, uri)?.let { bitmap ->
                            modeController.onImagePicked(bitmap)
                        }
                    }
                }
            }
        }

    /** 选片路由（1.8.1 起）：锁定相册 picker（时间轴/相册/搜索）→ 通用 GET_CONTENT 兜底 */
    private fun launchPicker(mime: String) {
        val (intent, route) = GalleryPicker.build(this, mime)
        android.util.Log.i("WallpaperSetter", "picker route=$route mime=$mime")
        try {
            contentPicker.launch(intent)
        } catch (t: Exception) {
            android.util.Log.e("WallpaperSetter", "picker launch failed ($route), fallback", t)
            // 已是通用路由时兜底还是同一个 Intent，重试无意义——只在锁定相册路由失败时降级
            if (route != GalleryPicker.ROUTE_GENERIC) {
                try {
                    contentPicker.launch(GalleryPicker.fallbackIntent(mime))
                } catch (_: Exception) {
                }
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        DynamicColors.applyToActivityIfAvailable(this)
        setContentView(R.layout.activity_main)

        btnRestartWallpaper = findViewById(R.id.btnRestartWallpaper)

        modeController = ModeWallpaperController(this, { shizukuController.activation }) { mime ->
            launchPicker(mime)
        }
        shizukuController = ShizukuModuleController(this) { onStatusApplied() }
        effectController = EffectCardController(
            this,
            { shizukuController.activation },
            { modeController.isVideoMode })
        hostConfig = HostSystemConfig(this) { shizukuController.moduleActive }
        // 选片状态变化（选了视频/切回图片）联动效果卡隐藏/恢复
        modeController.onSelectionChanged = { effectController.onSelectionChanged() }

        // 全部控制器先完成 setup，再触发状态刷新：ModuleStatus.isActive 跨重建保留，
        // 重建时 refresh() 会同步走 onStatusApplied（不再进宽限分支），若控制器未就绪
        // 会撞 lateinit（激活态下横竖屏/主题切换闪退的根因）
        shizukuController.setup()
        hostConfig.setup()
        effectController.setup()
        modeController.setup()

        btnRestartWallpaper.setOnClickListener { restartWallpaper() }
        // 默认禁用：激活状态未返回前不可点（状态落定后由 updateRestartButton 给出真实可用态）
        updateRestartButton()

        findViewById<Button>(R.id.btnSetStandard).setOnClickListener {
            applyRequested(forLock = false)
        }

        findViewById<Button>(R.id.btnSetLock).setOnClickListener {
            applyRequested(forLock = true)
        }

        // observe 注册时会同步立即回调一次（内含首轮 refresh 与宽限期启动），
        // 不再手动补刷——否则宽限门控被绕过，命令卡先按"未激活"渲染再闪隐
        ModuleStatus.observe(onModuleConnectionChanged)
    }

    override fun onResume() {
        super.onResume()
        shizukuController.refresh()
        if (shizukuController.moduleActive) effectController.refresh()
    }

    /**
     * 点击输入框以外的区域：取消焦点并收起键盘，让空输入的默认数值/提示回落。
     * 对效果卡高级设置、裁剪自定义比例、免Root 自定义分辨率等全部输入框生效。
     */
    override fun dispatchTouchEvent(ev: MotionEvent): Boolean {
        if (ev.action == MotionEvent.ACTION_DOWN) {
            val focused = currentFocus
            if (focused is EditText) {
                val rect = Rect()
                focused.getGlobalVisibleRect(rect)
                if (!rect.contains(ev.rawX.toInt(), ev.rawY.toInt())) {
                    focused.clearFocus()
                    val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
                    imm?.hideSoftInputFromWindow(focused.windowToken, 0)
                }
            }
        }
        return super.dispatchTouchEvent(ev)
    }

    override fun onDestroy() {
        ModuleStatus.removeObserver(onModuleConnectionChanged)
        super.onDestroy()
        modeController.teardown()
        effectController.teardown()
        shizukuController.teardown()
        hostConfig.teardown()
    }

    /** 模块状态落定后的跨域联动（宿主设备卡 / 模式行显隐 / 效果卡 / 重启按钮） */
    private fun onStatusApplied() {
        hostConfig.applyVisibility()
        modeController.updateModeUiVisibility()
        effectController.refresh()
        updateRestartButton()
    }

    // ===================== 应用入口分流（图片/视频 × 模块/免Root） =====================

    private fun applyRequested(forLock: Boolean) {
        if (modeController.isImageApplyPending()) {
            AppToasts.show(this, "正在写入壁纸，请稍候")
            return
        }
        if (modeController.isVideoMode) {
            dispatchVideoApply(forLock)
            return
        }
        if (shizukuController.moduleActive) {
            modeController.dispatchModeApply(forLock)
            return
        }
        applyCropAndSetWallpaper(forLock)
    }

    // ===================== 图片壁纸设置（Shizuku 免Root 路径） =====================

    private fun applyCropAndSetWallpaper(forLock: Boolean) {
        if (modeController.lightBitmap == null) {
            AppToasts.show(this, "请先选择图片")
            return
        }

        val cropped = modeController.cropImageView.getCroppedBitmap()
        if (cropped == null) {
            AppToasts.show(this, "裁剪失败，请重试")
            return
        }

        applyCompensated(cropped) { bitmap ->
            val finalBitmap = maybeExpandForOs4(bitmap)
            if (finalBitmap != null) {
                if (forLock) {
                    WallpaperBitmap.setLock(this, finalBitmap)
                } else if (modeController.isApplyBothChecked()) {
                    WallpaperBitmap.setBoth(this, finalBitmap)
                } else {
                    WallpaperBitmap.setStandard(this, finalBitmap)
                }
            }
        }
    }

    /**
     * 模块激活或免 Root 防压暗已关闭时直接使用裁剪图。
     * 开启时保留亮图判定，其余图片在后台补偿。
     * 补偿失败/异常静默回退原图。
     */
    private fun applyCompensated(bitmap: Bitmap, callback: (Bitmap) -> Unit) {
        if (shizukuController.moduleActive || !modeController.antiDarkenEnabled) {
            callback(bitmap)
            return
        }
        Thread {
            val out = try {
                if (AntiDarkenCompensator.isBrightImage(bitmap)) bitmap
                else AntiDarkenCompensator.compensate(bitmap)
            } catch (e: Exception) {
                android.util.Log.e("WallpaperSetter", "compensate failed, fallback", e)
                bitmap
            }
            runOnUiThread {
                callback(out)
            }
        }.start()
    }

    /**
     * HyperOS4 + Shizuku：按引擎规则扩展位图（见 WallpaperBitmap.expandForOs4）。
     * 手机：不执行逆运算扩展（返回原图）；平板：按屏幕分辨率扩展。
     * 返回 null 表示配置不完整、已提示用户并中止本次设置。
     */
    private fun maybeExpandForOs4(bitmap: Bitmap): Bitmap? {
        if (shizukuController.moduleActive || hostConfig.hostSystem != 4) return bitmap
        when (hostConfig.deviceType) {
            HostSystemConfig.DEVICE_PHONE -> return bitmap
            HostSystemConfig.DEVICE_TABLET -> {}
            else -> {
                AppToasts.show(this, "请先在「宿主设备」中勾选设备类型（平板/手机）")
                return null
            }
        }
        val res = hostConfig.requireExpandResolution() ?: return null
        return WallpaperBitmap.expandForOs4(this, bitmap, res[0], res[1])
    }

    // ===================== 视频壁纸应用（模块宿主链 / 免root 直调链） =====================

    /**
     * 视频统一预处理（后台线程）：拷贝选中的视频到本 APP cache + 抽首帧缩略图，
     * FileProvider 广播给宿主进程走官方应用链（setMiuiVideoWallpaper）。
     * 免 root 不开放视频选择（选择器仅 image），此处非激活分支为防御性提示——
     * 直调路线（tx26 自复制）实测被 SELinux 拒绝（untrusted_app 不可写
     * theme_data_file），保留在 MiuiWallpaperServiceClient 供后续验证。
     */
    private fun dispatchVideoApply(forLock: Boolean) {
        val uri = modeController.videoUri ?: return
        val which = if (forLock) 2 else 1
        if (!shizukuController.moduleActive) {
            AppToasts.show(this, "免 root 暂不支持视频壁纸（直写受 SELinux 限制），请激活模块后使用")
            return
        }
        AppToasts.show(this, "正在处理视频壁纸...")
        Thread {
            val dir = File(cacheDir, "video_apply").apply { mkdirs() }
            val videoFile = File(dir, "video.mp4")
            val thumbFile = File(dir, "thumb.jpg")
            try {
                // 拷入本 APP cache（后续 FileProvider 以自有文件为源，授权可靠）
                videoFile.delete()
                contentResolver.openInputStream(uri)?.use { input ->
                    videoFile.outputStream().use { output ->
                        input.copyTo(output, 8192)
                        output.fd.sync()
                    }
                } ?: throw IllegalStateException("无法读取所选视频")
                if (!WallpaperBitmap.extractVideoThumb(this, uri, thumbFile)) {
                    throw IllegalStateException("无法提取视频首帧（文件可能损坏）")
                }
                runOnUiThread {
                    modeController.sendVideoApplyBroadcast(which, videoFile, thumbFile)
                }
            } catch (e: Exception) {
                android.util.Log.e("WallpaperSetter", "video apply prepare failed", e)
                runOnUiThread {
                    AppToasts.show(this, "视频处理失败：${e.message}")
                }
            }
        }.start()
    }

    // ===================== 重启壁纸（方案1：宿主自杀优先，Shizuku/Root 降级） =====================

    private fun restartWallpaper() {
        if (shizukuController.statusPending) return
        if (!effectController.confirmModeBeforeRestart()) {
            AppToasts.show(this, getString(R.string.effect_mode_sync_failed))
            return
        }
        if (shizukuController.moduleActive) {
            // 先 ping 宿主：LSPosed 只在进程 fork 时注入，模块（重新）启用后
            // 未重启的存量壁纸进程收不到广播（点了没反应、壁纸维持原缓存）——
            // ping 通走宿主自杀；不通说明宿主未注入，降级 Shizuku/Root/指引
            effectController.pingHost { alive ->
                runOnUiThread {
                    if (alive) {
                        try {
                            sendBroadcast(Intent(ACTION_RESTART_WALLPAPER).setPackage(AppContracts.WALLPAPER_PKG))
                            AppToasts.show(this, "正在重启「壁纸」")
                            schedulePostRestartRefresh()
                        } catch (e: Exception) {
                            AppToasts.show(this, "重启失败：${e.message}")
                        }
                    } else {
                        restartWallpaperByShell(
                            "模块刚启用，壁纸进程尚未加载，已用 Shizuku 重启（此后本按钮恢复常速）")
                    }
                }
            }
            return
        }
        restartWallpaperByShell(null)
    }

    /** Shizuku/Root 降级重启（未激活，或激活但宿主为未注入的存量进程） */
    private fun restartWallpaperByShell(staleHint: String?) {
        if (shizukuController.forceStopWallpaperIfPossible()) {
            AppToasts.show(this, staleHint ?: "正在重启「壁纸」…")
            schedulePostRestartRefresh()
            return
        }
        if (suAvailable()) {
            Thread {
                try {
                    val p = Runtime.getRuntime()
                        .exec(arrayOf("su", "-c", "am force-stop ${AppContracts.WALLPAPER_PKG}"))
                    val code = p.waitFor()
                    runOnUiThread {
                        AppToasts.show(this, if (code == 0) "正在重启「壁纸」…" else "Root 重启失败（exit=$code）")
                        if (code == 0) schedulePostRestartRefresh()
                    }
                } catch (e: Exception) {
                    runOnUiThread {
                        AppToasts.show(this, "Root 重启失败：${e.message}")
                    }
                }
            }.start()
            return
        }
        AppToasts.show(this, "模块激活后使用此功能需要先在设置中重启一次「壁纸」")
    }

    /**
     * 「重启壁纸」启用门：激活状态落定且（模块激活 或 Shizuku 可用）才启用；
     * 检测中（宽限期）与未激活一律禁用。Root 降级通道保留在点击处理内
     * （restartWallpaperByShell），不再参与启用判定
     * （killBackgroundProcesses 杀不掉被绑定的壁纸服务，不采用）。
     */
    private fun updateRestartButton() {
        val usable = !shizukuController.statusPending &&
                (shizukuController.moduleActive || shizukuController.shizukuUsable())
        btnRestartWallpaper.isEnabled = usable
        btnRestartWallpaper.alpha = if (usable) 1f else 0.5f
    }

    /** 重启触发去重：多通道连点只排一次延迟刷新 */
    private var postRestartRefreshScheduled = false

    /**
     * 成功触发壁纸重启后的统一刷新：激活状态卡 + 两个「当前工作在」文案 +
     * 激活关联内容（宿主卡显隐/模式行/效果卡/重启按钮）。
     * 激活关联联动在 shizukuController.refresh 内门控——激活状态无变化则不重放；
     * 2.5s 首刷（状态联动 + 查询），6s 补一次纯查询兜底（壁纸进程重绑定较慢时
     * 首刷查询无响应，状态文案保持旧值）。
     */
    private fun schedulePostRestartRefresh() {
        if (postRestartRefreshScheduled) return
        postRestartRefreshScheduled = true
        effectController.onWallpaperRestarted()
        window.decorView.postDelayed({
            postRestartRefreshScheduled = false
            shizukuController.refresh()
            effectController.refresh()
        }, 2500L)
        window.decorView.postDelayed({ effectController.refresh() }, 6000L)
    }

    private fun suAvailable(): Boolean =
        listOf("/system/bin/su", "/system/xbin/su", "/system/sbin/su").any { File(it).exists() }
}
