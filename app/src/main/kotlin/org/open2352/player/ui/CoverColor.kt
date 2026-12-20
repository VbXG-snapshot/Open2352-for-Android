package org.open2352.player.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import org.open2352.player.ui.appearance.AccentColors

/** 封面取色：按有效像素数和加权饱和度筛选色相桶，得分相同优先较早的色相。 */
class CoverColor private constructor() {
    /** 播放键底色与墨水色。 */
    class Result {
        @JvmField var play: Int = 0
        @JvmField var ink: Int = 0
    }

    private class Bucket {
        var count = 0
        var weight = 0.0
        var weightedHue = 0.0
        var weightedSaturation = 0.0

        val hue get() = (weightedHue / weight).toFloat()
        val saturation get() = weightedSaturation / weight
        val score get() = weight * Math.pow(saturation, 1.5)

        fun qualifies(minPixels: Int): Boolean {
            if (count < minPixels) return false
            // Σs² 和 Σs 各累加 count 项；仅在代表性边界为两次求和及乘除的舍入留出余量。
            val roundoff = (count + 2) * Math.ulp(MIN_SATURATION)
            return saturation >= MIN_SATURATION - roundoff
        }

        fun colorAt(lightness: Float) = hslToRgb(hue, saturation.toFloat().coerceIn(0.46f, 0.70f), lightness)
    }

    /** 同一主题的所有封面共用这些实际背景，包含原生弹窗按钮所在的底色。 */
    internal class Palette(
        private val light: Boolean,
        background: Int,
        card: Int,
        dialog: Int,
        track: Int,
        private val fallback: Int
    ) {
        private val textBackgrounds = doubleArrayOf(luminance(background), luminance(card), luminance(dialog))
        private val trackBackground = luminance(track)

        fun colorsFor(cover: Bitmap?): AccentColors {
            val accent = candidates(cover).firstNotNullOfOrNull { corrected(it) } ?: fallback
            return AccentColors(accent, inkFor(accent))
        }

        private fun corrected(bucket: Bucket): Int? {
            val original = bucket.colorAt(ORIGINAL)
            if (readable(original)) return original

            // 固定色相与饱和度，向主题要求的方向二分。只保留实际 8 位 RGB 验算合格的一侧。
            var failing = ORIGINAL
            var passing = if (light) 0.27f else 0.80f
            var best = bucket.colorAt(passing)
            if (!readable(best)) return null
            repeat(20) {
                val mid = (failing + passing) / 2
                val color = bucket.colorAt(mid)
                if (readable(color)) {
                    passing = mid
                    best = color
                } else failing = mid
            }
            return best
        }

        private fun readable(accent: Int): Boolean {
            val y = luminance(accent)
            // 相同底色上的抓轨文字比播放图标、勾选标记要求更高，统一按 4.5 验算。
            return textBackgrounds.all { contrast(y, it) >= 4.5 } &&
                contrast(y, trackBackground) >= 3.0 &&
                maxOf(contrast(y, darkY), contrast(y, lightY)) >= 4.5
        }
    }

    companion object {
        private const val ORIGINAL = 0.62f
        private const val MIN_SATURATION = 0.25
        private val DARK_INK = 0xff1c0d06.toInt()
        private val LIGHT_INK = 0xfff8f7f4.toInt()
        private val darkY = luminance(DARK_INK)
        private val lightY = luminance(LIGHT_INK)

        private fun candidates(cover: Bitmap?): List<Bucket> {
            if (cover == null) return emptyList()
            val size = 48
            val small = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val px = IntArray(size * size)
            try {
                Canvas(small).drawBitmap(cover, null, Rect(0, 0, size, size), null)
                small.getPixels(px, 0, size, 0, 0, size, size)
            } finally {
                small.recycle()
            }

            val buckets = Array(24) { Bucket() }
            var opaque = 0
            for (p in px) {
                if (Color.alpha(p) < 200) continue
                opaque++ // 黑、白、灰也占封面面积，不能只对彩色像素算占比。
                val (hue, saturation, lightness) = rgbToHsl(Color.red(p), Color.green(p), Color.blue(p))
                if (saturation < 0.18 || lightness !in 0.14f..0.9f) continue
                val slot = buckets[(hue * buckets.size).toInt().coerceAtMost(buckets.lastIndex)]
                slot.count++
                slot.weight += saturation
                slot.weightedHue += hue * saturation
                slot.weightedSaturation += saturation * saturation
            }
            val minPixels = maxOf(8, (opaque + 99) / 100)
            return buckets.filter { it.qualifies(minPixels) }
                .sortedByDescending { it.score }
        }

        /** 失败（无可用色相）返回 null。 */
        @JvmStatic
        fun pick(cover: Bitmap?): Result? {
            val best = candidates(cover).firstOrNull() ?: return null
            return Result().apply {
                play = best.colorAt(ORIGINAL)
                ink = inkFor(play)
            }
        }

        internal fun inkFor(accent: Int): Int {
            val y = luminance(accent)
            return if (contrast(y, darkY) >= contrast(y, lightY)) DARK_INK else LIGHT_INK
        }

        private fun luminance(rgb: Int): Double =
            0.2126 * lum(Color.red(rgb)) + 0.7152 * lum(Color.green(rgb)) + 0.0722 * lum(Color.blue(rgb))

        private fun lum(c: Int): Double {
            val x = c / 255.0
            return if (x <= 0.04045) x / 12.92 else Math.pow((x + 0.055) / 1.055, 2.4)
        }

        private fun contrast(a: Double, b: Double): Double {
            val hi = Math.max(a, b)
            val lo = Math.min(a, b)
            return (hi + 0.05) / (lo + 0.05)
        }

        private data class Hsl(val hue: Float, val saturation: Double, val lightness: Float)

        private fun rgbToHsl(r: Int, g: Int, b: Int): Hsl {
            val max = maxOf(r, g, b)
            val min = minOf(r, g, b)
            val sum = max + min
            val delta = max - min
            val l = sum / 510f
            if (delta == 0) return Hsl(0f, 0.0, l)
            // 从整数通道直接计算双精度权重；色相分桶仍用原来的单精度运算。
            val s = delta.toDouble() / minOf(sum, 510 - sum)
            val d = delta.toFloat()
            val h = when (max) {
                r -> (g - b) / d + if (g < b) 6 else 0
                g -> (b - r) / d + 2
                else -> (r - g) / d + 4
            }
            return Hsl(h / 6, s, l)
        }

        private fun hslToRgb(h: Float, s: Float, l: Float): Int {
            val q = if (l < 0.5f) l * (1 + s) else l + s - l * s
            val p = 2 * l - q
            return Color.rgb(
                Math.round(hue(p, q, h + 1f / 3) * 255),
                Math.round(hue(p, q, h) * 255),
                Math.round(hue(p, q, h - 1f / 3) * 255)
            )
        }

        private fun hue(p: Float, q: Float, tIn: Float): Float {
            var t = tIn
            if (t < 0) {
                t += 1f
            }
            if (t > 1) {
                t -= 1f
            }
            if (t < 1f / 6) {
                return p + (q - p) * 6 * t
            }
            if (t < 1f / 2) {
                return q
            }
            if (t < 2f / 3) {
                return p + (q - p) * (2f / 3 - t) * 6
            }
            return p
        }
    }
}
