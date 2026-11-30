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
import com.cubacupa.mytvbox.Vod
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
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

    /** 豆瓣评分异步补全后刷新卡片角标 */
    private val doubanListener: () -> Unit = { adapter.refreshDouban() }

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
        spinner = ProgressBar(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(MUi.dp(ctx, 36), MUi.dp(ctx, 36), Gravity.CENTER or Gravity.BOTTOM)
            visibility = View.GONE
        }
        wrap.addView(spinner)
        addView(wrap)
    }

    private fun siteSignature(): String =
        ConfigRepository.getConfigUrl(activity) + "|" +
            ConfigRepository.cachedConfig(activity)?.sites?.joinToString(",") { it.key + "/" + it.name }.orEmpty()

    override fun onShow() {
        // 设置页可能刚删/收过站点：接口地址或站点清单变了就整页重载
        val now = siteSignature()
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
            return
        }
        val my = ++seq
        emptyView.visibility = View.GONE
        statusView.text = "【${site.name}】加载首页…"
        activity.lifecycleScope.launch {
            try {
                val r = repo.home(site)
                if (my != seq) return@launch
                DoubanStore.warm(r.videos)
                filters = r.filters
                filterValues.clear()
                updateFilterBtn()
                cats = r.categories
                currentCat = null
                currentTop = null
                val first = renderCats()
                if (first != null) {
                    loadCategory(first)
                } else {
                    setItems(r.videos)
                    statusView.text = "【${site.name}】首页 ${r.videos.size} 部"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (my != seq) return@launch
                statusView.text = "首页失败：${e.message}"
                emptyView.text = "首页加载失败：${e.message}"
                emptyView.visibility = View.VISIBLE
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

    private fun loadCategory(cat: Category) {
        val site = repo.current ?: return
        currentCat = cat
        renderCats()
        val my = ++fetchSeq
        page = 1
        pageCount = 1
        openEnded = false
        exhausted = false
        loading = true
        spinner.visibility = View.VISIBLE
        statusView.text = "【${site.name} / ${cat.name}】加载中…"
        job?.cancel()
        job = activity.lifecycleScope.launch {
            try {
                val r = repo.category(site, cat.id, 1, filterValues.toMap())
                if (my != fetchSeq) return@launch
                DoubanStore.warm(r.videos)
                setItems(r.videos)
                page = r.page.coerceAtLeast(1)
                pageCount = r.pageCount.coerceAtLeast(page)
                openEnded = r.openEnded
                statusView.text = when {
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
                    spinner.visibility = View.GONE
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
        spinner.visibility = View.VISIBLE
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
                setItems(items + r.videos)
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
                if (my == fetchSeq) {
                    loading = false
                    spinner.visibility = View.GONE
                }
            }
        }
    }

    private fun setItems(list: List<Vod>) {
        items.clear()
        items += list
        adapter.submit(list)
        emptyView.visibility = if (items.isEmpty()) View.VISIBLE else View.GONE
        if (items.isEmpty()) emptyView.text = "这个分类没有内容，换个分类或去搜索"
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
private class VodGridAdapter(private val onClick: (Vod) -> Unit) : RecyclerView.Adapter<VodGridAdapter.VH>() {
    private val items = mutableListOf<Vod>()
    fun submit(list: List<Vod>) { items.clear(); items += list; notifyDataSetChanged() }
    /** 只重绑可见项，评分/海报补全后刷新角标 */
    fun refreshDouban() { notifyItemRangeChanged(0, items.size) }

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

    override fun onBindViewHolder(holder: VH, position: Int) {
        val v = items[position]
        holder.name.text = v.name
        val score = DoubanStore.scoreOf(v)
        if (score.isBlank()) {
            holder.scoreBadge.visibility = View.GONE
        } else {
            holder.scoreBadge.text = score
            holder.scoreBadge.visibility = View.VISIBLE
        }
        holder.remark.text = v.remark.ifBlank { v.year }
        holder.remark.setTextColor(MUi.color(holder.view.context, R.color.m_text_3))
        val raw = v.pic.ifBlank { DoubanStore.coverOf(v) }
        val net = com.cubacupa.mytvbox.NetUrl.parse(raw)
        // 豆瓣每补回一个分数/海报都会通知重绑。地址没变就别再 load，
        // 否则 Coil 每次都把 drawable 清空再填，肉眼就是列表一直闪。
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
        holder.view.setOnClickListener { onClick(v) }
    }

    override fun getItemCount() = items.size
}
