package com.cubacupa.mytvbox

import android.app.Activity
import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import org.json.JSONTokener
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * Kazumi 规则站的四种能力（KAZUMI_PARITY.md 第 5 节）：
 * A API+delimited、B API+nested、C 纯 XPath、D macCMS 全库接口。
 *
 * 站点的 ext 就是规则原文，每次解析都从原文来，规则更新不会留旧状态。
 */
object KazumiApi {

    private const val MAC_LIMIT = 30

    /** macCMS 全库接口是现查库，实测 10~18 秒，偶尔 40 秒；默认超时必定掐断 */
    private val macClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    fun isKazumi(site: Site?): Boolean =
        site != null && site.type == 9 && site.api.startsWith("kazumi://")

    /** 最近一次列表/分类请求失败的原因，给状态栏用；成功时清空 */
    @Volatile
    var lastError: String = ""
        private set

    private fun fail(msg: String) {
        lastError = msg
    }

    private fun ok() {
        lastError = ""
    }

    fun sites(ctx: Context): List<Site> = KazumiStore.list(ctx).map {
        Site(
            key = it.key,
            name = it.name,
            type = 9,
            api = it.api,
            searchable = true,
            ext = it.ext,
        )
    }

    fun ruleOf(site: Site): KazumiRule? = KazumiRule.parse(site.ext)

    // ---------------- 首页 / 分类 ----------------

    suspend fun home(site: Site): SpiderEngine.HomeResult = withContext(Dispatchers.IO) {
        val rule = ruleOf(site) ?: return@withContext SpiderEngine.HomeResult(emptyList(), emptyList())
        val cats = try {
            categories(rule)
        } catch (_: Throwable) {
            emptyList()
        }
        // 首页只出分类，列表交给紧随其后的第一个分类请求，避免同一个接口请求两遍
        SpiderEngine.HomeResult(cats.ifEmpty { listOf(Category("", defaultCatName(rule))) }, emptyList())
    }

    private fun defaultCatName(rule: KazumiRule): String =
        if (rule.searchApi != null) "全部" else "最近更新"

    private suspend fun categories(rule: KazumiRule): List<Category> {
        val sa = rule.searchApi ?: return emptyList()
        if (!sa.http.url.contains("/get_list")) return emptyList()
        val classUrl = sa.http.url.replace("/get_list", "/get_class")
        val txt = KzHttp.call(sa.http.copy(url = classUrl), emptyMap())
        if (txt == null) {
            fail("分类接口连不上（${ConfigRepository.labelOf(classUrl)}），检查网络")
            return emptyList()
        }
        val root = JSONTokener(txt).nextValue()
        val rows = JP.all(root, "$.info.rows[*]").ifEmpty { JP.all(root, "$.data[*]") }
        return rows.mapNotNull { r ->
            // 这类后端把分类直接给成字符串数组，也有给对象的，两种都收
            val n = when (r) {
                is String -> r.trim()
                else -> JP.first(r, "$.class_name")
                    .ifBlank { JP.first(r, "$.name") }
                    .ifBlank { JP.first(r, "$.type_name") }
            }
            if (n.isBlank()) null else Category(n, n)
        }.distinctBy { it.id }
    }

    suspend fun categoryPage(
        site: Site,
        tid: String,
        page: Int,
    ): SpiderEngine.CategoryPage = withContext(Dispatchers.IO) {
        val rule = ruleOf(site) ?: return@withContext SpiderEngine.CategoryPage()
        if (rule.searchApi != null) apiList(rule, tid, page)
        else macCms(rule, page)
    }

    /** A/B 的列表：复用搜索接口，去掉搜索词参数、补分类字段，offset 翻页 */
    private suspend fun apiList(
        rule: KazumiRule,
        tid: String,
        page: Int,
    ): SpiderEngine.CategoryPage {
        val sa = rule.searchApi ?: return SpiderEngine.CategoryPage()
        val drop = KzHttp.keysWithKeyword(sa.http.query)
        val q = sa.http.query
        // 这类后端的翻页只有 offset，模板里写死的 offset=0 必须自己覆盖掉
        val limit = q?.optString("limit")?.toIntOrNull()?.takeIf { it in 1..200 } ?: 24
        val extra = LinkedHashMap<String, String>()
        if (tid.isNotBlank()) extra["vod_class"] = tid
        extra["offset"] = ((page - 1) * limit).toString()
        if (q?.has("page") == true) extra["page"] = page.toString()
        if (q?.has("limit") != true) extra["limit"] = limit.toString()
        val vars = mapOf(
            "page" to page.toString(),
            "offset" to ((page - 1) * limit).toString(),
            "keyword" to "",
            "class" to tid,
        )
        val txt = KzHttp.call(sa.http, vars, drop, extra)
        if (txt == null) {
            fail("列表接口连不上（${ConfigRepository.labelOf(sa.http.url)}），检查网络")
            return SpiderEngine.CategoryPage()
        }
        val root = try {
            JSONTokener(txt).nextValue()
        } catch (_: Throwable) {
            fail("列表接口返回的不是 JSON")
            return SpiderEngine.CategoryPage()
        }
        val items = JP.all(root, sa.listPath)
        val videos = items.mapNotNull { itemVod(it, sa, rule.baseUrl) }
        if (videos.isEmpty()) ok()
        val total = JP.first(root, "$.info.total").toIntOrNull()
            ?: JP.first(root, "$.total").toIntOrNull()
            ?: 0
        var pageCount = JP.first(root, "$.pagecount").toIntOrNull()
            ?: JP.first(root, "$.info.pagecount").toIntOrNull()
            ?: 0
        if (pageCount <= 0 && total > 0) pageCount = (total + limit - 1) / limit
        if (pageCount <= 0) pageCount = if (videos.size >= limit) page + 1 else page
        if (videos.isNotEmpty()) ok()
        else if (lastError.isBlank()) fail("列表接口返回 0 部，可能分类没内容")
        return SpiderEngine.CategoryPage(
            videos = videos,
            page = page,
            pageCount = pageCount.coerceAtLeast(page),
            total = total,
        )
    }

    private fun itemVod(item: Any?, sa: KzSearchSpec, base: String = ""): Vod? {
        val name = JP.first(item, sa.namePath)
        var src = JP.first(item, sa.sourcePath)
        if (src.isBlank()) return null
        if (sa.sourceTemplate.isNotBlank()) {
            src = KzHttp.fillRaw(sa.sourceTemplate, mapOf("source" to src))
        }
        return Vod(
            id = src,
            name = name.ifBlank { src },
            pic = picOf(item, sa, base),
            remark = JP.first(item, "$.vod_remarks"),
            year = JP.first(item, "$.vod_year"),
        )
    }

    /** 规则没写 picPath 时的后备字段：接口给了封面不该白扔 */
    private val PIC_FALLBACKS = listOf(
        "$.vod_pic", "$.vod_pic_thumb", "$.vod_img", "$.pic", "$.cover", "$.poster",
    )

    /** 相对地址必须有图片后缀才认，避免把 `/upload/vod/20261001-1` 这种目录当封面 */
    private val IMG_EXT = Regex("(?i)\\.(jpe?g|png|webp|gif|avif|bmp)(\\?|$)")

    /**
     * 封面地址。
     *
     * 很多规则（如 giriGiriLove）的 searchApiConfig 里只有 listPath / namePath / sourcePath，
     * 没有 picPath，但列表接口明明每条都带 vod_pic。旧逻辑一律当「没有封面」，
     * 于是整屏海报都要等豆瓣按名搜索（4 秒一条、串行），首屏看着就是全空。
     *
     * 鸿蒙版 `KazumiRuleApi.rowsToItems` 一直是「picPath 为空就读 $.vod_pic」，所以那边封面
     * 直接从接口数据里出图，这里是补齐同一套兜底。
     *
     * 绝对地址（http/https/`//`）照收；只有相对路径才要求带图片后缀——相对值可能是目录而非文件。
     */
    private fun picOf(item: Any?, sa: KzSearchSpec, base: String): String {
        val own = if (sa.picPath.isBlank()) "" else JP.first(item, sa.picPath)
        if (own.isNotBlank()) return absolute(base, own)
        val hit = PIC_FALLBACKS.firstNotNullOfOrNull { p -> JP.first(item, p).ifBlank { null } } ?: ""
        if (hit.isBlank()) return ""
        val absoluteHit = hit.startsWith("http://") || hit.startsWith("https://") || hit.startsWith("//")
        if (!absoluteHit && !IMG_EXT.containsMatchIn(hit)) return ""
        return absolute(base, hit)
    }

    // ---------------- macCMS 全库（纯 XPath 规则的首屏） ----------------

    private suspend fun macCms(rule: KazumiRule, page: Int): SpiderEngine.CategoryPage =
        withContext(Dispatchers.IO) {
            val base = rule.baseUrl.trimEnd('/')
            if (base.isBlank()) return@withContext SpiderEngine.CategoryPage()
            val url = "$base/index.php/ajax/data?mid=1&limit=$MAC_LIMIT&page=$page"
            val body = macGet(url) ?: return@withContext SpiderEngine.CategoryPage()
            val root = try {
                JSONTokener(body).nextValue() as? JSONObject
            } catch (_: Throwable) {
                null
            } ?: return@withContext SpiderEngine.CategoryPage()
            val list = root.optJSONArray("list") ?: return@withContext SpiderEngine.CategoryPage()
            val out = mutableListOf<Vod>()
            for (i in 0 until list.length()) {
                val o = list.optJSONObject(i) ?: continue
                val name = o.optString("vod_name")
                val link = o.optString("detail_link").ifBlank {
                    o.optString("vod_id").takeIf { it.isNotBlank() }?.let {
                        "$base/index.php/vod/detail/id/$it.html"
                    }.orEmpty()
                }
                if (name.isBlank() || link.isBlank()) continue
                val typeName = o.optJSONObject("type")?.optString("type_name").orEmpty()
                out += Vod(
                    id = absolute(base, link),
                    name = name,
                    pic = absolute(base, o.optString("vod_pic")),
                    remark = o.optString("vod_remarks").ifBlank { o.optString("vod_area") },
                    year = o.optString("vod_year"),
                    type = typeName.ifBlank { rule.categoryName() },
                    descr = stripTags(o.optString("vod_content")),
                )
            }
            val pages = root.optInt("pagecount", 0).let { if (it > 0) it else if (out.size >= MAC_LIMIT) page + 1 else page }
            SpiderEngine.CategoryPage(
                videos = out,
                page = page,
                pageCount = pages.coerceAtLeast(page),
                total = root.optInt("total", 0),
            )
        }

    /** 返回非 JSON（HTML / closed）说明站点把接口关了，不重试；纯网络失败才重试一次 */
    private fun macGet(url: String): String? {
        var attempt = 0
        while (attempt < 2) {
            attempt++
            val body = try {
                macClient.newCall(
                    Request.Builder().url(url).header("User-Agent", KzHttp.UA).build(),
                ).execute().use { r -> if (r.isSuccessful) r.body?.string() else null }
            } catch (_: Throwable) {
                null
            }
            if (body.isNullOrBlank()) continue
            val t = body.trimStart()
            if (!t.startsWith("{") && !t.startsWith("[")) return null
            return body
        }
        return null
    }

    // ---------------- 搜索 ----------------

    suspend fun search(activity: Activity, site: Site, key: String): List<Vod> {
        val rule = ruleOf(site) ?: return emptyList()
        val q = key.trim()
        if (q.isEmpty()) return emptyList()
        return if (rule.searchApi != null) apiSearch(rule, q) else xpathSearch(activity, rule, q)
    }

    private suspend fun apiSearch(rule: KazumiRule, key: String): List<Vod> {
        val sa = rule.searchApi ?: return emptyList()
        val txt = KzHttp.call(
            sa.http,
            mapOf("keyword" to key, "page" to "1", "offset" to "0", "class" to ""),
        ) ?: return emptyList()
        val root = try {
            JSONTokener(txt).nextValue()
        } catch (_: Throwable) {
            return emptyList()
        }
        return JP.all(root, sa.listPath).mapNotNull { itemVod(it, sa, rule.baseUrl) }
    }

    private suspend fun xpathSearch(
        activity: Activity,
        rule: KazumiRule,
        key: String,
    ): List<Vod> {
        if (rule.searchUrl.isBlank() || rule.searchList.isBlank()) return emptyList()
        val url = absolute(rule.baseUrl, KzHttp.fillUrl(rule.searchUrl, mapOf("keyword" to key)))
        val hits = KazumiWeb.searchPage(
            activity, url, emptyMap(),
            rule.searchList, rule.searchName, rule.searchResult, rule.searchPic,
        )
        return hits.map { Vod(id = it.href, name = it.name.ifBlank { key }, pic = it.pic) }
    }

    // ---------------- 详情 ----------------

    suspend fun detail(activity: Activity, site: Site, id: String): Vod? {
        val rule = ruleOf(site) ?: return null
        if (rule.chapterApi != null) return apiDetail(rule, id)
        if (rule.isXPath) return xpathDetail(activity, rule, id)
        return null
    }

    private suspend fun apiDetail(rule: KazumiRule, source: String): Vod? {
        val ca = rule.chapterApi ?: return null
        val txt = KzHttp.call(ca.http, mapOf("source" to source, "episodeUrl" to source)) ?: return null
        val root = try {
            JSONTokener(txt).nextValue()
        } catch (_: Throwable) {
            return null
        }
        val lines = if (ca.format == "delimited") {
            val names = if (ca.roadNamesPath.isBlank()) "" else JP.first(root, ca.roadNamesPath)
            val eps = if (ca.roadEpisodesPath.isBlank()) "" else JP.first(root, ca.roadEpisodesPath)
            KzLines.delimited(names, eps, ca)
        } else {
            KzLines.nested(root, ca, source)
        }
        if (lines.isEmpty()) return null
        return Vod(id = source, type = rule.categoryName(), lines = lines)
    }

    private suspend fun xpathDetail(
        activity: Activity,
        rule: KazumiRule,
        id: String,
    ): Vod? {
        val r = KazumiWeb.detailPage(activity, id, rule.chapterRoads, rule.chapterResult)
            ?: return null
        if (r.lines.isEmpty()) return null
        return Vod(
            id = id,
            name = r.title,
            pic = r.pic,
            descr = r.desc,
            type = rule.categoryName(),
            lines = r.lines,
        )
    }

    // ---------------- 工具 ----------------

    fun absolute(base: String, link: String): String {
        val u = link.trim()
        if (u.isEmpty()) return ""
        if (u.startsWith("http://") || u.startsWith("https://")) return u
        val b = base.trim().ifBlank { return u }
        return try {
            val uri = URI(b)
            if (u.startsWith("//")) "${uri.scheme}:$u"
            else URI(b.trimEnd('/') + "/" + u.removePrefix("/")).toString()
        } catch (_: Throwable) {
            u
        }
    }

    private fun stripTags(s: String): String =
        s.replace(Regex("<[^>]+>"), " ").replace(Regex("\\s+"), " ").trim()
}
