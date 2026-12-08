package com.cubacupa.mytvbox

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 番剧页：日历追番 + 番剧库。
 *
 * 番剧只走规则站（type=9），和点播是两条独立链路：
 * - 日历：Bangumi 周历 → 点海报**跨番剧站找片**，第一个命中就切站并进详情；
 * - 番剧库：当前番剧站的海报墙 + 站点分类（有预设的站才出现分类栏）。
 *
 * 两类数据的身份不同，点开后的动作也不同，所以这里按 mode 分开处理，
 * 不共用「当前列表」这种状态。
 */
class BangumiActivity : AppCompatActivity() {

    companion object {
        fun open(ctx: Context) {
            ctx.startActivity(Intent(ctx, BangumiActivity::class.java))
        }
    }

    private lateinit var navBar: LinearLayout
    private lateinit var title: TextView
    private lateinit var count: TextView
    private lateinit var hint: TextView
    private lateinit var prevBtn: TextView
    private lateinit var nextBtn: TextView
    private lateinit var refreshBtn: TextView
    private lateinit var siteBtn: TextView
    private lateinit var searchBtn: TextView
    private lateinit var tabs: LinearLayout
    private lateinit var catScroll: HorizontalScrollView
    private lateinit var catRow: LinearLayout
    private lateinit var grid: RecyclerView
    private lateinit var empty: TextView
    private lateinit var adapter: VodAdapter

    private val modeCal = 0
    private val modeLib = 1
    private var mode = modeCal

    private var days: List<BangumiApi.BgmDay> = emptyList()
    private var weekday = BangumiApi.todayWeekday()
    /** 日历里点开的条目按 vod.id 找回 Bangumi 元信息 */
    private val bgmItems = HashMap<String, BangumiApi.BgmItem>()

    private var site: Site? = null
    private var cats: List<BgmCats.Cat> = emptyList()
    private var catIdx = -1
    private var libPage = 1
    private var libPageCount = 1
    private var libLoading = false

    private var calJob: Job? = null
    private var libJob: Job? = null
    private var pickJob: Job? = null
    private var tabCal: TextView? = null
    private var tabLib: TextView? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_bangumi)

        navBar = findViewById(R.id.navBar)
        title = findViewById(R.id.bgmTitle)
        count = findViewById(R.id.bgmCount)
        hint = findViewById(R.id.bgmHint)
        prevBtn = findViewById(R.id.bgmPrev)
        nextBtn = findViewById(R.id.bgmNext)
        refreshBtn = findViewById(R.id.bgmRefresh)
        siteBtn = findViewById(R.id.bgmSite)
        searchBtn = findViewById(R.id.bgmSearch)
        tabs = findViewById(R.id.bgmTabs)
        catScroll = findViewById(R.id.catScroll)
        catRow = findViewById(R.id.catRow)
        grid = findViewById(R.id.bgmGrid)
        empty = findViewById(R.id.bgmEmpty)

        NavBar.build(this, navBar, NavBar.BGM)

        adapter = VodAdapter(onClick = ::onItemClick)
        grid.layoutManager = GridLayoutManager(this, 6)
        grid.adapter = adapter
        grid.addItemDecoration(object : RecyclerView.ItemDecoration() {
            override fun getItemOffsets(
                outRect: android.graphics.Rect,
                view: View,
                parent: RecyclerView,
                state: RecyclerView.State,
            ) {
                val half = dp(5)
                outRect.set(half, half, half, half)
            }
        })
        grid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (mode == modeLib && dy > 0 && !grid.canScrollVertically(1)) loadMoreLib()
            }
        })

        buildTabs()
        prevBtn.setOnClickListener { shiftDay(-1) }
        nextBtn.setOnClickListener { shiftDay(1) }
        refreshBtn.setOnClickListener {
            weekday = BangumiApi.todayWeekday()
            loadCalendar(force = true)
        }
        siteBtn.setOnClickListener { pickSite() }
        // 番剧搜索只搜番剧站，和点播搜索是两个池子，所以走同一套页面但带模式参数
        searchBtn.setOnClickListener { SearchActivity.open(this, bgm = true) }

        selectMode(modeCal)
    }

    override fun onResume() {
        super.onResume()
        NavBar.focusCurrent(navBar)
        // 设置页删/加了番剧站回来，库那边要跟着换
        if (mode == modeLib) {
            val now = BgmSites.current(this)
            val old = site
            if (now != null && (old == null || BgmSites.idOf(now) != BgmSites.idOf(old))) reloadLib()
        }
    }

    override fun onDestroy() {
        calJob?.cancel()
        libJob?.cancel()
        pickJob?.cancel()
        super.onDestroy()
    }

    // ---------------- 顶栏 ----------------

    private fun buildTabs() {
        tabs.removeAllViews()
        tabCal = tabChip("日历追番") { selectMode(modeCal) }
        tabLib = tabChip("番剧库") { selectMode(modeLib) }
        tabs.addView(tabCal)
        tabs.addView(tabLib)
    }

    /** 直播页那套：15 号字 + 2dp 橙色下划线，未选中是暗色 */
    private fun tabChip(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        textSize = 15f
        gravity = Gravity.CENTER
        setPadding(dp(12), dp(9), dp(12), dp(9))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
        ).apply { marginEnd = dp(10) }
        isFocusable = true
        isClickable = true
        setOnClickListener { onClick() }
        setOnFocusChangeListener { _, has ->
            if (has) setBackgroundColor(ContextCompat.getColor(this@BangumiActivity, R.color.bg_panel))
            else setBackgroundColor(0)
        }
    }

    private fun paintTabs() {
        val sel = ContextCompat.getColor(this, R.color.accent)
        val dim = ContextCompat.getColor(this, R.color.text_dim)
        tabCal?.setTextColor(if (mode == modeCal) sel else dim)
        tabLib?.setTextColor(if (mode == modeLib) sel else dim)
        tabCal?.paintFlags = if (mode == modeCal) {
            tabCal!!.paintFlags or android.graphics.Paint.FAKE_BOLD_TEXT_FLAG or
                android.graphics.Paint.UNDERLINE_TEXT_FLAG
        } else {
            tabCal!!.paintFlags and android.graphics.Paint.UNDERLINE_TEXT_FLAG.inv()
        }
        tabLib?.paintFlags = if (mode == modeLib) {
            tabLib!!.paintFlags or android.graphics.Paint.FAKE_BOLD_TEXT_FLAG or
                android.graphics.Paint.UNDERLINE_TEXT_FLAG
        } else {
            tabLib!!.paintFlags and android.graphics.Paint.UNDERLINE_TEXT_FLAG.inv()
        }
    }

    private fun selectMode(m: Int) {
        mode = m
        paintTabs()
        val cal = m == modeCal
        prevBtn.visibility = if (cal) View.VISIBLE else View.GONE
        nextBtn.visibility = if (cal) View.VISIBLE else View.GONE
        refreshBtn.visibility = if (cal) View.VISIBLE else View.GONE
        siteBtn.visibility = if (cal) View.GONE else View.VISIBLE
        catScroll.visibility = View.GONE
        title.text = if (cal) "番剧" else "番剧库"
        if (cal) {
            // 库请求还在路上就切回日历，它回来会把日历墙和状态行覆盖掉
            libJob?.cancel()
            libLoading = false
        }
        if (cal) loadCalendar() else reloadLib()
    }

    // ---------------- 日历 ----------------

    private fun shiftDay(delta: Int) {
        weekday = ((weekday - 1 + delta + 7) % 7) + 1
        renderCalendar()
    }

    private fun loadCalendar(force: Boolean = false) {
        calJob?.cancel()
        adapter.clear()
        empty.visibility = View.GONE
        count.text = ""
        hint.text = "正在读取放送表…"
        calJob = lifecycleScope.launch {
            val d = BangumiApi.week(this@BangumiActivity, force)
            if (isFinishing || isDestroyed) return@launch
            days = d
            if (d.isEmpty()) {
                hint.text = "放送表没拿到，检查网络"
                empty.text = "放送表没拿到，检查网络后点「刷新」"
                empty.visibility = View.VISIBLE
                return@launch
            }
            hint.text = BangumiApi.ageText()
            renderCalendar()
        }
    }

    private fun renderCalendar() {
        if (days.isEmpty()) return
        val day = days.firstOrNull { it.weekday == weekday }
        count.text = "${BangumiApi.WEEK_CN[weekday - 1]} · ${day?.items?.size ?: 0} 部"
        count.text = if (weekday == BangumiApi.todayWeekday()) "今天 · ${day?.items?.size ?: 0} 部" else count.text
        val list = day?.items.orEmpty()
        bgmItems.clear()
        val vods = list.map { it.toVod() }
        // 点开时按 vod.id 找回元信息，不用再遍历一遍列表
        list.forEach { bgmItems["bgm:${it.id}"] = it }
        adapter.submit(vods)
        empty.text = "这天没有放送"
        empty.visibility = if (vods.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun BangumiApi.BgmItem.toVod(): Vod {
        val mark = buildString {
            if (score > 0) append("★" + String.format(java.util.Locale.CHINA, "%.1f", score))
            if (eps > 0) {
                if (isNotEmpty()) append(" · ")
                append("${eps} 集")
            }
        }
        return Vod(id = "bgm:$id", name = name, pic = cover, remark = mark)
    }

    // ---------------- 番剧库 ----------------

    private fun reloadLib() {
        libJob?.cancel()
        val s = BgmSites.current(this)
        site = s
        cats = s?.let { BgmCats.catsOf(it) } ?: emptyList()
        catIdx = -1
        libPage = 1
        libPageCount = 1
        siteBtn.text = (s?.name ?: "没有番剧站") + "  ▾"
        renderCats()
        if (s == null) {
            adapter.clear()
            count.text = ""
            hint.text = ""
            empty.text = "还没有番剧站：设置 → 番剧源，导入一条规则"
            empty.visibility = View.VISIBLE
            return
        }
        loadLibPage(1)
    }

    private fun renderCats() {
        catRow.removeAllViews()
        catScroll.visibility = if (cats.isEmpty()) View.GONE else View.VISIBLE
        if (cats.isEmpty()) return
        val all = catChip("全部", catIdx == -1) {
            catIdx = -1
            renderCats()
            loadLibPage(1)
        }
        catRow.addView(all)
        cats.forEachIndexed { i, c ->
            catRow.addView(catChip(c.name, catIdx == i) {
                catIdx = i
                renderCats()
                loadLibPage(1)
            })
        }
    }

    private fun catChip(name: String, active: Boolean, onClick: () -> Unit): TextView = TextView(this).apply {
        text = name
        textSize = 12f
        gravity = Gravity.CENTER
        setPadding(dp(13), 0, dp(13), 0)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, dp(32),
        ).apply { marginEnd = dp(6) }
        setTextColor(ContextCompat.getColorStateList(this@BangumiActivity, R.color.pill_text))
        background = ContextCompat.getDrawable(this@BangumiActivity, R.drawable.pill_bg)
        isFocusable = true
        isClickable = true
        alpha = if (active) 1f else 0.7f
        setOnClickListener { onClick() }
    }

    private fun loadLibPage(page: Int) {
        val s = site ?: return
        if (libLoading) return
        libLoading = true
        libPage = page
        val my = page
        if (page == 1) {
            adapter.clear()
            empty.visibility = View.GONE
            hint.text = "载入中…"
        }
        libJob = lifecycleScope.launch {
            val cat = cats.getOrNull(catIdx)
            val r = try {
                if (cat == null) KazumiApi.categoryPage(s, "", page)
                else BgmCats.page(this@BangumiActivity, s, cat, page)
            } catch (e: Throwable) {
                libLoading = false
                // 切走被 cancel 的不算失败，别把「载入失败」写到日历上
                if (e is kotlinx.coroutines.CancellationException) return@launch
                if (isFinishing || isDestroyed || mode != modeLib) return@launch
                hint.text = "载入失败：${e.message}"
                if (page == 1) {
                    empty.text = "载入失败：${e.message}"
                    empty.visibility = View.VISIBLE
                }
                return@launch
            }
            if (isFinishing || isDestroyed || my != libPage || mode != modeLib) {
                libLoading = false
                return@launch
            }
            libLoading = false
            libPageCount = r.pageCount.coerceAtLeast(page)
            if (page == 1) {
                adapter.submit(r.videos)
                count.text = if (r.total > 0) "共 ${r.total} 部" else "${r.videos.size} 部"
                empty.text = if (r.videos.isEmpty()) KazumiApi.lastError.ifBlank { "这个分类没有内容" } else ""
                empty.visibility = if (r.videos.isEmpty()) View.VISIBLE else View.GONE
                hint.text = ""
            } else {
                adapter.append(r.videos)
                count.text = if (r.total > 0) "共 ${r.total} 部" else count.text
            }
            if (page == 1 && r.videos.isNotEmpty()) {
                grid.post { (grid.getChildAt(0))?.requestFocus() }
            }
        }
    }

    private fun loadMoreLib() {
        if (mode != modeLib || libLoading) return
        if (libPage >= libPageCount) return
        loadLibPage(libPage + 1)
    }

    private fun pickSite() {
        val list = BgmSites.all(this)
        if (list.isEmpty()) {
            AlertDialog.Builder(this)
                .setMessage("还没有番剧站：设置 → 番剧源，导入一条规则")
                .setPositiveButton("知道了", null)
                .show()
            return
        }
        val names = list.map { it.name }.toTypedArray()
        val checked = list.indexOfFirst { BgmSites.idOf(it) == BgmSites.idOf(site ?: list[0]) }
        AlertDialog.Builder(this)
            .setTitle("番剧站")
            .setSingleChoiceItems(names, checked) { d, which ->
                BgmSites.select(this, list[which])
                d.dismiss()
                reloadLib()
            }
            .show()
    }

    // ---------------- 点击 ----------------

    private fun onItemClick(v: Vod) {
        if (mode == modeLib) {
            openDetail(v, site ?: return)
            return
        }
        val bgm = bgmItems[v.id] ?: return
        pickAcross(bgm)
    }

    private fun openDetail(v: Vod, s: Site) {
        DetailActivity.open(this, ConfigRepository.cachedConfig(this), s, v)
    }

    /**
     * 日历点海报：按站序逐站搜，第一个命中就切站进详情。
     * 番剧的正确归属是番剧站——那里按番剧建条目，集数季数都对得上；不去采集站兜底。
     */
    private fun pickAcross(item: BangumiApi.BgmItem) {
        if (pickJob?.isActive == true) return
        val sites = BgmMatch.searchOrder(BgmSites.all(this), BgmSites.current(this))
        if (sites.isEmpty()) {
            AlertDialog.Builder(this)
                .setMessage("还没有番剧站：设置 → 番剧源，导入一条规则")
                .setPositiveButton("知道了", null)
                .show()
            return
        }
        pickJob = lifecycleScope.launch {
            var seasonMiss = false
            var failed = 0
            sites.forEachIndexed { i, s ->
                if (isFinishing || isDestroyed) return@launch
                hint.text = "找片 ${i + 1}/${sites.size} · ${s.name}"
                for (q in BgmMatch.queries(item.searchName)) {
                    val list = try {
                        KazumiApi.search(this@BangumiActivity, s, q)
                    } catch (e: Throwable) {
                        failed++
                        emptyList()
                    }
                    if (list.isEmpty()) continue
                    val hit = BgmMatch.bestMatch(list, item.name) ?: continue
                    if (!BgmMatch.seasonOk(item.name, hit.name)) {
                        seasonMiss = true
                        continue
                    }
                    // 命中站不是当前番剧站就切过去，下次点同一部、以及番剧库都对得上
                    if (BgmSites.idOf(s) != BgmSites.currentId(this@BangumiActivity)) {
                        runCatching { BgmSites.select(this@BangumiActivity, s) }
                    }
                    hint.text = "已找到：${s.name}"
                    openDetail(hit, s)
                    return@launch
                }
            }
            if (isFinishing || isDestroyed) return@launch
            hint.text = ""
            val msg = when {
                seasonMiss -> "找遍 ${sites.size} 个番剧站，只有别的季"
                failed > 0 && failed >= sites.size -> "找遍 ${sites.size} 个番剧站，全部搜索失败"
                else -> "找遍 ${sites.size} 个番剧站，没有《${item.name}》"
            }
            AlertDialog.Builder(this@BangumiActivity)
                .setMessage(msg)
                .setPositiveButton("知道了", null)
                .show()
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
