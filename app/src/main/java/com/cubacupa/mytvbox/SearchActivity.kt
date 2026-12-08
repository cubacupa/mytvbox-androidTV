package com.cubacupa.mytvbox

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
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

/**
 * 搜索页：单站 / 全站并行聚合。历史存本机，每次搜索都记（含失败和零结果）。
 * 结果按分类名过家长锁；本页没有解锁入口，只提示去点播页解锁。
 *
 * 聚合不会无限等：每个站单独跑、单站不阻塞别人，总预算到点就收网，慢站记「未返回」。
 */
class SearchActivity : AppCompatActivity() {

    private data class Hit(val site: Site, val list: List<Vod>?, val ms: Long, val err: String? = null)

    companion object {
        /** 同时跑几个站：这台盒子 4 核，8 个足够铺满又不至于把内存顶爆 */
        private const val AGG_CONCURRENCY = 8
        /** 聚合总预算，到点收网 */
        private const val AGG_BUDGET = 30_000L
        private const val EXTRA_BGM = "bgm_mode"

        /**
         * bgm=true 进的是番剧搜索：范围只有番剧站（type=9），历史也单独一份。
         * 点播聚合里一个规则站都没有，两个入口不能共用同一个池子。
         */
        fun open(ctx: Context, bgm: Boolean = false) =
            ctx.startActivity(
                Intent(ctx, SearchActivity::class.java).putExtra(EXTRA_BGM, bgm),
            )
    }

    private lateinit var navBar: LinearLayout
    private lateinit var input: EditText
    private lateinit var goBtn: TextView
    private lateinit var aggBtn: TextView
    private lateinit var backBtn: TextView
    private lateinit var siteChip: TextView
    private lateinit var status: TextView
    private lateinit var clearBtn: TextView
    private lateinit var historyFlow: ChipFlowLayout
    private lateinit var grid: RecyclerView
    private lateinit var empty: TextView
    private lateinit var adapter: VodAdapter

    private val handler = Handler(Looper.getMainLooper())
    private val siteOfVod = IdentityHashMap<Vod, Site>()
    private val doubanListener: () -> Unit = { adapter.refreshDouban() }

    private var job: Job? = null
    /** 每次搜索单独一套站点任务的作用域，页面不等它，换关键词 / 退出页面时整批丢掉 */
    private var worker: CoroutineScope? = null
    private var agg = false
    private var bgm = false
    /** 番剧搜索的历史单独存，命名空间跟着模式走 */
    private var histNs = ""
    private var history: List<String> = emptyList()
    private var currentSite: Site? = null
    private var confirmClear = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_search)

        navBar = findViewById(R.id.navBar)
        input = findViewById(R.id.searchInput)
        goBtn = findViewById(R.id.searchGoBtn)
        aggBtn = findViewById(R.id.searchAggBtn)
        backBtn = findViewById(R.id.searchBackBtn)
        siteChip = findViewById(R.id.searchSiteChip)
        status = findViewById(R.id.searchStatus)
        clearBtn = findViewById(R.id.searchClearBtn)
        historyFlow = findViewById(R.id.searchHistoryFlow)
        grid = findViewById(R.id.searchGrid)
        empty = findViewById(R.id.searchEmpty)

        bgm = intent.getBooleanExtra(EXTRA_BGM, false)
        histNs = if (bgm) "bgm" else ""
        // 番剧站通常就一两个，默认直接聚合，省得再点一次
        agg = bgm
        SpiderEngine.bind(this)
        DoubanStore.init(this)
        DoubanStore.addListener(doubanListener)
        NavBar.build(this, navBar, if (bgm) NavBar.BGM else NavBar.VOD)

        adapter = VodAdapter(onClick = { v -> openDetail(v) }, siteNameOf = { siteOfVod[it]?.name.orEmpty() })
        grid.layoutManager = GridLayoutManager(this, 4)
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

        goBtn.setOnClickListener { doSearch(input.text.toString()) }
        input.setOnEditorActionListener { _, _, _ ->
            doSearch(input.text.toString())
            true
        }
        aggBtn.setOnClickListener {
            agg = !agg
            renderAgg()
            // 切模式只换口径，不立刻重搜——用户可能还没输入关键词
        }
        backBtn.setOnClickListener { finish() }
        clearBtn.setOnClickListener { onClearHistory() }

        // 行数（换行位置）随屏幕和文字长度变，布局完成后才能知道哪几个 chip 在第一行
        historyFlow.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ -> tuneHistoryFocus() }

        currentSite = resolveSite()
        history = SearchHistory.load(this, histNs)
        renderAgg()
        renderHistory()
        input.post { input.requestFocus() }
    }

    /** 两个池子互不相交：点播只认采集/蜘蛛站，番剧只认规则站（type=9） */
    private fun usableSites(): List<Site> {
        if (bgm) return BgmSites.all(this)
        val cfg = ConfigRepository.cachedConfig(this)
        return cfg?.sites?.filter {
            it.searchable && ((it.isSpider && it.spiderClass != null) || CmsApi.isCms(it))
        }.orEmpty()
    }

    private fun resolveSite(): Site? {
        // 番剧的「当前站」是 bgm_key 那一份，不是点播的 site_key
        if (bgm) return BgmSites.current(this)
        val sites = usableSites()
        val saved = ConfigRepository.getSiteKey(this)
        return sites.firstOrNull { it.key == saved } ?: sites.firstOrNull()
    }

    private fun renderAgg() {
        aggBtn.text = if (agg) "聚合：开" else "聚合：关"
        val on = agg
        aggBtn.setBackgroundResource(if (on) R.drawable.btn_play_bg else R.drawable.pill_bg)
        aggBtn.setTextColor(ContextCompat.getColor(
            this, if (on) R.color.on_accent else R.color.text_body,
        ))
        val unit = if (bgm) "番剧站" else "站点"
        siteChip.text = if (on) "聚合全部 ${usableSites().size} 个$unit" else currentSite?.name ?: "未选站点"
    }

    private fun onClearHistory() {
        if (!confirmClear) {
            confirmClear = true
            clearBtn.text = "确认清空"
            clearBtn.setTextColor(ContextCompat.getColor(this, R.color.bad_text))
            handler.postDelayed({
                if (confirmClear) {
                    confirmClear = false
                    clearBtn.text = "清空历史"
                    clearBtn.setTextColor(ContextCompat.getColor(this, R.color.text_dim))
                }
            }, 4000)
            return
        }
        confirmClear = false
        clearBtn.text = "清空历史"
        clearBtn.setTextColor(ContextCompat.getColor(this, R.color.text_dim))
        SearchHistory.clear(this, histNs)
        history = emptyList()
        renderHistory()
        input.requestFocus()
    }

    /** 历史 chip：最大宽 168、高 36、圆角 18，聚焦橙底深字；Scroll 顶部对齐 */
    private fun renderHistory() {
        historyFlow.removeAllViews()
        var firstChip: View? = null
        for (w in history) {
            val chip = TextView(this).apply {
                id = View.generateViewId()
                text = w
                textSize = 13f
                maxWidth = dp(168)
                minWidth = dp(52)
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                gravity = android.view.Gravity.CENTER
                setPadding(dp(14), 0, dp(14), 0)
                background = ContextCompat.getDrawable(this@SearchActivity, R.drawable.hist_chip_bg)
                setTextColor(ContextCompat.getColorStateList(this@SearchActivity, R.color.hist_chip_text))
                isFocusable = true
                isClickable = true
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, dp(36),
                )
                // 上下左右都不写死：同一行内的左右、跨行的上下交给系统按真实位置找。
                // 以前每个 chip 都把「上」指到输入框，第二行往上永远回不到第一行。
                // 只有第一行向上回输入框，由 tuneHistoryFocus() 在布局后补上。
            }
            chip.setOnClickListener {
                input.setText(w)
                doSearch(w)
            }
            historyFlow.addView(chip)
            if (firstChip == null) firstChip = chip
        }
        // 从「清空历史」往里进，落点必须是第一个（最近一次）关键词；以前指向 last，一进来就在末尾
        clearBtn.nextFocusDownId = firstChip?.id ?: R.id.searchGrid
        historyFlow.post { tuneHistoryFocus() }
    }

    /**
     * 按真实行位置补焦点：第一行的 chip 向上回输入框，其余行清掉显式指向，
     * 让方向键在历史区里按几何位置走（上一行 → 下一行）。
     */
    private fun tuneHistoryFocus() {
        val n = historyFlow.childCount
        if (n == 0) return
        var firstRowTop = Int.MAX_VALUE
        for (i in 0 until n) {
            val v = historyFlow.getChildAt(i)
            if (v.visibility == View.VISIBLE && v.top < firstRowTop) firstRowTop = v.top
        }
        if (firstRowTop == Int.MAX_VALUE) return
        for (i in 0 until n) {
            val v = historyFlow.getChildAt(i)
            v.nextFocusUpId = if (v.top == firstRowTop) R.id.searchInput else View.NO_ID
        }
    }

    private fun doSearch(raw: String) {
        val wd = raw.trim()
        if (wd.isEmpty()) {
            status.text = "请输入关键词"
            return
        }
        // 每次都写历史，失败 / 零结果也一样；写完清空输入框，关键词只在 chip 里留一份
        history = SearchHistory.add(this, wd, histNs)
        renderHistory()
        input.setText("")

        val sites = usableSites()
        if (sites.isEmpty()) {
            status.text = if (bgm) "还没有番剧站：设置 → 番剧源，导入一条规则" else "没有可用的资源站"
            return
        }
        if (!agg && currentSite == null) {
            status.text = "没有可用的资源站"
            return
        }
        // 纯 XPath 规则一个站能拖十几秒，聚合时跳过；混合规则照常参与。
        // 聚合搜**全部**可用站点，当前正在看的站排最前（它最可能是你要找的那部片的来源）
        val searchPool = sites.filterNot { KazumiApi.isKazumi(it) && KazumiApi.ruleOf(it)?.isWebSearch == true }
        val cur = currentSite?.takeIf { s -> searchPool.any { it.key == s.key } }
        val targets = if (agg) {
            listOfNotNull(cur) + searchPool.filter { it.key != cur?.key }
        } else listOfNotNull(currentSite)
        if (targets.isEmpty()) {
            status.text = "没有可聚合的站点"
            return
        }

        job?.cancel()
        // 每个站单独跑在一个不挂在页面上的作用域里：spider 的 searchContent 是阻塞反射调用，
        // withTimeout 只能取消协程、掐不断卡在 socket 读上的那次调用；挂在页面上就会一直等它返回，
        // 进度条永远停在那一站。改成「到点就丢下它」，页面按自己的节奏往前走。
        worker?.cancel()
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        worker = scope
        siteOfVod.clear()
        adapter.submit(emptyList())
        empty.visibility = View.GONE
        if (agg) siteChip.text = "聚合全部 ${targets.size} 个${if (bgm) "番剧站" else "站点"}"
        status.text = if (agg) "搜索中…（0/${targets.size} 站）" else "【${targets[0].name}】搜索 $wd…"

        // 站点任务 → 页面：谁先回来先算谁，用通道而不是序号，慢站不堵后面
        val chan = Channel<Hit>(Channel.UNLIMITED)
        val gate = Semaphore(if (agg) AGG_CONCURRENCY else 1)
        for (site in targets) {
            scope.launch {
                gate.acquire()
                try {
                    val t0 = System.currentTimeMillis()
                    // 番剧站是规则站，没有镜像可探，直接发请求
                    val list = if (bgm) searchOne(site, wd, site.ext) else when (val p = SiteProbe.check(site)) {
                        is SiteProbe.Result.Dead -> { chan.send(Hit(site, null, 0, "镜像都连不上")); return@launch }
                        is SiteProbe.Result.Live -> searchOne(site, wd, p.ext)
                        SiteProbe.Result.None -> searchOne(site, wd, site.ext)
                    }
                    chan.send(Hit(site, list, System.currentTimeMillis() - t0))
                } catch (e: CancellationException) {
                    throw e
                } catch (t: Throwable) {
                    chan.send(Hit(site, null, 0, t.message ?: t.javaClass.simpleName))
                } finally {
                    gate.release()
                }
            }
        }

        job = lifecycleScope.launch {
            val found = ArrayList<Vod>()
            var failed = 0
            var done = 0
            val pin = PinStore.get(this@SearchActivity)
            val open = PinStore.isVodUnlocked()
            // 总预算：到点就收网，别为了最后一两个慢站让人干等
            val deadline = System.currentTimeMillis() + if (agg) AGG_BUDGET else 25_000L
            while (done < targets.size) {
                val left = deadline - System.currentTimeMillis()
                if (left <= 0) break
                val hit = withTimeoutOrNull(minOf(left, 500L)) { chan.receive() } ?: continue
                done++
                val list = hit.list
                if (list == null) {
                    failed++
                    Trace.i("search", "${hit.site.key} 失败：${hit.err}")
                } else {
                    Trace.i("search", "${hit.site.key} ${list.size} 条 ${hit.ms}ms")
                    list.forEach { siteOfVod[it] = hit.site }
                    found.addAll(list)
                }
                // 边搜边出结果：不等全站跑完才显示
                val partial = found.filterNot {
                    PinStore.shouldHide(it.type.ifBlank { it.name }, pin, open)
                }
                if (partial.isNotEmpty()) adapter.submit(partial)
                status.text = if (agg) {
                    "搜索中…（$done/${targets.size} 站）${hit.site.name} · 已找到 ${partial.size} 条"
                } else {
                    "【${hit.site.name}】搜索 $wd…"
                }
            }
            scope.cancel()
            val unfinished = targets.size - done
            val shown = found.filterNot {
                PinStore.shouldHide(it.type.ifBlank { it.name }, pin, open)
            }
            adapter.submit(shown)
            DoubanStore.warm(shown)
            status.text = when {
                shown.isEmpty() && found.isNotEmpty() ->
                    "结果已按家长锁隐藏，解锁后可见"
                shown.isEmpty() && failed > 0 ->
                    "没有搜到结果：${failed} 站失败或超时，稍后再试"
                shown.isEmpty() ->
                    "没有搜到结果，换个关键词或站点试试"
                else -> {
                    val bits = StringBuilder("「$wd」· ${shown.size} 条 · ${targets.size} 站")
                    if (failed > 0) bits.append(" · $failed 站失败")
                    if (unfinished > 0) bits.append(" · $unfinished 站未返回")
                    bits.toString()
                }
            }
            if (shown.isEmpty()) {
                empty.text = if (found.isNotEmpty()) {
                    "结果已按家长锁隐藏，解锁后可见"
                } else {
                    "没有搜到结果，换个关键词或站点试试"
                }
                empty.visibility = View.VISIBLE
                goBtn.requestFocus()
            } else {
                empty.visibility = View.GONE
                grid.post {
                    if (!isFinishing) (grid.getChildAt(0) as? View)?.requestFocus()
                }
            }
        }
    }

    private suspend fun searchOne(site: Site, wd: String, ext: String? = site.ext): List<Vod> = when {
        KazumiApi.isKazumi(site) -> KazumiApi.search(this, site, wd)
        CmsApi.isCms(site) -> CmsApi.search(site, wd, 1)
        site.spiderClass != null -> SpiderEngine.search(site.spiderClass!!, wd, ext, jar = site.jar)
        else -> emptyList()
    }

    /** 聚合结果必须按 site_key 回指原站，否则会用当前站去请求别的站 id */
    private fun openDetail(vod: Vod) {
        val key = siteOfVod[vod]?.key ?: currentSite?.key ?: return
        val cfg = ConfigRepository.cachedConfig(this)
        val pool = if (bgm) BgmSites.all(this) else cfg?.sites.orEmpty()
        val site = pool.firstOrNull { it.key == key } ?: return
        DetailActivity.open(this, cfg, site, vod)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        job?.cancel()
        worker?.cancel()
        DoubanStore.removeListener(doubanListener)
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
