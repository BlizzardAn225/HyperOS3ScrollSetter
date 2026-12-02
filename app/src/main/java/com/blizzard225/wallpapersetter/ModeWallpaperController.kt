package com.blizzard225.wallpapersetter

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.ColorSpace
import android.graphics.RectF
import android.graphics.SurfaceTexture
import android.media.MediaPlayer
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.Button
import android.widget.RadioGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.FileProvider
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * 壁纸来源 + 裁剪预览 + 分模式写入域（自 MainActivity 拆出）：
 * 单一「选择壁纸」按钮（激活=图片/视频组合选择器，免root=仅图片）、
 * 视频模式（画幅自适应的静音循环预览、隐藏裁剪与模式行）、应用壁纸卡
 * （未选择时隐藏，选择后按类型出内容）、裁剪视图与比例 chips、
 * 浅/深模式与桌面/锁屏范围两组圆形单选、模块模式写入分发与结果接收。
 * 选片动作经 [launchPicker]（mime 参数）交宿主 Activity 执行；
 * 模块激活状态由 [moduleActivation] 注入。
 */
class ModeWallpaperController(
    private val activity: AppCompatActivity,
    private val moduleActivation: () -> ModuleActivation,
    private val launchPicker: (String) -> Unit
) {
    private data class ImageSubmission(val id: String, val directory: File, val deadline: Long)

    companion object {
        private const val IMAGE_REQUEST_ID = "image_request_id"
        private const val IMAGE_REQUEST_TIMEOUT_MS = 60_000L
        private const val ANTI_DARKEN_PREFS = "wallpaper_anti_darken_prefs"
        private const val ANTI_DARKEN_ENABLED = "enabled"

        // Accessed on the main thread. A configuration change may recreate the controller
        // while the wallpaper process still has an open URI from the original click.
        private val imageSubmissions = mutableMapOf<String, ImageSubmission>()
        private var activeImageSubmission: ImageSubmission? = null
    }

    // 各模式裁剪框（0..1 源图比例）：跨勾选切换持久，不因换图/换分辨率清除（需求3）；
    // 两图同分辨率时调整互相传播（需求4）
    var lightBitmap: Bitmap? = null
        private set
    var darkBitmap: Bitmap? = null
        private set
    private var lightCropF: RectF? = null
    private var darkCropF: RectF? = null
    private var lastActiveMode: Boolean? = null
    private var displayedInDualMode = false
    private var capturedCropEditVersion = 0
    private var suppressModeCallback = false
    private var suppressCountCallback = false

    // 视频模式状态：videoUri 非空即视频模式（图片分支全部让位）
    var videoUri: Uri? = null
        private set
    val isVideoMode: Boolean get() = videoUri != null
    private var videoPlayer: MediaPlayer? = null

    private val ACTION_APPLY_WALLPAPER_MODE =
        "com.blizzard225.wallpapersetter.ACTION_APPLY_WALLPAPER_MODE"
    private val ACTION_APPLY_WALLPAPER_VIDEO =
        "com.blizzard225.wallpapersetter.ACTION_APPLY_WALLPAPER_VIDEO"
    private val ACTION_APPLY_RESULT = "com.blizzard225.wallpapersetter.ACTION_APPLY_RESULT"

    val cropImageView: CropImageView = activity.findViewById(R.id.cropImageView)
    val btnPick: MaterialButton = activity.findViewById(R.id.btnPick)
    private val applyCard: View = activity.findViewById(R.id.applyCard)
    private val cropOptionsCard: View = activity.findViewById(R.id.cropOptionsCard)
    private val previewPlaceholder: View = activity.findViewById(R.id.previewPlaceholder)
    private val tvPreviewHint: TextView = activity.findViewById(R.id.tvPreviewHint)
    private val videoPreview: VideoPreviewView = activity.findViewById(R.id.videoPreview)
    private val tvVideoHint: View = activity.findViewById(R.id.tvVideoHint)
    private val chipGroupRatio: ChipGroup = activity.findViewById(R.id.chipGroupRatio)
    private val customRatioLayout: View = activity.findViewById(R.id.customRatioLayout)
    private val editRatioWidth: TextInputEditText = activity.findViewById(R.id.editRatioWidth)
    private val editRatioHeight: TextInputEditText = activity.findViewById(R.id.editRatioHeight)
    private val rgApplyScope: RadioGroup = activity.findViewById(R.id.rgApplyScope)
    private val rgMode: RadioGroup = activity.findViewById(R.id.modeSelectRow)
    private val btnClearImage: MaterialButton = activity.findViewById(R.id.btnClearImage)
    private val rgWallpaperCount: RadioGroup = activity.findViewById(R.id.rgWallpaperCount)
    private val antiDarkenRow: View = activity.findViewById(R.id.layoutAntiDarkenSwitchRow)
    private val antiDarkenSwitch: MaterialSwitch = activity.findViewById(R.id.swAntiDarken)

    val antiDarkenEnabled: Boolean get() = antiDarkenSwitch.isChecked

    private fun isActive(): Boolean = moduleActivation() == ModuleActivation.ACTIVE

    /** 清理本次图片请求，视频结果沿用自己的缓存。 */
    private val applyResultReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent == null) return
            val requestId = intent.getStringExtra(IMAGE_REQUEST_ID)
            if (requestId != null && !finishImageSubmission(requestId)) return
            val success = intent.getBooleanExtra("success", false)
            if (success) {
                AppToasts.show(activity, "设置成功")
                if (requestId == null && intent.getStringExtra("type") == "video") {
                    clearVideoApplyCache()
                }
            } else {
                val error = intent.getStringExtra("error") ?: "未知原因"
                AppToasts.show(activity, "设置失败：$error")
            }
        }
    }

    /** 接收器注册 + 选择壁纸按钮 + 视频预览面 + 比例 chips + 应用按钮联动 + 模式单选 UI */
    fun setup() {
        val antiDarkenPrefs = activity.getSharedPreferences(ANTI_DARKEN_PREFS, Context.MODE_PRIVATE)
        antiDarkenSwitch.isChecked = antiDarkenPrefs.getBoolean(ANTI_DARKEN_ENABLED, true)
        antiDarkenSwitch.setOnCheckedChangeListener { _, enabled ->
            antiDarkenPrefs.edit().putBoolean(ANTI_DARKEN_ENABLED, enabled).apply()
        }
        antiDarkenRow.setOnClickListener {
            antiDarkenSwitch.isChecked = !antiDarkenSwitch.isChecked
        }

        val resultFilter = IntentFilter(ACTION_APPLY_RESULT)
        if (Build.VERSION.SDK_INT >= 33) {
            activity.registerReceiver(applyResultReceiver, resultFilter, Context.RECEIVER_EXPORTED)
        } else {
            activity.registerReceiver(applyResultReceiver, resultFilter)
        }

        // 选择壁纸（单一入口）：激活=图片/视频组合选择器；免root=仅图片（视频直写受
        // SELinux 限制实测不可用，见 MiuiWallpaperServiceClient）
        btnPick.setOnClickListener {
            launchPicker(if (isActive()) GalleryPicker.MIME_COMBINED else GalleryPicker.MIME_IMAGE)
        }

        // 需求1「清空」：只清当前勾选槽（视频=清视频；图片=清当前浅/深槽）
        btnClearImage.setOnClickListener { clearCurrentSlot() }

        // 视频预览面：SurfaceTexture 就绪后挂播放器（静音、循环、不可交互）
        videoPreview.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                videoUri?.let { attachPlayer(it, Surface(surface)) }
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}

            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                try {
                    videoPlayer?.setSurface(null)
                } catch (_: Exception) {
                }
                return true
            }

            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
        }

        setupRatioChips()

        rgApplyScope.setOnCheckedChangeListener { _, _ ->
            updateApplyButtons()
        }

        setupWallpaperCountUi()
        setupModeUi()
        updatePickButton()
        updateVideoModeUi()
    }

    fun teardown() {
        stopVideoPlayback()
        try {
            activity.unregisterReceiver(applyResultReceiver)
        } catch (_: Exception) {
        }
    }

    /** Shizuku 路径读取"桌面+锁屏"合并选择（rgApplyScope 归本控制器所有；视频模式恒 false） */
    fun isApplyBothChecked(): Boolean =
        !isVideoMode && rgApplyScope.checkedRadioButtonId == R.id.rbScopeBoth

    /** 选择状态变化（图片/视频落地）回调：宿主据此联动效果卡片显隐 */
    var onSelectionChanged: (() -> Unit)? = null

    /** 相册选图落地：归属当前勾选模式并复位裁剪视图（原 imagePicker 回调体） */
    fun onImagePicked(bitmap: Bitmap) {
        val firstPick = lightBitmap == null && darkBitmap == null && !isVideoMode
        captureCropRect()
        clearVideoState()
        if (activeModeIsDark() == true) darkBitmap = bitmap else lightBitmap = bitmap
        cropImageView.setAspectRatio(null)
        cropImageView.reset()
        previewPlaceholder.visibility = View.GONE
        cropOptionsCard.visibility = View.VISIBLE
        applyCard.visibility = View.VISIBLE

        findViewById<Chip>(R.id.chipFree).isChecked = true
        customRatioLayout.visibility = View.GONE

        if (activeModeIsDark() == null) {
            suppressModeCallback = true
            rgMode.check(R.id.rbModeLight)
            suppressModeCallback = false
        }
        if (firstPick) {
            // 需求3：首次选择壁纸默认置为单壁纸；此后选图保持用户已选的单/双
            suppressCountCallback = true
            rgWallpaperCount.check(R.id.rbWallpaperSingle)
            suppressCountCallback = false
        }
        displayModeImage()
        updateVideoModeUi()
        updateModeUiVisibility()
        onSelectionChanged?.invoke()
    }

    /** 视频选片落地：切入视频模式（图片分支全部清空，图片↔视频切换清对侧状态） */
    fun onVideoPicked(uri: Uri) {
        clearImageState()
        videoUri = uri
        cropImageView.visibility = View.GONE
        previewPlaceholder.visibility = View.GONE
        cropOptionsCard.visibility = View.GONE
        videoPreview.visibility = View.VISIBLE
        applyCard.visibility = View.VISIBLE
        videoPreview.surfaceTexture?.let { attachPlayer(uri, Surface(it)) }
        updatePickButton()
        updateVideoModeUi()
        // rgMode/rgWallpaperCount（视频模式隐藏）与按钮态一并在此收敛计算
        updateModeUiVisibility()
        onSelectionChanged?.invoke()
    }

    private fun <T : View> findViewById(id: Int): T = activity.findViewById(id)

    private fun setupRatioChips() {
        chipGroupRatio.setOnCheckedStateChangeListener { group, checkedIds ->
            if (checkedIds.isEmpty()) return@setOnCheckedStateChangeListener

            val chip = group.findViewById<Chip>(checkedIds[0])
            when (chip.id) {
                R.id.chipFree -> {
                    cropImageView.setAspectRatio(null)
                    customRatioLayout.visibility = View.GONE
                }
                R.id.chip21_9 -> {
                    cropImageView.setAspectRatio(21f / 9f)
                    customRatioLayout.visibility = View.GONE
                }
                R.id.chip16_9 -> {
                    cropImageView.setAspectRatio(16f / 9f)
                    customRatioLayout.visibility = View.GONE
                }
                R.id.chip16_10 -> {
                    cropImageView.setAspectRatio(16f / 10f)
                    customRatioLayout.visibility = View.GONE
                }
                R.id.chipCustom -> {
                    customRatioLayout.visibility = View.VISIBLE
                    applyCustomRatio()
                }
            }
        }

        findViewById<Button>(R.id.btnApplyCustomRatio).setOnClickListener {
            applyCustomRatio()
        }
    }

    private fun applyCustomRatio() {
        val widthStr = editRatioWidth.text.toString()
        val heightStr = editRatioHeight.text.toString()

        if (widthStr.isNotEmpty() && heightStr.isNotEmpty()) {
            val width = widthStr.toFloatOrNull()
            val height = heightStr.toFloatOrNull()

            if (width != null && height != null && width > 0 && height > 0) {
                cropImageView.setAspectRatio(width / height)
            } else {
                AppToasts.show(activity, "请输入有效的比例")
            }
        }
    }

    private fun setupModeUi() {
        rgMode.check(R.id.rbModeLight)
        rgMode.setOnCheckedChangeListener { _, _ ->
            if (suppressModeCallback) return@setOnCheckedChangeListener
            onModeChanged()
        }
        updateModeUiVisibility()
    }

    fun updateModeUiVisibility() {
        antiDarkenRow.visibility =
            if (moduleActivation() == ModuleActivation.INACTIVE && !isVideoMode) View.VISIBLE
            else View.GONE
        // 需求2：单壁纸/双壁纸行仅模块激活且图片模式可见；未激活整体隐藏
        val active = isActive() && !isVideoMode
        rgWallpaperCount.visibility = if (active) View.VISIBLE else View.GONE
        // 需求2：双壁纸才显示浅/深模式行（单壁纸仅走 image 路径单图）
        val dualMode = wallpaperDualSelected()
        rgMode.visibility = if (dualMode) View.VISIBLE else View.GONE
        if (!isVideoMode && (lightBitmap != null || darkBitmap != null)
            && (lastActiveMode != activeModeIsDark() || displayedInDualMode != dualMode)
        ) {
            onModeChanged()
            return
        }
        updateApplyButtons()
    }

    /** 单壁纸/双壁纸选择（需求2）：true=双壁纸；仅模块激活且图片模式参与判定 */
    private fun wallpaperDualSelected(): Boolean =
        isActive() && !isVideoMode && rgWallpaperCount.checkedRadioButtonId == R.id.rbWallpaperDual

    /** 单壁纸/双壁纸行接线：默认单壁纸；切到双壁纸 → 默认置为浅色模式（需求3） */
    private fun setupWallpaperCountUi() {
        rgWallpaperCount.check(R.id.rbWallpaperSingle)
        rgWallpaperCount.setOnCheckedChangeListener { _, checkedId ->
            if (suppressCountCallback) return@setOnCheckedChangeListener
            if (checkedId == R.id.rbWallpaperDual) {
                suppressModeCallback = true
                rgMode.check(R.id.rbModeLight)
                suppressModeCallback = false
            }
            updateModeUiVisibility()
        }
    }

    /** 选择壁纸按钮文案（单一动态按钮）：未选=选择壁纸；已选=重新选择；深色空槽=选择图片。
     *  需求1：选中任一内容后「清空」与「重新选择」同行出现（清空只清当前勾选槽） */
    private fun updatePickButton() {
        btnPick.text = when {
            isVideoMode -> "重新选择"
            activeModeIsDark() == true && darkBitmap == null -> "选择图片"
            currentSlotBitmap() != null -> "重新选择"
            else -> "选择壁纸"
        }
        btnClearImage.visibility =
            if (isVideoMode || currentSlotBitmap() != null) View.VISIBLE else View.GONE
    }

    /** 视频模式的应用卡精简（§7.2）：只留两个设置按钮 + 提示行，范围单选一并隐藏。
     *  rgMode/rgWallpaperCount 的显隐统一由 updateModeUiVisibility 计算
     *  （active = 激活且非视频），此处不再交叉写，避免两方法各自维护同一组控件 */
    private fun updateVideoModeUi() {
        val video = isVideoMode
        tvVideoHint.visibility = if (video) View.VISIBLE else View.GONE
        rgApplyScope.visibility = if (video) View.GONE else View.VISIBLE
        if (video) {
            cropOptionsCard.visibility = View.GONE
        }
    }

    /** 应用按钮：视频模式恒定文案按已选启用；图片分支沿用模式勾选/双图规则 */
    private fun updateApplyButtons() {
        val btnStandard = activity.findViewById<MaterialButton>(R.id.btnSetStandard)
        val btnLock = activity.findViewById<MaterialButton>(R.id.btnSetLock)
        if (isVideoMode) {
            btnStandard.text = "设置为桌面壁纸"
            btnLock.text = "设置为锁屏壁纸"
            btnStandard.isEnabled = true
            btnStandard.alpha = 1f
            btnLock.isEnabled = true
            btnLock.alpha = 1f
            return
        }
        if (!isActive()) {
            // 免Root：单槽路径。勾选「同时设置桌面+锁屏」时桌面按钮合并写两端、锁屏
            // 按钮置灰，与激活态同一规则；文案一并复位，避免激活态合并文案残留
            val applyBoth = isApplyBothChecked()
            btnStandard.text = if (applyBoth) "设置为桌面 + 锁屏壁纸" else "设置为桌面壁纸"
            btnLock.text = "设置为锁屏壁纸"
            btnStandard.isEnabled = true
            btnStandard.alpha = 1f
            btnLock.isEnabled = !applyBoth
            btnLock.alpha = if (btnLock.isEnabled) 1f else 0.5f
            return
        }
        val dualMode = wallpaperDualSelected()
        val anyMode = activeModeIsDark() != null
        val bothImages = dualMode && lightBitmap != null && darkBitmap != null
        val applyBoth = isApplyBothChecked()
        // 需求4：双壁纸双槽都选 + 同时设置桌面+锁屏 → 桌面按钮合并写两端，锁屏按钮置灰
        btnStandard.text = when {
            dualMode && bothImages && applyBoth -> "同时设置为浅色/深色桌面+锁屏壁纸"
            dualMode && bothImages -> "同时设置为浅色/深色桌面壁纸"
            applyBoth -> "设置为桌面 + 锁屏壁纸"
            else -> "设置为桌面壁纸"
        }
        btnLock.text = if (dualMode && bothImages) "同时设置为浅色/深色锁屏壁纸" else "设置为锁屏壁纸"
        btnStandard.isEnabled = anyMode
        btnStandard.alpha = if (anyMode) 1f else 0.5f
        // 范围=同时设置桌面+锁屏：桌面按钮已合并写入两端（单槽/双壁纸双槽同理），锁屏按钮置灰
        btnLock.isEnabled = anyMode && !applyBoth
        btnLock.alpha = if (btnLock.isEnabled) 1f else 0.5f
    }

    /** 当前激活模式：true=深色 false=浅色 null=都未选 */
    private fun activeModeIsDark(): Boolean? {
        if (!wallpaperDualSelected()) return false
        return when (rgMode.checkedRadioButtonId) {
            R.id.rbModeDark -> true
            R.id.rbModeLight -> false
            else -> null
        }
    }

    private fun currentSlotBitmap(): Bitmap? =
        if (activeModeIsDark() == true) darkBitmap else lightBitmap

    /** 当前模式自己的裁剪框（0..1 比例，跨切换持久，不因换图清除） */
    private fun modeCropF(dark: Boolean): RectF? = if (dark) darkCropF else lightCropF

    private fun storeModeF(dark: Boolean, f: RectF) {
        if (dark) darkCropF = RectF(f) else lightCropF = RectF(f)
    }

    /** 用裁剪框（比例）直接裁源图（用于"同时设置浅色/深色"的非激活模式位图） */
    private fun cropByRect(bitmap: Bitmap, f: RectF?): Bitmap {
        if (f == null) return bitmap
        val l = (f.left * bitmap.width).coerceIn(0f, bitmap.width.toFloat()).toInt()
        val t = (f.top * bitmap.height).coerceIn(0f, bitmap.height.toFloat()).toInt()
        val r = (f.right * bitmap.width).coerceIn(0f, bitmap.width.toFloat()).toInt()
        val b = (f.bottom * bitmap.height).coerceIn(0f, bitmap.height.toFloat()).toInt()
        if (r <= l || b <= t) return bitmap
        return Bitmap.createBitmap(bitmap, l, t, r - l, b - t)
    }

    /** 切换前把当前裁剪框比例存入当前模式；两图同分辨率时同步传播到另一模式（需求4） */
    private fun captureCropRect() {
        val mode = lastActiveMode ?: return
        val f = cropImageView.getCropRectFractions() ?: return
        val bitmap = (if (mode) darkBitmap else lightBitmap) ?: return
        storeModeF(mode, f)
        val edited = capturedCropEditVersion != cropImageView.cropEditVersion
        capturedCropEditVersion = cropImageView.cropEditVersion
        val other = if (mode) lightBitmap else darkBitmap
        if (edited && displayedInDualMode && other != null
            && other.width == bitmap.width && other.height == bitmap.height
        ) {
            storeModeF(!mode, f)
        }
    }

    /**
     * 预览框跟随激活模式：该模式有缓存图则显示，并恢复该模式自己的裁剪框
     * （0..1 比例，由 onDraw 在 imageRect 就绪时应用，同分辨率双图切换坐标不变）；
     * 无缓存图则清空预览（缓存不清）。
     */
    private fun displayModeImage() {
        val mode = activeModeIsDark()
        lastActiveMode = mode
        displayedInDualMode = wallpaperDualSelected()
        capturedCropEditVersion = cropImageView.cropEditVersion
        val target = when (mode) {
            true -> darkBitmap
            false -> lightBitmap
            null -> return
        }
        // 空态：隐藏裁剪视图本体、显示占位提示；「裁剪比例」卡保持常显
        if (target == null) {
            cropImageView.visibility = View.GONE
            previewPlaceholder.visibility = View.VISIBLE
            tvPreviewHint.text = if (mode == true) "尚未选择深色图片" else "尚未选择图片"
            updatePickButton()
            return
        }
        cropImageView.visibility = View.VISIBLE
        previewPlaceholder.visibility = View.GONE
        cropImageView.setImageBitmap(target)
        cropImageView.reset()
        cropImageView.setCropRectFractions(modeCropF(mode == true))
        cropOptionsCard.visibility = View.VISIBLE
        updatePickButton()
    }

    private fun onModeChanged() {
        captureCropRect()
        displayModeImage()
        updateApplyButtons()
    }

    /**
     * 模块模式下的分模式写入：勾选哪个模式只替换哪个模式的壁纸，另一模式保持不变。
     * 图片经 FileProvider 交给壁纸进程 hook 执行（同进程直调 MIUI 内部 API 免调用方校验）；
     * 浅色/深色配对与当前壁纸类型（image/dark）由 hook 按实际状态处理。
     */
    fun dispatchModeApply(forLock: Boolean) {
        val dualMode = wallpaperDualSelected()
        val wantDark = dualMode && activeModeIsDark() == true
        val wantLight = !dualMode || activeModeIsDark() == false
        if (!wantDark && !wantLight) return
        val bothImages = dualMode && lightBitmap != null && darkBitmap != null

        if (wantDark && darkBitmap == null) {
            AppToasts.show(activity, "请先选择深色图片")
            return
        }
        if (wantLight && lightBitmap == null) {
            AppToasts.show(activity, "请先选择图片")
            return
        }

        captureCropRect()
        var lightCrop: Bitmap? = null
        var darkCrop: Bitmap? = null
        if (bothImages) {
            // 需求2：双图都选 → 一次同时写浅+深，各按自己模式的裁剪框取图
            lightCrop = cropByRect(lightBitmap!!, modeCropF(false))
            darkCrop = cropByRect(darkBitmap!!, modeCropF(true))
        } else {
            val cropped = cropImageView.getCroppedBitmap()
            if (cropped == null) {
                AppToasts.show(activity, "裁剪失败，请重试")
                return
            }
            if (wantDark) darkCrop = cropped else lightCrop = cropped
        }

        val mask = if (bothImages) 3 else if (wantDark) 2 else 1
        // 需求4：范围"同时设置桌面+锁屏"（含双壁纸双槽）一律 which=3 合并写
        val which = when {
            isApplyBothChecked() -> 3
            forLock -> 2
            else -> 1
        }
        // 需求2：单壁纸只走 image 路径；hook 侧 force_image 保证当前为深浅对时也彻底替换
        val forceImage = !dualMode
        val id = UUID.randomUUID().toString()
        val submission = ImageSubmission(
            id,
            File(activity.cacheDir, "wallpaper_apply/$id"),
            SystemClock.elapsedRealtime() + IMAGE_REQUEST_TIMEOUT_MS
        )
        imageSubmissions[id] = submission
        activeImageSubmission = submission
        AppToasts.show(activity, "正在写入壁纸...")
        Thread({
            try {
                if (!submission.directory.mkdirs()) throw IOException("图片缓存目录创建失败")
                val lightFile = lightCrop?.let { encodeToCache(it, "light", submission) }
                val darkFile = darkCrop?.let { encodeToCache(it, "dark", submission) }
                activity.runOnUiThread {
                    if (activeImageSubmission?.id == id) {
                        sendApplyBroadcast(id, which, mask, lightFile, darkFile, forceImage)
                    } else {
                        finishImageSubmission(id)
                    }
                }
            } catch (e: Exception) {
                Log.w("WallpaperSetter", "request=$id unable to stage image", e)
                activity.runOnUiThread {
                    finishImageSubmission(id)
                    AppToasts.show(activity, "图片写入缓存失败，请重试")
                }
            }
        }, "wallpaper-image-stage").start()
    }

    fun isImageApplyPending(): Boolean =
        activeImageSubmission?.let { SystemClock.elapsedRealtime() < it.deadline } == true

    /**
     * 模块模式下的视频写入广播：FileProvider 交视频+缩略图，宿主进程内走官方
     * 视频应用链（setMiuiVideoWallpaper）。which 只用 1/2（视频双按钮各自独立）。
     */
    fun sendVideoApplyBroadcast(which: Int, videoFile: File, thumbFile: File) {
        try {
            val intent = Intent(ACTION_APPLY_WALLPAPER_VIDEO).setPackage(AppContracts.WALLPAPER_PKG)
            intent.putExtra("which", which)
            fun putUri(name: String, file: File) {
                val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", file)
                activity.grantUriPermission(AppContracts.WALLPAPER_PKG, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                intent.putExtra(name, uri.toString())
            }
            putUri("video_uri", videoFile)
            putUri("thumb_uri", thumbFile)
            activity.sendBroadcast(intent)
        } catch (e: Exception) {
            AppToasts.show(activity, "发送失败：${e.message}")
        }
    }

    /**
     * PNG 无损缓存（方案2：目标画布 DISPLAY_P3，与 aod 编辑器链同构）。
     * Canvas 跨色域绘制自动做原色转换（sRGB/DCI-P3 源重编码为 P3 数值，外观不变）；
     * 宿主侧解码/写盘后落 WebP + 520B 命名 ICC "Display P3 Gamut with sRGB Transfer"，
     * 服务端 isWideGamut=true → wide_color 自动置位（广色域显示模式下正确渲染）。
     */
    private fun encodeToCache(bitmap: Bitmap, name: String, submission: ImageSubmission): File {
        val file = File(submission.directory, "$name.png")
        val p3 = ColorSpace.get(ColorSpace.Named.DISPLAY_P3)
        val src = if (bitmap.colorSpace == p3) bitmap else {
            val out = Bitmap.createBitmap(bitmap.width, bitmap.height, Bitmap.Config.ARGB_8888, true, p3)
            Canvas(out).drawBitmap(bitmap, 0f, 0f, null)
            out
        }
        try {
            file.outputStream().use {
                if (!src.compress(Bitmap.CompressFormat.PNG, 0, it)) {
                    throw IOException("图片 PNG 编码失败")
                }
            }
            if (file.length() == 0L) throw IOException("图片缓存为空")
            return file
        } finally {
            if (src !== bitmap) src.recycle()
        }
    }

    private fun sendApplyBroadcast(
        id: String,
        which: Int,
        mask: Int,
        lightFile: File?,
        darkFile: File?,
        forceImage: Boolean
    ) {
        try {
            val intent = Intent(ACTION_APPLY_WALLPAPER_MODE).setPackage(AppContracts.WALLPAPER_PKG)
            intent.putExtra(IMAGE_REQUEST_ID, id)
            intent.putExtra("which", which)
            intent.putExtra("mask", mask)
            if (forceImage) intent.putExtra("force_image", true)
            fun putUri(name: String, file: File?) {
                if (file == null) return
                val uri = FileProvider.getUriForFile(activity, "${activity.packageName}.fileprovider", file)
                activity.grantUriPermission(AppContracts.WALLPAPER_PKG, uri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
                intent.putExtra(name, uri.toString())
            }
            putUri("light_uri", lightFile)
            putUri("dark_uri", darkFile)
            activity.sendBroadcast(intent)
        } catch (e: Exception) {
            finishImageSubmission(id)
            AppToasts.show(activity, "发送失败：${e.message}")
        }
    }

    private fun finishImageSubmission(id: String): Boolean {
        val submission = imageSubmissions.remove(id) ?: return false
        if (activeImageSubmission?.id == id) activeImageSubmission = null
        submission.directory.deleteRecursively()
        return true
    }

    private fun clearVideoApplyCache() {
        try {
            File(activity.cacheDir, "video_apply").deleteRecursively()
        } catch (_: Exception) {
        }
    }

    // ===================== 图片↔视频切换与播放器 =====================

    /** 清空图片分支全部状态（切向视频时） */
    private fun clearImageState() {
        lightBitmap = null
        darkBitmap = null
        lightCropF = null
        darkCropF = null
        lastActiveMode = null
        cropImageView.visibility = View.GONE
        cropOptionsCard.visibility = View.GONE
        previewPlaceholder.visibility = View.GONE
    }

    /** 清空视频分支全部状态（切向图片时/重选） */
    private fun clearVideoState() {
        stopVideoPlayback()
        videoUri = null
    }

    /** 需求1「清空」：只清当前勾选槽（视频=清视频；图片=清当前浅/深槽），另一槽保留 */
    private fun clearCurrentSlot() {
        if (isVideoMode) {
            clearVideoState()
            videoPreview.visibility = View.GONE
            cropImageView.visibility = View.GONE
            cropOptionsCard.visibility = View.GONE
            previewPlaceholder.visibility = View.VISIBLE
            tvPreviewHint.text = "尚未选择图片"
            applyCard.visibility = View.GONE
            updatePickButton()
            updateVideoModeUi()
            updateModeUiVisibility()
            onSelectionChanged?.invoke()
            return
        }
        if (activeModeIsDark() == true) {
            darkBitmap = null
            darkCropF = null
        } else {
            lightBitmap = null
            lightCropF = null
        }
        if (lightBitmap == null && darkBitmap == null) {
            lastActiveMode = null
            cropImageView.visibility = View.GONE
            cropOptionsCard.visibility = View.GONE
            previewPlaceholder.visibility = View.VISIBLE
            tvPreviewHint.text = "尚未选择图片"
            applyCard.visibility = View.GONE
        } else {
            displayModeImage()
        }
        updatePickButton()
        updateApplyButtons()
        onSelectionChanged?.invoke()
    }

    private fun attachPlayer(uri: Uri, surface: Surface) {
        stopVideoPlayback(keepView = true)
        try {
            val player = MediaPlayer()
            player.setDataSource(activity, uri)
            player.setSurface(surface)
            player.setVolume(0f, 0f) // 静音
            player.isLooping = true
            // 画幅自适应：按视频宽高比调整预览高度（不压缩/拉伸）
            player.setOnVideoSizeChangedListener { _, width, height ->
                if (width > 0 && height > 0) {
                    videoPreview.setVideoAspectRatio(width.toFloat() / height)
                }
            }
            player.prepareAsync()
            player.setOnPreparedListener { it.start() }
            videoPlayer = player
        } catch (t: Exception) {
            android.util.Log.e("WallpaperSetter", "video preview failed", t)
            AppToasts.show(activity, "视频预览启动失败：${t.message}")
        }
    }

    private fun stopVideoPlayback(keepView: Boolean = false) {
        try {
            videoPlayer?.release()
        } catch (_: Exception) {
        }
        videoPlayer = null
        if (!keepView) {
            videoPreview.visibility = View.GONE
        }
    }
}
