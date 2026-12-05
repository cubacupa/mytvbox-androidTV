package com.cubacupa.mytvbox

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** 一条点播收藏 / 播放记录：站点 key + 完整 Vod，重开详情不用重新请求接口。 */
data class VodMark(
    val siteKey: String,
    val siteName: String,
    val vod: Vod,
    val at: Long = 0L,
    /** 详情页写历史时带上「集名 · 线路名」，记录页直接显示 */
    val remarks: String = "",
    /** 写入时这份记录用的接口名，换源后提示里能看出该回哪个接口 */
    val configName: String = "",
) {
    val id: String get() = "$siteKey\u0000${vod.id}"
}

/**
 * 点播的收藏与播放记录。两份独立清单，各自 newest first。
 * 收藏按「站点 key + 片 id」去重；历史每次播放把旧的挪到最前。
 * 家长锁隐藏的记录仍留在清单里，只在页面上过滤，清空时一起清掉。
 */
object VodMarkStore {

    private const val PREF = "tvbox_vod_marks"
    private const val KEY_FAV = "fav"
    private const val KEY_HISTORY = "history"
    private const val FAV_MAX = 300
    private const val HISTORY_MAX = 150

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    fun favs(ctx: Context): List<VodMark> = read(ctx, KEY_FAV)

    fun history(ctx: Context): List<VodMark> = read(ctx, KEY_HISTORY)

    fun isFav(ctx: Context, mark: VodMark): Boolean = favs(ctx).any { it.id == mark.id }

    /** 返回操作后是否已收藏 */
    fun toggleFav(ctx: Context, mark: VodMark): Boolean {
        val list = favs(ctx).toMutableList()
        val on = list.none { it.id == mark.id }
        if (on) {
            list.add(0, mark.withConfig(ctx))
            while (list.size > FAV_MAX) list.removeAt(list.size - 1)
        } else {
            list.removeAll { it.id == mark.id }
        }
        write(ctx, KEY_FAV, list)
        return on
    }

    fun removeFav(ctx: Context, mark: VodMark) {
        write(ctx, KEY_FAV, favs(ctx).filterNot { it.id == mark.id })
    }

    fun addHistory(ctx: Context, mark: VodMark) {
        val list = history(ctx).filterNot { it.id == mark.id }.toMutableList()
        list.add(0, mark.withConfig(ctx))
        while (list.size > HISTORY_MAX) list.removeAt(list.size - 1)
        write(ctx, KEY_HISTORY, list)
    }

    /** 写入时记下当前接口名；旧记录本来就没有，读到空就维持空 */
    private fun VodMark.withConfig(ctx: Context): VodMark = copy(
        at = System.currentTimeMillis(),
        configName = configName.ifBlank { ConfigRepository.getConfigName(ctx) },
    )

    /**
     * 详情页两个静默补丁：升级前的历史没有分类名 / 海报换成新图床成了死链。
     * 点开一次就地补上，不改时间也不挪位置，家长锁才能按分类名精确判断。
     */
    fun patchHistory(ctx: Context, siteKey: String, vodId: String, typeName: String, pic: String) {
        val list = history(ctx)
        var changed = false
        val patched = list.map { m ->
            if (m.siteKey != siteKey || m.vod.id != vodId) return@map m
            val v = m.vod
            val nt = if (v.type.isBlank() && typeName.isNotBlank()) v.copy(type = typeName) else v
            val np = if (nt.pic.isBlank() && pic.isNotBlank()) nt.copy(pic = pic) else nt
            if (np !== v) changed = true
            if (np === v) m else m.copy(vod = np)
        }
        if (changed) write(ctx, KEY_HISTORY, patched)
    }

    fun clearFavs(ctx: Context) = write(ctx, KEY_FAV, emptyList())

    fun clearHistory(ctx: Context) = write(ctx, KEY_HISTORY, emptyList())

    private fun read(ctx: Context, key: String): List<VodMark> {
        val raw = prefs(ctx).getString(key, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i -> parse(arr.optJSONObject(i) ?: return@mapNotNull null) }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun write(ctx: Context, key: String, list: List<VodMark>) {
        val arr = JSONArray()
        list.forEach { arr.put(json(it)) }
        prefs(ctx).edit().putString(key, arr.toString()).apply()
    }

    private fun json(m: VodMark): JSONObject {
        val v = m.vod
        val lines = JSONArray()
        v.lines.forEach { l ->
            lines.put(
                JSONObject()
                    .put("flag", l.flag)
                    .put("urls", JSONArray(l.urls))
                    .put("names", JSONArray(l.names)),
            )
        }
        return JSONObject()
            .put("siteKey", m.siteKey)
            .put("siteName", m.siteName)
            .put("at", m.at)
            .put("remarks", m.remarks)
            .put("configName", m.configName)
            .put(
                "vod",
                JSONObject()
                    .put("id", v.id)
                    .put("tid", v.tid)
                    .put("name", v.name)
                    .put("pic", v.pic)
                    .put("remark", v.remark)
                    .put("type", v.type)
                    .put("year", v.year)
                    .put("director", v.director)
                    .put("actor", v.actor)
                    .put("descr", v.descr)
                    .put("doubanId", v.doubanId)
                    .put("doubanScore", v.doubanScore)
                    .put("lines", lines),
            )
    }

    private fun parse(o: JSONObject): VodMark? {
        val siteKey = o.optString("siteKey")
        val vo = o.optJSONObject("vod") ?: return null
        val id = vo.optString("id")
        if (siteKey.isBlank() && id.isBlank()) return null
        val lines = mutableListOf<PlayLine>()
        vo.optJSONArray("lines")?.let { arr ->
            for (i in 0 until arr.length()) {
                val l = arr.optJSONObject(i) ?: continue
                lines += PlayLine(
                    flag = l.optString("flag"),
                    urls = l.optJSONArray("urls")?.let { a -> (0 until a.length()).map { a.optString(it) } }
                        ?: emptyList(),
                    names = l.optJSONArray("names")?.let { a -> (0 until a.length()).map { a.optString(it) } }
                        ?: emptyList(),
                )
            }
        }
        return VodMark(
            siteKey = siteKey,
            siteName = o.optString("siteName"),
            at = o.optLong("at"),
            remarks = o.optString("remarks"),
            configName = o.optString("configName"),
            vod = Vod(
                id = id,
                tid = vo.optString("tid"),
                name = vo.optString("name"),
                pic = vo.optString("pic"),
                remark = vo.optString("remark"),
                type = vo.optString("type"),
                year = vo.optString("year"),
                director = vo.optString("director"),
                actor = vo.optString("actor"),
                descr = vo.optString("descr"),
                doubanId = vo.optString("doubanId"),
                doubanScore = vo.optString("doubanScore"),
                lines = lines,
            ),
        )
    }
}
