package com.blizzard225.wallpapersetter

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Parcel

/**
 * 壁纸服务直调客户端（效果卡片，不依赖 Xposed）：
 * 绑定 com.miui.miwallpaper 导出的 MiuiWallPaperControllerService
 * （action android.service.wallpaper.WallPaperControllerService，exported 无 permission，
 * API30+ 依赖 manifest 的 queries 声明），按其 AIDL 线格式裸 transact：
 *   tx27 changeMiuiWallpaperInfo：oneway 改内存真值（effect_id/enable_blur/
 *     support_matting），服务端自动落盘 + 写 Settings + dispatch，实时生效。
 *   权限闸 = SET_WALLPAPER（normal，manifest 声明即过）。
 * 回调线程不保证在主线程，调用方自行切主线程更新 UI。
 * 注：tx26 setWallpaper3 免 root 视频直写路线已移除（实测 untrusted_app 被
 * SELinux 拒写 theme_data_file，1.9.x 采集结论）；视频壁纸仅走模块宿主链
 * （WallpaperVideoApplier → setMiuiVideoWallpaper）。
 */
object MiuiWallpaperServiceClient {

    private const val DESCRIPTOR = "com.miui.miwallpaper.IMiuiWallpaperManagerService"
    private const val SERVICE_ACTION = "android.service.wallpaper.WallPaperControllerService"

    private const val TX_CHANGE_WALLPAPER_INFO = 27
    private const val FLAG_ONEWAY = 1

    /**
     * 设置壁纸效果（效果卡片按钮）。效果实时生效无需重启；
     * blurOn 传 null 表示不携带 enable_blur（保持现状）。
     */
    fun changeWallpaperInfo(
        context: Context,
        which: Int,
        effectId: Int,
        blurOn: Boolean?,
        onDone: (Boolean, String?) -> Unit
    ) {
        withBinder(context) { ok, binder, error ->
            if (!ok || binder == null) {
                onDone(false, error)
                return@withBinder
            }
            try {
                val data = Parcel.obtain()
                try {
                    data.writeInterfaceToken(DESCRIPTOR)
                    data.writeInt(which)
                    val bundle = Bundle().apply {
                        putInt("effect_id", effectId)
                        if (blurOn != null) putInt("enable_blur", if (blurOn) 1 else 0)
                        putBoolean("support_matting", false)
                    }
                    data.writeInt(1) // bundle 非 null
                    bundle.writeToParcel(data, 0)
                    binder.transact(TX_CHANGE_WALLPAPER_INFO, data, null, FLAG_ONEWAY)
                    onDone(true, null)
                } finally {
                    data.recycle()
                }
            } catch (t: Throwable) {
                onDone(false, t.message ?: t.toString())
            }
        }
    }

    // ===================== 绑定与工具 =====================

    /** 绑定服务并在就绪/超时/失败时回调（回调在主线程）；用完即解绑 */
    private fun withBinder(
        context: Context,
        onService: (Boolean, IBinder?, String?) -> Unit
    ) {
        val main = Handler(Looper.getMainLooper())
        var settled = false
        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (settled) return
                settled = true
                main.removeCallbacksAndMessages(null)
                try {
                    onService(true, service, null)
                } finally {
                    try {
                        context.unbindService(this)
                    } catch (_: Exception) {
                    }
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {}
        }
        val bound = try {
            context.bindService(
                Intent(SERVICE_ACTION).setPackage(AppContracts.WALLPAPER_PKG), conn, Context.BIND_AUTO_CREATE)
        } catch (t: Throwable) {
            false
        }
        if (!bound) {
            try {
                context.unbindService(conn)
            } catch (_: Exception) {
            }
            onService(false, null, "无法绑定壁纸服务（宿主不可见或未运行）")
            return
        }
        main.postDelayed({
            if (!settled) {
                settled = true
                try {
                    context.unbindService(conn)
                } catch (_: Exception) {
                }
                onService(false, null, "绑定壁纸服务超时")
            }
        }, 6000)
    }
}
