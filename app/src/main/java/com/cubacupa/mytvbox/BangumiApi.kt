package com.cubacupa.mytvbox

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import org.json.JSONTokener
import java.io.File
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import java.util.concurrent.TimeUnit

/**
 * Bangumi 每日放送（番剧周历）。
 *
 * 网络现实：bgm.tv 名下域名在国内基本被 DNS 污染，直连必失败，所以默认走 Kazumi 的镜像
 * api.kazumi.fyi，官方两个留作备用。封面走 wsrv.nl 代理（lain.bgm.tv 直连拉不到图）。
 *
 * 镜像给的是「整季按星期分组」：{"1":[{"subject":{...}}], ..., "7":[...]}。
 * 官方 /calendar 是本周七天、结构不同，所以解析做成宽容的：先认出数组，
 * 再看元素是「星期容器」还是「单条番剧」，单条按 air_weekday 归组。
 */
object BangumiApi {

    private const val IMG_PROXY = "https://images.weserv.nl/?url="
    /** 缩到 300 宽并压成 jpg：一屏海报墙实际用不到原图，体积差 10 倍 */
    private const val IMG_OPTS = "&w=300&output=jpg&q=72"
    private const val DISK_NAME = "bangumi_week.json"
    private const val DISK_TTL = 6 * 60 * 60 * 1000L
    private const val MEM_TTL = 10 * 60 * 1000L

    val WEEK_CN = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(40, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    data class BgmItem(
        val id: Long,
        val name: String,
        val original: String,
        val cover: String,
        val score: Double,
        val eps: Int,
        val summary: String,
        /** 1 = 周一 … 7 = 周日 */
        val weekday: Int,
        val airDate: String,
    ) {
        /** 跨站找片用的基准名：中文名优先，没有就用原名 */
        val searchName: String get() = name.ifBlank { original }
    }

    data class BgmDay(val weekday: Int, val label: String, val items: List<BgmItem>)

    /** 今天是一周的第几天（1 = 周一 … 7 = 周日）。Calendar 里周日是 1。 */
    fun todayWeekday(): Int = ((Calendar.getInstance().get(Calendar.DAY_OF_WEEK) + 5) % 7) + 1

    private var mem: List<BgmDay>? = null
    private var memAt = 0L

    /** 周历；force=true 跳过内存与磁盘缓存（「刷新」按钮） */
    suspend fun week(ctx: Context, force: Boolean = false): List<BgmDay> = withContext(Dispatchers.IO) {
        if (!force) {
            val m = mem
            if (m != null && System.currentTimeMillis() - memAt < MEM_TTL) return@withContext m
            disk(ctx)?.let {
                mem = it
                memAt = System.currentTimeMillis()
                return@withContext it
            }
        }
        val body = fetchAny() ?: return@withContext (mem ?: emptyList())
        val days = try {
            parse(body)
        } catch (_: Throwable) {
            emptyList()
        }
        if (days.isNotEmpty()) {
            mem = days
            memAt = System.currentTimeMillis()
            saveDisk(ctx, body)
        }
        days
    }

    // ---------------- 网络 ----------------

    private fun seasonQuery(): String {
        val cal = Calendar.getInstance()
        val y = cal.get(Calendar.YEAR)
        val qStart = (cal.get(Calendar.MONTH) / 3) * 3
        val start = Calendar.getInstance().apply {
            clear()
            set(y, qStart, 1)
        }
        val end = Calendar.getInstance().apply {
            clear()
            set(y, qStart + 3, 0)
        }
        val f = SimpleDateFormat("yyyy-MM-dd", Locale.US)
        return "?start=${f.format(start.time)}&end=${f.format(end.time)}"
    }

    private fun candidates(): List<String> = listOf(
        "https://api.kazumi.fyi/kazumi/v1/calendar/season${seasonQuery()}",
        "https://api.bgm.tv/calendar",
        "https://next.bgm.tv/p1/calendar",
    )

    private fun fetchAny(): String? {
        for (u in candidates()) {
            val body = fetch(u)
            if (!body.isNullOrBlank() && body.trimStart().startsWith("{")) return body
            if (!body.isNullOrBlank() && body.trimStart().startsWith("[")) return body
        }
        return null
    }

    private fun fetch(url: String): String? = try {
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) Chrome/120.0.0.0")
            .header("Accept", "application/json")
            .build()
        client.newCall(req).execute().use { r ->
            if (r.isSuccessful) r.body?.string() else null
        }
    } catch (_: Throwable) {
        null
    }

    // ---------------- 磁盘缓存 ----------------

    private fun diskFile(ctx: Context) = File(ctx.cacheDir, DISK_NAME)

    private fun disk(ctx: Context): List<BgmDay>? {
        val f = diskFile(ctx)
        if (!f.isFile || f.length() <= 0) return null
        if (System.currentTimeMillis() - f.lastModified() > DISK_TTL) return null
        return try {
            parse(f.readText()).takeIf { it.isNotEmpty() }
        } catch (_: Throwable) {
            null
        }
    }

    private fun saveDisk(ctx: Context, body: String) {
        runCatching {
            val f = diskFile(ctx)
            f.writeText(body)
            f.setLastModified(System.currentTimeMillis())
        }
    }

    // ---------------- 解析 ----------------

    private fun parse(body: String): List<BgmDay> {
        val root = JSONTokener(body).nextValue()
        val days = arrayOfNulls<MutableList<BgmItem>>(7)
        for (i in 0 until 7) days[i] = mutableListOf()

        fun put(item: BgmItem) {
            val d = item.weekday.coerceIn(1, 7)
            days[d - 1]?.add(item)
        }

        fun walk(node: Any?) {
            when (node) {
                is JSONArray -> for (i in 0 until node.length()) walk(node.opt(i))
                is JSONObject -> {
                    // 单条：有 subject/id 又有放送日就是一部番
                    val sub = node.optJSONObject("subject")
                    val single = sub ?: node.takeIf { it.has("name") && (it.has("air_weekday") || it.has("date")) }
                    if (single != null) {
                        itemOf(single)?.let { put(it) }
                        return
                    }
                    // 星期容器：{"weekday":{...},"items":[...]}
                    val wd = node.optJSONObject("weekday")
                    val idNum = node.optInt("weekday_id", 0)
                        .takeIf { it in 1..7 }
                        ?: wd?.optInt("id", 0)?.takeIf { it in 1..7 }
                    val items = node.optJSONArray("items")
                    if (items != null) {
                        val fixed = idNum
                        if (fixed != null) {
                            for (i in 0 until items.length()) {
                                val o = items.optJSONObject(i) ?: continue
                                (itemOf(o, fixed) ?: itemOf(o.optJSONObject("subject") ?: o, fixed))
                                    ?.let { put(it) }
                            }
                        } else {
                            for (i in 0 until items.length()) walk(items.opt(i))
                        }
                        return
                    }
                    // 键是 1..7 的分组
                    for (i in 1..7) {
                        val arr = node.optJSONArray(i.toString()) ?: continue
                        for (k in 0 until arr.length()) {
                            val o = arr.optJSONObject(k) ?: continue
                            (itemOf(o.optJSONObject("subject") ?: o, i))?.let { put(it) }
                        }
                    }
                    // 包了一层 data/list
                    node.optJSONObject("data")?.let { if (it !== node) walk(it) }
                    node.optJSONArray("list")?.let { walk(it) }
                }
            }
        }
        walk(root)

        return (1..7).map { wd ->
            BgmDay(wd, WEEK_CN[wd - 1], days[wd - 1].orEmpty().distinctBy { it.id }.sortedByDescending { it.score })
        }
    }

    private fun itemOf(o: JSONObject?, weekdayHint: Int = 0): BgmItem? {
        if (o == null) return null
        val id = o.optLong("id", 0L)
        val nameCn = o.optString("nameCN").ifBlank { o.optString("name_cn") }
        val name = nameCn.ifBlank { o.optString("name") }
        if (name.isBlank()) return null
        val wd = o.optInt("air_weekday", 0).takeIf { it in 1..7 }
            ?: weekdayHint.takeIf { it in 1..7 }
            ?: 0
        if (wd == 0) return null
        val images = o.optJSONObject("images")
        val raw = images?.optString("large").orEmpty()
            .ifBlank { images?.optString("common").orEmpty() }
            .ifBlank { images?.optString("grid").orEmpty() }
            .ifBlank { o.optString("image") }
        val rating = o.optJSONObject("rating")
        val score = rating?.optDouble("score", 0.0) ?: o.optDouble("score", 0.0)
        val eps = o.optInt("eps", 0).takeIf { it > 0 }
            ?: o.optInt("total_episodes", 0).takeIf { it > 0 }
            ?: 0
        val summary = o.optString("summary").replace(Regex("\\s+"), " ").trim()
        return BgmItem(
            id = id,
            name = name,
            original = o.optString("name"),
            cover = proxy(raw),
            score = if (score.isNaN()) 0.0 else score,
            eps = eps,
            summary = if (summary.length > 200) summary.take(200) else summary,
            weekday = wd,
            airDate = o.optString("date").ifBlank { o.optString("air_date") },
        )
    }

    /**
     * 图片代理：url 参数里不能直接带 ? & =，会被当成外层参数截断，所以整串编码一次。
     * 走代理的原因：接口给的图床是 api.bgm.tv，国内 DNS 已经污染，直连必超时。
     *
     * 域名用 images.weserv.nl 而不是短域名 wsrv.nl —— 同一张图同参数实测，
     * 短域名在国内经常 20 秒还收不完，长域名 1~7 秒能出。
     *
     * 必须带缩图参数：原图 256KB，在只能跑到 1~20KB/s 的线路上永远拉不完，
     * 缩到 300 宽后单张 20~30KB，一屏十几张才可能陆续出图。
     */
    private fun proxy(url: String): String {
        val u = url.trim()
        if (u.isEmpty() || u.contains("weserv.nl") || u.contains("wsrv.nl")) return u
        val bare = u.removePrefix("https://").removePrefix("http://").trimStart('/')
        if (bare.isEmpty()) return u
        return IMG_PROXY + android.net.Uri.encode("https://$bare") + IMG_OPTS
    }

    fun ageText(): String {
        val m = mem ?: return "未加载"
        val at = memAt
        if (at <= 0L) return "已缓存"
        val min = ((System.currentTimeMillis() - at) / 60000L).coerceAtLeast(0)
        val f = SimpleDateFormat("HH:mm", Locale.getDefault())
        return if (min < 1) "刚刚更新" else "${f.format(Date(at))} 更新"
    }
}
