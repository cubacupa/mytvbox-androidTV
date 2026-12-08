package com.cubacupa.mytvbox.mobile

import android.app.AlertDialog
import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.cubacupa.mytvbox.BangumiApi
import com.cubacupa.mytvbox.BgmCats
import com.cubacupa.mytvbox.BgmMatch
import com.cubacupa.mytvbox.BgmSites
import com.cubacupa.mytvbox.ConfigRepository
import com.cubacupa.mytvbox.KazumiApi
import com.cubacupa.mytvbox.R
import com.cubacupa.mytvbox.Site
import com.cubacupa.mytvbox.SpiderEngine
import com.cubacupa.mytvbox.Vod
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 手机番剧 Tab：日历追番 + 番剧库。
 *
 * 番剧只走规则站（type=9），和点播是两条独立链路。日历点海报是「跨番剧站找片」，
 * 第一个命中就切站进详情；番剧库是当前番剧站的海报墙，带分类与上拉分页。
 */
internal class MobileBangumiView(private val activity: AppCompatActivity) :
    LinearLayout(activity), MobileTabLifecycle {

    private val ctx: Context get() = context

    private val modeCal = 0
    private val modeLib = 1
    private var mode = modeCal

    private var days: List<BangumiApi.BgmDay> = emptyList()
    private var weekday = BangumiApi.todayWeekday()
    private val bgmItems = HashMap<String, BangumiApi.BgmItem>()

    private var site: Site? = null
    private var cats: List<BgmCats.Cat> = emptyList()
    private var catIdx = -1
    private var libPage = 1
    private var libPageCount = 1
    private var libLoading = false
    private var siteSig = ""

    private var calJob: Job? = null
    private var libJob: Job? = null
    private var pickJob: Job? = null

    private val adapter = VodGridAdapter { onItemClick(it) }

    private lateinit var tabCal: TextView
    private lateinit var tabLib: TextView
    private lateinit var siteBtn: TextView
    private lateinit var dayRow: LinearLayout
    private lateinit var dayLabel: TextView
    private lateinit var catScroll: HorizontalScrollView
    private lateinit var catRow: LinearLayout
    private lateinit var statusView: TextView
    private lateinit var emptyView: TextView
    private lateinit var loadingBox: LinearLayout
    private lateinit var grid: RecyclerView

    init {
        orientation = VERTICAL
        setBackgroundColor(MUi.color(ctx, R.color.m_bg))
        buildUi()
        siteSig = signature()
        loadCalendar()
    }

    // ---------------- UI ----------------

    private fun buildUi() {
        val top = LinearLayout(ctx).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.dp(ctx, 52))
            setPadding(MUi.dp(ctx, 14), 0, MUi.dp(ctx, 10), 0)
            setBackgroundColor(MUi.color(ctx, R.color.m_surface))
        }
        top.addView(MUi.text(ctx, "番剧", 17f, R.color.m_text, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.WRAP).apply { marginEnd = MUi.dp(ctx, 10) }
        })

        tabCal = tab("日历", true) { selectMode(modeCal) }
        tabLib = tab("番剧库", false) { selectMode(modeLib) }
        top.addView(tabCal)
        top.addView(tabLib)

        top.addView(View(ctx).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) })
        siteBtn = MUi.text(ctx, "选站 ▾", 13f, R.color.m_accent).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.dp(ctx, 30))
            gravity = Gravity.CENTER
            setPadding(MUi.dp(ctx, 10), 0, MUi.dp(ctx, 10), 0)
            background = MUi.round(ctx, MUi.color(ctx, R.color.m_accent_soft), 15)
            isClickable = true
            setOnClickListener { pickSite() }
            visibility = View.GONE
        }
        top.addView(siteBtn)
        // 始终在最右：日历和番剧库两处都要能搜，位置也不跟着选站按钮跳
        val searchBtn = MUi.text(ctx, "搜索", 13f, R.color.m_on_accent).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.dp(ctx, 30)).apply {
                marginStart = MUi.dp(ctx, 8)
            }
            gravity = Gravity.CENTER
            setPadding(MUi.dp(ctx, 12), 0, MUi.dp(ctx, 12), 0)
            background = MUi.round(ctx, MUi.color(ctx, R.color.m_accent), 15)
            isClickable = true
            setOnClickListener { MobileSearchActivity.open(activity, bgm = true) }
        }
        top.addView(searchBtn)
        addView(top)

        // 日历：前一天 / 今天 / 后一天 / 刷新
        dayRow = LinearLayout(ctx).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP)
            setPadding(MUi.dp(ctx, 14), MUi.dp(ctx, 8), MUi.dp(ctx, 14), MUi.dp(ctx, 4))
        }
        dayRow.addView(dayBtn("◀") { shiftDay(-1) })
        dayLabel = MUi.text(ctx, "", 13f, R.color.m_text_2, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, MUi.dp(ctx, 32), 1f)
            gravity = Gravity.CENTER
        }
        dayRow.addView(dayLabel)
        dayRow.addView(dayBtn("▶") { shiftDay(1) })
        dayRow.addView(dayBtn("刷新") { loadCalendar(force = true) })
        addView(dayRow)

        // 番剧库：分类横滑
        catScroll = HorizontalScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP)
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            visibility = View.GONE
        }
        catRow = LinearLayout(ctx).apply {
            orientation = HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.WRAP)
            setPadding(MUi.dp(ctx, 12), MUi.dp(ctx, 8), MUi.dp(ctx, 12), MUi.dp(ctx, 4))
        }
        catScroll.addView(catRow)
        addView(catScroll)

        statusView = MUi.text(ctx, "", 12f, R.color.m_text_3).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP)
            setPadding(MUi.dp(ctx, 14), MUi.dp(ctx, 4), MUi.dp(ctx, 14), MUi.dp(ctx, 4))
            isSingleLine = true
        }
        addView(statusView)

        val wrap = FrameLayout(ctx).apply { layoutParams = LinearLayout.LayoutParams(MUi.MATCH, 0, 1f) }
        grid = RecyclerView(ctx).apply {
            layoutManager = GridLayoutManager(ctx, 2)
            adapter = this@MobileBangumiView.adapter
            clipToPadding = false
            setPadding(MUi.dp(ctx, 10), 0, MUi.dp(ctx, 10), MUi.dp(ctx, 16))
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                    if (dy <= 0) return
                    if (mode != modeLib) return
                    val lm = rv.layoutManager as GridLayoutManager
                    if (lm.findLastVisibleItemPosition() >= (rv.adapter?.itemCount ?: 0) - 4) loadMore()
                }
            })
        }
        wrap.addView(grid, FrameLayout.LayoutParams(MUi.MATCH, MUi.MATCH))
        emptyView = MUi.text(ctx, "", 14f, R.color.m_text_3).apply {
            layoutParams = FrameLayout.LayoutParams(MUi.WRAP, MUi.WRAP, Gravity.CENTER)
            gravity = Gravity.CENTER
            visibility = View.GONE
        }
        wrap.addView(emptyView)
        loadingBox = LinearLayout(ctx).apply {
            orientation = VERTICAL
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(MUi.WRAP, MUi.WRAP, Gravity.CENTER)
            visibility = View.GONE
        }
        loadingBox.addView(ProgressBar(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.dp(ctx, 36), MUi.dp(ctx, 36)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
        })
        loadingBox.addView(MUi.text(ctx, "载入中…", 13f, R.color.m_text_3).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.WRAP).apply { topMargin = MUi.dp(ctx, 8) }
            gravity = Gravity.CENTER_HORIZONTAL
        })
        wrap.addView(loadingBox)
        addView(wrap)
    }

    private fun tab(label: String, active: Boolean, onClick: () -> Unit): TextView =
        MUi.text(ctx, label, 14f, R.color.m_text_2).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.dp(ctx, 32)).apply {
                marginEnd = MUi.dp(ctx, 4)
            }
            gravity = Gravity.CENTER
            setPadding(MUi.dp(ctx, 10), 0, MUi.dp(ctx, 10), 0)
            isClickable = true
            setOnClickListener { onClick() }
            paint(active)
        }

    private fun TextView.paint(active: Boolean) {
        setTextColor(MUi.color(ctx, if (active) R.color.m_accent else R.color.m_text_3))
        paintFlags = if (active) paintFlags or android.graphics.Paint.FAKE_BOLD_TEXT_FLAG
        else paintFlags and android.graphics.Paint.FAKE_BOLD_TEXT_FLAG.inv()
    }

    private fun dayBtn(label: String, onClick: () -> Unit): TextView =
        MUi.text(ctx, label, 12f, R.color.m_text_2).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.dp(ctx, 32)).apply {
                marginStart = MUi.dp(ctx, 6)
            }
            gravity = Gravity.CENTER
            setPadding(MUi.dp(ctx, 12), 0, MUi.dp(ctx, 12), 0)
            background = MUi.round(ctx, MUi.color(ctx, R.color.m_surface), 16, MUi.color(ctx, R.color.m_line))
            isClickable = true
            setOnClickListener { onClick() }
        }

    private fun selectMode(m: Int) {
        if (mode == m) return
        mode = m
        tabCal.paint(m == modeCal)
        tabLib.paint(m == modeLib)
        dayRow.visibility = if (m == modeCal) View.VISIBLE else View.GONE
        siteBtn.visibility = if (m == modeCal) View.GONE else View.VISIBLE
        // 分类行属于番剧库；切回日历必须收掉，不然会一直挂在日期行下面
        if (m == modeCal) {
            catScroll.visibility = View.GONE
            // 还在跑的库请求要停掉，否则它回来会把日历的海报墙和状态行整个覆盖掉
            libJob?.cancel()
            libLoading = false
            loadingBox.visibility = View.GONE
        }
        if (m == modeCal) loadCalendar() else reloadLib()
    }

    // ---------------- 日历 ----------------

    private fun shiftDay(delta: Int) {
        weekday = ((weekday - 1 + delta + 7) % 7) + 1
        renderCalendar()
    }

    private fun loadCalendar(force: Boolean = false) {
        calJob?.cancel()
        adapter.submit(emptyList())
        emptyView.visibility = View.GONE
        statusView.text = "正在读取放送表…"
        calJob = activity.lifecycleScope.launch {
            val d = BangumiApi.week(activity, force)
            days = d
            if (d.isEmpty()) {
                statusView.text = "放送表没拿到，检查网络"
                emptyView.text = "放送表没拿到，检查网络后点「刷新」"
                emptyView.visibility = View.VISIBLE
                return@launch
            }
            renderCalendar()
        }
    }

    private fun renderCalendar() {
        if (days.isEmpty()) return
        val day = days.firstOrNull { it.weekday == weekday }
        val list = day?.items.orEmpty()
        val today = weekday == BangumiApi.todayWeekday()
        dayLabel.text = (if (today) "今天 · " else "") + BangumiApi.WEEK_CN[weekday - 1] + " · ${list.size} 部"
        bgmItems.clear()
        list.forEach { bgmItems["bgm:${it.id}"] = it }
        adapter.submit(list.map { it.toVod() })
        statusView.text = BangumiApi.ageText()
        emptyView.text = "这天没有放送"
        emptyView.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun BangumiApi.BgmItem.toVod(): Vod {
        val mark = buildString {
            if (score > 0) append("★" + String.format(java.util.Locale.CHINA, "%.1f", score))
            if (eps > 0) {
                if (isNotEmpty()) append(" · ")
                append("$eps 集")
            }
        }
        return Vod(id = "bgm:$id", name = name, pic = cover, remark = mark)
    }

    // ---------------- 番剧库 ----------------

    private fun reloadLib() {
        libJob?.cancel()
        site = BgmSites.current(activity)
        siteSig = signature()
        cats = site?.let { BgmCats.catsOf(it) } ?: emptyList()
        catIdx = -1
        libPage = 1
        libPageCount = 1
        siteBtn.text = (site?.name ?: "没有番剧站") + " ▾"
        renderCats()
        if (site == null) {
            adapter.submit(emptyList())
            statusView.text = ""
            emptyView.text = "还没有番剧站：「我的 → 设置 → 番剧源」导入一条规则"
            emptyView.visibility = View.VISIBLE
            return
        }
        loadPage(1)
    }

    private fun renderCats() {
        catRow.removeAllViews()
        catScroll.visibility = if (cats.isEmpty()) View.GONE else View.VISIBLE
        if (cats.isEmpty()) return
        catRow.addView(MUi.chip(ctx, "全部", catIdx == -1) {
            catIdx = -1
            renderCats()
            loadPage(1)
        })
        cats.forEachIndexed { i, c ->
            catRow.addView(MUi.chip(ctx, c.name, catIdx == i) {
                catIdx = i
                renderCats()
                loadPage(1)
            })
        }
    }

    private fun loadPage(page: Int) {
        val s = site ?: return
        if (libLoading) return
        libLoading = true
        libPage = page
        if (page == 1) {
            adapter.submit(emptyList())
            emptyView.visibility = View.GONE
            loadingBox.visibility = View.VISIBLE
            statusView.text = "载入中…"
        }
        libJob = activity.lifecycleScope.launch {
            val cat = cats.getOrNull(catIdx)
            val r = try {
                if (cat == null) KazumiApi.categoryPage(s, "", page)
                else BgmCats.page(activity, s, cat, page)
            } catch (e: Throwable) {
                libLoading = false
                // 切走时被 cancel 掉的不算失败，别把「载入失败」写到日历上
                if (e is kotlinx.coroutines.CancellationException || mode != modeLib) return@launch
                loadingBox.visibility = View.GONE
                statusView.text = "载入失败：${e.message}"
                if (page == 1) {
                    emptyView.text = "载入失败：${e.message}"
                    emptyView.visibility = View.VISIBLE
                }
                return@launch
            }
            libLoading = false
            if (page != libPage || mode != modeLib) return@launch
            loadingBox.visibility = View.GONE
            libPageCount = r.pageCount.coerceAtLeast(page)
            if (page == 1) {
                adapter.submit(r.videos)
                statusView.text = if (r.total > 0) "共 ${r.total} 部" else "${r.videos.size} 部 · 下滑继续加载"
                emptyView.text = if (r.videos.isEmpty()) {
                    KazumiApi.lastError.ifBlank { "这个分类没有内容" }
                } else ""
                emptyView.visibility = if (r.videos.isEmpty()) View.VISIBLE else View.GONE
            } else {
                adapter.append(r.videos)
            }
        }
    }

    private fun loadMore() {
        if (libLoading) return
        if (libPage >= libPageCount) return
        loadPage(libPage + 1)
    }

    private fun pickSite() {
        val list = BgmSites.all(activity)
        if (list.isEmpty()) {
            AlertDialog.Builder(activity)
                .setMessage("还没有番剧站：「我的 → 设置 → 番剧源」导入一条规则")
                .setPositiveButton("知道了", null)
                .show()
            return
        }
        val cur = BgmSites.idOf(site ?: list[0])
        val checked = list.indexOfFirst { BgmSites.idOf(it) == cur }
        AlertDialog.Builder(activity)
            .setTitle("番剧站")
            .setSingleChoiceItems(list.map { it.name }.toTypedArray(), checked) { d, which ->
                BgmSites.select(activity, list[which])
                d.dismiss()
                reloadLib()
            }
            .show()
    }

    // ---------------- 点击 ----------------

    private fun onItemClick(v: Vod) {
        if (mode == modeLib) {
            val s = site ?: return
            MobileDetailActivity.open(activity, s, v, ConfigRepository.cachedConfig(activity))
            return
        }
        val bgm = bgmItems[v.id] ?: return
        pickAcross(bgm)
    }

    /** 跨番剧站找片：当前站 → API 规则站 → 网页 XPath 站，命中就切站进详情 */
    private fun pickAcross(item: BangumiApi.BgmItem) {
        if (pickJob?.isActive == true) return
        val sites = BgmMatch.searchOrder(BgmSites.all(activity), BgmSites.current(activity))
        if (sites.isEmpty()) {
            AlertDialog.Builder(activity)
                .setMessage("还没有番剧站：「我的 → 设置 → 番剧源」导入一条规则")
                .setPositiveButton("知道了", null)
                .show()
            return
        }
        pickJob = activity.lifecycleScope.launch {
            var seasonMiss = false
            var failed = 0
            sites.forEachIndexed { i, s ->
                statusView.text = "找片 ${i + 1}/${sites.size} · ${s.name}"
                for (q in BgmMatch.queries(item.searchName)) {
                    val list = try {
                        KazumiApi.search(activity, s, q)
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
                    if (BgmSites.idOf(s) != BgmSites.currentId(activity)) {
                        runCatching { BgmSites.select(activity, s) }
                    }
                    statusView.text = "已找到：${s.name}"
                    MobileDetailActivity.open(
                        activity, s, hit, ConfigRepository.cachedConfig(activity),
                    )
                    return@launch
                }
            }
            statusView.text = ""
            val msg = when {
                seasonMiss -> "找遍 ${sites.size} 个番剧站，只有别的季"
                failed >= sites.size -> "找遍 ${sites.size} 个番剧站，全部搜索失败"
                else -> "找遍 ${sites.size} 个番剧站，没有《${item.name}》"
            }
            AlertDialog.Builder(activity)
                .setMessage(msg)
                .setPositiveButton("知道了", null)
                .show()
        }
    }

    // ---------------- Tab 生命周期 ----------------

    private fun signature(): String =
        BgmSites.all(activity).joinToString(",") { BgmSites.idOf(it) + "/" + it.name } +
            "|" + BgmSites.currentId(activity)

    override fun onShow() {
        val now = signature()
        if (siteSig.isEmpty()) {
            siteSig = now
            return
        }
        if (now != siteSig) {
            siteSig = now
            if (mode == modeCal) loadCalendar() else reloadLib()
        }
    }
}
