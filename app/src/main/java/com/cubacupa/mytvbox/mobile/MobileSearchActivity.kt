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
    private lateinit var siteBtn: TextView
    private var siteKey = ""
    private var job: Job? = null
    /** 每次搜索单独一套站点任务的作用域；页面不等它，换关键词 / 退出页面整批丢掉 */
    private var worker: CoroutineScope? = null
    /** 聚合时结果来自哪个站——点开详情必须回指原站，否则会拿当前站的 id 去别的站请求 */
    private val siteOfVod = IdentityHashMap<Vod, String>()
    private val repo by lazy { MobileRepo(this) }
    private val adapter = ResultAdapter(
        { openDetail(it) },
        { v -> siteOfVod[v]?.let { key -> repo.sites.firstOrNull { it.key == key }?.name }.orEmpty() },
    )

    /** 豆瓣分数/海报异步补回后刷新卡片 */
    private val doubanListener: () -> Unit = { adapter.refreshDouban() }

    companion object {
        /** 同时在跑几个站：手机核多，8 条车道足够铺满又不至于把站点打爆 */
        private const val AGG_CONCURRENCY = 8
        /** 聚合总预算，到点收网 */
        private const val AGG_BUDGET = 30_000L
        fun open(ctx: Context, siteKey: String = "") {
            ctx.startActivity(Intent(ctx, MobileSearchActivity::class.java).putExtra("siteKey", siteKey))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        siteKey = intent.getStringExtra("siteKey").orEmpty()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(MUi.color(this@MobileSearchActivity, R.color.m_bg))
        }
        root.addView(MUi.header(this, "搜索", back = { finish() }))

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

        siteBtn = MUi.text(this, "站点：全部", 12f, R.color.m_text_2).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.WRAP).apply {
                setMargins(MUi.dp(this@MobileSearchActivity, 16), MUi.dp(this@MobileSearchActivity, 10), 0, 0)
            }
            isClickable = true
            setOnClickListener { showSitePicker() }
        }
        root.addView(siteBtn)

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
        }
        wrap.addView(grid, android.widget.FrameLayout.LayoutParams(MUi.MATCH, MUi.MATCH))
        empty = MUi.text(this, "", 14f, R.color.m_text_3).apply {
            layoutParams = android.widget.FrameLayout.LayoutParams(MUi.WRAP, MUi.WRAP, Gravity.CENTER)
            visibility = View.GONE
        }
        wrap.addView(empty)
        root.addView(wrap)
        setContentView(root)

        repo.load()
        // 没指定站点就是「全部站点」：标签必须和实际搜索范围一致，不能标着全部只搜当前站
        fun syncSiteLabel() {
            siteBtn.text = if (siteKey.isBlank()) "站点：全部"
            else "站点：${repo.sites.firstOrNull { it.key == siteKey }?.name ?: "全部"}"
        }
        repo.onReady = { syncSiteLabel() }
        syncSiteLabel()
        DoubanStore.addListener(doubanListener)
    }

    private fun renderHistory() {
        historyFlow.removeAllViews()
        val words = SearchHistory.load(this)
        if (words.isEmpty()) {
            historyFlow.addView(MUi.text(this, "暂无", 12f, R.color.m_text_3))
            return
        }
        words.forEach { w ->
            val chip = MUi.chip(this, w) { input.setText(w); doSearch() }
            historyFlow.addView(chip)
        }
        historyFlow.addView(MUi.chip(this, "清空") {
            SearchHistory.clear(this)
            renderHistory()
        })
    }

    private fun showSitePicker() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(MUi.text(this, "搜索范围", 16f, R.color.m_text, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.WRAP).apply { bottomMargin = MUi.dp(this@MobileSearchActivity, 10) }
        })
        fun item(label: String, key: String) {
            box.addView(MUi.text(this, label, 15f,
                if (key == siteKey) R.color.m_accent else R.color.m_text).apply {
                layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.dp(this@MobileSearchActivity, 46))
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                isClickable = true
                setOnClickListener {
                    siteKey = key
                    siteBtn.text = if (key.isBlank()) "站点：全部" else "站点：$label"
                    (parent?.parent as? View)?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
                }
            })
        }
        item("全部站点", "")
        repo.sites.take(20).forEach { item(it.name, it.key) }
        val sheet = MUi.bottomSheet(this, box)
        (window.decorView as? android.view.ViewGroup)?.addView(sheet, android.widget.FrameLayout.LayoutParams(MUi.MATCH, MUi.MATCH))
    }

    private fun doSearch() {
        val key = input.text.toString().trim()
        if (key.isBlank()) { Toast.makeText(this, "请输入片名", Toast.LENGTH_SHORT).show(); return }
        SearchHistory.add(this, key)
        renderHistory()

        // 「全部站点」= 真的全部：当前站排最前（最可能是这部片的来源），纯 XPath 规则站太慢，跳过
        val pool = repo.sites.filter {
            it.searchable && !(KazumiApi.isKazumi(it) && KazumiApi.ruleOf(it)?.isWebSearch == true)
        }
        val cur = repo.current?.takeIf { s -> pool.any { it.key == s.key } }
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
                    val ext = when (val p = SiteProbe.check(site)) {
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
        site.spiderClass != null && ext != null && ext != site.ext -> {
            // 探活筛过镜像的站，按活着的镜像重拼一次 search
            val copy = site.copy(ext = ext)
            repo.search(copy, key, 1)
        }
        else -> repo.search(site, key, 1)
    }

    private fun openDetail(v: Vod) {
        val want = siteOfVod[v] ?: siteKey
        val s = repo.sites.firstOrNull { it.key == want } ?: repo.current
        if (s == null) { Toast.makeText(this, "未找到站点", Toast.LENGTH_SHORT).show(); return }
        MobileDetailActivity.open(this, s, v, repo.config)
    }

    override fun onDestroy() {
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
        /** 豆瓣分数/海报异步补回后，只重绑可见项 */
        fun refreshDouban() { notifyItemRangeChanged(0, items.size) }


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

        override fun onBindViewHolder(holder: VH, position: Int) {
            val v = items[position]
            holder.name.text = v.name
            holder.meta.text = listOf(v.year, v.type, v.remark)
                .filter { it.isNotBlank() }.distinct().joinToString(" · ")
            val src = sourceOf(v)
            holder.source.text = src
            holder.source.visibility = if (src.isBlank()) View.GONE else View.VISIBLE

            val s = DoubanStore.scoreOf(v)
            if (s.isBlank()) holder.score.visibility = View.GONE
            else { holder.score.text = s; holder.score.visibility = View.VISIBLE }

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
            holder.row.setOnClickListener { onClick(v) }
        }
        override fun getItemCount() = items.size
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
