package org.open2352.player.ui

import android.content.Context
import android.graphics.Typeface
import android.os.Build
import android.text.Editable
import android.text.Spannable
import android.text.SpannableString
import android.text.TextWatcher
import android.text.Spanned
import android.text.TextPaint
import android.text.style.MetricAffectingSpan
import android.util.Log
import android.widget.TextView

/**
 * 可变字体加载与缓存（字体文件由用户提供，均为可变版）：
 * Roboto VF（wght 100-900、wdth 75-100）、Roboto Condensed VF（wght 100-900）、
 * 思源黑体 Source Han Sans SC VF（wght 250-900）。
 * 字体缺失时所有取字方法返回 null，调用方回退系统字体。
 */
class Fonts private constructor() {
    companion object {
        private const val TAG = "Fonts"
        private const val PATH_SANS = "fonts/Roboto-VF.ttf"
        private const val PATH_CONDENSED = "fonts/RobotoCondensed-VF.ttf"
        private const val PATH_CJK = "fonts/SourceHanSansSC-VF.ttf"

        private var sApp: Context? = null
        private var sSansBase: Typeface? = null
        private var sCondensedBase: Typeface? = null
        private var sCjkBase: Typeface? = null
        private var sInited = false
        // 变体实例缓存：键为 "路径|wght"
        private val sInstances: MutableMap<String, Typeface> = HashMap()

        // Use only the original Fonts.class monitor, including Kotlin companion calls.
        // @Synchronized here would additionally lock the companion instance.
        /** 应用启动时调用一次；重复调用无副作用。 */
        @JvmStatic
        fun init(ctx: Context?) {
            synchronized(Fonts::class.java) {
                if (sInited) return
                sInited = true
                if (Build.VERSION.SDK_INT < 24) return
                sApp = ctx!!.applicationContext
                sSansBase = load(PATH_SANS)
                sCondensedBase = load(PATH_CONDENSED)
                sCjkBase = load(PATH_CJK)
            }
        }

        /** 三款字体都加载成功才视为可用。 */
        @JvmStatic
        fun available(): Boolean = synchronized(Fonts::class.java) {
            Build.VERSION.SDK_INT >= 24 && sSansBase != null && sCondensedBase != null && sCjkBase != null
        }

        /** Roboto VF，weight 100-700。 */
        @JvmStatic
        fun sans(weight: Int): Typeface? = synchronized(Fonts::class.java) {
            instance(PATH_SANS, sSansBase, weight)
        }

        /** Roboto Condensed VF，weight 100-700（真实 Condensed，不用 wdth 模拟）。 */
        @JvmStatic
        fun sansCondensed(weight: Int): Typeface? = synchronized(Fonts::class.java) {
            instance(PATH_CONDENSED, sCondensedBase, weight)
        }

        /** 思源黑体 VF；保留直接调用时 100-700 的既有夹取行为。 */
        @JvmStatic
        fun cjk(weight: Int): Typeface? = synchronized(Fonts::class.java) {
            instance(PATH_CJK, sCjkBase, weight)
        }

        private fun load(path: String): Typeface? {
            return try {
                Typeface.createFromAsset(sApp!!.assets, path)
            } catch (e: RuntimeException) {
                Log.w(TAG, "字体缺失: " + path)
                null
            }
        }

        private fun instance(path: String, base: Typeface?, weight: Int): Typeface? {
            if (Build.VERSION.SDK_INT < 24 || base == null) return null
            val clampedWeight = Math.max(100, Math.min(700, weight))
            if (Build.VERSION.SDK_INT < 26) {
                // 低版本不支持变体设置，返回 VF 默认实例
                return base
            }
            val key = path + "|" + clampedWeight
            val cached = sInstances[key]
            if (cached != null) return cached
            val t = Typeface.Builder(sApp!!.assets, path)
                .setFontVariationSettings("'wght' " + clampedWeight)
                .build()
            sInstances[key] = t
            return t
        }

        /** 西文保留指定字体，仅 CJK 连续片段使用思源黑体；保留调用方已有的 span。 */
        @JvmStatic
        fun applyMixed(view: TextView?, weight: Int, condensed: Boolean) {
            apply(view, if (condensed) sansCondensed(weight) else sans(weight))
            if (Build.VERSION.SDK_INT < 24) return
            val text = view!!.text ?: return
            val styled = SpannableString(text)
            for (old in styled.getSpans(0, styled.length, CjkSpan::class.java)) {
                styled.removeSpan(old)
            }
            val cjkFace = cjk(Math.max(250, weight))
            if (cjkFace == null) {
                view.text = styled
                return
            }
            var i = 0
            while (i < styled.length) {
                var cp = Character.codePointAt(styled, i)
                if (!isCjk(cp)) {
                    i += Character.charCount(cp)
                    continue
                }
                val start = i
                do {
                    i += Character.charCount(cp)
                    if (i == styled.length) break
                    cp = Character.codePointAt(styled, i)
                } while (isCjk(cp))
                styled.setSpan(CjkSpan(cjkFace), start, i, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
            view.text = styled
        }

        /** Bind form text once; subsequent setText/IME edits restyle only our spans in place. */
        @JvmStatic
        fun bindMixed(view: TextView, weight: Int) {
            val systemFace = view.typeface
            apply(view, sans(weight))
            if (Build.VERSION.SDK_INT < 24) {
                // Legacy keeps the XML/theme's system family (including sans-serif-medium).
                view.typeface = systemFace
                return
            }
            if (view.text !is Spannable) view.setText(view.text, TextView.BufferType.SPANNABLE)
            updateFormSpans(view.text as Spannable, weight)
            view.addTextChangedListener(object : TextWatcher {
                override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
                override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
                override fun afterTextChanged(s: Editable?) {
                    // Never setText here: that drops selection and the IME's composing buffer.
                    if (s != null) updateFormSpans(s, weight)
                }
            })
        }

        /** Bind a card once, including anonymous XML labels; null leaves special typography alone. */
        fun bindTree(root: android.view.View, weight: (TextView) -> Int? = { 400 }) {
            if (root is TextView) {
                weight(root)?.let {
                    // Card prose and platform dialogs own their line spacing, not the font binder.
                    val extra = root.lineSpacingExtra
                    val multiplier = root.lineSpacingMultiplier
                    bindMixed(root, it)
                    root.setLineSpacing(extra, multiplier)
                }
            } else if (root is android.view.ViewGroup) {
                for (i in 0 until root.childCount) bindTree(root.getChildAt(i), weight)
            }
        }

        /** Call after show(): AlertDialog creates its text and action views lazily. */
        fun bindDialog(dialog: android.app.AlertDialog) {
            val root = dialog.window?.decorView ?: return
            val titleId = dialog.context.resources.getIdentifier("alertTitle", "id", "android")
            bindTree(root) { if (it.id == titleId && titleId != 0) 500 else 400 }
        }

        /** TypefaceSpan(Typeface) is API 28+, but a metric span works on the font baseline. */
        fun faceSpan(face: Typeface): MetricAffectingSpan =
            if (Build.VERSION.SDK_INT >= 28) android.text.style.TypefaceSpan(face) else BoldFaceSpan(face)

        private fun updateFormSpans(text: Spannable, weight: Int) {
            for (old in text.getSpans(0, text.length, CjkSpan::class.java)) text.removeSpan(old)
            val face = cjk(Math.max(250, weight)) ?: return
            var i = 0
            while (i < text.length) {
                var cp = Character.codePointAt(text, i)
                if (!isCjk(cp)) {
                    i += Character.charCount(cp)
                    continue
                }
                val start = i
                do {
                    i += Character.charCount(cp)
                    if (i == text.length) break
                    cp = Character.codePointAt(text, i)
                } while (isCjk(cp))
                text.setSpan(CjkSpan(face), start, i, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }

        /** Apply last, after mixed typography, so CJK fallback cannot overwrite prefix weight. */
        fun applyBoldPrefix(view: TextView, end: Int, condensed: Boolean) {
            val text = SpannableString(view.text)
            require(end in 0..text.length)
            var start = 0
            while (start < end) {
                val chinese = isCjk(Character.codePointAt(text, start))
                var next = start + Character.charCount(Character.codePointAt(text, start))
                while (next < end && isCjk(Character.codePointAt(text, next)) == chinese) {
                    next += Character.charCount(Character.codePointAt(text, next))
                }
                val face = if (chinese) cjk(700) else if (condensed) sansCondensed(700) else sans(700)
                val span = if (Build.VERSION.SDK_INT >= 26 && face != null) BoldFaceSpan(face)
                    else android.text.style.StyleSpan(Typeface.BOLD)
                text.setSpan(span, start, next, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
                start = next
            }
            view.text = text
        }

        private fun isCjk(cp: Int): Boolean {
            if (Build.VERSION.SDK_INT < 24) return false
            val script = Character.UnicodeScript.of(cp)
            return script == Character.UnicodeScript.HAN || script == Character.UnicodeScript.HIRAGANA
                || script == Character.UnicodeScript.KATAKANA || script == Character.UnicodeScript.HANGUL
                || script == Character.UnicodeScript.BOPOMOFO
                || (cp >= 0x3000 && cp <= 0x303f) || (cp >= 0x31f0 && cp <= 0x31ff)
                || (cp >= 0xfe10 && cp <= 0xfe1f) || (cp >= 0xfe30 && cp <= 0xfe4f)
                || (cp >= 0xff01 && cp <= 0xff60) || (cp >= 0xff61 && cp <= 0xffdc)
        }

        /** 以 ascent/descent 排版，不引入字体全局 top/bottom 留白。 */
        @JvmStatic
        fun apply(tv: TextView?, t: Typeface?) {
            tv!!.typeface = if (Build.VERSION.SDK_INT < 24) null else t
            if (Build.VERSION.SDK_INT < 24) {
                val text = tv.text
                if (text is Spanned && text.getSpans(0, text.length, CjkSpan::class.java).isNotEmpty()) {
                    val styled = SpannableString(text)
                    for (old in styled.getSpans(0, styled.length, CjkSpan::class.java)) styled.removeSpan(old)
                    tv.text = styled
                }
            }
            tv.includeFontPadding = false
            tv.setLineSpacing(0f, 1f)
        }

    }

    private class BoldFaceSpan(private val face: Typeface) : MetricAffectingSpan() {
        override fun updateDrawState(paint: TextPaint) { paint.typeface = face }
        override fun updateMeasureState(paint: TextPaint) { paint.typeface = face }
    }

    private class CjkSpan(private val face: Typeface) : MetricAffectingSpan() {
        override fun updateDrawState(paint: TextPaint) { paint.typeface = face }
        override fun updateMeasureState(paint: TextPaint) { paint.typeface = face }
    }
}
