package com.cubacupa.mytvbox

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/**
 * Default 不是磁盘上的配置文件：每次要用时由代码现场拼一段 JSON。
 *
 * 拼装顺序：HEAD + 内置站（去掉移除清单里的）+ 用户收集站 + TAIL。
 * 伪地址 builtin://default 和 builtin://live 走正常的「地址簿 → 导入 → 解析」链路，
 * 只在取文本这一步拦下来，不发网络请求、断网可用。
 */
object BuiltinDefault {

    const val URL = "builtin://default"
    const val LIVE_URL = "builtin://live"
    const val NAME = "Default"
    const val DESC = "可把试出来的站点收进来"

    /** 预置点播站：空。Default 只放用户自己收进来的站点，直播与电台走各自的内置表。 */
    val SITES: List<Site> = emptyList()

    val BUILTIN_APIS: List<String> = SITES.map { MySitesStore.normApi(it.api) }

    fun isBuiltinUrl(url: String): Boolean = url.trim().equals(URL, true)

    /** 当前实际参与拼装的内置站数（扣掉已被移除的） */
    fun activeBuiltinCount(ctx: Context): Int {
        val removed = MySitesStore.removed(ctx).toSet()
        return SITES.count { MySitesStore.normApi(it.api) !in removed }
    }

    /** 每次都重新拼；用户数据只放在两个清单里，不缓存拼好的文本 */
    fun build(ctx: Context): String {
        val removed = MySitesStore.removed(ctx).toSet()
        val root = JSONObject()
        root.put("name", NAME)
        val sites = JSONArray()
        val allSites = SITES.filterNot { MySitesStore.normApi(it.api) in removed } +
            MySitesStore.collected(ctx)
        allSites.forEach { sites.put(siteJson(it)) }
        root.put("sites", sites)
        // 收了 spider 站才带 jar 地址：只有 CMS 站时下载 jar 是白等，还拖慢首屏。
        // 内置站都是 type=1 的 CMS，所以这里完全由用户收集的站决定。
        if (allSites.any { it.spiderClass != null }) {
            ConfigRepository.getSpiderSpec(ctx).takeIf { it.startsWith("http") }?.let {
                root.put("spider", it)
            }
        }
        root.put("parses", JSONArray())
        root.put(
            "lives",
            JSONArray().put(
                JSONObject()
                    .put("name", "内置直播")
                    .put("type", 1)
                    .put("url", LIVE_URL),
            ),
        )
        root.put("flags", JSONArray().put("youku").put("qq").put("iqiyi").put("mgtv"))
        return root.toString()
    }

    private fun siteJson(s: Site): JSONObject = JSONObject()
        .put("key", s.key)
        .put("name", s.name)
        .put("type", s.type)
        .put("api", s.api)
        .put("searchable", if (s.searchable) 1 else 0)
        .put("quickSearch", 1)
        .put("filterable", 0)
        .also { s.ext?.let { ext -> it.put("ext", ext) } }
        // 收进 Default 的站也要带上自己的解析库，XYQHiker 这类站只在自带 jar 里有类
        .also { s.jar?.let { jar -> it.put("jar", SpiderEngine.siteJarUrl(jar) ?: jar) } }

    /** rawfile 读不到时的兜底，保证直播页不会空白 */
    const val LIVE_FALLBACK = """#EXTM3U
#EXTINF:-1 tvg-id="CCTV1" group-title="央视频道",CCTV-1
http://63.141.230.178:82/gslb/zbdq5.m3u8?id=cctv1hd
#EXTINF:-1 tvg-id="CCTV10" group-title="央视频道",CCTV-10
http://38.75.136.137:98/gslb/dsdqbv/cctv10hd.m3u8?auth=test20251009
#EXTINF:-1 tvg-id="CCTV11" group-title="央视频道",CCTV-11
http://74.91.26.218:82/live/cctv11hd.m3u8
#EXTINF:-1 tvg-id="CCTV13" group-title="央视频道",CCTV-13
http://74.91.26.218:82/live/cctv13hd.m3u8
"""
}
