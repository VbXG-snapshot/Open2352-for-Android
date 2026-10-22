package org.open2352.player.ui

import android.content.Context
import android.content.res.Configuration
import android.graphics.Color

/** 主题工具：亮/暗/跟随系统的读取与切换、主题槽位取色。 */
class ThemeUtils private constructor() {
    companion object {
        const val MODE_AUTO = "auto"
        const val MODE_LIGHT = "light"
        const val MODE_DARK = "dark"

        const val PREFS = "open2352"
        const val KEY_THEME = "theme_mode"

        @JvmStatic
        fun loadMode(ctx: Context): String {
            val stored = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .getString(KEY_THEME, MODE_AUTO)
            return when (stored) {
                MODE_LIGHT, MODE_DARK -> stored
                else -> MODE_AUTO
            }
        }

        @JvmStatic
        fun saveMode(ctx: Context, mode: String?) {
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
                .edit().putString(KEY_THEME, mode).apply()
        }

        /** 解析后的实际外观：true=亮色。 */
        @JvmStatic
        fun isLight(ctx: Context, mode: String?): Boolean {
            if (MODE_LIGHT == mode) {
                return true
            }
            if (MODE_DARK == mode) {
                return false
            }
            val ui = ctx.resources.configuration.uiMode
            return (ui and Configuration.UI_MODE_NIGHT_MASK) != Configuration.UI_MODE_NIGHT_YES
        }

        /** 解析 ?attr/ 槽位颜色。 */
        @JvmStatic
        fun themeColor(ctx: Context, attr: Int): Int {
            val styled = ctx.theme.obtainStyledAttributes(intArrayOf(attr))
            try {
                return styled.getColor(0, Color.MAGENTA)
            } finally {
                styled.recycle()
            }
        }

        @JvmStatic
        fun dp(ctx: Context, dp: Float): Int {
            return Math.round(dp * ctx.resources.displayMetrics.density)
        }
    }
}
