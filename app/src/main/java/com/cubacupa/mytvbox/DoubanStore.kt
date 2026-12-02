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
 * 豆瓣评分 / 海报 / 简介补全。
 *
 * 两级来源：
 *   1) 站点自带 vod_douban_score（列表接口就带，零成本）
 *   2) 站点没给分的，按 douban_id 走 subject_abstract 补（快，400ms 一个不限流）
 *      站点连 douban_id 都没有的，按片名走 rexxar 搜索，一次把 id/年份/分/海报全拿齐
 *
 * 简介只在详情页按需取：rexxar 的 /v2/movie|tv/<id> 一次给 intro + 评分 + 海报，
 * 站点的简介本来就只有网盘资源站会缺，没必要给每一屏列表都花配额。
 *
 * rexxar 搜索配额很低（十来个请求就 403），所以按名搜索压到 4 秒一个；
 * 被挡了退回 subject_suggest（另一套配额，只给图不给分）。
 *
 * 缓存落 SharedPreferences：scores / covers / intros 三个表，
 * key 是 `d<doubanId>` 或 `n:<片名>|<年份>`。
 */
object DoubanStore {

    private const val TAG = "Douban"
    private const val PREF = "tvbox_douban"
    private const val K_SCORE = "scores"
    private const val K_COVER = "covers"
    private const val K_INTRO = "intros"
    private const val K_COOKIE = "cookie"

    /** 必须是浏览器 UA：okhttp 默认 UA 会被豆瓣判非法请求 */
    private const val UA =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Safari/605.1.15"
    private const val REF_MOVIE = "https://movie.douban.com/"

    private const val GAP_SCORE = 400L
    private const val GAP_NAME = 4_000L
    private const val RETRY_NAME = 12_000L
    /** 详情页强制补分的节流：同一个键 5 分钟内只强推一次 */
    private const val FORCE_GAP = 5 * 60_000L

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
    private val intros = java.util.concurrent.ConcurrentHashMap<String, String>()
    /** 待补分的豆瓣 id */
    private val scoreQ = ArrayDeque<ById>()
    /** 待补简介的豆瓣 id（只有详情页会往里塞） */
    private val infoQ = ArrayDeque<ById>()
    /**
     * 详情页正看着的这一部，要立刻补简介。
     *
     * 普通 infoQ 排在补分队列后面：批量预热时 scoreQ 上千条、每条还要歇 300ms，
     * 等轮到简介用户早就退出详情页了，而 force 的节流已经记过账、5 分钟内不再重排，
     * 结果就是简介永远抓不到。所以强推的简介走这条优先队列。
     */
    private val hotInfoQ = ArrayDeque<ById>()
    /** 没有 douban_id 但等着补简介的片子：nameKey → "片名\t年份"，按名搜到 id 后转进 infoQ */
    private val wantInfo = java.util.concurrent.ConcurrentHashMap<String, String>()
    /** 待按名搜索的片子，元素是 "片名\t年份\t重试次数" */
    private val nameQ = ArrayDeque<String>()
    private val triedScore = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private val triedName = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** id 有效但确实没有评分（未上映/新片），不再为它排队按名搜 */
    private val noRate = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    /** force() 的节流表：缓存键 → 上次强推时间 */
    private val forcedAt = java.util.concurrent.ConcurrentHashMap<String, Long>()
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
            JSONObject(p.getString(K_INTRO, "{}").orEmpty()).let { o ->
                for (k in o.keys()) intros[k] = o.optString(k)
            }
        }
        Log.i(TAG, "缓存：${scores.size} 个分 / ${covers.size} 张图 / ${intros.size} 条简介")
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

    /** 站点没给简介时用豆瓣的；没有就返回空串，由界面自己写「暂无简介」 */
    fun introOf(v: Vod): String {
        if (v.doubanId.isNotBlank()) {
            intros["d${v.doubanId}"]?.takeIf { it.isNotBlank() }?.let { return it }
        }
        val nk = nameKey(v.name, v.year)
        if (nk.isNotEmpty()) intros[nk]?.takeIf { it.isNotBlank() }?.let { return it }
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
        // lane 全部退出时队列里可能刚被塞进新片（warm 与收尾撞车），补一次
        worker?.invokeOnCompletion {
            if (hasPending()) kick()
        }
    }

    private fun hasPending(): Boolean = synchronized(lock) {
        scoreQ.isNotEmpty() || infoQ.isNotEmpty() || hotInfoQ.isNotEmpty() || nameQ.isNotEmpty()
    }

    /** 一条通道：先清详情页强推的简介，再补分，再普通简介，最后按名搜。多通道共享队列。 */
    private suspend fun lane(gapName: Long, gapScore: Long) {
        val gapInfo = if (hasCookie()) 400L else 900L
        while (true) {
            val hot = synchronized(lock) { hotInfoQ.removeFirstOrNull() }
            if (hot != null) {
                runCatching { fetchInfo(hot) }.onFailure { Log.w(TAG, "取简介失败 ${hot.id}: ${it.message}") }
                delay(gapInfo)
                continue
            }
            val byId = synchronized(lock) { scoreQ.removeFirstOrNull() }
            if (byId != null) {
                runCatching { fetchScore(byId) }.onFailure { Log.w(TAG, "取分失败 ${byId.id}: ${it.message}") }
                delay(gapScore)
                continue
            }
            val info = synchronized(lock) { infoQ.removeFirstOrNull() }
            if (info != null) {
                runCatching { fetchInfo(info) }.onFailure { Log.w(TAG, "取简介失败 ${info.id}: ${it.message}") }
                delay(gapInfo)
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
            // 队列都空，但可能刚好有别的线程正在入队，缓一下再确认
            delay(40)
            if (!hasPending()) break
        }
    }

    /**
     * 详情页专用：用户已经点进来了，这部片一定要查一次，插到队首。
     *
     * 和 warm 的区别是绕开 triedName/triedScore —— 之前那一轮如果因为限流被放弃，
     * 光靠 warm 永远不会再试。同一进程内同一个键 5 分钟只强推一次，避免反复进出详情页刷豆瓣。
     *
     * @param intro 站点连简介都没有（网盘资源站常见）时传 true，顺带按 id 取一次豆瓣简介
     */
    fun force(v: Vod, intro: Boolean = false) {
        if (prefs == null) return
        val needScore = scoreOf(v).isEmpty()
        val needIntro = intro && introOf(v).isEmpty()
        if (!needScore && !needIntro) return
        val now = System.currentTimeMillis()
        val id = v.doubanId.trim()
        val nk = nameKey(v.name, v.year)
        if (id.isBlank() && nk.isEmpty()) return
        // 要分和要简介是两次不同的请求，节流键分开记，互不占用
        val key = (if (id.isNotBlank()) "d$id" else nk) + if (needIntro) "|i" else "|s"
        val last = forcedAt[key]
        if (last != null && now - last < FORCE_GAP) return
        forcedAt[key] = now

        if (id.isNotBlank()) {
            if (needScore) {
                triedScore.remove(id)
                synchronized(lock) { scoreQ.addFirst(ById(id, v.name.trim(), v.year.trim())) }
            }
            if (needIntro) {
                synchronized(lock) { hotInfoQ.addFirst(ById(id, v.name.trim(), v.year.trim())) }
            }
            kick()
            return
        }
        // 没有 douban_id：按名搜出 id 后，lookupName 会把它转进 infoQ
        if (needIntro) wantInfo[nk] = v.name.trim() + "\t" + v.year.trim()
        triedName.remove(nk)
        // attempt=0：详情页这次请求可能是网络抖动（电视盒子上很常见），允许它 12 秒后再试一次；
        // 只重试一次就停，不会像 warm 那样无限排队
        synchronized(lock) { nameQ.addFirst(v.name.trim() + "\t" + v.year.trim() + "\t0") }
        kick()
    }

    fun addListener(l: () -> Unit) {
        synchronized(listeners) { if (!listeners.contains(l)) listeners += l }
    }

    fun removeListener(l: () -> Unit) {
        synchronized(listeners) { listeners -= l }
    }

    // ---------------- 网络 ----------------

    /**
     * 按 id 取分：movie.douban.com/j/subject_abstract，实测连发不限流。
     *
     * 三种结果要分开对待：
     *   - 有 rate：直接存；
     *   - subject 有标题但 rate 为空：id 是真的，只是未上映/新片还没开分。**别再按名搜**，
     *     否则一次列表能排出二十多个按名搜索，把详情页真正要查的那部堵在后面；
     *   - 连 subject 都没有：站点给的 id 根本不是豆瓣 id，这时才退回按名搜。
     */
    private fun fetchScore(p: ById) {
        val text = get("https://movie.douban.com/j/subject_abstract?subject_id=${p.id}", REF_MOVIE)
        val subj = text?.let {
            runCatching { JSONObject(it).optJSONObject("subject") }.getOrNull()
        }
        val rate = subj?.optString("rate").orEmpty().trim().toDoubleOrNull()
        if (rate != null && rate > 0 && rate <= 10) {
            putScoreBoth(p, rate)
            return
        }
        val title = subj?.optString("title").orEmpty().trim()
        if (title.isNotBlank()) {
            noRate.add(p.id)
            Log.i(TAG, "id 有效但暂无评分 ${p.id}（$title）")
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
        val nk = nameKey(name, year)

        var hit: Cand? = null
        var hitQ = q
        // 请求本身抛异常（盒子网络抖动 / 超时）时 runCatching 会吞掉，留下日志好定位
        hit = pick(suggestOrEmpty(q), q, year)
        if (hit == null) {
            val alt = lightTitle(name)
            if (alt.length >= 2 && alt != q) {
                hit = pick(suggestOrEmpty(alt), alt, year)
                hitQ = alt
            }
        }
        if (hit == null) {
            // 详情页在等简介的片子多给一次机会：限流时搜不到，隔半分钟通常就恢复了
            val maxAttempt = if (nk.isNotEmpty() && wantInfo.containsKey(nk)) 2 else 1
            if (attempt < maxAttempt) {
                delay(if (attempt == 0) RETRY_NAME else RETRY_NAME * 2)
                Log.i(TAG, "按名搜索重试 ${attempt + 1}/$maxAttempt：$name")
                synchronized(lock) { nameQ.addLast(name.trim() + "\t" + year.trim() + "\t" + (attempt + 1)) }
            } else {
                Log.i(TAG, "按名仍搜不到：$name / $hitQ")
            }
            return
        }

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
        // 详情页缺简介在等着：id 一拿到就顺手补一次（movie 找不到会再试 tv）
        if (hit.id.isNotBlank() && wantInfo.remove(nk) != null) {
            Log.i(TAG, "详情页要简介：$name → ${hit.id}")
            synchronized(lock) { hotInfoQ.addFirst(ById(hit.id, name.trim(), year.trim())) }
            kick()
        }
    }

    /**
     * 详情信息：rexxar 的分集详情一次给简介 + 评分 + 海报。
     *
     * 电影走 /v2/movie，剧集走 /v2/tv，id 类型搞错那个端点会 404，所以两个都试一次。
     * 简介是富文本（一堆 <p>），进缓存前先洗成纯文本，界面两端都不用再处理。
     */
    private fun fetchInfo(p: ById) {
        val ref = "https://movie.douban.com/subject/${p.id}/"
        val o = json("https://m.douban.com/rexxar/api/v2/movie/${p.id}?for_mobile=1", ref)
            ?: json("https://m.douban.com/rexxar/api/v2/tv/${p.id}?for_mobile=1", ref)
            ?: return
        val nk = nameKey(p.name, p.year)
        val intro = stripText(o.optString("intro"))
        if (intro.isNotBlank()) {
            putIntro("d${p.id}", intro)
            if (nk.isNotEmpty()) putIntro(nk, intro)
        }
        Log.i(TAG, "简介 ${p.id}（${p.name}）${intro.length} 字")
        val score = o.optJSONObject("rating")?.optDouble("value", 0.0) ?: 0.0
        if (score > 0 && score <= 10) putScoreBoth(p, score)
        val cover = upscale(
            o.optString("cover_url").ifBlank {
                o.optJSONObject("pic")?.optString("large").orEmpty()
            },
        )
        if (cover.isNotBlank()) {
            putCover("d${p.id}", cover)
            if (nk.isNotEmpty()) putCover(nk, cover)
        }
    }

    private fun json(url: String, referer: String): JSONObject? {
        val s = get(url, referer) ?: return null
        return runCatching { JSONObject(s) }.getOrNull()?.takeIf { it.has("id") || it.has("intro") }
    }

    /** 豆瓣简介带 <p> 与实体符号，洗成纯文本 */
    private fun stripText(s: String): String {
        if (s.isBlank()) return ""
        val noTags = s.replace(Regex("<[^>]+>"), " ")
        val plain = runCatching {
            androidx.core.text.HtmlCompat.fromHtml(
                noTags, androidx.core.text.HtmlCompat.FROM_HTML_MODE_LEGACY,
            ).toString()
        }.getOrDefault(noTags)
        return plain.replace('\u00a0', ' ').replace(Regex("\\s+"), " ").trim()
    }

    private fun suggestOrEmpty(q: String): List<Cand> =
        runCatching { suggest(q) }.onFailure { Log.w(TAG, "suggest 失败 $q: ${it.message}") }
            .getOrDefault(emptyList())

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

    private fun putIntro(key: String, text: String) {
        if (text.isBlank() || intros[key] == text) return
        intros[key] = text
        changed()
    }

    /**
     * 评分要按两个键都存一份。
     *
     * 只存 `d<id>` 的话，没带 douban_id 的站点（网盘资源站基本都是）界面按片名找不到分，
     * 明明抓到了却显示「无评分」。
     */
    private fun putScoreBoth(p: ById, v: Double) {
        putScore("d${p.id}", v)
        val nk = nameKey(p.name, p.year)
        if (nk.isNotEmpty()) putScore(nk, v)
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
        val io = JSONObject()
        intros.forEach { (k, v) -> io.put(k, v) }
        p.edit()
            .putString(K_SCORE, so.toString())
            .putString(K_COVER, co.toString())
            .putString(K_INTRO, io.toString())
            .apply()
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
