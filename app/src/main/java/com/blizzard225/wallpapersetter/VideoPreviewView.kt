package com.blizzard225.wallpapersetter

import android.content.Context
import android.util.AttributeSet
import android.view.TextureView

/**
 * 视频壁纸预览：按视频画幅自适应高度（宽=可用宽度，高=宽/宽高比），
 * 不压缩/拉伸画面。比例由 MediaPlayer.OnVideoSizeChangedListener 写入；
 * 未知比例时按默认高度测量（布局给的 220dp）。
 */
class VideoPreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
    defStyleAttr: Int = 0
) : TextureView(context, attrs, defStyleAttr) {

    private var videoAspectRatio = 0f

    fun setVideoAspectRatio(ratio: Float) {
        if (ratio > 0f && ratio != videoAspectRatio) {
            videoAspectRatio = ratio
            requestLayout()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        if (videoAspectRatio > 0f) {
            val width = MeasureSpec.getSize(widthMeasureSpec)
            val height = (width / videoAspectRatio + 0.5f).toInt()
            super.onMeasure(
                widthMeasureSpec,
                MeasureSpec.makeMeasureSpec(height, MeasureSpec.EXACTLY)
            )
        } else {
            super.onMeasure(widthMeasureSpec, heightMeasureSpec)
        }
    }
}
