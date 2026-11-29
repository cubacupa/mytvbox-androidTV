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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.util.IdentityHashMap

/**
 * 搜索页：单站 / 最多 8 站串行聚合。历史存本机，每次搜索都记（含失败和零结果）。
 * 结果按分类名过家长锁；本页没有解锁入口，只提示去点播页解锁。
 */
class SearchActivity : AppCompatActivity() {

    companion object {
        fun open(ctx: Context) = ctx.startActivity(Intent(ctx, SearchActivity::class.java))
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
    private val siteOfVod = IdentityHashMap<Vod, String>()
    private val doubanListener: () -> Unit = { adapter.refreshDouban() }

    private var job: Job? = null
    private var agg = false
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

        SpiderEngine.bind(this)
        DoubanStore.init(this)
        DoubanStore.addListener(doubanListener)
        NavBar.build(this, navBar, NavBar.VOD)

        adapter = VodAdapter { v -> openDetail(v) }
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

        currentSite = resolveSite()
        history = SearchHistory.load(this)
        renderAgg()
        renderHistory()
        input.post { input.requestFocus() }
    }

    /** 站点列表口径和主页一致：配置里的 spider / CMS 站 + Kazumi 规则站 */
    private fun usableSites(): List<Site> {
        val cfg = ConfigRepository.cachedConfig(this)
        val base = cfg?.sites?.filter {
            it.searchable && ((it.isSpider && it.spiderClass != null) || CmsApi.isCms(it))
        }.orEmpty()
        return base + KazumiApi.sites(this)
    }

    private fun resolveSite(): Site? {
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
        siteChip.text = if (on) "聚合全部可用站点" else currentSite?.name ?: "未选站点"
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
        SearchHistory.clear(this)
        history = emptyList()
        renderHistory()
        input.requestFocus()
    }

    /** 历史 chip：最大宽 168、高 36、圆角 18，聚焦橙底深字；Scroll 顶部对齐 */
    private fun renderHistory() {
        historyFlow.removeAllViews()
        var prev: View? = null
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
                nextFocusUpId = R.id.searchInput
            }
            chip.setOnClickListener {
                input.setText(w)
                doSearch(w)
            }
            historyFlow.addView(chip)
            prev?.nextFocusDownId = chip.id
            prev = chip
        }
        if (prev != null) {
            clearBtn.nextFocusDownId = prev.id
        } else {
            clearBtn.nextFocusDownId = R.id.searchGrid
        }
    }

    private fun doSearch(raw: String) {
        val wd = raw.trim()
        if (wd.isEmpty()) {
            status.text = "请输入关键词"
            return
        }
        // 每次都写历史，失败 / 零结果也一样；写完清空输入框，关键词只在 chip 里留一份
        history = SearchHistory.add(this, wd)
        renderHistory()
        input.setText("")

        val sites = usableSites()
        if (!agg && currentSite == null) {
            status.text = "没有可用的资源站"
            return
        }
        // 纯 XPath 规则一个站能拖十几秒，聚合时跳过；混合规则照常参与
        val targets = if (agg) {
            sites.filterNot { KazumiApi.isKazumi(it) && KazumiApi.ruleOf(it)?.isWebSearch == true }
                .take(8)
        } else listOfNotNull(currentSite)
        if (targets.isEmpty()) {
            status.text = "没有可聚合的站点"
            return
        }

        job?.cancel()
        siteOfVod.clear()
        adapter.submit(emptyList())
        empty.visibility = View.GONE
        status.text = if (agg) "搜索中…（0/${targets.size}）" else "【${targets[0].name}】搜索 $wd…"

        job = lifecycleScope.launch {
            val found = ArrayList<Vod>()
            var failed = 0
            for ((i, site) in targets.withIndex()) {
                if (!isActive) return@launch
                val list = try {
                    withTimeout(if (CmsApi.isCms(site)) 60_000L else 20_000L) {
                        searchOne(site, wd)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Throwable) {
                    failed++
                    emptyList()
                }
                list.forEach { siteOfVod[it] = site.key }
                found.addAll(list)
                withContext(Dispatchers.Main) {
                    status.text = if (agg && i + 1 < targets.size) {
                        "搜索中…（${i + 1}/${targets.size}）${site.name}"
                    } else {
                        "【${site.name}】搜索 $wd…"
                    }
                }
            }

            val pin = PinStore.get(this@SearchActivity)
            val open = PinStore.isVodUnlocked()
            val shown = found.filterNot {
                PinStore.shouldHide(it.type.ifBlank { it.name }, pin, open)
            }
            adapter.submit(shown)
            DoubanStore.warm(shown)
            status.text = when {
                shown.isEmpty() && found.isNotEmpty() ->
                    "结果已按家长锁隐藏，解锁后可见"
                shown.isEmpty() ->
                    "没有搜到结果，换个关键词或站点试试"
                else -> {
                    val suffix = if (failed > 0) " · $failed 站失败" else ""
                    "「$wd」· ${shown.size} 条 · ${targets.size} 站$suffix"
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

    private suspend fun searchOne(site: Site, wd: String): List<Vod> = when {
        KazumiApi.isKazumi(site) -> KazumiApi.search(this, site, wd)
        CmsApi.isCms(site) -> CmsApi.search(site, wd, 1)
        site.spiderClass != null -> SpiderEngine.search(site.spiderClass!!, wd, site.ext)
        else -> emptyList()
    }

    /** 聚合结果必须按 site_key 回指原站，否则会用当前站去请求别的站 id */
    private fun openDetail(vod: Vod) {
        val key = siteOfVod[vod] ?: currentSite?.key ?: return
        val cfg = ConfigRepository.cachedConfig(this)
        val pool = cfg?.sites.orEmpty() + KazumiApi.sites(this)
        val site = pool.firstOrNull { it.key == key } ?: return
        DetailActivity.open(this, cfg, site, vod)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        job?.cancel()
        DoubanStore.removeListener(doubanListener)
        handler.removeCallbacksAndMessages(null)
        super.onDestroy()
    }
}
