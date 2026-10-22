package org.open2352.player.ui

import android.content.Context
import android.content.ContextWrapper
import android.content.res.AssetManager
import android.graphics.Typeface
import android.text.SpannableString
import android.text.Spanned
import android.text.TextPaint
import android.text.style.MetricAffectingSpan
import android.text.style.StyleSpan
import android.widget.TextView
import org.junit.After
import org.junit.Before
import org.junit.Test
import org.junit.Assert.*
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.lang.reflect.Modifier
import java.util.concurrent.CountDownLatch
import java.util.concurrent.FutureTask
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [28])
class FontsTest {
    @Before @After fun resetStaticState() {
        synchronized(Fonts::class.java) {
            set("sApp", null); set("sSansBase", null); set("sCondensedBase", null); set("sCjkBase", null)
            set("sInited", false); cache().clear()
        }
    }
    @Test fun missingAssetsReturnNullAndInitializationIsOneShot() {
        assertFalse(Fonts.available()); assertNull(Fonts.sans(400)); assertNull(Fonts.sansCondensed(400)); assertNull(Fonts.cjk(400))
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getApplicationContext(): Context = this
            override fun getAssets(): AssetManager { throw RuntimeException("controlled missing font assets") }
        }
        Fonts.init(context)
        assertSame(context.applicationContext, get("sApp")); assertEquals(true, get("sInited"))
        assertFalse(Fonts.available()); assertNull(Fonts.sans(400)); assertNull(Fonts.sansCondensed(400)); assertNull(Fonts.cjk(400))
        assertTrue(cache().isEmpty())
        Fonts.init(null)
        assertSame(context.applicationContext, get("sApp"))
    }
    @Test fun availabilityRequiresAllThreeBases() {
        set("sSansBase", Typeface.DEFAULT); set("sCondensedBase", Typeface.DEFAULT)
        assertFalse(Fonts.available()); set("sCjkBase", Typeface.DEFAULT); assertTrue(Fonts.available())
        set("sSansBase", null); assertFalse(Fonts.available())
    }
    @Test fun staticCacheSeparatesFamiliesAndClampsWeights() {
        set("sSansBase", Typeface.DEFAULT); set("sCondensedBase", Typeface.DEFAULT); set("sCjkBase", Typeface.DEFAULT)
        cache()["fonts/Roboto-VF.ttf|100"] = Typeface.SERIF
        cache()["fonts/Roboto-VF.ttf|700"] = Typeface.MONOSPACE
        cache()["fonts/RobotoCondensed-VF.ttf|100"] = Typeface.SANS_SERIF
        cache()["fonts/SourceHanSansSC-VF.ttf|100"] = Typeface.DEFAULT_BOLD
        assertSame(Typeface.SERIF, Fonts.sans(Int.MIN_VALUE)); assertSame(Typeface.SERIF, Fonts.sans(100))
        assertSame(Typeface.MONOSPACE, Fonts.sans(Int.MAX_VALUE)); assertSame(Typeface.MONOSPACE, Fonts.sans(700))
        assertSame(Typeface.SANS_SERIF, Fonts.sansCondensed(100))
        // Direct cjk() clamps to 100, not the documented 250.
        assertSame(Typeface.DEFAULT_BOLD, Fonts.cjk(0)); assertEquals(4, cache().size)
        set("sSansBase", null); assertNull(Fonts.sans(100))
    }
    @Test @Config(sdk = [25]) fun preOreoReturnsBaseWithoutConsultingVariationCache() {
        set("sSansBase", Typeface.SERIF); set("sCondensedBase", Typeface.MONOSPACE); set("sCjkBase", Typeface.DEFAULT_BOLD)
        assertSame(Typeface.SERIF, Fonts.sans(700)); assertSame(Typeface.MONOSPACE, Fonts.sansCondensed(100))
        assertSame(Typeface.DEFAULT_BOLD, Fonts.cjk(250)); assertTrue(cache().isEmpty())
    }
    @Test fun publicCacheOperationsKeepStaticRuntimeContract() {
        for (method in arrayOf(
            Fonts::class.java.getMethod("init", Context::class.java), Fonts::class.java.getMethod("available"),
            Fonts::class.java.getMethod("sans", Int::class.javaPrimitiveType),
            Fonts::class.java.getMethod("sansCondensed", Int::class.javaPrimitiveType),
            Fonts::class.java.getMethod("cjk", Int::class.javaPrimitiveType)
        )) assertTrue(method.toString(), Modifier.isStatic(method.modifiers))
    }
    @Test fun allCacheOperationsUseFontsClassMonitor() {
        set("sInited", true)
        val operations: Array<() -> Unit> = arrayOf({ Fonts.init(null) }, { Fonts.available(); Unit },
            { Fonts.sans(400); Unit }, { Fonts.sansCondensed(400); Unit }, { Fonts.cjk(400); Unit })
        for (operation in operations) {
            val entered = CountDownLatch(1)
            val query = FutureTask<Void?> { entered.countDown(); operation(); null }
            val worker = Thread(query, "fonts-monitor-test")
            try {
                synchronized(Fonts::class.java) {
                    worker.start(); assertTrue(entered.await(5, TimeUnit.SECONDS))
                    try { query.get(100, TimeUnit.MILLISECONDS); fail("cache operation must wait for Fonts.class monitor") }
                    catch (expected: TimeoutException) { assertFalse(query.isDone) }
                }
                assertNull(query.get(5, TimeUnit.SECONDS))
            } finally { worker.join(5000) }
        }
    }
    @Test fun missingMixedFontsPreserveTextAndApplySystemFallbackLayout() {
        val view = TextView(RuntimeEnvironment.getApplication())
        view.text = "Latin 中文"; view.typeface = Typeface.MONOSPACE; view.includeFontPadding = true; view.setLineSpacing(12f, 2f)
        Fonts.applyMixed(view, 400, false)
        assertEquals("Latin 中文", view.text.toString()); assertFalse(view.includeFontPadding)
        assertEquals(0f, view.lineSpacingExtra, 0f); assertEquals(1f, view.lineSpacingMultiplier, 0f)
        assertNotSame(Typeface.MONOSPACE, view.typeface)
    }
    @Test fun mixedFontsReplaceOnlyOwnedSpansAndKeepSupplementaryCjkRuns() {
        set("sSansBase", Typeface.DEFAULT); set("sCondensedBase", Typeface.DEFAULT); set("sCjkBase", Typeface.DEFAULT)
        cache()["fonts/Roboto-VF.ttf|100"] = Typeface.SERIF
        cache()["fonts/RobotoCondensed-VF.ttf|100"] = Typeface.MONOSPACE
        cache()["fonts/SourceHanSansSC-VF.ttf|250"] = Typeface.SANS_SERIF
        val view = TextView(RuntimeEnvironment.getApplication())
        // UTF-16: Latin [0,2), Han+supplementary Han+kana [2,6), separator/Latin [6,8), Hangul/punctuation [8,10).
        val text = SpannableString("A 中\uD840\uDC00あ B한！")
        val caller = StyleSpan(Typeface.BOLD)
        text.setSpan(caller, 0, text.length, Spanned.SPAN_INCLUSIVE_INCLUSIVE); view.text = text
        Fonts.applyMixed(view, 100, false)
        val first = view.text as Spanned
        val old = ownedSpans(first)
        assertEquals(2, old.size); assertSame(Typeface.SERIF, view.typeface)
        cache()["fonts/SourceHanSansSC-VF.ttf|250"] = Typeface.DEFAULT_BOLD
        Fonts.applyMixed(view, 100, true)
        val result = view.text as Spanned
        assertEquals(text.toString(), result.toString()); assertSame(Typeface.MONOSPACE, view.typeface)
        assertEquals(0, result.getSpanStart(caller)); assertEquals(text.length, result.getSpanEnd(caller))
        assertEquals(Spanned.SPAN_INCLUSIVE_INCLUSIVE, result.getSpanFlags(caller))
        for (span in old) assertEquals(-1, result.getSpanStart(span))
        val current = ownedSpans(result)
        assertEquals(2, current.size); assertEquals(2, result.getSpanStart(current[0])); assertEquals(6, result.getSpanEnd(current[0]))
        assertEquals(8, result.getSpanStart(current[1])); assertEquals(10, result.getSpanEnd(current[1]))
        for (span in current) {
            assertEquals(Spanned.SPAN_EXCLUSIVE_EXCLUSIVE, result.getSpanFlags(span))
            val paint = TextPaint(); span.updateDrawState(paint); assertSame(Typeface.DEFAULT_BOLD, paint.typeface)
            paint.typeface = Typeface.SERIF; span.updateMeasureState(paint); assertSame(Typeface.DEFAULT_BOLD, paint.typeface)
        }
    }
    @Test @Config(sdk = [21, 22, 23])
    fun legacyInitializationNeverAccessesAssets() {
        val context = object : ContextWrapper(RuntimeEnvironment.getApplication()) {
            override fun getApplicationContext(): Context = this
            override fun getAssets(): AssetManager = throw AssertionError("legacy must not access assets")
        }
        Fonts.init(context)
        Fonts.init(null)
        assertFalse(Fonts.available())
        assertNull(Fonts.sans(400)); assertNull(Fonts.sansCondensed(400)); assertNull(Fonts.cjk(400))
        assertTrue(cache().isEmpty())
    }

    @Test @Config(sdk = [21, 22, 23])
    fun legacyInjectedFontsCannotEscapeThroughGettersOrApply() {
        set("sSansBase", Typeface.SERIF); set("sCondensedBase", Typeface.MONOSPACE); set("sCjkBase", Typeface.DEFAULT_BOLD)
        cache()["fonts/Roboto-VF.ttf|400"] = Typeface.SERIF
        assertFalse(Fonts.available())
        assertNull(Fonts.sans(400)); assertNull(Fonts.sansCondensed(400)); assertNull(Fonts.cjk(400))
        for (mixed in arrayOf(false, true)) {
            val view = TextView(RuntimeEnvironment.getApplication())
            val text = SpannableString("Latin 中\uD840\uDC00あ한！")
            val caller = StyleSpan(Typeface.BOLD)
            text.setSpan(caller, 0, text.length, Spanned.SPAN_INCLUSIVE_INCLUSIVE)
            val owned = newOwnedSpan(Typeface.SERIF)
            text.setSpan(owned, 6, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            view.text = text; view.typeface = Typeface.MONOSPACE
            view.includeFontPadding = true; view.setLineSpacing(12f, 2f)
            if (mixed) Fonts.applyMixed(view, 400, true) else Fonts.apply(view, Typeface.SERIF)
            val result = view.text as Spanned
            assertEquals(text.toString(), result.toString())
            assertEquals(0, result.getSpanStart(caller)); assertEquals(text.length, result.getSpanEnd(caller))
            assertEquals(Spanned.SPAN_INCLUSIVE_INCLUSIVE, result.getSpanFlags(caller))
            assertEquals(-1, result.getSpanStart(owned)); assertTrue(ownedSpans(result).isEmpty())
            assertNotSame(Typeface.SERIF, view.typeface); assertNotSame(Typeface.MONOSPACE, view.typeface)
            assertFalse(view.includeFontPadding); assertEquals(0f, view.lineSpacingExtra, 0f)
            assertEquals(1f, view.lineSpacingMultiplier, 0f)
        }
    }

    @Test @Config(sdk = [24, 25])
    fun nougatMixedFontsUseBaseAndPreserveCjkClassification() {
        set("sSansBase", Typeface.SERIF); set("sCondensedBase", Typeface.MONOSPACE); set("sCjkBase", Typeface.DEFAULT_BOLD)
        cache()["fonts/Roboto-VF.ttf|400"] = Typeface.MONOSPACE
        val view = TextView(RuntimeEnvironment.getApplication())
        view.text = "A 中\uD840\uDC00あ B한！"
        Fonts.applyMixed(view, 400, false)
        assertSame(Typeface.SERIF, view.typeface)
        val text = view.text as Spanned
        val spans = ownedSpans(text)
        assertEquals(2, spans.size)
        assertEquals(2, text.getSpanStart(spans[0])); assertEquals(6, text.getSpanEnd(spans[0]))
        assertEquals(8, text.getSpanStart(spans[1])); assertEquals(10, text.getSpanEnd(spans[1]))
        val paint = TextPaint(); spans[0].updateDrawState(paint); assertSame(Typeface.DEFAULT_BOLD, paint.typeface)
    }

    @Test @Config(sdk = [24, 25, 26, 28])
    fun bundledFontsLoadAndSupportTypography() {
        val context = RuntimeEnvironment.getApplication()
        val names = context.assets.list("fonts")!!.sorted()
        assertEquals(listOf("Roboto-VF.ttf", "RobotoCondensed-VF.ttf", "SourceHanSansSC-VF.ttf"), names)
        for (name in names) context.assets.open("fonts/$name").use { assertTrue(it.read() >= 0) }
        Fonts.init(context)
        assertTrue(Fonts.available())
        assertNotNull(Fonts.sans(400)); assertNotNull(Fonts.sansCondensed(400)); assertNotNull(Fonts.cjk(400))
        assertSame(Fonts.sans(400), Fonts.sans(400))
        val view = TextView(context); view.text = "Latin 中文"
        Fonts.applyMixed(view, 400, false)
        assertEquals(1, ownedSpans(view.text as Spanned).size)
        if (android.os.Build.VERSION.SDK_INT >= 26) assertEquals(3, cache().size) else assertTrue(cache().isEmpty())
    }

    @Test @Config(sdk = [21, 23, 24, 25, 26, 27, 28, 36])
    fun wordmarkUsesBundledFontsFromApi24() {
        val context = RuntimeEnvironment.getApplication()
        Fonts.init(context)
        val appearance = org.open2352.player.ui.appearance.ScreenAppearance(
            context, false, TextView(context), TextView(context), TextView(context),
            android.widget.FrameLayout(context), android.widget.ImageView(context), PlayPauseButton(context)
        )
        val text = appearance.wordmark() as Spanned
        assertEquals("Open2352", text.toString())
        val custom = text.getSpans(0, text.length, android.text.style.TypefaceSpan::class.java)
        val callerStyle = text.getSpans(0, text.length, StyleSpan::class.java)
        if (android.os.Build.VERSION.SDK_INT >= 28) {
            assertEquals(2, custom.size); assertEquals(0, callerStyle.size)
            assertEquals(0, text.getSpanStart(custom[0])); assertEquals(4, text.getSpanEnd(custom[0]))
            assertEquals(4, text.getSpanStart(custom[1])); assertEquals(8, text.getSpanEnd(custom[1]))
            assertSame(Fonts.sans(700), custom[0].typeface)
            assertSame(Fonts.sansCondensed(300), custom[1].typeface)
        } else if (android.os.Build.VERSION.SDK_INT >= 24) {
            assertEquals(0, callerStyle.size)
            val view = TextView(context).apply { this.text = text }
            for (measure in listOf(false, true)) {
                assertSame(Fonts.sans(700), titlePaint(view, 0, measure).typeface)
                assertSame(Fonts.sansCondensed(300), titlePaint(view, 4, measure).typeface)
            }
        } else {
            assertEquals(0, custom.size); assertEquals(1, callerStyle.size)
            assertEquals(Typeface.BOLD, callerStyle[0].style)
            assertEquals(0, text.getSpanStart(callerStyle[0])); assertEquals(4, text.getSpanEnd(callerStyle[0]))
        }
    }

    @Test @Config(sdk = [21, 22, 23])
    fun legacyBindingPreservesExistingSystemMediumFace() {
        val view = TextView(RuntimeEnvironment.getApplication())
        val medium = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        view.typeface = medium
        view.text = "目录 About"
        Fonts.bindMixed(view, 500)
        assertSame(medium, view.typeface)
        view.text = "详情 Details"
        assertSame(medium, view.typeface)
        assertNull(Fonts.cjk(500))
    }

    @Test fun missingMixedFontsRemoveStaleOwnedSpansOnly() {
        val view = TextView(RuntimeEnvironment.getApplication())
        val text = SpannableString("Latin 中文")
        val caller = StyleSpan(Typeface.BOLD)
        val owned = newOwnedSpan(Typeface.SERIF)
        text.setSpan(caller, 0, text.length, Spanned.SPAN_INCLUSIVE_INCLUSIVE)
        text.setSpan(owned, 6, text.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        view.text = text
        Fonts.applyMixed(view, 400, false)
        val result = view.text as Spanned
        assertEquals(-1, result.getSpanStart(owned)); assertEquals(0, result.getSpanStart(caller))
    }

    @Test fun albumPrefixUsesRealBoldFacesWithoutChangingTheRest() {
        Fonts.init(RuntimeEnvironment.getApplication())
        for (prefix in listOf("Open", "open", "(Open)", "\"Open\"", "“Open”", "Open Source", "开放", "“开源”", "（开放）")) {
            val view = albumTitle("$prefix 世界 Music")
            val text = view.text as Spanned
            assertEquals("$prefix 世界 Music", text.toString())
            for (i in prefix.indices) {
                val chinese = prefix[i] in "开放源（）"
                val expected = if (chinese) Fonts.cjk(700) else Fonts.sans(700)
                assertSame("$prefix at $i draw", expected, titlePaint(view, i, false).typeface)
                assertSame("$prefix at $i measure", expected, titlePaint(view, i, true).typeface)
            }
            assertSame(Fonts.cjk(250), titlePaint(view, prefix.length + 1, false).typeface)
            assertSame(Fonts.sansCondensed(100), titlePaint(view, text.length - 1, false).typeface)
        }
    }

    @Test fun albumNonPrefixesAndReusedTitlesKeepNormalTypography() {
        Fonts.init(RuntimeEnvironment.getApplication())
        for (name in listOf("Opening Night", "Reopen", "The Open Door", "普通专辑")) {
            val view = albumTitle(name)
            val expected = if (name == "普通专辑") Fonts.cjk(250) else Fonts.sansCondensed(100)
            assertSame(expected, titlePaint(view, 0, false).typeface)
        }
        val view = TextView(RuntimeEnvironment.getApplication())
        val appearance = titleAppearance(view)
        appearance.paintWordmark("Open 世界")
        appearance.paintWordmark("Normal Album")
        assertSame(Fonts.sansCondensed(100), titlePaint(view, 0, false).typeface)
    }

    @Test @Config(sdk = [21, 23, 24, 25, 26, 28])
    fun legacyAlbumPrefixHasBoldFallbackWithoutAssets() {
        for (name in listOf("Open Music", "开放音乐", "“开源”音乐")) {
            val view = albumTitle(name)
            assertBoldFallback(view)
            assertFalse(name, titlePaint(view, name.length - 1, false).typeface?.isBold ?: false)
        }
    }

    @Test @Config(sdk = [24, 25])
    fun nougatAlbumPrefixHasBoldFallbackWithBundledFonts() {
        Fonts.init(RuntimeEnvironment.getApplication())
        for (name in listOf("Open Music", "开放音乐")) {
            val view = albumTitle(name)
            assertBoldFallback(view)
        }
    }

    private fun assertBoldFallback(view: TextView) {
        val text = view.text as Spanned
        // Legacy Robolectric Paint does not model native bold rendering; verify the framework contract.
        val spans = text.getSpans(0, 1, MetricAffectingSpan::class.java)
        assertTrue(spans.last() is StyleSpan)
        assertEquals(Typeface.BOLD, (spans.last() as StyleSpan).style)
        assertEquals(0, text.getSpanStart(spans.last()))
        assertTrue(text.getSpanEnd(spans.last()) < text.length)
    }

    private fun albumTitle(name: String): TextView = TextView(RuntimeEnvironment.getApplication()).also {
        titleAppearance(it).paintWordmark(name)
    }

    private fun titleAppearance(view: TextView): org.open2352.player.ui.appearance.ScreenAppearance {
        val context = RuntimeEnvironment.getApplication()
        return org.open2352.player.ui.appearance.ScreenAppearance(context, false, view,
            TextView(context), TextView(context), android.widget.FrameLayout(context),
            android.widget.ImageView(context), PlayPauseButton(context))
    }

    private fun titlePaint(view: TextView, offset: Int, measure: Boolean): TextPaint {
        val paint = TextPaint()
        paint.typeface = view.typeface
        val text = view.text as Spanned
        for (span in text.getSpans(offset, offset + 1, MetricAffectingSpan::class.java)) {
            if (measure) span.updateMeasureState(paint) else span.updateDrawState(paint)
        }
        return paint
    }

    private fun newOwnedSpan(face: Typeface): MetricAffectingSpan =
        Class.forName("org.open2352.player.ui.Fonts\$CjkSpan").getDeclaredConstructor(Typeface::class.java)
            .also { it.isAccessible = true }.newInstance(face) as MetricAffectingSpan

    private fun ownedSpans(text: Spanned): Array<MetricAffectingSpan> = text.getSpans(0, text.length, MetricAffectingSpan::class.java)
        .filter { it !is StyleSpan }.toTypedArray()
    private fun get(name: String): Any? = Fonts::class.java.getDeclaredField(name).also { it.isAccessible = true }.get(null)
    private fun set(name: String, value: Any?) { Fonts::class.java.getDeclaredField(name).also { it.isAccessible = true }.set(null, value) }
    @Suppress("UNCHECKED_CAST") private fun cache(): MutableMap<String, Typeface> = get("sInstances") as MutableMap<String, Typeface>
}
