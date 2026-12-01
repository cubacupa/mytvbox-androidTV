package com.cubacupa.mytvbox

import java.util.concurrent.ConcurrentHashMap

/**
 * 网盘分享里的一整季 → 分集。
 *
 * 采集站常把整季只写一条分享链，集数是「第1集 + 同一个分享地址」重复几遍，
 * 真正的十集躺在网盘目录里。这里读一次目录，把文件名按顺序摊成多集，
 * 每集地址带上文件序号，播放时按序号取文件。
 */
object NetDiskEpisodes {

    /** 分享链 → 视频文件名列表（读目录一次就够，详情页反复重渲染别再打接口） */
    private val cache = ConcurrentHashMap<String, List<String>>()

    private val SXXEXX = Regex("[Ss](\\d{1,2})[ ._-]?[Ee](\\d{1,3})")
    private val CN_EP = Regex("第\\s*(\\d{1,4})\\s*[集话話]")

    /** 展开一条线路；没有可展开的东西就原样返回 */
    suspend fun expand(line: PlayLine): PlayLine {
        val pairs = EpNames.pairs(line)
        if (pairs.size != 1) return line
        val url = pairs[0].first
        if (url.isBlank() || NetDiskResolver.diskLabel(url) == null) return line
        if (url.contains("#tvbox_fi=")) return line
        val files = cache.getOrPut(url) {
            runCatching { NetDiskResolver.expandShare(url) }.getOrDefault(emptyList())
        }
        if (files.size < 2) return line
        Trace.i("eps", "网盘展开 ${line.flag}：${files.size} 集 ${files.first()}")
        return line.copy(
            urls = files.indices.map { "$url#tvbox_fi=$it" },
            names = files.mapIndexed { i, f -> epName(f, i) },
        )
    }

    /** 整部片子（所有线路）展开，线路之间互不影响 */
    suspend fun expandAll(v: Vod): Vod {
        if (v.lines.isEmpty()) return v
        val out = ArrayList<PlayLine>()
        var changed = false
        for (line in v.lines) {
            val sub = split(line)
            if (sub.size != 1 || sub[0] != line) changed = true
            out += sub
        }
        return if (!changed) v else v.copy(lines = out)
    }

    /** 分享目录树（带目录名）缓存：一个分享只读一次 */
    private val dirCache = ConcurrentHashMap<String, List<NetDiskResolver.ShareNode>>()

    /**
     * 一条网盘线路拆成几条。
     *
     * 分享里可能把同一部剧的不同画质/不同季各放一个目录，也可能把一季切成 CD1/CD2；
     * 还可能把两个分享链直接拼进一条线路。这几种在结构上长得都像「多条地址」，
     * 所以不能按目录数或地址数拆 —— 交给 [VariantSplit]：它只看「同一集号有没有出现两次以上」，
     * 有才是版本，没有就是分段。拆出来的是并列线路，界面上就是可切换的 chip。
     */
    private suspend fun split(line: PlayLine): List<PlayLine> {
        val urls = line.urls.filter { it.isNotBlank() }
        if (urls.isEmpty()) return listOf(line)
        // 已经拆过的线路别再拆一遍
        if (urls.any { it.contains("#tvbox_dir=") }) return listOf(line)
        // 采集站常把分享封成 base64（PlayLauncher 播放时才解），这里得先还原成明文才能读分享码
        val plain = urls.map { PlayLauncher.unwrapNetDisk(it) ?: it }
        val bases = plain.map { it.substringBefore('#') }.filter { it.isNotBlank() }.distinct()
        if (bases.isEmpty()) return listOf(line)
        val disks = bases.map { NetDiskResolver.diskLabel(it) }
        // 混了非网盘直链，或者本来就是几个网盘的备用源 → 不是「同一份内容的多版本」，不动
        if (disks.any { it == null } || disks.toSet().size > 1) return listOf(line)

        if (bases.size == 1) {
            val base = bases[0]
            val nodes = dirCache.getOrPut(base) { NetDiskResolver.shareTree(base) }
            // 只有一个整季目录：没有版本可选，按老办法摊平
            if (nodes.size < 2) return listOf(expand(line))
            return splitNodes(line, base, nodes)
        }

        // 同一个网盘的多个分享拼在一条线路里：各自读目录，合成一个池子再判版本
        val trees = bases.map { b -> b to dirCache.getOrPut(b) { NetDiskResolver.shareTree(b) } }
        // 有一条读不出目录就整体不做，免得把它的集数弄丢
        if (trees.any { it.second.isEmpty() }) return listOf(line)
        var seq = 0
        val usedTags = HashSet<String>()
        val items = ArrayList<VariantSplit.Item>()
        trees.forEachIndexed { bi, (base, nodes) ->
            nodes.forEach { n ->
                var tag = n.name
                if (tag.isBlank() || !usedTags.add(tag)) tag = "分享${bi + 1}"
                n.files.forEach { f ->
                    val i = seq++
                    items += VariantSplit.Item(
                        name = f.first,
                        url = "$base#tvbox_dir=${n.id}&tvbox_fid=${f.second}&tvbox_fi=$i",
                        tag = tag,
                    )
                }
            }
        }
        val groups = VariantSplit.split(items, line.flag)
        if (groups.size < 2) return listOf(line)
        Trace.i("eps", "多分享拆线路 ${line.flag}：${groups.map { it.label to it.items.size }}")
        return linesOf(groups)
    }

    /** 一个分享里的多个整季目录 → 版本判定 → 并列线路 */
    private suspend fun splitNodes(
        line: PlayLine,
        base: String,
        nodes: List<NetDiskResolver.ShareNode>,
    ): List<PlayLine> {
        var seq = 0
        val items = nodes.flatMap { n ->
            n.files.map { f ->
                val i = seq++
                VariantSplit.Item(
                    name = f.first,
                    url = "$base#tvbox_dir=${n.id}&tvbox_fid=${f.second}&tvbox_fi=$i",
                    tag = n.name,
                )
            }
        }
        val groups = VariantSplit.split(items, line.flag)
        // 判定是前后分段（CD1/CD2）而不是版本，合并成一条整季
        if (groups.size < 2) return listOf(expand(line))
        Trace.i("eps", "网盘拆线路 ${line.flag}：${groups.map { it.label to it.items.size }}")
        return linesOf(groups)
    }

    private fun linesOf(groups: List<VariantSplit.Group>): List<PlayLine> = groups.map { g ->
        PlayLine(
            flag = g.label,
            urls = g.items.map { it.url },
            names = g.items.mapIndexed { i, it -> epName(it.name, i) },
        )
    }

    /**
     * 展开后该落到哪条线路。
     * 当前这条还是「正片」一条、别的线路却摊出了分集时，自动换到集数最多的那条，
     * 免得进来只看到一集还得手动点线路；用户已经在看分集就不动。
     */
    fun bestIndex(lines: List<PlayLine>, current: Int): Int {
        val cur = lines.getOrNull(current)?.let { EpNames.of(it).size } ?: 0
        if (cur > 1) return current
        var best = current
        var bestN = cur
        lines.forEachIndexed { i, l ->
            val n = EpNames.of(l).size
            if (n > bestN) { best = i; bestN = n }
        }
        return best
    }

    /** 文件名 → 集名。S01E07 这类取第 7 集，认不出就按顺序编号 */
    fun epName(file: String, index: Int): String {
        SXXEXX.find(file)?.let { return "第${it.groupValues[2].toInt()}集" }
        CN_EP.find(file)?.let { return "第${it.groupValues[1]}集" }
        return "第${index + 1}集"
    }
}
