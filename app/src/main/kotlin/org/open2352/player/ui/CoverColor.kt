package org.open2352.player.ui

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect

/**
 * 封面取色（移植 spindle-cd.html syncPlayColor）：
 * 48×48 采样 → 24 个色相桶（过滤低饱和/过暗/过亮）→ 权重最大的桶取均值色相，
 * 饱和度夹到 [0.46, 0.7]、亮度 0.62 得播放键底色；墨水色亮度 0.36。
 */
class CoverColor private constructor() {
    /** 播放键底色与墨水色。 */
    class Result {
        @JvmField var play: Int = 0
        @JvmField var ink: Int = 0
    }

    companion object {
        /** 失败（无可用色相）返回 null。 */
        @JvmStatic
        fun pick(cover: Bitmap?): Result? {
            if (cover == null) {
                return null
            }
            val size = 48
            val small = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(small)
            canvas.drawBitmap(cover, null, Rect(0, 0, size, size), null)
            val px = IntArray(size * size)
            small.getPixels(px, 0, size, 0, 0, size, size)
            small.recycle()

            val buckets = Array(24) { FloatArray(3) }
            for (p in px) {
                if (Color.alpha(p) < 200) {
                    continue
                }
                val hsl = rgbToHsl(Color.red(p), Color.green(p), Color.blue(p))
                if (hsl[1] < 0.18f || hsl[2] < 0.14f || hsl[2] > 0.9f) {
                    continue
                }
                val slot = Math.min(23, (hsl[0] * 24).toInt())
                buckets[slot][0] += hsl[1]
                buckets[slot][1] += hsl[1] * hsl[1]
                buckets[slot][2] += hsl[0] * hsl[1]
            }
            var bestScore = 0f
            var bestH = 0f
            var bestS = 0f
            var found = false
            for (slot in buckets) {
                if (slot[0] < 0.5f) {
                    continue
                }
                val sat = slot[1] / slot[0]
                val score = (slot[0] * Math.pow(sat.toDouble(), 1.5)).toFloat()
                if (score > bestScore) {
                    bestScore = score
                    bestH = slot[2] / slot[0]
                    bestS = sat
                    found = true
                }
            }
            if (!found) {
                return null
            }
            // 低饱和封面（黑灰封面只剩近似灰的桶）：强行提饱和度会得到发白的浅色，
            // 亮色主题下没法读；视为无彩色封面，由调用方落到中性灰。
            // A green or teal dominant hue uses the neutral play fallback, not another bucket.
            if (bestS < 0.25f || bestH * 360f in 75f..185f) {
                return null
            }
            val rgb = hslToRgb(bestH, clamp(bestS, 0.46f, 0.7f), 0.62f)
            @Suppress("UNUSED_VARIABLE")
            val inkRgb = hslToRgb(bestH, clamp(bestS, 0.5f, 0.75f), 0.36f)
            val result = Result()
            result.play = Color.rgb(rgb[0], rgb[1], rgb[2])
            val y = 0.2126 * lum(rgb[0]) + 0.7152 * lum(rgb[1]) + 0.0722 * lum(rgb[2])
            // 墨水色按对比度取深/浅（oklch(18% 0.03 45) ≈ #1C0D06 / oklch(98% 0.004 95) ≈ #F8F7F4）
            result.ink = if (contrast(y, 0.025) >= contrast(y, 0.95)) {
                Color.rgb(0x1C, 0x0D, 0x06)
            } else {
                Color.rgb(0xF8, 0xF7, 0xF4)
            }
            // inkRgb 保留取色结果备用；勾选勾与抓轨标签用对比度选出的墨水色
            return result
        }

        private fun clamp(v: Float, lo: Float, hi: Float): Float {
            return Math.max(lo, Math.min(hi, v))
        }

        private fun lum(c: Int): Double {
            val x = c / 255.0
            return if (x <= 0.04045) x / 12.92 else Math.pow((x + 0.055) / 1.055, 2.4)
        }

        private fun contrast(a: Double, b: Double): Double {
            val hi = Math.max(a, b)
            val lo = Math.min(a, b)
            return (hi + 0.05) / (lo + 0.05)
        }

        private fun rgbToHsl(r: Int, g: Int, b: Int): FloatArray {
            val rf = r / 255f
            val gf = g / 255f
            val bf = b / 255f
            val max = Math.max(rf, Math.max(gf, bf))
            val min = Math.min(rf, Math.min(gf, bf))
            var h = 0f
            var s = 0f
            val l = (max + min) / 2
            val d = max - min
            if (d != 0f) {
                s = if (l > 0.5f) d / (2 - max - min) else d / (max + min)
                h = if (max == rf) {
                    ((gf - bf) / d + if (gf < bf) 6 else 0) / 6
                } else if (max == gf) {
                    ((bf - rf) / d + 2) / 6
                } else {
                    ((rf - gf) / d + 4) / 6
                }
            }
            return floatArrayOf(h, s, l)
        }

        private fun hslToRgb(h: Float, s: Float, l: Float): IntArray {
            val q = if (l < 0.5f) l * (1 + s) else l + s - l * s
            val p = 2 * l - q
            return intArrayOf(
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
