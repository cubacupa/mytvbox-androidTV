package com.cubacupa.mytvbox

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/**
 * 站点自检：对指定站点跑一遍 home -> category -> detail -> player，结果落到 dbg/probe.json。
 * 只用于开发期定位「哪个站真的能出片」，不参与正常播放流程。
 */
object ProbeRunner {

    private const val LIMIT_TOTAL_MS = 22_000L

    suspend fun run(cfg: TvConfig, keys: List<String>, outDir: File, query: String = "") = withContext(Dispatchers.IO) {
        val sem = Semaphore(4)
        val sites = keys.mapNotNull { k -> cfg.sites.firstOrNull { it.key == k && it.spiderClass != null } }
        val rows = coroutineScope {
            sites.map { site ->
                async {
                    sem.withPermit { probeSite(site, query) }
                }
            }.awaitAll()
        }
        outDir.mkdirs()
        val arr = JSONArray()
        rows.forEach { arr.put(it) }
        File(outDir, "probe.json").writeText(arr.toString(2))
        rows.forEach {
            android.util.Log.i(
                "Probe",
                "${it.optString("key")} home=${it.optInt("home")} cat=${it.optInt("cat")} " +
                    "detail=${it.optString("detail")} play=${it.optString("play").take(60)} err=${it.optString("err").take(50)}",
            )
        }
    }

    /** 搜片名 -> 详情 -> 播放地址 -> 真拉流，一条龙验证这个站能不能用 */
    private suspend fun probeSearch(
        site: Site, clazz: String, ext: String?, query: String, row: JSONObject,
    ): JSONObject {
        var t0 = System.currentTimeMillis()
        val list = withTimeout(15_000) { SpiderEngine.search(clazz, query, ext) }
        row.put("searchMs", System.currentTimeMillis() - t0)
        row.put("search", list.size)
        val hit = list.firstOrNull { it.name.contains(query.take(4)) } ?: list.firstOrNull()
        if (hit == null) return row.put("err", "搜不到")
        row.put("vod", hit.name)
        row.put("vodId", hit.id)
        t0 = System.currentTimeMillis()
        val d = withTimeout(15_000) { SpiderEngine.detail(clazz, hit.id, ext) }
        row.put("detailMs", System.currentTimeMillis() - t0)
        row.put("detail", d?.lines?.size ?: 0)
        if (d == null || !d.hasPlay) return row.put("err", "无线路")
        t0 = System.currentTimeMillis()
        val pr = withTimeout(15_000) { SpiderEngine.play(clazz, d.playFlag, d.playUrls[0], ext) }
        row.put("playMs", System.currentTimeMillis() - t0)
        row.put("play", pr.url.take(120))
        row.put("parse", pr.parse)
        if (pr.url.startsWith("http")) {
            row.put("fetch", try { fetchHead(pr.url) } catch (e: Throwable) { "ERR " + e.message })
        }
        return row
    }

    /** 真拉一次流，判断返回的是 m3u8/ts 还是错误页 */
    private fun fetchHead(url: String): String {
        val req = okhttp3.Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 Chrome/122 Mobile Safari/537.36")
            .header("Range", "bytes=0-512")
            .build()
        val client = okhttp3.OkHttpClient.Builder()
            .callTimeout(12, java.util.concurrent.TimeUnit.SECONDS)
            .build()
        client.newCall(req).execute().use { resp ->
            val body = resp.body?.string().orEmpty()
            val head = body.take(60).replace("\n", " ").replace("\r", " ")
            return "HTTP${resp.code} ${body.length}B | $head"
        }
    }

    private suspend fun probeSite(site: Site, query: String = ""): JSONObject {
        val row = JSONObject()
        row.put("key", site.key)
        row.put("name", site.name)
        row.put("api", site.api)
        val clazz = site.spiderClass ?: return row.put("err", "no class")
        val ext = site.ext
        var t0 = System.currentTimeMillis()
        try {
            if (query.isNotBlank()) return probeSearch(site, clazz, ext, query, row)
            val home = withTimeout(LIMIT_TOTAL_MS) { SpiderEngine.home(clazz, ext) }
            row.put("homeMs", System.currentTimeMillis() - t0)
            row.put("home", home.videos.size)
            row.put("cats", home.categories.size)
            row.put("cat0", home.categories.firstOrNull()?.let { "${it.id}/${it.name}" } ?: "")

            var vod = home.videos.firstOrNull { it.name.isNotBlank() }
            if (vod == null || vod.playUrls.isEmpty()) {
                val tid = home.categories.firstOrNull()?.id
                if (tid != null) {
                    t0 = System.currentTimeMillis()
                    val catList = withTimeout(LIMIT_TOTAL_MS) { SpiderEngine.category(clazz, tid, "1", ext) }
                    row.put("catMs", System.currentTimeMillis() - t0)
                    row.put("cat", catList.size)
                    if (vod == null) vod = catList.firstOrNull { it.name.isNotBlank() }
                }
            }
            if (vod == null) return row.put("err", "无片单")

            row.put("vod", vod.name)
            row.put("vodId", vod.id)
            row.put("listPlay", vod.playUrls.size)

            var playUrls = vod.playUrls
            var flag = vod.playFlag
            if (playUrls.isEmpty()) {
                t0 = System.currentTimeMillis()
                val d = try {
                    withTimeout(15_000) { SpiderEngine.detail(clazz, vod.id, ext) }
                } catch (e: Throwable) {
                    row.put("detailErr", e.message?.take(60) ?: e.javaClass.simpleName)
                    null
                }
                row.put("detailMs", System.currentTimeMillis() - t0)
                if (d != null) {
                    row.put("detail", d.playUrls.size)
                    row.put("detailFlag", d.playFlag)
                    playUrls = d.playUrls
                    flag = d.playFlag
                }
            }
            if (playUrls.isEmpty()) return row.put("play", "NO_URL")

            t0 = System.currentTimeMillis()
            val pr = withTimeout(15_000) { SpiderEngine.play(clazz, flag, playUrls[0], ext) }
            row.put("playMs", System.currentTimeMillis() - t0)
            row.put("play", pr.url.take(120))
            row.put("parse", pr.parse)
            if (pr.url.startsWith("http")) {
                try {
                    row.put("fetch", fetchHead(pr.url))
                } catch (e: Throwable) {
                    row.put("fetch", "ERR " + (e.message ?: e.javaClass.simpleName).take(50))
                }
            }
        } catch (e: Throwable) {
            var t: Throwable? = e
            val sb = StringBuilder()
            while (t != null && sb.length < 160) {
                if (sb.isNotEmpty()) sb.append(" <- ")
                sb.append(t.javaClass.simpleName).append(':').append(t.message ?: "")
                t = t.cause
            }
            row.put("err", sb.toString().take(160))
        }
        return row
    }
}
