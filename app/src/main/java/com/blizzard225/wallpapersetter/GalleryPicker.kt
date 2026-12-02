package com.blizzard225.wallpapersetter

import android.content.Context
import android.content.Intent

/**
 * 选片组件路由：复用小米锁屏编辑器"选壁纸图"的第二级契约——
 * GET_CONTENT + OPENABLE + MIME（图片为 image 类型、视频为 video 类型、
 * 组合选择器为两类并列）+ setPackage(com.miui.gallery) + pick-need-origin=true。
 * 相册 picker 页原生提供时间轴/相册列表/相册搜索三能力；GET_CONTENT + setPackage
 * 无签名权限要求，纯 app 层直发，免 root 可用。
 *
 * 降级链（交接文档 §4.2）：锁定相册 → 无 setPackage 的通用 GET_CONTENT
 * （系统解析器仍含相册入口，用户选一次"相册"即同一页面）。
 * 契约出处：锁屏编辑器选图技术路线-交接文档.md §4.1/§4.2（thememanagerOS3 x.java:318-338）。
 */
object GalleryPicker {

    /** 组合选择器 mime（模块激活：图片/视频按返回内容分流）；免root 仅图片 */
    const val MIME_COMBINED = "image/*, video/*"
    const val MIME_IMAGE = "image/*"

    /** 通用 GET_CONTENT 路由标签（调用方据此判断是否还需要兜底重试） */
    const val ROUTE_GENERIC = "系统通用"

    /** 返回 (启动 Intent, 路由标签)；标签用于实验期确认命中哪条降级 */
    fun build(context: Context, mime: String = MIME_IMAGE): Pair<Intent, String> {
        val pinned = baseIntent(mime).setPackage("com.miui.gallery")
        val resolvable = try {
            context.packageManager.resolveActivity(pinned, 0) != null
        } catch (_: Exception) {
            false
        }
        return if (resolvable) {
            pinned to "相册（时间轴/相册/搜索）"
        } else {
            baseIntent(mime) to ROUTE_GENERIC
        }
    }

    /** 启动异常时的兜底：无 setPackage 的通用 GET_CONTENT（§4.2-2） */
    fun fallbackIntent(mime: String = MIME_IMAGE): Intent = baseIntent(mime)

    private fun baseIntent(mime: String): Intent = Intent(Intent.ACTION_GET_CONTENT).apply {
        addCategory(Intent.CATEGORY_OPENABLE)
        type = mime
        // MIUI 私有约定：回传原图而非压缩图（第三方不带也工作，带上对齐编辑器体验）
        putExtra("pick-need-origin", true)
    }
}
