package com.cubacupa.mytvbox

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 豆瓣评分 / 海报补全。
 *
 * 两级来源：
 *   1) 站点自带 vod_douban_score（列表接口就带，零成本）
 *   2) 站点没给分的，按 douban_id 走 subject_abstract 补（快，400ms 一个不限流）
 *      站点连 douban_id 都没有的，按片名走 rexxar 搜索，一次把 id/年份/分/海报全拿齐
 *
 * rexxar 搜索配额很低（十来个请求就 403），所以按名搜索压到 4 秒一个；
 * 被挡了退回 subject_suggest（另一套配额，只给图不给分）。
 *
 * 缓存落 SharedPreferences：scores / covers 两个表，key 是 `d<doubanId>` 或 `n:<片名>|<年份>`。
 */
object DoubanStore {

    private const val TAG = "Douban"
    private const val PREF = "tvbox_douban"
    private const val K_SCORE = "scores"
    private const val K_COVER = "covers"
    private const val K_COOKIE = "cookie"

    /** 必须是浏览器 UA：okhttp 默认 UA 会被豆瓣判非法请求 */
    private const val UA =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Safari/605.1.15"
    private const val REF_MOVIE = "https://movie.douban.com/"

    private const val GAP_SCORE = 400L
    private const val GAP_NAME = 4_000L
    private const val RETRY_NAME = 12_000L

    /** 登录态（Cookie 里有 dbcl2）配额宽松：按名搜索开 3 路并发，每路间隔缩到 1.5s。
     *  游客态仍是单路 4s —— 十来个请求就会 403。 */
    private const val LANES_LOGIN = 3
    private const val GAP_NAME_LOGIN = 1_500L
    private const val GAP_SCORE_LOGIN = 300L

    private val client = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .build()

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()

    private var prefs: SharedPreferences? = null
    /** 多路并发会同时读写，用并发容器 */
    private val scores = java.util.concurrent.ConcurrentHashMap<String, Double>()
    private val covers = java.util.concurrent.ConcurrentHashMap<String, String>()
    /** 待补分的豆瓣 id */
    private val scoreQ = ArrayDeque<ById>()
    /** 待按名搜索的片子，元素是 "片名\t年份\t重试次数" */
    private val nameQ = ArrayDeque<String>()
    private val triedScore = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val triedName = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private var worker: Job? = null
    private var saveJob: Job? = null
    private var dirty = false

    private val listeners = mutableListOf<() -> Unit>()

    fun init(ctx: Context) {
        if (prefs != null) return
        val p = ctx.applicationContext.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        prefs = p
        runCatching {
            JSONObject(p.getString(K_SCORE, "{}").orEmpty()).let { o ->
                for (k in o.keys()) scores[k] = o.optDouble(k, 0.0)
            }
            JSONObject(p.getString(K_COVER, "{}").orEmpty()).let { o ->
                for (k in o.keys()) covers[k] = o.optString(k)
            }
        }
        Log.i(TAG, "缓存：${scores.size} 个分 / ${covers.size} 张图")
    }

    // ---------------- 查询 ----------------

    /** 卡片角标文字：有分返回 "8.9"，没有返回空串 */
    fun scoreOf(v: Vod): String {
        if (v.doubanScore.isNotBlank()) return v.doubanScore
        if (v.doubanId.isNotBlank()) {
            scores["d${v.doubanId}"]?.takeIf { it > 0 }?.let { return fmt(it) }
        }
        val nk = nameKey(v.name, v.year)
        if (nk.isNotEmpty()) scores[nk]?.takeIf { it > 0 }?.let { return fmt(it) }
        return ""
    }

    /** 站点没给海报时用豆瓣的 */
    fun coverOf(v: Vod): String {
        if (v.doubanId.isNotBlank()) {
            covers["d${v.doubanId}"]?.takeIf { it.isNotBlank() }?.let { return it }
        }
        val nk = nameKey(v.name, v.year)
        if (nk.isNotEmpty()) covers[nk]?.takeIf { it.isNotBlank() }?.let { return it }
        return ""
    }

    /** 豆瓣图床有防盗链，不带 Referer 回 418 */
    fun headersFor(url: String): Map<String, String> {
        val host = url.substringAfter("://", "").substringBefore('/')
        return if (host.contains("douban")) mapOf("Referer" to REF_MOVIE) else emptyMap()
    }

    // ---------------- 队列 ----------------

    /** 待取分的豆瓣 id，带上片名：id 拿不到分时要能退回按名搜 */
    private data class ById(val id: String, val name: String, val year: String)

    /** 把一屏片子排进后台补全队列，已经有数据的不重复排 */
    fun warm(items: List<Vod>) {
        if (prefs == null || items.isEmpty()) return
        var added = false
        for (v in items) {
            val id = v.doubanId
            val nk = nameKey(v.name, v.year)
            val needScore = scoreOf(v).isEmpty()
            val needCover = v.pic.isBlank() && coverOf(v).isEmpty()
            if (!needScore && !needCover) continue
            if (id.isNotBlank() && needScore && triedScore.add(id)) {
                synchronized(lock) { scoreQ.addLast(ById(id, v.name.trim(), v.year.trim())) }
                added = true
            }
            if (needScore && id.isBlank() || needCover) {
                // 有 id 的片取分走快接口；按名搜索只在「没有 id」或「缺海报」时才值得花配额
                if (nk.isNotEmpty() && triedName.add(nk)) {
                    synchronized(lock) { nameQ.addLast(v.name.trim() + "\t" + v.year.trim() + "\t0") }
                    added = true
                }
            }
        }
        if (added) kick()
    }

    private fun kick() {
        if (worker?.isActive == true) return
        val lanes = if (hasCookie()) LANES_LOGIN else 1
        val gapName = if (hasCookie()) GAP_NAME_LOGIN else GAP_NAME
        val gapScore = if (hasCookie()) GAP_SCORE_LOGIN else GAP_SCORE
        worker = scope.launch {
            repeat(lanes) { launch { lane(gapName, gapScore) } }
        }
    }

    /** 一条通道：优先清补分队列（subject_abstract 便宜），再按名搜。多通道共享两个队列。 */
    private suspend fun lane(gapName: Long, gapScore: Long) {
        while (true) {
            val byId = synchronized(lock) { scoreQ.removeFirstOrNull() }
            if (byId != null) {
                runCatching { fetchScore(byId) }.onFailure { Log.w(TAG, "取分失败 ${byId.id}: ${it.message}") }
                delay(gapScore)
                continue
            }
            val raw = synchronized(lock) { nameQ.removeFirstOrNull() }
            if (raw != null) {
                val parts = raw.split("\t")
                val attempt = parts.getOrElse(2) { "0" }.toIntOrNull() ?: 0
                runCatching { lookupName(parts[0], parts.getOrElse(1) { "" }, attempt) }
                    .onFailure { Log.w(TAG, "按名搜索失败 ${parts[0]}: ${it.message}") }
                delay(gapName)
                continue
            }
            break
        }
    }

    fun addListener(l: () -> Unit) {
        synchronized(listeners) { if (!listeners.contains(l)) listeners += l }
    }

    fun removeListener(l: () -> Unit) {
        synchronized(listeners) { listeners -= l }
    }

    // ---------------- 网络 ----------------

    /** 按 id 取分：movie.douban.com/j/subject_abstract，实测连发不限流。
     *  id 拿不到分（站点给的 id 不是豆瓣 id 很常见）就退回按名搜，别让一条死路堵死整屏。 */
    private fun fetchScore(p: ById) {
        val text = get("https://movie.douban.com/j/subject_abstract?subject_id=${p.id}", REF_MOVIE)
        val rate = text?.let {
            runCatching { JSONObject(it).optJSONObject("subject")?.optString("rate") }.getOrNull()
        }?.trim()?.toDoubleOrNull()
        if (rate != null && rate > 0 && rate <= 10) {
            putScore("d${p.id}", rate)
            return
        }
        Log.i(TAG, "id 取不到分 ${p.id}（${p.name}），改按名搜")
        if (p.name.isNotBlank() && triedName.add(nameKey(p.name, p.year))) {
            synchronized(lock) { nameQ.addLast(p.name + "\t" + p.year + "\t0") }
        }
    }

    /**
     * 没有可用 douban_id：按名搜一次拿齐 id / 图，评分再由 subject_abstract 按 id 补。
     *
     * 豆瓣的 suggest 在被限流时**返回 200 + 空数组**，跟「查无此片」长得一样。
     * 所以：先洗过的片名搜一次，搜不到换保留标点的原名再搜（哥斯拉-1.0 这类洗过就废了），
     * 还搜不到就当是被限流，隔 12 秒重试一次，重试仍空才放弃。
     */
    private suspend fun lookupName(name: String, year: String, attempt: Int) {
        val q = cleanTitle(name)
        if (q.length < 2) return

        var hit: Cand? = null
        var hitQ = q
        hit = pick(runCatching { suggest(q) }.getOrDefault(emptyList()), q, year)
        if (hit == null) {
            val alt = lightTitle(name)
            if (alt.length >= 2 && alt != q) {
                hit = pick(runCatching { suggest(alt) }.getOrDefault(emptyList()), alt, year)
                hitQ = alt
            }
        }
        if (hit == null) {
            if (attempt < 1) {
                delay(RETRY_NAME)   // 多半是限流，缓一缓再来一次
                synchronized(lock) { nameQ.addLast(name.trim() + "\t" + year.trim() + "\t" + (attempt + 1)) }
            } else {
                Log.i(TAG, "按名仍搜不到：$name / $hitQ")
            }
            return
        }

        val nk = nameKey(name, year)
        if (hit.id.isNotBlank()) {
            if (hit.score > 0) putScore("d${hit.id}", hit.score)
            if (hit.cover.isNotBlank()) putCover("d${hit.id}", hit.cover)
            // suggest 只给 id 不给分。拿到 id 后排进取分队列，走 subject_abstract 补评分；
            // 否则按名搜到的片子永远只有图没有分。
            if (hit.score <= 0 && triedScore.add(hit.id)) {
                synchronized(lock) { scoreQ.addLast(ById(hit.id, name.trim(), year.trim())) }
                kick()
            }
        }
        if (nk.isNotEmpty()) {
            if (hit.score > 0) putScore(nk, hit.score)
            if (hit.cover.isNotBlank()) putCover(nk, hit.cover)
        }
    }

    private data class Cand(
        val id: String = "",
        val title: String = "",
        val year: String = "",
        val cover: String = "",
        val score: Double = 0.0,
    )

    /** 老接口：只给 id / 片名 / 年份 / 图，没有评分 */
    private fun suggest(q: String): List<Cand> {
        val url = "https://movie.douban.com/j/subject_suggest?q=" + URLEncoder.encode(q, "UTF-8")
        val text = get(url, REF_MOVIE) ?: return emptyList()
        val arr = JSONArray(text)
        val out = ArrayList<Cand>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out += Cand(
                id = o.optString("id"),
                title = o.optString("title"),
                year = o.optString("year"),
                cover = upscale(o.optString("img")),
            )
        }
        return out
    }

    /** 片名完全一致优先，其次年份对得上的；宁可没图也不要错配 */
    private fun pick(list: List<Cand>, q: String, year: String): Cand? {
        if (list.isEmpty()) return null
        // 两边都过一遍 cleanTitle：查名可能用的是保留标点的轻洗版（哥斯拉-1.0），
        // 直接比会把「哥斯拉-1.0」和「哥斯拉 1 0」当成两个名字
        val qq = squash(cleanTitle(q))
        if (qq.isEmpty()) return null
        val exact = list.filter { squash(cleanTitle(it.title)) == qq }
        val pool = exact.ifEmpty {
            list.filter {
                val t = squash(cleanTitle(it.title))
                t.isNotEmpty() && (t.contains(qq) || qq.contains(t))
            }
        }
        if (pool.isEmpty()) return null
        val y = year.trim().take(4)
        if (y.isNotEmpty()) pool.firstOrNull { it.year.trim() == y }?.let { return it }
        return pool.firstOrNull { it.score > 0 } ?: pool.first()
    }

    private fun get(url: String, referer: String): String? {
        val ck = cookie()
        val full = if (ck.isNotBlank() && !url.contains("bid=")) {
            // 带上 bid 参数，登录态下 rexxar 的配额明显宽松
            val b = bid()
            if (b.isBlank()) url else url + (if (url.contains('?')) "&" else "?") + "bid=$b"
        } else url
        val req = Request.Builder().url(full)
            .header("User-Agent", UA)
            .header("Referer", referer)
            .header("Accept", "application/json, text/plain, */*")
            .apply { if (ck.isNotBlank()) header("Cookie", ck) }
            .build()
        return client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) {
                Log.w(TAG, "HTTP ${r.code} $full")
                return null
            }
            val s = r.body?.string().orEmpty().trim()
            if (s.isEmpty() || (s[0] != '{' && s[0] != '[')) null else s
        }
    }

    // ---------------- 登录态 ----------------

    /** 浏览器里登录豆瓣后整段 Cookie（含 bid / dbcl2），留空则按游客配额走 */
    fun cookie(): String = prefs?.getString(K_COOKIE, "").orEmpty()

    fun hasCookie(): Boolean = cookie().isNotBlank()

    private fun bid(): String = bidOf(cookie())

    fun saveCookie(raw: String) {
        prefs?.edit()?.putString(K_COOKIE, raw.trim())?.apply()
    }

    /** 校验 Cookie：返回 null 表示可用，否则是失败原因。
     *  不用 search/subjects 当探针——那个端点现在恒定 403 need_login，
     *  连扫码成功后的合法 Cookie 也挡，会误报。登录态以 dbcl2 为准，
     *  再看详情接口能否连通确认豆瓣可达。 */
    fun verifyCookie(raw: String): String? {
        val ck = raw.trim().ifBlank { cookie() }
        if (ck.isBlank()) return "Cookie 是空的"
        val dbcl2 = ck.split(';').map { it.trim() }
            .firstOrNull { it.startsWith("dbcl2=") }?.substringAfter('=').orEmpty()
        if (dbcl2.isBlank() || ':' !in dbcl2) return "Cookie 里没有有效 dbcl2（登录态）"

        // 详情接口带电影详情页 Referer 稳定可达，仅用于确认豆瓣网络通
        val subjectId = "1294683"
        val req = Request.Builder()
            .url("https://m.douban.com/rexxar/api/v2/movie/$subjectId?for_mobile=1")
            .header("User-Agent", UA)
            .header("Referer", "https://movie.douban.com/subject/$subjectId/")
            .header("Accept", "application/json, text/plain, */*")
            .header("Cookie", ck)
            .build()
        return try {
            client.newCall(req).execute().use { r ->
                if (r.isSuccessful) null else "豆瓣接口 HTTP ${r.code}"
            }
        } catch (e: Throwable) {
            e.message ?: "请求失败"
        }
    }

    private fun bidOf(ck: String): String = ck.split(';')
        .map { it.trim() }
        .firstOrNull { it.startsWith("bid=") }
        ?.substringAfter('=')?.trim().orEmpty()

    // ---------------- 缓存 ----------------

    private fun putScore(key: String, v: Double) {
        val old = scores[key]
        if (old != null && kotlin.math.abs(old - v) < 0.05) return
        scores[key] = v
        changed()
    }

    private fun putCover(key: String, url: String) {
        if (url.isBlank() || covers[key] == url) return
        covers[key] = url
        changed()
    }

    private fun changed() {
        dirty = true
        main.post {
            val snapshot = synchronized(listeners) { listeners.toList() }
            snapshot.forEach { it() }
        }
        if (saveJob?.isActive == true) return
        saveJob = scope.launch {
            delay(3000)
            flush()
        }
    }

    fun flush() {
        val p = prefs ?: return
        if (!dirty) return
        dirty = false
        val so = JSONObject()
        scores.forEach { (k, v) -> so.put(k, v) }
        val co = JSONObject()
        covers.forEach { (k, v) -> co.put(k, v) }
        p.edit().putString(K_SCORE, so.toString()).putString(K_COVER, co.toString()).apply()
    }

    // ---------------- 片名归一化 ----------------

    private const val TECH =
        "(国语|粤语|英语|日语|韩语|中字|中文字幕|双语|简繁|繁体|无删减|未删减|导演剪辑版|高清|超清|蓝光|完整版|抢先版|杜比视界|HDR|4K|1080P|2160P|720P|HD|BD|DVD|TS|TC|更新至第?\\d+集?|全\\d+集|共\\d+集|完结)"

    /** 洗掉"国语 / 更新至12集 / （2023）"这类噪声，括号里是片名的要留下 */
    private fun cleanTitle(raw: String): String {
        var s = raw.replace(Regex("[\\u200B-\\u200F\\uFEFF]"), "")
        s = s.replace(Regex("[（(【\\[][^）)】\\]]*[）)】\\]]")) { m ->
            val inner = m.value.substring(1, m.value.length - 1).trim()
            val left = inner.replace(
                Regex("(?i)$TECH|(19|20)\\d{2}|\\d+[GgMmKk]?|[A-Za-z0-9\\-_. ]+"),
                "",
            ).trim()
            if (left.isEmpty()) " " else " $left "
        }
        s = s.replace(Regex("(?i)$TECH"), " ")
        s = s.replace(Regex("[·:：\\-—_/|,，.。!！?？'\"“”‘’、&＆・]"), " ")
        return s.replace(Regex("\\s+"), " ").trim()
    }

    private fun squash(s: String): String = s.replace(Regex("\\s+"), "")

    /** 保留标点的轻洗版：只拿掉括号里的画质/年份标注，名字本身的 - . : 都留着 */
    private fun lightTitle(raw: String): String {
        var s = raw.replace(Regex("[\\u200B-\\u200F\\uFEFF]"), "")
        s = s.replace(Regex("[（(【\\[]\\s*(?i:$TECH|(19|20)\\d{2})\\s*[）)】\\]]"), " ")
        return s.replace(Regex("\\s+"), " ").trim()
    }

    private fun nameKey(name: String, year: String): String {
        val t = squash(cleanTitle(name))
        if (t.isEmpty()) return ""
        val y = year.trim().take(4)
        return if (y.isEmpty() || y.any { !it.isDigit() }) "n:$t" else "n:$t|$y"
    }

    private fun upscale(url: String): String {
        val u = url.trim()
        if (u.isEmpty()) return ""
        return if (u.contains("/s_ratio_poster/")) u.replace("/s_ratio_poster/", "/m_ratio_poster/") else u
    }

    private fun fmt(v: Double): String = String.format(java.util.Locale.US, "%.1f", v)
}
