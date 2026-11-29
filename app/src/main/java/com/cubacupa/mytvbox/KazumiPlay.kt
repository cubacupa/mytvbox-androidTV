package com.cubacupa.mytvbox

import android.app.Activity
import android.util.Base64
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject

/**
 * Kazumi 的播放链路（KAZUMI_PARITY.md 第 7 节）：
 * 直链 → player_aaaa 静态解（最多两层）→ 无头 WebView 嗅探 → 猜 /play/xxx/index.m3u8。
 * 网页地址绝不直接丢给播放器。
 */
object KazumiPlay {

    data class Resolved(
        val url: String,
        val headers: Map<String, String>,
        val kind: String,
    )

    suspend fun resolve(
        activity: Activity,
        site: Site,
        link: String,
        onStatus: (String) -> Unit,
    ): Resolved? = withContext(Dispatchers.IO) {
        val base = KazumiApi.ruleOf(site)?.baseUrl.orEmpty()
        var page = fixAmp(link.trim())
        if (page.isBlank()) return@withContext null
        if (PlayerEngine.looksDirect(page)) {
            return@withContext Resolved(page, headersFor(page, base), kindOf(page))
        }

        var referer = base
        // 3) 抓播放页静态解 player_aaaa；解出来还是网页就再抓一层（本站播放页 → 上游播放页）
        var hops = 0
        while (hops < 2) {
            hops++
            onStatus("解析播放地址…")
            val html = fetchHtml(page, referer) ?: break
            val inline = decodePlayerAaaa(html)
            if (inline != null) {
                val u = fixAmp(inline)
                if (PlayerEngine.looksDirect(u)) {
                    return@withContext Resolved(u, headersFor(u, page), kindOf(u))
                }
                if (u.startsWith("http")) {
                    referer = page
                    page = u
                    continue
                }
            }
            firstMediaInHtml(html)?.let { m ->
                return@withContext Resolved(fixAmp(m), headersFor(m, page), kindOf(m))
            }
            break
        }

        // 4) 无头 WebView 真跑一遍页面
        onStatus("嗅探播放地址…")
        val sn = try {
            KazumiWeb.sniff(activity, page, mapOf("Referer" to referer), 12_000)
        } catch (_: Throwable) {
            null
        }
        if (sn != null && sn.url.isNotBlank()) {
            val u = fixAmp(sn.url)
            val ref = sn.referer.ifBlank { page }
            return@withContext Resolved(u, headersFor(u, ref), kindOf(u))
        }

        // 5) 猜 macCMS 常见的 /play/xxx/index.m3u8
        guessPlaylist(page)?.let { g ->
            return@withContext Resolved(g, headersFor(g, page), "HLS")
        }
        null
    }

    private fun fetchHtml(url: String, referer: String): String? = try {
        val b = Request.Builder().url(url)
            .header("User-Agent", KzHttp.UA)
            .header("Accept", "text/html,application/xhtml+xml,*/*")
        if (referer.isNotBlank()) b.header("Referer", referer)
        KzHttp.client.newCall(b.build()).execute().use { r ->
            if (r.isSuccessful) r.body?.string() else null
        }
    } catch (_: Throwable) {
        null
    }

    /** macCMS 把地址塞在内联脚本里：var player_aaaa = {"encrypt":2,"url":"..."} */
    private fun decodePlayerAaaa(html: String): String? {
        val at = html.indexOf("player_aaaa")
        if (at < 0) return null
        val start = html.indexOf('{', at)
        if (start < 0) return null
        var depth = 0
        var inStr = false
        var esc = false
        var end = -1
        for (j in start until html.length) {
            val c = html[j]
            if (inStr) {
                when {
                    esc -> esc = false
                    c == '\\' -> esc = true
                    c == '"' -> inStr = false
                }
            } else {
                when (c) {
                    '"' -> inStr = true
                    '{' -> depth++
                    '}' -> {
                        depth--
                        if (depth == 0) {
                            end = j
                            break
                        }
                    }
                }
            }
        }
        if (end < 0) return null
        return try {
            val o = JSONObject(html.substring(start, end + 1))
            val raw = o.optString("url")
            if (raw.isBlank()) return null
            when (o.optInt("encrypt", 0)) {
                2 -> unescape(b64(raw))
                1 -> unescape(raw)
                else -> raw.replace("\\/", "/")
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun b64(s: String): String = try {
        String(Base64.decode(s, Base64.DEFAULT), Charsets.UTF_8)
    } catch (_: Throwable) {
        s
    }

    /** JS escape() 的产物：%xx 与 %uXXXX 两种，URLDecoder 只认前者 */
    private fun unescape(s: String): String {
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            val n1 = s.getOrNull(i + 1)
            if (c == '%' && (n1 == 'u' || n1 == 'U') && i + 6 <= s.length) {
                val code = s.substring(i + 2, i + 6).toIntOrNull(16)
                if (code != null) {
                    sb.append(code.toChar())
                    i += 6
                } else {
                    sb.append(c); i++
                }
            } else if (c == '%' && i + 3 <= s.length) {
                val code = s.substring(i + 1, i + 3).toIntOrNull(16)
                if (code != null) {
                    sb.append(code.toChar()); i += 3
                } else {
                    sb.append(c); i++
                }
            } else {
                sb.append(c); i++
            }
        }
        return sb.toString()
    }

    private val MEDIA_IN_HTML = Regex(
        """https?://[^\s"'<>\\]+?\.(?:m3u8|mp4|flv)(?:\?[^\s"'<>\\]*)?""",
        RegexOption.IGNORE_CASE,
    )

    private fun firstMediaInHtml(html: String): String? =
        MEDIA_IN_HTML.find(html)?.value?.replace("\\/", "/")

    private fun guessPlaylist(page: String): String? {
        val u = page.substringBefore('#').substringBefore('?')
        if (!u.contains("/play/")) return null
        val head = u.substringBefore("/play/")
        val vid = u.substringAfter("/play/").substringBefore('/')
        if (vid.isBlank()) return null
        return "$head/play/$vid/index.m3u8"
    }

    /** 有的站把第一个 ? 写成了 &，跟着媒体扩展名的那个换回来 */
    private fun fixAmp(u: String): String =
        u.replace(Regex("""(\.(?:m3u8|mp4|flv|ts))&""", RegexOption.IGNORE_CASE), "$1?")

    private fun kindOf(u: String): String {
        val s = u.lowercase()
        return when {
            s.contains(".m3u8") -> "HLS"
            s.contains(".mp4") -> "MP4"
            s.contains(".flv") -> "FLV"
            s.contains(".ts") -> "TS"
            else -> ""
        }
    }

    /** 自签名直链（鉴权参数在 URL 里）带 Referer 反而 404，起播前主动剔除 */
    private val SIGNED = listOf(
        "x-amz-", "x-cos-", "dis_k=", "dis_t=", "auth_key=", "sign=", "signature=",
    )

    private fun headersFor(streamUrl: String, referer: String): Map<String, String> {
        val low = streamUrl.lowercase()
        if (SIGNED.any { low.contains(it) }) return emptyMap()
        val h = LinkedHashMap<String, String>()
        h["User-Agent"] = KzHttp.UA
        if (referer.isNotBlank()) h["Referer"] = referer
        return h
    }
}
