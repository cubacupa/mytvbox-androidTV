package com.cubacupa.mytvbox

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * macCMS V10 JSON 采集站（type=1）——Default 里三条内置站走这条链路。
 * 接口形态：`api.php/provide/vod/?ac=list|class|detail|search`。
 * 剧集串与 spider 完全同构，直接复用 SpiderEngine 的解析器。
 */
object CmsApi {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    /** 聚合搜索专用：几十个站一起查，死站不能各占一个车道等 30 秒 */
    private val quick = client.newBuilder()
        .connectTimeout(6, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(12, TimeUnit.SECONDS)
        .build()

    fun isCms(site: Site?): Boolean =
        site != null && site.type == 1 && site.api.startsWith("http", true)

    private fun url(site: Site, vararg query: Pair<String, String>): String {
        val base = site.api.trim().trimEnd('/')
        val q = query.joinToString("&") { (k, v) ->
            "$k=${URLEncoder.encode(v, "UTF-8")}"
        }
        return base + (if (base.contains('?')) "&" else "?") + q
    }

    private suspend fun fetch(u: String, c: OkHttpClient = client): String = withContext(Dispatchers.IO) {
        try {
            val req = Request.Builder()
                .url(u)
                .header(
                    "User-Agent",
                    "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
                        "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36",
                )
                .build()
            NetFallback.execute(c, req, "cms").use { resp ->
                resp.body?.string().orEmpty()
            }
        } catch (_: Throwable) {
            ""
        }
    }

    /**
     * 醉影4K 这类站把 电影/电视剧/综艺/动漫 当一级容器（点进去 0 条），
     * 真正的片都在二级分类里，而且 class 不带 type_pid。按名字把二级挂到一级下面。
     */
    private fun guessParent(name: String, tops: List<Category>): String {
        fun top(n: String) = tops.firstOrNull { it.name == n }?.id.orEmpty()
        val n = name.trim()
        return when {
            "电影" in n -> top("电影")
            "动漫" in n || "动画" in n || "漫剧" in n -> top("动漫")
            "综艺" in n || "演唱会" in n || "赛事" in n ||
                "篮球" in n || "足球" in n || "斯诺克" in n ||
                "预告" in n -> top("综艺")
            // 先判「…片」再判「剧」：「喜剧片 / 剧情片 / 纪录片」属于电影，
            // 不能因为名字里带「剧」被挂到电视剧下面
            n.endsWith("片") -> top("电影")
            "剧" in n -> top("电视剧")
            else -> top("电影")
        }
    }

    /** 把 class 数组建成带层级的两级分类；有 type_pid 直接用，没有就按名字推断 */
    private fun buildCats(arr: JSONArray?): List<Category> {
        if (arr == null) return emptyList()
        val raw = mutableListOf<Triple<String, String, String>>() // id, name, pid
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("type_id").ifBlank { o.optString("id") }
            val name = o.optString("type_name").ifBlank { o.optString("name") }
            if (id.isBlank() || name.isBlank()) continue
            raw += Triple(id, name, o.optString("type_pid"))
        }
        if (raw.isEmpty()) return emptyList()
        // 有 type_pid：直接按父 id 挂（光速资源那种）
        if (raw.any { it.third.isNotBlank() && it.third != "0" }) {
            val ids = raw.map { it.first }.toSet()
            return raw.map { (id, name, pid) ->
                Category(id, name, if (pid.isNotBlank() && pid != "0" && pid in ids) pid else "")
            }
        }
        // 没有 type_pid（醉影4K）：经典四个一级名当容器，其余按名字挂
        val topNames = setOf("电影", "电视剧", "综艺", "动漫")
        val tops = raw.filter { it.second.trim() in topNames }
            .map { Category(it.first, it.second) }
        if (tops.isEmpty()) return raw.map { Category(it.first, it.second) }
        return raw.map { (id, name, _) ->
            if (name.trim() in topNames) Category(id, name)
            else Category(id, name, guessParent(name, tops))
        }
    }

    /** 多数 provide/vod 不认 ac=class（会当成 ac=list 返回），只能从列表项归并分类 */
    private fun parseTypesFromList(arr: JSONArray?): List<Category> {
        if (arr == null) return emptyList()
        val out = LinkedHashMap<String, Category>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("type_id").ifBlank { o.optString("tid") }
            val name = o.optString("type_name")
            if (id.isBlank() || name.isBlank()) continue
            out.putIfAbsent(id, Category(id, name))
        }
        return out.values.toList()
    }

    /**
     * 首页并行两路：`ac=list` 只用来取分类树（它带 class 数组但列表项没有 vod_pic），
     * `ac=detail` 取首屏列表（带海报、简介，体积大些但一页 20 条可以接受）。
     */
    suspend fun home(site: Site): SpiderEngine.HomeResult = coroutineScope {
        val metaJob = async { fetch(url(site, "ac" to "list", "pg" to "1")) }
        val listJob = async { fetch(url(site, "ac" to "detail", "pg" to "1")) }
        val metaTxt = metaJob.await()
        val listTxt = listJob.await()
        val meta = runCatching { JSONObject(metaTxt) }.getOrNull()
        val full = runCatching { JSONObject(listTxt) }.getOrNull()
        val list = full?.optJSONArray("list") ?: meta?.optJSONArray("list")
        if (list == null && meta == null) return@coroutineScope SpiderEngine.HomeResult(emptyList(), emptyList())
        val cats = buildCats(meta?.optJSONArray("class") ?: meta?.optJSONArray("type"))
            .ifEmpty { parseTypesFromList(list ?: full?.optJSONArray("list")) }
        SpiderEngine.HomeResult(cats, SpiderEngine.parseVodArray(list))
    }

    /** 分类翻页用 `ac=detail`：`ac=list` 的列表项不带 vod_pic，海报全空。取不到再退回 list。 */
    suspend fun categoryPage(site: Site, tid: String, page: Int): SpiderEngine.CategoryPage {
        var o = runCatching {
            JSONObject(fetch(url(site, "ac" to "detail", "t" to tid, "pg" to page.toString())))
        }.getOrNull()
        var videos = SpiderEngine.parseVodArray(o?.optJSONArray("list"))
        if (videos.isEmpty()) {
            o = runCatching {
                JSONObject(fetch(url(site, "ac" to "list", "t" to tid, "pg" to page.toString())))
            }.getOrNull()
            videos = SpiderEngine.parseVodArray(o?.optJSONArray("list"))
        }
        val pages = o?.optInt("pagecount", 0)?.coerceAtLeast(page) ?: page
        return SpiderEngine.CategoryPage(
            videos = videos,
            page = page,
            pageCount = pages,
            total = o?.optInt("total", 0) ?: 0,
        )
    }

    /**
     * 醉影4K 这类站的 `provide/vod/?wd=` 根本不认关键词，传什么都会返回全站最新列表，
     * 于是搜索页出来一堆不相关的片。它的搜索在 macCMS 自带的
     * `index.php/ajax/suggest`（只返回 id/name/pic），拿到 id 再走 `ac=detail&ids=` 补全。
     * suggest 不可用的站再退回 `wd`，并且只保留片名真的命中关键词的条目。
     */
    private suspend fun suggestIds(site: Site, key: String): List<String> = coroutineScope {
        val host = runCatching {
            val u = java.net.URI(site.api.trim())
            "${u.scheme}://${u.host}"
        }.getOrNull() ?: return@coroutineScope emptyList()
        val u = "$host/index.php/ajax/suggest?mid=1&wd=${URLEncoder.encode(key, "UTF-8")}&limit=50"
        val txt = fetch(u, quick)
        if (txt.isBlank()) return@coroutineScope emptyList()
        runCatching {
            val arr = JSONObject(txt).optJSONArray("list") ?: return@runCatching emptyList()
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                o.optString("id").ifBlank { o.optString("vod_id") }.takeIf { it.isNotBlank() }
            }.distinct().take(40)
        }.getOrDefault(emptyList())
    }

    suspend fun search(site: Site, key: String, page: Int): List<Vod> {
        if (key.isBlank()) return emptyList()
        // 一次请求搞定：wd 是标配，服务端不认时返回全站列表，这里按片名筛掉
        val txt = fetch(url(site, "ac" to "detail", "wd" to key, "pg" to page.toString()), quick)
        val direct = if (txt.isBlank()) emptyList() else runCatching {
            SpiderEngine.parseVodArray(JSONObject(txt).optJSONArray("list"))
        }.getOrDefault(emptyList()).filter { it.name.contains(key, ignoreCase = true) }
        if (direct.isNotEmpty() || page > 1) return direct
        // 还没命中才走第二趟：suggest 拿 id 再按 ids 取详情（别名、简称、服务端不认 wd 的站靠这条）
        val ids = suggestIds(site, key)
        if (ids.isEmpty()) return emptyList()
        val txt2 = fetch(url(site, "ac" to "detail", "ids" to ids.joinToString(",")), quick)
        if (txt2.isBlank()) return emptyList()
        return runCatching {
            SpiderEngine.parseVodArray(JSONObject(txt2).optJSONArray("list"))
        }.getOrDefault(emptyList())
    }

    suspend fun detail(site: Site, id: String): Vod? {
        val txt = fetch(url(site, "ac" to "detail", "ids" to id))
        if (txt.isBlank()) return null
        return try {
            SpiderEngine.parseVodArray(JSONObject(txt).optJSONArray("list")).firstOrNull()
        } catch (_: Throwable) {
            null
        }
    }
}
