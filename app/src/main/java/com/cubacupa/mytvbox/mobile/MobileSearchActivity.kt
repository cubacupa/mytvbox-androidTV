package com.cubacupa.mytvbox.mobile

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import com.cubacupa.mytvbox.BgmSites
import com.cubacupa.mytvbox.DoubanStore
import com.cubacupa.mytvbox.KazumiApi
import com.cubacupa.mytvbox.NetUrl
import com.cubacupa.mytvbox.R
import com.cubacupa.mytvbox.SearchHistory
import com.cubacupa.mytvbox.Site
import com.cubacupa.mytvbox.SiteProbe
import com.cubacupa.mytvbox.Vod
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.withTimeoutOrNull
import java.util.IdentityHashMap

/** 手机搜索页：搜索框 + 历史 chip + 单站/聚合，单列横条结果（海报 + 片名 + 源站） */
class MobileSearchActivity : AppCompatActivity() {

    private lateinit var input: EditText
    private lateinit var historyFlow: com.cubacupa.mytvbox.ChipFlowLayout
    private lateinit var status: TextView
    private lateinit var grid: RecyclerView
    private lateinit var empty: TextView
    /** 站点筛选胶囊：左侧文字 + 右侧下拉箭头，整体可点 */
    private lateinit var sitePick: LinearLayout
    private lateinit var siteLabel: TextView
    private lateinit var siteArrow: ImageView
    private var siteKey = ""
    /** 番剧搜索：池子只有番剧站，历史单独一份 */
    private var bgm = false
    private var job: Job? = null
    /** 每次搜索单独一套站点任务的作用域；页面不等它，换关键词 / 退出页面整批丢掉 */
    private var worker: CoroutineScope? = null
    /** 聚合时结果来自哪个站——点开详情必须回指原站，否则会拿当前站的 id 去别的站请求 */
    private val siteOfVod = IdentityHashMap<Vod, String>()
    private val repo by lazy { MobileRepo(this) }
    private val adapter = ResultAdapter(
        { openDetail(it) },
        { v -> siteOfVod[v]?.let { key -> sites().firstOrNull { it.key == key }?.name }.orEmpty() },
    )

    /** 两个池子互不相交：番剧搜索只认规则站，点播搜索只认采集/蜘蛛站 */
    private fun sites(): List<Site> = if (bgm) BgmSites.all(this) else repo.sites

    private fun currentSite(): Site? = if (bgm) BgmSites.current(this) else repo.current

    private fun histNs(): String = if (bgm) "bgm" else ""

    /** 豆瓣分数/海报异步补回后刷新卡片 */
    private var badgeJob: Runnable? = null
    private val doubanListener: () -> Unit = {
        // 豆瓣是一条一条补回来的，每条都刷就是连着闪；攒 250ms 只刷一次角标
        if (badgeJob == null) {
            val r = Runnable {
                badgeJob = null
                adapter.refreshDouban()
            }
            badgeJob = r
            window.decorView.postDelayed(r, 250)
        }
    }

    companion object {
        /** 同时在跑几个站：手机核多，8 条车道足够铺满又不至于把站点打爆 */
        private const val AGG_CONCURRENCY = 8
        /** 聚合总预算，到点收网 */
        private const val AGG_BUDGET = 30_000L
        const val EXTRA_BGM = "bgm_mode"

        fun open(ctx: Context, siteKey: String = "", bgm: Boolean = false) {
            ctx.startActivity(
                Intent(ctx, MobileSearchActivity::class.java)
                    .putExtra("siteKey", siteKey)
                    .putExtra(EXTRA_BGM, bgm),
            )
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        siteKey = intent.getStringExtra("siteKey").orEmpty()
        bgm = intent.getBooleanExtra(EXTRA_BGM, false)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(MUi.color(this@MobileSearchActivity, R.color.m_bg))
        }
        root.addView(MUi.header(this, if (bgm) "番剧搜索" else "搜索", back = { finish() }))

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply {
                setMargins(MUi.dp(this@MobileSearchActivity, 14), MUi.dp(this@MobileSearchActivity, 10),
                    MUi.dp(this@MobileSearchActivity, 14), 0)
            }
        }
        input = EditText(this).apply {
            hint = "输入片名"
            setTextColor(MUi.color(this@MobileSearchActivity, R.color.m_text))
            setHintTextColor(MUi.color(this@MobileSearchActivity, R.color.m_text_3))
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            layoutParams = LinearLayout.LayoutParams(0, MUi.dp(this@MobileSearchActivity, 44), 1f)
            setPadding(MUi.dp(this@MobileSearchActivity, 12), 0, MUi.dp(this@MobileSearchActivity, 12), 0)
            background = MUi.round(this@MobileSearchActivity, MUi.color(this@MobileSearchActivity, R.color.m_surface), 22,
                MUi.color(this@MobileSearchActivity, R.color.m_line))
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) { doSearch(); true } else false
            }
        }
        row.addView(input)
        val go = MUi.text(this, "搜索", 14f, R.color.m_on_accent, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.dp(this@MobileSearchActivity, 44)).apply {
                marginStart = MUi.dp(this@MobileSearchActivity, 8)
            }
            gravity = Gravity.CENTER
            setPadding(MUi.dp(this@MobileSearchActivity, 14), 0, MUi.dp(this@MobileSearchActivity, 14), 0)
            background = MUi.round(this@MobileSearchActivity, MUi.color(this@MobileSearchActivity, R.color.m_accent), 22)
            isClickable = true
            setOnClickListener { doSearch() }
        }
        row.addView(go)
        root.addView(row)

        val dp = { v: Int -> MUi.dp(this@MobileSearchActivity, v) }
        // 站点筛选：做成一颗实心胶囊按钮（有边框、有箭头、按下有水波纹），
        // 而不是一行灰字——灰字看着像标签，用户不知道能点。
        val chipRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, dp(36)).apply {
                setMargins(dp(14), dp(10), dp(14), 0)
            }
            setPadding(dp(14), 0, dp(10), 0)
            isClickable = true
            setOnClickListener { showSitePicker() }
        }
        siteLabel = MUi.text(this, "", 13f, R.color.m_text_2).apply { maxLines = 1 }
        chipRow.addView(siteLabel)
        siteArrow = ImageView(this).apply {
            setImageResource(R.drawable.ic_arrow_down)
            scaleType = ImageView.ScaleType.FIT_CENTER
            layoutParams = LinearLayout.LayoutParams(dp(18), dp(18)).apply { marginStart = dp(3) }
        }
        chipRow.addView(siteArrow)
        sitePick = chipRow
        root.addView(chipRow)
        refreshSiteChip()

        root.addView(MUi.text(this, "搜索历史", 12f, R.color.m_text_3).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.WRAP).apply {
                setMargins(MUi.dp(this@MobileSearchActivity, 16), MUi.dp(this@MobileSearchActivity, 12), 0, MUi.dp(this@MobileSearchActivity, 4))
            }
        })
        historyFlow = com.cubacupa.mytvbox.ChipFlowLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply {
                setMargins(MUi.dp(this@MobileSearchActivity, 12), 0, MUi.dp(this@MobileSearchActivity, 12), MUi.dp(this@MobileSearchActivity, 8))
            }
        }
        root.addView(historyFlow)
        renderHistory()

        status = MUi.text(this, "", 12f, R.color.m_text_3).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply {
                setMargins(MUi.dp(this@MobileSearchActivity, 16), 0, MUi.dp(this@MobileSearchActivity, 16), MUi.dp(this@MobileSearchActivity, 4))
            }
        }
        root.addView(status)

        val wrap = android.widget.FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, 0, 1f)
        }
        grid = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MobileSearchActivity)
            adapter = this@MobileSearchActivity.adapter
            setPadding(0, 0, 0, MUi.dp(this@MobileSearchActivity, 16))
            // 同上：豆瓣补分触发的局部刷新不要走淡出淡入的变更动画
            (itemAnimator as? androidx.recyclerview.widget.SimpleItemAnimator)?.supportsChangeAnimations = false
        }
        wrap.addView(grid, android.widget.FrameLayout.LayoutParams(MUi.MATCH, MUi.MATCH))
        empty = MUi.text(this, "", 14f, R.color.m_text_3).apply {
            layoutParams = android.widget.FrameLayout.LayoutParams(MUi.WRAP, MUi.WRAP, Gravity.CENTER)
            visibility = View.GONE
        }
        wrap.addView(empty)
        root.addView(wrap)
        setContentView(root)

        if (!bgm) repo.load()
        // 没指定站点就是「全部站点」：标签必须和实际搜索范围一致，不能标着全部只搜当前站
        repo.onReady = { refreshSiteChip() }
        refreshSiteChip()
        DoubanStore.addListener(doubanListener)
    }

    private fun renderHistory() {
        historyFlow.removeAllViews()
        val words = SearchHistory.load(this, histNs())
        if (words.isEmpty()) {
            historyFlow.addView(MUi.text(this, "暂无", 12f, R.color.m_text_3))
            return
        }
        words.forEach { w ->
            val chip = MUi.chip(this, w) { input.setText(w); doSearch() }
            historyFlow.addView(chip)
        }
        historyFlow.addView(MUi.chip(this, "清空") {
            SearchHistory.clear(this, histNs())
            renderHistory()
        })
    }

    /** 胶囊状态：选定具体站时整颗变橙底橙边，跟搜索页其它 chip 同一套语言 */
    private fun refreshSiteChip() {
        if (!::sitePick.isInitialized) return
        val unit = if (bgm) "番剧站" else "站点"
        val hit = sites().firstOrNull { it.key == siteKey }
        val on = siteKey.isNotBlank() && hit != null
        siteLabel.text = "$unit：${hit?.name ?: "全部"}"
        siteLabel.setTextColor(MUi.color(this, if (on) R.color.m_accent else R.color.m_text_2))
        sitePick.background = MUi.ripple(
            this,
            MUi.round(
                this,
                MUi.color(this, if (on) R.color.m_accent_soft else R.color.m_surface),
                18,
                MUi.color(this, if (on) R.color.m_accent else R.color.m_line),
            ),
        )
        siteArrow.imageTintList = android.content.res.ColorStateList.valueOf(
            MUi.color(this, if (on) R.color.m_accent else R.color.m_text_3),
        )
    }

    private fun showSitePicker() {
        val ctx = this
        val dp = { v: Int -> MUi.dp(ctx, v) }
        lateinit var sheet: FrameLayout
        fun dismiss() { (sheet.parent as? android.view.ViewGroup)?.removeView(sheet) }

        val panel = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }

        // 抓手条：告诉用户这是可以往下拖/点遮罩关掉的面板
        panel.addView(View(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(4)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(10)
            }
            background = MUi.round(ctx, MUi.color(ctx, R.color.m_line), 2)
        })

        val head = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(18), dp(8), dp(14), dp(10))
        }
        head.addView(MUi.text(ctx, "搜索范围", 16f, R.color.m_text, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, MUi.WRAP, 1f)
        })
        head.addView(MUi.text(ctx, "关闭", 13f, R.color.m_accent).apply {
            setPadding(dp(12), dp(6), dp(12), dp(6))
            background = MUi.ripple(ctx, MUi.round(ctx, MUi.color(ctx, R.color.m_accent_soft), 14))
            isClickable = true
            setOnClickListener { dismiss() }
        })
        panel.addView(head)
        panel.addView(MUi.divider(ctx).apply {
            (layoutParams as LinearLayout.LayoutParams).apply { leftMargin = dp(18); rightMargin = dp(18) }
        })

        val list = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(8), dp(6), dp(8), dp(26))
        }
        fun addRow(label: String, key: String) {
            val on = key == siteKey
            val fill = if (on) MUi.color(ctx, R.color.m_accent_soft) else android.graphics.Color.TRANSPARENT
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(MUi.MATCH, dp(50))
                setPadding(dp(14), 0, dp(14), 0)
                background = MUi.ripple(ctx, MUi.round(ctx, fill, 12))
                isClickable = true
            }
            row.addView(
                MUi.text(ctx, label, 15f, if (on) R.color.m_accent else R.color.m_text, bold = on).apply {
                    layoutParams = LinearLayout.LayoutParams(0, MUi.WRAP, 1f)
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                },
            )
            row.addView(MUi.text(ctx, "✓", 14f, R.color.m_accent, bold = true).apply {
                visibility = if (on) View.VISIBLE else View.INVISIBLE
            })
            row.setOnClickListener {
                siteKey = key
                refreshSiteChip()
                dismiss()
            }
            list.addView(row)
        }
        addRow(if (bgm) "全部番剧站" else "全部站点", "")
        val siteList = sites()
        siteList.forEach { addRow(it.name, it.key) }

        // 高度自己算，不靠测量：菜单最多占屏高 45%，且必须落在整行边界上，
        // 否则底部会把一行切成半截；站少时按内容收窄，不留大片空白。
        val rowH = dp(50)
        val padTop = dp(6)
        val padBottom = dp(26)
        val contentH = padTop + (1 + siteList.size) * rowH + padBottom
        val shownRows = (((resources.displayMetrics.heightPixels * 0.45f).toInt() - padTop) / rowH)
            .coerceAtLeast(3)
        val scrollH = minOf(contentH, padTop + shownRows * rowH)

        val scroll = android.widget.ScrollView(ctx).apply {
            isVerticalScrollBarEnabled = false
            addView(list, LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP))
        }
        panel.addView(scroll, LinearLayout.LayoutParams(MUi.MATCH, scrollH))
        MUi.bottomInset(panel)
        // 面板高度跟着列表走，别被 FrameLayout 默认的 MATCH_PARENT 撑满全屏
        panel.layoutParams = FrameLayout.LayoutParams(MUi.MATCH, MUi.WRAP)

        sheet = MUi.bottomSheet(ctx, panel)
        (window.decorView as? android.view.ViewGroup)
            ?.addView(sheet, FrameLayout.LayoutParams(MUi.MATCH, MUi.MATCH))
    }

    private fun doSearch() {
        val key = input.text.toString().trim()
        if (key.isBlank()) { Toast.makeText(this, "请输入片名", Toast.LENGTH_SHORT).show(); return }
        SearchHistory.add(this, key, histNs())
        renderHistory()

        // 「全部站点」= 真的全部：当前站排最前（最可能是这部片的来源），纯 XPath 规则站太慢，跳过
        val pool = sites().filter {
            it.searchable && !(KazumiApi.isKazumi(it) && KazumiApi.ruleOf(it)?.isWebSearch == true)
        }
        if (pool.isEmpty() && siteKey.isBlank()) {
            status.text = if (bgm) "还没有番剧站：「我的 → 设置 → 番剧源」导入一条规则" else "没有可用的资源站"
            return
        }
        val cur = currentSite()?.takeIf { s -> pool.any { it.key == s.key } }
        val targets = if (siteKey.isBlank()) {
            listOfNotNull(cur) + pool.filter { it.key != cur?.key }
        } else {
            pool.filter { it.key == siteKey }
        }
        if (targets.isEmpty()) { status.text = "没有可用的资源站"; return }

        job?.cancel()
        // 每个站跑在不挂在页面上的作用域里：spider 的 searchContent 是阻塞反射调用，
        // 超时掐不断它，只能「到点就丢下」，否则一个死站能把整次搜索堵住
        worker?.cancel()
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        worker = scope
        siteOfVod.clear()
        adapter.submit(emptyList())
        empty.visibility = View.GONE
        status.text = "搜索中…（0/${targets.size} 站）"

        val chan = Channel<Pair<Site, List<Vod>?>>(Channel.UNLIMITED)
        val gate = Semaphore(AGG_CONCURRENCY)
        for (site in targets) {
            scope.launch {
                gate.acquire()
                try {
                    val ext = if (bgm) site.ext else when (val p = SiteProbe.check(site)) {
                        is SiteProbe.Result.Dead -> { chan.send(site to null); return@launch }
                        is SiteProbe.Result.Live -> p.ext
                        SiteProbe.Result.None -> site.ext
                    }
                    chan.send(site to searchOne(site, key, ext))
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    chan.send(site to null)
                } finally {
                    gate.release()
                }
            }
        }

        job = lifecycleScope.launch {
            val found = ArrayList<Vod>()
            var done = 0
            val deadline = System.currentTimeMillis() + AGG_BUDGET
            while (done < targets.size) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) break
                val hit = withTimeoutOrNull(minOf(left, 500L)) { chan.receive() } ?: continue
                done++
                hit.second?.let { list ->
                    list.forEach { siteOfVod[it] = hit.first.key }
                    found.addAll(list)
                    if (found.isNotEmpty()) adapter.submit(ArrayList(found))
                }
                status.text = "搜索中…（$done/${targets.size} 站）· 已找到 ${found.size} 部"
            }
            scope.cancel()
            adapter.submit(found)
            empty.text = "没有找到相关影片"
            empty.visibility = if (found.isEmpty()) View.VISIBLE else View.GONE
            val unfinished = targets.size - done
            status.text = if (found.isEmpty()) {
                "没有找到「$key」，换个关键词试试"
            } else {
                val bits = StringBuilder("「$key」· ${found.size} 部 · ${targets.size} 站")
                if (unfinished > 0) bits.append(" · $unfinished 站未返回")
                bits.toString()
            }
        }
    }

    private suspend fun searchOne(site: Site, key: String, ext: String?): List<Vod> = when {
        bgm -> KazumiApi.search(this, site, key)
        site.spiderClass != null && ext != null && ext != site.ext -> {
            // 探活筛过镜像的站，按活着的镜像重拼一次 search
            val copy = site.copy(ext = ext)
            repo.search(copy, key, 1)
        }
        else -> repo.search(site, key, 1)
    }

    private fun openDetail(v: Vod) {
        val want = siteOfVod[v] ?: siteKey
        val s = sites().firstOrNull { it.key == want } ?: currentSite()
        if (s == null) { Toast.makeText(this, "未找到站点", Toast.LENGTH_SHORT).show(); return }
        MobileDetailActivity.open(this, s, v, if (bgm) null else repo.config)
    }

    override fun onDestroy() {
        badgeJob?.let { window.decorView.removeCallbacks(it) }
        badgeJob = null
        DoubanStore.removeListener(doubanListener)
        job?.cancel()
        worker?.cancel()
        super.onDestroy()
    }

    /** 结果卡片：左侧小海报 + 片名/年份分类 + 源站 chip，单列横条 */
    private inner class ResultAdapter(
        private val onClick: (Vod) -> Unit,
        private val sourceOf: (Vod) -> String,
    ) : RecyclerView.Adapter<VH>() {
        private val items = mutableListOf<Vod>()
        fun submit(list: List<Vod>) { items.clear(); items += list; notifyDataSetChanged() }
        /**
         * 豆瓣分数/海报异步补回后只刷角标。必须带 payload：
         * 不带 payload 会走 RecyclerView 的变更动画（淡出淡入）并重新绑成新 holder，
         * 海报被清空重下，结果列表会整屏闪。
         */
        fun refreshDouban() = notifyItemRangeChanged(0, items.size, PAYLOAD_BADGE)


        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = RecyclerView.LayoutParams(MUi.MATCH, MUi.WRAP).apply {
                    setMargins(MUi.dp(ctx, 10), MUi.dp(ctx, 5), MUi.dp(ctx, 10), MUi.dp(ctx, 5))
                }
                setPadding(MUi.dp(ctx, 8), MUi.dp(ctx, 8), MUi.dp(ctx, 10), MUi.dp(ctx, 8))
                background = MUi.ripple(ctx, MUi.round(ctx, MUi.color(ctx, R.color.m_surface), 10))
                isClickable = true
                gravity = Gravity.CENTER_VERTICAL
            }
            // 海报盒：右上角叠豆瓣分
            val posterBox = FrameLayout(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(MUi.dp(ctx, 56), MUi.dp(ctx, 78))
            }
            val poster = ImageView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(MUi.MATCH, MUi.MATCH)
                scaleType = ImageView.ScaleType.CENTER_CROP
                background = android.graphics.drawable.ColorDrawable(MUi.color(ctx, R.color.m_surface_2))
            }
            posterBox.addView(poster)
            val score = TextView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(MUi.WRAP, MUi.WRAP, Gravity.TOP or Gravity.START).apply {
                    leftMargin = MUi.dp(ctx, 2); topMargin = MUi.dp(ctx, 2)
                }
                textSize = 9f
                setTextColor(MUi.color(ctx, R.color.m_on_accent))
                background = MUi.round(ctx, MUi.color(ctx, R.color.m_accent), 5)
                setPadding(MUi.dp(ctx, 3), MUi.dp(ctx, 1), MUi.dp(ctx, 3), MUi.dp(ctx, 1))
                visibility = View.GONE
            }
            posterBox.addView(score)
            row.addView(posterBox)

            val info = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, MUi.WRAP, 1f).apply {
                    marginStart = MUi.dp(ctx, 10)
                }
            }
            val name = MUi.text(ctx, "", 14f, R.color.m_text, bold = true).apply { maxLines = 2 }
            info.addView(name)
            val meta = MUi.text(ctx, "", 11f, R.color.m_text_3).apply {
                layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.WRAP).apply { topMargin = MUi.dp(ctx, 4) }
                maxLines = 1
            }
            info.addView(meta)
            val source = MUi.text(ctx, "", 11f, R.color.m_text_2).apply {
                layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.WRAP).apply { topMargin = MUi.dp(ctx, 6) }
                background = MUi.round(ctx, MUi.color(ctx, R.color.m_accent_soft), 4)
                setPadding(MUi.dp(ctx, 6), MUi.dp(ctx, 2), MUi.dp(ctx, 6), MUi.dp(ctx, 2))
                maxLines = 1
            }
            info.addView(source)
            row.addView(info)
            return VH(row, poster, name, meta, source, score)
        }

        /** 带 payload 只更新角标；海报本来没有、这次补到了才补一张 */
        override fun onBindViewHolder(holder: VH, position: Int, payloads: MutableList<Any>) {
            if (payloads.isEmpty()) {
                onBindViewHolder(holder, position)
                return
            }
            val v = items[position]
            bindScore(holder, v)
            bindPoster(holder, v)
        }

        private fun bindScore(holder: VH, v: Vod) {
            val s = DoubanStore.scoreOf(v)
            if (s.isBlank()) holder.score.visibility = View.GONE
            else { holder.score.text = s; holder.score.visibility = View.VISIBLE }
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val v = items[position]
            holder.name.text = v.name
            holder.meta.text = listOf(v.year, v.type, v.remark)
                .filter { it.isNotBlank() }.distinct().joinToString(" · ")
            val src = sourceOf(v)
            holder.source.text = src
            holder.source.visibility = if (src.isBlank()) View.GONE else View.VISIBLE

            bindScore(holder, v)
            bindPoster(holder, v)
            holder.row.setOnClickListener { onClick(v) }
        }

        /** 地址没变就不重新 load：Coil 新请求会先清空 ImageView，重复 load 就是闪 */
        private fun bindPoster(holder: VH, v: Vod) {
            val raw = v.pic.ifBlank { DoubanStore.coverOf(v) }
            val net = NetUrl.parse(raw)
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

        private val PAYLOAD_BADGE = Any()
    }

    class VH(
        val row: LinearLayout,
        val poster: ImageView,
        val name: TextView,
        val meta: TextView,
        val source: TextView,
        val score: TextView,
        var boundUrl: String = "",
    ) : RecyclerView.ViewHolder(row)
}
