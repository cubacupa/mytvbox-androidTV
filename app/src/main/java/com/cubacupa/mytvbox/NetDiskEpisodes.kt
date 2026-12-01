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

    /** 分享里按子目录分的版本 → 拆成多条线路（每个目录一条） */
    private val dirCache = ConcurrentHashMap<String, List<NetDiskResolver.ShareNode>>()

    /**
     * 一条网盘线路拆成几条。
     *
     * 115 分享常把同一部剧的不同画质各放一个文件夹（「超清高码」40 集 +
     * 「臻彩MAXPLUS」40 集），采集站会把它们拼成一条 80 集的线路。
     * 这里按目录拆开：一个目录一条线路，各 40 集，播放时按目录找文件。
     */
    private suspend fun split(line: PlayLine): List<PlayLine> {
        val urls = line.urls.filter { it.isNotBlank() }
        if (urls.isEmpty()) return listOf(line)
        // 采集站常把分享封成 base64（PlayLauncher 播放时才解），这里得先还原成明文才能读分享码
        val plain = urls.map { PlayLauncher.unwrapNetDisk(it) ?: it }
        val base = plain.first().substringBefore('#')
        val bases = plain.map { it.substringBefore('#') }.distinct()
        // 一条线路里混了不同分享就别拆，拆了也对不上
        if (bases.size > 1) return listOf(line)
        if (NetDiskResolver.diskLabel(base) == null) return listOf(line)
        // 已经拆过的线路别再拆一遍
        if (urls.first().contains("#tvbox_dir=")) return listOf(line)
        val dirs = dirCache.getOrPut(base) { NetDiskResolver.shareDirs(base) }
        if (dirs.size < 2) return listOf(expand(line))
        Trace.i("eps", "网盘按目录拆线路 ${line.flag}：${dirs.map { it.name to it.files.size }}")
        return dirs.map { d ->
            PlayLine(
                flag = d.name.ifBlank { line.flag },
                urls = d.files.mapIndexed { i, f ->
                    "$base#tvbox_dir=${d.id}&tvbox_fid=${f.second}&tvbox_fi=$i"
                },
                names = d.files.mapIndexed { i, f -> epName(f.first, i) },
            )
        }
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
