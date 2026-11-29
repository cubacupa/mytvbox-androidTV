package com.cubacupa.mytvbox

import android.content.Context
import org.json.JSONArray

/**
 * 搜索历史：纯字符串数组，最多 20 条、最近用的在最前、去重。
 * 读盘容错——不是数组 / 有空串 / 有重复 / JSON 坏了都跳过，不崩。
 * 失败和零结果也算一次搜索，照样写进去。
 */
object SearchHistory {

    private const val PREF = "tvbox_search_history"
    private const val KEY = "words"
    private const val MAX = 20

    fun load(ctx: Context): List<String> = try {
        val raw = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
            .getString(KEY, "").orEmpty()
        if (raw.isBlank()) emptyList()
        else {
            val arr = JSONArray(raw)
            val seen = HashSet<String>()
            val out = ArrayList<String>(MAX)
            for (i in 0 until arr.length()) {
                val w = runCatching { arr.getString(i) }.getOrNull()?.trim().orEmpty()
                if (w.isEmpty() || !seen.add(w)) continue
                out += w
                if (out.size == MAX) break
            }
            out
        }
    } catch (_: Throwable) {
        emptyList()
    }

    /** 返回写入后的最新列表，调用方拿它直接重绘历史栏 */
    fun add(ctx: Context, word: String): List<String> {
        val w = word.trim()
        if (w.isEmpty()) return load(ctx)
        val next = (listOf(w) + load(ctx).filter { it != w }).distinct().take(MAX)
        save(ctx, next)
        return next
    }

    fun clear(ctx: Context) = save(ctx, emptyList())

    private fun save(ctx: Context, words: List<String>) {
        val arr = JSONArray()
        words.forEach { arr.put(it) }
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString(KEY, arr.toString()).apply()
    }
}
