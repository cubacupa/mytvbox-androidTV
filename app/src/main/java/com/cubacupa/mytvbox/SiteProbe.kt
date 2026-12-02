package com.cubacupa.mytvbox

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * 多镜像站（ext 里是 `{"site":["https://a","https://b"]}`）先花几秒探活，
 * 只把连得上的镜像交给 spider：spider 内部切镜像没有超时，一个死镜像能把它吊死十几秒。
 * 全挂就判死，连 spider 都不叫。单镜像 / 非此形态的站原样放行。
 *
 * 电视端（SearchActivity）与手机端（MobileSearchActivity）共用，探活结果缓存 10 分钟。
 */
object SiteProbe {

    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) " +
        "AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0.0.0 Safari/537.36"

    /** key=url，value=ok to 时间戳 */
    private val cache = ConcurrentHashMap<String, Pair<Boolean, Long>>()

    private val client by lazy {
        OkHttpClient.Builder()
            .connectTimeout(3, TimeUnit.SECONDS)
            .readTimeout(3, TimeUnit.SECONDS)
            .callTimeout(4, TimeUnit.SECONDS)
            .followRedirects(true)
            .build()
    }

    sealed class Result {
        /** 不用改：单镜像、非此形态，或镜像全活 */
        object None : Result()
        /** 镜像全挂 */
        object Dead : Result()
        /** 换成活着的镜像（最多留 2 个） */
        data class Live(val ext: String) : Result()
    }

    suspend fun check(site: Site): Result = withContext(Dispatchers.IO) {
        if (site.spiderClass == null) return@withContext Result.None
        val ext = site.ext ?: return@withContext Result.None
        if (!ext.contains("\"site\"")) return@withContext Result.None
        val obj = runCatching { JSONObject(ext) }.getOrNull() ?: return@withContext Result.None
        val arr = obj.optJSONArray("site") ?: return@withContext Result.None
        val urls = (0 until arr.length())
            .map { arr.optString(it).trim() }
            .filter { it.startsWith("http") }
        if (urls.size <= 1) return@withContext Result.None
        val live = coroutineScope {
            urls.map { u -> async { u to alive(u) } }.map { it.await() }
        }.filter { it.second }.map { it.first }
        when {
            live.isEmpty() -> Result.Dead
            live.size == urls.size -> Result.None
            else -> {
                val keep = JSONArray()
                live.take(2).forEach { keep.put(it) }
                runCatching { obj.put("site", keep); Result.Live(obj.toString()) }
                    .getOrDefault(Result.None)
            }
        }
    }

    private fun alive(url: String): Boolean {
        val now = System.currentTimeMillis()
        cache[url]?.let { (ok, at) -> if (now - at < 10 * 60_000L) return ok }
        val ok = runCatching {
            val req = Request.Builder().url(url).header("User-Agent", UA).build()
            client.newCall(req).execute().use { it.code in 200..599 }
        }.getOrDefault(false)
        cache[url] = ok to now
        Trace.i("search", "探活 $url -> $ok")
        return ok
    }
}
