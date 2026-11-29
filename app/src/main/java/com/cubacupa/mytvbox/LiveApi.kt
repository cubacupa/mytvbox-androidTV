package com.cubacupa.mytvbox

import android.content.Context
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import java.util.concurrent.TimeUnit

/** 一个频道的一条线路 */
data class LiveLine(val name: String = "", val url: String = "")

/** 直播频道：按 tvg-id 归并，多条线路收进 lines */
data class LiveChannel(
    val id: String,
    val name: String,
    val logo: String = "",
    val lines: MutableList<LiveLine> = mutableListOf(),
) {
    val url: String get() = lines.firstOrNull()?.url ?: ""
    fun addLine(lineName: String, u: String) {
        val url = u.trim()
        if (!url.startsWith("http")) return
        if (lines.any { it.url == url }) return
        lines += LiveLine(lineName, url)
    }
}

data class LiveGroup(val name: String, val channels: MutableList<LiveChannel> = mutableListOf())

/** 直播源解析：兼容 tvbox txt（#genre# 分组）和标准 m3u */
object LiveApi {

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        .callTimeout(30, TimeUnit.SECONDS)
        .build()

    suspend fun load(ctx: Context, url: String): List<LiveGroup> = withContext(Dispatchers.IO) {
        if (url.isBlank() || url == "builtin" || url == BuiltinDefault.LIVE_URL) {
            val text = try {
                ctx.assets.open("live_builtin.m3u").bufferedReader().use { it.readText() }
            } catch (_: Throwable) {
                BuiltinDefault.LIVE_FALLBACK
            }
            return@withContext parseM3u(text)
        }
        try {
            val req = Request.Builder().url(url).build()
            val text = client.newCall(req).execute().use { resp ->
                resp.body?.string() ?: return@withContext emptyList()
            }
            if (text.contains("#EXTM3U") || text.contains("#EXTINF")) parseM3u(text) else parseTxt(text)
        } catch (e: Throwable) {
            emptyList()
        }
    }

    /** "#genre#" 分组格式；一条频道用 # 挂多条线路 */
    fun parseTxt(text: String): List<LiveGroup> {
        val groups = mutableListOf<LiveGroup>()
        var cur = LiveGroup("默认")
        val index = HashMap<String, LiveChannel>()
        for (raw in text.lines()) {
            val line = raw.trim()
            if (line.isEmpty() || line.startsWith("//")) continue
            if (line.contains("#genre#")) {
                if (cur.channels.isNotEmpty()) groups += cur
                val g = line.split(",", limit = 2)[0].trim()
                cur = LiveGroup(if (g.isNotEmpty()) g else "其他")
                continue
            }
            if (line.startsWith("#")) continue
            val idx = line.indexOf(',')
            if (idx <= 0) continue
            val name = line.substring(0, idx).trim()
            if (isMetaName(name)) continue
            val urls = splitUrls(line.substring(idx + 1))
            if (urls.isEmpty()) continue
            val key = cur.name + "|" + normId(name)
            val ch = index.getOrPut(key) {
                val c = LiveChannel(name, name)
                cur.channels += c
                c
            }
            for (u in urls) ch.addLine("", u)
        }
        if (cur.channels.isNotEmpty()) groups += cur
        groups.forEach { sortChannels(it.channels) }
        return groups
    }

    fun parseM3u(text: String): List<LiveGroup> {
        val groups = mutableListOf<LiveGroup>()
        val gmap = HashMap<String, LiveGroup>()
        val cmap = HashMap<String, LiveChannel>()
        var name = ""
        var group = "默认"
        var tid = ""
        var logo = ""
        for (raw in text.lines()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXTINF")) {
                val comma = line.lastIndexOf(',')
                name = if (comma >= 0) line.substring(comma + 1).trim() else ""
                group = attr(line, "group-title").ifEmpty { "默认" }
                val id = attr(line, "tvg-id")
                val nm = attr(line, "tvg-name")
                tid = id.ifEmpty { nm.ifEmpty { name } }
                logo = attr(line, "tvg-logo")
                continue
            }
            if (line.startsWith("#")) continue
            if (!line.startsWith("http")) continue
            val chName = name.ifEmpty { "频道" }
            if (isMetaName(chName)) { name = ""; continue }
            val cid = (tid.ifEmpty { chName }).trim()
            val g = gmap.getOrPut(group) {
                val ng = LiveGroup(group)
                groups += ng
                ng
            }
            val key = group + "|" + normId(cid)
            val ch = cmap.getOrPut(key) {
                val c = LiveChannel(cid, chName, logo)
                g.channels += c
                c
            }
            ch.addLine("", line)
            name = ""
        }
        groups.forEach { sortChannels(it.channels) }
        return groups
    }

    private fun normId(s: String): String {
        var x = s.trim().lowercase()
        x = x.replace(Regex("[-_\\s]"), "")
        x = x.replace(Regex("^(cctv|中央|央视)"), "")
        x = x.replace(Regex("(台|频道)$"), "")
        return x.ifEmpty { s.trim().lowercase() }
    }

    private fun chanNum(s: String): Int = Regex("\\d+").find(s)?.value?.toIntOrNull() ?: Int.MAX_VALUE

    private fun sortChannels(list: MutableList<LiveChannel>) {
        list.sortWith { a, b ->
            val na = chanNum(a.name); val nb = chanNum(b.name)
            when {
                na == Int.MAX_VALUE && nb == Int.MAX_VALUE -> 0
                na != nb -> na.compareTo(nb)
                else -> a.name.compareTo(b.name)
            }
        }
    }

    private fun pushLineNoop() {} // 保留结构对齐，实际逻辑在 LiveChannel.addLine

    private fun splitUrls(raw: String): List<String> = raw.split('#').mapNotNull { part ->
        var u = part.trim()
        val bar = u.indexOf('|')
        if (bar > 0) u = u.substring(0, bar).trim()
        u.takeIf { it.length > 4 && it.startsWith("http") }
    }

    private fun isMetaName(n: String): Boolean {
        val s = n.trim()
        if (s.isEmpty()) return true
        if (s.contains("更新时间")) return true
        if (s.length >= 8 && Regex("^\\d{4}[-/.]\\d{1,2}[-/.]\\d{1,2}").containsMatchIn(s)) return true
        return false
    }

    private fun attr(line: String, key: String): String {
        val k = "$key=\""
        val i = line.indexOf(k)
        if (i < 0) return ""
        val s = i + k.length
        val e = line.indexOf('"', s)
        if (e < 0) return ""
        return line.substring(s, e)
    }
}
