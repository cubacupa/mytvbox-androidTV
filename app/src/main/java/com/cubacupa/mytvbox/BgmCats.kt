package com.cubacupa.mytvbox

import android.app.Activity

/**
 * 规则站（Kazumi 规则）的分类浏览。
 *
 * Kazumi 的规则格式只有「搜索 + 选集」，压根没有分类字段——规则站在客户端本来是一坨平的
 * 搜索结果。但这类站（尤其 macCMS 系）网页上自带完整分类：`/vodshow/{type}--------{page}---.html`。
 * 这里用「站点指纹 → 分类预设」把网页上现成的分类接回来，规则本身不用改。
 *
 * 两类实现：
 * - 网页分类：抓列表页，按 4 个 XPath 取 条目/片名/链接/海报；
 * - API 分类：站点只给 JSON 接口（giriGiriLove 这类），把分类名当 vod_class 传给列表接口。
 *
 * 地址只写路径，主机名取规则的 baseURL——这类站常换域名，写死主机必然失效。
 */
object BgmCats {

    data class Cat(
        val name: String,
        /** 列表页地址模板，`@page` 换页码；API 型留空 */
        val url: String = "",
        val list: String = "",
        val nameX: String = "",
        val href: String = "",
        val pic: String = "",
        /** API 型分类：把该参数名换成 apiValue（giri 是 vod_class） */
        val apiParam: String = "",
        val apiValue: String = "",
    ) {
        val isApi: Boolean get() = apiParam.isNotBlank()
    }

    // ---------------- 网页结构 ----------------

    private const val SEVEN_LIST = "//div[contains(@class,\"video\") and contains(@class,\"anim\")]"
    private const val SEVEN_NAME = "//div[@class=\"video-name\"]"
    private const val SEVEN_HREF = "//a[@class=\"video-wrapper\"]"
    private const val SEVEN_PIC = "//img[@class=\"videoimg\"]"

    private const val AAFUN_LIST = "//li[contains(@class,\"hl-list-item\")]"
    private const val AAFUN_NAME = "//div[contains(@class,\"hl-item-title\")]/a"
    private const val AAFUN_HREF = "//a[contains(@class,\"hl-item-thumb\")]"
    private const val AAFUN_PIC = "//a[contains(@class,\"hl-item-thumb\")]"

    private const val LMM_LIST = "//div[contains(@class,\"video-img-box\")]"
    private const val LMM_NAME = "//h6[contains(@class,\"title\")]/a"
    private const val LMM_HREF = "//div[contains(@class,\"img-box\")]//a[@href]"
    private const val LMM_PIC = "//img[contains(@class,\"lazyload\")]"

    private fun seven(name: String, path: String) = Cat(
        name = name,
        url = "/vodshow/$path@page---.html",
        list = SEVEN_LIST, nameX = SEVEN_NAME, href = SEVEN_HREF, pic = SEVEN_PIC,
    )

    private fun aafun(name: String, typeId: String) = Cat(
        name = name,
        url = "/browse/$typeId--------@page---.html",
        list = AAFUN_LIST, nameX = AAFUN_NAME, href = AAFUN_HREF, pic = AAFUN_PIC,
    )

    private fun lmm(name: String, slug: String) = Cat(
        name = name,
        // 第 1 页没有后缀，第 N 页是 _N，所以模板把下划线一起放进占位里
        url = "/type/${slug}_@page.html",
        list = LMM_LIST, nameX = LMM_NAME, href = LMM_HREF, pic = LMM_PIC,
    )

    private fun giri(name: String) = Cat(name = name, apiParam = "vod_class", apiValue = name)

    // ---------------- 预设表 ----------------

    private val SEVEN_CATS = listOf(
        seven("TV番剧", "1--------"),
        seven("剧场电影", "2--------"),
        seven("特摄剧", "4--------"),
        seven("番剧·日本", "1-%E6%97%A5%E6%9C%AC-------"),
        seven("番剧·异世界", "1---%E5%BC%82%E4%B8%96%E7%95%8C-----"),
        seven("番剧·热血", "1---%E7%83%AD%E8%A1%80-----"),
        seven("番剧·战斗", "1---%E6%88%98%E6%96%97-----"),
        seven("番剧·奇幻", "1---%E5%A5%87%E5%B9%BB-----"),
        seven("番剧·冒险", "1---%E5%86%92%E9%99%A9-----"),
        seven("番剧·恋爱", "1---%E6%81%8B%E7%88%B1-----"),
        seven("番剧·搞笑", "1---%E6%90%9E%E7%AC%91-----"),
        seven("番剧·日常", "1---%E6%97%A5%E5%B8%B8-----"),
        seven("番剧·科幻", "1---%E7%A7%91%E5%B9%BB-----"),
        seven("番剧·校园", "1---%E6%A0%A1%E5%9B%AD-----"),
        seven("番剧·治愈", "1---%E6%B2%BB%E6%84%88-----"),
        seven("番剧·推理", "1---%E6%8E%A8%E7%90%86-----"),
        seven("番剧·机战", "1---%E6%9C%BA%E6%88%98-----"),
        seven("番剧·百合", "1---%E7%99%BE%E5%90%88-----"),
        seven("番剧·后宫", "1---%E5%90%8E%E5%AE%AB-----"),
        seven("番剧·穿越", "1---%E7%A9%BF%E8%B6%8A-----"),
        seven("番剧·Netflix", "1---Netflix-----"),
    )

    private val AAFUN_CATS = listOf(
        aafun("新番", "20"),
        aafun("番剧", "21"),
        aafun("剧场", "22"),
    )

    private val LMM_CATS = listOf(
        lmm("番剧", "dongman"),
        lmm("日本动漫", "ribendongman"),
        lmm("国产动漫", "guochandongman"),
        lmm("欧美动漫", "oumeidongman"),
        lmm("动态漫画", "dongtaiman"),
        lmm("电影", "dianying"),
        lmm("日本特摄剧", "teshepian"),
        lmm("日本动画电影", "ribendonghuadianying"),
        lmm("国产动画电影", "guochandonghuadianying"),
        lmm("欧美动画电影", "oumeidonghuadianying"),
    )

    /** 题材名照抄接口 get_class 的返回，瞎编一个不存在的题材点进去就是空列表 */
    private val GIRI_CATS = listOf(
        "热血", "奇幻", "冒险", "爱情", "喜剧", "剧情", "科幻", "悬疑",
        "恐怖", "动作", "战争", "校园", "后宫", "运动", "职场", "百合",
        "乙女", "机甲", "日常", "魔法少女", "异世界", "爱抖露", "音乐", "萌",
    ).map { giri(it) }

    /** 站点指纹 → 分类表。用域名子串匹配，换顶级域也能命中 */
    fun presetsFor(baseUrl: String): List<Cat> {
        val low = baseUrl.lowercase()
        return when {
            low.contains("7sefun") -> SEVEN_CATS
            low.contains("girigirilove") -> GIRI_CATS
            low.contains("moonci") || low.contains("aafun") -> AAFUN_CATS
            low.contains("lmm22") || low.contains("lmm85") -> LMM_CATS
            else -> emptyList()
        }
    }

    fun catsOf(site: Site): List<Cat> {
        val rule = runCatching { KazumiApi.ruleOf(site) }.getOrNull() ?: return emptyList()
        return presetsFor(rule.baseUrl)
    }

    /**
     * 页码替换：`@page` 空串就是第 1 页。
     * 下划线前缀要整体处理（`_@page`），否则 LMM 第 1 页会拼出 `dongman_.html`。
     */
    fun pageUrl(tpl: String, page: Int): String {
        val p = page.coerceAtLeast(1)
        return tpl
            .replace("_@page", if (p == 1) "" else "_$p")
            .replace("@page", if (p == 1) "" else p.toString())
    }

    /** 分类一页。网页型没有总数：这页够一屏就认为还能往下翻 */
    suspend fun page(activity: Activity, site: Site, cat: Cat, page: Int): SpiderEngine.CategoryPage {
        if (cat.isApi) {
            // API 型：复用规则自己的列表接口，把分类名当 vod_class 传
            return KazumiApi.categoryPage(site, cat.apiValue, page)
        }
        val rule = runCatching { KazumiApi.ruleOf(site) }.getOrNull()
            ?: return SpiderEngine.CategoryPage()
        val base = rule.baseUrl.trimEnd('/')
        val url = KazumiApi.absolute(base, pageUrl(cat.url, page))
        val hits = KazumiWeb.searchPage(
            activity, url, emptyMap(), cat.list, cat.nameX, cat.href, cat.pic,
            timeoutMs = 18_000,
        )
        if (hits.isEmpty()) return SpiderEngine.CategoryPage(page = page, pageCount = page)
        val videos = hits.map {
            Vod(id = it.href, name = it.name, pic = it.pic, type = rule.categoryName())
        }
        return SpiderEngine.CategoryPage(
            videos = videos,
            page = page,
            pageCount = if (videos.size >= 12) page + 1 else page,
        )
    }
}
