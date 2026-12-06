package com.cubacupa.mytvbox

import android.content.Context
import android.content.Intent
import com.cubacupa.mytvbox.mobile.NetLoginActivity
import android.graphics.Rect
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Headers

/**
 * 详情页：海报 + 简介 + 多线路切换 + 选集。
 * 先用列表数据秒开，再拉 detail 补全；当前站点拿不到播放源时自动全站搜源，
 * 把可用来源铺进同一个选集区让用户挑。
 */
class DetailActivity : AppCompatActivity() {

    companion object {
        private var pending: Pending? = null

        /** 给本页自己渲染的线路 chip 打的标记，用来识别插件塞进来的 View */
        private const val LINE_CHIP_TAG = "tvbox-line-chip"

        data class Pending(val cfg: TvConfig?, val site: Site, val vod: Vod)

        fun open(ctx: Context, cfg: TvConfig?, site: Site, vod: Vod) {
            pending = Pending(cfg, site, vod)
            ctx.startActivity(Intent(ctx, DetailActivity::class.java))
        }
    }

    private lateinit var poster: ImageView
    private lateinit var backdrop: ImageView
    private lateinit var title: TextView
    private lateinit var meta: TextView
    private lateinit var desc: TextView
    private lateinit var tagRow: LinearLayout
    private lateinit var lineRow: LinearLayout
    private lateinit var epTitle: TextView
    private lateinit var epGrid: RecyclerView
    private lateinit var status: TextView
    private lateinit var playBtn: TextView

    private var cfg: TvConfig? = null
    private var site: Site? = null
    private var vod: Vod? = null
    /** detail 回来后的完整数据（线路在这儿） */
    private var full: Vod? = null
    private var lineIdx = 0
    /** meta 行的兜底文案（「本片」「规则站」这类），豆瓣回调刷新时不能丢 */
    private var metaOrigin = ""
    /** 按集名合并的观看状态：集名 -> 时间戳 */
    private var watchedEps: Map<String, Long> = emptyMap()
    private var lastEp = ""
    /** 本次进页真的点过播放，返回时据此把历史集名校正为实际起播的集 */
    private var playedInThisVisit = false
    /** 当前线路要登录的网盘（非空时播放按钮已换成登录入口） */
    private var loginDisk: NetDiskLogin.Disk? = null
    /** status 上那句登录提示是我们写的，登录后要负责清掉 */
    private var loginTipShown = false
    private lateinit var launcher: PlayLauncher
    private lateinit var epAdapter: EpAdapter

    /** 豆瓣那边补到分 / 海报后刷新标题区 */
    private val doubanListener: () -> Unit = {
        val v = full ?: vod
        if (v != null) {
            renderMeta(v)
            if (v.pic.isBlank()) loadArt(v)
            fillDesc(v)
        }
    }

    /** 年份/类型/备注/豆瓣分一条都凑不出来时整行收起，不要留一条空白或「本片」 */
    private fun renderMeta(v: Vod) {
        val t = metaOf(v).ifBlank { metaOrigin }
        meta.text = t
        meta.visibility = if (t.isBlank()) View.GONE else View.VISIBLE
    }

    /** 站点没给简介时用豆瓣的；两边都没有才写「暂无简介」 */
    private fun fillDesc(v: Vod) {
        desc.text = cleanHtml(v.descBest(vod)).ifBlank { "暂无简介" }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_detail)

        val p = pending
        pending = null
        if (p == null) { finish(); return }
        cfg = p.cfg
        site = p.site
        vod = p.vod

        poster = findViewById(R.id.poster)
        backdrop = findViewById(R.id.backdrop)
        title = findViewById(R.id.title)
        meta = findViewById(R.id.meta)
        desc = findViewById(R.id.desc)
        tagRow = findViewById(R.id.tagRow)
        lineRow = findViewById(R.id.lineRow)
        // 采集插件会用反射直接往线路行 addView 塞自己的入口（弹幕搜索之类），
        // 完全绕开数据层的清洗。这里守着容器：只认本页渲染的 chip，其它一律收走。
        lineRow.setOnHierarchyChangeListener(object : android.view.ViewGroup.OnHierarchyChangeListener {
            override fun onChildViewAdded(parent: View, child: View) {
                if (child.tag == LINE_CHIP_TAG) return
                Trace.i("detail", "收走插件塞的入口：${(child as? TextView)?.text}")
                child.visibility = View.GONE
                parent.post { (parent as? ViewGroup)?.removeView(child) }
            }

            override fun onChildViewRemoved(parent: View, child: View) = Unit
        })
        epTitle = findViewById(R.id.epTitle)
        epGrid = findViewById(R.id.epGrid)
        status = findViewById(R.id.status)
        playBtn = findViewById(R.id.playBtn)

        launcher = PlayLauncher(this) { s -> status.text = s }

        val v = p.vod
        title.text = v.name
        fillDesc(v)
        renderMeta(v)
        renderTags(v.type)
        loadArt(v)
        DoubanStore.init(this)
        DoubanStore.addListener(doubanListener)
        DoubanStore.warm(listOf(v))
        // 列表页批量补分可能没轮到这部，详情页强推一次（内部有 5 分钟节流）；
        // 简介也一起要：站点那半截介绍不如豆瓣完整，豆瓣的存了缓存也不会重复请求
        DoubanStore.force(v, intro = true)

        epAdapter = EpAdapter()
        epGrid.layoutManager = GridLayoutManager(this, 10)
        epGrid.adapter = epAdapter
        epGrid.addItemDecoration(object : RecyclerView.ItemDecoration() {
            override fun getItemOffsets(
                outRect: Rect,
                view: View,
                parent: RecyclerView,
                state: RecyclerView.State,
            ) {
                val g = (3 * resources.displayMetrics.density).toInt()
                outRect.set(g, g, g, g)
            }
        })

        findViewById<View>(R.id.backBtn).setOnClickListener { finish() }
        val favBtn = findViewById<TextView>(R.id.favBtn)
        favBtn.setOnClickListener {
            val cur = full ?: vod ?: return@setOnClickListener
            val s = site ?: return@setOnClickListener
            val on = VodMarkStore.toggleFav(this, VodMark(s.key, s.name, cur))
            renderFavBtn(on)
            Toast.makeText(this, if (on) "已收藏" else "已取消收藏", Toast.LENGTH_SHORT).show()
        }
        val s0 = site
        val v0 = vod
        renderFavBtn(s0 != null && v0 != null &&
            VodMarkStore.isFav(this, VodMark(s0.key, s0.name, v0)))
        playBtn.setOnClickListener {
            // 需要登录时这颗按钮就是登录入口，别再去解析（必然失败）
            val d = loginDisk
            if (d != null) TvNetLoginActivity.open(this, d.key) else playEpisode(defaultEpIdx())
        }

        // 列表里带的线路先铺上，detail 回来再刷新
        if (v.hasPlay) {
            applyDetail(v, site?.name.orEmpty())
            playBtn.requestFocus()
        } else {
            status.text = "正在获取线路…"
            epTitle.text = "选集"
        }
        loadDetail()
    }

    /** 从播放页返回时重读观看状态，刚看的那一集要变成「上次看到」 */
    override fun onResume() {
        super.onResume()
        // 起播时写下的「正在播放…」是给跳转前那一下看的，回到详情页就该消失
        if (status.text.startsWith("正在播放")) status.text = ""
        refreshWatched()
        if (playedInThisVisit) {
            syncHistoryEp()
            playedInThisVisit = false
        }
        renderEpisodes()
        updatePlayBtn()
    }

    /** 站点简介常带 <br> / <font> 与 &nbsp; / &#0439; 这类实体，进页面前先洗干净 */
    private fun cleanHtml(s: String): String {
        val noTags = s.replace(Regex("<[^>]+>"), " ")
        return androidx.core.text.HtmlCompat.fromHtml(
            noTags, androidx.core.text.HtmlCompat.FROM_HTML_MODE_LEGACY,
        ).toString().replace('\u00a0', ' ').replace(Regex("\\s+"), " ").trim()
    }

    private fun metaOf(v: Vod): String {
        val parts = mutableListOf<String>()
        if (v.year.isNotBlank()) parts += v.year
        if (v.type.isNotBlank()) parts += v.type
        if (v.remark.isNotBlank()) parts += v.remark
        val score = DoubanStore.scoreOf(v)
        if (score.isNotBlank()) parts += "豆瓣 $score"
        return parts.joinToString("  ·  ")
    }

    /** 站点没给海报时用豆瓣的图 */
    private fun loadArt(v: Vod) {
        val raw = v.pic.ifBlank { DoubanStore.coverOf(v) }
        val net = NetUrl.parse(raw)
        if (net.url.isBlank()) return
        val hb = Headers.Builder()
        DoubanStore.headersFor(net.url).forEach { (k, value) -> hb.set(k, value) }
        net.headers.forEach { (k, value) -> hb.set(k, value) }
        val built = hb.build()
        val h = if (built.size == 0) null else built
        poster.load(net.url) {
            crossfade(true)
            if (h != null) headers(h)
        }
        backdrop.load(net.url) {
            if (h != null) headers(h)
        }
    }

    private fun renderTags(type: String) {
        tagRow.removeAllViews()
        val tags = type.split('/', '，', ',', ' ')
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()
            .take(4)
        for (t in tags) {
            val tv = TextView(this).apply {
                text = t
                textSize = 11.5f
                setTextColor(ContextCompat.getColor(this@DetailActivity, R.color.text_body))
                setPadding(dp(12), 0, dp(12), 0)
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    dp(26),
                ).apply { marginEnd = dp(8) }
                gravity = android.view.Gravity.CENTER
                background = ContextCompat.getDrawable(this@DetailActivity, R.drawable.chip_bg)
            }
            tagRow.addView(tv)
        }
    }

    private fun loadDetail() {
        val s = site ?: return
        val v = vod ?: return
        if (KazumiApi.isKazumi(s)) {
            loadKazumiDetail(s, v)
            return
        }
        if (CmsApi.isCms(s)) {
            status.text = "正在获取线路…"
            lifecycleScope.launch {
                val d = try {
                    withTimeoutOrNull(20_000) { CmsApi.detail(s, v.id) }
                } catch (e: Throwable) {
                    null
                }
                if (d != null && d.hasPlay) {
                    val merged = d.copy(
                        name = d.name.ifBlank { v.name },
                        pic = d.pic.ifBlank { v.pic },
                        descr = d.descr.ifBlank { v.descr },
                        type = d.type.ifBlank { v.type },
                        year = d.year.ifBlank { v.year },
                        remark = d.remark.ifBlank { v.remark },
                    )
                    lineIdx = 0
                    applyDetail(merged, s.name)
                    playBtn.requestFocus()
                } else {
                    status.text = "这个站点没给播放地址，返回换一条线路或站点"
                }
            }
            return
        }
        val clazz = s.spiderClass ?: return
        lifecycleScope.launch {
            // 目录型站点的 id 不是详情 id，得先把目录展开，多给点时间
            val detailTimeout = if (v.isFolder) 45_000L else 15_000L
            var d = try {
                withTimeoutOrNull(detailTimeout) {
                    SpiderEngine.detailFor(clazz, s.ext, v, jar = s.jar)
                }
            } catch (e: Throwable) {
                null
            }
            // 第一次进详情页时 jar 可能刚初始化完、站点 detail 也偶发超时。
            // 此时列表项里那条「正片」会被当成全部剧集画出来，要第二次进来才正常。
            // 拿不到线路就隔一会儿再取一次，再失败才降级到全站搜源。
            if (d == null || !d.hasPlay) {
                kotlinx.coroutines.delay(1_200)
                d = try {
                    withTimeoutOrNull(minOf(detailTimeout, 8_000L)) {
                        SpiderEngine.detailFor(clazz, s.ext, v, jar = s.jar)
                    }
                } catch (e: Throwable) {
                    null
                }
            }
            if (d != null && d.hasPlay) {
                applyDetail(d, s.name)
                playBtn.requestFocus()
                return@launch
            }
            // 详情没取到，但列表/历史已经带了线路（onCreate 已按它画好分集）。
            // 第一次进详情页时这个站的详情接口常常来不及返回，这里一旦 clear，
            // 本来有的分集就被抹掉，变成「退出再进才正常」。有线路就直接留着用。
            if (v.hasPlay) {
                status.text = ""
                return@launch
            }
            status.text = ""
            setSearchPlayBtn(false, 0)
            epTitle.text = "选择来源"
            epAdapter.rows.clear()
            epAdapter.notifyDataSetChanged()
            val hits = try {
                cfg?.let { cf ->
                    withTimeoutOrNull(60_000) {
                        SpiderEngine.searchAll(cf, v.name, s.key) { hit ->
                            runOnUiThread {
                                if (isFinishing || isDestroyed) return@runOnUiThread
                                appendSource(hit)
                            }
                        }
                    }
                }
            } catch (e: Throwable) {
                null
            } ?: emptyList()
            if (hits.isEmpty()) {
                setSearchPlayBtn(true, 0)
                status.text = if (SpiderEngine.initFailed())
                    "站点组件没初始化成功，重启 App 再试"
                else
                    "没找到可用的播放源，返回换个站点试试"
                epTitle.text = "选集"
                return@launch
            }
            setSearchPlayBtn(true, epAdapter.rows.size)
        }
    }

    /**
     * 规则站详情：API 规则一次请求就拿到分隔符串；纯 XPath 要走离屏 WebView 跑一遍详情页，
     * 顺带从 og 标签补片名/海报/简介（不然详情页只有一列裸集数）。
     */
    private fun loadKazumiDetail(s: Site, v: Vod) {
        status.text = "正在获取线路…"
        lifecycleScope.launch {
            val d = try {
                withTimeoutOrNull(50_000) { KazumiApi.detail(this@DetailActivity, s, v.id) }
            } catch (e: Throwable) {
                null
            }
            if (d != null && d.hasPlay) {
                val merged = d.copy(
                    name = d.name.ifBlank { v.name },
                    pic = d.pic.ifBlank { v.pic },
                    descr = d.descr.ifBlank { v.descr },
                    type = d.type.ifBlank { v.type },
                    year = d.year.ifBlank { v.year },
                    remark = d.remark.ifBlank { v.remark },
                )
                if (merged.pic.isNotBlank() && merged.pic != v.pic) loadArt(merged)
                lineIdx = 0
                applyDetail(merged, "规则站")
                playBtn.requestFocus()
            } else {
                status.text = "这条规则没拿到线路，返回换个站点"
                epTitle.text = "选集"
            }
        }
    }

    /**
     * 流映┆4K 的线路名带方括号才是真线路；不带的是占位/聚合项，
     * 点进去拿不到地址，列表里直接不显示。
     */
    private fun visibleLines(v: Vod): List<PlayLine> {
        // 插件塞的弹幕搜索入口先剔掉，它不是片源
        val real = v.lines.realLines()
        if (real.size != v.lines.size) {
            Trace.i("detail", "剔掉假线路：${v.lines.map { it.flag }} → ${real.map { it.flag }}")
        }
        val s = site
        val bracketOnly = s?.name?.contains("流映") == true ||
            s?.key?.contains("kanju", true) == true ||
            s?.api?.contains("KanJu", true) == true
        if (!bracketOnly) return real
        // 只有在确实拿到带方括号的线路时才丢掉无标记的；
        // 这片子一条带括号的都没有时全丢会让详情页直接没线路可点
        val bracketed = real.filter { it.flag.contains('[') && it.flag.contains(']') }
        return bracketed.ifEmpty { real }
    }

    private fun applyDetail(v: Vod, origin: String) {
        // 详情接口回来得比网盘展开晚时，别把已经拆好的线路刷回原始两集
        val v = NetDiskEpisodes.renameCached(NetDiskEpisodes.restored(v))
        val lines = visibleLines(v).preferDisks()
        val shown = if (lines == v.lines) v else v.copy(lines = lines)
        full = shown
        val s = site
        if (s != null) {
            renderFavBtn(VodMarkStore.isFav(this, VodMark(s.key, s.name, v)))
            // 静默补丁：升级前的历史缺分类名 / 老海报死链，点开一次就地修好
            VodMarkStore.patchHistory(this, s.key, v.id, v.type, v.pic)
        }
        fillDesc(v)
        if (v.name.isNotBlank()) title.text = cleanHtml(v.name)
        metaOrigin = origin
        renderMeta(v)
        renderTags(cleanHtml(v.type))
        lineIdx = pickDefaultLine(shown)
        refreshWatched()
        renderLines(shown)
        renderEpisodes()
        updatePlayBtn()
        if (shown.lines.isEmpty()) {
            epTitle.text = "选集"
            status.text = "这个站没有可用线路"
        } else {
            status.text = ""
        }
        expandNetDisk(shown)
    }

    /**
     * 站点常把整季写成一条分享链（「第1集 + 同一个地址」重复几遍），
     * 真正的集数在网盘目录里。异步读一次目录，摊开成分集再重画一次。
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
            val cur = full ?: return@launch
            Trace.i("eps", "网盘展开后重画：${ex.lines.map { it.flag to it.urls.size }}")
            val keep = NetDiskEpisodes.bestIndex(ex.lines, lineIdx)
            applyDetail(cur.copy(lines = ex.lines), metaOrigin)
            // 展开不该把用户选好的线路跳回默认
            if (keep in ex.lines.indices) {
                lineIdx = keep
                full?.let { renderLines(it) }
                renderEpisodes()
                updatePlayBtn()
            }
        }
    }

    /**
     * 默认线路：第一条首集是直链的；都不直链就用第 0 条，
     * 少走一次网页嗅探。
     */
    private fun pickDefaultLine(v: Vod): Int {
        val idx = v.lines.indexOfFirst { line ->
            line.urls.firstOrNull()?.let { isDirectUrl(it) } == true
        }
        return if (idx >= 0) idx else 0
    }

    private fun isDirectUrl(u: String): Boolean {
        val s = u.lowercase().substringBefore('?')
        return listOf(".m3u8", ".mp4", ".flv", ".mkv", ".ts").any { s.endsWith(it) }
    }

    /** 默认集：上次看过的优先；同一集混着多个画质版本时挑质量最高的 */
    private fun defaultEpIdx(): Int {
        val v = full ?: return 0
        val line = v.lines.getOrNull(lineIdx) ?: return 0
        val names = EpNames.of(line)
        if (lastEp.isNotBlank()) {
            val i = names.indexOf(lastEp)
            if (i >= 0) return i
        }
        val best = names.indices.maxByOrNull { VariantSplit.qualityScore(names[it]) } ?: 0
        return if (VariantSplit.qualityScore(names[best]) > 0) best else 0
    }

    private fun renderLines(v: Vod) {
        lineRow.removeAllViews()
        // 只有一条也照常显示：网盘线路要让人看见「这条是阿里云盘/夸克」，
        // 全藏起来会出现「详情页只有播放按钮、不知道源在哪」的情况
        lineRow.visibility = View.VISIBLE
        v.lines.forEachIndexed { i, line ->
            val tv = TextView(this).apply {
                text = lineChipText(line, i)
                tag = LINE_CHIP_TAG
                textSize = 12f
                gravity = android.view.Gravity.CENTER
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(dp(14), 0, dp(14), 0)
                setTextColor(ContextCompat.getColorStateList(this@DetailActivity, R.color.chip_text))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    dp(30),
                ).apply { marginEnd = dp(8) }
                isFocusable = true
                isClickable = true
                background = ContextCompat.getDrawable(this@DetailActivity, R.drawable.chip_bg)
                isSelected = i == lineIdx
            }
            tv.setOnClickListener {
                lineIdx = i
                renderLines(v)
                renderEpisodes()
                updatePlayBtn()
            }
            lineRow.addView(tv)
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

    /** 按集名跨线路合并，忽略线路名；老记录从 history 的 remarks 兜底 */
    private fun refreshWatched() {
        val s = site ?: return
        val v = full ?: vod ?: return
        watchedEps = PlayProgress.watchedEps(this, s.key, v.id)
        if (watchedEps.isEmpty()) {
            VodMarkStore.history(this).firstOrNull { it.siteKey == s.key && it.vod.id == v.id }
                ?.let { mark ->
                    val ep = mark.remarks.substringBefore(" · ").trim()
                    if (ep.isNotBlank()) watchedEps = mapOf(ep to mark.at)
                }
        }
        lastEp = watchedEps.maxByOrNull { it.value }?.key.orEmpty()
    }

    /** 只在真的点过播放、从播放页返回时执行：把历史集名校正为实际起播的那集 */
    private fun syncHistoryEp() {
        val s = site ?: return
        val v = full ?: return
        val entry = PlayProgress.latest(this, s.key, v.id) ?: return
        val ep = PlayProgress.epOf(entry.first)
        if (ep.isBlank()) return
        val line = v.lines.getOrNull(lineIdx)
        val flag = line?.flag.orEmpty()
        VodMarkStore.addHistory(this, VodMark(
            s.key, s.name, v, remarks = "$ep · $flag",
        ))
    }

    private fun updatePlayBtn() {
        // 当前线路是网盘分享链、对应网盘还没登录：播放按钮点下去必然白屏，
        // 直接把它换成登录入口，一眼能看出该做什么。
        val need = (full ?: vod)?.lines?.getOrNull(lineIdx)?.let { line ->
            NetDiskResolver.needLoginFor(line) { key ->
                NetDiskLogin.diskOf(key)?.let { NetLoginActivity.isLogged(this, it) } ?: true
            }
        }
        loginDisk = need
        if (need != null) {
            playBtn.text = "登录 ${need.name}"
            status.text = "用手机扫描二维码登录 ${need.name}"
            status.setTextColor(ContextCompat.getColor(this, R.color.accent_text))
            loginTipShown = true
            return
        }
        if (loginTipShown) {
            status.text = ""
            loginTipShown = false
        }
        status.setTextColor(ContextCompat.getColor(this, R.color.text_dim))
        playBtn.text = if (lastEp.isNotBlank()) "▶  继续观看 · $lastEp" else "▶  播放"
    }

    /** 全站搜源时没有线路、播放按钮本就播不了，借用按钮显示搜索进度 */
    private fun setSearchPlayBtn(finished: Boolean, count: Int) {
        playBtn.text = "${if (finished) "搜索结束" else "搜索中"} · 已找到 $count 个源"
    }

    private fun renderEpisodes() {
        val v = full ?: return
        val line = v.lines.getOrNull(lineIdx) ?: return
        val names = EpNames.of(line)
        epAdapter.rows.clear()
        names.forEachIndexed { i, name ->
            epAdapter.rows += EpRow(name, watched = watchedEps.containsKey(name), isLast = name == lastEp) {
                playEpisode(i)
            }
        }
        epTitle.text = when {
            // 真分集才叫「集」；一部电影拆成几个文件时写「文件」，别让人以为是连续剧
            EpNames.isEpisodeList(names) -> if (lastEp.isNotBlank()) {
                "选集　共 ${names.size} 集 · 上次看到 $lastEp"
            } else {
                "选集　共 ${names.size} 集"
            }
            names.size == 1 -> "选集"
            else -> "文件　共 ${names.size} 个"
        }
        epAdapter.notifyDataSetChanged()
    }

    /** 让聚焦的集数按钮留在视口里，并在下方留出一行，供焦点继续下移 */
    private fun keepFocusVisible(v: View) {
        if (!::epGrid.isInitialized || v.parent == null) return
        val h = v.height
        if (h <= 0) return
        val top = v.top
        val bottom = v.bottom
        val dy = when {
            top < epGrid.paddingTop -> top - epGrid.paddingTop
            // 预留下方一行：预留量不超过一行，避免一次跳太多
            bottom + h > epGrid.height -> (bottom + h) - epGrid.height
            else -> 0
        }
        if (dy == 0) return
        val range = epGrid.computeVerticalScrollRange() - epGrid.height
        if (range <= 0) return
        val cur = epGrid.computeVerticalScrollOffset()
        epGrid.scrollBy(0, dy.coerceIn(-cur, range - cur))
    }

    private fun playEpisode(i: Int) {
        val v = full ?: vod ?: return
        val s = site ?: return
        // 选集/播放两条路都先过一遍登录检查，免得点下去白屏
        loginDisk?.let { TvNetLoginActivity.open(this, it.key); return }
        val line = v.lines.getOrNull(lineIdx) ?: return
        val url = EpNames.urls(line).getOrNull(i) ?: return
        val names = EpNames.of(line)
        val epName = names.getOrNull(i) ?: EpNames.FEATURE
        val movie = EpNames.isMovie(line)
        val progId = PlayProgress.makeId(s.key, v.id, line.flag, epName)
        // 真正起播后才记历史（解析失败的不算看过）
        launcher.play(
            owner = s,
            flag = line.flag,
            directUrl = url,
            label = if (epName == EpNames.FEATURE) v.name else "${v.name} · $epName",
            progId = progId,
            eps = if (movie) emptyList() else EpNames.urls(line),
            epNames = if (movie) emptyList() else names,
            epIdx = if (movie) -1 else i,
            progBase = PlayProgress.base(s.key, v.id, line.flag),
            nameBase = v.name,
        ) { ok ->
            if (ok) {
                playedInThisVisit = true
                PlayProgress.mark(this, progId)
                val remark = if (epName == EpNames.FEATURE) line.flag else "$epName · ${line.flag}"
                VodMarkStore.addHistory(this, VodMark(
                    s.key, s.name, v, remarks = remark,
                ))
                status.text = "正在播放…$epName"
            }
        }
    }

    private fun renderFavBtn(on: Boolean) {
        findViewById<TextView>(R.id.favBtn).apply {
            text = if (on) "已收藏 ★" else "收藏 ☆"
            isSelected = on
        }
    }

    /** 当前站点没有源：把全站搜到的来源铺进选集区 */
    private fun showSources(hits: List<SpiderEngine.SourceHit>) {
        epTitle.text = "选择来源"
        setSearchPlayBtn(true, hits.size)
        epAdapter.rows.clear()
        hits.forEach { appendSource(it) }
        epAdapter.notifyDataSetChanged()
    }

    /** 边搜边加一条来源 */
    private fun appendSource(hit: SpiderEngine.SourceHit) {
        val remark = hit.vod.remark.take(14)
        val label = if (remark.isBlank()) hit.site.name else "${hit.site.name} · $remark"
        epAdapter.rows += EpRow(label) { loadFrom(hit) }
        epAdapter.notifyDataSetChanged()
        setSearchPlayBtn(false, epAdapter.rows.size)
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
            if (d != null && d.hasPlay) {
                site = hit.site
                vod = hit.vod
                lineIdx = 0
                if (d.pic.isNotBlank() && d.pic != vod?.pic) loadArt(d)
                applyDetail(d, hit.site.name)
            } else {
                status.text = "${hit.site.name} 也拿不到播放源，换一个"
            }
        }
    }

    override fun onDestroy() {
        DoubanStore.removeListener(doubanListener)
        super.onDestroy()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    private data class EpRow(
        val label: String,
        val watched: Boolean = false,
        val isLast: Boolean = false,
        val onClick: () -> Unit,
    )

    private inner class EpAdapter : RecyclerView.Adapter<EpAdapter.VH>() {

        val rows = mutableListOf<EpRow>()

        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val name: TextView = v as TextView
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
            val v = LayoutInflater.from(parent.context).inflate(R.layout.item_ep, parent, false)
            return VH(v)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val row = rows[position]
            holder.name.text = row.label
            holder.name.setTextColor(
                ContextCompat.getColor(
                    this@DetailActivity,
                    when {
                        row.isLast -> R.color.accent_text
                        row.watched -> R.color.text_faint
                        else -> R.color.text_body
                    },
                ),
            )
            holder.name.isSelected = row.isLast
            holder.name.setOnClickListener { row.onClick() }
            // 遥控器焦点下移时，RecyclerView 只在已绑定的行里找下一个焦点，
            // 走到最后一行就卡住（下面的行还没创建）。聚焦时顺手往下多带一行，
            // 让下一行提前绑定，焦点才走得下去。
            holder.name.setOnFocusChangeListener { v, has ->
                if (has) epGrid.post { keepFocusVisible(v) }
            }
        }

        override fun getItemCount() = rows.size
    }
}
