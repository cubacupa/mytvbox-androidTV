package com.cubacupa.mytvbox

/**
 * 同一条分集序列里混着「同一集的好几个版本」时，拆成并列的几条。
 *
 * 这种结构到处都是，来源五花八门：
 *  - 115/夸克分享里按画质分目录（「超清高码」40 集 +「臻彩MAXPLUS」40 集）
 *  - 同一个目录里 4K 和 1080P 的文件混放
 *  - 采集站把两个版本拼成一条线路，集数翻倍还重名
 *
 * 光看「有几个目录」会分不清「版本」和「分段」：CD1/CD2 是两个目录，但它们是
 * 同一季的前后两半，拆开就变成两条半截线路。所以这里不看目录结构，只看数据本身：
 * **同一个集号出现了两次以上，才说明它是两个版本**；集号互不重叠的目录，是分段，合并。
 *
 * 判定顺序：
 *  1. 每条记录带一个 tag（来源目录名，没有就是空）；
 *  2. 按 tag 分桶，tag 空就用文件名里的画质标记（4K/1080P/HDR/60fps…）兜底；
 *  3. 存在跨桶重复集号 → 桶就是版本，分开；否则（CD1/CD2、单纯分集）合并成一条。
 */
object VariantSplit {

    /** 一条待归位的分集。tag 是它来自哪个目录，用来给分出来的版本起名 */
    data class Item(val name: String, val url: String, val tag: String = "")

    data class Group(val label: String, val items: List<Item>)

    /**
     * 版本级标记：分辨率、帧率、HDR/杜比、片源规格。
     * 故意不含编码（h264/h265）——同一部剧不同集偶尔换编码，拿它当版本键会拆碎。
     */
    private val QUALITY = Regex(
        "(?i)(8k|4k|2160p?|1440p?|1080p?|720p?|480p|uhd|fhd|hdr10\\+|hdr|杜比视界|dolby[ .]?vision|\\bdv\\b" +
            "|vivid|臻彩|maxplus|\\d{2,3}fps|高码|超清|蓝光|原盘|remux|atmos|杜比全景声)"
    )

    /** 从文件名里提版本标记；提不出返回空串。保留原文大小写，直接拿来当线路名 */
    fun qualityOf(name: String): String {
        val out = LinkedHashSet<String>()
        QUALITY.findAll(name).forEach { m ->
            val v = m.value.trim()
            if (out.none { it.equals(v, true) }) out += v
        }
        return out.joinToString("+")
    }

    /**
     * 版本质量分：同一集存在多个版本时用它决定默认播哪个。
     * 只用于排序，不代表真实码率；认不出画质的返回 0。
     */
    fun qualityScore(label: String): Int {
        val q = qualityOf(label).lowercase()
        if (q.isEmpty()) return 0
        var s = 0
        if (q.contains("8k")) s += 800
        if (q.contains("4k") || q.contains("2160")) s += 400
        if (q.contains("1440")) s += 300
        if (q.contains("1080")) s += 200
        if (q.contains("720")) s += 100
        if (q.contains("hdr") || q.contains("dv") || q.contains("杜比")) s += 50
        if (q.contains("fps")) s += 10
        return if (s == 0) 1 else s
    }

    /**
     * @param items 一条线路展开后的全部分集（可以来自多个目录 / 多个版本）
     * @param baseLabel 拆不出来时原本的线路名
     */
    fun split(items: List<Item>, baseLabel: String = ""): List<Group> {
        val all = items.filter { it.url.isNotBlank() }
        if (all.size < 2) return listOf(Group(baseLabel, all))

        val raw = all.map { EpNames.episodeNo(it.name) }
        // 大半认不出集号（电影、合集、杂项），谈不上「同一集多版本」，别乱拆
        if (raw.count { it == null } * 3 > all.size) return listOf(Group(baseLabel, all))
        // 认不出集号的按已有最大集号往后排，保证每个条目有自己的位置
        var next = (raw.filterNotNull().maxOrNull() ?: 0) + 1
        val no = raw.map { it ?: next++ }

        // 版本键：目录名优先。同一条分享里目录名天然就是版本名（超清高码 / 臻彩MAXPLUS / 第二季）
        val keys = all.map { it.tag.ifBlank { qualityOf(it.name) } }
        val buckets = LinkedHashMap<String, MutableList<Int>>()
        all.indices.forEach { buckets.getOrPut(keys[it]) { ArrayList() } += it }

        if (buckets.size >= 2) {
            val epSets = buckets.mapValues { (_, idx) -> idx.map { no[it] }.toSet() }
            // 这个桶有没有和别的桶撞同一个集号
            fun crossed(k: String) = epSets.getValue(k).any { e ->
                epSets.any { (k2, s2) -> k2 != k && e in s2 }
            }
            val variants = buckets.filterKeys { crossed(it) }
            if (variants.size >= 2) {
                val rest = buckets.filterKeys { !variants.containsKey(it) }
                val groups = variants.map { (k, idx) ->
                    idx.sortedBy { no[it] }.map { all[it] }
                }.toMutableList()
                // 不撞集号的桶是补充内容（花絮、特典），并进集数最多的那条，不单独成线
                val extra = rest.values.flatten().map { all[it] }
                if (extra.isNotEmpty()) {
                    val bi = groups.indices.maxByOrNull { groups[it].size } ?: 0
                    groups[bi] = (groups[bi] + extra)
                        .distinctBy { it.url }
                        .sortedBy { EpNames.episodeNo(it.name) ?: Int.MAX_VALUE }
                }
                val labels = variants.keys.map { if (it.isBlank()) baseLabel else it }
                return labelize(labels, groups)
            }
            // 桶数 ≥2 但没有跨桶重复集号：CD1/CD2 这种前后分段，合并回一条
            return listOf(Group(baseLabel, all.sortedBy { EpNames.episodeNo(it.name) ?: Int.MAX_VALUE }))
        }

        // 只有一个桶却还有重复集号：同一个目录里放了同名的两版，按出现次序分开
        if (no.size != no.toSet().size) {
            val order = HashMap<Int, Int>()
            val idxBuckets = ArrayList<MutableList<Int>>()
            all.indices.forEach { i ->
                val n = order.getOrDefault(no[i], 0)
                order[no[i]] = n + 1
                while (idxBuckets.size <= n) idxBuckets.add(ArrayList())
                idxBuckets[n] += i
            }
            if (idxBuckets.size >= 2 && idxBuckets.all { it.size >= 2 }) {
                val groups = idxBuckets.map { idx ->
                    idx.sortedBy { no[it] }.map { all[it] }
                }
                return labelize(groups.indices.map { "" }, groups)
            }
        }

        return listOf(Group(baseLabel, all.sortedBy { EpNames.episodeNo(it.name) ?: Int.MAX_VALUE }))
    }

    /** 标签可能重名（两个目录都叫「高清」），补序号区分，否则两条线路看起来一模一样 */
    private fun labelize(labels: List<String>, groups: List<List<Item>>): List<Group> {
        val seen = HashMap<String, Int>()
        return groups.mapIndexed { i, items ->
            val raw = labels[i].trim().ifBlank { "版本${i + 1}" }
            val n = (seen[raw] ?: 0) + 1
            seen[raw] = n
            Group(if (n == 1) raw else "$raw $n", items)
        }
    }
}
