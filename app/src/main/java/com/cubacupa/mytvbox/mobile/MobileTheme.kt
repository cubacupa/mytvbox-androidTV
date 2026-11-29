package com.cubacupa.mytvbox.mobile

import android.content.Context
import android.content.res.Configuration
import androidx.appcompat.app.AppCompatDelegate

/**
 * 手机端主题：浅色 / 深色 / 跟随系统。
 *
 * 两套配色是同一组资源名 m_*：浅色在 values/colors.xml，深色在 values-night/colors.xml。
 * 所以这里只切 AppCompat 的 night mode，界面代码一行都不用改 —— 颜色在重建时自动换成另一套。
 */
object MobileTheme {

    const val LIGHT = "light"
    const val DARK = "dark"
    const val SYSTEM = "system"

    private const val PREFS = "tvbox_ui"
    private const val KEY = "mobile_theme"

    /** 存的是用户选的那一档，不是当前实际明暗 */
    fun mode(ctx: Context): String =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, SYSTEM) ?: SYSTEM

    fun setMode(ctx: Context, mode: String) {
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, mode).apply()
        apply(ctx)
    }

    /** 进程启动时调一次，之后改设置时再调 */
    fun apply(ctx: Context) {
        AppCompatDelegate.setDefaultNightMode(
            when (mode(ctx)) {
                LIGHT -> AppCompatDelegate.MODE_NIGHT_NO
                DARK -> AppCompatDelegate.MODE_NIGHT_YES
                else -> AppCompatDelegate.MODE_NIGHT_FOLLOW_SYSTEM
            },
        )
    }

    /** 当前页面实际渲染出来的是不是深色 */
    fun isDark(ctx: Context): Boolean =
        (ctx.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
            Configuration.UI_MODE_NIGHT_YES
}
