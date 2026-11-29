package com.cubacupa.mytvbox

import org.json.JSONObject

/** TVBox 配置里的一个站点。P0 只关心 type=3 的 spider 站点。 */
data class Site(
    val key: String,
    val name: String,
    val type: Int,
    val api: String,
    val searchable: Boolean = true,
    /** 原样透传给 spider.init(ctx, ext)：可能是 JSON 对象、数组，也可能是加密字符串 */
    val ext: String? = null,
) {
    val isSpider: Boolean get() = type == 3 || api.startsWith("csp_") || api.startsWith("js:")
    /** Kazumi 规则站：type=9 + kazumi:// 伪协议，不走 spider 引擎 */
    val isKazumi: Boolean get() = type == 9 && api.startsWith("kazumi://")
    /** csp_Xxx -> Xxx，作为 dex 里的类名 */
    val spiderClass: String?
        get() = if (api.startsWith("csp_")) api.removePrefix("csp_") else null
}

data class ParseSite(
    val name: String,
    val type: Int,
    val url: String,
    val ext: JSONObject? = null,
)

/** 配置里的一个直播源（txt 频道表 / m3u 播放列表） */
data class LiveCfg(
    val name: String = "",
    val url: String = "",
)

/** 完整配置 */
data class TvConfig(
    val spider: String?,      // "url;md5;hash" 三段式
    val sites: List<Site>,
    val parses: List<ParseSite>,
    val lives: List<LiveCfg> = emptyList(),
) {
    companion object {
        fun parse(json: String): TvConfig {
            val o = JSONObject(json)
            val spider = o.optString("spider").takeIf { it.isNotBlank() }
            val sites = mutableListOf<Site>()
            val arr = o.optJSONArray("sites")
            if (arr != null) for (i in 0 until arr.length()) {
                val s = arr.optJSONObject(i) ?: continue
                sites += Site(
                    key = s.optString("key"),
                    name = s.optString("name"),
                    type = s.optInt("type"),
                    api = s.optString("api"),
                    searchable = s.optInt("searchable", 1) == 1,
                    ext = when (val e = s.opt("ext")) {
                        null, JSONObject.NULL -> null
                        is String -> e
                        else -> e.toString()
                    },
                )
            }
            val parses = mutableListOf<ParseSite>()
            val parr = o.optJSONArray("parses")
            if (parr != null) for (i in 0 until parr.length()) {
                val p = parr.optJSONObject(i) ?: continue
                parses += ParseSite(
                    name = p.optString("name"),
                    type = p.optInt("type"),
                    url = p.optString("url"),
                    ext = p.optJSONObject("ext"),
                )
            }
            val lives = mutableListOf<LiveCfg>()
            o.optJSONArray("lives")?.let { larr ->
                for (i in 0 until larr.length()) {
                    val l = larr.optJSONObject(i) ?: continue
                    val u = l.optString("url").trim()
                    if (u.isEmpty()) continue
                    lives += LiveCfg(l.optString("name").ifEmpty { u }, u)
                }
            }
            return TvConfig(spider, sites, parses, lives)
        }
    }
}

/** spider 返回的 VOD 列表项（对 home/category/detail/search 通用） */
data class Vod(
    /** 可能是纯数字，也可能是 msearch:片名 / 站点自定义 id，必须按字符串透传 */
    val id: String = "",
    val tid: String = "",
    val name: String = "",
    val pic: String = "",
    val remark: String = "",
    val type: String = "",
    val year: String = "",
    val director: String = "",
    val actor: String = "",
    val descr: String = "",
    /** 站点自带的豆瓣 id / 评分，有就用，没有再去豆瓣补 */
    val doubanId: String = "",
    val doubanScore: String = "",
    val lines: List<PlayLine> = emptyList(),
) {
    /** 第一条线路的 flag / 剧集，兼容老调用 */
    val playFlag: String get() = lines.firstOrNull()?.flag.orEmpty()
    val playUrls: List<String> get() = lines.firstOrNull()?.urls ?: emptyList()
    val hasPlay: Boolean get() = lines.any { it.urls.isNotEmpty() }
}

/** 一条线路：flag 是线路名（如 m3u8 / 腾讯），urls 是分集地址，names 是与之一一对应的集名 */
data class PlayLine(
    val flag: String = "",
    val urls: List<String> = emptyList(),
    val names: List<String> = emptyList(),
)

/** homeContent 返回的分类。parentId 非空表示这是挂在一级分类下的二级分类 */
data class Category(
    val id: String,
    val name: String,
    val parentId: String = "",
)

/** 二级分类的一个维度，如「年份 / 地区 / 语言」，key 是传给 spider 的字段名 */
data class FilterGroup(
    val key: String = "",
    val name: String = "",
    val options: List<FilterOption> = emptyList(),
)

data class FilterOption(val name: String = "", val value: String = "")
