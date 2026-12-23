package org.open2352.player.ui.ripping

import org.open2352.player.ui.overlay.SelectorMenu.Item as MenuItem
import android.content.Context
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import org.open2352.player.R
import org.open2352.player.rip.verification.ctdb.CtdbBuild
import org.open2352.player.rip.verification.ctdb.CtdbDirectChoice
import org.open2352.player.rip.verification.ctdb.CtdbLocalChoices
import org.open2352.player.ui.Fonts
import org.open2352.player.ui.ThemeUtils
import org.open2352.player.ui.appearance.AccentColors
import org.open2352.player.ui.appearance.setActionAccent
import org.open2352.player.ui.appearance.setButtonAccent
import org.open2352.player.ui.appearance.setCheckedAccent
import org.open2352.player.ui.appearance.setFieldAccent
import org.open2352.player.ui.overlay.CardHost

private fun modeLabel(mode: org.open2352.player.rip.secure.ExtractionMode): Int = when (mode) {
    org.open2352.player.rip.secure.ExtractionMode.SafeLocalConsistency -> R.string.rip_mode_safe_detail
    org.open2352.player.rip.secure.ExtractionMode.FastReadOnly -> R.string.rip_mode_fast
    org.open2352.player.rip.secure.ExtractionMode.ComparisonUnverified -> R.string.rip_mode_comparison
}

/** Immutable handoff: the card has no engine, metadata, or rip-session dependency. */
data class RipOptions(val speed: Int = 8, val format: String? = "WAV", val compression: Int = 5,
    val mode: org.open2352.player.rip.secure.ExtractionMode = org.open2352.player.rip.secure.ExtractionMode.SafeLocalConsistency,
    val publicationPolicy: org.open2352.player.rip.secure.PublicationPolicy = org.open2352.player.rip.secure.PublicationPolicy.AllowLocalConsistency,
    val verificationEnabled: Boolean = false,
    val ctdbEnabled: Boolean = true,
    val ctdbDirect: CtdbDirectChoice? = null
) {
    internal fun linked(choice: CtdbDirectChoice) = copy(verificationEnabled = true, ctdbEnabled = true, ctdbDirect = choice)

    internal fun unlinked(local: CtdbLocalChoices? = ctdbDirect?.previous): RipOptions {
        if (local == null) return this
        return copy(verificationEnabled = local.verification, ctdbEnabled = local.ctdb, ctdbDirect = null)
    }

    fun jobLine(context: Context): String {
        val output = if (format == "FLAC") context.getString(R.string.rip_job_flac_fmt, compression, speedLabel(context))
            else context.getString(R.string.rip_job_wav_fmt, speedLabel(context))
        val quality = context.getString(if (mode == org.open2352.player.rip.secure.ExtractionMode.ComparisonUnverified)
            R.string.rip_mode_comparison_detail else modeLabel(mode))
        return "$output · $quality"
    }

    private fun speedLabel(context: Context): String = if (speed == 0) context.getString(R.string.rip_speed_auto)
        else context.getString(R.string.rip_speed_value_fmt, speed) + "（" +
            context.getString(R.string.rip_speed_unconfirmed) + "）"
}

internal const val CTDB_SAVE_FAILURE = "无法确认 CTDB 联网设置已保存。重启后可能仍使用原设置，请重试。"

/** Main-thread state retained by the coordinator. The observer belongs to the current
 * presentation only and is detached on dismissal or disposal, unlike the save itself. */
class RipSettingsCommit internal constructor(
    private val persist: (CtdbDirectChoice?, (Result<CtdbDirectChoice?>) -> Unit) -> Unit,
    private val publish: (RipOptions) -> Unit,
    private val failed: () -> Unit = {},
    internal val current: (CtdbDirectChoice?) -> Boolean = { true },
    internal val cleanOffline: () -> Boolean = { false }
) {
    private val main = android.os.Handler(android.os.Looper.getMainLooper())
    internal class Attempt(val draft: RipOptions) {
        var result: Result<RipOptions>? = null
        var observer: ((Result<RipOptions>) -> Unit)? = null
    }
    internal var latest: Attempt? = null
        private set

    // A revision-zero consent is valid only for the dialog that created it. Keep
    // its identity across rotation, but drop even a detached draft on global Off.
    internal var confirmation: CtdbDirectChoice? = null
    internal var revoking = false
        private set

    internal fun beginRevocation() {
        revoking = true
        confirmation = null
        latest?.observer = null
        latest = null
    }

    internal fun finishRevocation() { revoking = false }

    internal fun submit(next: RipOptions): Attempt {
        check(!revoking && (latest?.result != null || latest == null))
        val attempt = Attempt(next)
        latest = attempt
        val choice = next.ctdbDirect?.takeIf { next.verificationEnabled && next.ctdbEnabled }
        persist(choice) { outcome ->
            main.post {
                if (latest !== attempt || attempt.result != null) return@post
                val result = outcome.mapCatching {
                    check(current(it)) { "Superseded CTDB settings" }
                    next.copy(ctdbDirect = it)
                }
                attempt.result = result
                result.fold(publish) { failed() }
                val observer = attempt.observer
                attempt.observer = null
                observer?.invoke(result)
            }
        }
        return attempt
    }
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
    private val onVerificationHistory: (() -> Unit)? = null,
    private val directService: org.open2352.player.rip.verification.ctdb.CtdbService? = null,
    private val directDownloadAvailable: Boolean = false,
    persistDirect: ((CtdbDirectChoice?, (Result<CtdbDirectChoice?>) -> Unit) -> Unit)? = null,
    private val commits: RipSettingsCommit? = persistDirect?.let { RipSettingsCommit(it, onCommitted) },
    private val speedSnapshot: () -> org.open2352.player.scsi.DriveSpeedSnapshot? = { null }
) {
    // Standalone cards retain their legacy local store; assembled workflow reads its owner.
    private val directAvailable = directService != null
    private var localOptions = RipOptions()
    val options: RipOptions
        get() = committedOptions?.invoke() ?: localOptions
    private var draft = options
    private var commitSession = 0L
    private var disposed = false
    private var closing = false
    private var observing: RipSettingsCommit.Attempt? = null
    private var listener: ((Result<RipOptions>) -> Unit)? = null
    private val origin = IntArray(2)
    private val speedValue: TextView = card.findViewById(R.id.spin_speed_value)
    private val formatLabel: TextView = card.findViewById(R.id.spin_format_label)
    private val speedLabel: TextView = card.findViewById(R.id.spin_speed_label)
    private val compressLabel: TextView = card.findViewById(R.id.spin_compress_label)
    private val modeFieldLabel: TextView = card.findViewById(R.id.spin_mode_label)
    private val back: TextView = card.findViewById(R.id.rip_back)
    private val apply: TextView = card.findViewById(R.id.rip_apply)
    private val confirm: TextView = card.findViewById(R.id.rip_confirm)
    private val verification: android.widget.CheckBox = card.findViewById(R.id.rip_verification)
    private val ctdb: android.widget.CheckBox = card.findViewById(R.id.rip_ctdb)
    private val direct: android.widget.CheckBox = card.findViewById(R.id.rip_ctdb_direct)
    private var consentDialog: android.app.AlertDialog? = null
    private val history: TextView = card.findViewById(R.id.rip_verification_history)
    private val selectorMenu: org.open2352.player.ui.overlay.SelectorMenu

    init {
        // The XML heading keeps its medium weight; labels, values and actions are regular.
        Fonts.bindMixed((card as ViewGroup).getChildAt(0) as TextView, 500)
        for (id in listOf(R.id.spin_format_label, R.id.spin_speed_label, R.id.spin_compress_label,
            R.id.spin_mode_label, R.id.spin_format_value, R.id.spin_speed_value,
            R.id.spin_compress_value, R.id.spin_mode_value, R.id.rip_back, R.id.rip_apply,
            R.id.rip_confirm, R.id.rip_verification, R.id.rip_ctdb, R.id.rip_ctdb_direct, R.id.rip_verification_privacy,
            R.id.rip_verification_history)) Fonts.bindMixed(card.findViewById<TextView>(id), 400)
        verification.setOnCheckedChangeListener { _, enabled ->
            setVerificationControlsEnabled(enabled)
        }
        direct.visibility = if (directAvailable) View.VISIBLE else View.GONE
        direct.isEnabled = directAvailable
        if (directAvailable) {
            card.findViewById<TextView>(R.id.rip_verification_privacy).text = directNotice(R.string.rip_ctdb_direct_privacy)
            direct.setOnClickListener {
                if (!direct.isChecked) {
                    draft = readDraft().unlinked()
                    paintVerification()
                } else {
                    // The checkbox itself is not consent. Dismiss/back leaves the draft unchanged.
                    direct.isChecked = false
                    confirmDirect()
                }
            }
            card.addOnAttachStateChangeListener(object : View.OnAttachStateChangeListener {
                override fun onViewAttachedToWindow(v: View) {}
                override fun onViewDetachedFromWindow(v: View) { consentDialog?.dismiss() }
            })
        }
        if (onVerificationHistory != null) {
            history.visibility = View.VISIBLE
            history.setOnClickListener { onVerificationHistory.invoke() }
        }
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
        apply.setOnClickListener { commitDraft(onApplied) }
        confirm.setOnClickListener { commitDraft(onConfirmed) }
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
            modeFieldLabel.setTextColor(if (key == "mode") colors().accent else muted)
        }
    }

    private fun directNotice(message: Int): String {
        val scope = if (directDownloadAvailable) R.string.rip_ctdb_direct_download else R.string.rip_ctdb_direct_lookup_only
        val target = requireNotNull(directService)
        val warning = if (target.testService) context.getString(R.string.rip_ctdb_lan_warning) else ""
        return warning + context.getString(message, context.getString(scope), target.origin.toASCIIString(), target.operator,
            target.protocol.toString())
    }

    private fun confirmDirect() {
        val target = directService ?: return
        if (consentDialog != null || !host.isPresented(scrim)) return
        val dialog = android.app.AlertDialog.Builder(context)
            .setTitle(R.string.rip_ctdb_direct)
            .setMessage(directNotice(R.string.rip_ctdb_direct_consent))
            .setNegativeButton(android.R.string.cancel, null)
            .setPositiveButton(R.string.rip_ctdb_direct_agree) { source, _ ->
                if (source !== consentDialog || !host.isPresented(scrim)) return@setPositiveButton
                val local = CtdbLocalChoices(verification.isChecked, ctdb.isChecked)
                val confirmed = CtdbDirectChoice.confirmed(local, target)
                commits?.confirmation = confirmed
                draft = readDraft().linked(confirmed)
                paintVerification()
            }.create()
        consentDialog = dialog
        dialog.setOnDismissListener { if (consentDialog === dialog) consentDialog = null }
        dialog.show()
        Fonts.bindDialog(dialog)
        dialog.setButtonAccent(colors().accent)
    }

    private fun setVerificationControlsEnabled(enabled: Boolean) {
        val linked = draft.ctdbDirect != null
        verification.isEnabled = !linked
        ctdb.isEnabled = enabled && !linked
        ctdb.alpha = if (ctdb.isEnabled) 1f else 0.55f
    }

    private fun readDraft() = draft.copy(verificationEnabled = verification.isChecked, ctdbEnabled = ctdb.isChecked)

    private val errorField get() = if (directAvailable) direct else verification

    private fun commitDraft(then: (RipOptions) -> Unit) {
        if (disposed || closing || !apply.isEnabled || !host.isPresented(scrim) || commits?.revoking == true) return
        val next = readDraft()
        if (next.ctdbDirect?.service?.testService == true && CtdbBuild.permissionRequired(context)) {
            // Never replay Apply or Start from a permission callback after a media or activity change.
            direct.error = context.getString(R.string.rip_ctdb_lan_permission)
            CtdbBuild.requestPermission(context)
            return
        }
        setActionsEnabled(false)
        errorField.error = null
        if (commits != null && (next.ctdbDirect != null || !commits.cleanOffline())) {
            observe(commits.submit(next), then)
        } else {
            onCommitted(next)
            finishCommit(next, then)
        }
    }

    private fun finishCommit(saved: RipOptions, then: (RipOptions) -> Unit) {
        draft = saved
        if (committedOptions == null) localOptions = saved
        val session = commitSession
        var delivered = false
        closeCard(Runnable {
            if (delivered || disposed) return@Runnable
            if (commits != null && (session != commitSession || !commits.current(saved.ctdbDirect))) return@Runnable
            delivered = true
            then(options)
        })
    }

    private fun setActionsEnabled(enabled: Boolean) {
        apply.isEnabled = enabled
        confirm.isEnabled = enabled
        direct.isEnabled = enabled && directAvailable
    }

    private fun observe(attempt: RipSettingsCommit.Attempt, then: ((RipOptions) -> Unit)?) {
        val session = commitSession
        observing = attempt
        setActionsEnabled(false)
        val receive: (Result<RipOptions>) -> Unit = receive@{ result ->
            if (disposed || closing || !host.isPresented(scrim)) return@receive
            observing = null
            listener = null
            if (result.isFailure) {
                setActionsEnabled(true)
                showSaveError()
            } else if (then != null && session == commitSession) {
                finishCommit(result.getOrThrow(), then)
            } else {
                // Rotation/reopening can reflect an accepted save, never replay Start.
                draft = result.getOrThrow()
                paintValues()
            }
        }
        listener = receive
        attempt.observer = receive
    }

    private fun showSaveError() {
        errorField.error = CTDB_SAVE_FAILURE
    }

    // App settings can be open over a resident RIP form. Discard only its stale
    // online consent, not the user's other fields or an already accepted rip.
    internal fun revocationChanged(pending: Boolean) {
        if (disposed || closing || !host.isPresented(scrim)) return
        if (pending) {
            detachCommit()
            consentDialog?.dismiss()
            consentDialog = null
            draft = readDraft().unlinked()
            paintVerification()
        }
        if (observing == null) setActionsEnabled(!pending)
    }

    internal fun stopPresentation() {
        commitSession++
        observing?.let { if (it.observer === listener) it.observer = null }
        listener = null
    }

    internal fun resumePresentation() {
        val attempt = observing ?: return
        if (disposed || closing || listener != null || !host.isPresented(scrim)) return
        val outcome = attempt.result
        if (outcome == null) observe(attempt, null) else {
            observing = null
            draft = outcome.getOrNull() ?: attempt.draft
            paintValues()
            if (outcome.isFailure) showSaveError()
        }
    }

    private fun detachCommit() {
        stopPresentation()
        observing = null
    }

    internal fun dispose() {
        disposed = true
        detachCommit()
        consentDialog?.dismiss()
    }

    /** Only the immutable draft crosses recreation, never an unstarted handoff. */
    fun captureDraft(): RipOptions? = if (!closing && host.isPresented(scrim)) observing?.draft ?: readDraft() else null
    fun restoreDraft(options: RipOptions, anchor: View?) = present(options, anchor)

    fun open(anchor: View?) = present(null, anchor)

    private fun present(restored: RipOptions?, anchor: View?) {
        if (disposed) return
        detachCommit()
        closing = false
        val attempt = commits?.latest
        val result = attempt?.result
        draft = when {
            attempt != null && result == null -> attempt.draft
            result?.isFailure == true -> restored ?: attempt.draft
            restored != null && restored !== attempt?.draft -> restored
            else -> options.copy(publicationPolicy = org.open2352.player.rip.secure.PublicationPolicy.AllowLocalConsistency)
        }
        paintValues()
        host.show(scrim, card, anchor, origin, Runnable {})
        if (attempt != null && result == null) observe(attempt, null)
        if (result?.isFailure == true) showSaveError()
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
        // Back withdraws the handoff, not an already submitted settings change.
        if (observing != null || closing || confirmed()) {
            draft = options
            close(null)
            return
        }
        close(Runnable { onCancelled() })
    }

    fun close(then: Runnable?) {
        detachCommit()
        closeCard(then)
    }

    private fun closeCard(then: Runnable?) {
        if (disposed) return
        closing = true
        setActionsEnabled(false)
        consentDialog?.dismiss()
        consentDialog = null
        if (!host.isPresented(scrim)) {
            then?.run()
            return
        }
        closeMenu()
        host.close(scrim, card, origin, then)
    }

    fun refreshAccent() {
        val accent = colors().accent
        for (action in listOf(back, apply, confirm, history)) action.setActionAccent(accent)
        for (box in listOf(verification, ctdb, direct)) box.setCheckedAccent(accent)
        for (id in listOf(R.id.spin_format_btn, R.id.spin_speed_btn, R.id.spin_compress_btn, R.id.spin_mode_btn)) {
            card.findViewById<View>(id).setFieldAccent(accent)
        }
        consentDialog?.setButtonAccent(accent)
    }

    fun refreshOpenMenu() = selectorMenu.refreshAccent()

    private fun paintVerification() {
        direct.isChecked = draft.ctdbDirect != null
        verification.isChecked = draft.verificationEnabled
        ctdb.isChecked = draft.ctdbEnabled
        setVerificationControlsEnabled(draft.verificationEnabled)
    }

    private fun paintValues() {
        setActionsEnabled(commits?.revoking != true)
        errorField.error = null
        val choice = draft.ctdbDirect
        if (choice != null && (choice.service != directService || commits != null &&
            (if (choice.revision == 0L) choice !== commits.confirmation else !commits.current(choice)))) {
            draft = draft.unlinked()
        }
        paintVerification()
        paintSelectors()
    }

    private fun paintSelectors() {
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
            paintSelectors()
        }
    }

    private fun closeMenu() = selectorMenu.close()

    private fun cdRate(multiplier: Int): String {
        val bps = 176400 * multiplier
        if (bps < 1000000) return Math.round(bps / 1000f).toString() + " KB/s"
        return String.format(java.util.Locale.US, "%.2f MB/s", bps / 1000000f)
    }
}
