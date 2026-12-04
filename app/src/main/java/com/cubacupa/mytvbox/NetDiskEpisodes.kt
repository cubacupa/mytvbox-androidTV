package com.cubacupa.mytvbox

import java.net.URLEncoder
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
        // 目录里是「正片 + 花絮/样片」时不能摊开：站点本来就只写了一集，
        // 摊开会把一部电影变成「第1集/第2集/第3集」三条，点哪条放的都是一样的片子
        if (isLooseMovie(line, files)) return line
        Trace.i("eps", "网盘展开 ${line.flag}：${files.size} 集 ${files.first()}")
        return line.copy(
            urls = files.indices.map { "$url#tvbox_fi=$it" },
            names = files.mapIndexed { i, f -> epName(f, i) },
        )
    }

    /** 整部片子（所有线路）展开，线路之间互不影响 */
    suspend fun expandAll(v: Vod): Vod {
        if (v.lines.isEmpty()) return v
        if (isExpanded(v)) return v
        // 无集号 + 多个不同画质：只改集名，线路和地址一个都不动
        renameQualityEpisodes(v)?.let { return it }
        val out = ArrayList<PlayLine>()
        var changed = false
        for (line in v.lines) {
            val sub = split(line)
            if (sub.size != 1 || sub[0] != line) changed = true
            out += sub
        }
        return if (!changed) v else v.copy(lines = out)
    }

    /**
     * 一部电影的多个画质文件 → 集名直接显示画质（4K / 1080P），线路与地址保持原样。
     *
     * 站点把同一部片的不同画质当「多集」塞进来，文件名又没有集号，
     * 界面就只能显示「第1集/第2集」。这里把 line.names 换成画质标记，
     * EpNames.epTitle() 认不出集号时原样返回，于是集按钮上就是 4K / 1080P。
     *
     * 触发条件：每条线路的地址都带 tvbox_fid、指向同一个分享、
     * 目录里对应的文件名都认不出集号、且画质标记两两不同。
     * 有集号 / 画质重复 / 认不出画质就不动，交给原来的分集与版本逻辑。
     */
    private suspend fun renameQualityEpisodes(v: Vod): Vod? {
        var changed = false
        val out = v.lines.map { line ->
            val urls = line.urls.filter { it.isNotBlank() }
            if (urls.size < 2) return@map line
            val fids = urls.map { Regex("tvbox_fid=([^&\\s]+)").find(it)?.groupValues?.get(1).orEmpty() }
            if (fids.any { it.isBlank() }) return@map line
            val bases = urls.map { it.substringBefore('#') }.distinct()
            if (bases.size != 1) return@map line
            val base = bases[0]
            if (NetDiskResolver.diskLabel(base) == null) return@map line
            val nodes = dirCache.getOrPut(base) { NetDiskResolver.shareTree(base) }
            renameByNodes(line, nodes).also { if (it !== line) changed = true }
        }
        return if (changed) v.copy(lines = out) else null
    }

    /**
     * 同步改名：只查已经读过的目录缓存，不请求网络。
     * 详情页多次异步回调会各自铺一遍线路，每次渲染前都过一遍这里，
     * 保证无论哪条回调最后落地，集名都是画质而不是「第1集/第2集」或原始文件名。
     */
    fun renameCached(v: Vod): Vod {
        if (v.lines.isEmpty()) return v
        val out = v.lines.map { line ->
            val urls = line.urls.filter { it.isNotBlank() }
            if (urls.size < 2) return@map line
            val fids = urls.map { Regex("tvbox_fid=([^&\\s]+)").find(it)?.groupValues?.get(1).orEmpty() }
            if (fids.any { it.isBlank() }) return@map line
            val bases = urls.map { it.substringBefore('#') }.distinct()
            if (bases.size != 1) return@map line
            renameByNodes(line, dirCache[bases[0]].orEmpty())
        }
        return v.copy(lines = out)
    }

    /** 从目录节点按 fid 查文件名，画质两两不同才改 */
    private fun renameByNodes(line: PlayLine, nodes: List<NetDiskResolver.ShareNode>): PlayLine {
        if (nodes.isEmpty()) return line
        val urls = line.urls.filter { it.isNotBlank() }
        val fids = urls.map { Regex("tvbox_fid=([^&\\s]+)").find(it)?.groupValues?.get(1).orEmpty() }
        if (fids.any { it.isBlank() }) return line
        val nameOf = HashMap<String, String>()
        nodes.forEach { n -> n.files.forEach { (name, fid) -> nameOf[fid] = name } }
        val names = fids.map { nameOf[it].orEmpty() }
        if (names.any { it.isBlank() }) return line
        if (names.any { EpNames.episodeNo(it) != null }) return line
        val qualities = names.map { VariantSplit.qualityOf(it) }
        if (qualities.any { it.isBlank() }) return line
        if (qualities.toSet().size != qualities.size) return line
        Trace.i("eps", "电影集名改画质 ${line.flag}：${names.mapIndexed { i, n -> "${qualities[i]}=${n}" }}")
        return line.copy(names = qualities)
    }

    /** 分享目录树（带目录名）缓存：一个分享只读一次 */
    private val dirCache = ConcurrentHashMap<String, List<NetDiskResolver.ShareNode>>()

    /**
     * 展开结果记忆：原始线路签名 → 展开后的线路。
     * 详情页常有两条异步路径（列表先铺、详情接口后铺），后一条会把前一条的展开结果刷回原始线路。
     * 记住之后，任何重绘只要线路签名对得上，就自动换成展开后的版本。
     */
    private val applied = ConcurrentHashMap<String, List<PlayLine>>()

    private fun signature(v: Vod): String = sigOfLines(v.lines)

    // 只按 URL 认：详情接口和列表给的线路名可能不同，但指的是同一批文件
    private fun sigOfLines(lines: List<PlayLine>): String =
        lines.flatMap { it.urls }.filter { it.isNotBlank() }.sorted().joinToString("||")

    /** 这份线路展开过吗？展开过就返回展开后的版本 */
    fun restored(v: Vod): Vod {
        if (v.lines.isEmpty()) return v
        val hit = applied[signature(v)] ?: return v
        return v.copy(lines = hit)
    }

    /** 这份线路本身就是某次展开的结果吗？是就别再拆一遍 */
    private fun isExpanded(v: Vod): Boolean =
        applied.values.any { sigOfLines(it) == signature(v) }

    /** 这份线路已经被展开过吗？展开过就直接跳过，别再展开一次把它擦回去 */
    fun hasMemory(v: Vod): Boolean = applied.containsKey(signature(v))

    /**
     * 记住一份线路的展开结果。
     * 只认「变得不一样」的展开；同 URL 的线路被别处当成原始再展开一次、结果没变时，
     * 不要覆盖已有记忆 —— 那会把拆好的画质线路又擦回去。
     */
    fun remember(raw: Vod, expanded: Vod) {
        if (raw.lines.isEmpty()) return
        val key = signature(raw)
        if (applied.containsKey(key)) return
        applied[key] = expanded.lines
    }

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
        val label = disks.first() ?: return listOf(line)

        if (bases.size == 1) {
            val base = bases[0]
            val nodes = dirCache.getOrPut(base) { NetDiskResolver.shareTree(base) }
            // 只有一个整季目录：没有版本可选，按老办法摊平。
            // 百度例外：它播放时必须按 fs_id 定位文件，光靠 #tvbox_fi 序号会拿错集。
            if (nodes.size < 2) {
                return if (needsFileId(label)) splitNodes(line, base, nodes, precise = true)
                else listOf(expand(line))
            }
            return splitNodes(line, base, nodes, precise = needsFileId(label))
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
                        url = "$base#tvbox_dir=${dirTag(n.id)}&tvbox_fid=${f.second}&tvbox_fi=$i",
                        tag = tag,
                    )
                }
            }
        }
        val groups = VariantSplit.split(items, line.flag)
        if (groups.size < 2) {
            val one = if (needsFileId(label)) linesOf(groups) else emptyList()
            return one.ifEmpty { listOf(line) }
        }
        Trace.i("eps", "多分享拆线路 ${line.flag}：${groups.map { it.label to it.items.size }}")
        return linesOf(groups)
    }

    /** 这几家播放时必须按网盘内的文件 id 定位，光靠「第几条」序号会拿错集 */
    private fun needsFileId(label: String) =
        label == "百度" || label == "迅雷" || label == "阿里云盘"

    /**
     * 站点这一条只写了一集，目录里文件又不多、也没有成系列的集号 —— 就是电影（可能带花絮）。
     * 这种情况不能摊成多集：用户看到「第1集/第2集/第3集」会以为片源有问题，
     * 而且三条点下去放的是同一部片。让它保持一集，播放端自己去目录里挑正片。
     */
    private fun isLooseMovie(line: PlayLine, names: List<String>): Boolean {
        if (EpNames.pairs(line).size > 1) return false
        if (names.size > 4) return false
        return names.count { EpNames.episodeNo(it) != null } < 2
    }

    /** 一个分享里的多个整季目录 → 版本判定 → 并列线路 */
    private suspend fun splitNodes(
        line: PlayLine,
        base: String,
        nodes: List<NetDiskResolver.ShareNode>,
        precise: Boolean = false,
    ): List<PlayLine> {
        var seq = 0
        val items = nodes.flatMap { n ->
            n.files.map { f ->
                val i = seq++
                VariantSplit.Item(
                    name = f.first,
                    url = "$base#tvbox_dir=${dirTag(n.id)}&tvbox_fid=${f.second}&tvbox_fi=$i",
                    tag = n.name,
                )
            }
        }
        // 单文件分享（电影、只有一集）走不到目录，这里必须原样保留，
        // 否则线路会被拆成一条空线路，选集直接消失
        if (items.isEmpty()) return listOf(line)
        if (isLooseMovie(line, items.map { it.name })) return listOf(line)
        val groups = VariantSplit.split(items, line.flag)
        // 判定是前后分段（CD1/CD2）而不是版本，合并成一条整季
        if (groups.size < 2) {
            return if (precise) linesOf(groups) else listOf(expand(line))
        }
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

    /** 百度目录 path 里有中文和空格，写进 URL fragment 前编码，播放端再解回来 */
    private fun dirTag(path: String): String =
        URLEncoder.encode(path, "UTF-8").replace("+", "%20")

    /** 文件名 → 展示名。S01E07 这类取第 7 集；认不出集号就按画质/文件名，不编造「第N集」 */
    fun epName(file: String, index: Int): String {
        SXXEXX.find(file)?.let { return "第${it.groupValues[2].toInt()}集" }
        CN_EP.find(file)?.let { return "第${it.groupValues[1]}集" }
        return EpNames.fileLabel(file).ifBlank { "文件${index + 1}" }
    }
}
