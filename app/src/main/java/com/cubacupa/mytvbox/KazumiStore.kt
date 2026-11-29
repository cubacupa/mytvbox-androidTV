package com.cubacupa.mytvbox

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URI
import java.util.concurrent.TimeUnit

/**
 * Kazumi 规则站：规则名 / 规则链接 / 整段 JSON 都能导入。
 *
 * 只做「取规则 + 校验 + 存起来」，规则格式和默认值全部按 KAZUMI_PARITY.md：
 * 规则站点固定 type=9、api=kazumi://host、ext 存整段原文，后续解析永远从原文来。
 */
object KazumiStore {

    private const val PREF = "kazumi_rules"
    private const val GH = "https://raw.githubusercontent.com/Predidit/KazumiRules/main/"
    private const val CDN = "https://cdn.jsdelivr.net/gh/Predidit/KazumiRules@main/"

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    /** GitHub raw 在部分网络下连不通，兜底时别让它拖住整个导入 */
    private val ghClient = client.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(8, TimeUnit.SECONDS)
        .callTimeout(10, TimeUnit.SECONDS)
        .build()

    private var nameCache: List<String>? = null

    data class RuleSite(
        val key: String,
        val name: String,
        val host: String,
        val api: String,
        val ext: String,
    )

    data class Imported(val site: RuleSite, val message: String)

    fun list(ctx: Context): List<RuleSite> {
        val raw = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString("list", "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val ext = o.optString("ext")
                if (ext.isBlank()) null else RuleSite(
                    o.optString("key"),
                    o.optString("name"),
                    o.optString("host"),
                    o.optString("api"),
                    ext,
                )
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun count(ctx: Context): Int = list(ctx).size

    fun remove(ctx: Context, key: String) {
        val rest = list(ctx).filterNot { it.key == key }
        persist(ctx, rest)
    }

    private fun put(ctx: Context, site: RuleSite) {
        val rest = list(ctx).filterNot { it.key == site.key || it.api == site.api }
        persist(ctx, listOf(site) + rest)
    }

    private fun persist(ctx: Context, sites: List<RuleSite>) {
        val arr = JSONArray()
        sites.forEach {
            arr.put(
                JSONObject()
                    .put("key", it.key)
                    .put("name", it.name)
                    .put("host", it.host)
                    .put("api", it.api)
                    .put("ext", it.ext),
            )
        }
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString("list", arr.toString()).apply()
    }

    /** 规则名 / 链接 / 整段 JSON 三种输入统一走这里 */
    suspend fun import(ctx: Context, input: String): Result<Imported> = withContext(Dispatchers.IO) {
        val raw = input.trim()
        if (raw.isEmpty()) return@withContext Result.failure(Exception("先填规则名或链接"))

        var json: String? = null
        var corrected = ""
        try {
            if (raw.startsWith("{")) {
                json = raw
            } else {
                val urls = if (raw.startsWith("http", true)) {
                    urlCandidates(raw)
                } else {
                    // jsDelivr 在国内基本可达，GitHub raw 经常连不上，放后面兜底
                    listOf(CDN + raw + ".json", GH + raw + ".json")
                }
                for (u in urls) {
                    json = fetch(u)
                    if (json != null) break
                }
                // GitHub raw 区分大小写：全小写规则名先按文件清单纠正一次
                if (json == null && !raw.startsWith("http", true)) {
                    val real = resolveName(raw)
                    // 这里必须按「字面是否相同」判断：小写 girigirilove 与 giriGiriLove
                    // 忽略大小写是相等的，用 equals(...,true) 会判成「无需纠正」而不再重试
                    if (real != null && real != raw) {
                        for (u in listOf(CDN + real + ".json", GH + real + ".json")) {
                            json = fetch(u)
                            if (json != null) {
                                corrected = "（按 $real 匹配）"
                                break
                            }
                        }
                    }
                }
            }
        } catch (e: Throwable) {
            return@withContext Result.failure(Exception(e.message ?: "下载规则失败"))
        }

        if (json.isNullOrBlank()) {
            return@withContext Result.failure(Exception("没下到规则，检查规则名或链接"))
        }
        val site = try {
            parseSite(json)
        } catch (e: Throwable) {
            return@withContext Result.failure(Exception(e.message ?: "规则格式不对"))
        }
        val existed = list(ctx).any { it.key == site.key }
        put(ctx, site)
        val msg = if (existed) {
            "已更新「${site.name}」$corrected"
        } else {
            "已导入「${site.name}」· ${site.host} $corrected"
        }
        Result.success(Imported(site, msg))
    }

    /** 规则原文转站点：key/name/api/ext 的生成规则见 KAZUMI_PARITY.md 第 3 节 */
    fun parseSite(json: String): RuleSite {
        val o = JSONObject(json)
        val err = validate(o)
        if (err != null) throw IllegalArgumentException(err)
        val base = o.optString("baseURL").ifBlank { o.optString("url") }
        val host = hostOf(base).ifBlank { o.optString("name") }.ifBlank {
            throw IllegalArgumentException("规则缺 baseURL")
        }
        val name = o.optString("name").ifBlank { host }
        return RuleSite("kz_$host", name, host, "kazumi://$host", json)
    }

    /** 返回 null 表示能用，否则是给用户看的具体原因 */
    fun validate(o: JSONObject): String? {
        val searchApi = o.optJSONObject("searchApiConfig")
        val chapterApi = o.optJSONObject("chapterApiConfig")
        val roads = o.optString("chapterRoads")
        val result = o.optString("chapterResult")
        val isApi = searchApi != null && chapterApi != null
        val isXPath = chapterApi == null && roads.isNotBlank() && result.isNotBlank()
        if (!isApi && !isXPath) return "这条规则既没有 API 接口也没有剧集 XPath，用不了"
        if (isApi) {
            val format = chapterApi!!.optString("format").ifBlank { "nested" }
            if (format != "delimited" && format != "nested") return "剧集格式 $format 不支持"
            val list = searchApi!!.optString("listPath").ifBlank { "$.data[*]" }
            if (list.isBlank()) return "API 规则缺搜索列表字段"
        }
        return null
    }

    private fun fetch(url: String): String? {
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/120.0.0.0")
                .build()
            val c = if (url.contains("raw.githubusercontent.com")) ghClient else client
            c.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return null
                r.body?.string()?.takeIf { it.trimStart().startsWith("{") }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun urlCandidates(u: String): List<String> {
        val out = linkedSetOf(u)
        if (u.contains("github.com/") && u.contains("/blob/")) {
            val raw = u.replace("https://github.com/", "https://raw.githubusercontent.com/")
                .replace("/blob/", "/")
            out.add(raw)
            out.add(rawToCdn(raw) ?: return out.toList())
        }
        if (u.startsWith("https://raw.githubusercontent.com/")) {
            rawToCdn(u)?.let { out.add(it) }
        }
        return out.toList()
    }

    private fun rawToCdn(raw: String): String? {
        if (!raw.startsWith("https://raw.githubusercontent.com/")) return null
        val rest = raw.removePrefix("https://raw.githubusercontent.com/")
        val parts = rest.split("/", limit = 4)
        if (parts.size < 4) return null
        return "https://cdn.jsdelivr.net/gh/${parts[0]}/${parts[1]}@${parts[2]}/${parts[3]}"
    }

    /** 规则仓库的文件清单，大小写纠正用；进程内只拉一次。jsdelivr 挂了退 GitHub API */
    private fun resolveName(name: String): String? {
        val cache = nameCache ?: (cdnNames() ?: githubNames())?.also { nameCache = it }
        return cache?.firstOrNull { it.equals(name, true) }
            ?: cache?.firstOrNull { it.contains(name, true) }
    }

    private fun cdnNames(): List<String>? = try {
        val req = Request.Builder()
            .url("https://data.jsdelivr.com/v1/packages/gh/Predidit/KazumiRules@main?structure=flat")
            .build()
        client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) return null
            val o = JSONObject(r.body?.string().orEmpty())
            val files = o.optJSONArray("files") ?: return null
            (0 until files.length()).mapNotNull { i ->
                // 清单里的 name 是 "/giriGiriLove.json" 这种带前导斜杠的路径，
                // 只摘文件名再剥后缀，否则大小写纠正永远匹配不上
                files.optJSONObject(i)?.optString("name")
                    ?.substringAfterLast('/')
                    ?.takeIf { it.endsWith(".json", true) }
                    ?.dropLast(5)
                    ?.takeIf { it.isNotBlank() }
            }
        }
    } catch (_: Throwable) {
        null
    }

    private fun githubNames(): List<String>? = try {
        val req = Request.Builder()
            .url("https://api.github.com/repos/Predidit/KazumiRules/contents/")
            .header("Accept", "application/vnd.github+json")
            .build()
        client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) return null
            val arr = JSONArray(r.body?.string().orEmpty())
            (0 until arr.length()).mapNotNull { i ->
                arr.optJSONObject(i)?.optString("name")
                    ?.takeIf { it.endsWith(".json", true) }
                    ?.dropLast(5)
            }
        }
    } catch (_: Throwable) {
        null
    }

    private fun hostOf(base: String): String {
        val b = base.trim()
        if (b.isEmpty()) return ""
        return try {
            URI(if (b.contains("://")) b else "https://$b").host.orEmpty()
        } catch (_: Throwable) {
            b.substringAfter("://").substringBefore('/')
        }
    }
}
