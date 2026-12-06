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
    /**
     * 站点自带解析库。配置里不少站（如 csp_XYQHiker 系）的类只在自己的 jar 里，
     * 顶层 spider 那个 jar 根本没有这个类；不按站点换 jar 就只会「分类加载失败」。
     * 形如 "./jar/XYQ1.jar" 或 "https://.../spider.txt;md5;HASH"，为空表示用顶层那份。
     */
    val jar: String? = null,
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
                    jar = s.optString("jar").trim().takeIf { it.isNotEmpty() },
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
    /** catvod 的 vod_tag：为 folder 时这一项是目录，id 不是详情 id，得再列一层 */
    val tag: String = "",
) {
    /** 第一条线路的 flag / 剧集，兼容老调用 */
    val playFlag: String get() = lines.firstOrNull()?.flag.orEmpty()
    val playUrls: List<String> get() = lines.firstOrNull()?.urls ?: emptyList()
    val hasPlay: Boolean get() = lines.any { it.urls.isNotEmpty() }
    val isFolder: Boolean get() = tag.equals("folder", ignoreCase = true)
}

/** 一条线路：flag 是线路名（如 m3u8 / 腾讯），urls 是分集地址，names 是与之一一对应的集名 */
data class PlayLine(
    val flag: String = "",
    val urls: List<String> = emptyList(),
    val names: List<String> = emptyList(),
)

/**
 * 剔除采集插件塞进来的「假线路」。
 *
 * csp_PanWebShare 这一类插件会挂一条弹幕站入口（名字如「摸鱼弹幕搜索」），
 * 混在线路里看着像一条备用源，点进去只会走到一个搜索页，拿来当集数还会多出一集。
 * 名字命中的直接不显示；全是被剔掉的情况保留原样，免得详情页空掉。
 */
fun List<PlayLine>.realLines(): List<PlayLine> {
    val kept = filterNot { it.isFakeLine() }
    return kept.ifEmpty { this }
}

/**
 * 线路顺序：主力网盘排最前。
 *
 * 采集站给的顺序没有准（同一条片子这次百度在第一个、下次就换成 UC），
 * 夸克转码最稳、转存过的副本能直接复用，就固定在第一位；
 * 其余线路保持站点原本的先后，用户切换时顺序不会跳来跳去。
 */
private const val PREFERRED_DISK = "夸克"

fun List<PlayLine>.preferDisks(): List<PlayLine> {
    if (size < 2) return this
    val first = filter { it.flag.contains(PREFERRED_DISK) }
    if (first.isEmpty() || first.size == size) return this
    return first + filterNot { it.flag.contains(PREFERRED_DISK) }
}

/**
 * 这条线路是不是插件挂的弹幕入口。
 *
 * 判断前先把名字里的空白、零宽字符、标点、emoji 全去掉再比对：
 * 插件会在名字里插不可见字符（摸鱼​弹幕搜索）来绕过按名字过滤，
 * 看着一模一样，`contains` 却匹配不上。
 */
fun PlayLine.isFakeLine(): Boolean {
    val key = flag.filter { it.isLetterOrDigit() }.lowercase()
    if (key.isNotEmpty()) {
        // 按单字判：插件会把「摸鱼」「弹幕」拆开插零宽字符，整词匹配靠不住，
        // 而「摸 / 弹 / 彈」这几个字不会出现在正常线路名里
        if (key.contains("弹") || key.contains("彈") || key.contains("摸")) return true
        if (key.contains("danmu") || key.contains("barrage")) return true
        if (key.contains("搜索") && key.length <= 8) return true
    }
    // 退一步看地址：弹幕入口给的是 msearch: 之类的伪协议，不是片源
    if (urls.isNotEmpty()) {
        val allFake = urls.all { u ->
            val s = u.trim().lowercase()
            s.startsWith("msearch:") || s.startsWith("danmu:") ||
                s.startsWith("barrage:") || s.contains("/danmu/")
        }
        if (allFake) return true
    }
    return false
}

/**
 * 播放列表的展示名。
 *
 * 网盘资源站会把同一部片子的不同网盘分享链塞进同一条线路（夸克 / UC / 百度），
 * 源又不给集名，直接按「第 N 集」显示就变成「第1集、第2集」——电影尤其离谱。
 * 所以：整条线路是不同网盘的分享链时按网盘名标成备用源；只有一条地址时就是正片。
 */
object EpNames {

    const val FEATURE = "正片"

    /**
     * 去重后的（地址, 集名）。
     * 源经常把同一个分享链在同一条线路里重复塞两遍，直接按条数显示就成了「第1集、第1集」。
     */
    fun pairs(line: PlayLine): List<Pair<String, String>> {
        val seen = LinkedHashMap<String, String>()
        line.urls.forEachIndexed { i, u ->
            if (u.isBlank() || seen.containsKey(u)) return@forEachIndexed
            seen[u] = line.names.getOrNull(i).orEmpty()
        }
        return seen.map { (u, n) -> u to n }
    }

    fun urls(line: PlayLine): List<String> = pairs(line).map { it.first }

    /** 不是连续剧：只剩一条地址，或几条不同网盘的备用源 */
    fun isMovie(line: PlayLine): Boolean {
        val p = pairs(line)
        return p.size <= 1 || altLabels(p) != null
    }

    fun of(line: PlayLine): List<String> {
        val p = pairs(line)
        altLabels(p)?.let { return it }
        if (p.size <= 1) return listOf(FEATURE)
        return p.mapIndexed { i, e -> epTitle(e.second, i) }
    }

    // 扩展名不一定在结尾：网盘站常给「[2.4GB]片名.S01E01....mp4【片名[全29集]】」
    private val VID_EXT = Regex("\\.(mp4|mkv|iso|m2ts|mts|ts|avi|mov|flv|wmv|rmvb|rm|mpg|vob|m4v|m3u8)(?:[^a-zA-Z0-9]|$)",
        RegexOption.IGNORE_CASE)
    /** 从文件名/集名里认出集号，认不出返回 null（排序用，别按字符串比 S01E10 和 S01E2） */
    fun episodeNo(raw: String): Int? {
        VID_SXXEXX.find(raw)?.let { return it.groupValues[2].toIntOrNull() }
        VID_E_ONLY.find(raw)?.let { return it.groupValues[1].toIntOrNull() }
        VID_CN_EP.find(raw)?.let { return it.groupValues[1].toIntOrNull() }
        return null
    }

    private val VID_SXXEXX = Regex("[Ss](\\d{1,2})[ ._-]?[Ee](\\d{1,3})")
    /**
     * 没有季号、只有集标的写法：「全季 E07」「XXX-1 E07」。
     * 蓝光原盘的分享常这么命名，认不出集号就排不出序、也判断不了哪几个文件是同一集的不同版本。
     */
    private val VID_E_ONLY = Regex("(?:^|[^A-Za-z])[Ee](\\d{1,3})(?![0-9])")
    private val VID_CN_EP = Regex("第\\s*(\\d{1,4})\\s*[集话話]")
    // 「01.mp4」「12 - 标题.mp4」这种开头就是集号的
    private val VID_LEAD_NUM = Regex("^\\s*(\\d{1,3})\\s*[.\\s_-]")

    /**
     * 无集号的文件名 → 展示名。同一部电影在网盘里放几个文件（不同画质/正片+花絮）时，
     * 绝不能编成「第N集」，否则用户以为是连续剧。有画质标记就显示画质，
     * 否则显示去掉扩展名和大小标记的文件名。
     */
    fun fileLabel(raw: String): String {
        val q = VariantSplit.qualityOf(raw)
        if (q.isNotBlank()) {
            val parts = q.split("+").filter { it.isNotBlank() }
            return if (parts.size <= 2) q else parts.take(2).joinToString("+")
        }
        var s = raw.replace(Regex("(?i)\\[[\\d.]+\\s*[GMT]?B\\]"), "")
            .replace(Regex("【[^】]*】"), "")
            .replace(Regex("(?i)\\.(mp4|mkv|iso|m2ts|mts|ts|avi|mov|flv|wmv|rmvb|rm|mpg|vob|m4v)$"), "")
            .trim(' ', '-', '_', '.', '【', '】')
        if (s.length > 14) s = s.take(14)
        return s
    }

    /**
     * 集名本身就是网盘文件名时（115/夸克单集封装常见），从 SxxExx 或「第N集」里提出集号。
     * 认不出集号的一律按文件名展示，不再按序编造「第N集」。
     */
    private fun epTitle(raw: String, i: Int): String {
        if (raw.isBlank()) return "第${i + 1}集"
        VID_SXXEXX.find(raw)?.let { return "第${it.groupValues[2].toInt()}集" }
        VID_E_ONLY.find(raw)?.let { return "第${it.groupValues[1].toInt()}集" }
        VID_CN_EP.find(raw)?.let { return "第${it.groupValues[1].toInt()}集" }
        if (!VID_EXT.containsMatchIn(raw)) return raw
        VID_LEAD_NUM.find(raw)?.let { return "第${it.groupValues[1].toInt()}集" }
        return fileLabel(raw).ifBlank { "文件${i + 1}" }
    }

    /** 这一串是连续剧分集（按钮都是「第N集」）还是同一部电影的多个文件 */
    fun isEpisodeList(names: List<String>): Boolean =
        names.isNotEmpty() && names.all { VID_CN_EP.matches(it) }

    /** 同一线路里每条地址分别来自不同网盘 → 它们是同一部片子的备用源，不是分集 */
    private fun altLabels(pairs: List<Pair<String, String>>): List<String>? {
        if (pairs.size < 2 || pairs.size > 4) return null
        // 网盘展开出来的分集指向同一个分享，只是文件序号不同，别当成备用源
        if (pairs.any { it.first.contains("#tvbox_fi=") }) return null
        val labels = pairs.map { NetDiskResolver.diskLabel(it.first) ?: return null }
        return if (labels.toSet().size == labels.size) labels else null
    }
}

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

/** 备注里是「更新至20集 / 4K / HD」这类短标记，超过这个长度才当成简介文本 */
private const val DESC_FROM_REMARK_MIN = 30

/**
 * 详情页没给简介时，用列表页带过来的长文本备注兜底。
 *
 * 网盘资源站（csp_PanWebShare 这一类）的详情页解析只填了片名/海报/线路，
 * 简介往往只有列表项里那句备注 —— 直接丢掉就变成「暂无简介」。
 */
fun Vod.descrWithFallback(listVod: Vod?): String {
    if (descr.isNotBlank()) return descr
    val own = remark.trim()
    if (own.length >= DESC_FROM_REMARK_MIN) return own
    val fromList = listVod?.remark?.trim().orEmpty()
    return if (fromList.length >= DESC_FROM_REMARK_MIN) fromList else ""
}

/**
 * 详情页最终显示的简介：站点文本和豆瓣简介里取更完整的那份。
 *
 * 网盘资源站的站点文本常常是半截介绍（一两行），豆瓣那 150 字反而完整；
 * 反过来站点自己给了长简介时也不会被豆瓣的短版本盖掉。
 */
fun Vod.descBest(listVod: Vod?): String {
    val own = descrWithFallback(listVod)
    val db = DoubanStore.introOf(this)
    return if (db.length > own.length + 10) db else own
}
