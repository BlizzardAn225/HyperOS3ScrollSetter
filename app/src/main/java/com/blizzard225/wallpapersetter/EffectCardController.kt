package com.blizzard225.wallpapersetter

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.SharedPreferences
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.RadioGroup
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.chip.ChipGroup
import com.google.android.material.materialswitch.MaterialSwitch
import com.google.android.material.textfield.TextInputEditText
import io.github.libxposed.service.XposedService

/**
 * 壁纸效果卡片（方案5）：
 * 可见性 = 模块激活 && 桌面/锁屏当前壁纸均为静态类型（image/dark）——
 * 当前壁纸类型经宿主代查（getter 受 READ_WALLPAPER/白名单门禁，app 无权直读，
 * 广播 ACTION_QUERY_WALLPAPER_STATE → 宿主 ACTION_WALLPAPER_STATE 回传）。
 * 效果设置走 tx27 changeMiuiWallpaperInfo 直调——改内存真值并自动落盘 +
 * 写 Settings + dispatch，实时生效无需重启；三档渲染模式写入 libxposed 远程偏好，
 * 供系统进程和壁纸进程启动时读取。宿主广播只同步 Settings 镜像。
 * 效果类型用 chips 自适应横向排列（同裁剪比例卡风格）；内部效果 ID 不在
 * UI 显示：原图=0、模糊=30000、透镜=60000、细条纹/粗条纹/棱镜/细线/波纹=
 * 10000..10004、水波=70000；磨砂=enable_blur。不放 70001 涟漪（OS4 缺
 * miuix.mgl，选中即崩）。
 */
class EffectCardController(
    private val activity: AppCompatActivity,
    private val activation: () -> ModuleActivation,
    /** app 内已选择视频（未应用的选片也隐藏效果卡：效果对视频无意义） */
    private val isVideoSelected: () -> Boolean
) {

    /** 高级设置行：远程偏好键 / 默认值 / 允许上限 / 输入框 id */
    private data class RadiusRow(val key: String, val default: Int, val max: Int, val editId: Int)

    private companion object {
        const val MODE_DEFAULT = 0
        const val MODE_ENHANCED = 1
        const val MODE_FORCE = 2
        const val MODE_SETTING = "wallpaper_effect_mode"
        const val LEGACY_MODE_SETTING = "wallpaper_force_effect_enabled"
        const val MODE_PREFS = "wallpaper_effect_prefs"
        const val PENDING_MODE = "pending_wallpaper_effect_mode"
        const val CONFIRMED_MODE = "confirmed_wallpaper_effect_mode"
        const val LEGACY_FORCE = "force_effect_enabled"
        const val MODE_EXTRA = "effect_mode"
        const val HOST_QUERY_TIMEOUT_MS = 2000L
        const val HOST_QUERY_ATTEMPTS = 2
        const val LENS_KEY = "lens_radius_60000"
        const val LEGACY_LENS_KEY = "blur_radius_60000"
        /** 高级设置行（顺序必须与模块 BlurRadiusConfig.KEYS 一致） */
        val RADIUS_ROWS = listOf(
            RadiusRow("blur_radius_10000", 10, 76, R.id.editBlurRadius10000),
            RadiusRow("blur_radius_10001", 25, 76, R.id.editBlurRadius10001),
            RadiusRow("blur_radius_10002", 8, 76, R.id.editBlurRadius10002),
            RadiusRow("blur_radius_10003", 25, 76, R.id.editBlurRadius10003),
            RadiusRow("blur_radius_10004", 20, 76, R.id.editBlurRadius10004),
            RadiusRow("blur_radius_30000", 76, 76, R.id.editBlurRadius30000),
            RadiusRow(LENS_KEY, 888, 2000, R.id.editLensRadius60000),
            RadiusRow("lens_radius2_60000", 470, 2000, R.id.editLensRadius2),
            RadiusRow("lens_capsule_60000", 210, 2000, R.id.editLensCapsuleRadius),
            RadiusRow("lens_corner_60000", 110, 2000, R.id.editLensCornerRadius)
        )
    }

    private val ACTION_UPDATE_FORCE_EFFECT =
        "com.blizzard225.wallpapersetter.ACTION_UPDATE_FORCE_EFFECT"
    private val ACTION_QUERY_WALLPAPER_STATE =
        "com.blizzard225.wallpapersetter.ACTION_QUERY_WALLPAPER_STATE"
    private val ACTION_UPDATE_BLUR_RADIUS =
        "com.blizzard225.wallpapersetter.ACTION_UPDATE_BLUR_RADIUS"
    private lateinit var effectCard: View
    private lateinit var rgEffectMode: RadioGroup
    private lateinit var tvEffectModeHint: TextView
    private lateinit var tvEffectWorking: TextView
    private lateinit var chipGroupEffect: ChipGroup
    private lateinit var swEffectBlur: MaterialSwitch
    private lateinit var layoutAdvancedHeader: View
    private lateinit var layoutAdvancedContent: View
    private lateinit var tvAdvancedArrow: TextView
    private lateinit var btnSaveBlurRadius: MaterialButton
    private lateinit var btnEffectHome: MaterialButton
    private lateinit var btnEffectLock: MaterialButton
    private val radiusEdits = mutableListOf<Pair<RadiusRow, TextInputEditText>>()
    private lateinit var modePrefs: SharedPreferences
    private var modeService: XposedService? = null
    private var remoteModePrefs: SharedPreferences? = null
    private var savedMode: Int? = null
    private var remoteModeLoaded = false
    private val modeReadHandler = Handler(Looper.getMainLooper())

    private fun isActive(): Boolean = activation() == ModuleActivation.ACTIVE

    private enum class HostState { CHECKING, READY, NEEDS_RESTART }
    private var hostState = HostState.CHECKING
    private val hostHandler = Handler(Looper.getMainLooper())
    private var hostQueryAttempts = 0
    private val hostTimeout = Runnable {
        if (isActive()) {
            if (hostQueryAttempts < HOST_QUERY_ATTEMPTS) {
                probeWallpaperHost()
            } else {
                Log.w("WallpaperSetter", "No wallpaper host response after $hostQueryAttempts queries")
                clearHostState(HostState.NEEDS_RESTART)
                updateVisibility()
            }
        }
    }

    /** 宿主代查的当前壁纸类型（null=未知，按非静态处理） */
    private var typeHome: String? = null
    private var typeLock: String? = null

    /** 宿主回传的当前工作档位（壁纸进程启动时读取；-1=未知）。用于判断选中档位是否需重启 */
    private var workingMode = -1

    /** ping 宿主的一次性回调（重启壁纸按钮用于判断宿主是否已注入模块） */
    private var pendingPing: ((Boolean) -> Unit)? = null
    private val pingHandler = Handler(Looper.getMainLooper())

    private val stateReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (!isActive() || intent == null) return
            hostHandler.removeCallbacks(hostTimeout)
            val version = intent.getIntExtra(AppContracts.HOST_MODULE_VERSION, -1)
            if (version == BuildConfig.VERSION_CODE) {
                hostState = HostState.READY
                if (intent.getBooleanExtra(AppContracts.HOST_TYPES_INCLUDED, true)) {
                    typeHome = intent.getStringExtra("type_home")
                    typeLock = intent.getStringExtra("type_lock")
                }
                workingMode = intent.getIntExtra(MODE_EXTRA, -1)
                Log.i("WallpaperSetter", "wallpaper state: home=$typeHome lock=$typeLock effectMode=$workingMode")
            } else {
                clearHostState(HostState.NEEDS_RESTART)
            }
            updateVisibility()
            // An old host can also handle the restart broadcast.
            pendingPing?.let { cb ->
                pendingPing = null
                pingHandler.removeCallbacksAndMessages(null)
                cb(true)
            }
        }
    }

    /**
     * 探测宿主进程是否已注入模块（响应查询即存活）。LSPosed 只在进程 fork 时
     * 注入：模块（重新）启用后未重启的存量壁纸进程收不到任何广播——重启壁纸
     * 按钮据此决定走宿主自杀还是降级 Shizuku/Root。
     */
    fun pingHost(timeoutMs: Long = 2000, cb: (Boolean) -> Unit) {
        if (!isActive()) {
            cb(false)
            return
        }
        pendingPing = cb
        pingHandler.removeCallbacksAndMessages(null)
        pingHandler.postDelayed({
            pendingPing?.let { p ->
                pendingPing = null
                p(false)
            }
        }, timeoutMs)
        queryWallpaperState(forceProbe = true)
    }

    /** 效果 chip id → effect_id（UI 不显示数值） */
    private val effectIds = mapOf(
        R.id.chipEffect0 to 0,
        R.id.chipEffect10000 to 10000,
        R.id.chipEffect10001 to 10001,
        R.id.chipEffect10002 to 10002,
        R.id.chipEffect10003 to 10003,
        R.id.chipEffect10004 to 10004,
        R.id.chipEffect30000 to 30000,
        R.id.chipEffect60000 to 60000,
        R.id.chipEffect70000 to 70000
    )

    fun setup() {
        effectCard = activity.findViewById(R.id.effectCard)
        rgEffectMode = activity.findViewById(R.id.rgEffectMode)
        tvEffectModeHint = activity.findViewById(R.id.tvEffectModeHint)
        tvEffectWorking = activity.findViewById(R.id.tvEffectWorking)
        chipGroupEffect = activity.findViewById(R.id.chipGroupEffect)
        swEffectBlur = activity.findViewById(R.id.swEffectBlur)
        // 磨砂行：标题/注释点击也能切换开关（开关本体仍在行尾右侧）
        activity.findViewById<View>(R.id.layoutBlurSwitchRow).setOnClickListener {
            swEffectBlur.isChecked = !swEffectBlur.isChecked
        }
        layoutAdvancedHeader = activity.findViewById(R.id.layoutAdvancedHeader)
        layoutAdvancedContent = activity.findViewById(R.id.layoutAdvancedContent)
        tvAdvancedArrow = activity.findViewById(R.id.tvAdvancedArrow)
        btnSaveBlurRadius = activity.findViewById(R.id.btnSaveBlurRadius)
        radiusEdits.clear()
        for (row in RADIUS_ROWS) {
            radiusEdits += row to activity.findViewById<TextInputEditText>(row.editId)
        }
        layoutAdvancedHeader.setOnClickListener { toggleAdvancedSettings() }
        btnSaveBlurRadius.setOnClickListener { saveBlurRadius() }

        modePrefs = activity.getSharedPreferences(MODE_PREFS, Context.MODE_PRIVATE)
        loadBlurRadiusInputs()
        savedMode = readFallbackMode()
        // Radio button state is rendered from preferences. Only user clicks can queue writes.
        rgEffectMode.isSaveFromParentEnabled = false
        rgEffectMode.findViewById<View>(R.id.rbEffectDefault).setOnClickListener { chooseMode(MODE_DEFAULT) }
        rgEffectMode.findViewById<View>(R.id.rbEffectEnhanced).setOnClickListener { chooseMode(MODE_ENHANCED) }
        rgEffectMode.findViewById<View>(R.id.rbEffectForce).setOnClickListener { chooseMode(MODE_FORCE) }

        btnEffectHome = activity.findViewById(R.id.btnEffectHome)
        btnEffectHome.setOnClickListener {
            applyEffect(which = 1)
        }
        btnEffectLock = activity.findViewById(R.id.btnEffectLock)
        btnEffectLock.setOnClickListener {
            applyEffect(which = 2)
        }

        // 宿主代查的壁纸状态回传（RECEIVER_EXPORTED：宿主进程发来的定向广播）
        val stateFilter = IntentFilter(AppContracts.ACTION_WALLPAPER_STATE)
        if (Build.VERSION.SDK_INT >= 33) {
            activity.registerReceiver(stateReceiver, stateFilter, Context.RECEIVER_EXPORTED)
        } else {
            activity.registerReceiver(stateReceiver, stateFilter)
        }
        updateVisibility()
    }

    fun teardown() {
        pingHandler.removeCallbacksAndMessages(null)
        modeReadHandler.removeCallbacksAndMessages(null)
        hostHandler.removeCallbacks(hostTimeout)
        try {
            activity.unregisterReceiver(stateReceiver)
        } catch (_: Exception) {
        }
    }

    /**
     * 状态变化/Resume 入口。可见性策略（1.9.0 全模式可见）：未激活时按
     * "未选视频"直接显示；激活时由查询结果驱动——只发查询，回传后
     * stateReceiver → updateVisibility 决定显隐（避免多次 refresh 间用空状态闪断）。
     */
    fun refresh() {
        if (isActive()) {
            if (pendingMode() != null) syncMode()
            queryWallpaperState()
        }
        updateVisibility()
    }

    /** 选片状态变化入口（选了视频/切回图片）：不重查系统，仅按已知状态重估可见性 */
    fun onSelectionChanged() {
        updateVisibility()
    }

    /** 可见性：全模式可见（免Root 也能设效果）；模块激活时要求桌面/锁屏均为静态壁纸 */
    private fun updateVisibility() {
        val static = isStaticType(typeHome) && isStaticType(typeLock)
        val active = isActive()
        val typesUnknown = typeHome == null || typeLock == null
        val show = !isVideoSelected() && (!active || hostState != HostState.READY || typesUnknown || static)
        effectCard.visibility = if (show) View.VISIBLE else View.GONE
        val canApply = !active || (hostState == HostState.READY && static)
        btnEffectHome.isEnabled = canApply
        btnEffectLock.isEnabled = canApply
        updateModeAvailability()
    }

    /**
     * 模块未激活（免Root）时：档位锁定默认（增强/强制不可选），
     * 高级设置依赖模块 hook，整块隐藏。宽限期内不锁——先显示持久档位，
     * 等 binder 到达（真激活→保持）或宽限期届满（确认未激活→锁默认）。
     */
    private fun updateModeAvailability() {
        val active = isActive()
        rgEffectMode.findViewById<View>(R.id.rbEffectDefault).isEnabled = active
        rgEffectMode.findViewById<View>(R.id.rbEffectEnhanced)?.isEnabled = active
        rgEffectMode.findViewById<View>(R.id.rbEffectForce)?.isEnabled = active
        layoutAdvancedHeader.visibility = if (active) View.VISIBLE else View.GONE
        if (!active) {
            layoutAdvancedContent.visibility = View.GONE
            tvAdvancedArrow.text = "▼"
        }
        renderMode()
        // 此处可能把折叠内容强制收起（未激活），间距随之重算
        if (::btnEffectHome.isInitialized) updateAdvancedSpacing()
    }

    private fun isStaticType(type: String?) = type == "image" || type == "dark"

    fun onModeServiceChanged(service: XposedService?) {
        if (modeService === service) return
        modeService = service
        remoteModePrefs = null
        remoteModeLoaded = false
        modeReadHandler.removeCallbacksAndMessages(null)
        clearHostState(HostState.CHECKING)
        if (service != null) {
            refreshSavedMode()
            loadBlurRadiusInputs()
            // A service can be replaced while the overall activation state stays active.
            if (isActive()) refresh()
        }
    }

    fun confirmModeBeforeRestart(): Boolean =
        !isActive() || pendingMode() == null || syncMode()

    fun onWallpaperRestarted() {
        clearHostState(HostState.CHECKING)
        updateVisibility()
    }

    private fun clearHostState(state: HostState) {
        hostHandler.removeCallbacks(hostTimeout)
        hostState = state
        workingMode = -1
        typeHome = null
        typeLock = null
    }

    private fun chooseMode(mode: Int) {
        if (!isActive() || mode == (pendingMode() ?: savedMode)) return
        modePrefs.edit().putInt(PENDING_MODE, mode).apply()
        syncMode()
        renderMode()
        if (workingMode != mode) {
            showToast(activity.getString(R.string.effect_mode_restart_wallpaper))
        }
    }

    private fun renderMode() {
        val state = activation()
        val mode = when (state) {
            ModuleActivation.INACTIVE -> MODE_DEFAULT
            ModuleActivation.DETECTING -> pendingMode() ?: savedMode
            ModuleActivation.ACTIVE -> pendingMode() ?: savedMode ?: MODE_DEFAULT.takeIf { remoteModeLoaded }
        }
        rgEffectMode.check(when (mode) {
            MODE_ENHANCED -> R.id.rbEffectEnhanced
            MODE_FORCE -> R.id.rbEffectForce
            MODE_DEFAULT -> R.id.rbEffectDefault
            else -> View.NO_ID
        })
        val hint = when (mode) {
            MODE_ENHANCED -> R.string.effect_mode_enhanced_hint
            MODE_FORCE -> R.string.effect_mode_force_hint
            MODE_DEFAULT -> R.string.effect_mode_default_hint
            else -> null
        }?.let(activity::getString).orEmpty()
        val needsRestart = state == ModuleActivation.ACTIVE && hostState != HostState.NEEDS_RESTART &&
            (pendingMode() != null || (workingMode >= 0 && workingMode != mode))
        tvEffectModeHint.text = if (needsRestart) {
            "$hint\n${activity.getString(R.string.effect_mode_restart_wallpaper)}"
        } else {
            hint
        }
        tvEffectWorking.text = when (state) {
            ModuleActivation.DETECTING -> "正在检测模块激活…"
            ModuleActivation.INACTIVE -> "当前工作在 默认"
            ModuleActivation.ACTIVE -> when (hostState) {
                HostState.CHECKING -> "正在查询工作档位…"
                HostState.NEEDS_RESTART -> "尚未注入，需要重启「壁纸」"
                HostState.READY -> when (workingMode) {
                    MODE_DEFAULT -> "当前工作在 默认"
                    MODE_ENHANCED -> "当前工作在 增强"
                    MODE_FORCE -> "当前工作在 强制"
                    else -> "正在查询工作档位…"
                }
            }
        }
    }

    private fun pendingMode(): Int? =
        modePrefs.getInt(PENDING_MODE, -1).takeIf { it in MODE_DEFAULT..MODE_FORCE }

    private fun refreshSavedMode(retries: Int = 3) {
        if (modeService == null) return
        try {
            val preferences = remotePreferences() ?: return
            val remote = preferences.getInt(MODE_SETTING, -1)
            remoteModeLoaded = true
            if (remote in MODE_DEFAULT..MODE_FORCE) {
                rememberMode(remote)
            }
            renderMode()
        } catch (failure: Exception) {
            Log.w("WallpaperSetter", "Could not read remote wallpaper mode", failure)
            remoteModePrefs = null
            if (retries > 0) {
                modeReadHandler.postDelayed({ refreshSavedMode(retries - 1) }, 400)
            }
        }
    }

    private fun rememberMode(mode: Int) {
        savedMode = mode
        if (modePrefs.getInt(CONFIRMED_MODE, -1) != mode) {
            modePrefs.edit().putInt(CONFIRMED_MODE, mode).apply()
        }
    }

    private fun readFallbackMode(): Int? {
        val confirmed = modePrefs.getInt(CONFIRMED_MODE, -1)
        if (confirmed in MODE_DEFAULT..MODE_FORCE) return confirmed
        val saved = secureMode(MODE_SETTING)
        if (saved != null && saved in MODE_DEFAULT..MODE_FORCE) return saved
        return when (secureMode(LEGACY_MODE_SETTING)) {
            1 -> MODE_FORCE
            0 -> MODE_ENHANCED
            else -> when {
                !modePrefs.contains(LEGACY_FORCE) -> null
                modePrefs.getBoolean(LEGACY_FORCE, false) -> MODE_FORCE
                else -> MODE_ENHANCED
            }
        }
    }

    private fun secureMode(key: String): Int? = try {
        Settings.Secure.getString(activity.contentResolver, key)?.toIntOrNull()
    } catch (_: Exception) {
        null
    }

    private fun remotePreferences(): SharedPreferences? {
        remoteModePrefs?.let { return it }
        return modeService?.getRemotePreferences(MODE_PREFS).also { remoteModePrefs = it }
    }

    private fun syncMode(): Boolean {
        // 只有用户的显式选择（PENDING）才写远端：selectedMode 可能是宽限期/未激活的
        // 显示锁定值，反写会覆盖已保存档位（"重进被重置为默认"的根因）
        val mode = pendingMode() ?: return true
        try {
            val remote = remotePreferences() ?: return false
            if (!remote.edit().putInt(MODE_SETTING, mode).commit()) {
                Log.w("WallpaperSetter", "Remote wallpaper mode commit failed: $mode")
                return false
            }
            Log.i("WallpaperSetter", "Remote wallpaper mode committed: $mode")
        } catch (failure: Exception) {
            Log.w("WallpaperSetter", "Could not save remote wallpaper mode", failure)
            return false
        }
        modePrefs.edit().remove(PENDING_MODE).apply()
        rememberMode(mode)
        renderMode()
        sendModeBroadcast(mode)
        return true
    }

    /** 向宿主查询当前壁纸类型（getter 门禁由宿主代查；宿主死亡时丢失，下次 refresh 补发） */
    private fun queryWallpaperState(forceProbe: Boolean = false) {
        if (hostHandler.hasCallbacks(hostTimeout)) {
            if (forceProbe) sendWallpaperStateQuery()
            return
        }
        hostQueryAttempts = 0
        probeWallpaperHost()
    }

    private fun probeWallpaperHost() {
        hostQueryAttempts++
        hostHandler.postDelayed(hostTimeout, HOST_QUERY_TIMEOUT_MS)
        sendWallpaperStateQuery()
    }

    private fun sendWallpaperStateQuery() {
        try {
            activity.sendBroadcast(
                Intent(ACTION_QUERY_WALLPAPER_STATE)
                    .setPackage(AppContracts.WALLPAPER_PKG)
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND))
        } catch (failure: Exception) {
            Log.w("WallpaperSetter", "Could not query wallpaper host", failure)
        }
    }

    /** 广播仅写 Secure 镜像与日志（syncMode 仅在用户显式选择后调用） */
    private fun sendModeBroadcast(mode: Int) {
        try {
            val intent = Intent(ACTION_UPDATE_FORCE_EFFECT).setPackage(AppContracts.WALLPAPER_PKG)
            intent.putExtra(MODE_EXTRA, mode)
            activity.sendBroadcast(intent)
        } catch (_: Exception) {
        }
    }

    /** 效果卡提示统一走全局 AppToasts（单实例可打断，快速连点不排队占屏） */
    private fun showToast(message: String) {
        AppToasts.show(activity, message)
    }

    /** 高级设置折叠：点击标题行展开/收起 */
    private fun toggleAdvancedSettings() {
        val expand = layoutAdvancedContent.visibility != View.VISIBLE
        layoutAdvancedContent.visibility = if (expand) View.VISIBLE else View.GONE
        tvAdvancedArrow.text = if (expand) "▲" else "▼"
        updateAdvancedSpacing()
    }

    /**
     * 折叠时标题行只有 8dp 自带 padding，与「应用桌面壁纸效果」按钮过近：
     * 折叠态给按钮补 12dp 上边距；展开态归零（间距由保存按钮的 16dp marginBottom 提供）。
     */
    private fun updateAdvancedSpacing() {
        val lp = btnEffectHome.layoutParams as? ViewGroup.MarginLayoutParams ?: return
        val margin = if (layoutAdvancedContent.visibility == View.VISIBLE) 0
            else (12 * activity.resources.displayMetrics.density).toInt()
        if (lp.topMargin != margin) {
            lp.topMargin = margin
            btnEffectHome.layoutParams = lp
        }
    }

    /** 回填上次保存的半径（远程偏好优先，本地镜像兜底；空=显示灰色默认 hint） */
    private fun loadBlurRadiusInputs() {
        val remote = try {
            remotePreferences()
        } catch (_: Exception) {
            null
        }
        for ((row, edit) in radiusEdits) {
            val value = try {
                when {
                    remote == null -> localRadius(row)
                    row.key == LENS_KEY && !remote.contains(LENS_KEY) ->
                        remote.getInt(LEGACY_LENS_KEY, -1)
                    else -> remote.getInt(row.key, -1)
                }
            } catch (_: Exception) {
                localRadius(row)
            }
            edit.setText(if (value in 1..row.max) value.toString() else "")
        }
    }

    private fun localRadius(row: RadiusRow): Int {
        val key = "applied_${row.key}"
        return if (row.key == LENS_KEY && !modePrefs.contains(key)) {
            modePrefs.getInt("applied_$LEGACY_LENS_KEY", -1)
        } else {
            modePrefs.getInt(key, -1)
        }
    }

    /**
     * 保存十项半径：远程偏好（跨进程持久化）+ 本地镜像 + 广播（运行期热更新）。
     * 修改由壁纸进程在下一次“设置效果”重建程序/重烘焙时读取，无需重启壁纸。
     */
    private fun saveBlurRadius() {
        val remote = try {
            remotePreferences()
        } catch (_: Exception) {
            null
        }
        if (remote == null) {
            // 未激活时高级设置整块不可达，此路径=服务刚断/远程偏好暂不可用
            showToast("模块连接不可用，请稍后重试")
            return
        }
        val remoteEditor = remote.edit()
        val localEditor = modePrefs.edit()
        remoteEditor.remove(LEGACY_LENS_KEY)
        localEditor.remove("applied_$LEGACY_LENS_KEY")
        val intent = Intent(ACTION_UPDATE_BLUR_RADIUS).setPackage(AppContracts.WALLPAPER_PKG)
        for ((row, edit) in radiusEdits) {
            val key = row.key
            val text = edit.text?.toString()?.trim().orEmpty()
            if (text.isEmpty()) {
                remoteEditor.remove(key)
                localEditor.remove("applied_$key")
                intent.putExtra(key, -1)
            } else {
                val value = text.toIntOrNull()
                if (value == null || value !in 1..row.max) {
                    showToast(if (row.max > 76) "请输入 1-2000 的整数" else "请输入 1-76 的整数")
                    return
                }
                remoteEditor.putInt(key, value)
                localEditor.putInt("applied_$key", value)
                intent.putExtra(key, value)
            }
        }
        val committed = try {
            remoteEditor.commit()
        } catch (_: Exception) {
            false
        }
        if (!committed) {
            showToast("保存失败，请重试")
            return
        }
        localEditor.apply()
        try {
            activity.sendBroadcast(intent)
        } catch (_: Exception) {
        }
        showToast("已保存，点击设置效果生效")
    }

    private fun applyEffect(which: Int) {
        val effectId = chipGroupEffect.checkedChipIds.firstOrNull()?.let { effectIds[it] }
        if (effectId == null) {
            showToast("请先选择效果类型")
            return
        }
        showToast(if (which == 1) "正在应用桌面壁纸效果..." else "正在应用锁屏壁纸效果...")
        MiuiWallpaperServiceClient.changeWallpaperInfo(
            activity, which, effectId, swEffectBlur.isChecked
        ) { ok, error ->
            activity.runOnUiThread {
                if (ok) {
                    showToast("效果已应用")
                } else {
                    showToast("效果应用失败：$error")
                }
            }
        }
    }
}
