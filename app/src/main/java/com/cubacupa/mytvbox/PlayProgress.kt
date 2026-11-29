package com.cubacupa.mytvbox

import android.content.Context
import org.json.JSONObject

/**
 * 点播观看进度。progId 由站点 key、片 id、线路名、集名四段拼成，
 * 段之间用不可见分隔符隔开——名字里带下划线也不会把集名截错。
 *
 * 详情页按集名合并观看状态（忽略线路名，取最新时间戳），
 * 播放页起播读续播点、切集和退出前落盘。
 */
object PlayProgress {
    private const val PREF = "tvbox_play_progress"
    private const val KEY = "items"
    private const val D = "\u0001"
    private val lock = Any()

    data class Entry(val pos: Long = 0L, val dur: Long = 0L, val at: Long = 0L)

    fun makeId(siteKey: String, vodId: String, line: String, ep: String): String =
        listOf(siteKey, vodId, line, ep).joinToString(D)

    fun base(siteKey: String, vodId: String, line: String): String =
        listOf(siteKey, vodId, line, "").joinToString(D)

    fun epOf(id: String): String = id.substringAfterLast(D, "")

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    private fun read(ctx: Context): MutableMap<String, Entry> {
        val raw = prefs(ctx).getString(KEY, "").orEmpty()
        if (raw.isBlank()) return HashMap()
        val out = HashMap<String, Entry>()
        try {
            val o = JSONObject(raw)
            for (k in o.keys()) {
                val v = o.optJSONObject(k) ?: continue
                out[k] = Entry(v.optLong("pos"), v.optLong("dur"), v.optLong("at"))
            }
        } catch (_: Throwable) {
        }
        return out
    }

    private fun write(ctx: Context, map: Map<String, Entry>) {
        val o = JSONObject()
        map.forEach { (k, e) ->
            o.put(k, JSONObject().put("pos", e.pos).put("dur", e.dur).put("at", e.at))
        }
        prefs(ctx).edit().putString(KEY, o.toString()).apply()
    }

    fun get(ctx: Context, id: String): Long = synchronized(lock) { read(ctx)[id]?.pos ?: 0L }

    fun duration(ctx: Context, id: String): Long = synchronized(lock) { read(ctx)[id]?.dur ?: 0L }

    /** 只记一笔看过，不改进度；详情页据此把这一集标暗 */
    fun mark(ctx: Context, id: String) = synchronized(lock) {
        val m = read(ctx)
        val old = m[id]
        m[id] = Entry(old?.pos ?: 0L, old?.dur ?: 0L, System.currentTimeMillis())
        write(ctx, m)
    }

    fun save(ctx: Context, id: String, pos: Long, dur: Long) = synchronized(lock) {
        if (id.isBlank()) return@synchronized
        val m = read(ctx)
        m[id] = Entry(pos.coerceAtLeast(0), dur.coerceAtLeast(0), System.currentTimeMillis())
        write(ctx, m)
    }

    /** 集名 -> 最近一次看的时间。线路名被忽略，同集名跨线路合并取最大值 */
    fun watchedEps(ctx: Context, siteKey: String, vodId: String): Map<String, Long> {
        val prefix = siteKey + D + vodId + D
        val out = HashMap<String, Long>()
        synchronized(lock) {
            read(ctx).forEach { (id, e) ->
                if (!id.startsWith(prefix)) return@forEach
                val ep = epOf(id)
                if (ep.isBlank()) return@forEach
                if (e.at > (out[ep] ?: 0L)) out[ep] = e.at
            }
        }
        return out
    }

    /** 最近看的一条完整 progId，供详情页从播放页回来后校正历史集名 */
    fun latest(ctx: Context, siteKey: String, vodId: String): Pair<String, Long>? {
        val prefix = siteKey + D + vodId + D
        var best: Pair<String, Long>? = null
        synchronized(lock) {
            read(ctx).forEach { (id, e) ->
                if (!id.startsWith(prefix) || epOf(id).isBlank()) return@forEach
                if (best == null || e.at > best!!.second) best = id to e.at
            }
        }
        return best
    }
}
