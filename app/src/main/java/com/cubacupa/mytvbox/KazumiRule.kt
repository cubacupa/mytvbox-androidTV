package com.cubacupa.mytvbox

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 极简 JSON 路径求值：只支持规则里实际会出现的写法
 * `$.a.b`、`$.a[*]`、`$.a[0]`、`$[*]`、`$`。
 * 不引第三方库（离线构建加不了依赖），够用就行。
 */
object JP {

    fun all(root: Any?, path: String): List<Any?> {
        var p = path.trim()
        if (p.startsWith("$")) p = p.substring(1)
        while (p.startsWith(".")) p = p.substring(1)
        var cur: List<Any?> = listOf(root)
        if (p.isBlank()) return cur
        for (seg in p.split('.')) {
            val s = seg.trim()
            if (s.isEmpty()) continue
            val next = mutableListOf<Any?>()
            for (node in cur) {
                when {
                    s == "*" -> expand(node, next)
                    s.endsWith("[*]") -> {
                        val k = s.removeSuffix("[*]")
                        expand(if (k.isBlank()) node else field(node, k), next)
                    }
                    s.endsWith("]") && s.contains('[') -> {
                        val k = s.substringBefore('[')
                        val idx = s.substringAfter('[').substringBefore(']').toIntOrNull()
                        val v = if (k.isBlank()) node else field(node, k)
                        if (idx != null && v is JSONArray && idx in 0 until v.length()) next += v.opt(idx)
                    }
                    else -> field(node, s)?.let { next += it }
                }
            }
            cur = next
        }
        return cur
    }

    fun first(root: Any?, path: String): String = str(all(root, path).firstOrNull())

    fun firstNode(root: Any?, path: String): Any? = all(root, path).firstOrNull()

    fun str(v: Any?): String = when (v) {
        null, JSONObject.NULL -> ""
        is String -> v.trim()
        is Double -> if (v == v.toLong().toDouble()) v.toLong().toString() else v.toString()
        else -> v.toString().trim()
    }

    private fun expand(node: Any?, out: MutableList<Any?>) {
        when (node) {
            is JSONArray -> for (i in 0 until node.length()) out += node.opt(i)
            is JSONObject -> node.keys().forEach { out += node.opt(it) }
        }
    }

    private fun field(node: Any?, key: String): Any? = when (node) {
        is JSONObject -> if (node.has(key)) node.opt(key) else null
        is JSONArray -> key.toIntOrNull()?.let { if (it in 0 until node.length()) node.opt(it) else null }
        else -> null
    }
}

/** 规则里的一个 HTTP 请求模板（searchApiConfig.request / chapterApiConfig.request） */
data class KzHttpSpec(
    val url: String = "",
    val method: String = "GET",
    val bodyType: String = "json",
    val query: JSONObject? = null,
    val headers: JSONObject? = null,
    val body: Any? = null,
) {
    companion object {
        fun of(o: JSONObject?): KzHttpSpec {
            if (o == null) return KzHttpSpec()
            return KzHttpSpec(
                url = o.optString("url"),
                method = o.optString("method").ifBlank { "GET" }.uppercase(),
                bodyType = o.optString("bodyType").ifBlank { "json" },
                query = o.optJSONObject("query"),
                headers = o.optJSONObject("headers"),
                body = o.opt("body"),
            )
        }
    }
}

data class KzSearchSpec(
    val http: KzHttpSpec,
    val listPath: String = "$.data[*]",
    val namePath: String = "$.name",
    val sourcePath: String = "$.url",
    val picPath: String = "",
    val sourceTemplate: String = "",
)

data class KzChapterSpec(
    val http: KzHttpSpec,
    val format: String = "nested",
    val roadsPath: String = "$.data.roads[*]",
    val roadNamePath: String = "$.name",
    val episodesPath: String = "$.episodes[*]",
    val episodeNamePath: String = "$.name",
    val episodeUrlPath: String = "$.url",
    val roadNamesPath: String = "",
    val roadEpisodesPath: String = "",
    val roadSeparator: String = "$$$",
    val episodeSeparator: String = "#",
    val fieldSeparator: String = "$",
    /** episodePage = { url, query }，nested 的播放页地址模板 */
    val episodePageUrl: String = "",
    val episodePageQuery: JSONObject? = null,
)

/**
 * 一条 Kazumi 规则。字段和默认值严格照 KAZUMI_PARITY.md 第 2 节
 * （对齐 Kazumi 的 ApiSearchConfig.fromJson / ApiChapterConfig.fromJson）。
 */
class KazumiRule(val raw: String) {

    val root: JSONObject = JSONObject(raw)
    val name: String = root.optString("name")
    val baseUrl: String = root.optString("baseURL").ifBlank { root.optString("url") }.trim()
    val type: String = root.optString("type")
        .ifBlank { root.optString("category") }
        .ifBlank { root.optJSONArray("categories")?.optString(0).orEmpty() }
        .ifBlank { "anime" }

    val searchApi: KzSearchSpec?
    val chapterApi: KzChapterSpec?

    // 网页（纯 XPath）字段
    val searchUrl: String = root.optString("searchURL")
    val searchList: String = root.optString("searchList")
    val searchName: String = root.optString("searchName")
    val searchResult: String = root.optString("searchResult")
    val searchPic: String = root.optString("searchPic")
    val chapterRoads: String = root.optString("chapterRoads")
    val chapterResult: String = root.optString("chapterResult")

    val isApi: Boolean
    /** 注意：只看剧集有没有 XPath；api/xpath 混合规则两个都为真 */
    val isXPath: Boolean
    /** 纯网页搜索（聚合搜索要跳过，混合规则不能跳） */
    val isWebSearch: Boolean

    init {
        val sa = root.optJSONObject("searchApiConfig")
        val ca = root.optJSONObject("chapterApiConfig")
        searchApi = sa?.let {
            val req = it.optJSONObject("request") ?: it
            KzSearchSpec(
                http = KzHttpSpec.of(req),
                listPath = it.optString("listPath").ifBlank { "$.data[*]" },
                namePath = it.optString("namePath").ifBlank { "$.name" },
                sourcePath = it.optString("sourcePath").ifBlank { "$.url" },
                picPath = it.optString("picPath"),
                sourceTemplate = it.optString("sourceTemplate"),
            )
        }
        chapterApi = ca?.let {
            val req = it.optJSONObject("request") ?: it
            val page = it.optJSONObject("episodePage")
            KzChapterSpec(
                http = KzHttpSpec.of(req),
                format = it.optString("format").ifBlank { "nested" },
                roadsPath = it.optString("roadsPath").ifBlank { "$.data.roads[*]" },
                roadNamePath = it.optString("roadNamePath").ifBlank { "$.name" },
                episodesPath = it.optString("episodesPath").ifBlank { "$.episodes[*]" },
                episodeNamePath = it.optString("episodeNamePath").ifBlank { "$.name" },
                episodeUrlPath = it.optString("episodeUrlPath").ifBlank { "$.url" },
                roadNamesPath = it.optString("roadNamesPath"),
                roadEpisodesPath = it.optString("roadEpisodesPath"),
                roadSeparator = it.optString("roadSeparator").ifBlank { "$$$" },
                episodeSeparator = it.optString("episodeSeparator").ifBlank { "#" },
                fieldSeparator = it.optString("fieldSeparator").ifBlank { "$" },
                episodePageUrl = page?.optString("url").orEmpty(),
                episodePageQuery = page?.optJSONObject("query"),
            )
        }
        isApi = searchApi != null && chapterApi != null
        isXPath = chapterApi == null && chapterRoads.isNotBlank() && chapterResult.isNotBlank()
        isWebSearch = searchApi == null && isXPath
    }

    /** 片子的 type_name：家长锁按这个过滤、豆瓣也吃它 */
    fun categoryName(): String {
        val t = type.trim().lowercase()
        return when {
            t in setOf("anime", "bangumi", "动漫", "动画", "番剧", "") -> "番剧"
            t in setOf("movie", "film", "电影") -> "电影"
            t in setOf("tv", "tvshow", "series", "电视剧", "剧集") -> "电视剧"
            t in setOf("documentary", "纪录片") -> "纪录片"
            t in setOf("variety", "综艺") -> "综艺"
            t.all { it.isDigit() } -> "番剧"
            else -> type.trim()
        }
    }

    /** 详情页要能走：有 API 剧集接口，或者有剧集 XPath */
    fun canDetail(): Boolean = chapterApi != null || isXPath

    fun canSearch(): Boolean = searchApi != null || isXPath

    companion object {
        fun parse(raw: String?): KazumiRule? {
            if (raw.isNullOrBlank()) return null
            return try {
                KazumiRule(raw)
            } catch (_: Throwable) {
                null
            }
        }
    }
}

/**
 * 规则请求执行：占位符填充 + query/body 拼装。
 * 占位符：@keyword / @page / @offset / @source / @episodeUrl / @class。
 */
object KzHttp {

    val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    val client: OkHttpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    /**
     * @param dropKeys 这些 query 键整条丢掉（空关键词不能当「片名=空串」发出去）
     */
    suspend fun call(
        spec: KzHttpSpec,
        vars: Map<String, String>,
        dropKeys: Set<String> = emptySet(),
        extraQuery: Map<String, String> = emptyMap(),
        timeoutMs: Long = 30_000,
    ): String? = withContext(Dispatchers.IO) {
        if (spec.url.isBlank()) return@withContext null
        try {
            val c = if (timeoutMs > 30_000) {
                client.newBuilder().callTimeout(timeoutMs, TimeUnit.MILLISECONDS).build()
            } else {
                client
            }
            val base = fillUrl(spec.url, vars)
            val q = LinkedHashMap<String, String>()
            spec.query?.let { o ->
                o.keys().forEach { k ->
                    if (k in dropKeys) return@forEach
                    val v = o.optString(k)
                    q[k] = fillRaw(v, vars)
                }
            }
            q.putAll(extraQuery)
            val url = buildUrl(base, q)
            val hb = Request.Builder().url(url)
                .header("User-Agent", UA)
            spec.headers?.let { o ->
                o.keys().forEach { k -> hb.header(k, fillRaw(o.optString(k), vars)) }
            }
            val method = spec.method
            if (method == "POST" || method == "PUT") {
                val bodyText = fillBody(spec.body, vars) ?: ""
                val mt = when {
                    spec.bodyType.equals("form", true) ->
                        "application/x-www-form-urlencoded; charset=utf-8".toMediaType()
                    else -> "application/json; charset=utf-8".toMediaType()
                }
                hb.method(method, bodyText.toRequestBody(mt))
            } else {
                hb.get()
            }
            c.newCall(hb.build()).execute().use { r ->
                if (!r.isSuccessful) null else r.body?.string()
            }
        } catch (_: Throwable) {
            null
        }
    }

    fun fillUrl(s: String, vars: Map<String, String>): String {
        var out = s
        vars.forEach { (k, v) ->
            out = out.replace("@$k", URLEncoder.encode(v, "UTF-8"))
        }
        return out
    }

    fun fillRaw(s: String, vars: Map<String, String>): String {
        var out = s
        vars.forEach { (k, v) -> out = out.replace("@$k", v) }
        return out
    }

    /** query / body 里含 @keyword 的键名，空词搜索时要整条丢掉 */
    fun keysWithKeyword(query: JSONObject?): Set<String> {
        if (query == null) return emptySet()
        val out = mutableSetOf<String>()
        query.keys().forEach { k ->
            if (query.optString(k).contains("@keyword")) out += k
        }
        return out
    }

    private fun buildUrl(base: String, query: Map<String, String>): String {
        val qs = query.entries
            .filter { it.value.isNotBlank() }
            .joinToString("&") { "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}" }
        if (qs.isEmpty()) return base
        return base + (if (base.contains('?')) "&" else "?") + qs
    }

    private fun fillBody(body: Any?, vars: Map<String, String>): String? = when (body) {
        null, JSONObject.NULL -> null
        is JSONObject -> fillJson(body, vars).toString()
        is JSONArray -> fillJsonArr(body, vars).toString()
        is String -> fillRaw(body, vars)
        else -> body.toString()
    }

    private fun fillJson(o: JSONObject, vars: Map<String, String>): JSONObject {
        val out = JSONObject()
        o.keys().forEach { k ->
            when (val v = o.opt(k)) {
                is JSONObject -> out.put(k, fillJson(v, vars))
                is JSONArray -> out.put(k, fillJsonArr(v, vars))
                is String -> out.put(k, fillRaw(v, vars))
                else -> out.put(k, v)
            }
        }
        return out
    }

    private fun fillJsonArr(a: JSONArray, vars: Map<String, String>): JSONArray {
        val out = JSONArray()
        for (i in 0 until a.length()) {
            when (val v = a.opt(i)) {
                is JSONObject -> out.put(fillJson(v, vars))
                is JSONArray -> out.put(fillJsonArr(v, vars))
                is String -> out.put(fillRaw(v, vars))
                else -> out.put(v)
            }
        }
        return out
    }
}

/** 分隔符拼出来的苹果CMS 串 → PlayLine（不能用 SpiderEngine 里写死 $$$/$ 的那份） */
object KzLines {

    fun delimited(
        roadNames: String,
        roadEpisodes: String,
        cs: KzChapterSpec,
    ): List<PlayLine> {
        if (roadEpisodes.isBlank()) return emptyList()
        val names = if (roadNames.isBlank()) emptyList() else roadNames.split(cs.roadSeparator)
        val groups = roadEpisodes.split(cs.roadSeparator)
        val out = mutableListOf<PlayLine>()
        for (gi in groups.indices) {
            val g = groups[gi]
            if (g.isBlank()) continue
            val urls = mutableListOf<String>()
            val eps = mutableListOf<String>()
            for (seg in g.split(cs.episodeSeparator)) {
                if (seg.isBlank()) continue
                val idx = seg.lastIndexOf(cs.fieldSeparator)
                val u = (if (idx >= 0) seg.substring(idx + cs.fieldSeparator.length) else seg).trim()
                if (u.isEmpty()) continue
                val n = if (idx > 0) seg.substring(0, idx).trim() else ""
                urls += u
                eps += n.ifEmpty { "第${urls.size}集" }
            }
            if (urls.isEmpty()) continue
            val flag = names.getOrNull(gi)?.trim()?.takeIf { it.isNotBlank() }
                ?: "线路${out.size + 1}"
            out += PlayLine(flag, urls, eps)
        }
        return out
    }

    fun nested(root: Any?, cs: KzChapterSpec, source: String): List<PlayLine> {
        val roads = JP.all(root, cs.roadsPath)
        val out = mutableListOf<PlayLine>()
        for ((i, road) in roads.withIndex()) {
            val flag = JP.first(road, cs.roadNamePath).ifBlank { "线路${i + 1}" }
            val urls = mutableListOf<String>()
            val eps = mutableListOf<String>()
            for (ep in JP.all(road, cs.episodesPath)) {
                var u = JP.first(ep, cs.episodeUrlPath)
                if (cs.episodePageUrl.isNotBlank()) {
                    u = KzHttp.fillRaw(cs.episodePageUrl, mapOf("source" to source, "episodeUrl" to u))
                    cs.episodePageQuery?.let { q ->
                        val qs = q.keys().asSequence()
                            .map { k -> "$k=" + KzHttp.fillRaw(q.optString(k), mapOf("source" to source, "episodeUrl" to u)) }
                            .joinToString("&")
                        if (qs.isNotBlank()) u += (if (u.contains('?')) "&" else "?") + qs
                    }
                }
                if (u.isBlank()) continue
                val n = JP.first(ep, cs.episodeNamePath).ifBlank { "第${urls.size + 1}集" }
                urls += u
                eps += n
            }
            if (urls.isNotEmpty()) out += PlayLine(flag, urls, eps)
        }
        return out
    }
}
