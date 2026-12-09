package com.cubacupa.mytvbox.mobile

import android.content.Context
import android.graphics.Color
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.cubacupa.mytvbox.Category
import com.cubacupa.mytvbox.ConfigRepository
import com.cubacupa.mytvbox.DoubanStore
import com.cubacupa.mytvbox.FilterGroup
import com.cubacupa.mytvbox.R
import com.cubacupa.mytvbox.Site
import com.cubacupa.mytvbox.SpiderEngine
import com.cubacupa.mytvbox.Trace
import com.cubacupa.mytvbox.Vod
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/** 点播 Tab：竖屏信息架构——站点/搜索 + 分类横滑 + 2 列海报 + 上拉分页 */
internal class MobileVodView(private val activity: AppCompatActivity) :
    LinearLayout(activity), MobileTabLifecycle {

    private val ctx: Context get() = context
    private val repo = MobileRepo(activity)
    private var seq = 0
    private var fetchSeq = 0
    private var job: Job? = null
    private var cats: List<Category> = emptyList()
    /** 首页推荐位：分类全空时拿来兜底，别给用户一块空屏 */
    private var homeVideos: List<Vod> = emptyList()
    /** 已确认为空的分类：下次直接走兜底，不再干等十几秒 */
    private val emptyCats = mutableSetOf<String>()
    /** 分类返回空时重拉同一分类的间隔；重拉本身未必有用，超过这点等待就该换招 */
    private val retryDelays = longArrayOf(1_200L, 2_000L)
    /** 单次分类请求磨到这个耗时还是空，就判定为源站没响应（插件内部超时 8~10 秒） */
    private val slowEmptyMs = 8_000L
    /**
     * 首屏第一个分类拿到空白时，自动重跑一次首页。
     * 实测：重启后第一次 home 刚回来时分类接口返回空，用户手点一次站点（等于重跑 home）立刻正常。
     */
    private var homeReloaded = false
    private var currentCat: Category? = null
    /** 当前选中的一级分类（null = 该站没有二级分类） */
    private var currentTop: Category? = null
    private var filters: Map<String, List<FilterGroup>> = emptyMap()
    private val filterValues = mutableMapOf<String, String>()
    private var page = 1
    private var pageCount = 1
    /** 插件不给总页数：翻页只能靠「翻到空页」判断结束 */
    private var openEnded = false
    private var exhausted = false
    private var loading = false
    private val items = mutableListOf<Vod>()
    private val adapter = VodGridAdapter { openDetail(it) }
    private var firstLoad = true
    /** 设置页改过站点清单（删除/收录）就靠它发现，切回点播页重载 */
    private var siteSig = ""

    private lateinit var siteBtn: TextView
    private lateinit var topScroll: HorizontalScrollView
    private lateinit var topRow: LinearLayout
    private lateinit var categoryRow: LinearLayout
    private lateinit var filterBtn: TextView
    private lateinit var statusView: TextView
    private lateinit var emptyView: TextView
    private lateinit var grid: RecyclerView
    private lateinit var spinner: ProgressBar
    private lateinit var loadingBox: LinearLayout

    /** 豆瓣评分异步补全后刷新卡片角标 */
    private var badgeJob: Runnable? = null
    private val doubanListener: () -> Unit = {
        // 豆瓣是一条一条补回来的，每条都刷就是连着闪好几次；攒 250ms 一次，只刷一次角标
        if (badgeJob == null) {
            val r = Runnable {
                badgeJob = null
                adapter.refreshDouban()
            }
            badgeJob = r
            postDelayed(r, 250)
        }
    }

    init {
        orientation = VERTICAL
        setBackgroundColor(MUi.color(ctx, R.color.m_bg))
        buildUi()
        repo.onState = { s -> statusView.text = s }
        repo.onReady = { renderSites(); loadHome(); siteSig = siteSignature() }
        DoubanStore.addListener(doubanListener)
        repo.load()
    }

    override fun onDetachedFromWindow() {
        badgeJob?.let { removeCallbacks(it) }
        badgeJob = null
        DoubanStore.removeListener(doubanListener)
        super.onDetachedFromWindow()
    }

    private fun buildUi() {
        // 顶部工具行
        val top = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.dp(ctx, 56))
            setPadding(MUi.dp(ctx, 14), 0, MUi.dp(ctx, 14), 0)
            setBackgroundColor(MUi.color(ctx, R.color.m_surface))
        }
        siteBtn = MUi.text(ctx, "选择站点", 15f, R.color.m_text, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, MUi.MATCH, 1f)
            gravity = Gravity.START or Gravity.CENTER_VERTICAL
            isSingleLine = true
            isClickable = true
            setOnClickListener { showSitePicker() }
        }
        top.addView(siteBtn)
        val search = MUi.text(ctx, "搜索", 14f, R.color.m_text_2).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.dp(ctx, 36))
            gravity = Gravity.CENTER
            setPadding(MUi.dp(ctx, 12), 0, MUi.dp(ctx, 12), 0)
            background = MUi.round(ctx, MUi.color(ctx, R.color.m_surface_2), 18)
            isClickable = true
            setOnClickListener { MobileSearchActivity.open(activity, repo.current?.key.orEmpty()) }
        }
        top.addView(search)
        addView(top)

        // 一级分类横滑（只有存在二级分类的站才显示）
        topScroll = HorizontalScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP)
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setBackgroundColor(MUi.color(ctx, R.color.m_surface))
            visibility = View.GONE
        }
        topRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.WRAP)
            setPadding(MUi.dp(ctx, 12), MUi.dp(ctx, 8), MUi.dp(ctx, 12), 0)
        }
        topScroll.addView(topRow)
        addView(topScroll)

        // 分类横滑
        val catScroll = HorizontalScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP)
            isHorizontalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            setBackgroundColor(MUi.color(ctx, R.color.m_surface))
        }
        categoryRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.WRAP)
            setPadding(MUi.dp(ctx, 12), MUi.dp(ctx, 8), MUi.dp(ctx, 12), MUi.dp(ctx, 8))
        }
        catScroll.addView(categoryRow)
        addView(catScroll)

        // 筛选 + 状态
        val bar = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP)
            setPadding(MUi.dp(ctx, 14), MUi.dp(ctx, 6), MUi.dp(ctx, 14), MUi.dp(ctx, 6))
        }
        filterBtn = MUi.text(ctx, "筛选", 13f, R.color.m_text_2).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.dp(ctx, 32))
            gravity = Gravity.CENTER
            setPadding(MUi.dp(ctx, 12), 0, MUi.dp(ctx, 12), 0)
            background = MUi.round(ctx, MUi.color(ctx, R.color.m_surface), 16, MUi.color(ctx, R.color.m_line))
            isClickable = true
            setOnClickListener { showFilterSheet() }
        }
        bar.addView(filterBtn)
        statusView = MUi.text(ctx, "", 12f, R.color.m_text_3).apply {
            layoutParams = LinearLayout.LayoutParams(0, MUi.WRAP, 1f).apply { marginStart = MUi.dp(ctx, 10) }
            gravity = Gravity.END
            isSingleLine = true
        }
        bar.addView(statusView)
        addView(bar)

        // 网格 + 空态
        val wrap = FrameLayout(ctx).apply { layoutParams = LinearLayout.LayoutParams(MUi.MATCH, 0, 1f) }
        grid = RecyclerView(ctx).apply {
            layoutManager = GridLayoutManager(ctx, 2)
            adapter = this@MobileVodView.adapter
            clipToPadding = false
            setPadding(MUi.dp(ctx, 10), 0, MUi.dp(ctx, 10), MUi.dp(ctx, 16))
            // 豆瓣评分一批批补回来会多次局部刷新。默认动画会给每个卡片做「旧图淡出 + 新图淡入」，
            // 整屏叠在一起看就是海报墙在闪；关掉变更动画，只走普通重绑。
            (itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false
            addOnScrollListener(object : RecyclerView.OnScrollListener() {
                override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                    if (dy <= 0) return
                    val lm = rv.layoutManager as GridLayoutManager
                    if (lm.findLastVisibleItemPosition() >= (rv.adapter?.itemCount ?: 0) - 4) loadMore()
                }
            })
        }
        wrap.addView(grid, FrameLayout.LayoutParams(MUi.MATCH, MUi.MATCH))
        emptyView = MUi.text(ctx, "这个分类没有内容，换个分类或去搜索", 14f, R.color.m_text_3).apply {
            layoutParams = FrameLayout.LayoutParams(MUi.WRAP, MUi.WRAP, Gravity.CENTER)
            visibility = View.GONE
        }
        wrap.addView(emptyView)
        // 载入中：转圈 + 文案一起居中。切站点/切分类时先把它显示出来，
        // 别让用户对着上一站的旧海报猜「到底点没点上」
        loadingBox = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(MUi.WRAP, MUi.WRAP, Gravity.CENTER)
            visibility = View.GONE
        }
        spinner = ProgressBar(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.dp(ctx, 36), MUi.dp(ctx, 36)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
        }
        loadingBox.addView(spinner)
        loadingBox.addView(MUi.text(ctx, "载入中…", 13f, R.color.m_text_3).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.WRAP).apply { topMargin = MUi.dp(ctx, 8) }
            gravity = Gravity.CENTER_HORIZONTAL
        })
        wrap.addView(loadingBox)
        addView(wrap)
    }

    private fun siteSignature(): String =
        ConfigRepository.getConfigUrl(activity) + "|" +
            ConfigRepository.cachedConfig(activity)?.sites?.joinToString(",") { it.key + "/" + it.name }.orEmpty()

    override fun onShow() {
        // 设置页可能刚删/收过站点：接口地址或站点清单变了就整页重载
        val now = siteSignature()
        // 首轮加载还没落地（siteSig 还是空的），别在这里再排一次重复加载
        if (siteSig.isEmpty()) return
        if (now != siteSig) {
            siteSig = now
            repo.load()
            return
        }
        if (cats.isNotEmpty()) renderCats()
    }

    private fun renderSites() {
        siteBtn.text = (repo.current?.name ?: "选择站点") + "  ▾"
    }

    private fun showSitePicker() {
        if (repo.sites.isEmpty()) {
            Toast.makeText(ctx, "还没有站点，去「我的 → 设置」添加接口", Toast.LENGTH_SHORT).show()
            return
        }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(MUi.dp(ctx, 18), MUi.dp(ctx, 18), MUi.dp(ctx, 18), MUi.dp(ctx, 10))
        }
        val head = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        head.addView(MUi.text(ctx, "切换站点", 17f, R.color.m_text, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, MUi.WRAP, 1f)
        })
        head.addView(MUi.text(ctx, "${repo.sites.size} 个", 12f, R.color.m_text_3))
        box.addView(head)
        box.addView(MUi.text(ctx, "选中的站点会记住，下次打开直接进", 12f, R.color.m_text_3).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.WRAP).apply { topMargin = MUi.dp(ctx, 4) }
        })

        val list = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        repo.sites.forEach { s ->
            val active = s.key == repo.current?.key
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.dp(ctx, 56)).apply {
                    topMargin = MUi.dp(ctx, 10)
                }
                setPadding(MUi.dp(ctx, 14), 0, MUi.dp(ctx, 14), 0)
                background = MUi.ripple(
                    ctx,
                    MUi.round(
                        ctx,
                        MUi.color(ctx, if (active) R.color.m_accent_soft else R.color.m_surface_2),
                        12,
                        MUi.color(ctx, if (active) R.color.m_accent else R.color.m_line),
                    ),
                )
                isClickable = true
            }
            row.addView(MUi.text(ctx, s.name, 15f,
                if (active) R.color.m_accent else R.color.m_text,
                bold = active).apply {
                layoutParams = LinearLayout.LayoutParams(0, MUi.WRAP, 1f)
                isSingleLine = true
            })
            if (active) {
                row.addView(MUi.text(ctx, "✓", 16f, R.color.m_accent, bold = true))
            }
            row.setOnClickListener {
                dismissSheet()
                if (!active) {
                    repo.select(s)
                    renderSites()
                    loadHome()
                }
            }
            list.addView(row)
        }
        val scroll = android.widget.ScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply { topMargin = MUi.dp(ctx, 4) }
            isVerticalScrollBarEnabled = false
        }
        scroll.addView(list)
        box.addView(scroll)

        showSheet(box)
    }

    private fun showFilterSheet() {
        val groups = currentCat?.let { filters[it.id] }.orEmpty()
        if (groups.isEmpty()) {
            Toast.makeText(ctx, "这个站点没有筛选项", Toast.LENGTH_SHORT).show()
            return
        }
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(MUi.dp(ctx, 18), MUi.dp(ctx, 16), MUi.dp(ctx, 18), MUi.dp(ctx, 18))
        }
        box.addView(MUi.text(ctx, "筛选", 16f, R.color.m_text, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.WRAP).apply { bottomMargin = MUi.dp(ctx, 10) }
        })
        for (g in groups) {
            box.addView(MUi.text(ctx, g.name, 13f, R.color.m_text_2).apply {
                layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.WRAP).apply { topMargin = MUi.dp(ctx, 8) }
            })
            val flow = com.cubacupa.mytvbox.ChipFlowLayout(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP)
            }
            val chips = mutableListOf<TextView>()
            val chosen = filterValues[g.key]
            g.options.forEachIndexed { idx, op ->
                // 没选过时选中第一个（一般就是「全部」）；它的值可能是分类 id 而非空串
                val selected = if (chosen == null) idx == 0 else chosen == op.value
                val chip = MUi.chip(ctx, op.name.ifBlank { "全部" }, selected) { view ->
                    chips.forEach { MUi.chipState(it, false) }
                    (view as? TextView)?.let { MUi.chipState(it, true) }
                    if (op.value.isBlank()) filterValues.remove(g.key)
                    else filterValues[g.key] = op.value
                    updateFilterBtn()
                    dismissSheet()
                    currentCat?.let { loadCategory(it) }
                }
                chips += chip
                flow.addView(chip)
            }
            box.addView(flow)
        }
        showSheet(box)
    }

    /** 弹层统一入口；关层用 dismissSheet()，连遮罩一起移除，不留半透明残影 */
    private var sheetDismiss: (() -> Unit)? = null

    private fun showSheet(content: View) {
        val sheet = MUi.bottomSheet(ctx, content)
        sheetDismiss = {
            (sheet.parent as? ViewGroup)?.removeView(sheet)
            sheetDismiss = null
            Unit
        }
        // 遮罩点击统一走 dismissSheet，避免 sheetDismiss 留着已移除的旧引用
        (sheet.getChildAt(0) as? View)?.setOnClickListener { dismissSheet() }
        (rootView as? ViewGroup)?.addView(sheet, FrameLayout.LayoutParams(MUi.MATCH, MUi.MATCH))
    }

    private fun dismissSheet() {
        sheetDismiss?.invoke()
    }

    private fun updateFilterBtn() {
        val active = filterValues.count { it.value.isNotBlank() }
        filterBtn.text = if (active > 0) "筛选 · $active" else "筛选"
        filterBtn.setTextColor(MUi.color(ctx, if (active > 0) R.color.m_accent else R.color.m_text_2))
    }

    private fun loadHome() {
        val site = repo.current ?: run {
            emptyView.text = "还没有可用站点，去「我的 → 设置」添加接口"
            emptyView.visibility = View.VISIBLE
            loadingBox.visibility = View.GONE
            return
        }
        val my = ++seq
        // 先清场：上一站的分类、海报、筛选全部撤掉，只留「载入中」。
        // 原来是等结果回来才清，看着像没反应；失败时错误文案还会压在旧海报上。
        cats = emptyList()
        homeVideos = emptyList()
        emptyCats.clear()
        currentCat = null
        currentTop = null
        filterValues.clear()
        updateFilterBtn()
        topScroll.visibility = View.GONE
        topRow.removeAllViews()
        categoryRow.removeAllViews()
        clearForLoading()
        statusView.text = "【${site.name}】载入中…"
        var handedOff = false
        activity.lifecycleScope.launch {
            try {
                val r = repo.home(site)
                if (my != seq) return@launch
                DoubanStore.warm(r.videos)
                filters = r.filters
                filterValues.clear()
                updateFilterBtn()
                cats = r.categories
                homeVideos = r.videos
                currentCat = null
                currentTop = null
                val first = renderCats()
                if (first != null) {
                    // 转给分类请求接手，转圈由它关，这里别抢着关
                    handedOff = true
                    loadCategory(first, fromHome = true)
                } else {
                    setItems(r.videos)
                    statusView.text = "【${site.name}】首页 ${r.videos.size} 部"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (my != seq) return@launch
                statusView.text = "首页失败：${e.message}"
                setItems(emptyList())
                emptyView.text = "首页加载失败：${e.message}"
                emptyView.visibility = View.VISIBLE
            } finally {
                if (my == seq && !handedOff) loadingBox.visibility = View.GONE
            }
        }
    }

    /**
     * 分类栏：有二级分类的站（醉影4K / 光速）一级单独一行，二级按当前一级显示；
     * 没有二级的站还是单行。返回当前行的第一个分类，加载时优先用它而不是 cats[0]
     * ——站点第一个分类常是「电影」这种空容器，点进去 0 条。
     */
    private fun renderCats(): Category? {
        categoryRow.removeAllViews()
        topRow.removeAllViews()
        val tops = cats.filter { it.parentId.isBlank() }
        val subs = cats.filter { it.parentId.isNotBlank() }
        var first: Category? = null

        if (tops.isNotEmpty() && subs.isNotEmpty()) {
            topScroll.visibility = View.VISIBLE
            currentTop = tops.firstOrNull { it.id == currentTop?.id } ?: tops.first()
            for (t in tops) {
                val v = MUi.chip(ctx, t.name, t.id == currentTop?.id) { pickTop(t) }
                topRow.addView(v)
            }
            for (c in subs.filter { it.parentId == currentTop?.id }) {
                val v = MUi.chip(ctx, c.name, c.id == currentCat?.id) { loadCategory(c) }
                categoryRow.addView(v)
                if (first == null) first = c
            }
        } else {
            topScroll.visibility = View.GONE
            currentTop = null
            for (c in cats) {
                val v = MUi.chip(ctx, c.name, c.id == currentCat?.id) { loadCategory(c) }
                categoryRow.addView(v)
                if (first == null) first = c
            }
        }
        return first
    }

    /** 点一级分类：切到它下面的二级，加载第一个二级 */
    private fun pickTop(top: Category) {
        if (top.id == currentTop?.id) return
        currentTop = top
        currentCat = null
        filterValues.clear()
        updateFilterBtn()
        val first = renderCats()
        if (first != null) loadCategory(first)
    }

    /** 分类身份：同一站、同一分类、同一组筛选才复用「已确认为空」的判断 */
    private fun catKey(site: Site, c: Category): String =
        site.key + "|" + c.id + "|" +
            filterValues.toSortedMap().entries.joinToString(",") { "${it.key}=${it.value}" }

    private fun loadCategory(cat: Category, fromHome: Boolean = false) {
        val site = repo.current ?: return
        currentCat = cat
        renderCats()
        val my = ++fetchSeq
        page = 1
        pageCount = 1
        openEnded = false
        exhausted = false
        loading = true
        clearForLoading()
        statusView.text = "【${site.name} / ${cat.name}】载入中…"
        job?.cancel()
        job = activity.lifecycleScope.launch {
            try {
                val key = catKey(site, cat)
                val t0 = System.currentTimeMillis()
                var r = repo.category(site, cat.id, 1, filterValues.toMap())
                val cost0 = System.currentTimeMillis() - t0
                Trace.i("cat", "${site.key} ${cat.id}/${cat.name} ${cost0}ms n=${r.videos.size} total=${r.total} msg=${r.msg}")
                // 「慢空」：一次就磨掉 8 秒还返回 0 条，说明源站根本没响应。
                // 这时候再重试、垫分类、重跑首页，只是把等待叠到一分钟，一次就收。
                val slowEmpty = r.videos.isEmpty() && cost0 >= slowEmptyMs
                if (slowEmpty) emptyCats += key
                // 首次空结果可能只是站点状态没就绪；重拉一两次，仍空就该换招，别让用户干等
                var tries = 0
                while (!slowEmpty && r.videos.isEmpty() && key !in emptyCats && tries < retryDelays.size) {
                    statusView.text = "【${cat.name}】载入中… 第 ${tries + 2} 次尝试"
                    delay(retryDelays[tries])
                    if (my != fetchSeq) return@launch
                    val t1 = System.currentTimeMillis()
                    r = repo.category(site, cat.id, 1, filterValues.toMap())
                    Trace.i("cat", "${site.key} ${cat.id}/${cat.name} retry ${System.currentTimeMillis() - t1}ms n=${r.videos.size}")
                    tries++
                }
                if (my != fetchSeq) return@launch
                // 现象：首分类连续为空，但先点别的分类（成功一次）再切回来就有了。
                // 站点要「成功过一次其它分类」之后才给数据，这里照这个顺序垫一次再回头拉。
                if (r.videos.isEmpty() && !slowEmpty) {
                    val pad = cats.firstOrNull { it.id != cat.id }
                    if (pad != null) {
                        runCatching { repo.category(site, pad.id, 1, filterValues.toMap()) }
                        if (my != fetchSeq) return@launch
                        Trace.i("cat", "首分类空，先拉 ${pad.id}/${pad.name} 垫一次，再回头拉 ${cat.id}/${cat.name}")
                        r = repo.category(site, cat.id, 1, filterValues.toMap())
                    }
                }
                if (r.videos.isEmpty()) emptyCats += key
                // 首屏第一次就没内容：重跑一次首页（等价于用户手点一次站点），比反复重拉同一分类有效
                if (r.videos.isEmpty() && fromHome && !homeReloaded && !slowEmpty) {
                    homeReloaded = true
                    Trace.i("cat", "首屏分类全空（${cat.id}/${cat.name}），重跑一次首页")
                    loadHome()
                    return@launch
                }
                // 分类真空、但首页有推荐位：先铺推荐，别留一块空屏
                val home = homeVideos
                val useHome = r.videos.isEmpty() && home.isNotEmpty()
                val shown = if (useHome) home else r.videos
                DoubanStore.warm(shown)
                setItems(shown)
                page = if (useHome) 1 else r.page.coerceAtLeast(1)
                pageCount = if (useHome) 1 else r.pageCount.coerceAtLeast(page)
                openEnded = !useHome && r.openEnded
                statusView.text = when {
                    slowEmpty -> "【${cat.name}】站点没有响应，稍后再试"
                    useHome -> "【${cat.name}】暂无内容，先看首页推荐"
                    r.videos.isEmpty() -> "【${cat.name}】${r.msg.ifBlank { "这个分类没有内容" }}"
                    r.total > 0 -> "【${cat.name}】共 ${r.total} 部"
                    // 网盘站不给总数，只有每页固定条数，别把一页的数量说成总数
                    else -> "【${cat.name}】已加载 ${r.videos.size} 部 · 下滑继续加载"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (my != fetchSeq) return@launch
                statusView.text = "分类失败：${e.message}"
            } finally {
                if (my == fetchSeq) {
                    loading = false
                    loadingBox.visibility = View.GONE
                }
            }
        }
    }

    private fun loadMore() {
        val site = repo.current ?: return
        val cat = currentCat ?: return
        if (loading || exhausted || (!openEnded && page >= pageCount)) return
        val my = ++fetchSeq
        val next = page + 1
        loading = true
        // 翻页是追加，不清海报也不盖遮罩，只靠状态行说一句
        statusView.text = "加载第 $next 页…"
        job = activity.lifecycleScope.launch {
            try {
                val r = repo.category(site, cat.id, next, filterValues.toMap())
                if (my != fetchSeq) return@launch
                if (r.videos.isEmpty()) {
                    // 网页列表翻到底：记住别再请求，标题也别再挂着「下滑继续」
                    exhausted = true
                    pageCount = page
                    statusView.text = "已加载 ${items.size} 部 · 没有更多了"
                    return@launch
                }
                DoubanStore.warm(r.videos)
                // 追加而不是整表重刷：翻页时不能把已经显示的整墙海报重新绑一遍
                items += r.videos
                adapter.append(r.videos)
                page = next
                if (r.openEnded) openEnded = true else pageCount = r.pageCount.coerceAtLeast(page)
                statusView.text = if (openEnded) {
                    "已加载 ${items.size} 部 · 第 $page 页"
                } else {
                    "已加载 ${items.size} 部 · 第 $page/$pageCount 页"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (my != fetchSeq) return@launch
                statusView.text = "翻页失败：${e.message}"
            } finally {
                if (my == fetchSeq) loading = false
            }
        }
    }

    private fun setItems(list: List<Vod>, showEmpty: Boolean = true) {
        items.clear()
        items += list
        adapter.submit(list)
        if (showEmpty) {
            emptyView.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
            if (items.isEmpty()) emptyView.text = "这个分类没有内容，换个分类或去搜索"
        } else {
            // 主动清场（切站点/切分类）时不要弹「没有内容」，那是结果出来后才该说的话
            emptyView.visibility = View.GONE
        }
    }

    /** 切站点 / 切分类：先清海报和分类，直接把「载入中」摆出来 */
    private fun clearForLoading() {
        emptyView.visibility = View.GONE
        setItems(emptyList(), showEmpty = false)
        loadingBox.visibility = View.VISIBLE
    }

    private fun openDetail(v: Vod) {
        MobileDetailActivity.open(activity, repo.current ?: return, v, repo.config)
    }

    fun dispose() {
        seq++
        fetchSeq++
        job?.cancel()
        repo.dispose()
    }
}


/** 2 列海报适配器 */
internal class VodGridAdapter(private val onClick: (Vod) -> Unit) : RecyclerView.Adapter<VodGridAdapter.VH>() {
    private val items = mutableListOf<Vod>()
    fun submit(list: List<Vod>) { items.clear(); items += list; notifyDataSetChanged() }

    /** 翻页追加：不动已显示的项，避免整屏重绑 */
    fun append(list: List<Vod>) {
        if (list.isEmpty()) return
        val start = items.size
        items += list
        notifyItemRangeInserted(start, list.size)
    }
    /**
     * 豆瓣评分/海报补全后刷新角标。
     *
     * 必须带 payload：不带 payload 的 notifyItemRangeChanged 会被 RecyclerView 当成「内容变更」，
     * 走 DefaultItemAnimator 的淡出淡入，并把每一格重新绑成新的 ViewHolder——海报被清空重下，
     * 一屏叠起来就是海报墙连续闪好几次。带 payload 后只做轻量更新，图片一个都不动。
     */
    fun refreshDouban() = notifyItemRangeChanged(0, items.size, PAYLOAD_BADGE)

    /** ImageView 上当前挂着的地址：豆瓣补全反复触发重绑时，地址没变就不重新 load */
    class VH(
        val view: LinearLayout,
        val poster: ImageView,
        val name: TextView,
        val remark: TextView,
        val scoreBadge: TextView,
        var boundUrl: String = "",
    ) : RecyclerView.ViewHolder(view)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val ctx = parent.context
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = RecyclerView.LayoutParams(MUi.MATCH, MUi.WRAP).apply {
                setMargins(MUi.dp(ctx, 4), MUi.dp(ctx, 6), MUi.dp(ctx, 4), MUi.dp(ctx, 6))
            }
            background = MUi.ripple(ctx, MUi.round(ctx, MUi.color(ctx, R.color.m_surface), 10))
            setPadding(MUi.dp(ctx, 6), MUi.dp(ctx, 6), MUi.dp(ctx, 6), MUi.dp(ctx, 8))
            isClickable = true
        }
        // FrameLayout 包海报，右上角叠豆瓣分角标
        val posterBox = FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.dp(ctx, 122))
        }
        val poster = ImageView(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(MUi.MATCH, MUi.MATCH)
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = android.graphics.drawable.ColorDrawable(MUi.color(ctx, R.color.m_surface_2))
        }
        posterBox.addView(poster)
        val scoreBadge = TextView(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(MUi.WRAP, MUi.WRAP, Gravity.TOP or Gravity.END).apply {
                rightMargin = MUi.dp(ctx, 6)
                topMargin = MUi.dp(ctx, 6)
            }
            textSize = 12f
            setTextColor(MUi.color(ctx, R.color.m_on_accent))
            background = MUi.round(ctx, MUi.color(ctx, R.color.m_accent), 6)
            setPadding(MUi.dp(ctx, 6), MUi.dp(ctx, 2), MUi.dp(ctx, 6), MUi.dp(ctx, 2))
            visibility = View.GONE
        }
        posterBox.addView(scoreBadge)
        card.addView(posterBox)
        val name = MUi.text(ctx, "", 13f, R.color.m_text).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply { topMargin = MUi.dp(ctx, 6) }
            maxLines = 1
        }
        card.addView(name)
        val remark = MUi.text(ctx, "", 11f, R.color.m_text_3).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply { topMargin = MUi.dp(ctx, 2) }
            maxLines = 1
        }
        card.addView(remark)
        return VH(card, poster, name, remark, scoreBadge, "")
    }

    /** 带 payload 的局部刷新：只换角标；海报本来没有、这次补到了才补一张 */
    override fun onBindViewHolder(holder: VH, position: Int, payloads: MutableList<Any>) {
        if (payloads.isEmpty()) {
            onBindViewHolder(holder, position)
            return
        }
        val v = items[position]
        bindBadge(holder, v)
        bindPoster(holder, v)
    }

    private fun bindBadge(holder: VH, v: Vod) {
        val score = DoubanStore.scoreOf(v)
        if (score.isBlank()) {
            holder.scoreBadge.visibility = View.GONE
        } else {
            holder.scoreBadge.text = score
            holder.scoreBadge.visibility = View.VISIBLE
        }
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val v = items[position]
        holder.name.text = v.name
        bindBadge(holder, v)
        holder.remark.text = v.remark.ifBlank { v.year }
        holder.remark.setTextColor(MUi.color(holder.view.context, R.color.m_text_3))
        bindPoster(holder, v)
        holder.view.setOnClickListener { onClick(v) }
    }

    /**
     * 海报只在地址真变了才重新 load。Coil 每次新请求都会先把 ImageView 清空，
     * 同一张图重复 load 就是「黑一下再出来」，一屏叠起来就是闪。
     */
    private fun bindPoster(holder: VH, v: Vod) {
        val raw = v.pic.ifBlank { DoubanStore.coverOf(v) }
        val net = com.cubacupa.mytvbox.NetUrl.parse(raw)
        if (net.url != holder.boundUrl) {
            holder.boundUrl = net.url
            if (net.url.isBlank()) holder.poster.setImageDrawable(null)
            else holder.poster.load(net.url) {
                crossfade(false)
                val hb = okhttp3.Headers.Builder()
                DoubanStore.headersFor(net.url).forEach { (k, value) -> hb.set(k, value) }
                net.headers.forEach { (k, value) -> hb.set(k, value) }
                val h = hb.build()
                if (h.size > 0) headers(h)
            }
        }
    }

    override fun getItemCount() = items.size

    private companion object {
        /** 局部刷新标记：只要角标，不重绑海报 */
        val PAYLOAD_BADGE = Any()
    }
}
