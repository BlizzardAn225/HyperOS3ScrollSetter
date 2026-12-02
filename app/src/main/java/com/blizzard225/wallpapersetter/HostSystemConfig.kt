package com.blizzard225.wallpapersetter

import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.text.TextWatcher
import android.view.View
import android.widget.RadioGroup
import android.widget.TextView
import com.google.android.material.textfield.TextInputEditText

/**
 * 宿主设备卡片：HyperOS3 / HyperOS4、设备类型（手机/平板）、平板分辨率
 * （预设/自定义）三组圆形单选，初次安装无选择。
 * 模块模式：选择/变更后提示需要重启壁纸APP（模块按宿主版本应用对应 Hook 逻辑）；
 * Shizuku 模式：选择后立即生效。
 * HyperOS4 下展开设备类型（平板/手机）：
 *   手机 → Shizuku 不执行逆运算扩展；平板 → 需选预设分辨率 3200×2136 或输入分辨率。
 */
class HostSystemConfig(
    private val activity: Activity,
    private val isModuleActive: () -> Boolean
) {

    companion object {
        const val DEVICE_PHONE = 1
        const val DEVICE_TABLET = 2
        private const val HOST_PREFS = "wallpaper_host_prefs"
        private const val HOST_KEY = "host_system"
        private const val DEVICE_KEY = "device_type"
        private const val TABLET_PRESET_KEY = "tablet_res_preset"
        private const val TABLET_RES_W_KEY = "tablet_res_w"
        private const val TABLET_RES_H_KEY = "tablet_res_h"
    }

    // hostSystem 0=未选择，3=HyperOS3，4=HyperOS4
    // deviceType 0=未选择，1=手机，2=平板（仅 HyperOS4 + Shizuku 生效）
    var hostSystem = 0
        private set
    var deviceType = 0
        private set
    var tabletPreset = true
        private set
    var tabletResW = 3200
        private set
    var tabletResH = 2136
        private set

    private lateinit var editResWidth: TextInputEditText
    private lateinit var editResHeight: TextInputEditText
    private var hostStateReceiver: BroadcastReceiver? = null
    private var detectedHostSystem = 0

    fun setup() {
        val rgHost = activity.findViewById<RadioGroup>(R.id.rgHost)
        val rgDevice = activity.findViewById<RadioGroup>(R.id.rgDevice)
        val rgRes = activity.findViewById<RadioGroup>(R.id.rgRes)
        editResWidth = activity.findViewById(R.id.editResWidth)
        editResHeight = activity.findViewById(R.id.editResHeight)

        val prefs = activity.getSharedPreferences(HOST_PREFS, Context.MODE_PRIVATE)
        hostSystem = prefs.getInt(HOST_KEY, 0)
        deviceType = prefs.getInt(DEVICE_KEY, 0)
        tabletPreset = prefs.getBoolean(TABLET_PRESET_KEY, true)
        tabletResW = prefs.getInt(TABLET_RES_W_KEY, 3200)
        tabletResH = prefs.getInt(TABLET_RES_H_KEY, 2136)

        when (hostSystem) {
            3 -> rgHost.check(R.id.rbHostOs3)
            4 -> rgHost.check(R.id.rbHostOs4)
            else -> rgHost.clearCheck()
        }
        when (deviceType) {
            DEVICE_PHONE -> rgDevice.check(R.id.rbDevicePhone)
            DEVICE_TABLET -> rgDevice.check(R.id.rbDeviceTablet)
            else -> rgDevice.clearCheck()
        }
        rgRes.check(if (tabletPreset) R.id.rbResPreset else R.id.rbResCustom)
        if (editResWidth.text.isNullOrBlank()) editResWidth.setText(tabletResW.toString())
        if (editResHeight.text.isNullOrBlank()) editResHeight.setText(tabletResH.toString())
        applyVisibility()

        // 只有模块模式使用壁纸进程回传的系统版本。
        hostStateReceiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (!isModuleActive() || intent == null) return
                detectedHostSystem = when (intent.getIntExtra("host_os4", -1)) {
                    0 -> 3
                    1 -> 4
                    else -> 0
                }
                updateHostWorkingText(detectedHostSystem)
            }
        }
        val stateFilter = IntentFilter(AppContracts.ACTION_WALLPAPER_STATE)
        if (android.os.Build.VERSION.SDK_INT >= 33) {
            activity.registerReceiver(hostStateReceiver, stateFilter, Context.RECEIVER_EXPORTED)
        } else {
            activity.registerReceiver(hostStateReceiver, stateFilter)
        }

        rgHost.setOnCheckedChangeListener { _, checkedId ->
            setHostSystem(
                when (checkedId) {
                    R.id.rbHostOs3 -> 3
                    R.id.rbHostOs4 -> 4
                    else -> 0
                }
            )
        }
        rgDevice.setOnCheckedChangeListener { _, checkedId ->
            setDeviceType(
                when (checkedId) {
                    R.id.rbDevicePhone -> DEVICE_PHONE
                    R.id.rbDeviceTablet -> DEVICE_TABLET
                    else -> 0
                }
            )
        }
        rgRes.setOnCheckedChangeListener { _, checkedId ->
            tabletPreset = checkedId == R.id.rbResPreset
            prefs.edit().putBoolean(TABLET_PRESET_KEY, tabletPreset).apply()
            applyVisibility()
        }
        editResWidth.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                val v = s?.toString()?.toIntOrNull() ?: return
                tabletResW = v
                prefs.edit().putInt(TABLET_RES_W_KEY, v).apply()
            }
        })
        editResHeight.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: android.text.Editable?) {
                val v = s?.toString()?.toIntOrNull() ?: return
                tabletResH = v
                prefs.edit().putInt(TABLET_RES_H_KEY, v).apply()
            }
        })
    }

    fun applyVisibility() {
        val moduleActive = isModuleActive()
        if (!moduleActive) detectedHostSystem = 0
        updateHostWorkingText(if (moduleActive) detectedHostSystem else hostSystem)

        // 设备类型/分辨率子选项仅在 HyperOS4 + Shizuku 免Root 模式下显示（模块模式不显示）
        val showOs4Options = hostSystem == 4 && !moduleActive
        activity.findViewById<View?>(R.id.os4OptionsLayout)?.visibility =
            if (showOs4Options) View.VISIBLE else View.GONE
        // 平板：显示分辨率区块（预设/自定义单选 + 手输行），自定义时显示手输行
        activity.findViewById<View?>(R.id.tabletResLayout)?.visibility =
            if (showOs4Options && deviceType == DEVICE_TABLET)
                View.VISIBLE else View.GONE
        activity.findViewById<View?>(R.id.tabletCustomResLayout)?.visibility =
            if (tabletPreset) View.GONE else View.VISIBLE
        // 提示文案仅在“自定义”分辨率时显示；预设 3200×2136 时隐藏
        activity.findViewById<View?>(R.id.tvTabletResHint)?.visibility =
            if (tabletPreset) View.GONE else View.VISIBLE
    }

    /** HyperOS4 平板逆运算扩展所需的屏幕分辨率；null 表示配置未完成（已提示用户） */
    fun requireExpandResolution(): IntArray? {
        if (tabletPreset) return intArrayOf(3200, 2136)
        val w = if (this::editResWidth.isInitialized)
            editResWidth.text?.toString()?.toIntOrNull() ?: 0 else 0
        val h = if (this::editResHeight.isInitialized)
            editResHeight.text?.toString()?.toIntOrNull() ?: 0 else 0
        if (w <= 0 || h <= 0) {
            AppToasts.show(activity, "请选择或输入屏幕分辨率")
            return null
        }
        return intArrayOf(w, h)
    }

    private fun setHostSystem(host: Int) {
        if (hostSystem == host) return
        hostSystem = host
        try {
            activity.getSharedPreferences(HOST_PREFS, Context.MODE_PRIVATE)
                .edit().putInt(HOST_KEY, host).apply()
        } catch (e: Exception) {
        }
        applyVisibility()
        val name = hostSystemName(host) ?: return
        if (isModuleActive()) {
            AppToasts.show(activity, "重启「壁纸」后生效")
        } else {
            AppToasts.show(activity, "宿主系统已选择 $name，设置壁纸时立即生效")
        }
    }

    private fun setDeviceType(type: Int) {
        if (deviceType == type) return
        deviceType = type
        try {
            activity.getSharedPreferences(HOST_PREFS, Context.MODE_PRIVATE)
                .edit().putInt(DEVICE_KEY, type).apply()
        } catch (e: Exception) {
        }
        applyVisibility()
    }

    private fun updateHostWorkingText(version: Int) {
        val tv = activity.findViewById<TextView?>(R.id.tvHostWorking) ?: return
        val name = hostSystemName(version) ?: "未选择"
        tv.text = "当前工作在 $name"
    }

    private fun hostSystemName(version: Int): String? = when (version) {
        3 -> "HyperOS3"
        4 -> "HyperOS4"
        else -> null
    }

    fun teardown() {
        hostStateReceiver?.let {
            try {
                activity.unregisterReceiver(it)
            } catch (_: Exception) {
            }
            hostStateReceiver = null
        }
    }
}
