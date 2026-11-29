package com.cubacupa.mytvbox

import android.content.Context
import android.content.Intent
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.text.Editable
import android.text.SpannableString
import android.text.Spanned
import android.text.TextWatcher
import android.text.style.ReplacementSpan
import android.view.Gravity
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.AlphaAnimation
import android.view.animation.Animation
import android.widget.EditText
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import coil.load
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 网络电台。
 *
 * 左半边是一台「会说话的收音机」：液晶屏上只有真数据——台名、台标、当前节目、
 * 节目进度、下一档；按键全是真功能（音量、上一台/下一台、收藏、节目单）。
 * 右半边是电台库：分类下拉 + 搜索 + 电台列表。
 * 节目单来自电台自己的 EPG（RadioEpg）：直播那套 xmltv 只有电视台，电台一条都没有；
 * 找得到就显示，找不到就留空，绝不为凑界面编节目名。
 */
class RadioActivity : AppCompatActivity() {

    // ---- 视图 ----
    private lateinit var navBar: LinearLayout
    private lateinit var status: TextView
    private lateinit var lcd: View
    private lateinit var lcdState: TextView
    private lateinit var lcdClock: TextView
    private lateinit var lcdName: TextView
    private lateinit var lcdSub: TextView
    private lateinit var lcdLogo: ImageView
    private lateinit var epgNowBox: View
    private lateinit var lcdEpgNow: TextView
    private lateinit var lcdEpgBar: android.widget.ProgressBar
    private lateinit var lcdEpgNext: TextView
    private lateinit var wave: WaveView
    private lateinit var btnFav: TextView
    private lateinit var btnPlay: TextView
    private lateinit var ptabRec: TextView
    private lateinit var ptabFav: TextView
    private lateinit var ptabRecent: TextView
    private lateinit var presetGrid: RecyclerView
    private lateinit var presetEmpty: TextView
    private lateinit var libSearch: EditText
    private lateinit var libGroup: TextView
    private lateinit var stationList: RecyclerView
    private lateinit var libEmpty: TextView

    // ---- 状态 ----
    private var all: List<RadioStation> = emptyList()
    private var cur: RadioStation? = null
    private var playing = false
    private var pausedByLeave = false
    private var stateText = ""
    private var err = ""
    private var vol = 65
    private var volOsd: PopupWindow? = null
    private var group = "全部电台"
    private var kw = ""
    private var groupMenu: PopupWindow? = null
    private var epgMenu: PopupWindow? = null
    private var ptab = PTAB_REC
    private var presetList: List<RadioStation> = emptyList()
    private var viewCache: List<RadioStation> = emptyList()

    private lateinit var player: RadioPlayer
    private lateinit var tileAdapter: TileAdapter
    private lateinit var rowAdapter: RowAdapter

    private val clockFmt = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val epgFmt = object : TextWatcher {
        override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
        override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
        override fun afterTextChanged(s: Editable?) {
            kw = s?.toString().orEmpty()
            refreshList()
        }
    }

    companion object {
        const val PTAB_REC = 0
        const val PTAB_FAV = 1
        const val PTAB_RECENT = 2
        fun open(ctx: Context) = ctx.startActivity(Intent(ctx, RadioActivity::class.java))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_radio)
        bindViews()
        NavBar.build(this, navBar, NavBar.RADIO)

        player = RadioPlayer(this)
        player.onState = { s -> runOnUiThread { onPlayerState(s) } }
        player.onFail = { m ->
            runOnUiThread {
                // 全文塞状态行（ellipsize 会截头，改成显示尾部错误码更有用）
                err = m
                playing = false
                stateText = ""
                renderLcd()
                status.text = m
            }
        }

        tileAdapter = TileAdapter { s -> selectStation(s, true) }
        presetGrid.layoutManager = GridLayoutManager(this, 6)
        presetGrid.adapter = tileAdapter

        rowAdapter = RowAdapter { s -> selectStation(s, true) }
        stationList.layoutManager = LinearLayoutManager(this)
        stationList.adapter = rowAdapter
        // 换台键（上一台/下一台）走「用户眼前看到的顺序」
        stationList.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) = Unit
        })

        libSearch.addTextChangedListener(epgFmt)
        libGroup.setOnClickListener { showGroupMenu() }
        btnFav.setOnClickListener { toggleFav() }
        btnPlay.setOnClickListener { togglePlay() }
        val volDown = findViewById<TextView>(R.id.btnVolDown)
        val volUp = findViewById<TextView>(R.id.btnVolUp)
        val btnPrev = findViewById<TextView>(R.id.btnPrev)
        val btnNext = findViewById<TextView>(R.id.btnNext)
        val btnEpg = findViewById<TextView>(R.id.btnEpg)
        volDown.setOnClickListener { setVol(vol - 5) }
        volUp.setOnClickListener { setVol(vol + 5) }
        btnPrev.setOnClickListener { step(-1) }
        btnNext.setOnClickListener { step(1) }
        btnEpg.setOnClickListener { showEpgPanel() }
        // 图标嵌进文字（跟收藏的星星一样紧贴字尾），不用 drawableEnd——ROM 会把它推到按钮右边缘
        btnPrev.text = trailingIcon("上一台", R.drawable.ic_radio_prev)
        btnNext.text = trailingIcon("下一台", R.drawable.ic_radio_next)
        btnEpg.text = trailingIcon("节目单", R.drawable.ic_radio_epg)
        // 面板按键向下都到播放键，别让空间导航飘到别处
        listOf(volDown, volUp, btnPrev, btnNext, btnFav, btnEpg).forEach {
            it.nextFocusDownId = R.id.btnPlay
        }
        ptabRec.setOnClickListener { setPtab(PTAB_REC) }
        ptabFav.setOnClickListener { setPtab(PTAB_FAV) }
        ptabRecent.setOnClickListener { setPtab(PTAB_RECENT) }

        RadioStore.init(this)
        vol = RadioStore.volume()
        RadioApi.init(this)
        wave.live = false
        tickClock()
        renderPtab()
        boot()

        // 时钟每 20 秒对一次表（顺带刷新「正在播」进度，EPG 到点换节目）
        lifecycleScope.launch {
            while (true) {
                kotlinx.coroutines.delay(20_000)
                runOnUiThread {
                    tickClock()
                    renderLcd()
                }
            }
        }
    }

    private fun bindViews() {
        navBar = findViewById(R.id.navBar)
        status = findViewById(R.id.radioStatus)
        lcd = findViewById(R.id.lcd)
        lcdState = findViewById(R.id.lcdState)
        lcdClock = findViewById(R.id.lcdClock)
        lcdName = findViewById(R.id.lcdName)
        lcdSub = findViewById(R.id.lcdSub)
        lcdLogo = findViewById(R.id.lcdLogo)
        epgNowBox = findViewById(R.id.epgNowBox)
        lcdEpgNow = findViewById(R.id.lcdEpgNow)
        lcdEpgBar = findViewById(R.id.lcdEpgBar)
        lcdEpgNext = findViewById(R.id.lcdEpgNext)
        wave = findViewById(R.id.wave)
        btnFav = findViewById(R.id.btnFav)
        btnPlay = findViewById(R.id.btnPlay)
        ptabRec = findViewById(R.id.ptabRec)
        ptabFav = findViewById(R.id.ptabFav)
        ptabRecent = findViewById(R.id.ptabRecent)
        presetGrid = findViewById(R.id.presetGrid)
        presetEmpty = findViewById(R.id.presetEmpty)
        libSearch = findViewById(R.id.libSearch)
        libGroup = findViewById(R.id.libGroup)
        stationList = findViewById(R.id.stationList)
        libEmpty = findViewById(R.id.libEmpty)
    }

    // ---------------- 启动 ----------------

    private fun boot() {
        lifecycleScope.launch {
            if (!RadioApi.has()) {
                status.text = "正在准备电台列表…"
                val errText = RadioApi.load(this@RadioActivity, false)
                if (errText.isNotEmpty() && !RadioApi.has()) {
                    status.text = "电台列表加载失败：$errText"
                    libEmpty.text = "电台列表加载失败：$errText"
                    libEmpty.visibility = View.VISIBLE
                    stationList.visibility = View.GONE
                    return@launch
                }
            }
            all = RadioApi.list()
            presetList = RadioApi.presets()
            status.text = listOf(
                "${RadioApi.count()} 套",
                RadioApi.ageText().ifEmpty { if (RadioApi.isBuiltin()) "内置电台库" else "" },
            ).filter { it.isNotEmpty() }.joinToString(" · ")
            // 自动接播上次听的台；没有就选精选第一个，进页面直接出声
            val lastSid = RadioStore.lastSid()
            var start = if (lastSid.isNotEmpty()) RadioApi.find(lastSid) else null
            if (start == null && presetList.isNotEmpty()) start = presetList[0]
            if (start != null) selectStation(start, true) else refreshList()
            renderPtab()
            // 缓存过期就悄悄换一份新的，不打扰当前播放
            if (!RadioApi.isFresh()) {
                val e = RadioApi.load(this@RadioActivity, true)
                if (e.isEmpty() && RadioApi.list() != all) {
                    all = RadioApi.list()
                    presetList = RadioApi.presets()
                    refreshList()
                    renderPtab()
                }
            }
            // 节目单是后台异步落盘的，到位后自己出现
            val changed = RadioEpg.ensure(this@RadioActivity)
            if (changed) runOnUiThread {
                renderLcd()
                rowAdapter.notifyDataSetChanged()
            }
        }
    }

    // ---------------- 播放 ----------------

    private fun selectStation(s: RadioStation, autoplay: Boolean) {
        cur = s
        err = ""
        if (!autoplay) player.prime(s.streams)
        renderLcd()
        renderFav()
        refreshList()
        if (autoplay) {
            // 别抢在出声之前就写「正在播放」：状态位先挂「正在连接」，
            // 引擎真的进 playing 才由 onPlayerState 换回来（声波也跟着它起跳）
            stateText = "正在连接"
            playing = true
            renderLcd()
            player.open(s.streams, vol, true)
            RadioStore.markPlayed(s.sid)
            renderPtab()
        }
    }

    private fun onPlayerState(s: String) {
        when (s) {
            "playing" -> { playing = true; stateText = ""; err = "" }
            "paused" -> { playing = false; stateText = "" }
            "buffering" -> { err = ""; stateText = "正在连接" }
            "error" -> { playing = false; stateText = "" }
        }
        renderLcd()
    }

    private fun togglePlay() {
        val c = cur ?: return
        if (playing) {
            player.pause()
            playing = false
        } else {
            playing = true
            stateText = ""
            err = ""
            player.resume()
            RadioStore.markPlayed(c.sid)
            renderPtab()
        }
        renderLcd()
    }

    /** 上一台/下一台：走当前可见列表，跟用户眼前看到的顺序一致 */
    private fun step(delta: Int) {
        val view = visibleList()
        if (view.isEmpty()) return
        val curSid = cur?.sid.orEmpty()
        val idx = view.indexOfFirst { it.sid == curSid }
        val next = if (idx < 0) 0 else (idx + delta + view.size) % view.size
        selectStation(view[next], true)
    }

    private fun setVol(v: Int) {
        vol = v.coerceIn(0, 100)
        RadioStore.setVolume(vol)
        player.setVolume(vol)
        showVolOsd()
    }

    private fun toggleFav() {
        val c = cur ?: return
        RadioStore.toggleFav(c.sid)
        renderFav()
        renderPtab()
        refreshList()
    }

    private fun setPtab(t: Int) {
        ptab = t
        renderPtab()
    }

    // ---------------- 列表 ----------------

    private fun visibleList(): List<RadioStation> {
        val raw = when (group) {
            "全部电台" -> all
            else -> all.filter { RadioApi.groupOf(it) == group }
        }
        val k = kw.trim().lowercase()
        if (k.isEmpty()) return raw
        return raw.filter {
            (it.name + " " + it.cat + " " + it.loc + " " + it.country).lowercase().contains(k)
        }
    }

    private fun refreshList() {
        viewCache = visibleList()
        rowAdapter.submit(viewCache)
        libEmpty.visibility = if (viewCache.isEmpty()) View.VISIBLE else View.GONE
        stationList.visibility = if (viewCache.isEmpty()) View.GONE else View.VISIBLE
        libEmpty.text = when {
            kw.isNotBlank() -> "没有匹配的台"
            RadioApi.has() -> "这个分类下暂时没有台"
            else -> "正在准备电台列表…"
        }
    }

    private fun ptabList(): List<RadioStation> = when (ptab) {
        PTAB_FAV -> RadioStore.favs().mapNotNull { RadioApi.find(it) }
        PTAB_RECENT -> RadioStore.recents().mapNotNull { RadioApi.find(it) }
        else -> presetList
    }

    private fun renderPtab() {
        val lists = listOf(ptabRec, ptabFav, ptabRecent)
        lists[0].isSelected = ptab == PTAB_REC
        lists[1].isSelected = ptab == PTAB_FAV
        lists[2].isSelected = ptab == PTAB_RECENT
        lists[0].text = "推荐 ${presetList.size}"
        lists[1].text = "收藏 ${RadioStore.favs().size}"
        lists[2].text = "最近 ${RadioStore.recents().size}"
        val list = ptabList()
        tileAdapter.submit(list, cur?.sid.orEmpty())
        presetGrid.visibility = if (list.isEmpty()) View.GONE else View.VISIBLE
        presetEmpty.visibility = if (list.isEmpty()) View.VISIBLE else View.GONE
        presetEmpty.text = if (ptab == PTAB_FAV) "还没有收藏的台" else "还没有听过的台"
    }

    // ---------------- 液晶屏 ----------------

    private fun statusText(): String = when {
        err.isNotEmpty() -> err
        stateText.isNotEmpty() -> stateText
        playing -> "正在播放"
        else -> "已暂停"
    }

    private fun renderFav() {
        val on = cur != null && RadioStore.isFav(cur!!.sid)
        btnFav.text = if (on) "已收藏 ★" else "收藏 ☆"
        btnFav.isSelected = on
    }

    /** 文字后面跟一个小图标：文字与图标之间留一个空格，图标按文字中线对齐 */
    private fun trailingIcon(label: String, icon: Int): SpannableString {
        val d = ContextCompat.getDrawable(this, icon)!!
        val size = dp(12)
        d.setBounds(0, 0, size, size)
        val sp = SpannableString("$label   ")
        sp.setSpan(CenteredIconSpan(d), label.length + 1, label.length + 2,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return sp
    }

    /** 播放键文字：图标嵌在文字里一起居中，避免 ROM 把 drawableStart 贴到按钮边缘 */
    private fun playLabel(): SpannableString {
        val label = if (playing) "暂停" else "播放"
        val icon = if (playing) R.drawable.ic_radio_pause else R.drawable.ic_radio_play
        val d = ContextCompat.getDrawable(this, icon)!!
        val size = dp(17)
        d.setBounds(0, 0, size, size)
        val sp = SpannableString("  $label")
        sp.setSpan(CenteredIconSpan(d), 0, 1, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        return sp
    }

    /**
     * 图标按文字中线对齐。ImageSpan 的 ALIGN_CENTER 对齐的是行盒中心，
     * 行盒上下留白不对称时图标就会往上飘；这里直接拿基线和字体 ascent/descent
     * 算文字中线，图标放上去才和汉字真正齐平。
     */
    private class CenteredIconSpan(private val icon: android.graphics.drawable.Drawable) :
        ReplacementSpan() {
        override fun getSize(
            paint: Paint, text: CharSequence, start: Int, end: Int,
            fm: Paint.FontMetricsInt?,
        ): Int {
            val h = icon.bounds.height()
            if (fm != null && h > fm.descent - fm.ascent) {
                val diff = h - (fm.descent - fm.ascent)
                fm.ascent -= diff / 2
                fm.descent += diff - diff / 2
            }
            return icon.bounds.width()
        }

        override fun draw(
            canvas: Canvas, text: CharSequence, start: Int, end: Int,
            x: Float, top: Int, y: Int, bottom: Int, paint: Paint,
        ) {
            val fm = paint.fontMetricsInt
            val center = y + (fm.ascent + fm.descent) / 2f
            canvas.save()
            canvas.translate(x, center - icon.bounds.height() / 2f)
            icon.draw(canvas)
            canvas.restore()
        }
    }

    private fun renderLcd() {
        val c = cur
        lcdName.text = c?.name ?: "—"
        lcdSub.text = c?.let { subOf(it) }.orEmpty()
        if (c != null && c.logo.isNotEmpty()) {
            lcdLogo.visibility = View.VISIBLE
            lcdLogo.load(c.logo) { crossfade(false) }
        } else {
            lcdLogo.setImageDrawable(null)
            lcdLogo.visibility = View.GONE
        }
        lcdState.text = statusText()
        // 错误详情往往比「这个台的线路都连不上」更有用，截断时保尾不保头
        if (err.isNotEmpty()) {
            lcdState.ellipsize = android.text.TextUtils.TruncateAt.START
        } else {
            lcdState.ellipsize = android.text.TextUtils.TruncateAt.END
        }
        lcdState.setTextColor(
            if (err.isNotEmpty()) Color.parseColor("#7C2F1E")
            else ContextCompat.getColor(this, R.color.lcd_ink_dim)
        )
        btnPlay.text = playLabel()
        wave.text = c?.name.orEmpty()
        wave.live = playing && err.isEmpty() && stateText.isEmpty()

        // 当前节目：没有节目单就整块不画，不留空框
        val nowProg = c?.let { RadioEpg.now(it.name) }
        val nextProg = c?.let { RadioEpg.next(it.name) }
        if (nowProg != null) {
            epgNowBox.visibility = View.VISIBLE
            lcdEpgNow.text = nowProg.title + "  " + RadioEpg.hhmm(nowProg.start) + "—" + RadioEpg.hhmm(nowProg.end)
            lcdEpgBar.progress = if (nowProg.end > nowProg.start) {
                (((System.currentTimeMillis() - nowProg.start) * 100) / (nowProg.end - nowProg.start))
                    .toInt().coerceIn(0, 100)
            } else 0
        } else {
            epgNowBox.visibility = View.GONE
        }
        lcdEpgNext.text = nextProg?.let { "下一档 ${RadioEpg.hhmm(it.start)} · ${it.title}" }.orEmpty()
        tickClock()
    }

    private fun tickClock() {
        lcdClock.text = clockFmt.format(Date())
    }

    private fun subOf(s: RadioStation): String {
        val parts = mutableListOf<String>()
        if (s.loc.isNotEmpty()) parts.add(s.loc)
        if (s.cat.isNotEmpty()) parts.add(s.cat)
        if (parts.isEmpty()) parts.add(if (s.country.isNotEmpty()) s.country else "网络电台")
        return parts.joinToString(" · ")
    }

    private fun fmtOf(s: RadioStation): String =
        if (s.streams.any { it.contains(".m3u8") }) "HLS" else "MP3"

    // ---------------- 分类下拉 / 节目单 / 音量 OSD ----------------

    /** 「全部电台」在按钮上简写成「全部」，内部 group 值保持不变（过滤要用） */
    private fun shortGroup(g: String) = if (g == "全部电台") "全部" else g

    private fun showGroupMenu() {
        if (groupMenu != null) { groupMenu?.dismiss(); groupMenu = null; return }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(this@RadioActivity, R.drawable.radio_menu_bg)
            val pad = dp(6)
            setPadding(pad, pad, pad, pad)
        }
        for (g in RadioApi.groups()) {
            val tv = TextView(this).apply {
                text = if (g == "全部电台") "$g  ${RadioApi.count()}" else "$g  ${RadioApi.countOf(g)}"
                textSize = 11.5f
                setTextColor(if (g == group) ContextCompat.getColor(context, R.color.accent_text) else ContextCompat.getColor(context, R.color.text_body))
                background = ContextCompat.getDrawable(context, R.drawable.radio_row_bg)
                if (g == group) isSelected = true
                setPadding(dp(10), dp(7), dp(10), dp(7))
                isFocusable = true
                isClickable = true
                setOnClickListener {
                    group = g
                    libGroup.text = "${shortGroup(g)} ▾"
                    refreshList()
                    groupMenu?.dismiss()
                    groupMenu = null
                    libGroup.requestFocus()
                }
            }
            content.addView(tv)
        }
        groupMenu = PopupWindow(content, dp(180), ViewGroup.LayoutParams.WRAP_CONTENT, true)
        groupMenu?.isOutsideTouchable = true
        groupMenu?.showAsDropDown(libGroup, 0, dp(4))
        content.post { content.findFocus() }
        // 让第一项拿焦点，遥控器能直接按
        val first = content.getChildAt(0) as? TextView
        first?.post { first.requestFocus() }
    }

    private fun showEpgPanel() {
        val c = cur
        if (c == null) {
            Toast.makeText(this, "先选一个台", Toast.LENGTH_SHORT).show()
            return
        }
        if (epgMenu != null) { epgMenu?.dismiss(); epgMenu = null; return }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = ContextCompat.getDrawable(this@RadioActivity, R.drawable.radio_menu_bg)
            setPadding(dp(16), dp(14), dp(16), dp(14))
        }
        val titleRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL; gravity = Gravity.CENTER_VERTICAL }
        val titleCol = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        titleCol.addView(TextView(this).apply {
            text = "今日节目单"
            textSize = 15f
            setTextColor(Color.WHITE)
            textStyleBold()
        })
        titleCol.addView(TextView(this).apply {
            text = "${c.name} · 今天"
            textSize = 10f
            setTextColor(ContextCompat.getColor(context, R.color.text_dim))
            setPadding(0, dp(4), 0, 0)
        })
        titleRow.addView(titleCol, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        val close = TextView(this).apply {
            text = "✕"
            textSize = 15f
            setTextColor(ContextCompat.getColor(context, R.color.text_dim))
            setPadding(dp(6), dp(6), dp(6), dp(6))
            isFocusable = true
            isClickable = true
            setOnClickListener { epgMenu?.dismiss(); epgMenu = null }
        }
        titleRow.addView(close)
        content.addView(titleRow)

        val list = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@RadioActivity)
            overScrollMode = View.OVER_SCROLL_NEVER
        }
        val now = System.currentTimeMillis()
        val rows = RadioEpg.day(c.name).map { p ->
            Triple(RadioEpg.hhmm(p.start) + "—" + RadioEpg.hhmm(p.end), p.title, p.start <= now && now < p.end)
        }.ifEmpty { listOf(Triple("", "这个台暂时没有节目单", false)) }
        list.adapter = EpgAdapter(rows)
        content.addView(
            list,
            LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f).apply { topMargin = dp(8) },
        )

        val wrap = FrameLayout(this).apply {
            setBackgroundColor(0xB8000000.toInt())
            setOnClickListener { epgMenu?.dismiss(); epgMenu = null }
        }
        val panel = FrameLayout(this).apply { addView(content) }
        val lp = FrameLayout.LayoutParams(dp(400), dp(360), Gravity.CENTER)
        wrap.addView(panel, lp)
        epgMenu = PopupWindow(wrap, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, true)
        epgMenu?.isOutsideTouchable = false
        epgMenu?.showAtLocation(lcd, Gravity.CENTER, 0, 0)
        close.post { close.requestFocus() }
    }

    private fun TextView.textStyleBold() { paint.isFakeBoldText = true }

    private fun showVolOsd() {
        volOsd?.dismiss()
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = ContextCompat.getDrawable(this@RadioActivity, R.drawable.radio_menu_bg)
            setPadding(dp(12), 0, dp(12), 0)
        }
        row.addView(TextView(this).apply {
            text = "音量"
            textSize = 11f
            setTextColor(ContextCompat.getColor(context, R.color.text_body))
            letterSpacing = 0.1f
        })
        val barWrap = FrameLayout(this)
        val bg = View(this).apply { setBackgroundColor(0xFF3B3C45.toInt()) }
        val fg = View(this).apply { setBackgroundColor(ContextCompat.getColor(context, R.color.accent)) }
        barWrap.addView(bg, FrameLayout.LayoutParams(dp(140), dp(6)))
        barWrap.addView(fg, FrameLayout.LayoutParams(dp(140) * vol / 100, dp(6)))
        val barLp = LinearLayout.LayoutParams(dp(140), dp(6)).apply { marginStart = dp(10); marginEnd = dp(10) }
        row.addView(barWrap, barLp)
        row.addView(TextView(this).apply {
            text = vol.toString()
            textSize = 12f
            setTextColor(ContextCompat.getColor(context, R.color.accent_text))
            textStyleBold()
        })
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL; gravity = Gravity.TOP }
        box.addView(row, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(36)).apply { topMargin = dp(220) })

        volOsd = PopupWindow(box, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT, false)
        volOsd?.isTouchable = false
        volOsd?.showAtLocation(lcd, Gravity.NO_GRAVITY, 0, 0)
        val anim = AlphaAnimation(1f, 0f).apply {
            duration = 600
            startOffset = 1000
            setAnimationListener(object : Animation.AnimationListener {
                override fun onAnimationStart(a: Animation?) = Unit
                override fun onAnimationRepeat(a: Animation?) = Unit
                override fun onAnimationEnd(a: Animation?) { volOsd?.dismiss(); volOsd = null }
            })
        }
        box.startAnimation(anim)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        // 左右键在收音机区就是换台；在输入框/菜单里交回系统处理
        if (groupMenu == null && epgMenu == null && !libSearch.hasFocus()) {
            when (keyCode) {
                KeyEvent.KEYCODE_MEDIA_PREVIOUS -> { step(-1); return true }
                KeyEvent.KEYCODE_MEDIA_NEXT -> { step(1); return true }
                KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> { togglePlay(); return true }
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onPause() {
        super.onPause()
        // 离开电台页（切到别的页 / 回主页 / 按 HOME）自动暂停
        pausedByLeave = playing
        if (playing) player.pause()
    }

    override fun onResume() {
        super.onResume()
        // 回到电台页继续出声（新建的 Activity 由 boot() 里直接起播）
        if (cur != null && (pausedByLeave || !playing)) {
            pausedByLeave = false
            playing = true
            stateText = ""
            err = ""
            player.resume()
            renderLcd()
        }
    }

    override fun onDestroy() {
        player.close()
        groupMenu?.dismiss()
        epgMenu?.dismiss()
        volOsd?.dismiss()
        super.onDestroy()
    }

    // ================= 台标格（推荐/收藏/最近） =================

    /** 黑胶封套底色：深→浅双色，按 sid 取模分配，同一个台颜色固定 */
    private val DISC_COLORS = arrayOf(
        intArrayOf(0xFF3A2A5E.toInt(), 0xFF8E6FC4.toInt()),
        intArrayOf(0xFF1E4A4A.toInt(), 0xFF4FA9A0.toInt()),
        intArrayOf(0xFF5A2A32.toInt(), 0xFFC2606E.toInt()),
        intArrayOf(0xFF4A3A18.toInt(), 0xFFC79A3A.toInt()),
        intArrayOf(0xFF1F3A5A.toInt(), 0xFF5E95C4.toInt()),
        intArrayOf(0xFF3A1E4A.toInt(), 0xFF9A5EC4.toInt()),
        intArrayOf(0xFF1E4A2A.toInt(), 0xFF5EBE72.toInt()),
        intArrayOf(0xFF4A2A1E.toInt(), 0xFFC47A4A.toInt()),
    )

    private fun rackColor(sid: String): IntArray {
        var h = 0
        for (ch in sid) h = (h * 31 + ch.code) % 9973
        return DISC_COLORS[h % DISC_COLORS.size]
    }

    inner class TileAdapter(private val onClick: (RadioStation) -> Unit) :
        RecyclerView.Adapter<TileAdapter.VH>() {

        private val items = mutableListOf<RadioStation>()
        private var curSid = ""

        fun submit(list: List<RadioStation>, currentSid: String) {
            // 列表内容没变只换选中台时，用局部刷新——notifyDataSetChanged 会把
            // 正持有焦点的格子一起重建，焦点就飘到导航条去了。
            val same = items.size == list.size &&
                items.zip(list).all { it.first.sid == it.second.sid }
            items.clear(); items.addAll(list); curSid = currentSid
            if (same) for (i in items.indices) notifyItemChanged(i)
            else notifyDataSetChanged()
        }

        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val box: FrameLayout = v.findViewById(R.id.tileBox)
            val letter: TextView = v.findViewById(R.id.tileLetter)
            val logo: ImageView = v.findViewById(R.id.tileLogo)
            val name: TextView = v.findViewById(R.id.tileName)
        }

        override fun onCreateViewHolder(p: ViewGroup, t: Int): VH =
            VH(LayoutInflater.from(p.context).inflate(R.layout.item_radio_tile, p, false))

        override fun onBindViewHolder(h: VH, pos: Int) {
            val s = items[pos]
            h.name.text = s.name
            h.letter.text = s.name.take(1)
            if (s.logo.isNotEmpty()) {
                h.logo.visibility = View.VISIBLE
                h.logo.load(s.logo) { crossfade(false) }
            } else {
                h.logo.setImageDrawable(null)
                h.logo.visibility = View.GONE
            }
            h.itemView.isSelected = s.sid == curSid
            h.itemView.setOnClickListener {
                onClick(s)
                // 点击会触发 renderPtab 刷新；无论列表是否重建，都把焦点落回这个格子本身，
                // 不让它飘到导航条。
                presetGrid.post { h.itemView.requestFocus() }
            }
            // 第一排（6 列）按上键回到当前选中的 推荐/收藏/最近 标签，
            // 不让它按空间导航跑到别处去。
            h.itemView.nextFocusUpId = if (pos < 6) {
                when (ptab) {
                    PTAB_FAV -> R.id.ptabFav
                    PTAB_RECENT -> R.id.ptabRecent
                    else -> R.id.ptabRec
                }
            } else View.NO_ID
        }

        override fun getItemCount() = items.size
    }

    // ================= 电台库列表行 =================

    inner class RowAdapter(private val onClick: (RadioStation) -> Unit) :
        RecyclerView.Adapter<RowAdapter.VH>() {

        private val items = mutableListOf<RadioStation>()

        fun submit(list: List<RadioStation>) {
            items.clear(); items.addAll(list); notifyDataSetChanged()
        }

        inner class VH(v: View) : RecyclerView.ViewHolder(v) {
            val letter: TextView = v.findViewById(R.id.rowLetter)
            val logo: ImageView = v.findViewById(R.id.rowLogo)
            val name: TextView = v.findViewById(R.id.rowName)
            val sub: TextView = v.findViewById(R.id.rowSub)
            val fmt: TextView = v.findViewById(R.id.rowFmt)
            val fav: TextView = v.findViewById(R.id.rowFav)
        }

        override fun onCreateViewHolder(p: ViewGroup, t: Int): VH =
            VH(LayoutInflater.from(p.context).inflate(R.layout.item_radio_row, p, false))

        override fun onBindViewHolder(h: VH, pos: Int) {
            val s = items[pos]
            h.name.text = s.name
            val nowProg = RadioEpg.now(s.name)
            h.sub.text = if (nowProg != null) "正在播 · ${nowProg.title}" else subOf(s)
            h.fmt.text = fmtOf(s)
            val on = RadioStore.isFav(s.sid)
            h.fav.text = if (on) "★" else "☆"
            h.fav.setTextColor(
                if (on) ContextCompat.getColor(this@RadioActivity, R.color.accent)
                else ContextCompat.getColor(this@RadioActivity, R.color.text_faint)
            )
            h.letter.text = s.name.take(1)
            if (s.logo.isNotEmpty()) {
                h.logo.visibility = View.VISIBLE
                h.logo.load(s.logo) { crossfade(false) }
            } else {
                h.logo.setImageDrawable(null)
                h.logo.visibility = View.GONE
            }
            h.itemView.isSelected = s.sid == cur?.sid
            h.itemView.setOnClickListener { onClick(s) }
            // 台列表按左键统一回到左侧的播放按钮，别按空间导航飘到搜台框/导航条
            h.itemView.nextFocusLeftId = R.id.btnPlay
            h.fav.nextFocusLeftId = R.id.btnPlay
            h.fav.setOnClickListener {
                RadioStore.toggleFav(s.sid)
                if (s.sid == cur?.sid) renderFav()
                renderPtab()
                rowAdapter.notifyItemChanged(pos)
            }
        }

        override fun getItemCount() = items.size
    }

    // ================= 节目单弹层 =================

    inner class EpgAdapter(private val rows: List<Triple<String, String, Boolean>>) :
        RecyclerView.Adapter<EpgAdapter.VH>() {

        inner class VH(v: TextView) : RecyclerView.ViewHolder(v) {
            val tv: TextView = v
        }

        override fun onCreateViewHolder(p: ViewGroup, t: Int): VH {
            val tv = TextView(this@RadioActivity).apply {
                textSize = 11.5f
                setPadding(dp(8), dp(7), dp(8), dp(7))
                background = ContextCompat.getDrawable(context, R.drawable.radio_row_bg)
            }
            return VH(tv)
        }

        override fun onBindViewHolder(h: VH, pos: Int) {
            val (time, title, now) = rows[pos]
            val text = if (time.isEmpty()) title else "$time  $title"
            h.tv.text = if (now) "$text　[正在播出]" else text
            h.tv.setTextColor(
                if (now) ContextCompat.getColor(this@RadioActivity, R.color.accent_text)
                else ContextCompat.getColor(this@RadioActivity, R.color.text_body)
            )
        }

        override fun getItemCount() = rows.size
    }
}
