package com.cubacupa.mytvbox

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 资源站体检：只发一次 GET、只看响应头，2xx 就算通，立刻关掉连接。
 * 不下载正文、不解析内容、不隐藏站点；结果只在列表上显示耗时或原因。
 *
 * 内存缓存：成功 10 分钟、失败 2 分钟，重启即清空；并发 8，单地址 7 秒超时。
 */
object SourceProbe {

    data class Result(
        val url: String,
        val ok: Boolean,
        val ms: Long,
        val reason: String,
        val ts: Long,
    )

    private const val OK_TTL = 10 * 60 * 1000L
    private const val BAD_TTL = 2 * 60 * 1000L
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    private val cache = ConcurrentHashMap<String, Result>()

    private val client = OkHttpClient.Builder()
        .connectTimeout(7, TimeUnit.SECONDS)
        .readTimeout(7, TimeUnit.SECONDS)
        .callTimeout(7, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    @Volatile
    private var running = false

    fun isRunning(): Boolean = running

    /** 过期就删掉并返回 null，表示没测过 */
    fun result(url: String): Result? {
        val r = cache[url] ?: return null
        val ttl = if (r.ok) OK_TTL else BAD_TTL
        if (System.currentTimeMillis() - r.ts > ttl) {
            cache.remove(url, r)
            return null
        }
        return r
    }

    /**
     * 一个站点真正要体检的地址。
     * type=1/cms 直接用 api；type=3 spider 的 api 是 csp_Xxx 不是网址，
     * 真实站点在 ext 的 site 字段里；kazumi/builtin 这类伪地址没有可测目标。
     */
    fun targetOf(site: Site): String {
        val api = site.api.trim()
        if (api.startsWith("http", true)) return api
        if (api.startsWith("csp_") || site.isSpider) {
            val ext = site.ext ?: return ""
            return try {
                val o = org.json.JSONObject(ext)
                // spider 的站点地址可能是字符串，也可能是备用地址数组；取第一个能 GET 的
                for (key in arrayOf("site", "url", "host")) {
                    val s = firstHttp(o.opt(key))
                    if (s.isNotBlank()) return s
                }
                ""
            } catch (_: Throwable) {
                ""
            }
        }
        return ""
    }

    private fun firstHttp(v: Any?): String {
        if (v is String) return v.trim().takeIf { it.startsWith("http", true) } ?: ""
        if (v is org.json.JSONArray) {
            for (i in 0 until v.length()) {
                val s = firstHttp(v.opt(i))
                if (s.isNotBlank()) return s
            }
        }
        return ""
    }

    /** 站点当前显示用的体检标签：spider 站按其 ext.site 的结果显示 */
    fun labelOf(site: Site): String = label(targetOf(site))

    /** 0 通过 / 1 失败 / 2 未测 */
    fun rankOf(site: Site): Int = if (targetOf(site).isBlank()) 2 else rank(targetOf(site))

    fun label(url: String): String {
        val r = result(url) ?: return ""
        return if (r.ok) "${r.ms}ms" else r.reason
    }

    /** 0 通过 / 1 失败 / 2 未测 */
    fun rank(url: String): Int {
        val r = result(url) ?: return 2
        return if (r.ok) 0 else 1
    }

    suspend fun run(
        targets: List<String>,
        onProgress: ((done: Int, total: Int, url: String) -> Unit)? = null,
    ) = withContext(Dispatchers.IO) {
        if (running) return@withContext
        running = true
        try {
            // 非 http 的伪地址（builtin:// / kazumi://）不发请求；去重；已有有效缓存的跳过
            val todo = targets.filter { it.startsWith("http", true) }
                .distinct()
                .filter { result(it) == null }
            if (todo.isEmpty()) {
                onProgress?.invoke(0, 0, "")
                return@withContext
            }
            val done = java.util.concurrent.atomic.AtomicInteger(0)
            onProgress?.invoke(0, todo.size, "")
            val sem = Semaphore(8)
            coroutineScope {
                todo.forEach { url ->
                    launch(Dispatchers.IO) {
                        sem.withPermit {
                            cache[url] = probe(url)
                            onProgress?.invoke(done.incrementAndGet(), todo.size, url)
                        }
                    }
                }
            }
        } finally {
            running = false
        }
    }

    private fun probe(url: String): Result {
        val start = System.currentTimeMillis()
        return try {
            val req = Request.Builder()
                .url(url)
                .header("User-Agent", UA)
                .header("Accept", "*/*")
                .get()
                .build()
            client.newCall(req).execute().use { resp ->
                // 只看头，绝不读 body；use 会关掉 response，避免占满连接池
                val code = resp.code
                val ms = System.currentTimeMillis() - start
                val ok = code in 200..299
                Result(url, ok, ms, if (ok) "" else statusReason(code), System.currentTimeMillis())
            }
        } catch (e: Throwable) {
            Result(
                url,
                false,
                System.currentTimeMillis() - start,
                errorReason(e),
                System.currentTimeMillis(),
            )
        }
    }

    private fun statusReason(code: Int): String = when (code) {
        401, 403 -> "需要授权（403）"
        404, 410 -> "地址失效（404）"
        in 500..599 -> "服务器错误（502）"
        else -> "HTTP $code"
    }

    private fun errorReason(e: Throwable): String {
        val m = (e.message ?: "").lowercase()
        return when {
            m.contains("timeout") || m.contains("timed out") -> "连接超时"
            m.contains("dns") || m.contains("host") || m.contains("name resolution") -> "域名解析失败"
            m.contains("certificate") || m.contains("ssl") || m.contains("tls") -> "证书校验失败"
            m.contains("refused") || m.contains("connect") || m.contains("network") -> "连不上服务器"
            m.isBlank() -> "无法发起请求"
            e is IllegalArgumentException -> "无法发起请求"
            else -> "连接失败"
        }
    }
}
