package com.blizzard225.wallpapersetter

import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.View
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.google.android.material.button.MaterialButton
import com.google.android.material.card.MaterialCardView
import rikka.shizuku.Shizuku

enum class ModuleActivation { DETECTING, INACTIVE, ACTIVE }

/**
 * 模块激活状态 + Shizuku 域（自 MainActivity 拆出）：
 * 状态卡片（含激活 binder 1s 宽限检测）、Shizuku 初始化与授权、
 * 随屏滚动/壁纸缩放命令卡片（自动执行或复制命令）。
 * 状态落定后的联动（防压暗文案、宿主设备卡、模式行显隐）经 [onStatusApplied] 回调宿主。
 */
class ShizukuModuleController(
    private val activity: AppCompatActivity,
    private val onStatusApplied: () -> Unit
) {

    var activation: ModuleActivation = ModuleActivation.DETECTING
        private set
    val moduleActive: Boolean get() = activation == ModuleActivation.ACTIVE

    private var shizukuAvailable = false
    private var shizukuPermissionGranted = false

    // 实例级：授权监听与本控制器实例绑定（teardown 移除、Activity 重建后需重注册）
    private var shizukuInitialized = false

    private companion object {
        // 进程级一次性标志：实例字段随 Activity 旋转重建归零，拒绝过授权的用户每转
        // 一次屏就会被再次弹授权框/再收一次掉线提示，违背"只发一次"的注释承诺
        // shizukuPermissionRequested = 已自动请求过授权（拒绝后不再自动打扰，走"复制命令"模式）
        // shizukuUnavailableWarned = 掉线 toast 只发一次
        var shizukuPermissionRequested = false
        var shizukuUnavailableWarned = false
    }

    // 激活 binder 异步到达（通常 <1s）：打开 app 后先宽限 1s 再判"未激活"/初始化
    // Shizuku，避免已启用模块时闪"未激活"和"未检测到 Shizuku"提示（service 链路时序）
    private val mainHandler = Handler(Looper.getMainLooper())
    private var graceDeadline = 0L

    private val SHIZUKU_PERMISSION_REQUEST_CODE = 1001

    private lateinit var moduleStatusCard: MaterialCardView
    private lateinit var moduleStatusIcon: TextView
    private lateinit var moduleStatusText: TextView
    private lateinit var scrollCard: View
    private lateinit var jitterCard: View
    private lateinit var btnZoomOff: MaterialButton
    private lateinit var btnZoomOn: MaterialButton
    private lateinit var btnCopyCommand: MaterialButton

    private val permissionListener =
        Shizuku.OnRequestPermissionResultListener { requestCode, grantResult ->
            if (requestCode == SHIZUKU_PERMISSION_REQUEST_CODE) {
                shizukuPermissionGranted =
                    grantResult == PackageManager.PERMISSION_GRANTED
                updateModuleStatusCard()
                updateButtonState()
                // 授权状态变化联动宿主（重启壁纸按钮等依赖 Shizuku 可用性，
                // Android 17 上 Shizuku 授权可能延迟/异常到达，不回调会停留在旧状态）
                onStatusApplied()

                // Shizuku 后启动/重连后补发授权结果、或用户在其他入口补授时，
                // permissionListener 会迟到触发——补一次完整 refresh（含同步实况），
                // 状态卡不会停留在旧值
                if (!moduleActive) {
                    refresh()
                }

                AppToasts.show(activity, if (shizukuPermissionGranted) "Shizuku 权限已授予" else "Shizuku 权限被拒绝")
            }
        }

    fun setup() {
        moduleStatusCard = activity.findViewById(R.id.moduleStatusCard)
        moduleStatusIcon = activity.findViewById(R.id.moduleStatusIcon)
        moduleStatusText = activity.findViewById(R.id.moduleStatusText)
        scrollCard = activity.findViewById(R.id.scrollCard)
        jitterCard = activity.findViewById(R.id.jitterCard)
        btnZoomOff = activity.findViewById(R.id.btnZoomOff)
        btnZoomOn = activity.findViewById(R.id.btnZoomOn)
        btnCopyCommand = activity.findViewById(R.id.btnCopyCommand)
    }

    fun teardown() {
        // initShizuku 已并入 syncShizukuStatus：只要注册过监听就移除（Shizuku 掉线
        // 不代表监听没注册过，旧条件会漏移除）
        mainHandler.removeCallbacksAndMessages(null)
        if (shizukuInitialized) {
            Shizuku.removeRequestPermissionResultListener(permissionListener)
        }
    }

    /** Shizuku 通道当前可用（已连接且已授权）——「重启壁纸」按钮的降级判定之一 */
    fun shizukuUsable(): Boolean = shizukuAvailable && shizukuPermissionGranted

    /**
     * 激活状态是否仍在检测（宽限期未武装或未满）——「重启壁纸」按钮的启用门之一：
     * 检测未出结果前保持禁用，避免模块 binder / Shizuku 实况尚未同步时误点。
     * graceDeadline==0（尚未武装，如控制器刚构造、binder 未回调）也视作检测中，
     * 供效果卡片在冷启动 setup 阶段不把档位锁定为默认。
     */
    val statusPending: Boolean
        get() = activation == ModuleActivation.DETECTING

    /**
     * 「重启壁纸」按钮的 Shizuku 降级通道（方案1）：shell 持 FORCE_STOP_PACKAGES。
     * 用于未激活，以及激活但宿主进程未注入模块的存量进程（ping 不通时）——
     * 由调用方决定何时使用。前置检查失败走统一掉线反馈并返回 false（调用方
     * 继续尝试 Root 通道）。
     */
    fun forceStopWallpaperIfPossible(): Boolean {
        if (!(isShizukuAvailable() && isShizukuPermissionGranted())) return false
        runShizukuAction { ShizukuRunner.exec("am", "force-stop", "com.miui.miwallpaper") }
        return true
    }

    /** 上次触发激活关联联动的激活状态（null=尚未落定）；无变化则跳过联动，避免重启壁纸后的重复刷新重放显隐 */
    /** 模块状态刷新入口（onCreate / onResume / service binder 事件）。宽限期内只刷检测中卡片 */
    fun refresh() {
        val previous = activation
        activation = if (ModuleStatus.isActive) {
            graceDeadline = 0L
            ModuleActivation.ACTIVE
        } else {
            val now = SystemClock.uptimeMillis()
            if (graceDeadline == 0L) {
                graceDeadline = now + 1000
                mainHandler.postDelayed({ refresh() }, 1000)
            }
            if (now < graceDeadline) ModuleActivation.DETECTING else ModuleActivation.INACTIVE
        }
        if (statusPending) {
            moduleStatusCard.setCardBackgroundColor(Color.parseColor("#C4C4C4"))
            moduleStatusIcon.text = "…"
            moduleStatusText.text = "正在检测模块激活…"
            if (previous != activation) onStatusApplied()
            return
        }
        if (!moduleActive) {
            syncShizukuStatus()
        }
        updateModuleStatusCard()
        if (previous != activation) onStatusApplied()
        updateButtonState()
    }

    /**
     * 每次未激活 refresh 时同步 Shizuku 可用性/授权实况（先于状态卡渲染）：
     * - 授权对话框/静默授权（grantListener 不触发）→ 本轮即得"免Root工作中"；
     * - Shizuku 后启动/掉线重连/用户在 Shizuku app 里补授 → 下次 refresh 自愈；
     * - 监听只注册一次；自动请求授权只试一次（拒绝后不再打扰，走"复制命令"模式）；
     * - 缺席提示只发一次。
     */
    private fun syncShizukuStatus() {
        val available = isShizukuAvailable()
        val granted = if (available) isShizukuPermissionGranted() else false

        if (available != shizukuAvailable) {
            shizukuAvailable = available
            shizukuPermissionGranted = granted
        } else if (granted != shizukuPermissionGranted) {
            // 同为可用但授权状态变化：Shizuku (重)启动后 manager 复活 / 未授权时
            // 用户在 Shizuku app 里手动补授——前者也会走到这里（绑定是异步的，监听
            // 尚未注册：onBinderReceived 之后 binderReceivedListener 才补发）
            shizukuPermissionGranted = granted
        }

        if (shizukuAvailable) {
            if (!shizukuInitialized) {
                shizukuInitialized = true
                Shizuku.addRequestPermissionResultListener(permissionListener)
                if (!shizukuPermissionGranted && !shizukuPermissionRequested) {
                    shizukuPermissionRequested = true
                    requestShizukuPermission()
                }
            }
        } else if (!shizukuUnavailableWarned) {
            shizukuUnavailableWarned = true
            shizukuPermissionGranted = false
            AppToasts.show(activity, "未检测到 Shizuku，将使用复制命令模式")
        }
    }

    private fun updateModuleStatusCard() {
        when {
            moduleActive -> {
                moduleStatusCard.setCardBackgroundColor(Color.parseColor("#31D362"))
                moduleStatusIcon.text = "✓"
                moduleStatusText.text = "已激活\nLSPosed"
            }
            shizukuPermissionGranted -> {
                moduleStatusCard.setCardBackgroundColor(Color.parseColor("#FF9A2F"))
                moduleStatusIcon.text = "○"
                moduleStatusText.text = "免Root工作中\nShizuku"
            }
            else -> {
                moduleStatusCard.setCardBackgroundColor(Color.parseColor("#FF0000"))
                moduleStatusIcon.text = "✕"
                moduleStatusText.text = "未激活\nNone"
            }
        }
    }

    private fun isShizukuAvailable(): Boolean {
        return try {
            // 直接以 pingBinder 的结果为准（旧写法忽略返回值，Shizuku 已死时也判为可用）
            Shizuku.pingBinder()
        } catch (_: Exception) {
            false
        }
    }

    private fun isShizukuPermissionGranted(): Boolean {
        return try {
            Shizuku.checkSelfPermission() ==
                    PackageManager.PERMISSION_GRANTED
        } catch (_: Exception) {
            false
        }
    }

    private fun requestShizukuPermission() {
        try {
            Shizuku.requestPermission(
                SHIZUKU_PERMISSION_REQUEST_CODE
            )
        } catch (e: Exception) {
            AppToasts.show(activity, "请求 Shizuku 权限失败：${e.message}")
        }
    }

    /**
     * Shizuku 掉线/丢权限的统一反馈：状态卡片转"未激活"并提示。
     * 前置检查发现掉线、或命令执行中掉线（exec 返回 -1）都会走这里。
     */
    private fun onShizukuBroken() {
        shizukuAvailable = false
        shizukuPermissionGranted = false
        updateModuleStatusCard()
        AppToasts.show(activity, "执行失败，检查Shizuku是否正常工作")
    }

    /**
     * Shizuku 执行前置检查：设备上 Shizuku 服务可能被自动关闭导致本 APP 丢权限。
     * 检查失败时状态卡片转为"未激活"、toast 提示，不执行命令；
     * Shizuku 恢复后再次点击即自动恢复执行。
     */
    private fun runShizukuAction(action: () -> Unit) {
        if (!(isShizukuAvailable() && isShizukuPermissionGranted())) {
            onShizukuBroken()
            return
        }
        shizukuPermissionGranted = true
        updateModuleStatusCard()
        action()
    }

    private fun updateButtonState() {
        updateZoomCard()
        // 模块激活：随屏滚动由宿主 hook 常开，整卡隐藏（UI 需求：无需手动设置）
        scrollCard.visibility = if (moduleActive) View.GONE else View.VISIBLE

        val btn = btnCopyCommand

        if (moduleActive) {
            btn.text = "无需手动设置"
            btn.isEnabled = false
            btn.alpha = 0.5f
            btn.setOnClickListener { }
            return
        }

        btn.isEnabled = true
        btn.alpha = 1.0f

        if (shizukuPermissionGranted) {
            btn.text = "开启随屏滚动"

            btn.setOnClickListener {
                runShizukuAction { WallpaperCommands.enableScroll(activity) { onShizukuBroken() } }
            }
        } else {
            btn.text = "复制命令"

            btn.setOnClickListener {
                WallpaperCommands.copyScrollCommand(activity)
            }
        }
    }

    /**
     * 应对壁纸抖动卡片：显示逻辑与"随屏滚动"卡片类似。
     * 模块模式（Framework 已修复缩放/滚动冲突）不显示本卡片；
     * Shizuku 已授权 → 按钮直接执行命令；未授权 → 按钮复制命令。
     */
    private fun updateZoomCard() {
        if (moduleActive) {
            jitterCard.visibility = View.GONE
            return
        }
        jitterCard.visibility = View.VISIBLE
        if (shizukuPermissionGranted) {
            btnZoomOff.text = "关闭壁纸缩放"
            btnZoomOn.text = "打开壁纸缩放"
            btnZoomOff.setOnClickListener {
                runShizukuAction { WallpaperCommands.setWallpaperZoom(activity, false) { onShizukuBroken() } }
            }
            btnZoomOn.setOnClickListener {
                runShizukuAction { WallpaperCommands.setWallpaperZoom(activity, true) { onShizukuBroken() } }
            }
        } else {
            btnZoomOff.text = "复制关闭壁纸缩放命令"
            btnZoomOn.text = "复制打开壁纸缩放命令"
            btnZoomOff.setOnClickListener { WallpaperCommands.copyZoomCommand(activity, false) }
            btnZoomOn.setOnClickListener { WallpaperCommands.copyZoomCommand(activity, true) }
        }
    }
}
