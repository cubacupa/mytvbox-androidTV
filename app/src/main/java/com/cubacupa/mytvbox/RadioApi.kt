package com.cubacupa.mytvbox

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.io.File
import java.util.concurrent.TimeUnit

data class RadioStation(
    val sid: String,
    val name: String,
    /** 原始细分类：中文流行 / 交通 / 综合… */
    val cat: String,
    /** 地区：北京 / 国家台 / 空 */
    val loc: String,
    val country: String,
    val logo: String,
    /** 直播流，按顺序试 */
    val streams: List<String>,
)

/**
 * 网络电台库。
 *
 * 数据源是一份公开电台总表（2221 套台，每条带分类、地区、台标、多条直播流）。
 * 整表 1.2MB，一次拉完本地缓存 7 天，进页面不再等网络——按台一个个查要几百次请求，
 * 电视上光等就是几十秒，而直播流本来就自带多条线路，一次拿全反而更稳。
 *
 * 分类不做二次整理：源的 category 是「中文流行 / 交通 / 综合 / 欧美流行」这种细类，
 * 界面上归并成 音乐 / 交通 / 综合 / 国外 / 其他（见 groupOf）。
 */
object RadioApi {

    private const val URL_ALL = "https://cooltv.top/radio_public.json"
    private const val BASE = "https://cooltv.top"
    private const val CACHE = "radio_cache.json"
    /** 内置兜底表：上游总表对部分网络直接 403，没缓存又拉不到时用它 */
    private const val ASSET = "radio_public.json"
    /** 电台表变化不快，7 天足够 */
    private const val FRESH_MS = 7L * 24 * 3600 * 1000

    const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/120.0 Safari/537.36"

    /** 聚合表里失效的台用公开直链顶上：上海交通广播的 4 条 cooltv 地址全 403 */
    private val STREAM_FIX = mapOf(
        "上海交通广播" to "https://lhttp-hw.qtfm.cn/live/266/64k.mp3",
    )

    val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(60, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    @Volatile
    private var arr: List<RadioStation> = emptyList()
    @Volatile
    private var loadedAt = 0L

    private fun cacheFile(ctx: Context) = File(ctx.cacheDir, CACHE)

    /** 读本地缓存到内存（进页面先有列表，不用等网络）；连缓存都没有就用内置表 */
    fun init(ctx: Context) {
        if (arr.isNotEmpty()) return
        val f = cacheFile(ctx)
        if (f.exists()) {
            try {
                arr = parse(f.readText())
                loadedAt = f.lastModified()
            } catch (_: Throwable) {
            }
        }
        ensureAsset(ctx)
    }

    /**
     * 用内置表顶上。只在内存里没有电台时生效，且不写 loadedAt——
     * 这样 `isFresh()` 永远是 false，下次进页面照旧去拉上游，一旦拉到就整表替换。
     */
    private fun ensureAsset(ctx: Context): Boolean {
        if (arr.isNotEmpty()) return true
        return runCatching {
            val list = parse(ctx.assets.open(ASSET).bufferedReader().use { it.readText() })
            if (list.isEmpty()) false else {
                arr = list
                loadedAt = 0L
                true
            }
        }.getOrDefault(false)
    }

    /** 内置表还是网络表：界面据此决定要不要显示「几天前更新」 */
    fun isBuiltin() = arr.isNotEmpty() && loadedAt <= 0L

    fun has() = arr.isNotEmpty()
    fun list(): List<RadioStation> = arr
    fun count() = arr.size

    fun isFresh() = loadedAt > 0 && System.currentTimeMillis() - loadedAt < FRESH_MS

    fun ageText(): String {
        if (loadedAt <= 0) return ""
        val h = (System.currentTimeMillis() - loadedAt) / 3600000
        return when {
            h < 1 -> "刚刚更新"
            h < 24 -> "$h 小时前更新"
            else -> "${h / 24} 天前更新"
        }
    }

    /**
     * 拉整表并落盘。force=false 时缓存还新鲜就直接跳过。
     * 返回空串表示成功，否则是给界面看的错误文案。
     */
    suspend fun load(ctx: Context, force: Boolean): String = withContext(Dispatchers.IO) {
        if (!force && has() && isFresh()) return@withContext ""
        try {
            val req = Request.Builder().url(URL_ALL).header("User-Agent", UA)
                .header("Referer", "$BASE/").build()
            val text = client.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return@withContext fallback(ctx, "HTTP ${r.code}")
                r.body?.string().orEmpty()
            }
            val list = parse(text)
            if (list.isEmpty()) return@withContext fallback(ctx, "电台表为空")
            arr = list
            loadedAt = System.currentTimeMillis()
            try {
                cacheFile(ctx).writeText(text)
            } catch (_: Throwable) {
            }
            ""
        } catch (e: Throwable) {
            fallback(ctx, e.message ?: "网络错误")
        }
    }

    /** 拉不到就退到内置表：有表可用只提示一句，连内置表都读不到才把原始原因抛给界面 */
    private fun fallback(ctx: Context, why: String): String =
        if (ensureAsset(ctx)) "电台源暂不可用（$why），先用本地电台库" else why

    private fun parse(json: String): List<RadioStation> {
        val arr = JSONObject(json).optJSONArray("data") ?: return emptyList()
        val out = mutableListOf<RadioStation>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("name").trim()
            if (name.isEmpty()) continue
            val streams = mutableListOf<String>()
            o.optString("stream_url").split(";").forEach { raw ->
                val u = fullUrl(raw)
                if (u.isNotEmpty() && !streams.contains(u)) streams.add(u)
            }
            // shazam 强制流顶到首位
            val alt = fullUrl(o.optJSONObject("shazam")?.optString("stream").orEmpty())
            if (alt.isNotEmpty() && !streams.contains(alt)) streams.add(0, alt)
            STREAM_FIX[name]?.let { fix ->
                streams.removeAll { it == fix }
                streams.add(0, fix)
            }
            // 没有可用流的台直接丢掉，点不开的台最烦人
            val good = streams.filterNot { it.contains("cooltv.top/proxy") }
            if (good.isEmpty()) continue
            out.add(
                RadioStation(
                    sid = o.optString("sid").trim().ifEmpty { name },
                    name = name,
                    cat = o.optString("category").trim(),
                    loc = o.optString("location").trim(),
                    country = o.optString("country").trim(),
                    logo = o.optString("logo").trim(),
                    streams = good,
                )
            )
        }
        return out
    }

    /**
     * 表里 700 多条是 `/proxy/...` 相对地址，cooltv 的代理必须带 Referer 才给流，
     * 播放器带不过去（实测一律 403），这些台不要。`//host/...` 补 https。
     */
    private fun fullUrl(u: String): String {
        val t = u.trim()
        return when {
            t.isEmpty() -> ""
            t.startsWith("//") -> "https:$t"
            t.startsWith("/") -> ""
            t.startsWith("http") -> t
            else -> ""
        }
    }

    /**
     * 六个大类。原始分类有几十种细类，直接铺给用户选会变成一堵墙。
     * 源里国内台没有单独的新闻类（news 混在「综合」里），硬拆只会得到一个 1 个台的分类，
     * 所以新闻/谈话并进综合，分类里也不单列新闻。
     */
    fun groupOf(s: RadioStation): String = groupOf(s.cat, s.country)

    fun groupOf(cat: String, country: String): String {
        if (country.isNotEmpty() && country != "中国") return "国外"
        val c = cat
        return when {
            c.contains("交通") -> "交通"
            c.contains("音乐") || c.contains("流行") || c.contains("古典") ||
                c.contains("爵士") || c.contains("摇滚") || c.contains("金曲") ||
                c.contains("舞曲") || c.contains("乡村") || c.contains("嘻哈") -> "音乐"
            c.contains("综合") || c.contains("网络") || c.contains("电视") -> "综合"
            else -> "其他"
        }
    }

    /** 分类下拉条目，顺序即展示顺序 */
    fun groups() = listOf("全部电台", "音乐", "交通", "综合", "国外", "其他")

    fun countOf(group: String): Int =
        if (group == "全部电台") arr.size else arr.count { groupOf(it) == group }

    fun find(sid: String): RadioStation? = arr.firstOrNull { it.sid == sid }

    /**
     * 精选格。不用排行榜——那种数据每天都变，昨晚的第六名今天可能是没人听的小台，
     * 而这几格是给用户当快捷键用的，稳定比新鲜重要。按名字挑，挑不到就顺位补。
     */
    private val PRESET_NAMES = listOf(
        "中国之声", "音乐之声", "经济之声", "环球资讯广播", "华语环球广播",
        "北京交通广播", "北京音乐广播", "北京新闻广播", "上海新闻广播", "上海交通广播",
        "第一财经广播", "动感101", "长三角之声", "经典947", "BBC World Service",
    )

    /** 精选格数：原版 15 个 */
    private const val PRESET_N = 15

    fun presets(): List<RadioStation> {
        val out = mutableListOf<RadioStation>()
        val used = HashSet<String>()
        for (want in PRESET_NAMES) {
            if (out.size >= PRESET_N) break
            val hit = matchName(want) ?: continue
            if (used.add(hit.sid)) out.add(hit)
        }
        if (out.size < PRESET_N) {
            // 兜底：先补有台标的台，保证格子不空
            for (s in arr) {
                if (out.size >= PRESET_N) break
                if (s.logo.isEmpty() || !used.add(s.sid)) continue
                out.add(s)
            }
        }
        return out
    }

    /** 名字匹配：先全等，再包含（「北京交通广播」vs「北京交通广播 FM103.9」） */
    private fun matchName(want: String): RadioStation? =
        arr.firstOrNull { it.name == want }
            ?: arr.firstOrNull { it.name.contains(want) || want.contains(it.name) }

    /** 频道名归一：去掉 FM/AM 频率、空格、分隔符，统一小写。EPG 匹配用 */
    fun norm(name: String): String {
        if (name.isBlank()) return ""
        return name
            .replace(Regex("([FA]M)\\s*\\d+(\\.\\d+)?", RegexOption.IGNORE_CASE), "")
            .replace(Regex("[\\s\u3000·\\-—_]+"), "")
            .lowercase()
    }
}
