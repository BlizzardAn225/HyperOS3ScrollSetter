package com.blizzard225.wallpapersetter

import android.content.Context
import android.widget.Toast

/**
 * 全局单实例 Toast：显示前先 cancel 上一条，新提示立即顶掉旧提示；
 * 统一 LENGTH_SHORT——任何位置的提示都不会长时间占屏或排队播放。
 */
object AppToasts {
    private var current: Toast? = null

    @JvmStatic
    fun show(context: Context, message: CharSequence) {
        current?.cancel()
        current = Toast.makeText(context, message, Toast.LENGTH_SHORT).apply { show() }
    }
}
