package org.open2352.player.ui.appearance

import android.app.AlertDialog
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.NinePatchDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.CompoundButton
import android.widget.TextView
import org.open2352.player.R
import org.open2352.player.ui.ThemeUtils

private const val ENABLED = android.R.attr.state_enabled
private const val CHECKED = android.R.attr.state_checked
private const val FOCUSED = android.R.attr.state_focused

/** Keep the original disabled color, including when the accent changes while saving. */
internal fun TextView.setActionAccent(accent: Int) {
    val disabled = textColors.getColorForState(intArrayOf(), textColors.defaultColor)
    setTextColor(ColorStateList(arrayOf(intArrayOf(-ENABLED), intArrayOf()), intArrayOf(disabled, accent)))
}

/** API 21 GradientDrawable ignores tint; mutate only this copy of the XML shape. */
internal fun View.setCheckedFill(accent: Int) {
    setBackgroundResource(R.drawable.box_checked)
    (background.mutate() as GradientDrawable).setColor(accent)
}

/** Material checkboxes can carry their native tint on the drawable, not the view. */
internal fun CheckBox.setCheckedAccent(accent: Int) {
    val attrs = context.obtainStyledAttributes(R.styleable.CheckBoxAccent)
    val normal: Int
    val disabled: Int
    val disabledChecked: Int
    try {
        val colors = requireNotNull(attrs.getColorStateList(R.styleable.CheckBoxAccent_android_colorControlNormal))
        normal = colors.getColorForState(intArrayOf(ENABLED), colors.defaultColor)
        if (Build.VERSION.SDK_INT < 23) {
            // Lollipop's disabled bitmaps already apply disabledAlpha, including the checked one.
            disabled = colors.getColorForState(intArrayOf(), normal)
            disabledChecked = ThemeUtils.themeColor(context, android.R.attr.colorControlActivated)
        } else {
            val alpha = Math.round(Color.alpha(normal) * attrs.getFloat(R.styleable.CheckBoxAccent_android_disabledAlpha, 1f))
            disabled = (normal and 0x00ffffff) or (alpha shl 24)
            disabledChecked = disabled
        }
    } finally { attrs.recycle() }
    val original = buttonTintList
    buttonTintList = ColorStateList(
        arrayOf(intArrayOf(ENABLED, CHECKED), intArrayOf(-ENABLED, CHECKED), intArrayOf(-ENABLED), intArrayOf()),
        intArrayOf(accent,
            original?.getColorForState(intArrayOf(CHECKED), disabledChecked) ?: disabledChecked,
            original?.getColorForState(intArrayOf(), disabled) ?: disabled,
            original?.getColorForState(intArrayOf(ENABLED), normal) ?: normal)
    )
}

/** Only the focused shape in field_bg changes; leave its insets and the idle item intact. */
internal fun View.setFieldAccent(accent: Int) {
    val selector = background.mutate() as StateListDrawable
    val original = selector.state
    selector.state = intArrayOf(ENABLED, FOCUSED)
    val layers = selector.current as LayerDrawable
    (layers.getDrawable(0) as GradientDrawable).setStroke(2, accent)
    selector.state = original
}

/** Android 5.0 halves the focus ripple's alpha. Paint the same native mask beneath it. */
private class InputLine(val focused: NinePatchDrawable) : StateListDrawable()

private fun RippleDrawable.setInputLine(view: View, accent: Int) {
    if (numberOfLayers != 2 || getId(1) != android.R.id.mask) return
    val content = getDrawable(0)
    val line = content as? InputLine ?: run {
        val mask = getDrawable(1).constantState?.newDrawable(view.resources)?.mutate() as? NinePatchDrawable ?: return
        mask.paint.alpha = 255
        val selector = InputLine(mask)
        // Detach the original content before giving its callback to the new selector.
        if (!setDrawableByLayerId(getId(0), selector)) return
        selector.addState(intArrayOf(ENABLED, FOCUSED), mask)
        selector.addState(intArrayOf(), content)
        selector.state = state
        selector
    }
    line.focused.setTint(accent)
}

/** EditText uses a separate focus ripple on Android 5.0 and a state-selected nine-patch later. */
internal fun View.setInputAccent(accent: Int) {
    val bg = background?.mutate() ?: return
    val layer = (bg as? InsetDrawable)?.drawable ?: bg
    val original = layer.state
    when (layer) {
        is RippleDrawable -> {
            if (Build.VERSION.SDK_INT == 21) layer.setInputLine(this, accent)
            layer.setColor(ColorStateList.valueOf(accent))
            // API 21 snapshots the color on entry. Refresh that snapshot without moving focus.
            if (ENABLED in original && (FOCUSED in original || android.R.attr.state_pressed in original)) {
                layer.state = intArrayOf(ENABLED)
                layer.state = original
                layer.jumpToCurrentState()
            }
        }
        is StateListDrawable -> {
            layer.state = intArrayOf(ENABLED, FOCUSED)
            layer.current.mutate().setTint(accent)
            layer.state = original
        }
    }
}

/** After show(), includes the custom verification report action as well as the button bar. */
internal fun AlertDialog.setButtonAccent(accent: Int) {
    fun visit(view: View) {
        if (view is Button && view !is CompoundButton) view.setActionAccent(accent)
        if (view is ViewGroup) for (i in 0 until view.childCount) visit(view.getChildAt(i))
    }
    if (isShowing) window?.decorView?.let(::visit)
}
