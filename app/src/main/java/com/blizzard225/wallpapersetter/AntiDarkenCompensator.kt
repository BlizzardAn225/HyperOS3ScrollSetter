package com.blizzard225.wallpapersetter

import android.graphics.Bitmap
import android.graphics.ColorSpace

/** 壁纸压暗（transformColor）的逆运算：设置前把壁纸提亮，压暗后表现为原图 */
object AntiDarkenCompensator {

    /**
     * 亮图预判（方案4-①）：复刻引擎 MiuiWallpaperColors 的亮图判定——
     * BT.601 灰度、全图统计、约 112px 降采样后计算，>60% 像素灰度 ≥0.8 即亮图。
     * 亮图会被打上 bright hint → uDarken 本来就是 false → 无需补偿。
     */
    fun isBrightImage(src: Bitmap): Boolean {
        val step = maxOf(1, maxOf(src.width, src.height) / 112)
        var bright = 0
        var total = 0
        var y = 0
        while (y < src.height) {
            var x = 0
            while (x < src.width) {
                val p = src.getPixel(x, y)
                val r = ((p shr 16) and 0xFF) / 255f
                val g = ((p shr 8) and 0xFF) / 255f
                val b = (p and 0xFF) / 255f
                if (0.299f * r + 0.587f * g + 0.114f * b >= 0.8f) {
                    bright++
                }
                total++
                x += step
            }
            y += step
        }
        if (total == 0) return true
        return bright.toFloat() / total > 0.6f
    }

    /**
     * 构建 reverseLut：reverseLut[k] = 输入明度 z_X（0..1），使得
     * transformColor(z_X) 输出的明度 ≈ k/255 * 0.9。
     *
     * shader 中 transformColor 对明度 z 的正向映射：
     *   v' = mix(z, z*0.9 + 0.1, z) = 1.1z - 0.1z²
     *   最终明度 = v' * (1 - 0.1*z) = (1.1z - 0.1z²)(1 - 0.1z)，值域约为 [0, 0.9]
     */
    fun buildReverseLut(): FloatArray {
        val forwardLut = FloatArray(256)
        for (i in 0 until 256) {
            val z = i / 255f
            val vp = 1.1f * z - 0.1f * z * z
            forwardLut[i] = vp * (1f - 0.1f * z)
        }
        val reverseLut = FloatArray(256)
        for (k in 0 until 256) {
            val target = (k / 255f) * 0.9f
            var lo = 0
            var hi = 255
            while (lo < hi) {
                val mid = (lo + hi + 1) ushr 1
                if (forwardLut[mid] <= target) lo = mid else hi = mid - 1
            }
            reverseLut[k] = lo / 255f
        }
        return reverseLut
    }

    /**
     * 对原始 Bitmap 执行 transformColor 的逆运算，得到"应设置"的壁纸 X，
     * 使得系统压暗（transformColor）后表现为原图。
     *
     * 每个像素：
     *   (1) 原图 HSV(h, s, v)
     *   (2) z_X = reverseLut(v) —— 使 (1.1z_X - 0.1z_X²)(1 - 0.1z_X) = v
     *   (3) 饱和度不补偿（原 /0.98 已去掉：2% 收益小，封顶 1 反使高饱和色欠补偿）
     *   (4) 输出 X = hsv2rgb(h, s, z_X)
     *
     * 输出位图透传源色空间标记（方案2：防 P3 通道值被错标回 sRGB）。
     */
    fun compensate(src: Bitmap): Bitmap {
        val w = src.width
        val h = src.height
        val pixels = IntArray(w * h)
        src.getPixels(pixels, 0, w, 0, 0, w, h)
        val reverseLut = buildReverseLut()

        for (i in pixels.indices) {
            val p = pixels[i]
            val a = (p shr 24) and 0xFF
            val r = ((p shr 16) and 0xFF) / 255f
            val g = ((p shr 8) and 0xFF) / 255f
            val b = (p and 0xFF) / 255f

            // 原图 HSV
            val maxC = maxOf(r, g, b)
            val minC = minOf(r, g, b)
            val delta = maxC - minC

            var hue = 0f
            var sat = 0f
            if (maxC > 0f && delta > 1e-6f) {
                sat = delta / maxC
                hue = when (maxC) {
                    r -> ((g - b) / delta % 6f + 6f) % 6f
                    g -> (b - r) / delta + 2f
                    else -> (r - g) / delta + 4f
                }
                hue /= 6f
            }

            // z_X：反查使压暗后明度=原明度的输入明度
            val vOrig = maxC
            var zX = 1f
            if (vOrig < 0.9f) {
                zX = reverseLut[((vOrig / 0.9f) * 255f).toInt().coerceIn(0, 255)]
            }

            // HSV(h, sat, z_X) → RGB（饱和度不补偿）
            val hi = (hue * 6f).toInt()
            val f = hue * 6f - hi
            val pVal = zX * (1f - sat)
            val qVal = zX * (1f - f * sat)
            val tVal = zX * (1f - (1f - f) * sat)

            val (rF, gF, bF) = when (hi % 6) {
                0 -> Triple(zX, tVal, pVal)
                1 -> Triple(qVal, zX, pVal)
                2 -> Triple(pVal, zX, tVal)
                3 -> Triple(pVal, qVal, zX)
                4 -> Triple(tVal, pVal, zX)
                else -> Triple(zX, pVal, qVal)
            }

            pixels[i] = (a shl 24) or
                    ((rF.coerceIn(0f, 1f) * 255f).toInt() shl 16) or
                    ((gF.coerceIn(0f, 1f) * 255f).toInt() shl 8) or
                    (bF.coerceIn(0f, 1f) * 255f).toInt()
        }

        val colorSpace = src.colorSpace
            ?: ColorSpace.get(ColorSpace.Named.SRGB)
        val result = Bitmap.createBitmap(
            w, h, src.config ?: Bitmap.Config.ARGB_8888, true, colorSpace)
        result.setPixels(pixels, 0, w, 0, 0, w, h)
        return result
    }
}
