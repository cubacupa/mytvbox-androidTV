package com.cubacupa.mytvbox

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.text.TextUtils
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import kotlinx.coroutines.launch

/**
 * 直播页：左侧焦点大卡（静音预览 + EPG），右侧频道小卡两列。
 *
 * 几个跟「能不能用」直接相关的小功能：
 *   - 收藏：顶栏「收藏」视图，星标在每张小卡右上角（点星不会切台）；
 *     「清空收藏」要按两下才真清（遥控误触一次清掉几十个频道太痛）
 *   - 线路记忆：预览起播成功的那条 / 历史上能播的那条优先用，跳过源里常死的第一条
 *   - 多源：配置里 lives 有几个源就出几个 chip，点 chip 静默切换
 *   - 数字键 1-9 直接跳前 9 个频道
 * 预览真播起来的线路继承给播放页，避免进全屏时重新加载黑屏一次。
 */
class LiveActivity : AppCompatActivity() {

    companion object {
        private const val VIEW_FAV = 0
        private const val VIEW_ALL = 1
        fun open(ctx: Context) = ctx.startActivity(Intent(ctx, LiveActivity::class.java))
    }

    /** 全屏里上下换过台，退出来把列表焦点同步到最后看的那个台 */
    private val playerLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { r ->
        val idx = r.data?.getIntExtra(LivePlayerActivity.EX_RESULT_IDX, -1) ?: -1
        if (idx in channels.indices && idx != focusIdx) {
            val old = focusIdx
            focusIdx = idx
            adapter.notifyItemChanged(old)
            adapter.notifyItemChanged(focusIdx)
            chGrid.scrollToPosition(focusIdx)
            showFocus()
        }
    }

    private lateinit var navBar: LinearLayout
    private lateinit var status: TextView
    private lateinit var tabFav: TextView
    private lateinit var tabAll: TextView
    private lateinit var srcRow: LinearLayout
    private lateinit var groupBtn: TextView
    private lateinit var clearFavBtn: TextView
    private lateinit var body: LinearLayout
    private lateinit var preview: LivePreviewView
    private lateinit var previewTip: View
    private lateinit var previewFocusRing: View
    private lateinit var cardLogo: ImageView
    private lateinit var cardName: TextView
    private lateinit var cardFavBtn: TextView
    private lateinit var cardEpgNow: TextView
    private lateinit var cardEpgNext: TextView
    private lateinit var cardEpgRange: TextView
    private lateinit var cardEpgBar: android.widget.ProgressBar
    private lateinit var cardLines: TextView
    private lateinit var epgUpcoming: LinearLayout
    private lateinit var epgEmpty: TextView
    private lateinit var chGrid: RecyclerView
    private lateinit var liveEmpty: TextView
    private lateinit var groupMenuWrap: LinearLayout
    private lateinit var groupMenu: LinearLayout

    // ---- 数据 ----
    private var lives: List<LiveCfg> = emptyList()
    private var liveIdx = 0
    private var groups: List<LiveGroup> = emptyList()
    /** 频道表是否已经尝试载入过（哪怕失败）——载入前不渲染收藏假频道 */
    private var groupsLoaded = false
    private var viewMode = VIEW_ALL
    private var groupIdx = 0
    private var channels: List<LiveChannel> = emptyList()
    private var focusIdx = 0
    /** 预览此刻真正播起来的线路：进播放页继承它 */
    private var previewPlayingUrl = ""
    /** 焦点代次：焦点移走后丢弃旧焦点频道的回调 */
    private var focusGen = 0
    private var confirmClear = false
    /** 刚点过星标的时间戳：点星的同一次 click 不该触发切台 */
    private var lastStarTs = 0L

    private lateinit var adapter: CardAdapter

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_live)
        bindViews()
        NavBar.build(this, navBar, NavBar.LIVE)

        adapter = CardAdapter()
        chGrid.layoutManager = GridLayoutManager(this, 2)
        chGrid.adapter = adapter

        tabFav.setOnClickListener { setView(VIEW_FAV) }
        tabAll.setOnClickListener { setView(VIEW_ALL) }
        groupBtn.setOnClickListener { toggleGroupMenu() }
        clearFavBtn.setOnClickListener { clearFavs() }
        cardFavBtn.setOnClickListener { curChannel()?.let { toggleFav(it) } }
        preview.setOnClickListener { curChannel()?.let { play(it) } }
        preview.setOnFocusChangeListener { _, hasFocus ->
            previewFocusRing.visibility = if (hasFocus) View.VISIBLE else View.INVISIBLE
        }

        preview.onStateChange = { phase, url -> onPreviewState(phase, url) }

        LiveMarkStore.init(this)
        EpgStore.init(this)

        // 节目单后台准备，到位后界面自己亮起来；每分钟对一次表
        lifecycleScope.launch {
            val changed = EpgStore.ensure(this@LiveActivity)
            if (changed) runOnUiThread { renderEpg(); adapter.notifyDataSetChanged() }
            while (true) {
                kotlinx.coroutines.delay(60_000)
                runOnUiThread { renderEpg() }
            }
        }

        boot()
    }

    private fun bindViews() {
        navBar = findViewById(R.id.navBar)
        status = findViewById(R.id.liveStatus)
        tabFav = findViewById(R.id.tabFav)
        tabAll = findViewById(R.id.tabAll)
        srcRow = findViewById(R.id.srcRow)
        groupBtn = findViewById(R.id.groupBtn)
        clearFavBtn = findViewById(R.id.clearFavBtn)
        body = findViewById(R.id.body)
        preview = findViewById(R.id.preview)
        previewTip = findViewById(R.id.previewTip)
        previewFocusRing = findViewById(R.id.previewFocusRing)
        cardLogo = findViewById(R.id.cardLogo)
        cardName = findViewById(R.id.cardName)
        cardFavBtn = findViewById(R.id.cardFavBtn)
        cardEpgNow = findViewById(R.id.cardEpgNow)
        cardEpgNext = findViewById(R.id.cardEpgNext)
        cardEpgRange = findViewById(R.id.cardEpgRange)
        cardEpgBar = findViewById(R.id.cardEpgBar)
        cardLines = findViewById(R.id.cardLines)
        epgUpcoming = findViewById(R.id.epgUpcoming)
        epgEmpty = findViewById(R.id.epgEmpty)
        chGrid = findViewById(R.id.chGrid)
        liveEmpty = findViewById(R.id.liveEmpty)
        groupMenuWrap = findViewById(R.id.groupMenuWrap)
        groupMenu = findViewById(R.id.groupMenu)
    }

    // ---------------- 启动 ----------------

    private fun boot() {
        val cfg = ConfigRepository.cachedConfig(this)
        // 配置里的 lives 常是「原 TVBox 用户手机上跑的本地代理」——127.0.0.1:5266 这种地址
        // 在盒子上根本不存在，试它必然等满超时才走兜底，白等十几秒。本机地址直接丢掉。
        val fromConfig = cfg?.lives.orEmpty().filterNot { isLocalAddr(it.url) }
        // 设置页把直播源绑到某个接口时，池子就是这个接口里的站点（可能好几个）
        val bound = ConfigRepository.liveFromSites(this)
        if (bound.isNotEmpty()) {
            lives = bound
        } else {
            // 设置页单独挂的直播源优先；没挂才跟随点播源那份配置的 lives
            val standalone = ConfigRepository.getLiveUrl(this).takeIf { it.isNotBlank() }
            lives = if (standalone != null) {
                // Default 自带的内置直播已在配置里，别再重复挂一个同样的 chip
                listOf(LiveCfg(ConfigRepository.getLiveName(this), standalone)) +
                    fromConfig.filterNot { it.url == standalone }
            } else fromConfig
        }
        setView(if (LiveMarkStore.favUrls().isNotEmpty()) VIEW_FAV else VIEW_ALL)
        if (lives.isEmpty()) {
            // 没有可用配置源就直接上内置表（断网也出全表），不去试注定超时的本机地址
            loadBuiltin()
            return
        }
        renderSrcChips()
        loadGroups { g ->
            groups = g
            if (lives[liveIdx].url != "builtin") {
                status.text = "${lives[liveIdx].name} · ${g.sumOf { it.channels.size }} 频道"
            }
            pickGroup(0)
        }
    }

    private fun isLocalAddr(url: String): Boolean {
        val u = url.lowercase()
        return u.contains("127.0.0.1") || u.contains("localhost") || u.contains("0.0.0.0")
    }

    /** 直接上内置表（assets/live_builtin.m3u，191 频道 10 分组） */
    private fun loadBuiltin() {
        // 原设计：分组按钮左边放当前直播源 chip；内置表算一个源
        lives = listOf(LiveCfg("内置", "builtin"))
        liveIdx = 0
        renderSrcChips()
        status.text = ""
        lifecycleScope.launch {
            val g = LiveApi.load(this@LiveActivity, "builtin")
            groups = g
            pickGroup(0)
        }
    }

    /** 载入当前源的频道表；失败试下一个源，全挂了改用内置表 */
    private fun loadGroups(done: (List<LiveGroup>) -> Unit) {
        status.text = "正在加载直播源…"
        fun attempt(idx: Int) {
            if (idx >= lives.size) {
                // 配置源全挂（常见：自带代理的上游 502）就用内置表兜底
                lifecycleScope.launch {
                    val builtin = LiveApi.load(this@LiveActivity, "builtin")
                    if (builtin.isEmpty()) {
                        status.text = "直播源都没有解析出频道"
                        done(emptyList())
                    } else {
                        // 配置源全挂后换成内置表 chip，和默认态保持一致
                        lives = listOf(LiveCfg("内置", "builtin"))
                        liveIdx = 0
                        renderSrcChips()
                        status.text = ""
                        done(builtin)
                    }
                }
                return
            }
            liveIdx = idx
            renderSrcChips()
            lifecycleScope.launch {
                val gs = LiveApi.load(this@LiveActivity, lives[idx].url)
                if (gs.isEmpty()) attempt(idx + 1) else done(gs)
            }
        }
        attempt(0)
    }

    private fun renderSrcChips() {
        srcRow.removeAllViews()
        lives.forEachIndexed { i, l ->
            val tv = TextView(this).apply {
                text = l.name
                textSize = 12f
                maxLines = 1
                isSingleLine = true
                isSelected = i == liveIdx
                setTextColor(ContextCompat.getColorStateList(context, R.color.live_chip_text))
                background = ContextCompat.getDrawable(context, R.drawable.live_chip_bg)
                val p = dp(11)
                setPadding(p, 0, p, 0)
                gravity = Gravity.CENTER
                isFocusable = true
                isClickable = true
                setOnClickListener {
                    if (i == liveIdx) return@setOnClickListener
                    loadGroups { g ->
                        groups = g
                        pickGroup(0)
                    }
                }
            }
            val lp = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                dp(30),
            ).apply {
                marginEnd = dp(6)
                gravity = Gravity.CENTER_VERTICAL
            }
            srcRow.addView(tv, lp)
        }
    }

    // ---------------- 视图 / 分组 ----------------

    private fun setView(mode: Int) {
        viewMode = mode
        confirmClear = false
        tabFav.isSelected = mode == VIEW_FAV
        tabAll.isSelected = mode == VIEW_ALL
        val fav = mode == VIEW_FAV
        // 收藏是跨源汇总的，源 chip 在收藏页没意义
        srcRow.visibility = if (fav) View.GONE else View.VISIBLE
        clearFavBtn.visibility = if (fav && LiveMarkStore.favUrls().isNotEmpty()) View.VISIBLE else View.GONE
        clearFavBtn.text = "清空收藏"
        updateGroupBtn()
        rebuildChannels()
    }

    /** 分类下拉在频道表载入后也要出现——首次进来 groups 还是空的 */
    private fun updateGroupBtn() {
        groupBtn.visibility = if (viewMode == VIEW_ALL && groups.size > 1) View.VISIBLE else View.GONE
        groupBtn.text = "${curGroupName()} ▾"
    }

    private fun curGroupName(): String = groups.getOrNull(groupIdx)?.name.orEmpty()

    private fun pickGroup(idx: Int) {
        groupsLoaded = true
        groupIdx = idx
        updateGroupBtn()
        rebuildChannels()
    }

    private fun rebuildChannels() {
        // 频道表还没载入时不要把收藏地址截成假名字摆出来——那批「莫名频道」
        // 就是 favChannels() 在 groups 为空时的兜底产物。等载入完再渲染。
        if (groups.isEmpty() && viewMode == VIEW_FAV && !groupsLoaded) {
            channels = emptyList()
            adapter.submit(emptyList())
            chGrid.scrollToPosition(0)
            liveEmpty.visibility = View.GONE
            chGrid.visibility = View.GONE
            return
        }
        channels = when (viewMode) {
            VIEW_FAV -> favChannels()
            else -> groups.getOrNull(groupIdx)?.channels.orEmpty()
        }
        focusIdx = 0
        adapter.submit(channels)
        chGrid.scrollToPosition(0)
        liveEmpty.visibility = if (channels.isEmpty()) View.VISIBLE else View.GONE
        chGrid.visibility = if (channels.isEmpty()) View.GONE else View.VISIBLE
        liveEmpty.text = when {
            viewMode == VIEW_FAV -> "还没有收藏频道 · 到全部频道里点 ☆ 收藏"
            groups.isEmpty() -> "直播源没有频道"
            else -> "这个分组没有频道"
        }
        showFocus()
    }

    /**
     * 收藏频道：名单只存 url，显示时尽量回直播源找完整频道（含全部线路与 tvg-id）。
     * 源还没载入 / 频道已消失时退回单条线路展示。
     */
    private fun favChannels(): List<LiveChannel> {
        val out = mutableListOf<LiveChannel>()
        for (u in LiveMarkStore.favUrls()) {
            val full = fullChannelOf(u)
            if (full != null) {
                out.add(full)
                continue
            }
            val name = u.substringAfterLast("/").substringBefore(".").ifEmpty { u }
            out.add(LiveChannel(u, name).apply { addLine("", u) })
        }
        return out
    }

    /** 在已载入的直播源里按收藏地址找回完整频道 */
    private fun fullChannelOf(url: String): LiveChannel? {
        for (g in groups) for (ch in g.channels) {
            if (ch.url == url) return ch
            if (ch.lines.any { it.url == url }) return ch
        }
        return null
    }

    private fun curChannel(): LiveChannel? = channels.getOrNull(focusIdx)

    private fun lineUrls(ch: LiveChannel): List<String> =
        ch.lines.map { it.url }.ifEmpty { listOfNotNull(ch.url.ifEmpty { null }) }

    // ---------------- 焦点大卡 ----------------

    private fun showFocus() {
        focusGen++
        previewPlayingUrl = ""
        val ch = curChannel()
        if (ch == null) {
            cardLogo.visibility = View.GONE
            cardLogo.tag = null
            cardName.visibility = View.VISIBLE
            cardName.text = "—"
            cardFavBtn.text = "☆ 收藏"
            cardFavBtn.isSelected = false
            return
        }
        cardName.text = ch.name
        showCardLogo(ch)
        renderFav(ch)
        renderLines(ch)
        renderEpg()
        // 把整个线路表交给预览，它自己会一条条试；起点优先用上次验证过的那条
        val key = ch.id.ifEmpty { ch.name }
        val urls = lineUrls(ch)
        val good = LiveMarkStore.lastGood(key)
        val start = urls.indexOf(good).let { if (it >= 0) it else 0 }
        preview.setUrls(urls, start)
        // 多线路频道后台体检：结果写进记忆，下次直接从活线路起播
        if (urls.size >= 2) probeLines(ch, key, urls)
    }

    /** 铭牌台名位置：有台标图就换成台标，没有或加载失败回到台名 */
    private fun showCardLogo(ch: LiveChannel) {
        if (cardLogo.tag == ch.logo) return
        cardLogo.tag = ch.logo
        if (ch.logo.isBlank()) {
            cardLogo.setImageDrawable(null)
            cardLogo.visibility = View.GONE
            cardName.visibility = View.VISIBLE
            return
        }
        // 先占位隐掉台名，加载失败再放回来，避免两张图挤在一起
        cardName.visibility = View.GONE
        cardLogo.visibility = View.VISIBLE
        cardLogo.load(ch.logo) {
            crossfade(false)
            listener(onError = { _, _ ->
                if (cardLogo.tag == ch.logo) {
                    cardLogo.visibility = View.GONE
                    cardName.visibility = View.VISIBLE
                }
            })
        }
    }

    /** 后台体检焦点频道的线路，把能通的写进记忆 */
    private fun probeLines(ch: LiveChannel, key: String, urls: List<String>) {
        if (LiveMarkStore.lastGood(key).isNotEmpty()) return  // 有记忆的不翻案
        val gen = focusGen
        lifecycleScope.launch {
            for (u in urls.take(4)) {
                // 必须「清单 + 分片」都能拿才算通，只判清单会把 502 的死链当活链记下来
                val okLine = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    StreamProbe.playable(u)
                }
                if (gen != focusGen) return@launch
                if (okLine) {
                    LiveMarkStore.markGood(key, u)
                    runOnUiThread { if (gen == focusGen) refreshPreviewUrl(key, urls) }
                    return@launch
                }
            }
        }
    }

    /** 体检出活线路后，把预览切到那条（已经在放画面就不打扰） */
    private fun refreshPreviewUrl(key: String, urls: List<String>) {
        if (preview.playingUrl().isNotEmpty()) return
        val good = LiveMarkStore.lastGood(key)
        val start = urls.indexOf(good)
        // start 可能为 0：这也需要重建——上一轮实例可能正卡在读超时的死路上
        if (start >= 0) preview.setUrls(urls, start)
    }

    private fun onPreviewState(phase: String, url: String) {
        if (phase != "playing") return
        val ch = curChannel() ?: return
        if (lineUrls(ch).contains(url)) {
            previewPlayingUrl = url
            LiveMarkStore.markGood(ch.id.ifEmpty { ch.name }, url)
        }
    }

    private fun renderFav(ch: LiveChannel) {
        val on = LiveMarkStore.isFavAny(lineUrls(ch))
        cardFavBtn.text = if (on) "★ 已收藏" else "☆ 收藏"
        cardFavBtn.isSelected = on
    }

    private fun renderLines(ch: LiveChannel) {
        val n = lineUrls(ch).size
        cardLines.text = if (n > 1) "$n 条线路" else "单线路"
    }

    private fun renderEpg() {
        val ch = curChannel()
        epgUpcoming.removeAllViews()
        if (ch == null) {
            cardEpgNow.visibility = View.GONE
            cardEpgNext.visibility = View.GONE
            cardEpgRange.visibility = View.GONE
            cardEpgBar.visibility = View.GONE
            epgEmpty.visibility = View.VISIBLE
            return
        }
        val now = EpgStore.now(ch.id, ch.name)
        val next = EpgStore.next(ch.id, ch.name)
        if (now != null) {
            cardEpgNow.visibility = View.VISIBLE
            cardEpgNow.text = "正在播 · ${now.t}"
            cardEpgRange.visibility = View.VISIBLE
            cardEpgRange.text = "${EpgStore.hhmm(now.s)} - ${EpgStore.hhmm(now.e)}"
            cardEpgBar.visibility = View.VISIBLE
            cardEpgBar.progress = if (now.e > now.s) {
                (((System.currentTimeMillis() - now.s) * 100) / (now.e - now.s)).toInt().coerceIn(0, 100)
            } else 0
        } else {
            cardEpgNow.visibility = View.GONE
            cardEpgRange.visibility = View.GONE
            cardEpgBar.visibility = View.GONE
        }
        if (next != null) {
            cardEpgNext.visibility = View.VISIBLE
            cardEpgNext.text = "接下来 ${EpgStore.hhmm(next.s)} ${next.t}"
        } else {
            cardEpgNext.visibility = View.GONE
        }
        val ups = EpgStore.upcoming(ch.id, ch.name, 5)
        epgEmpty.visibility = if (ups.isEmpty()) View.VISIBLE else View.GONE
        ups.forEachIndexed { i, p ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                val pad = dp(6)
                setPadding(0, pad / 2, 0, pad / 2)
            }
            val time = TextView(this).apply {
                text = EpgStore.hhmm(p.s)
                textSize = 13f
                setTextColor(
                    if (i == 0) ContextCompat.getColor(context, R.color.accent_text)
                    else ContextCompat.getColor(context, R.color.text_dim)
                )
                layoutParams = LinearLayout.LayoutParams(dp(42), ViewGroup.LayoutParams.WRAP_CONTENT)
            }
            val title = TextView(this).apply {
                text = p.t
                textSize = 14f
                setTextColor(
                    if (i == 0) Color.parseColor("#EDEDF2") else Color.parseColor("#A9A9B6")
                )
                ellipsize = TextUtils.TruncateAt.END
                maxLines = 1
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    marginStart = dp(12)
                }
            }
            row.addView(time)
            row.addView(title)
            epgUpcoming.addView(row)
        }
    }

    // ---------------- 收藏 ----------------

    private fun toggleFav(ch: LiveChannel) {
        lastStarTs = System.currentTimeMillis()
        val on = LiveMarkStore.toggleFav(ch.name, ch.url.ifEmpty { lineUrls(ch).firstOrNull().orEmpty() })
        renderFav(ch)
        adapter.notifyDataSetChanged()
        Toast.makeText(this, (if (on) "已收藏「" else "已取消收藏「") + ch.name + "」", Toast.LENGTH_SHORT).show()
        if (viewMode == VIEW_FAV && !on) rebuildChannels()
    }

    /** 第一次点只进入确认态，避免遥控误触一次清掉几十个频道 */
    private fun clearFavs() {
        if (!confirmClear) {
            confirmClear = true
            clearFavBtn.text = "再按一下确认清空"
            return
        }
        val n = LiveMarkStore.favUrls().size
        LiveMarkStore.clearFavs()
        confirmClear = false
        clearFavBtn.text = "清空收藏"
        clearFavBtn.visibility = View.GONE
        rebuildChannels()
        Toast.makeText(this, "已清除 $n 个收藏", Toast.LENGTH_SHORT).show()
    }

    // ---------------- 分类下拉 ----------------

    private fun toggleGroupMenu() {
        if (groupMenuWrap.visibility == View.VISIBLE) {
            groupMenuWrap.visibility = View.GONE
            return
        }
        groupMenu.removeAllViews()
        groups.forEachIndexed { i, g ->
            val row = layoutInflater.inflate(R.layout.item_live_group, groupMenu, false)
            row.findViewById<TextView>(R.id.groupName).text = g.name
            row.findViewById<TextView>(R.id.groupCount).text = "${g.channels.size} 个"
            row.findViewById<View>(R.id.groupMark).setBackgroundColor(
                if (i == groupIdx) ContextCompat.getColor(this, R.color.accent) else Color.TRANSPARENT
            )
            row.isSelected = i == groupIdx
            row.findViewById<TextView>(R.id.groupName).setTextColor(
                if (i == groupIdx) ContextCompat.getColor(this, R.color.accent_text)
                else ContextCompat.getColor(this, R.color.text_body)
            )
            row.setOnClickListener {
                groupMenuWrap.visibility = View.GONE
                pickGroup(i)
            }
            groupMenu.addView(row)
        }
        groupMenuWrap.visibility = View.VISIBLE
        groupMenuWrap.setOnClickListener { groupMenuWrap.visibility = View.GONE }
        groupMenu.post { (groupMenu.getChildAt(0) as? View)?.requestFocus() }
    }

    // ---------------- 播放 ----------------

    private fun play(ch: LiveChannel) {
        // 星标刚点过：同一次点击的冒泡不该切台
        if (System.currentTimeMillis() - lastStarTs < 600) return
        val urls = lineUrls(ch)
        if (urls.isEmpty()) return
        val key = ch.id.ifEmpty { ch.name }
        // 线路优先级：预览此刻真正在播的 > 上次能播的 > 第一条
        var start = 0
        if (previewPlayingUrl.isNotEmpty()) {
            val i = urls.indexOf(previewPlayingUrl)
            if (i >= 0) start = i
        } else {
            val good = LiveMarkStore.lastGood(key)
            val i = urls.indexOf(good)
            if (i >= 0) start = i
        }
        val chIdx = channels.indexOf(ch).let { if (it >= 0) it else focusIdx }
        playerLauncher.launch(LivePlayerActivity.open(this, channels, chIdx, start))
    }

    // ---------------- 顶栏 ↔ 频道列表 焦点互通 ----------------

    /**
     * 遥控器在列表第一排按「上」时，焦点原本会一路跳到左侧导航，
     * 顶栏的「收藏 / 全部频道」永远摸不到（那两个 pill 是可聚焦的，只是几何上没挨着列表）。
     * 这里直接把上下两头的焦点接起来：第一排按上给 pill，pill 上按下回第一个台。
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> if (gridAtTop()) {
                    tabAll.requestFocus()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_DOWN -> if (headerFocused() && (chGrid.adapter?.itemCount ?: 0) > 0) {
                    focusChannel(0)
                    return true
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }

    /** 焦点在频道列表第一排（两列网格，所以是第一二个） */
    private fun gridAtTop(): Boolean {
        if (chGrid.visibility != View.VISIBLE) return false
        val f = currentFocus ?: return false
        var item: View = f
        while (item.parent != null && item.parent !== chGrid) item = item.parent as? View ?: return false
        if (item.parent !== chGrid) return false
        return chGrid.getChildAdapterPosition(item) <= 1
    }

    private fun headerFocused(): Boolean = currentFocus === tabFav || currentFocus === tabAll

    private fun focusChannel(idx: Int) {
        chGrid.post {
            val vh = chGrid.findViewHolderForAdapterPosition(idx)
            if (vh != null) {
                vh.itemView.requestFocus()
            } else {
                chGrid.scrollToPosition(idx)
                chGrid.post { chGrid.findViewHolderForAdapterPosition(idx)?.itemView?.requestFocus() }
            }
        }
    }

    // ---------------- 数字键选台 ----------------

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if (keyCode in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9) {
            val digit = keyCode - KeyEvent.KEYCODE_0
            val idx = if (digit == 0) 9 else digit - 1
            if (idx < channels.size) {
                val ch = channels[idx]
                val pos = adapter.posOf(ch)
                if (pos >= 0) {
                    chGrid.scrollToPosition(pos)
                    val old = focusIdx
                    focusIdx = idx
                    adapter.notifyItemChanged(old)
                    adapter.notifyItemChanged(focusIdx)
                    showFocus()
                }
            }
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        preview.close()
        super.onDestroy()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    // ================= 频道小卡 =================

    /**
     * 台标文字：CCTV-1 → C01、CETV-3 → CE3、汉字取前两个、英文取前三个（见 [Logos.text]）。
     * 台标底色按频道名散列取稳定色，同名永远同色。
     */
    inner class CardAdapter : RecyclerView.Adapter<CardAdapter.VH>() {

        private val items = mutableListOf<LiveChannel>()

        fun submit(list: List<LiveChannel>) {
            items.clear(); items.addAll(list); notifyDataSetChanged()
        }

        fun posOf(ch: LiveChannel): Int =
            items.indexOfFirst { it.name == ch.name && it.url == ch.url }

        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val logoBg: View = v.findViewById(R.id.chLogoBg)
            val logo: TextView = v.findViewById(R.id.chLogo)
            val logoImg: android.widget.ImageView = v.findViewById(R.id.chLogoImg)
            val name: TextView = v.findViewById(R.id.chName)
            val epgNow: TextView = v.findViewById(R.id.chEpgNow)
            val sub: TextView = v.findViewById(R.id.chSub)
            val fav: TextView = v.findViewById(R.id.chFav)
        }

        override fun onCreateViewHolder(p: ViewGroup, t: Int): VH =
            VH(LayoutInflater.from(p.context).inflate(R.layout.item_live_card, p, false))

        override fun onBindViewHolder(h: VH, pos: Int) {
            val ch = items[pos]
            val urls = lineUrls(ch)
            h.name.text = ch.name
            val lt = Logos.text(ch.name)
            h.logo.text = lt
            // 方块宽度固定 56dp，字多的按字数缩，塞不下就再小一档
            h.logo.textSize = when (lt.length) {
                1 -> 19f
                2 -> if (lt.all { it.code < 128 }) 16f else 15f
                3 -> 12f
                else -> 10f
            }
            val bg = ContextCompat.getDrawable(this@LiveActivity, R.drawable.live_logo_bg)?.mutate()
            bg?.setTint(Logos.color(ch.name))
            h.logoBg.background = bg
            // 台标图片：源里有 tvg-logo 就盖在文字台标上；没有或加载失败就保住首字，不留空块。
            // tag 记录当前地址，复用时地址没变就不重新 load，避免滚动闪烁。
            if (h.logoImg.tag != ch.logo) {
                h.logoImg.tag = ch.logo
                h.logoImg.visibility = View.GONE
                if (ch.logo.isNotBlank()) {
                    h.logoImg.load(ch.logo) {
                        crossfade(false)
                        listener(onSuccess = { _, _ ->
                            if (h.logoImg.tag == ch.logo) h.logoImg.visibility = View.VISIBLE
                        })
                    }
                }
            }
            val now = EpgStore.now(ch.id, ch.name)
            if (now != null) {
                h.epgNow.visibility = View.VISIBLE
                h.epgNow.text = "正在播 · ${now.t}"
                // 原版：now 11 #FFD9BC；next/线路 10 #6E6E7A
                h.sub.text = EpgStore.next(ch.id, ch.name)?.let {
                    "接下来 ${EpgStore.hhmm(it.s)} ${it.t}"
                } ?: (if (urls.size > 1) "${urls.size} 条线路" else "单线路")
                h.sub.textSize = 10f
                h.sub.setTextColor(Color.parseColor("#6E6E7A"))
            } else {
                h.epgNow.visibility = View.GONE
                h.sub.text = if (urls.size > 1) "${urls.size} 条线路" else "单线路"
                h.sub.textSize = 11.5f
                h.sub.setTextColor(Color.parseColor("#7E7E8A"))
            }
            val faved = LiveMarkStore.isFavAny(urls)
            h.fav.text = if (faved) "★" else "☆"
            h.fav.setTextColor(
                if (faved) Color.parseColor("#FFB300")
                else ContextCompat.getColor(this@LiveActivity, R.color.text_faint)
            )
            h.itemView.isSelected = pos == focusIdx
            h.itemView.setOnClickListener {
                if (System.currentTimeMillis() - lastStarTs < 600) return@setOnClickListener
                val old = focusIdx
                focusIdx = h.bindingAdapterPosition.coerceAtLeast(0)
                if (focusIdx != old) {
                    adapter.notifyItemChanged(old)
                    adapter.notifyItemChanged(focusIdx)
                }
                chGrid.smoothScrollToPosition(focusIdx)
                showFocus()
            }
            h.fav.setOnClickListener { toggleFav(ch) }
        }

        override fun getItemCount() = items.size
    }
}
