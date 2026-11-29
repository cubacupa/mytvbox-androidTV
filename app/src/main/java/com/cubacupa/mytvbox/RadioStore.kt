package com.cubacupa.mytvbox

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 电台的本地记忆：收藏、最近播放、音量、上次听的台。
 * 全部塞进一个小 JSON 存在 SharedPreferences 里，和项目其它配置读写方式一致。
 */
object RadioStore {

    private const val PREF = "radio_mem"
    private const val KEY = "mem"
    /** 最近播放最多记这么多条 */
    private const val RECENT_MAX = 30

    private var ctx: Context? = null
    private var fav = mutableListOf<String>()
    private var recent = mutableListOf<String>()
    private var vol = 65
    private var last = ""
    private var loaded = false

    fun init(c: Context) {
        if (loaded) return
        loaded = true
        ctx = c.applicationContext
        val txt = prefs().getString(KEY, "").orEmpty()
        if (txt.isEmpty()) return
        try {
            val o = JSONObject(txt)
            fav = clean(o.optJSONArray("fav"))
            recent = clean(o.optJSONArray("recent"))
            last = o.optString("last").trim()
            vol = o.optInt("vol", 65).coerceIn(0, 100)
        } catch (_: Throwable) {
        }
    }

    private fun prefs() = ctx!!.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    private fun clean(a: JSONArray?): MutableList<String> {
        val out = mutableListOf<String>()
        if (a == null) return out
        for (i in 0 until a.length()) {
            val t = a.optString(i).trim()
            if (t.isNotEmpty() && !out.contains(t)) out.add(t)
        }
        return out
    }

    private fun save() {
        val c = ctx ?: return
        val o = JSONObject()
            .put("fav", JSONArray(fav))
            .put("recent", JSONArray(recent))
            .put("vol", vol)
            .put("last", last)
        try {
            c.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString(KEY, o.toString()).apply()
        } catch (_: Throwable) {
        }
    }

    fun favs(): List<String> = fav
    fun recents(): List<String> = recent
    fun isFav(sid: String) = fav.contains(sid)

    /** 返回操作后是否已收藏，界面直接拿去当星标状态 */
    fun toggleFav(sid: String): Boolean {
        val on = !fav.contains(sid)
        if (on) fav.add(0, sid) else fav.remove(sid)
        save()
        return on
    }

    fun markPlayed(sid: String) {
        recent.remove(sid)
        recent.add(0, sid)
        while (recent.size > RECENT_MAX) recent.removeAt(recent.size - 1)
        last = sid
        save()
    }

    fun lastSid() = last

    fun volume() = vol

    fun setVolume(v: Int) {
        vol = v.coerceIn(0, 100)
        save()
    }
}
