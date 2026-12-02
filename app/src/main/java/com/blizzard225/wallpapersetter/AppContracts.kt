package com.blizzard225.wallpapersetter

/** App 内跨控制器共享的宿主/广播契约常量（单一定义点，替代各文件重复定义） */
object AppContracts {

    /** 壁纸宿主包名 */
    const val WALLPAPER_PKG = "com.miui.miwallpaper"

    /** 宿主代查的壁纸状态回传广播（效果卡片与宿主设备卡各自注册接收） */
    const val ACTION_WALLPAPER_STATE =
        "com.blizzard225.wallpapersetter.ACTION_WALLPAPER_STATE"

    const val HOST_MODULE_VERSION = "host_module_version"
    const val HOST_TYPES_INCLUDED = "host_types_included"
}
