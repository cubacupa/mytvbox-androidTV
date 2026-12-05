package com.cubacupa.mytvbox.mobile

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.cubacupa.mytvbox.BuiltinDefault
import com.cubacupa.mytvbox.ConfigRepository
import com.cubacupa.mytvbox.EpgStore
import com.cubacupa.mytvbox.LiveApi
import com.cubacupa.mytvbox.LiveChannel
import com.cubacupa.mytvbox.LiveCfg
import com.cubacupa.mytvbox.LiveGroup
import com.cubacupa.mytvbox.R
import coil.load
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** 直播 Tab：源切换 + 分组横滑 + 频道列表（带当前节目） */
internal class MobileLiveView(private val activity: AppCompatActivity) :
    LinearLayout(activity), MobileTabLifecycle {

    private val ctx: Context get() = context
    private var groups: List<LiveGroup> = emptyList()
    private var channels: List<LiveChannel> = emptyList()
    private var groupIdx = 0
    private var lives: List<LiveCfg> = emptyList()
    private var liveIdx = 0
    private var job: Job? = null
    private var srcSig = ""

    private lateinit var sourceBtn: TextView
    private lateinit var groupRow: LinearLayout
    private lateinit var statusView: TextView
    private lateinit var emptyView: TextView
    private lateinit var spinner: ProgressBar
    private lateinit var list: RecyclerView
    private val adapter = ChannelAdapter { idx -> openPlayer(idx) }

    init {
        orientation = VERTICAL
        setBackgroundColor(MUi.color(ctx, R.color.m_bg))
        buildUi()
        load()
        srcSig = signature()
    }

    private fun buildUi() {
        val head = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.dp(ctx, 56))
            setPadding(MUi.dp(ctx, 14), 0, MUi.dp(ctx, 14), 0)
            setBackgroundColor(MUi.color(ctx, R.color.m_surface))
        }
        head.addView(MUi.text(ctx, "直播", 17f, R.color.m_text, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, MUi.WRAP, 1f)
        })
        sourceBtn = MUi.text(ctx, ConfigRepository.getLiveName(ctx).ifBlank { "选择直播源" }, 13f, R.color.m_text_2).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.dp(ctx, 36))
            gravity = Gravity.CENTER
            setPadding(MUi.dp(ctx, 10), 0, MUi.dp(ctx, 10), 0)
            background = MUi.round(ctx, MUi.color(ctx, R.color.m_surface_2), 18)
            isClickable = true
            setOnClickListener { showSources() }
        }
        head.addView(sourceBtn)
        addView(head)

        val hs = android.widget.HorizontalScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP)
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(MUi.color(ctx, R.color.m_surface))
        }
        groupRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.WRAP)
            setPadding(MUi.dp(ctx, 12), MUi.dp(ctx, 8), MUi.dp(ctx, 12), MUi.dp(ctx, 8))
        }
        hs.addView(groupRow)
        addView(hs)

        statusView = MUi.text(ctx, "", 12f, R.color.m_text_3).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply {
                setMargins(MUi.dp(ctx, 14), MUi.dp(ctx, 6), MUi.dp(ctx, 14), MUi.dp(ctx, 4))
            }
        }
        addView(statusView)

        val wrap = android.widget.FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, 0, 1f)
        }
        list = RecyclerView(ctx).apply {
            layoutManager = LinearLayoutManager(ctx)
            adapter = this@MobileLiveView.adapter
            setPadding(MUi.dp(ctx, 10), 0, MUi.dp(ctx, 10), MUi.dp(ctx, 12))
            clipToPadding = false
        }
        wrap.addView(list, android.widget.FrameLayout.LayoutParams(MUi.MATCH, MUi.MATCH))
        emptyView = MUi.text(ctx, "没有频道，去「我的 → 设置」添加直播源", 14f, R.color.m_text_3).apply {
            layoutParams = android.widget.FrameLayout.LayoutParams(MUi.WRAP, MUi.WRAP, Gravity.CENTER)
            visibility = View.GONE
        }
        wrap.addView(emptyView)
        spinner = ProgressBar(ctx).apply {
            layoutParams = android.widget.FrameLayout.LayoutParams(MUi.dp(ctx, 36), MUi.dp(ctx, 36), Gravity.CENTER)
            visibility = View.GONE
        }
        wrap.addView(spinner)
        addView(wrap)
    }

    /** 设置页可能刚把直播源换成别的接口，切回直播 Tab 时对一下指纹，变了就重载 */
    private fun signature(): String {
        val pool = collectLives()
        return ConfigRepository.liveCleared(ctx).toString() + "|" +
            ConfigRepository.getLiveFrom(ctx) + "|" + ConfigRepository.getLiveUrl(ctx) + "|" +
            pool.joinToString(",") { it.url }
    }

    override fun onShow() {
        val sig = signature()
        if (sig != srcSig) {
            srcSig = sig
            load()
            return
        }
        adapter.notifyDataSetChanged()
    }

    private fun isLocalAddr(url: String): Boolean {
        val u = url.lowercase()
        return u.contains("127.0.0.1") || u.contains("localhost") || u.contains("0.0.0.0")
    }

    /**
     * 直播源：设置页单独挂的优先，其次跟随当前配置的 lives（Default 里就是 builtin://live）。
     * 原 TVBox 配置的 lives 常指向本机代理（127.0.0.1），在手机上同样不可达，直接丢掉。
     */
    private fun collectLives(): List<LiveCfg> {
        // 设置页明确清空过：不跟点播源的 lives，只用 App 自带内置表
        if (ConfigRepository.liveCleared(ctx)) {
            return listOf(LiveCfg("内置直播", BuiltinDefault.LIVE_URL))
        }
        // 设置页把直播源绑到某个接口时，池子就是这个接口里的站点（可能好几个）
        val bound = ConfigRepository.liveFromSites(ctx)
        if (bound.isNotEmpty()) return bound
        val cfgLives = ConfigRepository.cachedConfig(ctx)?.lives.orEmpty()
            .filterNot { isLocalAddr(it.url) }
        val standalone = ConfigRepository.getLiveUrl(ctx).takeIf { it.isNotBlank() }
        val list = if (standalone != null) {
            listOf(LiveCfg(ConfigRepository.getLiveName(ctx), standalone)) +
                cfgLives.filterNot { it.url == standalone }
        } else cfgLives
        return list.ifEmpty { listOf(LiveCfg("内置直播", BuiltinDefault.LIVE_URL)) }
    }

    private fun showSources() {
        if (lives.isEmpty()) lives = collectLives()
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(MUi.dp(ctx, 18), MUi.dp(ctx, 16), MUi.dp(ctx, 18), MUi.dp(ctx, 18))
        }
        box.addView(MUi.text(ctx, "直播源", 16f, R.color.m_text, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.WRAP)
        })
        box.addView(MUi.text(ctx, "${lives.size} 个源 · 选中的会记住", 12f, R.color.m_text_3).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.WRAP).apply { topMargin = MUi.dp(ctx, 4) }
        })

        val listBox = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        lives.forEachIndexed { i, s ->
            val active = i == liveIdx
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
                if (active) R.color.m_accent else R.color.m_text, bold = active).apply {
                layoutParams = LinearLayout.LayoutParams(0, MUi.WRAP, 1f)
                isSingleLine = true
            })
            if (active) {
                row.addView(MUi.text(ctx, "✓", 16f, R.color.m_accent, bold = true))
            }
            row.setOnClickListener {
                dismissSheet()
                if (!active) {
                    // 写回配置：否则下次启动又回到已挂掉的上一个源
                    ConfigRepository.saveLiveUrl(ctx, s.url, s.name)
                    sourceBtn.text = s.name
                    loadSource(i)
                }
            }
            listBox.addView(row)
        }
        val scroll = android.widget.ScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply { topMargin = MUi.dp(ctx, 4) }
            isVerticalScrollBarEnabled = false
        }
        scroll.addView(listBox)
        box.addView(scroll)

        showSheet(box)
    }

    /** 弹层统一入口；关层连遮罩一起移除，不留半透明残影 */
    private var sheetDismiss: (() -> Unit)? = null

    private fun showSheet(content: View) {
        val sheet = MUi.bottomSheet(ctx, content)
        sheetDismiss = {
            (sheet.parent as? android.view.ViewGroup)?.removeView(sheet)
            sheetDismiss = null
            Unit
        }
        // 遮罩点击统一走 dismissSheet，避免 sheetDismiss 留着已移除的旧引用
        (sheet.getChildAt(0) as? View)?.setOnClickListener { dismissSheet() }
        (rootView as? android.view.ViewGroup)?.addView(sheet, android.widget.FrameLayout.LayoutParams(MUi.MATCH, MUi.MATCH))
    }

    private fun dismissSheet() {
        sheetDismiss?.invoke()
    }

    private fun load() {
        lives = collectLives()
        val saved = ConfigRepository.getLiveUrl(ctx)
        val idx = lives.indexOfFirst { it.url == saved }.takeIf { it >= 0 } ?: 0
        loadSource(idx)
    }

    private fun loadSource(i: Int) {
        if (i !in lives.indices) return
        liveIdx = i
        sourceBtn.text = lives[i].name
        job?.cancel()
        spinner.visibility = View.VISIBLE
        statusView.text = "正在加载频道表…"
        emptyView.visibility = View.GONE
        job = activity.lifecycleScope.launch {
            var idx = i
            var g: List<LiveGroup> = emptyList()
            try {
                // 当前源解析不出频道就依次试后面的源，全挂改用内置表
                while (idx < lives.size && g.isEmpty()) {
                    val src = lives[idx]
                    sourceBtn.text = src.name
                    statusView.text = if (idx == i) "正在加载频道表…" else "换源：${src.name}"
                    g = LiveApi.load(ctx, src.url)
                    if (g.isEmpty()) idx++
                }
                if (g.isEmpty()) {
                    statusView.text = "改用内置直播表"
                    g = LiveApi.load(ctx, BuiltinDefault.LIVE_URL)
                    if (g.isNotEmpty()) {
                        lives = listOf(LiveCfg("内置", BuiltinDefault.LIVE_URL))
                        liveIdx = 0
                        sourceBtn.text = "内置"
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                statusView.text = "频道表加载失败：${e.message}"
                spinner.visibility = View.GONE
                return@launch
            }
            spinner.visibility = View.GONE
            if (g.isEmpty()) {
                statusView.text = "频道表加载失败"
                renderGroups()
                return@launch
            }
            liveIdx = idx.coerceAtMost(lives.lastIndex)
            groups = g
            EpgStore.ensure(ctx)
            val first = g.firstOrNull { it.channels.isNotEmpty() }
            renderGroups()
            selectGroup(g.indexOf(first).coerceAtLeast(0))
        }
    }

    private fun renderGroups() {
        groupRow.removeAllViews()
        groups.forEachIndexed { i, g ->
            val chip = MUi.chip(ctx, "${g.name} (${g.channels.size})", i == groupIdx) { selectGroup(i) }
            groupRow.addView(chip)
        }
    }

    private fun selectGroup(i: Int) {
        if (i !in groups.indices) return
        groupIdx = i
        channels = groups[i].channels
        renderGroups()
        adapter.submit(channels)
        emptyView.visibility = if (channels.isEmpty()) View.VISIBLE else View.GONE
        statusView.text = "${groups[i].name} · ${channels.size} 个频道"
    }

    private fun openPlayer(idx: Int) {
        MobileLivePlayerActivity.open(activity, channels, idx)
    }

    private class ChannelAdapter(private val onClick: (Int) -> Unit) : RecyclerView.Adapter<ChannelAdapter.VH>() {

        private val items = mutableListOf<LiveChannel>()
        fun submit(list: List<LiveChannel>) { items.clear(); items += list; notifyDataSetChanged() }

        class VH(val row: LinearLayout, val logo: android.widget.ImageView, val name: TextView, val prog: TextView) : RecyclerView.ViewHolder(row)

        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                layoutParams = RecyclerView.LayoutParams(MUi.MATCH, MUi.WRAP).apply {
                    setMargins(MUi.dp(ctx, 4), MUi.dp(ctx, 4), MUi.dp(ctx, 4), MUi.dp(ctx, 4))
                }
                setPadding(MUi.dp(ctx, 12), MUi.dp(ctx, 10), MUi.dp(ctx, 12), MUi.dp(ctx, 10))
                background = MUi.ripple(ctx, MUi.round(ctx, MUi.color(ctx, R.color.m_row), 10))
                isClickable = true
            }
            val logo = android.widget.ImageView(ctx).apply {
                // 台标只显示图本身，不加底色；位置按 5:3 长条留出来
                layoutParams = LinearLayout.LayoutParams(MUi.dp(ctx, 60), MUi.dp(ctx, 36)).apply {
                    marginEnd = MUi.dp(ctx, 10)
                }
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            }
            row.addView(logo)
            val name = MUi.text(ctx, "", 14f, R.color.m_text).apply {
                layoutParams = LinearLayout.LayoutParams(0, MUi.WRAP, 1f)
            }
            row.addView(name)
            val prog = MUi.text(ctx, "", 11f, R.color.m_text_3).apply {
                layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.WRAP)
                maxWidth = MUi.dp(ctx, 150)
            }
            row.addView(prog)
            return VH(row, logo, name, prog)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val c = items[position]
            holder.name.text = c.name
            val now = EpgStore.now(c.id, c.name)
            holder.prog.text = now?.t.orEmpty()
            // 台标随 m3u 的 tvg-logo 带过来；地址没变就不重复 load，避免滚动时闪
            if (holder.logo.tag != c.logo) {
                holder.logo.tag = c.logo
                val px = MUi.dp(holder.logo.context, 17)
                val py = MUi.dp(holder.logo.context, 5)
                if (c.logo.isBlank()) {
                    holder.logo.setImageResource(R.drawable.ic_logo_globe)
                    holder.logo.setPadding(px, py, px, py)
                } else {
                    holder.logo.setPadding(0, 0, 0, 0)
                    holder.logo.load(c.logo) {
                        crossfade(false)
                        listener(onError = { _, _ ->
                            if (holder.logo.tag == c.logo) {
                                holder.logo.setImageResource(R.drawable.ic_logo_globe)
                                holder.logo.setPadding(px, py, px, py)
                            }
                        })
                    }
                }
            }
            holder.row.setOnClickListener { onClick(position) }
        }

        override fun getItemCount() = items.size
    }
}
