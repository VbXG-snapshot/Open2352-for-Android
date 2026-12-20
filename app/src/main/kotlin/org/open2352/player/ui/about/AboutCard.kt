package org.open2352.player.ui.about

import android.content.Context
import android.os.Handler
import android.view.View
import android.widget.ScrollView
import android.widget.TextView
import org.open2352.player.R
import org.open2352.player.ui.ThemeUtils
import org.open2352.player.ui.appearance.setActionAccent
import org.open2352.player.ui.appearance.setFieldAccent
import org.open2352.player.ui.overlay.CardHost
import java.io.ByteArrayOutputStream

/** Owns settings, the existing About pages, and the opening-time dismissal guard. */
class AboutCard(
    private val context: Context,
    private val host: CardHost,
    private val scrim: View,
    private val card: View,
    private val handler: Handler,
    private val blocked: () -> Boolean,
    wordmark: () -> CharSequence
) {
    private val origin = IntArray(2)
    private val back: TextView = card.findViewById(R.id.about_back)
    private val revoke: TextView = card.findViewById(R.id.settings_revoke_ctdb)
    private var page = "home"
    private var openedAt = 0L
    private var pendingRestore: android.os.Bundle? = null
    private var restoreAnchor: View? = null
    private var accent = ThemeUtils.themeColor(context, android.R.attr.colorAccent)
    private var themeMenu: org.open2352.player.ui.overlay.SelectorMenu? = null

    init {
        org.open2352.player.ui.Fonts.bindTree(card) {
            when (it.id) {
                R.id.about_name -> null // The wordmark owns its two distinct font families.
                R.id.about_detail_title -> 500
                else -> 400
            }
        }
        card.findViewById<TextView>(R.id.about_name).text = wordmark()
        val buttons = intArrayOf(
            R.id.about_btn_license,
            R.id.about_btn_source,
            R.id.about_btn_privacy,
            R.id.about_btn_third,
            R.id.about_btn_maintainer
        )
        val pages = arrayOf("license", "source", "privacy", "third", "maintainer")
        for (i in buttons.indices) {
            val target = pages[i]
            card.findViewById<View>(buttons[i]).setOnClickListener { paintPage(target) }
        }
        back.setOnClickListener { handleBack() }
        scrim.setOnClickListener {
            if (themeMenu?.visible == true) themeMenu?.close()
            else if (!isWithinOpeningGuard()) close()
        }
        card.isClickable = true
    }

    fun setAccent(color: Int) {
        accent = color
        back.setActionAccent(color)
        revoke.setActionAccent(color)
        card.findViewById<TextView>(R.id.settings_verification_history).setActionAccent(color)
        card.findViewById<View>(R.id.settings_theme).setFieldAccent(color)
        card.findViewById<TextView>(R.id.about_detail_body).setLinkTextColor(color)
        themeMenu?.refreshAccent()
    }

    internal fun showCtdbRevocation(available: Boolean, pending: Boolean, onRevoke: () -> Unit) {
        revoke.visibility = if (available || pending) View.VISIBLE else View.GONE
        revoke.isEnabled = available && !pending
        revoke.setText(if (pending) R.string.settings_revoking_ctdb else R.string.settings_revoke_ctdb)
        revoke.setOnClickListener { if (it.isEnabled) onRevoke() }
    }

    fun bindSettings(button: View, onVerificationHistory: () -> Unit = {}, onThemeSelected: (String) -> Unit) {
        button.setOnClickListener { open(it) }
        card.findViewById<View>(R.id.settings_verification_history).setOnClickListener { onVerificationHistory() }
        val modes = listOf(ThemeUtils.MODE_LIGHT, ThemeUtils.MODE_DARK, ThemeUtils.MODE_AUTO)
        val labels = listOf(R.string.toast_theme_light, R.string.toast_theme_dark, R.string.toast_theme_auto)
            .map(context::getString)
        val selector = card.findViewById<View>(R.id.settings_theme)
        val label = card.findViewById<TextView>(R.id.settings_theme_label)
        val value = card.findViewById<TextView>(R.id.settings_theme_value)
        fun paint(position: Int) {
            value.text = labels[position]
            selector.contentDescription = context.getString(R.string.desc_setting_fmt, label.text, value.text)
        }
        paint(modes.indexOf(ThemeUtils.loadMode(context)))
        // Use the same root-overlay surface and padding as activity_main's RIP menu.
        val items = android.widget.LinearLayout(context).apply {
            orientation = android.widget.LinearLayout.VERTICAL
            setPadding(0, ThemeUtils.dp(context, 8f), 0, ThemeUtils.dp(context, 8f))
        }
        val menu = ScrollView(context).apply {
            tag = "settings-theme-menu"
            setBackgroundResource(R.drawable.bg_card)
            elevation = ThemeUtils.dp(context, 8f).toFloat()
            isVerticalScrollBarEnabled = true
            visibility = View.GONE
            addView(items, android.widget.FrameLayout.LayoutParams(-1, -2))
        }
        (scrim.parent as android.view.ViewGroup).addView(menu, android.widget.FrameLayout.LayoutParams(-2, -2))
        val controller = org.open2352.player.ui.overlay.SelectorMenu(
            context, host, card, menu, items, { accent },
            { card.findViewById<View>(R.id.about_btn_license).parent as View }
        ) { key -> label.setTextColor(if (key != null) accent else ThemeUtils.themeColor(context, R.attr.cMuted)) }
        themeMenu = controller
        selector.setOnClickListener {
            controller.open("theme", selector, labels.mapIndexed { index, text ->
                org.open2352.player.ui.overlay.SelectorMenu.Item().apply {
                    this.label = text
                    this.value = index
                    on = modes[index] == ThemeUtils.loadMode(context)
                }
            }) { item ->
                paint(item.value)
                val mode = modes[item.value]
                if (mode != ThemeUtils.loadMode(context)) {
                    // The outgoing window must not retain a dropdown over its Settings snapshot.
                    controller.reset()
                    onThemeSelected(mode)
                }
            }
        }
    }

    fun saveState(): android.os.Bundle? {
        if (scrim.visibility != View.VISIBLE) return null
        return pendingRestore ?: android.os.Bundle().apply {
            putString("page", page)
            putInt("scroll", card.findViewById<ScrollView>(R.id.about_detail).scrollY)
        }
    }

    /** Recreate the already-visible page, without treating it as a new click. */
    fun restore(state: android.os.Bundle, anchor: View) {
        pendingRestore = state
        restoreAnchor = anchor
        paintPage(state.getString("page", "home"))
        scrim.visibility = View.VISIBLE
        scrim.alpha = 1f
        card.visibility = View.VISIBLE
    }

    /** Runs in the existing first-frame gate after adaptive pane layout is known. */
    fun prepareRestoredFrame(): Boolean {
        val state = pendingRestore ?: return true
        val anchor = restoreAnchor ?: return false
        if (host.height <= 0 || anchor.width <= 0) return false
        sizeCard(anchor)
        host.restoreOverlay(scrim, card, anchor, origin)
        card.findViewById<ScrollView>(R.id.about_detail).scrollTo(0, state.getInt("scroll"))
        pendingRestore = null
        restoreAnchor = null
        return true
    }

    private fun sizeCard(anchor: View?) {
        val height = Math.round(
            Math.min(ThemeUtils.dp(context, 640f), host.paneHeight(anchor) - ThemeUtils.dp(context, 48f)) * (2f / 3f)
        ).coerceAtLeast(1)
        val lp = card.layoutParams
        lp.height = height
        card.layoutParams = lp
    }

    /** Ignore dismissal during the opening animation. */
    private fun isWithinOpeningGuard(): Boolean = System.currentTimeMillis() - openedAt < 450

    fun open(anchor: View?) {
        if (blocked()) return
        pendingRestore = null
        restoreAnchor = null
        paintPage("home")
        sizeCard(anchor)
        openedAt = System.currentTimeMillis()
        host.show(scrim, card, anchor, origin, Runnable {})
    }

    private fun paintPage(target: String) {
        themeMenu?.reset()
        page = target
        val home = target == "home"
        card.findViewById<View>(R.id.about_home).visibility = if (home) View.VISIBLE else View.GONE
        val detail = card.findViewById<ScrollView>(R.id.about_detail)
        detail.visibility = if (home) View.GONE else View.VISIBLE
        card.findViewById<View>(R.id.about_actions).visibility = if (home) View.GONE else View.VISIBLE
        if (!home) {
            val title = card.findViewById<TextView>(R.id.about_detail_title)
            val body = card.findViewById<TextView>(R.id.about_detail_body)
            val legal = card.findViewById<TextView>(R.id.about_detail_legal)
            legal.visibility = View.GONE
            body.movementMethod = null
            body.linksClickable = false
            when (target) {
                "license" -> {
                    title.setText(R.string.about_license)
                    body.setText(R.string.about_license_prose)
                    legal.text = readRawText(R.raw.apache_license)
                    legal.visibility = View.VISIBLE
                }
                "source" -> {
                    title.setText(R.string.about_source)
                    body.setText(R.string.about_source_url)
                    android.text.util.Linkify.addLinks(body, android.text.util.Linkify.WEB_URLS)
                    body.movementMethod = android.text.method.LinkMovementMethod.getInstance()
                    body.linksClickable = true
                }
                "privacy" -> {
                    title.setText(R.string.about_privacy)
                    body.setText(R.string.about_privacy_prose)
                }
                "third" -> {
                    title.setText(R.string.about_third)
                    body.setText(R.string.about_third_meta)
                    legal.text = readRawText(R.raw.third_party_licenses) + "\n\n" + readRawText(R.raw.apache_license)
                    legal.visibility = View.VISIBLE
                }
                "maintainer" -> {
                    title.setText(R.string.about_maintainer)
                    body.setText(R.string.about_maintainer_name)
                }
            }
            detail.scrollTo(0, 0)
        }
    }

    /** Use the same opening guard and page owner as the visible Back action. */
    fun handleBack(): Boolean {
        if (scrim.visibility != View.VISIBLE) return false
        if (themeMenu?.visible == true) { themeMenu?.close(); return true }
        if (!isWithinOpeningGuard()) {
            if (page != "home") paintPage("home") else close()
        }
        return true
    }

    private fun close() {
        if (scrim.visibility != View.VISIBLE) return
        themeMenu?.reset()
        host.close(scrim, card, origin, null)
    }

    /** Keep explicit close-on-success and empty text on exceptions, including the legacy leak path. */
    private fun readRawText(resourceId: Int): String {
        try {
            val input = context.resources.openRawResource(resourceId)
            val output = ByteArrayOutputStream()
            val buffer = ByteArray(4096)
            while (true) {
                val bytesRead = input.read(buffer)
                if (bytesRead <= 0) break
                output.write(buffer, 0, bytesRead)
            }
            input.close()
            return String(output.toByteArray(), charset("UTF-8"))
        } catch (e: Exception) {
            return ""
        }
    }
}
