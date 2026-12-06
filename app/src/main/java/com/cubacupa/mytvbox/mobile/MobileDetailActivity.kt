package com.cubacupa.mytvbox.mobile

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.lifecycleScope
import coil.load
import com.cubacupa.mytvbox.DoubanStore
import com.cubacupa.mytvbox.EpNames
import com.cubacupa.mytvbox.NetDiskEpisodes
import com.cubacupa.mytvbox.NetDiskLogin
import com.cubacupa.mytvbox.NetDiskResolver
import com.cubacupa.mytvbox.NetUrl
import com.cubacupa.mytvbox.PlayLauncher
import com.cubacupa.mytvbox.PlayProgress
import com.cubacupa.mytvbox.R
import com.cubacupa.mytvbox.Site
import com.cubacupa.mytvbox.SpiderEngine
import com.cubacupa.mytvbox.TvConfig
import com.cubacupa.mytvbox.Trace
import com.cubacupa.mytvbox.realLines
import com.cubacupa.mytvbox.preferDisks
import com.cubacupa.mytvbox.PlayLine
import com.cubacupa.mytvbox.Vod
import com.cubacupa.mytvbox.VodMark
import com.cubacupa.mytvbox.VodMarkStore
import com.cubacupa.mytvbox.descBest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/** 手机详情页：海报头图 + 信息 + 播放/收藏 + 线路 + 选集，整页可滚动 */
class MobileDetailActivity : AppCompatActivity() {

    private var site: Site? = null
    private var vod: Vod? = null
    private var cfg: TvConfig? = null
    private var lineIdx = 0
    private var full: Vod? = null
    /** 按集名合并的观看状态（跨线路），与电视端同一套 PlayProgress 记录 */
    private var watchedEps: Map<String, Long> = emptyMap()
    private var lastEp = ""
    private var firstResume = true
    private lateinit var launcher: PlayLauncher
    private lateinit var scroll: NestedScrollView
    private lateinit var body: LinearLayout
    private lateinit var status: TextView
    private lateinit var playBtn: TextView
    private lateinit var favBtn: TextView
    private lateinit var lineBox: LinearLayout
    private lateinit var epTitle: TextView
    private lateinit var epBox: LinearLayout
    private lateinit var poster: ImageView
    /** 当前线路要登录的网盘（非空时播放按钮已换成登录入口） */
    private var loginDisk: NetDiskLogin.Disk? = null
    /** status 上那句登录提示是我们写的，登录后要负责清掉 */
    private var loginTipShown = false

    companion object {
        private var pending: Triple<Site, Vod, TvConfig?>? = null

        /** 本页自己渲染的线路 chip 的标记，用来识别插件塞进来的 View */
        private const val LINE_CHIP_TAG = "tvbox-line-chip"
        fun open(ctx: Context, site: Site, vod: Vod, cfg: TvConfig?) {
            pending = Triple(site, vod, cfg)
            ctx.startActivity(Intent(ctx, MobileDetailActivity::class.java))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val p = pending ?: run { finish(); return }
        site = p.first
        vod = p.second
        cfg = p.third
        launcher = PlayLauncher(this) { status.text = it }
        buildUi()
        applyVod(p.second)
        DoubanStore.addListener(doubanListener)
        // 列表页的批量补分可能还没轮到这部片，详情页自己再排一次；force 独占队首。
        // 简介也一起要：站点那半截介绍不如豆瓣完整，豆瓣的存了缓存也不会重复请求
        DoubanStore.warm(listOf(p.second))
        DoubanStore.force(p.second, intro = true)
        loadDetail()
    }

    /** 评分异步补全后刷新 meta 行 */
    private val doubanListener: () -> Unit = { full?.let { applyVod(it) } }

    override fun onResume() {
        super.onResume()
        // 从播放页回来：刚看过的那集要立即变成已看，续播按钮也要跟上
        if (firstResume) { firstResume = false; return }
        if (full == null) return
        refreshWatched()
        renderEps()
    }

    /**
     * 按集名跨线路合并观看状态，忽略线路名——同一集换条线路看，状态仍然算看过。
     * 没有统计记录时回退到历史里的集名（老数据）。
     */
    private fun refreshWatched() {
        val s = site ?: return
        val v = full ?: vod ?: return
        watchedEps = PlayProgress.watchedEps(this, s.key, v.id)
        if (watchedEps.isEmpty()) {
            VodMarkStore.history(this).firstOrNull { it.siteKey == s.key && it.vod.id == v.id }?.let { mark ->
                val ep = mark.remarks.substringBefore(" · ").trim()
                if (ep.isNotBlank()) watchedEps = mapOf(ep to mark.at)
            }
        }
        lastEp = watchedEps.maxByOrNull { it.value }?.key.orEmpty()
    }

    override fun onDestroy() {
        DoubanStore.removeListener(doubanListener)
        super.onDestroy()
    }

    private fun buildUi() {
        scroll = NestedScrollView(this).apply {
            setBackgroundColor(MUi.color(this@MobileDetailActivity, R.color.m_bg))
        }
        body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP)
        }
        scroll.addView(body)
        setContentView(scroll)
        body.addView(MUi.header(this, "详情", back = { finish() }))

        val hero = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.dp(this@MobileDetailActivity, 220))
            setBackgroundColor(MUi.color(this@MobileDetailActivity, R.color.m_surface_2))
        }
        poster = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            layoutParams = FrameLayout.LayoutParams(MUi.MATCH, MUi.MATCH)
        }
        hero.addView(poster)
        body.addView(hero)

        val info = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(MUi.dp(this@MobileDetailActivity, 16), MUi.dp(this@MobileDetailActivity, 12),
                MUi.dp(this@MobileDetailActivity, 16), MUi.dp(this@MobileDetailActivity, 12))
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP)
        }
        info.addView(MUi.text(this, "", 19f, R.color.m_text, bold = true).apply { id = 1001 })
        info.addView(MUi.text(this, "", 12f, R.color.m_text_2).apply {
            id = 1002
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.WRAP).apply { topMargin = MUi.dp(this@MobileDetailActivity, 6) }
        })
        // 整页本来就能滚，简介全部显示，不截断
        info.addView(MUi.text(this, "", 13f, R.color.m_text_2).apply {
            id = 1003
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply { topMargin = MUi.dp(this@MobileDetailActivity, 10) }
        })
        val btnRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply { topMargin = MUi.dp(this@MobileDetailActivity, 14) }
        }
        playBtn = MUi.text(this, "播放", 15f, R.color.m_on_accent, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, MUi.dp(this@MobileDetailActivity, 44), 1f)
            gravity = Gravity.CENTER
            background = MUi.round(this@MobileDetailActivity, MUi.color(this@MobileDetailActivity, R.color.m_accent), 22)
            isClickable = true
            setOnClickListener { continuePlay() }
        }
        favBtn = MUi.text(this, "收藏", 15f, R.color.m_text_2).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.dp(this@MobileDetailActivity, 44)).apply {
                marginStart = MUi.dp(this@MobileDetailActivity, 10)
            }
            gravity = Gravity.CENTER
            setPadding(MUi.dp(this@MobileDetailActivity, 16), 0, MUi.dp(this@MobileDetailActivity, 16), 0)
            background = MUi.round(this@MobileDetailActivity, MUi.color(this@MobileDetailActivity, R.color.m_surface), 22,
                MUi.color(this@MobileDetailActivity, R.color.m_line))
            isClickable = true
            setOnClickListener { toggleFav() }
        }
        btnRow.addView(playBtn)
        btnRow.addView(favBtn)
        info.addView(btnRow)
        status = MUi.text(this, "", 11f, R.color.m_text_3).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply { topMargin = MUi.dp(this@MobileDetailActivity, 8) }
        }
        info.addView(status)
        body.addView(info)

        // 多个线路时 chip 挤在一行会被压缩换行，套横向滚动让每个线路都完整可点
        val lineScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply {
                setMargins(MUi.dp(this@MobileDetailActivity, 16), 0, MUi.dp(this@MobileDetailActivity, 16), MUi.dp(this@MobileDetailActivity, 8))
            }
        }
        lineBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.WRAP)
            // 采集插件会反射直接往线路行塞自己的入口，只认本页渲染的 chip
            setOnHierarchyChangeListener(object : ViewGroup.OnHierarchyChangeListener {
                override fun onChildViewAdded(parent: View, child: View) {
                    if (child.tag == LINE_CHIP_TAG) return
                    Trace.i("detail", "收走插件塞的入口：${(child as? TextView)?.text}")
                    child.visibility = View.GONE
                    parent.post { (parent as? ViewGroup)?.removeView(child) }
                }

                override fun onChildViewRemoved(parent: View, child: View) = Unit
            })
        }
        lineScroll.addView(lineBox)
        body.addView(lineScroll)

        epTitle = MUi.text(this, "选集", 15f, R.color.m_text, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.WRAP).apply {
                setMargins(MUi.dp(this@MobileDetailActivity, 16), MUi.dp(this@MobileDetailActivity, 8), 0, MUi.dp(this@MobileDetailActivity, 6))
            }
        }
        body.addView(epTitle)
        // GridView 在 NestedScrollView 里只量出一行，几十集会点不到，改成自己分行铺开
        epBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply {
                setMargins(MUi.dp(this@MobileDetailActivity, 12), 0, MUi.dp(this@MobileDetailActivity, 12), MUi.dp(this@MobileDetailActivity, 24))
            }
        }
        body.addView(epBox)
    }

    private fun applyVod(v: Vod) {
        (body.findViewById(1001) as TextView).text = clean(v.name)
        val score = DoubanStore.scoreOf(v)
        (body.findViewById(1002) as TextView).text = listOf(v.year, clean(v.type), if (score.isNotBlank()) "豆瓣 $score" else "")
            .filter { it.isNotBlank() }.joinToString(" · ")
        (body.findViewById(1003) as TextView).text =
            clean(v.descBest(vod)).ifBlank { "暂无简介" }
        val raw = v.pic.ifBlank { DoubanStore.coverOf(v) }
        val net = NetUrl.parse(raw)
        if (net.url.isBlank()) poster.setImageDrawable(null)
        else poster.load(net.url) {
            val hb = okhttp3.Headers.Builder()
            DoubanStore.headersFor(net.url).forEach { (k, value) -> hb.set(k, value) }
            net.headers.forEach { (k, value) -> hb.set(k, value) }
            val h = hb.build()
            if (h.size > 0) headers(h)
        }
        renderFav()
    }

    private fun loadDetail() {
        val s = site ?: return
        val v = vod ?: return
        lifecycleScope.launch {
            status.text = "正在获取详情…"
            // 搜索结果可能只带一条插件塞的假线路；这种不算「已有线路」，仍要去问详情
            val haveLines = v.lines.realLines().isNotEmpty()
            Trace.i("detail", "load site=${s.key} id=${v.id} name=${v.name} " +
                "lines=${v.lines.map { it.flag }}/${v.lines.realLines().size} 请求=${!haveLines}")
            val d = try {
                val cfgLocal = cfg
                when {
                    haveLines -> v
                    cfgLocal != null -> MobileRepo(this@MobileDetailActivity).detail(s, v)
                    else -> null
                }
            } catch (e: Throwable) {
                status.text = "详情失败：${e.message}"
                Trace.i("detail", "抛出 ${e.message}")
                null
            }
            Trace.i("detail", "回包 ${d?.name} lines=${d?.lines?.size} ${d?.lines?.map { it.flag }}")
            if (isFinishing) return@launch
            val raw = d ?: v
            // 插件塞的弹幕搜索入口不是片源，线路和集数都按剔完的算
            // 详情回来得比网盘展开晚时，别把已经拆好的线路刷回原始两集
            val result = NetDiskEpisodes.renameCached(
                NetDiskEpisodes.restored(raw.copy(lines = raw.lines.realLines().preferDisks())))
            // 当前站没线路（豆瓣聚合站的 msearch 占位就返回空）：跟电视端一样全站搜同名资源
            if (result.lines.isEmpty()) {
                val cfgLocal = cfg
                if (cfgLocal != null) {
                    status.text = ""
                    setSearchPlayBtn(false, 0)
                    epTitle.text = "选择来源"
                    epBox.removeAllViews()
                    val hits = try {
                        withTimeoutOrNull(60_000) {
                            SpiderEngine.searchAll(cfgLocal, v.name, s.key) { hit ->
                                runOnUiThread {
                                    if (isFinishing || isDestroyed) return@runOnUiThread
                                    appendSource(hit)
                                }
                            }
                        }
                    } catch (e: Throwable) {
                        Trace.i("detail", "搜源失败 ${e.message}")
                        null
                    } ?: emptyList()
                    Trace.i("detail", "搜源命中 ${hits.size} ${hits.map { it.site.key }}")
                    if (hits.isNotEmpty()) {
                        setSearchPlayBtn(true, hits.size)
                        return@launch
                    }
                    setSearchPlayBtn(true, 0)
                    status.text = if (SpiderEngine.initFailed())
                        "站点组件没初始化成功，重启 App 再试"
                    else
                        "没找到可用的播放源，返回换个站点试试"
                }
            }
            full = result
            VodMarkStore.patchHistory(this@MobileDetailActivity, s.key, v.id, result.type, result.pic)
            lineIdx = defaultLine(result)
            applyVod(result)
            renderLines(result)
            refreshWatched()
            renderEps()
            status.text = ""
            expandNetDisk(result)
        }
    }

    /** 当前站没线路时把全站搜到的同名片铺成来源列表，点一条再取那站的线路 */
    private fun showSources(hits: List<SpiderEngine.SourceHit>) {
        epTitle.text = "选择来源"
        setSearchPlayBtn(true, hits.size)
        epBox.removeAllViews()
        hits.forEach { appendSource(it) }
    }

    /** 边搜边加一条来源 */
    private fun appendSource(hit: SpiderEngine.SourceHit) {
        val remark = hit.vod.remark.take(14)
        val label = if (remark.isBlank()) hit.site.name else "${hit.site.name} · $remark"
        epBox.addView(MUi.text(this, label, 13f, R.color.m_text).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.dp(this@MobileDetailActivity, 44)).apply {
                bottomMargin = MUi.dp(this@MobileDetailActivity, 4)
            }
            background = MUi.round(this@MobileDetailActivity,
                MUi.color(this@MobileDetailActivity, R.color.m_surface), 8,
                MUi.color(this@MobileDetailActivity, R.color.m_line))
            isClickable = true
            setOnClickListener { loadFrom(hit) }
        })
        setSearchPlayBtn(false, epBox.childCount)
    }

    private fun loadFrom(hit: SpiderEngine.SourceHit) {
        status.text = "正在加载${hit.site.name}…"
        lifecycleScope.launch {
            // 搜的时候已经展开过目录的，直接用，不再等第二次网络
            val d = hit.detail ?: try {
                hit.site.spiderClass?.let { withTimeoutOrNull(15_000) {
                    SpiderEngine.detailFor(it, hit.site.ext, hit.vod, jar = hit.site.jar)
                } }
            } catch (e: Throwable) {
                null
            }
            if (d == null || !d.hasPlay) {
                status.text = "${hit.site.name} 也拿不到播放源，换一个"
                return@launch
            }
            site = hit.site
            vod = hit.vod
            val result = NetDiskEpisodes.renameCached(
                NetDiskEpisodes.restored(d.copy(lines = d.lines.realLines().preferDisks())))
            full = result
            lineIdx = 0
            VodMarkStore.patchHistory(this@MobileDetailActivity, hit.site.key, hit.vod.id, result.type, result.pic)
            applyVod(result)
            renderLines(result)
            refreshWatched()
            renderEps()
            status.text = ""
            expandNetDisk(result)
        }
    }

    /**
     * 站点常把整季写成一条分享链（「第1集 + 同一个地址」），真正的集数在网盘目录里。
     * 读一次目录、摊开成分集，再重画选集。
     */
    private var expanding = false
    private var expandedKey: String? = null

    private fun expandNetDisk(v: Vod) {
        if (expanding || v.lines.isEmpty()) return
        if (NetDiskEpisodes.hasMemory(v)) return
        val key = "${v.id}|${v.lines.map { it.urls.size }}"
        if (expandedKey == key) return
        expanding = true
        lifecycleScope.launch {
            val ex = try { NetDiskEpisodes.expandAll(v) } catch (e: Throwable) { v }
            expanding = false
            expandedKey = key
            if (isFinishing || isDestroyed) return@launch
            if (ex.lines == v.lines) return@launch
            NetDiskEpisodes.remember(v, ex)
            Trace.i("eps", "网盘展开后重画：${ex.lines.map { it.flag to it.urls.size }}")
            val keep = NetDiskEpisodes.bestIndex(ex.lines, lineIdx)
            full = ex
            if (keep in ex.lines.indices) lineIdx = keep
            renderLines(ex)
            renderEps()
        }
    }

    private fun defaultLine(v: Vod): Int {
        if (v.lines.isEmpty()) return 0
        val bracket = v.lines.filter { it.flag.contains('[') && it.flag.contains(']') }
        val pool = if (bracket.isNotEmpty()) bracket else v.lines
        return pool.indexOfFirst { it.urls.isNotEmpty() }.coerceAtLeast(0)
    }

    private fun renderLines(v: Vod) {
        lineBox.removeAllViews()
        val pool = if (v.lines.any { it.flag.contains('[') }) v.lines.filter { it.flag.contains('[') } else v.lines
        pool.forEach { line ->
            val i = v.lines.indexOf(line)
            val chip = MUi.chip(this, lineChipText(line, i), i == lineIdx) {
                lineIdx = i
                renderLines(v)
                renderEps()
                updatePlayBtn()
            }.apply { tag = LINE_CHIP_TAG }
            lineBox.addView(chip)
        }
    }

    /** 线路 chip 文案：站点给的名字 + 网盘类型，直链线路保持原名 */
    private fun lineChipText(line: PlayLine, i: Int): String {
        val name = line.flag.ifBlank { "线路${i + 1}" }
        val disk = line.urls.asSequence().mapNotNull { NetDiskResolver.diskLabel(it) }.firstOrNull().orEmpty()
        // 站点常直接把盘名当线路名（「夸克」「百度」），别拼成「夸克 · 夸克」
        if (disk.isBlank() || name.contains(disk) || disk.startsWith(name) || name.startsWith(disk)) return name
        return "$name · $disk"
    }

    private fun renderEps() {
        val v = full ?: return
        val line = v.lines.getOrNull(lineIdx) ?: return
        val names = EpNames.of(line)
        Trace.i("eps", "flag=${line.flag} urls=${line.urls.size} " +
            "disks=${line.urls.map { NetDiskResolver.diskLabel(it) ?: "-" }} names=$names")
        epTitle.text = when {
            // 真分集才叫「集」；一部电影拆成几个文件时写「文件」，别让人以为是连续剧
            EpNames.isEpisodeList(names) -> "选集 · 共 ${names.size} 集"
            names.size == 1 -> "选集"
            else -> "文件 · 共 ${names.size} 个"
        }
        epBox.removeAllViews()
        if (names.isEmpty()) {
            epBox.addView(MUi.text(this, "暂无可用剧集", 13f, R.color.m_text_3).apply {
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.dp(this@MobileDetailActivity, 44))
            })
            updatePlayBtn()
            return
        }
        val cols = 5
        var start = 0
        while (start < names.size) {
            val end = minOf(start + cols, names.size)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply {
                    bottomMargin = MUi.dp(this@MobileDetailActivity, 6)
                }
            }
            for (i in start until end) {
                val seen = watchedEps.containsKey(names[i])
                row.addView(MUi.text(this, names[i], 13f, if (seen) R.color.m_text_3 else R.color.m_text).apply {
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(0, MUi.dp(this@MobileDetailActivity, 44), 1f).apply {
                        marginStart = MUi.dp(this@MobileDetailActivity, if (i == start) 0 else 3)
                        marginEnd = MUi.dp(this@MobileDetailActivity, if (i == end - 1) 0 else 3)
                    }
                    background = MUi.round(this@MobileDetailActivity,
                        MUi.color(this@MobileDetailActivity, if (seen) R.color.m_surface_2 else R.color.m_surface), 8,
                        MUi.color(this@MobileDetailActivity, R.color.m_line))
                    isClickable = true
                    setOnClickListener { play(i) }
                })
            }
            epBox.addView(row)
            start = end
        }
        updatePlayBtn()
    }

    private fun updatePlayBtn() {
        val line = (full ?: vod)?.lines?.getOrNull(lineIdx)
        // 当前线路是网盘分享链、对应网盘还没登录：播放按钮直接变成登录入口
        val need = line?.let {
            NetDiskResolver.needLoginFor(it) { key ->
                NetDiskLogin.diskOf(key)?.let { d -> NetLoginActivity.isLogged(this, d) } ?: true
            }
        }
        loginDisk = need
        if (need != null) {
            playBtn.text = "登录 ${need.name}"
            status.text = "用手机扫描二维码登录 ${need.name}"
            status.setTextColor(MUi.color(this, R.color.m_accent))
            loginTipShown = true
            return
        }
        if (loginTipShown) {
            status.text = ""
            loginTipShown = false
        }
        status.setTextColor(MUi.color(this, R.color.m_text_3))
        // 电影/备用源只有一个正片，别再拼「· 第1集」这种旧记录里的集名
        val movie = line != null && EpNames.isMovie(line)
        playBtn.text = when {
            lastEp.isBlank() -> "播放"
            movie -> "继续观看"
            else -> "继续观看 · $lastEp"
        }
    }

    /** 全站搜源时没有线路、播放按钮本就播不了，借用按钮显示搜索进度 */
    private fun setSearchPlayBtn(finished: Boolean, count: Int) {
        playBtn.text = "${if (finished) "搜索结束" else "搜索中"} · 已找到 $count 个源"
    }

    /** 点主按钮：看过的最后一集就在当前线路里就从它接着看 */
    private fun continuePlay() {
        // 需要登录时这颗按钮就是登录入口，别再去解析（必然失败）
        loginDisk?.let { NetLoginActivity.open(this, it.key); return }
        val v = full ?: vod ?: return
        val line = v.lines.getOrNull(lineIdx) ?: return
        val names = EpNames.of(line)
        val i = if (lastEp.isBlank()) -1 else names.indexOf(lastEp)
        play(if (i >= 0) i else 0)
    }

    private fun play(i: Int) {
        val v = full ?: vod ?: return
        val s = site ?: return
        // 选集和主按钮两条路都先过登录检查，免得点下去白屏
        loginDisk?.let { NetLoginActivity.open(this, it.key); return }
        val line = v.lines.getOrNull(lineIdx) ?: return
        val url = EpNames.urls(line).getOrNull(i) ?: return
        val names = EpNames.of(line)
        val epName = names.getOrNull(i) ?: EpNames.FEATURE
        val movie = EpNames.isMovie(line)
        // 解析期间这颗按钮承担不了播放，文字直接改成当前状态，别让用户以为没点上
        playBtn.text = if (PlayLauncher.isNetDiskUrl(url)) "网盘解析中…" else "解析中…"
        val progId = PlayProgress.makeId(s.key, v.id, line.flag, epName)
        launcher.play(
            owner = s, flag = line.flag, directUrl = url,
            label = if (epName == EpNames.FEATURE) v.name else "${v.name} · $epName",
            progId = progId,
            // 电影/备用源没有上下集，传空列表让播放页不显示集徽标和上下集按钮
            eps = if (movie) emptyList() else EpNames.urls(line),
            epNames = if (movie) emptyList() else names,
            epIdx = if (movie) -1 else i,
            progBase = PlayProgress.base(s.key, v.id, line.flag),
            nameBase = v.name,
            mobile = true,
            onResult = { ok ->
                // 解析结束（成功进播放页 / 失败留在此页）都把按钮还原
                updatePlayBtn()
                if (ok) {
                    val remark = if (epName == EpNames.FEATURE) line.flag else "$epName · ${line.flag}"
                    VodMarkStore.addHistory(this, VodMark(s.key, s.name, v, remarks = remark))
                    renderFav()
                }
            },
        )
    }

    private fun toggleFav() {
        val s = site ?: return
        val v = full ?: vod ?: return
        VodMarkStore.toggleFav(this, VodMark(s.key, s.name, v))
        renderFav()
    }

    private fun renderFav() {
        val s = site ?: return
        val v = full ?: vod ?: return
        val on = VodMarkStore.isFav(this, VodMark(s.key, s.name, v))
        favBtn.text = if (on) "已收藏" else "收藏"
        favBtn.setTextColor(MUi.color(this, if (on) R.color.m_accent else R.color.m_text_2))
    }

    private fun clean(s: String): String {
        val noTags = s.replace(Regex("(?i)<br\\s*/?>"), "\n")
            .replace(Regex("<[^>]+>"), "").trim()
        // 片源简介常带 &nbsp; / &#0439; 这类实体，交给 HtmlCompat 解码
        return androidx.core.text.HtmlCompat.fromHtml(
            noTags, androidx.core.text.HtmlCompat.FROM_HTML_MODE_LEGACY,
        ).toString().trim()
    }
}
