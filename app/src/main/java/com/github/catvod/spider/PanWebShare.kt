package com.github.catvod.spider

import android.content.Context
import com.github.catvod.crawler.Spider
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit
import java.util.regex.Pattern

/**
 * 网盘分享站爬虫。
 *
 * 配置 ext 形如 {"site":["https://...","https://..."]}，
 * init 逐个 HEAD 探测，取第一个可用地址作为站点根。
 * 站点页面是 macCMS 风格的 HTML，按固定选择器解析。
 */
class PanWebShare : Spider() {

    companion object {
        private const val UA =
            "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/117.0.0.0 Safari/537.36"
        private const val SEP = "\$\$\$"

        private val FILTERS = JSONObject("""{"1":[{"key":"cateId","name":"类型","value":[{"n":"全部","v":"1"},{"n":"科幻片","v":"6"},{"n":"爱情片","v":"7"},{"n":"战争片","v":"8"},{"n":"恐怖片","v":"9"},{"n":"高码片","v":"10"},{"n":"动画片","v":"11"},{"n":"动作片","v":"12"}]},{"key":"class","name":"剧情","value":[{"n":"全部","v":""},{"n":"喜剧","v":"喜剧"},{"n":"爱情","v":"爱情"},{"n":"恐怖","v":"恐怖"},{"n":"动作","v":"动作"},{"n":"科幻","v":"科幻"},{"n":"剧情","v":"剧情"},{"n":"战争","v":"战争"},{"n":"警匪","v":"警匪"},{"n":"犯罪","v":"犯罪"},{"n":"动画","v":"动画"},{"n":"奇幻","v":"奇幻"},{"n":"武侠","v":"武侠"},{"n":"冒险","v":"冒险"},{"n":"枪战","v":"枪战"},{"n":"悬疑","v":"悬疑"},{"n":"惊悚","v":"惊悚"},{"n":"经典","v":"经典"}]},{"key":"area","name":"地区","value":[{"n":"全部","v":""},{"n":"大陆","v":"大陆"},{"n":"香港","v":"香港"},{"n":"台湾","v":"台湾"},{"n":"美国","v":"美国"},{"n":"法国","v":"法国"},{"n":"英国","v":"英国"},{"n":"日本","v":"日本"},{"n":"韩国","v":"韩国"},{"n":"德国","v":"德国"},{"n":"泰国","v":"泰国"},{"n":"印度","v":"印度"},{"n":"意大利","v":"意大利"},{"n":"西班牙","v":"西班牙"},{"n":"加拿大","v":"加拿大"},{"n":"其他","v":"其他"}]},{"key":"year","name":"年份","value":[{"n":"全部","v":""},{"n":"2026","v":"2026"},{"n":"2025","v":"2025"},{"n":"2024","v":"2024"},{"n":"2023","v":"2023"},{"n":"2022","v":"2022"},{"n":"2021","v":"2021"},{"n":"2020","v":"2020"},{"n":"2019","v":"2019"},{"n":"2018","v":"2018"},{"n":"2017","v":"2017"},{"n":"2016","v":"2016"},{"n":"2015","v":"2015"},{"n":"2014","v":"2014"},{"n":"2013","v":"2013"},{"n":"2012","v":"2012"},{"n":"2011","v":"2011"},{"n":"2010","v":"2010"}]},{"key":"by","name":"排序","value":[{"n":"时间","v":"time"},{"n":"人气","v":"hits"},{"n":"评分","v":"score"}]}],"2":[{"key":"cateId","name":"类型","value":[{"n":"全部","v":"2"},{"n":"国产剧","v":"13"},{"n":"日韩剧","v":"14"},{"n":"欧美剧","v":"15"},{"n":"港台剧","v":"16"}]},{"key":"class","name":"剧情","value":[{"n":"全部","v":""},{"n":"古装","v":"古装"},{"n":"战争","v":"战争"},{"n":"青春偶像","v":"青春偶像"},{"n":"喜剧","v":"喜剧"},{"n":"家庭","v":"家庭"},{"n":"犯罪","v":"犯罪"},{"n":"动作","v":"动作"},{"n":"奇幻","v":"奇幻"},{"n":"剧情","v":"剧情"},{"n":"历史","v":"历史"},{"n":"经典","v":"经典"},{"n":"乡村","v":"乡村"},{"n":"情景","v":"情景"},{"n":"商战","v":"商战"},{"n":"网剧","v":"网剧"},{"n":"其他","v":"其他"}]},{"key":"area","name":"地区","value":[{"n":"全部","v":""},{"n":"大陆","v":"大陆"},{"n":"香港","v":"香港"},{"n":"台湾","v":"台湾"},{"n":"美国","v":"美国"},{"n":"日本","v":"日本"},{"n":"韩国","v":"韩国"},{"n":"泰国","v":"泰国"},{"n":"英国","v":"英国"},{"n":"新加坡","v":"新加坡"},{"n":"其他","v":"其他"}]},{"key":"year","name":"年份","value":[{"n":"全部","v":""},{"n":"2026","v":"2026"},{"n":"2025","v":"2025"},{"n":"2024","v":"2024"},{"n":"2023","v":"2023"},{"n":"2022","v":"2022"},{"n":"2021","v":"2021"},{"n":"2020","v":"2020"},{"n":"2019","v":"2019"},{"n":"2018","v":"2018"},{"n":"2017","v":"2017"},{"n":"2016","v":"2016"},{"n":"2015","v":"2015"},{"n":"2014","v":"2014"},{"n":"2013","v":"2013"},{"n":"2012","v":"2012"},{"n":"2011","v":"2011"},{"n":"2010","v":"2010"}]},{"key":"by","name":"排序","value":[{"n":"时间","v":"time"},{"n":"人气","v":"hits"},{"n":"评分","v":"score"}]}],"3":[{"key":"cateId","name":"类型","value":[{"n":"全部","v":"3"},{"n":"日韩","v":"22"},{"n":"国产","v":"20"},{"n":"欧美","v":"21"}]},{"key":"year","name":"年份","value":[{"n":"全部","v":""},{"n":"2026","v":"2026"},{"n":"2025","v":"2025"},{"n":"2024","v":"2024"},{"n":"2023","v":"2023"},{"n":"2022","v":"2022"},{"n":"2021","v":"2021"},{"n":"2020","v":"2020"},{"n":"2019","v":"2019"},{"n":"2018","v":"2018"},{"n":"2017","v":"2017"},{"n":"2016","v":"2016"},{"n":"2015","v":"2015"},{"n":"2014","v":"2014"},{"n":"2013","v":"2013"},{"n":"2012","v":"2012"},{"n":"2011","v":"2011"},{"n":"2010","v":"2010"},{"n":"2009","v":"2009"},{"n":"2008","v":"2008"},{"n":"2007","v":"2007"},{"n":"2006","v":"2006"},{"n":"2005","v":"2005"},{"n":"2004","v":"2004"}]},{"key":"by","name":"排序","value":[{"n":"时间","v":"time"},{"n":"人气","v":"hits"},{"n":"评分","v":"score"}]}],"4":[{"key":"area","name":"地区","value":[{"n":"全部","v":""},{"n":"大陆","v":"大陆"},{"n":"日本","v":"日本"},{"n":"欧美","v":"欧美"},{"n":"其他","v":"其他"}]},{"key":"year","name":"年份","value":[{"n":"全部","v":""},{"n":"2026","v":"2026"},{"n":"2025","v":"2025"},{"n":"2024","v":"2024"},{"n":"2023","v":"2023"},{"n":"2022","v":"2022"},{"n":"2021","v":"2021"},{"n":"2020","v":"2020"},{"n":"2019","v":"2019"},{"n":"2018","v":"2018"},{"n":"2017","v":"2017"},{"n":"2016","v":"2016"},{"n":"2015","v":"2015"},{"n":"2014","v":"2014"},{"n":"2013","v":"2013"},{"n":"2012","v":"2012"},{"n":"2011","v":"2011"},{"n":"2010","v":"2010"},{"n":"2009","v":"2009"},{"n":"2008","v":"2008"},{"n":"2007","v":"2007"},{"n":"2006","v":"2006"},{"n":"2005","v":"2005"},{"n":"2004","v":"2004"}]},{"key":"by","name":"排序","value":[{"n":"时间","v":"time"},{"n":"人气","v":"hits"},{"n":"评分","v":"score"}]}],"5":[{"key":"year","name":"年份","value":[{"n":"全部","v":""},{"n":"2026","v":"2026"},{"n":"2025","v":"2025"},{"n":"2024","v":"2024"},{"n":"2023","v":"2023"},{"n":"2022","v":"2022"},{"n":"2021","v":"2021"},{"n":"2020","v":"2020"},{"n":"2019","v":"2019"},{"n":"2018","v":"2018"},{"n":"2017","v":"2017"},{"n":"2016","v":"2016"},{"n":"2015","v":"2015"},{"n":"2014","v":"2014"},{"n":"2013","v":"2013"},{"n":"2012","v":"2012"},{"n":"2011","v":"2011"},{"n":"2010","v":"2010"}]},{"key":"by","name":"排序","value":[{"n":"时间","v":"time"},{"n":"人气","v":"hits"},{"n":"评分","v":"score"}]}],"26":[{"key":"cateId","name":"类型","value":[{"n":"全部","v":"26"},{"n":"高分电影","v":"29"},{"n":"高分剧集","v":"27"},{"n":"高分外剧","v":"30"},{"n":"国漫之光","v":"28"}]},{"key":"year","name":"年份","value":[{"n":"全部","v":""},{"n":"2026","v":"2026"},{"n":"2025","v":"2025"},{"n":"2024","v":"2024"},{"n":"2023","v":"2023"},{"n":"2022","v":"2022"},{"n":"2021","v":"2021"},{"n":"2020","v":"2020"},{"n":"2019","v":"2019"},{"n":"2018","v":"2018"},{"n":"2017","v":"2017"},{"n":"2016","v":"2016"},{"n":"2015","v":"2015"},{"n":"2014","v":"2014"},{"n":"2013","v":"2013"},{"n":"2012","v":"2012"},{"n":"2011","v":"2011"},{"n":"2010","v":"2010"},{"n":"2009","v":"2009"},{"n":"2008","v":"2008"},{"n":"2007","v":"2007"},{"n":"2006","v":"2006"},{"n":"2005","v":"2005"},{"n":"2004","v":"2004"}]},{"key":"by","name":"排序","value":[{"n":"时间","v":"time"},{"n":"人气","v":"hits"},{"n":"评分","v":"score"}]}]}""")

        private val ALI = Pattern.compile("""(www\.aliyundrive\.com|www\.alipan\.com)/s/([^/]+)(/folder/([^/]+))?""")
        private val QUARK = Pattern.compile("""pan\.quark\.cn/s/([^/?#]+)(?:#/list/share)?(?:\?pwd=([^&]+))?(?:[#&].*)?$""")
        private val UC = Pattern.compile("""drive\.uc\.cn/s/([0-9a-fA-F]{8,20})(?:\?pwd=([^&]+))?(?:\?public=1)?(?:[#&].*)?$""")
        private val CLOUD189 = Pattern.compile("""cloud\.189\.(?:cn|com)/(?:[^/?#]+/)?(?:share\.html#/)?t/([A-Za-z0-9]+)(?:\?pwd=([A-Za-z0-9]+)|[（(]访问码：([A-Za-z0-9]+)[）)])?""")
        private val PAN123 = Pattern.compile("""(?:www\.)?123(?:[a-zA-Z0-9]{3}|pan)\.(?:com|cn)/(?:s|123pan)/([^/?#]+)(?:\?pwd=([^&#]+))?(?:[&#].*)?$""")
        private val BAIDU = Pattern.compile("""pan\.baidu\.com/(?:s/1([^?]+)\?pwd=([^&]+)$|share/init\?surl=([^&]+)(?:&pwd=([^&]+))?)""")
        private val XUNLEI = Pattern.compile("""pan\.xunlei\.com/s/([^?#/]+)(?:\?pwd=([^&#]+))?""")

        private fun detectFlag(url: String): String = when {
            ALI.matcher(url).find() -> "阿里"
            QUARK.matcher(url).find() -> "夸克"
            UC.matcher(url).find() -> "UC"
            CLOUD189.matcher(url).find() -> "天翼"
            PAN123.matcher(url).find() -> "123"
            BAIDU.matcher(url).find() -> "百度"
            XUNLEI.matcher(url).find() -> "迅雷"
            else -> "直链"
        }

        private fun attr(tag: String, name: String): String {
            val m = Pattern.compile("""$name\s*=\s*"([^"]*)"""").matcher(tag)
            return if (m.find()) m.group(1) else ""
        }

        private fun first(html: String, regex: String, group: Int = 1): String {
            val m = Pattern.compile(regex).matcher(html)
            return if (m.find()) m.group(group) else ""
        }

        /** 按重复标记切块，每块截止到下一个标记，避免正则跨区块误匹配 */
        private fun chunks(html: String, marker: String): List<String> {
            val out = ArrayList<String>()
            var pos = 0
            while (true) {
                val i = html.indexOf(marker, pos)
                if (i < 0) break
                val next = html.indexOf(marker, i + marker.length)
                val end = if (next < 0) (i + 6000).coerceAtMost(html.length) else next
                out.add(html.substring(i, end))
                pos = i + marker.length
            }
            return out
        }

        /** 原版遇到拼接错的地址时，从最后一个 http 开始重新截取 */
        private fun cleanPic(raw: String): String {
            val i = raw.lastIndexOf("http")
            val v = if (i >= 0) raw.substring(i) else raw
            return if (v.contains("douban")) {
                "$v@Headers={\"User-Agent\":\"Mozilla/5.0 (Linux; Android 13; V2049A Build/TP1A.220624.014; wv) AppleWebKit/537.36 (KHTML, like Gecko) Version/4.0 Chrome/116.0.0.0 Mobile Safari/537.36\",\"Referer\":\"https://www.douban.com\"}"
            } else v
        }
    }

    private var base = ""
    private val http = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    override fun init(context: Context, extend: String) {
        if (extend.isBlank()) return
        val sites = try {
            JSONObject(extend).optJSONArray("site")
        } catch (e: Exception) {
            null
        } ?: return
        var firstUrl = ""
        for (i in 0 until sites.length()) {
            val url = sites.optString(i).trim()
            if (url.isEmpty()) continue
            if (firstUrl.isEmpty()) firstUrl = url
            try {
                val resp = http.newCall(Request.Builder().url(url).head().build()).execute()
                resp.use {
                    if (it.code in 200..399) {
                        base = url
                        return
                    }
                }
            } catch (e: Exception) {
                // 换下一个地址
            }
        }
        // HEAD 被挡时退回第一个地址，后续 GET 仍能取到页面
        if (base.isEmpty()) base = firstUrl
    }

    private fun get(url: String): String {
        if (url.isBlank()) return ""
        val req = Request.Builder()
            .url(url)
            .header("User-Agent", UA)
            .header("Referer", if (base.isBlank()) url else "$base/")
            .build()
        return try {
            http.newCall(req).execute().use { r ->
                if (r.isSuccessful) r.body?.string().orEmpty() else ""
            }
        } catch (e: Exception) {
            ""
        }
    }

    private fun parseItems(html: String): JSONArray {
        val list = JSONArray()
        for (chunk in chunks(html, """<div class="module-item">""")) {
            val tag = first(chunk, """(<a\s[^>]*href="[^"]*?/vod/detail/id/\d+\.html"[^>]*>)""")
            if (tag.isEmpty()) continue
            val href = attr(tag, "href")
            var name = attr(tag, "title")
            if (name.isEmpty()) name = first(chunk, """<div class="module-item-style video-name"[^>]*>\s*<a[^>]*>([^<]*)</a>""")
            val pic = cleanPic(first(chunk, """data-src="([^"]+)""""))
            val caption = first(chunk, """class="module-item-caption"[^>]*>(.*?)</div>""")
            val remarks = StringBuilder()
            val sm = Pattern.compile("""<span[^>]*>([^<]*)</span>""").matcher(caption)
            while (sm.find()) remarks.append(sm.group(1)).append(' ')
            if (remarks.isEmpty()) {
                val text = first(chunk, """class="module-item-style video-text"[^>]*>([^<]*)<""")
                if (text.isNotBlank()) remarks.append(text.trim())
            }
            list.put(
                JSONObject()
                    .put("vod_id", href)
                    .put("vod_name", name)
                    .put("vod_pic", pic)
                    .put("vod_remarks", remarks.toString().trim())
            )
        }
        return list
    }

    override fun homeContent(filter: Boolean): String {
        val html = get(base)
        val classes = JSONArray()
        val tm = Pattern.compile("""<span[^>]*class="[^"]*module-tab-item[^"]*"[^>]*>""").matcher(html)
        while (tm.find()) {
            val tag = tm.group()
            val id = attr(tag, "data-id")
            val name = attr(tag, "data-name")
            if (id.isEmpty() || id == "0" || name.contains("115")) continue
            if (classes.length() >= 7) break
            classes.put(JSONObject().put("type_id", id).put("type_name", name))
        }
        return JSONObject()
            .put("class", classes)
            .put("list", if (html.isEmpty()) JSONArray() else parseItems(html))
            .put("filters", FILTERS)
            .toString()
    }

    override fun categoryContent(
        tid: String,
        pg: String,
        filter: Boolean,
        extend: HashMap<String, String>,
    ): String {
        val e = extend
        val id = e["cateId"]?.takeIf { it.isNotBlank() } ?: tid
        val part = StringBuilder()
        e["class"]?.takeIf { it.isNotBlank() }?.let { part.append("/class/").append(it) }
        e["area"]?.takeIf { it.isNotBlank() }?.let { part.append("/area/").append(it) }
        e["lang"]?.takeIf { it.isNotBlank() }?.let { part.append("/lang/").append(it) }
        e["year"]?.takeIf { it.isNotBlank() }?.let { part.append("/year/").append(it) }
        e["by"]?.takeIf { it.isNotBlank() }?.let { part.append("/by/").append(it) }
        val url = "$base/index.php/vod/show/id/$id/page/$pg$part.html"
        return JSONObject().put("list", parseItems(get(url))).toString()
    }

    override fun searchContent(key: String, quick: Boolean, pg: String): String {
        val url = "$base/index.php/vod/search/wd/" + URLEncoder.encode(key, "UTF-8") + ".html"
        val html = get(url)
        val list = JSONArray()
        for (chunk in chunks(html, """<div class="module-search-item">""")) {
            val tag = first(chunk, """(<a\s[^>]*href="[^"]*?/vod/detail/id/\d+\.html"[^>]*>)""")
            if (tag.isEmpty()) continue
            val name = attr(tag, "title")
            val pic = cleanPic(first(chunk, """data-src="([^"]+)""""))
            val serial = first(chunk, """class="video-serial"[^>]*>([^<]*)<""")
            list.put(
                JSONObject()
                    .put("vod_id", attr(tag, "href"))
                    .put("vod_name", name)
                    .put("vod_pic", pic)
                    .put("vod_remarks", serial)
            )
        }
        return JSONObject().put("list", list).toString()
    }

    override fun detailContent(ids: MutableList<String>): String {
        val id = ids.firstOrNull().orEmpty()
        val url = if (id.startsWith("http")) id else "$base$id"
        val html = get(url)
        if (html.isEmpty()) return """{"list":[]}"""

        val grouped = LinkedHashMap<String, MutableList<Pair<String, String>>>()
        val lm = Pattern.compile("""data-clipboard-text="([^"]+)"[^>]*title="([^"]*)"""").matcher(html)
        while (lm.find()) {
            val link = lm.group(1)
            val title = lm.group(2)
            val ep = Regex("第[^第]{0,12}?集").find(title)?.value ?: "播放"
            val flag = detectFlag(link)
            grouped.getOrPut(flag) { ArrayList() }.add(ep to link)
        }
        val flags = StringBuilder()
        val plays = StringBuilder()
        for ((flag, items) in grouped) {
            if (flags.isNotEmpty()) {
                flags.append(SEP)
                plays.append(SEP)
            }
            flags.append(flag)
            plays.append(items.joinToString("#") { it.first + "$" + it.second })
        }

        val pic = cleanPic(first(html, """data-src="([^"]+)""""))
        val vod = JSONObject()
            .put("vod_id", id)
            .put("vod_name", first(html, """<h1[^>]*class="[^"]*page-title[^"]*"[^>]*>([^<]*)<"""))
            .put("vod_pic", pic)
            .put("vod_remarks", first(html, """class="video-info-header"[\s\S]{0,4000}?class="tag-link"[^>]*>([^<]*)<"""))
            .put("vod_play_from", flags.toString())
            .put("vod_play_url", plays.toString())
        return JSONObject().put("list", JSONArray().put(vod)).toString()
    }

    override fun playerContent(flag: String, id: String, vipFlags: MutableList<String>): String {
        return JSONObject()
            .put("parse", 1)
            .put("play", id)
            .put("flag", flag)
            .toString()
    }
}
