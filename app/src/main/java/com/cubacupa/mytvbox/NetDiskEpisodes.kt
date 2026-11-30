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
        val out = v.lines.map { expand(it) }
        return if (out == v.lines) v else v.copy(lines = out)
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
