package com.cubacupa.mytvbox

import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger

/**
 * 电视端资源站二级页。
 *
 * 资源站动辄上百行，一次全建在弱盒子上要一秒多，放在设置首页既慢又把下面的
 * 直播源 / 网盘挤到看不见。这里单独一页：页面进来只建可视的第一批，其余分帧补；
 * 设置首页只留一行入口。
 *
 * 改动（切站 / 删除 / 收录 / 恢复）都回 setResult(RESULT_RELOAD)，首页据此重载。
 */
class TvSitesActivity : AppCompatActivity() {

    companion object {
        /** 一帧建多少行：几十行一次全建会在弱盒子上卡一秒多 */
        private const val ROWS_PER_FRAME = 12
        private val SPIDER_FAILS = setOf("首页空", "超时", "失败", "jar 载入失败")
        fun open(act: AppCompatActivity) =
            act.startActivity(Intent(act, TvSitesActivity::class.java))
    }

    private lateinit var summary: TextView
    private lateinit var probeBtn: TextView
    private lateinit var probeStatus: TextView
    private lateinit var restoreBtn: TextView
    private lateinit var listHost: LinearLayout

    private var probeRunning = false
    /** 插件站真实调用结果：key=site.key，value=「N类/M片」或失败原因 */
    private val spiderResults = HashMap<String, String>()
    /** 只在进页面时把焦点落到第一行，之后交给 afterChange 自己还原 */
    private var firstFocusDone = false

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
    private fun color(id: Int) = ContextCompat.getColor(this, id)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(color(R.color.bg_root))
            setPadding(dp(24), dp(14), dp(24), dp(8))
        }

        // ---------- 顶栏：标题 + 当前配置 + 操作 ----------
        val header = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(52))
        }
        header.addView(TextView(this).apply {
            text = "资源站"
            textSize = 30f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            setTextColor(color(R.color.text_primary))
        })
        header.addView(TextView(this).apply {
            layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
        })

        summary = TextView(this).apply {
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(color(R.color.accent_text))
            background = ContextCompat.getDrawable(this@TvSitesActivity, R.drawable.pill_bg)
            setPadding(dp(14), dp(6), dp(14), dp(6))
        }
        header.addView(summary)

        restoreBtn = TextView(this).apply {
            text = "恢复内置站"
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(color(R.color.pill_text))
            background = ContextCompat.getDrawable(this@TvSitesActivity, R.drawable.pill_bg)
            setPadding(dp(12), dp(6), dp(12), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)).apply { marginStart = dp(8) }
            isClickable = true
            isFocusable = true
            visibility = View.GONE
            setOnClickListener { restoreBuiltins() }
        }
        header.addView(restoreBtn)

        probeBtn = TextView(this).apply {
            text = "体检"
            textSize = 12f
            gravity = Gravity.CENTER
            setTextColor(color(R.color.on_accent))
            background = ContextCompat.getDrawable(this@TvSitesActivity, R.drawable.probe_btn_bg)
            setPadding(dp(16), dp(6), dp(16), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)).apply { marginStart = dp(8) }
            isClickable = true
            isFocusable = true
            setOnClickListener { runProbe() }
        }
        header.addView(probeBtn)

        header.addView(TextView(this).apply {
            text = "✕ 关闭"
            textSize = 12.5f
            gravity = Gravity.CENTER
            setTextColor(color(R.color.text_body))
            background = ContextCompat.getDrawable(this@TvSitesActivity, R.drawable.btn_ghost_bg)
            setPadding(dp(14), dp(6), dp(14), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, dp(30)).apply { marginStart = dp(10) }
            isClickable = true
            isFocusable = true
            setOnClickListener { finish() }
        })
        root.addView(header)

        root.addView(TextView(this).apply {
            text = "OK 键切换站点，右键到「删除 / 收进Default」"
            textSize = 11.5f
            setTextColor(color(R.color.text_faint))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(2)
            }
        })

        probeStatus = TextView(this).apply {
            textSize = 11.5f
            setTextColor(color(R.color.accent_text))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(4)
            }
            visibility = View.GONE
        }
        root.addView(probeStatus)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply {
                topMargin = dp(6)
            }
            isVerticalScrollBarEnabled = false
            overScrollMode = View.OVER_SCROLL_NEVER
            // 自己可聚焦会把遥控器的焦点吞掉（从顶栏下移直接落到空白），焦点只给行
            isFocusable = false
            descendantFocusability = ViewGroup.FOCUS_AFTER_DESCENDANTS
        }
        listHost = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(listHost)
        root.addView(scroll)

        setContentView(root)
        renderSites()
    }

    // ---------------- 列表 ----------------

    private fun renderSites() {
        listHost.removeAllViews()
        val removed = MySitesStore.removed(this).size
        restoreBtn.visibility = if (removed > 0) View.VISIBLE else View.GONE
        restoreBtn.text = "恢复内置站（已移除 $removed 个）"

        summary.text = "${ConfigRepository.getConfigName(this)} · ${sites().size} 站"

        val shown = sites()
        if (shown.isEmpty()) {
            listHost.addView(TextView(this).apply {
                text = "这份配置里没有可用的采集站，换一个接口"
                textSize = 12f
                setTextColor(color(R.color.text_faint))
                setPadding(0, dp(10), 0, dp(4))
            })
            return
        }
        val isDefault = BuiltinDefault.isBuiltinUrl(ConfigRepository.getConfigUrl(this))
        val curKey = ConfigRepository.getSiteKey(this)
        val collectedApis = MySitesStore.collected(this).map { MySitesStore.siteId(it) }.toSet()
        // 上百行一次全建要一秒多（弱盒子），先出第一批，剩下的分帧补上
        var next = 0
        fun addBatch() {
            if (isFinishing || isDestroyed) return
            val end = (next + ROWS_PER_FRAME).coerceAtMost(shown.size)
            for (i in next until end) {
                listHost.addView(buildSiteRow(shown[i], i, isDefault, curKey, collectedApis))
            }
            next = end
            if (next < shown.size) listHost.post { addBatch() }
        }
        addBatch()
        // 遥控器进来时直接落在第一行，别让人先摸到右上角的按钮
        if (!firstFocusDone) {
            firstFocusDone = true
            listHost.post {
                (listHost.getChildAt(0) as? ViewGroup)?.getChildAt(0)?.requestFocus()
            }
        }
    }

    private fun sites(): List<Site> =
        ConfigRepository.cachedConfig(this)?.sites?.filter { it.name.isNotBlank() }.orEmpty()

    /** 一行资源站：左边整块切站，右边按钮删除 / 收录 */
    private fun buildSiteRow(
        s: Site, rowIndex: Int, isDefault: Boolean, curKey: String, collectedApis: Set<String>,
    ): View {
        val row = layoutInflater.inflate(R.layout.item_saved, listHost, false)
        row.findViewById<TextView>(R.id.savedName).text = s.name

        val spiderProbe = spiderResults[s.key]
        // target 只解一次：labelOf / rankOf 各自会把 ext 里的地址再解析一遍
        val target = if (spiderProbe == null) SourceProbe.targetOf(s) else ""
        val probe = spiderProbe ?: SourceProbe.label(target)
        val rank = when {
            spiderProbe == null -> SourceProbe.rank(target)
            spiderProbe in SPIDER_FAILS -> 1
            else -> 0
        }
        row.findViewById<TextView>(R.id.savedUrl).apply {
            text = "${probe.ifBlank { "type ${s.type}" }} · ${ConfigRepository.labelOf(s.api)}"
            setTextColor(color(
                when (rank) {
                    0 -> R.color.green_ok
                    1 -> R.color.bad_text
                    else -> R.color.text_faint
                },
            ))
        }

        // 「切换」和「删除/收录」做成平级点击区：左边整块可聚焦，右边独立按钮
        row.background = null
        row.isClickable = false
        row.isFocusable = false
        val left = (row as ViewGroup).getChildAt(0)
        left.background = ContextCompat.getDrawable(this, R.drawable.row_focus_bar)
        left.isClickable = true
        left.isFocusable = true
        left.isSelected = s.key == curKey
        left.tag = "row:${s.key}"
        left.setOnClickListener {
            if (s.key == curKey) return@setOnClickListener
            ConfigRepository.saveSiteKey(this, s.key)
            afterChange(left.tag as String, rowIndex)
            Toast.makeText(this, "已切到「${s.name}」，回首页生效", Toast.LENGTH_SHORT).show()
        }

        val btn = row.findViewById<TextView>(R.id.savedDel)
        btn.tag = "act:${s.key}"
        if (KazumiApi.isKazumi(s)) {
            // 规则站有自己的删除入口，别在这里按「站点删除」处理
            btn.visibility = View.GONE
        } else if (isDefault) {
            btn.text = "删除"
            btn.setTextColor(color(R.color.bad_text))
            btn.setOnClickListener {
                val msg = MySitesStore.removeSite(this, s)
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                afterChange(btn.tag as String, rowIndex)
            }
        } else if (!MySitesStore.canCollect(s)) {
            // 要配套 jar / 本地代理才跑得起来的站，收进 Default 会跟已有站互相顶掉，不给收录入口
            btn.visibility = View.GONE
        } else {
            val has = MySitesStore.siteId(s) in collectedApis
            btn.text = if (has) "已收录" else "收进Default"
            btn.setTextColor(color(R.color.pill_text))
            btn.setOnClickListener {
                val msg = MySitesStore.toggle(this, s)
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                afterChange(btn.tag as String, rowIndex)
            }
        }
        return row
    }

    /**
     * 清单变动后重绘并让首页重载。focusTag 是刚才按下的控件；
     * 行还在就保持原位，行被删了就落到上一条的同类按钮。
     */
    private fun afterChange(focusTag: String? = null, rowIndex: Int = -1) {
        setResult(SettingsActivity.RESULT_RELOAD)
        renderSites()
        listHost.post {
            var target = focusTag?.let { listHost.findViewWithTag<View>(it) }
            if (target == null && focusTag?.startsWith("act:") == true) {
                val prev = (rowIndex - 1).coerceAtLeast(0)
                if (prev < listHost.childCount) {
                    val b = (listHost.getChildAt(prev) as? ViewGroup)
                        ?.findViewById<TextView>(R.id.savedDel)
                    if (b?.visibility == View.VISIBLE) target = b
                }
            }
            if (target == null) {
                target = (listHost.getChildAt(0) as? ViewGroup)?.getChildAt(0)
            }
            (target ?: probeBtn).requestFocus()
        }
    }

    private fun restoreBuiltins() {
        MySitesStore.restoreBuiltins(this)
        Toast.makeText(this, "内置站已全部恢复", Toast.LENGTH_SHORT).show()
        afterChange(null)
    }

    /**
     * 体检：普通地址只看响应头；spider 站真跑一次首页（jar 里解密后的地址裸 GET 看不到）。
     * 全程显示「当前第几个 / 哪个站」，结果直接写在资源站行上。
     */
    private fun runProbe() {
        if (probeRunning || SourceProbe.isRunning()) return
        probeRunning = true
        spiderResults.clear()
        // 不要置 isEnabled=false：焦点按钮被禁用会立刻掉焦，电视上会跳到别处
        probeBtn.text = "体检中…"
        probeBtn.setTextColor(color(R.color.text_dim))
        probeStatus.visibility = View.VISIBLE
        probeStatus.text = "准备体检…"
        lifecycleScope.launch {
            val shown = sites()
            val names = mutableMapOf<String, String>()
            val targets = mutableListOf<String>()
            val spiderSites = shown.filter { it.isSpider && it.spiderClass != null }
            shown.forEach { s ->
                if (s.isSpider && s.spiderClass != null) return@forEach
                val t = SourceProbe.targetOf(s)
                if (t.isNotBlank()) {
                    targets += t
                    if (!names.containsKey(t)) names[t] = s.name
                }
            }
            val httpTodo = targets.filter { it.startsWith("http", true) }
                .distinct().count { SourceProbe.result(it) == null }
            val total = httpTodo + spiderSites.size
            var done = 0
            fun show(cur: String) {
                runOnUiThread {
                    probeBtn.text = if (total > 0) "$done/$total" else "体检"
                    probeStatus.text = if (total == 0) "没有可体检的地址" else "($done/$total) $cur"
                }
            }
            show("准备体检…")

            SourceProbe.run(targets) { d, _, url ->
                done = d
                show(names[url] ?: ConfigRepository.labelOf(url))
            }

            if (spiderSites.isNotEmpty()) {
                val spec = ConfigRepository.getSpiderSpec(this@TvSitesActivity)
                if (!SpiderEngine.isLoaded()) {
                    val sample = spiderSites.firstOrNull { it.spiderClass != null }
                    val r = SpiderProbe.load(
                        this@TvSitesActivity, spec,
                        sampleClass = sample?.spiderClass, sampleExt = sample?.ext,
                        retry = true,   // 体检是用户主动点的手动操作，重跑一次试跑
                    )
                    if (r.isFailure) {
                        val msg = "jar 载入失败"
                        spiderSites.forEach { spiderResults[it.key] = msg }
                        show(msg)
                    }
                }
                if (SpiderEngine.isLoaded()) {
                    val counter = AtomicInteger(0)
                    val sem = Semaphore(4)
                    val oldDebug = SpiderEngine.debugDir
                    // 上百个站逐个 dump 会把 cache/dbg 塞满，体检期间关掉落盘
                    SpiderEngine.debugDir = null
                    try {
                        coroutineScope {
                            spiderSites.map { s ->
                                async {
                                    sem.withPermit {
                                        val label = try {
                                            withTimeout(10_000) {
                                                val r = SpiderEngine.home(s.spiderClass!!, s.ext, s.jar)
                                                when {
                                                    r.categories.isNotEmpty() || r.videos.isNotEmpty() ->
                                                        "${r.categories.size}类/${r.videos.size}片"
                                                    r.filters.isNotEmpty() -> "有筛选"
                                                    else -> "首页空"
                                                }
                                            }
                                        } catch (_: TimeoutCancellationException) {
                                            "超时"
                                        } catch (_: Throwable) {
                                            "失败"
                                        }
                                        spiderResults[s.key] = label
                                        done = httpTodo + counter.incrementAndGet()
                                        show("${s.name} · $label")
                                    }
                                }
                            }.awaitAll()
                        }
                    } finally {
                        SpiderEngine.debugDir = oldDebug
                    }
                }
            }

            probeRunning = false
            probeBtn.text = "体检"
            probeBtn.setTextColor(color(R.color.on_accent))
            probeStatus.text = if (total == 0) "没有可体检的地址" else "体检完成 · $total 个"
            renderSites()
            // 重绘会把原来聚焦的行移除；焦点丢了就回到体检按钮
            val f = currentFocus
            if (f == null || !f.isAttachedToWindow) probeBtn.requestFocus()
        }
    }
}
