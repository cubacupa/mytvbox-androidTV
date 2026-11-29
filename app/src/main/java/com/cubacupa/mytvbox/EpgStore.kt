package com.cubacupa.mytvbox

import android.content.Context
import android.util.Xml
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.xmlpull.v1.XmlPullParser
import java.io.ByteArrayInputStream
import java.io.File
import java.util.concurrent.TimeUnit
import java.util.zip.GZIPInputStream

/**
 * EPG（节目单）：解析 XMLTV，供直播页显示「正在播 / 接下来」。
 *
 * 为什么自己写扫描而不上 XmlPullParser 走全文：xmltv 是极规整的扁平结构
 * （channel 与 programme 两个元素，属性在开始标签里），扫描只对命中
 * '<programme' 的位置做局部 substring，比事件式遍历全树快一个量级；
 * 这里用 XmlPullParser 是因为 Android 内置、不需额外依赖，且要处理 .gz。
 *
 * 缓存：只留 [now-6h, now+36h] 的节目，存 cacheDir/tvbox_epg.json，12 小时内不重下。
 * channel 只存 id 和 display-name：匹配 tvg-id 为主，匹配不上按名字归一化兜底。
 *
 * 内置源按顺序尝试，前一个拉不到就换下一个：先小后大、先稳后补。
 */
object EpgStore {

    private const val F_CACHE = "tvbox_epg.json"
    /** 内置 xmltv 源，顺序即尝试顺序 */
    private val SOURCES = listOf(
        "https://laobaiepg.laobaitv.net/guide.xml.gz",
        "http://epg.51zmt.top:8000/e.xml",
        "https://gcore.jsdelivr.net/gh/fanmingming/live@main/e.xml",
    )
    private const val HOUR = 3600000L
    /** 往前 6 小时（刚播完的还能看到尾巴）、往后 36 小时 */
    private const val KEEP_BEFORE = 6 * HOUR
    private const val KEEP_AFTER = 36 * HOUR
    private const val FRESH_MS = 12 * HOUR
    private const val UA = "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/120.0 Safari/537.36"

    data class Prog(val s: Long, val e: Long, val t: String)

    data class Chan(val id: String, val name: String, val aliases: List<String>, val progs: List<Prog>)

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(40, TimeUnit.SECONDS)
        .callTimeout(120, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    @Volatile
    private var byId: Map<String, Chan> = emptyMap()
    @Volatile
    private var byName: Map<String, Chan> = emptyMap()
    @Volatile
    private var ts = 0L
    @Volatile
    private var loading = false
    @Volatile
    private var lastUrl = ""

    private fun cacheFile(ctx: Context) = File(ctx.cacheDir, F_CACHE)

    fun hasData() = byId.isNotEmpty() || byName.isNotEmpty()

    fun summary(): String {
        if (!hasData()) return "节目单未载入"
        return "${byId.size} 个频道 · ${ageText(ts)}"
    }

    private fun ageText(t: Long): String {
        if (t <= 0) return ""
        val h = (System.currentTimeMillis() - t) / HOUR
        return when {
            h < 1 -> "刚刚更新"
            h < 24 -> "$h 小时前更新"
            else -> "${h / 24} 天前更新"
        }
    }

    fun init(ctx: Context) {
        if (hasData()) return
        val f = cacheFile(ctx)
        if (!f.exists()) return
        try {
            setPack(f.readText(), f.lastModified())
        } catch (_: Throwable) {
        }
    }

    /** 懒加载：有缓存且没过期就什么都不做，否则后台拉一次。返回是否发生网络更新 */
    suspend fun ensure(ctx: Context): Boolean = withContext(Dispatchers.IO) {
        if (loading) return@withContext false
        if (hasData() && System.currentTimeMillis() - ts < FRESH_MS) return@withContext false
        loading = true
        try {
            for (u in SOURCES) {
                try {
                    val text = fetch(u)
                    if (text.isBlank()) continue
                    val json = build(text)
                    if (json == null) continue
                    setPack(json, System.currentTimeMillis())
                    try {
                        cacheFile(ctx).writeText(json)
                    } catch (_: Throwable) {
                    }
                    lastUrl = u
                    return@withContext true
                } catch (_: Throwable) {
                    // 换下一个源
                }
            }
            false
        } finally {
            loading = false
        }
    }

    private fun fetch(url: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", UA)
            .build()
        return client.newCall(req).execute().use { r ->
            if (!r.isSuccessful) return ""
            val stream = r.body?.byteStream() ?: return ""
            val bytes = stream.readBytes()
            // gzip 的魔数 1F 8B；明文 xml 直接解
            val data = if (bytes.size > 2 && bytes[0] == 0x1F.toByte() && bytes[1] == 0x8B.toByte()) {
                GZIPInputStream(ByteArrayInputStream(bytes)).readBytes()
            } else bytes
            String(data, Charsets.UTF_8)
        }
    }

    /** 解析 xmltv → 落盘用 JSON。只留窗口内的节目，只留 id/name/progs */
    private fun build(xml: String): String? {
        val chans = LinkedHashMap<String, MutableList<Prog>>()
        val names = HashMap<String, MutableList<String>>()   // id -> display-name 列表
        val now = System.currentTimeMillis()
        val from = now - KEEP_BEFORE
        val to = now + KEEP_AFTER

        var curId = ""
        var curName = ""
        var pendingAliases: MutableList<String>? = null
        var pendingId = ""

        try {
            val p = Xml.newPullParser()
            p.setInput(ByteArrayInputStream(xml.toByteArray(Charsets.UTF_8)), "UTF-8")
            var ev = p.eventType
            loop@ while (ev != XmlPullParser.END_DOCUMENT) {
                when (ev) {
                    XmlPullParser.START_TAG -> when (p.name) {
                        "channel" -> {
                            curId = p.getAttributeValue(null, "id").orEmpty().trim()
                            curName = curId
                            pendingAliases = mutableListOf()
                            pendingId = curId
                        }
                        "display-name" -> {
                            val txt = p.nextText().trim()
                            if (txt.isNotEmpty() && pendingAliases != null) {
                                pendingAliases.add(txt)
                                if (curName == curId) curName = txt
                            }
                        }
                        "programme" -> {
                            // 逐条读完（readTitle 会把 parser 推进到 END_TAG），
                            // 不在窗口内的条目直接丢弃，绝不能 break——那会终止整份解析
                            val ch = p.getAttributeValue(null, "channel").orEmpty().trim()
                            val st = parseTime(p.getAttributeValue(null, "start"))
                            val en = parseTime(p.getAttributeValue(null, "stop"))
                            val title = readTitle(p)
                            if (ch.isEmpty() || st <= 0 || en <= st) continue@loop
                            if (en < from || st > to) continue@loop
                            chans.getOrPut(ch) { mutableListOf() }.add(Prog(st, en, title))
                        }
                    }
                    XmlPullParser.END_TAG -> if (p.name == "channel") {
                        if (pendingId.isNotEmpty() && pendingAliases != null) {
                            names[pendingId] = pendingAliases
                            if (curName.isNotEmpty()) chans.getOrPut(pendingId) { mutableListOf() }
                        }
                        pendingAliases = null
                        pendingId = ""
                    }
                }
                ev = p.next()
            }
        } catch (_: Throwable) {
            return null
        }
        if (chans.isEmpty()) return null

        val o = org.json.JSONObject()
        o.put("ts", now)
        val arr = org.json.JSONArray()
        for ((id, progs) in chans) {
            progs.sortBy { it.s }
            val c = org.json.JSONObject()
            c.put("id", id)
            val nm = (names[id]?.firstOrNull() ?: id)
            c.put("name", nm)
            val al = org.json.JSONArray()
            names[id]?.drop(1)?.forEach { al.put(it) }
            c.put("alias", al)
            val ps = org.json.JSONArray()
            progs.forEach { pg ->
                ps.put(org.json.JSONObject().put("s", pg.s).put("e", pg.e).put("t", pg.t))
            }
            c.put("prog", ps)
            arr.put(c)
        }
        o.put("ch", arr)
        return o.toString()
    }

    /** programme 里可能还有 <title> 子元素，读完把 parser 停在 END_TAG */
    private fun readTitle(p: XmlPullParser): String {
        val depth = p.depth
        try {
            while (!(p.eventType == XmlPullParser.END_TAG && p.depth <= depth)) {
                if (p.eventType == XmlPullParser.START_TAG && p.name == "title") {
                    return p.nextText().trim()
                }
                p.next()
            }
        } catch (_: Throwable) {
        }
        return ""
    }

    /** 20261123063000 +0800 → 毫秒 */
    private fun parseTime(v: String?): Long {
        if (v == null || v.length < 14) return 0
        return try {
            val y = v.substring(0, 4).toInt()
            val mo = v.substring(4, 6).toInt()
            val d = v.substring(6, 8).toInt()
            val h = v.substring(8, 10).toInt()
            val mi = v.substring(10, 12).toInt()
            val se = v.substring(12, 14).toInt()
            val cal = java.util.Calendar.getInstance(java.util.TimeZone.getTimeZone("UTC")).apply {
                clear()
                set(y, mo - 1, d, h, mi, se)
            }
            // xmltv 时间通常带 +0800 后缀：按给定偏移换算
            val tz = v.substring(15).trim()
            var offset = 0L
            if (tz.length >= 5 && (tz[0] == '+' || tz[0] == '-')) {
                val oh = tz.substring(1, 3).toIntOrNull() ?: 0
                val om = tz.substring(3, 5).toIntOrNull() ?: 0
                offset = (oh * 3600L + om * 60L) * 1000 * if (tz[0] == '-') -1 else 1
            }
            cal.timeInMillis - offset
        } catch (_: Throwable) {
            0
        }
    }

    private fun setPack(txt: String, t: Long) {
        val o = org.json.JSONObject(txt)
        val arr = o.optJSONArray("ch") ?: return
        val idMap = HashMap<String, Chan>()
        val nameMap = HashMap<String, Chan>()
        for (i in 0 until arr.length()) {
            val c = arr.optJSONObject(i) ?: continue
            val id = c.optString("id").trim()
            val nm = c.optString("name").trim()
            val al = mutableListOf<String>()
            c.optJSONArray("alias")?.let { a ->
                for (j in 0 until a.length()) al.add(a.optString(j))
            }
            val progs = mutableListOf<Prog>()
            c.optJSONArray("prog")?.let { ps ->
                for (j in 0 until ps.length()) {
                    val p = ps.optJSONObject(j) ?: continue
                    progs.add(Prog(p.optLong("s"), p.optLong("e"), p.optString("t")))
                }
            }
            if (id.isEmpty() && nm.isEmpty()) continue
            val chan = Chan(id, nm.ifEmpty { id }, al, progs)
            if (id.isNotEmpty()) idMap[id.lowercase()] = chan
            // 一个频道常带好几个 display-name，全部进索引才能对上各种写法
            for (cand in listOf(nm) + al) {
                val k = norm(cand)
                if (k.isNotEmpty() && !nameMap.containsKey(k)) nameMap[k] = chan
            }
        }
        byId = idMap
        byName = nameMap
        ts = o.optLong("ts", t)
    }

    /**
     * 英文台名 → 标准中文台名。
     * iptv-org 这类源用英文名（Hunan TV / Jade），国内 xmltv 用中文名（湖南卫视 / TVB 翡翠台），
     * 两边 norm 后也对不上——归一化抹平写法差异，抹不平语言差异。
     * 只收确实能唯一确定的台：「Hunan Economy Channel」这种塞进来会配错。
     */
    private val EN_CN = mapOf(
        "cctv1" to "CCTV-1", "cctv2" to "CCTV-2", "cctv3" to "CCTV-3",
        "cctv4" to "CCTV-4", "cctv5" to "CCTV-5", "cctv5plus" to "CCTV-5+",
        "cctv6" to "CCTV-6", "cctv7" to "CCTV-7", "cctv8" to "CCTV-8",
        "cctv9" to "CCTV-9", "cctv10" to "CCTV-10", "cctv11" to "CCTV-11",
        "cctv12" to "CCTV-12", "cctv13" to "CCTV-13", "cctv14" to "CCTV-14",
        "cctv15" to "CCTV-15", "cctv17" to "CCTV-17",
        "hunan" to "湖南卫视", "hunanweishi" to "湖南卫视",
        "zhejiang" to "浙江卫视", "zhejiangweishi" to "浙江卫视",
        "jiangsu" to "江苏卫视", "jiangsuweishi" to "江苏卫视",
        "dongfangweishi" to "东方卫视", "shanghai" to "东方卫视",
        "beijingweishi" to "北京卫视", "beijingtv" to "北京卫视",
        "guangdong" to "广东卫视", "guangdongweishi" to "广东卫视",
        "shenzhen" to "深圳卫视", "shenzhentv" to "深圳卫视",
        "anhui" to "安徽卫视", "anhuweishi" to "安徽卫视", "anhuiweishi" to "安徽卫视",
        "shandong" to "山东卫视", "shandongweishi" to "山东卫视",
        "hubei" to "湖北卫视", "hubeiweishi" to "湖北卫视",
        "henan" to "河南卫视", "henanweishi" to "河南卫视",
        "sichuan" to "四川卫视", "sichuanweishi" to "四川卫视",
        "chongqing" to "重庆卫视", "chongqingweishi" to "重庆卫视",
        "tianjin" to "天津卫视", "tianjinweishi" to "天津卫视",
        "liaoning" to "辽宁卫视", "liaoningweishi" to "辽宁卫视",
        "heilongjiang" to "黑龙江卫视", "jilin" to "吉林卫视",
        "hebei" to "河北卫视", "shanxi" to "山西卫视",
        "shaanxi" to "陕西卫视", "gansu" to "甘肃卫视",
        "ningxia" to "宁夏卫视", "xinjiang" to "新疆卫视",
        "xizang" to "西藏卫视", "tibet" to "西藏卫视",
        "yunnan" to "云南卫视", "guizhou" to "贵州卫视",
        "guangxi" to "广西卫视", "jiangxi" to "江西卫视",
        "neimenggu" to "内蒙古卫视", "innermongolia" to "内蒙古卫视",
        "qinghai" to "青海卫视", "hainan" to "海南卫视",
        "jade" to "TVB翡翠台", "tvbjade" to "TVB翡翠台",
        "pearl" to "TVB明珠台", "tvbpearl" to "TVB明珠台",
        "phoenix" to "凤凰卫视", "phoenixinfo" to "凤凰资讯",
        "phoenixchinese" to "凤凰中文",
        "cgtn" to "CGTN", "cgtndocumentary" to "CGTN纪录",
        "fenghuang" to "凤凰卫视",
    )

    private fun enToCn(n: String): String {
        var k = n
        // 剥掉常见的 tv / television / satellite / channel 尾巴
        k = Regex("(television|satellite|channel|tv)$").replace(k, "")
        if (k.isEmpty()) return ""
        return EN_CN[k] ?: EN_CN[n] ?: ""
    }

    /** 频道名归一：小写、去空格标点、去 cctv/中央前缀与台/频道后缀 */
    fun norm(name: String): String {
        var s = name.trim().lowercase()
        if (s.isEmpty()) return ""
        s = s.replace(Regex("[-_\\s·：:（）()]+"), "")
        s = s.replace(Regex("^(cctv|中央|央视)"), "")
        s = s.replace(Regex("(台|频道|卫视)$"), "")
        return s
    }

    private fun chanOf(id: String, name: String): Chan? {
        val k = id.trim().lowercase()
        if (k.isNotEmpty()) {
            byId[k]?.let { return it }
            // iptv-org 的 tvg-id 形如 CCTV1.cn，多数 xmltv 的 id 就是 CCTV1：
            // 去掉最后一段国家码再碰一次，能救回一大片
            val dot = k.lastIndexOf('.')
            if (dot > 0) byId[k.substring(0, dot)]?.let { return it }
        }
        val n = norm(name)
        if (n.isNotEmpty()) {
            byName[n]?.let { return it }
            // 最后一层：英文台名翻成中文再找
            val cn = enToCn(n)
            if (cn.isNotEmpty()) byName[norm(cn)]?.let { return it }
            // 包含式兜底：CCTV1综合 / CCTV1 这类
            if (n.length >= 3) {
                for ((kk, v) in byName) {
                    if (kk.length >= 3 && (kk.startsWith(n) || n.startsWith(kk))) return v
                }
            }
        }
        return null
    }

    /** 当前在播；没有节目单返回 null */
    fun now(id: String, name: String): Prog? {
        if (!hasData()) return null
        val c = chanOf(id, name) ?: return null
        val now = System.currentTimeMillis()
        return c.progs.firstOrNull { it.s <= now && now < it.e }
    }

    /** 下一档 */
    fun next(id: String, name: String): Prog? {
        if (!hasData()) return null
        val c = chanOf(id, name) ?: return null
        val now = System.currentTimeMillis()
        return c.progs.firstOrNull { it.s > now }
    }

    /** 接下来 n 档（正在播那档不算） */
    fun upcoming(id: String, name: String, n: Int): List<Prog> {
        if (!hasData() || n <= 0) return emptyList()
        val c = chanOf(id, name) ?: return emptyList()
        val now = System.currentTimeMillis()
        return c.progs.filter { it.s > now }.take(n)
    }

    fun hhmm(ms: Long): String {
        val c = java.util.Calendar.getInstance().apply { timeInMillis = ms }
        return String.format(
            "%02d:%02d",
            c.get(java.util.Calendar.HOUR_OF_DAY),
            c.get(java.util.Calendar.MINUTE),
        )
    }

}
