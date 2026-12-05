package com.cubacupa.mytvbox

import android.content.Context
import android.content.SharedPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/**
 * 配置来源：SharedPreferences 里用户自己填的 URL（网络拉取）。
 * 不再内置任何站点列表——没有地址就是没配置，界面上提示去设置页填写。
 * URL 里的 spider 字段决定了 jar 地址。
 */
object ConfigRepository {

    private const val PREF = "tvbox_cfg"
    private const val KEY_URL = "config_url"
    private const val KEY_NAME = "config_name"
    private const val KEY_JSON = "config_json"
    private const val KEY_SPIDER = "config_spider"
    private const val KEY_LIST = "config_list"
    private const val KEY_LIVE_URL = "live_url"
    private const val KEY_LIVE_NAME = "live_name"
    private const val KEY_LIVE_FROM = "live_from"
    private const val KEY_LIVE_FROM_NAME = "live_from_name"
    private const val KEY_LIVE_FROM_SITES = "live_from_sites"
    private const val KEY_LIVE_CLEARED = "live_cleared"
    private const val KEY_SITE_KEY = "site_key"

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private fun prefs(ctx: Context): SharedPreferences =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    /**
     * 有些接口（如按 UA 分流的导航站）返回的是图片：JPEG 尾部挂一段混淆前缀 + base64(JSON)。
     * 用二进制读，先试普通文本，再试从图片载荷里解配置。
     */
    private fun decodeConfigBody(bytes: ByteArray): String {
        val text = String(bytes, Charsets.UTF_8)
        if (text.trimStart().startsWith("{")) return cleanConfigComments(text)
        val tail = payloadTail(bytes) ?: return text
        Regex("[A-Za-z0-9+/=_-]{100,}").findAll(tail).forEach { m ->
            val seg = m.value.replace('-', '+').replace('_', '/')
            val raw = try {
                android.util.Base64.decode(seg, android.util.Base64.DEFAULT)
            } catch (_: Throwable) { return@forEach }
            val s = String(raw, Charsets.UTF_8)
            if (s.trimStart().startsWith("{") && s.contains("\"sites\"")) {
                return cleanConfigComments(s)
            }
        }
        return text
    }

    /** 图片结束标记之后的字节就是载荷区（JPEG 用 FFD9，PNG 用 IEND+CRC） */
    private fun payloadTail(bytes: ByteArray): String? {
        for (i in bytes.size - 2 downTo 0) {
            if (bytes[i] == 0xFF.toByte() && bytes[i + 1] == 0xD9.toByte()) {
                return String(bytes, i + 2, bytes.size - i - 2, Charsets.ISO_8859_1)
            }
        }
        val iend = "IEND".toByteArray(Charsets.US_ASCII)
        for (i in bytes.size - iend.size downTo 0) {
            if (i + iend.size <= bytes.size &&
                bytes.copyOfRange(i, i + iend.size).contentEquals(iend)
            ) {
                val p = (i + iend.size + 4).coerceAtMost(bytes.size)
                return String(bytes, p, bytes.size - p, Charsets.ISO_8859_1)
            }
        }
        return null
    }

    /** 配置里的 // 整行注释（被停用的站点）不是合法 JSON，org.json 不认 */
    private fun cleanConfigComments(s: String): String =
        s.lineSequence().filterNot { it.trimStart().startsWith("//") }
            .joinToString("\n")

    fun getConfigUrl(ctx: Context): String = prefs(ctx).getString(KEY_URL, "").orEmpty()

    /** 用户给这个接口起的名字，没起就回退域名 */
    fun getConfigName(ctx: Context): String {
        val n = prefs(ctx).getString(KEY_NAME, "").orEmpty().trim()
        return n.ifBlank { labelOf(getConfigUrl(ctx)) }
    }

    fun hasConfig(ctx: Context): Boolean = getConfigUrl(ctx).isNotBlank()

    /**
     * 首次启动没有地址时用内置 Default 顶上：不发网络请求、断网也能出内容。
     * 它常驻地址簿，用户把其它地址删光也还在。
     */
    fun ensureDefault(ctx: Context) {
        if (getConfigUrl(ctx).isBlank()) {
            saveConfigUrl(ctx, BuiltinDefault.URL, BuiltinDefault.NAME)
        }
    }

    // ---------- 独立直播源 ----------
    /** 手机端「清空」后的真空状态：不再回退到点播源自带的 lives。电视端「跟随」不用这个标记。 */
    fun liveCleared(ctx: Context): Boolean = prefs(ctx).getBoolean(KEY_LIVE_CLEARED, false)

    /** 不填就跟随点播源那份配置里的 lives；填了则用这一份 m3u/txt；明确清空过则什么都不跟。 */
    fun getLiveUrl(ctx: Context): String {
        if (liveCleared(ctx)) return ""
        val saved = prefs(ctx).getString(KEY_LIVE_URL, "").orEmpty().trim()
        if (saved.isNotBlank()) return saved
        // 绑定了某个接口时，用该接口 lives 的第一条
        liveFromSites(ctx).firstOrNull { it.url.isNotBlank() }?.let { return it.url }
        // 没单独挂源时跟随当前配置的 lives（Default 里就是内置直播）
        return cachedConfig(ctx)?.lives?.firstOrNull { it.url.isNotBlank() }?.url.orEmpty()
    }

    fun getLiveName(ctx: Context): String {
        if (liveCleared(ctx)) return ""
        val saved = prefs(ctx).getString(KEY_LIVE_NAME, "").orEmpty().trim()
        if (saved.isNotBlank()) return saved
        liveFromSites(ctx).firstOrNull()?.let { return it.name.ifBlank { labelOf(it.url) } }
        val url = prefs(ctx).getString(KEY_LIVE_URL, "").orEmpty().trim()
        if (url.isBlank()) {
            cachedConfig(ctx)?.lives?.firstOrNull { it.url.isNotBlank() }?.let { return it.name }
        }
        return labelOf(getLiveUrl(ctx))
    }

    fun saveLiveUrl(ctx: Context, url: String, name: String = "") {
        val u = url.trim()
        val n = name.trim().ifBlank { labelOf(u) }
        prefs(ctx).edit().putString(KEY_LIVE_URL, u).putString(KEY_LIVE_NAME, n)
            .putBoolean(KEY_LIVE_CLEARED, false).apply()
    }

    /** 回退成「跟随点播源」：手填地址和接口绑定一起清掉 */
    fun clearLiveUrl(ctx: Context) {
        prefs(ctx).edit()
            .remove(KEY_LIVE_URL).remove(KEY_LIVE_NAME)
            .remove(KEY_LIVE_FROM).remove(KEY_LIVE_FROM_NAME).remove(KEY_LIVE_FROM_SITES)
            .putBoolean(KEY_LIVE_CLEARED, false)
            .apply()
    }

    /** 手机端「清空」：连回退都不要，直播页不跟点播源的 lives。 */
    fun clearLiveReally(ctx: Context) {
        clearLiveUrl(ctx)
        prefs(ctx).edit().putBoolean(KEY_LIVE_CLEARED, true).apply()
    }

    // ---------- 直播源绑定接口 ----------
    /** 把直播源绑到某个接口：接口 lives 里有几条就是几个站点，直播页下拉直接列出来 */
    fun saveLiveFrom(ctx: Context, interfaceUrl: String, interfaceName: String, lives: List<LiveCfg>) {
        val arr = org.json.JSONArray()
        lives.forEach { arr.put(org.json.JSONObject().put("name", it.name).put("url", it.url)) }
        prefs(ctx).edit()
            .putString(KEY_LIVE_FROM, interfaceUrl.trim())
            .putString(KEY_LIVE_FROM_NAME, interfaceName.trim())
            .putString(KEY_LIVE_FROM_SITES, arr.toString())
            .remove(KEY_LIVE_URL).remove(KEY_LIVE_NAME)
            .putBoolean(KEY_LIVE_CLEARED, false)
            .apply()
    }

    fun getLiveFrom(ctx: Context): String = prefs(ctx).getString(KEY_LIVE_FROM, "").orEmpty()

    fun getLiveFromName(ctx: Context): String {
        val n = prefs(ctx).getString(KEY_LIVE_FROM_NAME, "").orEmpty().trim()
        return n.ifBlank { labelOf(getLiveFrom(ctx)) }
    }

    fun liveFromSites(ctx: Context): List<LiveCfg> {
        val raw = prefs(ctx).getString(KEY_LIVE_FROM_SITES, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = org.json.JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val u = o.optString("url")
                if (u.isBlank()) null else LiveCfg(o.optString("name"), u)
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun clearLiveFrom(ctx: Context) {
        prefs(ctx).edit()
            .remove(KEY_LIVE_FROM).remove(KEY_LIVE_FROM_NAME).remove(KEY_LIVE_FROM_SITES)
            .apply()
    }

    /** 单独取某个接口的 lives，不动当前点播配置；Default 直接现场拼，不联网 */
    suspend fun livesOf(ctx: Context, url: String): Result<List<LiveCfg>> = withContext(Dispatchers.IO) {
        if (BuiltinDefault.isBuiltinUrl(url)) {
            return@withContext Result.success(TvConfig.parse(BuiltinDefault.build(ctx)).lives)
        }
        if (url == getConfigUrl(ctx)) {
            val cached = cachedConfig(ctx)?.lives.orEmpty()
            if (cached.isNotEmpty()) return@withContext Result.success(cached)
        }
        runCatching {
            val req = Request.Builder().url(url).build()
            client.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("接口 HTTP ${resp.code}")
                val bytes = resp.body?.bytes() ?: error("接口返回空")
                TvConfig.parse(decodeConfigBody(bytes)).lives
            }
        }
    }

    // ---------- 当前资源站 ----------
    fun getSiteKey(ctx: Context): String = prefs(ctx).getString(KEY_SITE_KEY, "").orEmpty()

    fun saveSiteKey(ctx: Context, key: String) {
        prefs(ctx).edit().putString(KEY_SITE_KEY, key).apply()
    }

    fun saveConfigUrl(ctx: Context, url: String, name: String = "") {
        val u = url.trim()
        val n = name.trim().ifBlank { labelOf(u) }
        prefs(ctx).edit().putString(KEY_URL, u).putString(KEY_NAME, n).apply()
        // 换接口就忘掉上一份接口的「解析库跑不起来」判词，否则新接口会被旧的判词挡住
        SpiderProbe.forget(ctx)
        if (u.isNotBlank()) remember(ctx, u, n)
    }

    // ---------- 已保存的接口 ----------

    data class Saved(val url: String, val name: String, val ts: Long)

    /**
     * 地址给人看的一行名字：取路径最后一段当地名。
     * `.../王二小.json` → 王二小；`.../fty.json` → fty；没有路径段才退回域名。
     */
    fun labelOf(url: String): String {
        if (url.isBlank()) return "未配置"
        val noScheme = url.substringAfter("://", url)
        val path = noScheme.substringBefore('#').substringBefore('?')
        val host = path.substringBefore('/')
        val last = decodePathSegment(path.substringAfterLast('/'))
        // 没有路径段时 last 就是域名，别把域名当文件名再剥一次后缀
        if (last.isNotBlank() && last != host) {
            val dot = last.lastIndexOf('.')
            val stem = if (dot > 0) last.substring(0, dot) else last
            if (stem.isNotBlank()) return stem
        }
        return host.ifBlank { url }
    }

    /** 中文常被百分号编码，先还原——否则「王二小」会变成一串 %E7%8E%8B */
    private fun decodePathSegment(s: String): String {
        if (s.isBlank()) return s
        return try {
            // 路径里的 + 是字面加号，不是空格，先护住再解码
            java.net.URLDecoder.decode(s.replace("+", "%2B"), "UTF-8")
        } catch (_: Throwable) {
            s
        }
    }

    fun saved(ctx: Context): List<Saved> {
        val raw = prefs(ctx).getString(KEY_LIST, "").orEmpty()
        val list = if (raw.isBlank()) emptyList() else try {
            val arr = org.json.JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val u = o.optString("url")
                if (u.isBlank()) null else Saved(u, o.optString("name").ifBlank { labelOf(u) }, o.optLong("ts"))
            }
        } catch (_: Throwable) {
            emptyList()
        }
        // Default 是伪地址，不在磁盘地址簿里；每次读都常驻补一条
        return if (list.any { it.url == BuiltinDefault.URL }) list else {
            listOf(Saved(BuiltinDefault.URL, BuiltinDefault.NAME, 0L)) + list
        }
    }

    /** 记一条（同地址只保留最新一次），最多 12 条 */
    private fun remember(ctx: Context, url: String, name: String) {
        val list = saved(ctx).filterNot { it.url == url }.toMutableList()
        list.add(0, Saved(url, name, System.currentTimeMillis()))
        val arr = org.json.JSONArray()
        list.take(12).forEach {
            arr.put(org.json.JSONObject().put("url", it.url).put("name", it.name).put("ts", it.ts))
        }
        prefs(ctx).edit().putString(KEY_LIST, arr.toString()).apply()
    }

    fun forget(ctx: Context, url: String) {
        if (BuiltinDefault.isBuiltinUrl(url)) return
        val list = saved(ctx).filterNot { it.url == url }
        val arr = org.json.JSONArray()
        list.forEach {
            arr.put(org.json.JSONObject().put("url", it.url).put("name", it.name).put("ts", it.ts))
        }
        prefs(ctx).edit().putString(KEY_LIST, arr.toString()).apply()
        // 删掉的正好是直播源绑定的接口，绑定跟着失效
        if (getLiveFrom(ctx) == url) clearLiveFrom(ctx)
    }

    /** 最近一次成功载入的 spider 地址（已按配置地址补全成绝对地址），Default 收 type3 站要靠它下 jar */
    fun getSpiderSpec(ctx: Context): String = prefs(ctx).getString(KEY_SPIDER, "").orEmpty()

    /** 只收绝对地址：相对串离开原配置就拼不出来，存了反而把 Default 带坏 */
    fun rememberSpiderUrl(ctx: Context, url: String) {
        val u = url.trim()
        if (!u.startsWith("http")) return
        prefs(ctx).edit().putString(KEY_SPIDER, u).apply()
    }

    /** 上一次成功载入的配置（不联网）：直播页这类只要 lives 的页面直接读它。
     *  当前是 Default 时永远以代码现场拼装为准，旧磁盘缓存不能把刚删掉的站带回来。 */
    fun cachedConfig(ctx: Context): TvConfig? {
        val json = if (BuiltinDefault.isBuiltinUrl(getConfigUrl(ctx))) {
            BuiltinDefault.build(ctx)
        } else {
            prefs(ctx).getString(KEY_JSON, "").orEmpty()
        }
        if (json.isBlank()) return null
        return try {
            TvConfig.parse(json)
        } catch (_: Throwable) {
            null
        }
    }

    /** 读取配置：必须先有地址；网络失败回退上次成功的缓存 */
    suspend fun load(ctx: Context): Result<Pair<String, String>> = withContext(Dispatchers.IO) {
        val url = getConfigUrl(ctx)
        if (url.isBlank()) {
            return@withContext Result.failure(Exception("还没有填接口地址"))
        }
        val builtin = BuiltinDefault.isBuiltinUrl(url)
        try {
            val json = if (builtin) {
                BuiltinDefault.build(ctx)
            } else {
                val req = Request.Builder().url(url).build()
                // 先按系统信任库严格校验收；失败再走宽松通道重试一次
                NetFallback.execute(client, req, "config").use { r ->
                    if (!r.isSuccessful) {
                        return@withContext Result.failure(Exception("接口 HTTP ${r.code}"))
                    }
                    val bytes = r.body?.bytes()
                        ?: return@withContext Result.failure(Exception("接口返回空"))
                    decodeConfigBody(bytes)
                }
            }
            // 校验是合法 JSON 且含 sites。Default 允许一个站都没有：
            // 预置点播源为空，用户自己收站，空清单交给页面显示引导。
            val cfg = TvConfig.parse(json)
            if (cfg.sites.isEmpty() && !builtin) {
                return@withContext Result.failure(Exception("配置里没有站点"))
            }
            // spider 立刻补全成绝对地址记下来（不等 jar 下载成功）：内置接口收了这个站的
            // type3 站点时全靠它下 jar，记相对串的话内置接口不知道相对谁，会拼不出来
            if (!builtin) {
                SpiderEngine.absSpiderUrl(cfg.spider, url)?.let { rememberSpiderUrl(ctx, it) }
            }
            // Default 每次现场拼装后都回写缓存，避免下次启动先闪一遍旧站
            prefs(ctx).edit().putString(KEY_JSON, json).apply()
            Result.success(url to json)
        } catch (e: Throwable) {
            val cached = if (builtin) {
                BuiltinDefault.build(ctx)
            } else {
                prefs(ctx).getString(KEY_JSON, "").orEmpty()
            }
            if (cached.isNotBlank()) Result.success("缓存配置" to cached)
            else Result.failure(Exception(friendlyErr(e), e))
        }
    }

    /**
     * 把网络异常翻成一句能看懂、又能定位的话。
     * 界面只留结论，具体类型写日志里。
     */
    private fun friendlyErr(e: Throwable): String {
        var t: Throwable? = e
        while (t != null) {
            when (t) {
                is javax.net.ssl.SSLHandshakeException,
                is javax.net.ssl.SSLPeerUnverifiedException,
                is java.security.cert.CertificateException ->
                    return "证书校验失败（服务器证书本机不认可）"
                is java.net.UnknownHostException -> return "域名解析失败（DNS 拿不到地址）"
                is java.net.SocketTimeoutException -> return "连接超时"
                is java.net.ConnectException -> return "连不上服务器"
            }
            t = t.cause
        }
        return e.message?.takeIf { it.isNotBlank() } ?: "加载失败"
    }
}
