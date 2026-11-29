package com.cubacupa.mytvbox

import android.content.Context

/**
 * 点播页排序：最新 / 评分 × 升降序。存 SharedPreferences，下次进页沿用。
 * 有评分的永远排前，同分和没分的保持站点原序——否则榜单会被豆瓣缺分的片冲乱。
 */
object VodSort {
    private const val PREF = "tvbox_vod_sort"
    private const val MODE = "mode"
    private const val ASC = "asc"

    const val LATEST = 0
    const val RATING = 1

    fun mode(ctx: Context): Int = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getInt(MODE, LATEST)

    fun asc(ctx: Context): Boolean = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getBoolean(ASC, false)

    fun set(ctx: Context, mode: Int, asc: Boolean) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putInt(MODE, mode).putBoolean(ASC, asc).apply()
    }

    fun label(ctx: Context): String =
        (if (mode(ctx) == RATING) "评分" else "最新") + if (asc(ctx)) " ↑" else " ↓"

    /** 点一下在 4 个状态间循环，返回新的 label */
    fun next(ctx: Context): String {
        val m = mode(ctx)
        val a = asc(ctx)
        val (nm, na) = when {
            m == LATEST && !a -> LATEST to true
            m == LATEST -> RATING to false
            m == RATING && !a -> RATING to true
            else -> LATEST to false
        }
        set(ctx, nm, na)
        return label(ctx)
    }

    /** 按当前模式排序；asc 时整批倒序，但评分模式始终保持「有分在前」 */
    fun apply(ctx: Context, list: List<Vod>): List<Vod> {
        if (mode(ctx) == LATEST) {
            // 必须返回新列表：asReversed() 是原 list 的视图，reorder() 里
            // setItems(items) 会先 items.clear()，把视图一起清空导致列表变空
            return if (asc(ctx)) list.reversed() else list.toList()
        }
        val rated = list.filter { DoubanStore.scoreOf(it).isNotBlank() }
        val plain = list.filter { DoubanStore.scoreOf(it).isBlank() }
        val sorted = rated.mapIndexed { i, v -> i to v }.sortedWith { a, b ->
            val sa = DoubanStore.scoreOf(a.second).toDoubleOrNull() ?: 0.0
            val sb = DoubanStore.scoreOf(b.second).toDoubleOrNull() ?: 0.0
            val c = if (asc(ctx)) sa.compareTo(sb) else sb.compareTo(sa)
            if (c != 0) c else a.first.compareTo(b.first)
        }.map { it.second }
        return sorted + plain
    }
}
