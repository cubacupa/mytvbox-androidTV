package com.cubacupa.mytvbox

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.Request
import org.json.JSONObject
import java.io.File

/**
 * 电台节目单。
 *
 * 直播页那套 xmltv 只有电视台，电台一条都没有，所以电台的「正在播」一直是空的。
 * 电台节目单在 cooltv 的整站 EPG：1700 多个频道、每个频道几十条 [开始, 结束, 节目名]，
 * 频道名带频率后缀（「北京交通广播 FM103.9」），和库里的「北京交通广播」不是同一个串，
 * 匹配前两边都过 RadioApi.norm()。
 *
 * 整份 6.5MB，不适合电视每次拉，也不适合整份落盘：只留「今天 00:00 以后、到明天中午」
 * 这段，并按归一化频道名存成本地小文件，进页面只读它。
 */
object RadioEpg {

    private const val URL_EPG = "https://cooltv.top/epg.json"
    private const val BASE = "https://cooltv.top"
    private const val CACHE = "radio_epg.json"
    /** 节目单一天更新几次，12 小时够 */
    private const val FRESH_MS = 12L * 3600 * 1000
    /** 往后留 36 小时，够看到明天中午 */
    private const val AHEAD_MS = 36L * 3600 * 1000

    data class Prog(val start: Long, val end: Long, val title: String)

    @Volatile
    private var map: Map<String, List<Prog>> = emptyMap()
    @Volatile
    private var at = 0L
    @Volatile
    private var loading = false

    fun hasData() = map.isNotEmpty()
    fun isFresh() = at > 0 && System.currentTimeMillis() - at < FRESH_MS

    private fun cacheFile(ctx: Context) = File(ctx.cacheDir, CACHE)

    fun init(ctx: Context) {
        if (hasData()) return
        val f = cacheFile(ctx)
        if (!f.exists()) return
        try {
            apply(f.readText())
        } catch (_: Throwable) {
        }
    }

    /** 后台准备：本地新鲜就不动，否则拉一份。返回是否拿到了新数据 */
    suspend fun ensure(ctx: Context): Boolean = withContext(Dispatchers.IO) {
        if (loading || (hasData() && isFresh())) return@withContext false
        loading = true
        try {
            val req = Request.Builder().url(URL_EPG)
                .header("User-Agent", RadioApi.UA)
                .header("Referer", "$BASE/")
                .build()
            val text = RadioApi.client.newCall(req).execute().use { r ->
                if (!r.isSuccessful) return@withContext false
                r.body?.string().orEmpty()
            }
            val raw = JSONObject(text)
            val channels = raw.optJSONObject("channels") ?: return@withContext false
            val datas = raw.optJSONObject("data") ?: return@withContext false

            val now = System.currentTimeMillis()
            val cal = java.util.Calendar.getInstance().apply {
                set(java.util.Calendar.HOUR_OF_DAY, 0)
                set(java.util.Calendar.MINUTE, 0)
                set(java.util.Calendar.SECOND, 0)
                set(java.util.Calendar.MILLISECOND, 0)
            }
            val todayStart = cal.timeInMillis
            val horizon = now + AHEAD_MS

            // 整站一万多条节目里能播的只有库里那两千多个台：只留名字对得上的频道
            val keep = HashSet<String>()
            RadioApi.list().forEach { k ->
                val n = RadioApi.norm(k.name)
                if (n.isNotEmpty()) keep.add(n)
            }
            val restrict = keep.isNotEmpty()

            val out = JSONObject()
            val names = channels.keys()
            while (names.hasNext()) {
                val id = names.next()
                val nm = channels.optString(id).trim()
                if (nm.isEmpty()) continue
                val key = RadioApi.norm(nm)
                if (key.isEmpty()) continue
                if (restrict && !keep.contains(key)) continue
                val rows = datas.optJSONArray(id) ?: continue
                val sArr = org.json.JSONArray()
                val eArr = org.json.JSONArray()
                val tArr = org.json.JSONArray()
                for (i in 0 until rows.length()) {
                    val row = rows.optJSONArray(i) ?: continue
                    if (row.length() < 3) continue
                    val st = stamp(row.optString(0))
                    val en = stamp(row.optString(1))
                    if (st <= 0 || en <= st) continue
                    // 只要今天已经播过的（面板要能回看）和未来 36 小时
                    if (en < todayStart || st > horizon) continue
                    sArr.put(st); eArr.put(en); tArr.put(row.optString(2).trim())
                }
                if (sArr.length() > 0) {
                    out.put(
                        key,
                        JSONObject().put("s", sArr).put("e", eArr).put("t", tArr),
                    )
                }
            }
            if (out.length() == 0) return@withContext false
            val pack = JSONObject().put("at", now).put("ch", out)
            val json = pack.toString()
            apply(json)
            try {
                cacheFile(ctx).writeText(json)
            } catch (_: Throwable) {
            }
            true
        } catch (_: Throwable) {
            false
        } finally {
            loading = false
        }
    }

    private fun apply(txt: String) {
        val pack = JSONObject(txt)
        val ch = pack.optJSONObject("ch") ?: return
        val m = HashMap<String, List<Prog>>()
        val keys = ch.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            val o = ch.optJSONObject(k) ?: continue
            val s = o.optJSONArray("s") ?: continue
            val e = o.optJSONArray("e") ?: continue
            val t = o.optJSONArray("t") ?: continue
            val list = ArrayList<Prog>(s.length())
            for (i in 0 until s.length()) {
                list.add(Prog(s.optLong(i), e.optLong(i), t.optString(i)))
            }
            if (list.isNotEmpty()) m[k] = list
        }
        map = m
        at = pack.optLong("at", 0)
    }

    /** 20261122000000 → 本地时间毫秒 */
    private fun stamp(v: String): Long {
        if (v.length < 14) return 0
        return try {
            java.util.Calendar.getInstance().apply {
                clear()
                set(
                    v.substring(0, 4).toInt(), v.substring(4, 6).toInt() - 1,
                    v.substring(6, 8).toInt(), v.substring(8, 10).toInt(),
                    v.substring(10, 12).toInt(), v.substring(12, 14).toInt(),
                )
            }.timeInMillis
        } catch (_: Throwable) {
            0
        }
    }

    private fun progsOf(name: String): List<Prog> {
        if (!hasData()) return emptyList()
        val k = RadioApi.norm(name)
        if (k.isEmpty()) return emptyList()
        map[k]?.let { return it }
        // 少量台名会多带「广播/电台」尾巴，退一步按前缀找一次
        for ((kk, v) in map) {
            if (kk.length >= 4 && (kk.startsWith(k) || k.startsWith(kk))) return v
        }
        return emptyList()
    }

    /** 当前在播的节目；没有节目单返回 null */
    fun now(name: String): Prog? {
        val now = System.currentTimeMillis()
        return progsOf(name).firstOrNull { it.start <= now && now < it.end }
    }

    /** 下一档 */
    fun next(name: String): Prog? {
        val now = System.currentTimeMillis()
        return progsOf(name).firstOrNull { it.start > now }
    }

    /** 今天全天（含已经播完的），节目单面板用 */
    fun day(name: String): List<Prog> {
        val cal = java.util.Calendar.getInstance().apply {
            set(java.util.Calendar.HOUR_OF_DAY, 0)
            set(java.util.Calendar.MINUTE, 0)
            set(java.util.Calendar.SECOND, 0)
            set(java.util.Calendar.MILLISECOND, 0)
        }
        val start = cal.timeInMillis
        val end = start + 86400000
        // 只留今天：缓存里还有明天凌晨的节目，混进来会把「今日节目单」拖出一条尾巴
        return progsOf(name).filter { it.start < end && it.end > start }
    }

    fun hhmm(ms: Long): String {
        val c = java.util.Calendar.getInstance().apply { timeInMillis = ms }
        return String.format("%02d:%02d", c.get(java.util.Calendar.HOUR_OF_DAY), c.get(java.util.Calendar.MINUTE))
    }
}
