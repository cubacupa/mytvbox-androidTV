package com.cubacupa.mytvbox

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * 直播的本地记忆：收藏频道 + 每个频道上次真能播的线路。
 *
 * 收藏存 url（频道首选线路），显示时再回直播源里找完整频道（含全部线路和 tvg-id），
 * 这样收藏里的 BBC 也有那 7 条线路，不会只剩一条死线。
 * lastGood 让预览/播放页优先用验证过的地址，跳过源里常失效的第一条。
 */
object LiveMarkStore {

    private const val PREF = "live_mark"
    private const val KEY = "data"
    private const val FAV_MAX = 200

    private var ctx: Context? = null
    private var loaded = false
    private val favs = mutableListOf<String>()          // url 列表，最近的在前
    private val names = mutableMapOf<String, String>()   // url -> 频道名
    private val lastGood = mutableMapOf<String, String>() // 频道 key -> 能播的 url

    fun init(c: Context) {
        if (loaded) return
        loaded = true
        ctx = c.applicationContext
        val txt = prefs().getString(KEY, "").orEmpty()
        if (txt.isEmpty()) return
        try {
            val o = JSONObject(txt)
            o.optJSONArray("fav")?.let { a ->
                for (i in 0 until a.length()) {
                    val u = a.optString(i).trim()
                    if (u.isNotEmpty() && !favs.contains(u)) favs.add(u)
                }
            }
            o.optJSONObject("name")?.let { n ->
                n.keys().forEach { k -> names[k] = n.optString(k) }
            }
            o.optJSONObject("good")?.let { g ->
                g.keys().forEach { k ->
                    val v = g.optString(k)
                    // 换过源之后，旧源的本机代理地址（127.0.0.1/localhost）已经不存在了，
                    // 留着会把预览/播放钉在死链上，读盘时直接丢掉
                    if (v.isNotEmpty() && !isLocal(v)) lastGood[k] = v
                }
            }
        } catch (_: Throwable) {
        }
        // 旧版存进去的本机死地址现在清掉
        favs.removeAll { isLocal(it) }
        lastGood.values.removeAll { isLocal(it) }
    }

    private fun prefs() = ctx!!.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    private fun save() {
        val c = ctx ?: return
        try {
            val o = JSONObject()
            // 本机伪地址（旧源残留的 127.0.0.1 代理）不落盘，免得下次把预览钉在死链上
            val favOk = favs.filterNot { isLocal(it) }
            val goodOk = lastGood.filterValues { !isLocal(it) }
            val namesOk = names.filterKeys { !isLocal(it) }
            o.put("fav", JSONArray(favOk))
            o.put("name", JSONObject(namesOk as Map<String, String>))
            o.put("good", JSONObject(goodOk as Map<String, String>))
            c.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putString(KEY, o.toString()).apply()
        } catch (_: Throwable) {
        }
    }

    private fun isLocal(url: String): Boolean {
        val u = url.lowercase()
        return u.contains("127.0.0.1") || u.contains("localhost") || u.contains("0.0.0.0")
    }

    fun favUrls(): List<String> = favs.filterNot { isLocal(it) }

    fun isFav(url: String) = favs.contains(url)

    /** 返回操作后是否已收藏 */
    fun toggleFav(name: String, url: String): Boolean {
        val on = !favs.contains(url)
        if (on) {
            favs.add(0, url)
            names[url] = name
            while (favs.size > FAV_MAX) {
                val drop = favs.removeAt(favs.size - 1)
                names.remove(drop)
            }
        } else {
            favs.remove(url)
            names.remove(url)
        }
        save()
        return on
    }

    fun clearFavs() {
        favs.clear()
        names.clear()
        save()
    }

    /** 用多线路里任意一条命中收藏，都算这个频道已收藏 */
    fun isFavAny(urls: List<String>) = urls.any { favs.contains(it) }

    fun lastGood(key: String): String = lastGood[key].orEmpty()

    fun markGood(key: String, url: String) {
        if (key.isEmpty() || url.isEmpty()) return
        if (lastGood[key] == url) return
        lastGood[key] = url
        save()
    }
}
