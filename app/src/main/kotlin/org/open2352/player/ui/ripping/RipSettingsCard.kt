package org.open2352.player.ui.ripping

import org.open2352.player.ui.overlay.SelectorMenu.Item as MenuItem
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.open2352.player.R
import org.open2352.player.ui.Fonts
import org.open2352.player.ui.ThemeUtils
import org.open2352.player.ui.appearance.AccentColors
import org.open2352.player.ui.overlay.CardHost

private fun modeLabel(mode: org.open2352.player.rip.secure.ExtractionMode): Int = when (mode) {
    org.open2352.player.rip.secure.ExtractionMode.SafeLocalConsistency -> R.string.rip_mode_safe_detail
    org.open2352.player.rip.secure.ExtractionMode.FastReadOnly -> R.string.rip_mode_fast
    org.open2352.player.rip.secure.ExtractionMode.ComparisonUnverified -> R.string.rip_mode_comparison
}

/** Immutable handoff: the card has no engine, metadata, or rip-session dependency. */
data class RipOptions(val speed: Int = 8, val format: String? = "WAV", val compression: Int = 5,
    val mode: org.open2352.player.rip.secure.ExtractionMode = org.open2352.player.rip.secure.ExtractionMode.SafeLocalConsistency,
    val publicationPolicy: org.open2352.player.rip.secure.PublicationPolicy = org.open2352.player.rip.secure.PublicationPolicy.AllowLocalConsistency) {
    fun jobLine(context: Context): String {
        val output = if (format == "FLAC") context.getString(R.string.rip_job_flac_fmt, compression, speedLabel(context))
            else context.getString(R.string.rip_job_wav_fmt, speedLabel(context))
        val quality = context.getString(modeLabel(mode))
        return "$output · $quality"
    }

    private fun speedLabel(context: Context): String = if (speed == 0) context.getString(R.string.rip_speed_auto)
        else context.getString(R.string.rip_speed_value_fmt, speed) + "（" +
            context.getString(R.string.rip_speed_unconfirmed) + "）"
}

class RipSettingsCard(
    private val context: Context,
    private val host: CardHost,
    private val scrim: View,
    private val card: View,
    private val menu: ScrollView,
    private val menuItems: LinearLayout,
    private val colors: () -> AccentColors,
    private val confirmed: () -> Boolean,
    private val onCommitted: (RipOptions) -> Unit,
    private val onApplied: (RipOptions) -> Unit,
    private val onConfirmed: (RipOptions) -> Unit,
    private val onCancelled: () -> Unit,
    private val committedOptions: (() -> RipOptions)? = null,
    private val speedSnapshot: () -> org.open2352.player.scsi.DriveSpeedSnapshot? = { null }
) {
    // Standalone cards retain their legacy local store; assembled workflow reads its owner.
    private var localOptions = RipOptions()
    val options: RipOptions
        get() = committedOptions?.invoke() ?: localOptions
    private var draft = options
    private val origin = IntArray(2)
    private val speedValue: TextView = card.findViewById(R.id.spin_speed_value)
    private val formatLabel: TextView = card.findViewById(R.id.spin_format_label)
    private val speedLabel: TextView = card.findViewById(R.id.spin_speed_label)
    private val compressLabel: TextView = card.findViewById(R.id.spin_compress_label)
    private val back: TextView = card.findViewById(R.id.rip_back)
    private val apply: TextView = card.findViewById(R.id.rip_apply)
    private val confirm: TextView = card.findViewById(R.id.rip_confirm)
    private val selectorMenu: org.open2352.player.ui.overlay.SelectorMenu

    init {
        // The XML heading keeps its medium weight; labels, values and actions are regular.
        Fonts.bindMixed((card as ViewGroup).getChildAt(0) as TextView, 500)
        for (id in listOf(R.id.spin_format_label, R.id.spin_speed_label, R.id.spin_compress_label,
            R.id.spin_mode_label, R.id.spin_format_value, R.id.spin_speed_value,
            R.id.spin_compress_value, R.id.spin_mode_value, R.id.rip_back, R.id.rip_apply,
            R.id.rip_confirm)) Fonts.bindMixed(card.findViewById<TextView>(id), 400)
        host.registerForm(scrim, card)
        card.findViewById<View>(R.id.spin_format_btn).setOnClickListener { anchor ->
            openMenu("format", anchor)
        }
        card.findViewById<View>(R.id.spin_speed_btn).setOnClickListener { anchor ->
            openMenu("speed", anchor)
        }
        card.findViewById<View>(R.id.spin_compress_btn).setOnClickListener { anchor ->
            openMenu("compress", anchor)
        }
        back.setOnClickListener { dismiss() }
        apply.setOnClickListener {
            commitDraft()
            close(Runnable { onApplied(options) })
        }
        confirm.setOnClickListener {
            commitDraft()
            close(Runnable { onConfirmed(options) })
        }
        scrim.setOnClickListener {
            if (menu.visibility == View.VISIBLE) closeMenu() else close(null)
        }
        card.isClickable = true
        card.findViewById<View>(R.id.spin_mode_btn).setOnClickListener { anchor -> openMenu("mode", anchor) }
        card.findViewWithTag<TextView>("extraction-mode").setOnClickListener {
            openMenu("mode", card.findViewById(R.id.spin_mode_btn))
        }
        paintValues()
        selectorMenu = org.open2352.player.ui.overlay.SelectorMenu(
            context, host, card, menu, menuItems, { colors().accent }, { back.parent as View }
        ) { key ->
            menu.tag = key
            val muted = ThemeUtils.themeColor(context, R.attr.cMuted)
            formatLabel.setTextColor(if (key == "format") colors().accent else muted)
            speedLabel.setTextColor(if (key == "speed") colors().accent else muted)
            compressLabel.setTextColor(if (key == "compress") colors().accent else muted)
        }
    }

    private fun commitDraft() {
        if (committedOptions == null) {
            localOptions = draft
        }
        onCommitted(draft)
    }

    /** Uncommitted value handoff. Restoring never invokes commit/apply/confirm/cancel. */
    fun captureDraft(): RipOptions? = if (host.isPresented(scrim)) draft.copy() else null
    fun restoreDraft(options: RipOptions, anchor: View?) {
        draft = options.copy()
        paintValues()
        host.show(scrim, card, anchor, origin, Runnable {})
    }

    fun open(anchor: View?) {
        draft = options.copy(publicationPolicy = org.open2352.player.rip.secure.PublicationPolicy.AllowLocalConsistency)
        paintValues()
        host.show(scrim, card, anchor, origin, Runnable {})
    }

    /** Dropdown consumes one Back before the form's existing cancel workflow. */
    fun handleBack(): Boolean {
        if (menu.visibility == View.VISIBLE) { closeMenu(); return true }
        if (host.collapseResident(scrim)) return true
        if (!host.anyVisible(scrim)) return false
        dismiss()
        return true
    }

    private fun dismiss() {
        if (confirmed()) {
            draft = options
            close(null)
            return
        }
        close(Runnable { onCancelled() })
    }

    fun close(then: Runnable?) {
        if (!host.isPresented(scrim)) {
            then?.run()
            return
        }
        closeMenu()
        host.close(scrim, card, origin, then)
    }

    fun refreshAccent() {
        val accent = colors().accent
        back.setTextColor(accent)
        apply.setTextColor(accent)
        confirm.setTextColor(accent)
        card.findViewWithTag<TextView>("extraction-mode")?.setTextColor(ThemeUtils.themeColor(context, R.attr.cFg))
    }

    /** Called at the original end-of-accent-sync point, after editor field colors. */
    fun refreshOpenMenu() {
        if (menu.visibility == View.VISIBLE) {
            val key = selectorMenu.key
            val anchor = selectorMenu.anchor
            if (key != null && anchor != null) {
                closeMenu()
                openMenu(key, anchor)
            }
        }
    }

    private fun paintValues() {
        card.findViewWithTag<TextView>("extraction-mode")?.let { field ->
            field.text = context.getString(modeLabel(draft.mode))
            field.contentDescription = context.getString(R.string.desc_setting_fmt,
                context.getString(R.string.rip_spin_mode), field.text)
        }
        card.findViewById<TextView>(R.id.spin_format_value).text = draft.format
        speedValue.text = if (draft.speed == 0) context.getString(R.string.rip_speed_auto)
            else context.getString(R.string.rip_speed_value_fmt, draft.speed)
        card.findViewById<TextView>(R.id.spin_compress_value).text = if (draft.format == "FLAC") {
            context.getString(R.string.rip_compress_value_fmt, draft.compression)
        } else context.getString(R.string.rip_compress_none)
        for ((button, label, value) in listOf(
            Triple(R.id.spin_format_btn, R.string.rip_spin_format, R.id.spin_format_value),
            Triple(R.id.spin_speed_btn, R.string.rip_spin_speed, R.id.spin_speed_value),
            Triple(R.id.spin_compress_btn, R.string.rip_spin_compress, R.id.spin_compress_value),
            Triple(R.id.spin_mode_btn, R.string.rip_spin_mode, R.id.spin_mode_value)
        )) {
            card.findViewById<View>(button).contentDescription = context.getString(
                R.string.desc_setting_fmt, context.getString(label), card.findViewById<TextView>(value).text)
        }
    }

    private fun openMenu(key: String, anchor: View) {
        val items = ArrayList<MenuItem>()
        if (key == "mode") {
            for (mode in org.open2352.player.rip.secure.ExtractionMode.values()) {
                items.add(MenuItem().apply {
                    value = mode.wireId
                    label = context.getString(if (mode == org.open2352.player.rip.secure.ExtractionMode.SafeLocalConsistency)
                        R.string.rip_mode_safe else modeLabel(mode))
                    on = draft.mode == mode
                })
            }
        } else if (key == "format") {
            val flac = MenuItem()
            flac.label = "FLAC"
            flac.on = draft.format == "FLAC"
            items.add(flac)
            val wav = MenuItem()
            wav.label = "WAV"
            wav.on = draft.format == "WAV"
            items.add(wav)
        } else if (key == "speed") {
            for (speed in intArrayOf(4, 8, 16, 24, 32, 48, 0)) {
                val item = MenuItem()
                item.label = if (speed == 0) context.getString(R.string.rip_speed_auto) else "${speed}×"
                item.rate = if (speed == 0) null else context.getString(R.string.rip_speed_unconfirmed)
                item.on = speed == draft.speed
                item.value = speed
                items.add(item)
            }
            val report = speedSnapshot()
            val info = MenuItem()
            info.selectable = false
            info.label = if (report == null) context.getString(R.string.rip_speed_loading)
                else if (report.modeSource != null) context.getString(R.string.rip_speed_report_fmt,
                    report.modeSource.name, report.maximumReadKbps?.toString() ?: "?",
                    report.currentReadKbps?.toString() ?: "?")
                else context.getString(R.string.rip_speed_unknown_fmt, report.unknownReason?.name ?: "NO_REPORT")
            items.add(info)
            if (report != null && report.ranges.isNotEmpty()) {
                items.add(MenuItem().apply {
                    selectable = false
                    label = context.getString(R.string.rip_speed_ranges_fmt, report.ranges.size)
                })
            }
        } else if (draft.format == "FLAC") {
            for (level in 0..8) {
                val item = MenuItem()
                item.label = "FLAC $level"
                if (level == 0) item.rate = context.getString(R.string.rip_compress_fastest)
                else if (level == 5) item.rate = context.getString(R.string.rip_compress_default)
                else if (level == 8) item.rate = context.getString(R.string.rip_compress_smallest)
                item.on = level == draft.compression
                item.value = level
                items.add(item)
            }
        } else {
            val none = MenuItem()
            none.label = context.getString(R.string.rip_compress_none)
            none.on = true
            none.value = -1
            items.add(none)
        }
        selectorMenu.open(key, anchor, items) { item ->
            draft = if (key == "mode") {
                draft.copy(mode = org.open2352.player.rip.secure.ExtractionMode.fromWire(item.value))
            } else if (key == "speed") {
                draft.copy(speed = item.value)
            } else if (key == "format") {
                draft.copy(format = item.label)
            } else if (item.value >= 0) {
                draft.copy(compression = item.value)
            } else {
                draft
            }
            paintValues()
        }
    }

    private fun closeMenu() = selectorMenu.close()

    private fun cdRate(multiplier: Int): String {
        val bps = 176400 * multiplier
        if (bps < 1000000) return Math.round(bps / 1000f).toString() + " KB/s"
        return String.format(java.util.Locale.US, "%.2f MB/s", bps / 1000000f)
    }
}
