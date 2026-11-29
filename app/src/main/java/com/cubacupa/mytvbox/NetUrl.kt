package com.cubacupa.mytvbox

/**
 * catvod 的 URL 约定：`<url>@Referer=<ref>@User-Agent=<ua>`
 * @ 之后是逐条请求头，不是 URL 的一部分。直接拿去请求会 404。
 */
data class NetUrl(val url: String, val headers: Map<String, String> = emptyMap()) {

    companion object {
        fun parse(raw: String): NetUrl {
            val s = raw.trim()
            if (s.isEmpty()) return NetUrl("")
            if (!s.contains('@')) return NetUrl(s)
            val parts = s.split("@")
            val url = parts[0]
            if (!url.startsWith("http")) return NetUrl(s)
            val headers = LinkedHashMap<String, String>()
            for (i in 1 until parts.size) {
                val p = parts[i]
                val eq = p.indexOf('=')
                if (eq <= 0) continue
                val k = p.substring(0, eq).trim()
                val v = p.substring(eq + 1).trim()
                if (k.isNotEmpty() && v.isNotEmpty()) headers[k] = v
            }
            return NetUrl(url, headers)
        }
    }
}

/**
 * 直播线路体检器。
 *
 * 探测姿势（这份源里 gslb 型网关占大头，姿势错会误判一半以上）：
 *   1. GET（不要 HEAD：部分网关不认）、跟重定向、记录最终 URL；
 *   2. playlist 按 /\r?\n/ 分行，每行 strip 掉 \r（bfgd 用 CRLF，不处理会 Malformed URL）；
 *   3. 分片是相对路径时，base 必须用「重定向后的最终 URL」——gslb 双跳 + 时效 token，
 *      拿原始 URL 拼出来全是 404。ExoPlayer 原生就这么干，所以真实播放不受影响，
 *      只有自己写的体检器会栽；
 *   4. 分片请求带 Range: bytes=0-4095，拿到 200/206 且有字节即判活（直播分片单段 1~4MB，别下整段）；
 *   5. 超时放宽到 15s：gslb 双跳 + token 生成慢，跨海源 3~8s 首包；
 *   6. 健康状态分钟级变化：成功缓存 30 分钟，失败只缓存 5 分钟。
 */
object StreamProbe {
    private val client = okhttp3.OkHttpClient.Builder()
        .connectTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
        .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private const val UA = "Mozilla/5.0"
    private const val RANGE = "bytes=0-4095"

    /** kind: HLS / MP4 / TS / HTML / OTHER / ERR */
    data class Check(val kind: String, val head: String)

    /** 分片级探测结果缓存：url -> (是否可播, 时间戳) */
    private val cache = HashMap<String, Pair<Boolean, Long>>()
    private const val OK_TTL = 30 * 60_000L
    private const val BAD_TTL = 5 * 60_000L

    private fun cached(url: String): Boolean? {
        val hit = cache[url] ?: return null
        val ttl = if (hit.first) OK_TTL else BAD_TTL
        return if (System.currentTimeMillis() - hit.second < ttl) hit.first else null
    }

    /**
     * 这条线路能不能真的出画面：playlist 能拉 + 第一个分片能拉到字节。
     * 只判 playlist 会把「清单 200、分片在另一台 CDN 上已死」的线路记成能播。
     */
    fun playable(url: String): Boolean {
        cached(url)?.let { return it }
        val ok = playableNoCache(url)
        cache[url] = ok to System.currentTimeMillis()
        if (cache.size > 400) cache.clear()   // 简单防膨胀
        return ok
    }

    private fun playableNoCache(url: String): Boolean {
        return try {
            val resp = client.newCall(
                okhttp3.Request.Builder().url(url).header("User-Agent", UA).build(),
            ).execute()
            val finalUrl = resp.request.url.toString()
            resp.use { r ->
                if (!r.isSuccessful) return false
                val head = r.peekBody(4096).string()
                when {
                    head.contains("#EXTM3U") -> probeHls(finalUrl)
                    // TS 直播流：头部 sync byte 0x47
                    head.isNotEmpty() && head.toByteArray()[0] == 0x47.toByte() -> true
                    head.substringOrNull(4)?.contains("ftyp") == true -> true
                    else -> false
                }
            }
        } catch (_: Throwable) {
            false
        }
    }

    /** playlist 已确认是 HLS：按最终 URL 为 base 找第一个分片，拉 4KB 验证 */
    private fun probeHls(finalUrl: String): Boolean {
        return try {
            val text = client.newCall(
                okhttp3.Request.Builder().url(finalUrl).header("User-Agent", UA).build(),
            ).execute().use { it.body?.string().orEmpty() }
            // 逐行 strip 掉 \r：bfgd 这类源用 CRLF，不处理会 Malformed URL
            val seg = text.split(Regex("\\r?\\n"))
                .map { it.trim() }
                .firstOrNull { it.isNotEmpty() && !it.startsWith("#") }
                ?: return true   // master playlist：只有子清单 URL，不再下钻
            val segUrl = java.net.URI(finalUrl).resolve(seg).toString()
            client.newCall(
                okhttp3.Request.Builder().url(segUrl)
                    .header("User-Agent", UA)
                    .header("Range", RANGE)
                    .build(),
            ).execute().use { r ->
                r.isSuccessful && r.body?.bytes()?.isNotEmpty() == true
            }
        } catch (_: Throwable) {
            false
        }
    }

    private fun String.substringOrNull(start: Int): String? =
        if (length > start) substring(start) else null

    fun check(url: String, headers: Map<String, String>, withRange: Boolean = true): Check {
        return try {
            val b = okhttp3.Request.Builder().url(url)
            if (withRange) b.header("Range", "bytes=0-1024")
            headers.forEach { (k, v) -> b.header(k, v) }
            client.newCall(b.build()).execute().use { r ->
                val bytes = r.body?.bytes() ?: ByteArray(0)
                val text = String(bytes, Charsets.ISO_8859_1).take(600)
                val kind = when {
                    !r.isSuccessful && bytes.isEmpty() -> "ERR"
                    text.contains("#EXTM3U") -> "HLS"
                    bytes.isNotEmpty() && bytes[0] == 0x47.toByte() -> "TS"
                    text.length > 8 && text.substring(4).contains("ftyp") -> "MP4"
                    text.trimStart().startsWith("<") || text.contains("<html", true) -> "HTML"
                    else -> "OTHER"
                }
                Check(kind, "HTTP${r.code} $kind ${text.take(40).replace("\n", " ")}")
            }
        } catch (e: Throwable) {
            Check("ERR", (e.message ?: e.javaClass.simpleName).take(60))
        }
    }
}
