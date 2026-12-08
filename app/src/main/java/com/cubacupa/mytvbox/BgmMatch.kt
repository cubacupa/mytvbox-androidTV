package com.cubacupa.mytvbox

/**
 * 日历点海报后的「跨站找片」判定。
 *
 * 番剧名和站点条目名很少一模一样：Bangumi 的中文名常是一整句（「你好，我是受心上人所托
 * 来做恋爱药的魔女。」），站点上多半只登主名。所以搜索要逐级降级，命中要打分，
 * 打分基准必须是**Bangumi 全名**——拿「你好」这种两字主名去打分会把一堆片子算成前缀命中。
 */
object BgmMatch {

    private val NOISE = Regex("解说|预告|花絮|片花|混剪|盘点")

    private val PUNCT = Regex("[\\s·:：\\-—_()（）\\[\\]【】，,。！？!?、]")

    /** 去空格与标点后小写，比较与打分都用它 */
    fun normTitle(s: String): String = PUNCT.replace(s, "").lowercase()

    /** 去掉括号内容，按副标题分隔符切出主名（站点上通常只登主名） */
    fun coreName(name: String): String {
        val noParen = name.replace(Regex("[（(【\\[][^）)】\\]]*[）)】\\]]"), "").trim()
        val parts = noParen.split(Regex("[：:，,、。！？!?·‧・~～—－|｜/／\\s]+"))
        val first = parts.firstOrNull { it.trim().isNotEmpty() }?.trim().orEmpty()
        if (first.length >= 2) return first
        return noParen.ifBlank { name }
    }

    /** 搜索词逐级降级：主名 → 去标点前 6 字 → 全名，命中一个就停 */
    fun queries(name: String): List<String> {
        val out = LinkedHashSet<String>()
        fun push(v: String) {
            val t = v.trim()
            if (t.length >= 2) out += t
        }
        push(coreName(name))
        val bare = normTitle(name)
        if (bare.length >= 4 && bare != name) push(bare.take(6))
        push(name)
        return out.toList()
    }

    /**
     * 全等 100 / 互为前缀 75 / 长片名中间包含 55；带「解说/预告」这类字样减 40。
     * 低于 55 视为没命中——宁可提示「没找到」，也别把不相干的片子塞给用户。
     */
    fun score(fullName: String, hitName: String): Int {
        val want = normTitle(fullName)
        if (want.isEmpty()) return 100
        val t = normTitle(hitName)
        var s = when {
            t == want -> 100
            t.length >= 2 && (t.startsWith(want) || want.startsWith(t)) -> 75
            want.length >= 4 && t.contains(want) -> 55
            else -> 0
        }
        if (s > 0 && NOISE.containsMatchIn(hitName)) s -= 40
        return s
    }

    fun bestMatch(videos: List<Vod>, fullName: String): Vod? {
        if (videos.isEmpty()) return null
        var best: Vod? = null
        var bestScore = 0
        for (v in videos) {
            val s = score(fullName, v.name)
            if (s > bestScore) {
                bestScore = s
                best = v
            }
        }
        return if (bestScore >= 55) best else null
    }

    /** 第 N 季：中文数字也认，结尾数字也认 */
    fun seasonOf(name: String): Int {
        val m = Regex("第\\s*([0-9]+|[一二三四五六])\\s*[季部]|(?:season|s)\\s*([0-9]+)", RegexOption.IGNORE_CASE)
            .find(name)
        if (m == null) {
            val tail = Regex("\\s([0-9])$").find(name) ?: return 1
            return tail.groupValues[1].toIntOrNull() ?: 1
        }
        val raw = (m.groupValues.getOrNull(1)?.takeIf { it.isNotBlank() }
            ?: m.groupValues.getOrNull(2).orEmpty()).trim()
        val cn = listOf("一", "二", "三", "四", "五", "六").indexOf(raw)
        if (cn >= 0) return cn + 1
        return raw.toIntOrNull() ?: 1
    }

    /** 找的是第一季就不用管；第二季起，命中条目必须能对上同一个季数 */
    fun seasonOk(want: String, got: String): Boolean {
        val n = seasonOf(want)
        if (n <= 1) return true
        return seasonOf(got) == n || got.contains(n.toString())
    }

    /**
     * 站序：当前番剧站第一，其余 API 规则站其次，纯网页（XPath）站排最后——
     * 网页站搜一次要跑隐藏 WebView，5~10 秒，放在前面等于让用户干等。
     */
    fun searchOrder(sites: List<Site>, current: Site?): List<Site> {
        val curId = current?.let { BgmSites.idOf(it) }
        val head = sites.filter { BgmSites.idOf(it) == curId }
        val rest = sites.filter { BgmSites.idOf(it) != curId }
        val api = rest.filter { !isWebOnly(it) }
        val web = rest.filter { isWebOnly(it) }
        return head + api + web
    }

    fun isWebOnly(site: Site): Boolean =
        runCatching { KazumiApi.ruleOf(site)?.isWebSearch == true }.getOrDefault(false)
}
