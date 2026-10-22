package org.open2352.player.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Typeface
import android.text.TextUtils
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.PathInterpolator
import android.widget.BaseAdapter
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.TextView
import org.open2352.player.R
import java.util.Locale

/** Track row adapter; ripping reveals selection and progress slots. */
open class TrackAdapter(ctx: Context, private val rows: List<Row?>?, private val listener: Listener?) : BaseAdapter() {
    open class Row {
        @JvmField var title: String? = ""
        @JvmField var seconds: Long = 0
        @JvmField var pick = false
        @JvmField var savedCodec: String? = null
        @JvmField var frac = -1f
    }
    interface Listener {
        fun onRow(index: Int)
        fun onPick(index: Int)
        fun onEdit(index: Int, anchor: View?)
    }
    private val inflater = LayoutInflater.from(ctx)
    private val cFg = ThemeUtils.themeColor(ctx, R.attr.cFg)
    private val cMuted = ThemeUtils.themeColor(ctx, R.attr.cMuted)
    private val cName = ThemeUtils.themeColor(ctx, R.attr.cName)
    private val cAmber = ctx.resources.getColor(R.color.c_amber)
    private val currentBg = ctx.resources.getDrawable(R.drawable.bg_track_current)
    private val ripIndentPx = ThemeUtils.dp(ctx, 16f)
    private var ripMode = false
    private var ripReveal = 0f
    private var revealAnimator: ValueAnimator? = null
    private var playing = false
    private var currentIndex = -1
    private var playColor = ctx.resources.getColor(R.color.c_play_default)
    private var checkInk = ctx.resources.getColor(R.color.c_check_ink_default)
    private var editsEnabled = true
    open fun setPlaying(playing: Boolean) { this.playing = playing }
    open fun setPlayColors(play: Int, ink: Int) {
        playColor = play
        checkInk = ink
    }
    open fun setRipMode(on: Boolean) {
        if (ripMode == on) return
        ripMode = on
        revealAnimator?.cancel()
        revealAnimator = ValueAnimator.ofFloat(ripReveal, if (on) 1f else 0f)
        revealAnimator!!.duration = 420
        revealAnimator!!.interpolator = PathInterpolator(0.2f, 0f, 0f, 1f)
        revealAnimator!!.addUpdateListener { animation ->
            ripReveal = animation.animatedValue as Float
            notifyDataSetChanged()
        }
        revealAnimator!!.start()
    }
    /** Restore rip rows at full reveal without replaying the expansion animation. */
    open fun setRipModeImmediately(on: Boolean) {
        revealAnimator?.cancel()
        revealAnimator = null
        ripMode = on
        ripReveal = if (on) 1f else 0f
        notifyDataSetChanged()
    }
    open fun isRipMode(): Boolean = ripMode
    open fun setCurrentIndex(index: Int) { currentIndex = index }
    open fun setEditsEnabled(on: Boolean) { editsEnabled = on }
    override fun getCount(): Int = rows!!.size
    override fun getItem(position: Int): Any? = rows!![position]
    override fun getItemId(position: Int): Long = position.toLong()
    override fun getView(position: Int, convert: View?, parent: ViewGroup?): View {
        val v = convert ?: inflater.inflate(R.layout.item_track, parent, false)
        val row = rows!![position]!!
        val idx = v.findViewById<TextView>(R.id.track_idx)
        val name = v.findViewById<TextView>(R.id.track_name)
        val dur = v.findViewById<TextView>(R.id.track_dur)
        val content = v.findViewById<View>(R.id.row_content)
        val edit = v.findViewById<FrameLayout>(R.id.track_edit)
        val pick = v.findViewById<FrameLayout>(R.id.track_pick)
        val box = v.findViewById<FrameLayout>(R.id.track_box)
        val check = v.findViewById<ImageView>(R.id.track_check)
        val barWrap = v.findViewById<View>(R.id.track_bar_wrap)
        val bar = v.findViewById<BarView>(R.id.track_bar)
        idx.text = pad2(position + 1)
        idx.setPadding(Math.round(ripReveal * ripIndentPx), 0, 0, 0)
        val marquee = name as MarqueeTextView
        val rebound = name.tag !== row
        if (rebound) marquee.setPlaybackAllowsScroll(false)
        name.tag = row
        if (rebound || !TextUtils.equals(name.text, row.title)) name.text = row.title
        val current = !ripMode && position == currentIndex
        content.background = if (current) currentBg else null
        name.setTextColor(if (current) cFg else cName)
        Fonts.applyMixed(name, if (current) 700 else 400, false)
        Fonts.apply(idx, Fonts.sans(400))
        marquee.setPlaybackAllowsScroll(current && playing)
        idx.setTextColor(if (current) cFg else cMuted)
        if (row.frac >= 0f) {
            // Zero means no accepted output progress yet, not proof of a write.
            dur.setText(if (row.frac == 0f) R.string.desc_reading else R.string.rip_writing)
            dur.setTextColor(playColor)
        } else {
            dur.text = formatSeconds(row.seconds)
            dur.setTextColor(cMuted)
        }
        Fonts.applyMixed(dur, 400, false)
        if (android.os.Build.VERSION.SDK_INT < 24) {
            name.setTypeface(null, if (current) Typeface.BOLD else Typeface.NORMAL)
        }
        pick.visibility = if (ripReveal > 0f) View.VISIBLE else View.GONE
        pick.alpha = ripReveal
        pick.isEnabled = ripMode
        pick.importantForAccessibility = if (ripMode) View.IMPORTANT_FOR_ACCESSIBILITY_YES
            else View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
        pick.contentDescription = v.context.getString(R.string.desc_pick_track_fmt, position + 1, row.title.orEmpty())
        pick.accessibilityDelegate = object : View.AccessibilityDelegate() {
            override fun onInitializeAccessibilityNodeInfo(host: View, info: android.view.accessibility.AccessibilityNodeInfo) {
                super.onInitializeAccessibilityNodeInfo(host, info)
                info.className = "android.widget.CheckBox"
                info.isCheckable = true
                info.isChecked = row.pick
            }
        }
        edit.contentDescription = v.context.getString(R.string.desc_edit_track_fmt, position + 1, row.title.orEmpty())
        box.setBackgroundResource(if (row.pick) R.drawable.box_checked else R.drawable.box_outline)
        val boxBg = box.background
        if (row.pick && boxBg != null) boxBg.mutate().setTint(playColor)
        check.visibility = if (row.pick) View.VISIBLE else View.GONE
        check.setColorFilter(checkInk)
        barWrap.visibility = if (ripReveal > 0f) View.VISIBLE else View.GONE
        val barParams = barWrap.layoutParams
        barParams.height = Math.round(ripReveal * ThemeUtils.dp(v.context, 14f))
        barWrap.layoutParams = barParams
        barWrap.alpha = ripReveal
        bar.setFillColor(playColor)
        bar.setFraction(if (row.frac >= 0f) row.frac else if (row.savedCodec != null) 1f else 0f)
        content.setOnClickListener { listener!!.onRow(position) }
        pick.setOnClickListener { listener!!.onPick(position) }
        edit.isEnabled = editsEnabled
        edit.alpha = if (editsEnabled) 1f else 0.38f
        edit.setOnClickListener { view -> if (editsEnabled) listener!!.onEdit(position, view) }
        return v
    }
    companion object {
        @JvmStatic fun pad2(n: Int): String = if (n < 10) "0$n" else n.toString()
        @JvmStatic fun formatSeconds(sec: Long): String {
            val seconds = if (sec < 0) 0L else sec
            return String.format(Locale.US, "%d:%02d", seconds / 60, seconds % 60)
        }
    }
}
