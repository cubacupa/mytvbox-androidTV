package com.cubacupa.mytvbox

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.Gravity
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.analytics.AnalyticsListener
import androidx.media3.ui.PlayerView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import java.text.SimpleDateFormat
import java.util.Locale

/**
 * 点播播放器。三条骨架：
 * 1. gen 代次隔离——切集 / 换线路会重建 ExoPlayer，旧实例的异步回调一律丢弃；
 * 2. 起播先读 PlayProgress，退出前落盘；
 * 3. 整条线路从详情页传进来，上/下集不回详情页、不重新请求接口。
 *
 * 这台盒子用方向键遥控器（不是鸿蒙原版的鼠标式指针），所以保留 Media3 控制器 +
 * 方向键快进退 / 上下集 / OK 播放暂停，按钮不抢画面焦点。
 */
class PlayerActivity : AppCompatActivity() {

    private var player: ExoPlayer? = null
    private var listener: Player.Listener? = null
    private lateinit var rootView: FrameLayout
    private lateinit var playerView: PlayerView
    private lateinit var titleView: TextView
    private lateinit var hintView: TextView
    private lateinit var resView: TextView
    private lateinit var clockView: TextView
    /** 磁力播放时的下载速度（只在缓冲时出现） */
    private lateinit var speedView: TextView
    /** 手机没有菜单键，控制条出现时给一个字幕入口 */
    private var subBtn: TextView? = null
    /** 控制条中间那排的切集按钮（Media3 的 prev/next 因单 MediaItem 被隐藏，自己插两个） */
    private var prevEpBtn: TextView? = null
    private var nextEpBtn: TextView? = null
    private val ORANGE = 0xFFFF8A00.toInt()
    private val TEXT_DIM = 0xFFD0D0D0.toInt()

    /** 每次重建播放器 ++，所有回调入口先比代次 */
    private var gen = 0
    /** 已经就「限速卡顿」提示过的代次，切集重新算 */
    private var stuck115Gen = -1
    private var resolveJob: Job? = null
    /** 音轨提示每部片只说一次 */
    private var audioWarned = false
    /** 「有字幕，菜单键选字幕」每集只说一次 */
    private var textHinted = false
    /** 用户挑过的字幕（轨道号 + 语言），切集重建播放器后自动套用 */
    private var preferredTextKey: String? = null
    /** 找不到同轨道号时的退路：只按语言 + 名字匹配 */
    private var preferredTextSoft: String? = null
    /** 同语言多条时（文件没写简繁），用这份字幕在轨列表里的位次认人 */
    private var preferredTextPos = -1
    private var textRestored = false
    /** 字幕面板；非空表示正开着 */
    private var subPanel: View? = null

    private var url = ""
    private var headers: Map<String, String> = emptyMap()
    private var kind = ""
    private var title = ""
    private var progId = ""
    private var progBase = ""
    private var nameBase = ""
    private var eps: List<String> = emptyList()
    private var epNames: List<String> = emptyList()
    private var epIdx = -1
    private var siteKey = ""
    private var spiderClass = ""
    private var siteExt: String? = null
    private var flag = ""

    private var seekedOnReady = false
    private var completedFired = 0L
    private var lastRepeatSeek = 0L
    /** 长按快进退：按住期间只认自己的锚点，避免 seekTo 异步导致原地打转 */
    private var seekHeld = false
    private var seekAnchorMs = 0L
    private var seekRepeatDir = 0
    /** 控制条弹出时把按键交给 Media3，遥控器才能选中控制条上的按钮 */
    private var controllerVisible = false
    private val clockHandler = Handler(Looper.getMainLooper())
    private val clockTick = object : Runnable {
        override fun run() {
            clockView.text = SimpleDateFormat("HH:mm", Locale.getDefault()).format(java.util.Date())
            patchStrayTitle()
            clockHandler.postDelayed(this, 30_000)
        }
    }

    /**
     * 片源元信息把控制条左下角塞成了「摸鱼弹幕搜索」这种站名。
     * Media3 的控制条是运行时 inflate 的，找不到固定 id，直接遍历文本替换。
     */
    private fun patchStrayTitle() {
        if (title.isBlank()) return
        fun walk(v: View) {
            if (v is TextView) {
                val t = v.text?.toString().orEmpty()
                if (t.contains("摸鱼弹幕搜索") || t.contains("61026")) v.text = title
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i))
            }
        }
        walk(playerView)
    }

    companion object {
        private const val TAG = "Player"
        private const val EXTRA_URL = "url"
        private const val EXTRA_TITLE = "title"
        private const val EXTRA_HK = "hk"
        private const val EXTRA_HV = "hv"
        private const val EXTRA_KIND = "kind"
        private const val EXTRA_PROG = "prog"
        private const val EXTRA_BASE = "progBase"
        private const val EXTRA_NAME_BASE = "nameBase"
        private const val EXTRA_EPS = "eps"
        private const val EXTRA_EP_NAMES = "epNames"
        private const val EXTRA_EP_IDX = "epIdx"
        private const val EXTRA_SITE_KEY = "siteKey"
        private const val EXTRA_SPIDER = "spider"
        private const val EXTRA_EXT = "ext"
        private const val EXTRA_FLAG = "flag"

        /** 用户主动关掉字幕，切集后也保持关 */
        private const val KEY_TEXT_OFF = SubTracks.KEY_OFF


        fun open(
            ctx: Context,
            url: String,
            title: String,
            headers: Map<String, String> = emptyMap(),
            kind: String = "",
            progId: String = "",
            eps: List<String> = emptyList(),
            epNames: List<String> = emptyList(),
            epIdx: Int = -1,
            progBase: String = "",
            nameBase: String = "",
            siteKey: String = "",
            spiderClass: String = "",
            siteExt: String? = null,
            flag: String = "",
        ) {
            val i = Intent(ctx, PlayerActivity::class.java).apply {
                putExtra(EXTRA_URL, url)
                putExtra(EXTRA_TITLE, title)
                putExtra(EXTRA_KIND, kind)
                putExtra(EXTRA_PROG, progId)
                putExtra(EXTRA_BASE, progBase)
                putExtra(EXTRA_NAME_BASE, nameBase)
                putExtra(EXTRA_EP_IDX, epIdx)
                putExtra(EXTRA_SITE_KEY, siteKey)
                putExtra(EXTRA_SPIDER, spiderClass)
                putExtra(EXTRA_EXT, siteExt)
                putExtra(EXTRA_FLAG, flag)
                putExtra(EXTRA_EPS, JSONArray(eps).toString())
                putExtra(EXTRA_EP_NAMES, JSONArray(epNames).toString())
                if (headers.isNotEmpty()) {
                    putExtra(EXTRA_HK, headers.keys.toTypedArray())
                    putExtra(EXTRA_HV, headers.values.toTypedArray())
                }
            }
            ctx.startActivity(i)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        buildUi()
        setup(intent)
    }

    private fun buildUi() {
        rootView = FrameLayout(this)
        val root = rootView
        playerView = PlayerView(this).apply {
            useController = true
            resizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
            setBackgroundColor(Color.BLACK)
            // 内嵌字幕（含 PGS 图形字幕）走 Canvas 渲染；不设的话默认也是它，显式写死防以后被改
            subtitleView?.setViewType(androidx.media3.ui.SubtitleView.VIEW_TYPE_CANVAS)
        }
        root.addView(
            playerView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
            ),
        )

        // 顶部标题居中，左右留给分辨率和时钟，避免长片名互相压字
        titleView = TextView(this).apply {
            textSize = 17f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            maxWidth = resources.displayMetrics.widthPixels - dp(320)
            setShadowLayer(4f, 0f, 0f, Color.BLACK)
            setBackgroundColor(resources.getColor(R.color.player_hint_bg_color, theme))
            visibility = View.GONE
        }
        root.addView(
            titleView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.CENTER_HORIZONTAL,
            ).apply { topMargin = dp(28) },
        )

        resView = overlayLabel("")
        root.addView(
            resView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START,
            ).apply { topMargin = dp(28); marginStart = dp(24) },
        )
        clockView = overlayLabel("")
        root.addView(
            clockView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END,
            ).apply { topMargin = dp(28); marginEnd = dp(24) },
        )
        // 分辨率和时钟只在控制条出现时显示，平时不压画面
        resView.visibility = View.GONE
        clockView.visibility = View.GONE

        // 手机没有菜单键：控制条里的「字幕」入口，电视不需要（有菜单键，也别挡画面）
        if (!EntryActivity.isTv(this)) {
            subBtn = overlayLabel("字幕").apply {
                setOnClickListener { showTextMenu() }
                visibility = View.GONE
            }
            root.addView(
                subBtn,
                FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                    Gravity.TOP or Gravity.END,
                ).apply { topMargin = dp(64); marginEnd = dp(24) },
            )
        }

        playerView.setControllerVisibilityListener(
            PlayerView.ControllerVisibilityListener { visible ->
                controllerVisible = visible == View.VISIBLE
                resView.visibility = if (controllerVisible) View.VISIBLE else View.GONE
                clockView.visibility = if (controllerVisible) View.VISIBLE else View.GONE
                subBtn?.visibility = if (controllerVisible) View.VISIBLE else View.GONE
            },
        )

        // 提示条贴底、压在进度条上方：控制条中间那排按钮（上一集/快退/播放/快进/下一集）
        // 正好也在屏幕正中，提示放中心会把它整排盖住
        hintView = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setBackgroundColor(resources.getColor(R.color.player_hint_bg_color, theme))
            setPadding(dp(16), dp(8), dp(16), dp(8))
            maxWidth = resources.displayMetrics.widthPixels - dp(160)
            visibility = View.GONE
        }
        root.addView(
            hintView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL,
            ).apply { bottomMargin = dp(104) },
        )

        // 磁力播放黑屏转圈时贴一行下载速度，放在左下角，不跟居中提示抢位置
        speedView = overlayLabel("").apply {
            textSize = 14f
            setPadding(dp(12), dp(6), dp(12), dp(6))
            visibility = View.GONE
        }
        root.addView(
            speedView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.START,
            ).apply { bottomMargin = dp(104); marginStart = dp(24) },
        )

        // 控制条 inflate 完再插切集按钮；Media3 的 prev/next 因单 MediaItem 被隐藏，
        // 自己插的按钮用不到它的 id，不会被 updateViews 改可见性。
        playerView.post { injectEpButtons() }

        clockTick.run()
        setContentView(root)
    }

    /** 往控制条中间那排（上一集/快退/播放/快进/下一集）插两个自己的切集按钮 */
    private fun injectEpButtons() {
        val center = playerView.findViewById<ViewGroup>(androidx.media3.ui.R.id.exo_center_controls) ?: return
        if (prevEpBtn != null) return
        fun make(label: String, delta: Int): TextView = TextView(this).apply {
            text = label
            textSize = 15f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setPadding(dp(14), dp(10), dp(14), dp(10))
            isFocusable = true
            isClickable = true
            background = epButtonBg()
            setOnClickListener { startEp(epIdx + delta) }
        }
        prevEpBtn = make("上一集", -1).also { center.addView(it, 0) }
        nextEpBtn = make("下一集", 1).also { center.addView(it) }
        updateEpButtons()
    }

    /** 焦点亮橙色、平时半透明黑，电视遥控看得清 */
    private fun epButtonBg(): android.graphics.drawable.Drawable {
        fun round(color: Int) = android.graphics.drawable.GradientDrawable().apply {
            setColor(color)
            cornerRadius = dp(8).toFloat()
        }
        return android.graphics.drawable.StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_focused), round(0xE6FF8A00.toInt()))
            addState(intArrayOf(), round(0x66000000))
        }
    }

    private fun updateEpButtons() {
        val show = eps.size > 1
        prevEpBtn?.visibility = if (show) View.VISIBLE else View.GONE
        nextEpBtn?.visibility = if (show) View.VISIBLE else View.GONE
    }

    private fun overlayLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 13f
        setTextColor(Color.WHITE)
        setShadowLayer(4f, 0f, 0f, Color.BLACK)
        setBackgroundColor(resources.getColor(R.color.player_hint_bg_color, theme))
        setPadding(dp(10), dp(5), dp(10), dp(5))
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /**
     * 音轨体检：DTS / TrueHD 这类片子，盒子只会把码流原样透传给电视，
     * 电视不带对应解码就是全程无声（画面正常）。网盘片换夸克 / UC 线路（转码版是 AAC）立刻有声，
     * 所以看到这类音轨先说一句，省得以为是 App 坏了。
     */
    private fun checkAudio(p: ExoPlayer, tracks: Tracks) {
        val vids = tracks.groups.filter { it.type == C.TRACK_TYPE_VIDEO }
            .flatMap { gr -> (0 until gr.length).map { gr.getTrackFormat(it) } }
        Trace.i(TAG, "video 轨=${vids.size} " + (vids.firstOrNull()?.let {
            "${it.width}x${it.height} ${it.sampleMimeType} transfer=${it.colorInfo?.colorTransfer}"
        } ?: "无"))
        val fmts = tracks.groups.filter { it.type == C.TRACK_TYPE_AUDIO }
            .flatMap { gr -> (0 until gr.length).map { gr.getTrackFormat(it) } }
        if (fmts.isEmpty()) return
        val sel = p.audioFormat ?: fmts.first()
        Trace.i(TAG, "audio ${fmts.map { it.sampleMimeType }} sel=${sel.sampleMimeType}")
        if (audioWarned || !isNetDiskStream()) return
        val mime = sel.sampleMimeType.orEmpty()
        val risky = mime == MimeTypes.AUDIO_DTS || mime == MimeTypes.AUDIO_DTS_HD ||
            mime == MimeTypes.AUDIO_DTS_EXPRESS || mime == MimeTypes.AUDIO_TRUEHD
        if (!risky) return
        audioWarned = true
        showHint("没声音的话，退出后换「夸克 / UC」线路再试", 4_500)
    }

    private fun isNetDiskStream(): Boolean {
        val u = url.lowercase()
        return u.contains("pcs.baidu.com") || u.contains("baidupcs.com") ||
            u.contains("quark.cn") || u.contains("uc.cn") ||
            u.contains("aliyundrive") || u.contains("alipan.com")
    }

    private fun is115Stream(): Boolean {
        val u = url.lowercase()
        return u.contains("115.com") || u.contains("115cdn.com")
    }

    /**
     * 115 账号限速时画面会一直转圈，不是片子坏了。缓冲超过 8 秒说一句，
     * 每集只提一次（换集 gen 变了重新算）。
     */
    private val stuck115Tip = Runnable {
        val p = player ?: return@Runnable
        if (stuck115Gen == gen || p.playbackState != Player.STATE_BUFFERING) return@Runnable
        stuck115Gen = gen
        Trace.i(TAG, "115 限速卡顿提示")
        showHint("115 账号限速，卡就换个片源看", 5_000)
    }

    /**
     * 内嵌字幕：有字幕轨时提一句从哪进列表。字幕默认是关的，不选就一直不出。
     * 轨道信息顺手打进日志，出了问题能看出这条线路到底带没带字幕。
     */
    private fun checkText(p: ExoPlayer, tracks: Tracks) {
        val groups = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        val choices = textChoices(groups)
        if (choices.isEmpty()) {
            Trace.i(TAG, if (groups.isEmpty()) "text 这条线路没有字幕轨" else "text 只有内嵌 CC（空轨），按无字幕处理")
            return
        }
        val names = choices.map { "${it.format.sampleMimeType}/${it.format.language ?: "-"}/${it.format.label ?: "-"}" }
        Trace.i(TAG, "text ${names.size} 条：$names")
        restoreTextPreference(p, groups)
        if (textHinted) return
        textHinted = true
        showHint("有 ${names.size} 条字幕：菜单键选择", 4_000)
    }

    /** 把一部片的字幕轨按出现顺序摊平，位次就是这套文件里的稳定编号 */
    private fun textChoices(groups: List<Tracks.Group>): List<TextChoice> {
        val out = ArrayList<TextChoice>()
        var pos = 0
        groups.forEach { g ->
            for (i in 0 until g.length) {
                val f = g.getTrackFormat(i)
                // 空的 CC 轨不算字幕，列出来只会是「未命名字幕」且没字
                if (SubTracks.isInbandCc(f)) continue
                out += TextChoice(g.mediaTrackGroup, i, f, pos)
                pos++
            }
        }
        return out
    }

    /** 退出重进不再是空的：上次挑的那条从本地读回来 */
    private fun restoreTextPreference(p: ExoPlayer, groups: List<Tracks.Group>) {
        if (textRestored) return
        textRestored = true
        val key = preferredTextKey ?: return
        if (key == KEY_TEXT_OFF) {
            applyTextChoice(p, null, quiet = true)
            return
        }
        val all = textChoices(groups)
        // 精确键 + 位次最可靠；位次对不上（换了线路、轨道顺序变了）再退到精确键、最后只按语言认
        val hit = all.firstOrNull { it.key == key && it.pos == preferredTextPos }
            ?: all.firstOrNull { it.key == key }
            ?: preferredTextSoft?.let { s ->
                all.firstOrNull { it.softKey == s && it.pos == preferredTextPos }
                    ?: all.firstOrNull { it.softKey == s }
            }
            ?: return
        Trace.i(TAG, "text 套用记住的字幕：${hit.name} @${hit.pos}")
        applyTextChoice(p, hit, quiet = true)
    }

    private inner class TextChoice(
        val group: TrackGroup,
        val index: Int,
        val format: Format,
        /** 在整条线路轨列表里的位次，同语言多条时靠它区分 */
        val pos: Int,
    ) {
        /** 精确键：轨道号 + 语言 + 名字。同语言多条时靠轨道号区分 */
        val key: String
            get() = "id:${format.id.orEmpty()}|lang:${format.language.orEmpty().lowercase()}|${format.label.orEmpty()}"
        /** 粗略键：换集后轨道号变了还能按语言找回同一条 */
        val softKey: String
            get() = "lang:${format.language.orEmpty().lowercase()}|${format.label.orEmpty()}"
        val name: String get() = textName(format)
    }

    private fun applyTextChoice(p: ExoPlayer, c: TextChoice?, quiet: Boolean = false) {
        val b = p.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_TEXT)
        if (c == null) {
            b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            preferredTextKey = KEY_TEXT_OFF
            preferredTextSoft = null
            preferredTextPos = -1
            if (!quiet) showHint("字幕：关")
        } else {
            b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, false)
            b.setOverrideForType(TrackSelectionOverride(c.group, c.index))
            preferredTextKey = c.key
            preferredTextSoft = c.softKey
            preferredTextPos = c.pos
            if (!quiet) showHint("字幕：${c.name}")
        }
        p.trackSelectionParameters = b.build()
        saveTextPref()
    }

    /** 字幕选择按片存盘：退出播放页、明天再进都接着用上次挑的那条 */
    private fun loadTextPref() {
        val p = SubPrefs.load(this, siteKey, nameBase, progBase, title)
        preferredTextKey = p.key
        preferredTextSoft = p.soft
        preferredTextPos = p.pos
        Trace.i(TAG, "text 记住的字幕：${p.key ?: "无"}")
    }

    private fun saveTextPref() {
        SubPrefs.save(this, siteKey, nameBase, progBase, title, preferredTextKey, preferredTextSoft, preferredTextPos)
        Trace.i(TAG, "text 记住字幕：${preferredTextKey ?: "无"} @$preferredTextPos")
    }

    /**
     * 字幕列表。一条线路常带几十条字幕（多语言 + 不同版本），
     * 按一下跳一条等于折磨，直接列出来挑。
     */
    private fun showTextMenu() {
        val p = player ?: return
        if (subPanel != null) {
            hideTextMenu()
            return
        }
        val groups = p.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        val all = textChoices(groups)
        if (all.isEmpty()) {
            showHint("这条线路没有字幕")
            return
        }

        // 中文排最前、英语其次：几十条里翻找太费劲
        val ordered = all.sortedBy {
            when {
                isChineseText(it.format) -> 0
                it.format.language.orEmpty().lowercase().startsWith("en") -> 1
                else -> 2
            }
        }
        // 文件里没写简繁 / 地区，同语言的几条只能按顺序编号区分
        val counts = ordered.groupingBy { it.name }.eachCount()
        val seqMap = mutableMapOf<String, Int>()

        var curKey: String? = null
        if (!p.trackSelectionParameters.disabledTrackTypes.contains(C.TRACK_TYPE_TEXT)) {
            groups.forEach { g ->
                for (i in 0 until g.length) {
                    if (g.isTrackSelected(i)) {
                        curKey = TextChoice(g.mediaTrackGroup, i, g.getTrackFormat(i), -1).key
                    }
                }
            }
        }

        // 面板开着时先把控制条收掉，否则方向键会被控制条的按钮抢走
        playerView.useController = false

        val mask = FrameLayout(this).apply {
            setBackgroundColor(0x99000000.toInt())
            isClickable = true
            setOnClickListener { hideTextMenu() }
        }
        subPanel = mask

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xF5151515.toInt())
            setPadding(dp(6), dp(8), dp(6), dp(8))
        }
        card.addView(TextView(this).apply {
            text = "字幕 · 共 ${ordered.size} 条"
            textSize = 14f
            setTextColor(ORANGE)
            setPadding(dp(12), dp(4), dp(12), dp(8))
        })

        val col = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        var firstRow: View? = null
        var curRow: View? = null

        fun addRow(text: String, checked: Boolean, onClick: () -> Unit) {
            val row = TextView(this).apply {
                this.text = (if (checked) "● " else "    ") + text
                textSize = 15f
                setTextColor(TEXT_DIM)
                setPadding(dp(12), dp(9), dp(12), dp(9))
                isFocusable = true
                isFocusableInTouchMode = true
                setOnClickListener { onClick() }
                /*
                 * 没有触摸硬件的盒子上，第一下点只把焦点移过来、不触发点击，要再点一次。
                 * 这里按下记坐标，抬起时位移够小就当一次点击，触屏一下即生效；
                 * 位移大（在列表里拖动）则交给 ScrollView，遥控器走按键，都不受影响。
                 */
                var downX = 0f
                var downY = 0f
                setOnTouchListener { v, e ->
                    when (e.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            downX = e.rawX
                            downY = e.rawY
                            false
                        }
                        MotionEvent.ACTION_UP -> {
                            val near = kotlin.math.abs(e.rawX - downX) < dp(12) &&
                                kotlin.math.abs(e.rawY - downY) < dp(12)
                            if (near) {
                                v.performClick()
                                true
                            } else {
                                false
                            }
                        }
                        else -> false
                    }
                }
                onFocusChangeListener = View.OnFocusChangeListener { v, has ->
                    if (has) {
                        v.setBackgroundColor(0x33FF8A00.toInt())
                        (v as TextView).setTextColor(Color.WHITE)
                    } else {
                        v.setBackgroundColor(Color.TRANSPARENT)
                        (v as TextView).setTextColor(TEXT_DIM)
                    }
                }
            }
            if (checked) curRow = row
            if (firstRow == null) firstRow = row
            col.addView(
                row,
                LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                ),
            )
        }

        addRow("关闭字幕", curKey == null) {
            applyTextChoice(p, null)
            hideTextMenu()
        }
        ordered.forEach { c ->
            val base = c.name
            val total = counts[base] ?: 1
            val n = (seqMap[base] ?: 0) + 1
            seqMap[base] = n
            val title = if (total > 1) "$base（$n）" else base
            addRow(title, c.key == curKey) {
                applyTextChoice(p, c)
                hideTextMenu()
            }
        }

        val scroll = ScrollView(this).apply {
            isVerticalScrollBarEnabled = true
            addView(col)
        }
        val rows = ordered.size + 1
        val h = maxOf(minOf(rows * dp(40) + dp(8), dp(430)), dp(120))
        card.addView(
            scroll,
            LinearLayout.LayoutParams(dp(430), h),
        )

        mask.addView(
            card,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ),
        )
        rootView.addView(
            mask,
            FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            ),
        )
        val target = curRow ?: firstRow
        target?.post { target.requestFocus() }
    }

    private fun hideTextMenu() {
        val v = subPanel ?: return
        subPanel = null
        rootView.removeView(v)
        playerView.useController = true
    }

    private fun isChineseText(f: Format): Boolean = SubTracks.isChinese(f)

    private fun textName(f: Format): String = SubTracks.name(f)

    /**
     * singleTop：播放页已在栈顶时不再新建实例，复用它重新加载，
     * 避免连点两次 OK 出现两个 ExoPlayer 同时出声。
     */
    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        setup(intent)
    }

    private fun setup(src: Intent) {
        url = src.getStringExtra(EXTRA_URL).orEmpty()
        title = src.getStringExtra(EXTRA_TITLE).orEmpty()
        kind = src.getStringExtra(EXTRA_KIND).orEmpty()
        progId = src.getStringExtra(EXTRA_PROG).orEmpty()
        progBase = src.getStringExtra(EXTRA_BASE).orEmpty()
        nameBase = src.getStringExtra(EXTRA_NAME_BASE).orEmpty()
        epIdx = src.getIntExtra(EXTRA_EP_IDX, -1)
        siteKey = src.getStringExtra(EXTRA_SITE_KEY).orEmpty()
        spiderClass = src.getStringExtra(EXTRA_SPIDER).orEmpty()
        siteExt = src.getStringExtra(EXTRA_EXT)
        flag = src.getStringExtra(EXTRA_FLAG).orEmpty()
        eps = src.getStringExtra(EXTRA_EPS).orEmpty().let { json ->
            runCatching { JSONArray(json).let { a -> (0 until a.length()).map { a.optString(it) } } }
                .getOrDefault(emptyList())
        }
        epNames = src.getStringExtra(EXTRA_EP_NAMES).orEmpty().let { json ->
            runCatching { JSONArray(json).let { a -> (0 until a.length()).map { a.optString(it) } } }
                .getOrDefault(emptyList())
        }
        updateEpButtons()
        headers = emptyMap()
        val hk = src.getStringArrayExtra(EXTRA_HK)
        val hv = src.getStringArrayExtra(EXTRA_HV)
        if (hk != null && hv != null) {
            headers = hk.indices.filter { it < hv.size }.associate { hk[it] to hv[it] }
        }
        if (url.isBlank()) { finish(); return }
        hideTextMenu()
        resolveJob?.cancel()
        seekedOnReady = false
        completedFired = 0L
        audioWarned = false
        textHinted = false
        textRestored = false
        loadTextPref()
        buildPlayer()
    }

    /** 水箱、UA、超时、mime 全在 PlayerEngine，电视和手机同一套参数 */
    private fun buildPlayer() {
        releasePlayer()
        val g = gen
        val net = NetUrl.parse(url)
        val finalHeaders = HashMap(headers)
        net.headers.forEach { (k, v) -> finalHeaders[k] = v }

        val p = PlayerEngine.build(this, finalHeaders)
        player = p
        playerView.player = p

        val saved =
            MagnetPlayback.startPosition(
                url,
                if (progId.isNotBlank()) PlayProgress.get(this, progId) else 0L,
            )
        val l = object : Player.Listener {
            override fun onVideoSizeChanged(videoSize: androidx.media3.common.VideoSize) {
                if (g != gen) return
                if (videoSize.width > 0 && videoSize.height > 0) {
                    resView.text = "${videoSize.width}×${videoSize.height}"
                }
            }

            override fun onTracksChanged(tracks: Tracks) {
                if (g != gen) return
                checkAudio(p, tracks)
                checkText(p, tracks)
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (g != gen) return
                hintView.removeCallbacks(stuck115Tip)
                when (state) {
                    Player.STATE_BUFFERING -> {
                        if (is115Stream()) hintView.postDelayed(stuck115Tip, 8_000)
                    }

                    Player.STATE_READY -> {
                        if (!seekedOnReady) {
                            seekedOnReady = true
                            val rewound = PlayerEngine.fixOvershoot(p, saved)
                            if (saved > 3_000 && !rewound) {
                                showHint("从 ${fmtTime(saved)} 继续播放")
                            }
                        }
                        hintView.removeCallbacks(hideHint)
                        hintView.visibility = View.GONE
                    }

                    Player.STATE_ENDED -> onCompleted(g)
                    else -> Unit
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (g != gen) return
                Trace.e(TAG, "play error: ${error.errorCodeName} ${error.message}")
                // DTS 改走 dtshd 解码器是试出来的：解不出来就把 mime 换回去、按原来的直通重来一次
                showHint("播放失败：${PlayerEngine.classify(error)}，换一条线路试试")
            }
        }
        listener = l
        p.addListener(l)
        // 只用来确认到底有没有落到 OMX.amlogic.audio.decoder.dtshd 上
        p.addAnalyticsListener(object : AnalyticsListener {
            override fun onAudioDecoderInitialized(
                eventTime: AnalyticsListener.EventTime,
                decoderName: String,
                initializedTimestampMs: Long,
                initializationDurationMs: Long,
            ) {
                if (g != gen) return
                Trace.i(TAG, "audio decoder=$decoderName init=${initializationDurationMs}ms")
            }
        })
        PlayerEngine.startFrom(p, PlayerEngine.item(net.url, title, kind), saved)

        titleView.text = title + epBadge()
        resView.text = ""
        playerView.post { patchStrayTitle() }
        playerView.postDelayed({ patchStrayTitle() }, 600)
        startMagnetTick()
        showTitle()
        Trace.i(TAG, "open gen=$g ${net.url.take(120)} headers=$finalHeaders saved=$saved")
    }

    private fun fmtTime(ms: Long): String {
        val s = ms / 1000
        return String.format("%02d:%02d", s / 60, s % 60)
    }

    private fun epBadge(): String =
        if (eps.size > 1 && epIdx in eps.indices) "  第 ${epIdx + 1}/${eps.size} 集" else ""

    private val hideTitle = Runnable { titleView.visibility = View.GONE }
    private val hideHint = Runnable { hintView.visibility = View.GONE }

    /**
     * 磁力播放时每秒刷一次下载速度。只在缓冲（黑屏转圈）时显示，
     * 播起来就收掉；外面本来的一层转圈是 Media3 的缓冲指示器。
     */
    private val magnetTick = object : Runnable {
        override fun run() {
            val p = player
            val live = MagnetPlayback.speedOf(url)
            if (p == null || live == null || p.playbackState != Player.STATE_BUFFERING) {
                speedView.visibility = View.GONE
            } else {
                speedView.text = MagnetPlayback.speedText(live)
                speedView.visibility = View.VISIBLE
            }
            clockHandler.postDelayed(this, 1_000)
        }
    }

    private fun startMagnetTick() {
        if (!MagnetPlayback.isMagnetUrl(url)) return
        clockHandler.removeCallbacks(magnetTick)
        clockHandler.post(magnetTick)
    }

    private fun showTitle() {
        titleView.visibility = View.VISIBLE
        titleView.removeCallbacks(hideTitle)
        titleView.postDelayed(hideTitle, 4_000)
    }

    private fun showHint(text: String, ms: Long = 2_500) {
        hintView.text = text
        hintView.visibility = View.VISIBLE
        hintView.removeCallbacks(hideHint)
        hintView.postDelayed(hideHint, ms)
    }

    /** OK 键：继续播放/暂停，同时把遥控器操作说明亮一下 */
    private fun showHelp() {
        showHint("← → 快退/快进 60 秒（长按连续）\n↑ ↓ 切集    OK 播放/暂停    菜单键 字幕列表", 5_000)
    }

    private fun saveProgress() {
        val p = player ?: return
        if (progId.isBlank()) return
        if (p.duration == C.TIME_UNSET || p.currentPosition <= 0) return
        PlayProgress.save(this, progId, p.currentPosition, p.duration)
    }

    /** 本集播完：1.5 秒去重，多集自动接下一集，最后一集给提示 */
    private fun onCompleted(g: Int) {
        if (g != gen || System.currentTimeMillis() - completedFired < 1_500) return
        completedFired = System.currentTimeMillis()
        saveProgress()
        if (eps.size <= 1 || epIdx < 0) return
        if (epIdx + 1 >= eps.size) {
            showHint("已播完最后一集")
            return
        }
        startEp(epIdx + 1)
    }

    /** 切集：先落盘、冻结、释放，再重建。整条线路已在内存，不回详情页 */
    private fun startEp(idx: Int) {
        if (idx !in eps.indices) {
            showHint(if (idx < 0) "已经是第一集" else "已经是最后一集")
            return
        }
        saveProgress()
        epIdx = idx
        val epName = epNames.getOrNull(idx) ?: "第${idx + 1}集"
        val raw = eps[idx]
        progId = if (progBase.isNotBlank()) progBase + epName
        else PlayProgress.makeId(siteKey, nameBase, flag, epName)
        title = if (nameBase.isNotBlank()) "$nameBase · $epName" else epName
        hintView.visibility = View.GONE

        val g = gen
        resolveJob?.cancel()
        resolveJob = lifecycleScope.launch {
            try {
                val resolved = PlayerEngine.resolveEpisode(this@PlayerActivity, spiderClass, flag, raw, siteExt)
                if (g != gen) return@launch
                url = resolved.first
                headers = resolved.second
                kind = ""
                // 新一集要重新套用记住的字幕
                textRestored = false
                buildPlayer()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                showHint("这一集没抓到地址：${e.message}")
            }
        }
    }

    /** 按下瞬间：从当前位置跳一大步，并记下长按锚点 */
    private fun startSeek(deltaMs: Long) {
        val p = player ?: return
        if (p.duration == C.TIME_UNSET) return
        seekHeld = true
        seekRepeatDir = if (deltaMs > 0) 1 else -1
        val target = (p.currentPosition + deltaMs).coerceIn(0, p.duration)
        seekAnchorMs = target
        lastRepeatSeek = SystemClock.uptimeMillis()
        p.seekTo(target)
        showHint("${if (deltaMs > 0) "快进" else "快退"} ${deltaMs / 1000} 秒 · ${fmtTime(target)} / ${fmtTime(p.duration)}")
    }

    /**
     * 长按重复：在锚点上累加，绝不读 player.currentPosition。
     * seekTo 是异步的，重复事件来得比它快时读回的还是旧位置，每次都往同一个点 seek，画面就不动。
     */
    private fun repeatSeek(deltaMs: Long) {
        val p = player ?: return
        if (p.duration == C.TIME_UNSET) return
        val now = SystemClock.uptimeMillis()
        if (now - lastRepeatSeek < 120) return
        lastRepeatSeek = now
        val target = (seekAnchorMs + deltaMs).coerceIn(0, p.duration)
        if (target == seekAnchorMs) return
        seekAnchorMs = target
        p.seekTo(target)
        showHint("${if (deltaMs > 0) "快进" else "快退"} · ${fmtTime(target)} / ${fmtTime(p.duration)}")
    }

    private fun endSeek() {
        seekHeld = false
        seekRepeatDir = 0
    }

    /**
     * 在 dispatchKeyEvent 层分流：控制条可见时整条事件交给 Media3，
     * 遥控器上下左右才能在控制条按钮之间移动焦点、OK 才能选中按钮。
     * onKeyDown 太晚——焦点在控制条按钮上时事件根本走不到 Activity。
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        // 字幕面板开着：按键交给面板（上下切焦点、OK 选中），BACK / 菜单键收起
        if (subPanel != null) {
            if (event.action == KeyEvent.ACTION_DOWN &&
                (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE ||
                    code == KeyEvent.KEYCODE_MENU || code == KeyEvent.KEYCODE_CAPTIONS)
            ) {
                hideTextMenu()
                return true
            }
            return super.dispatchKeyEvent(event)
        }
        if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE) {
            if (event.action == KeyEvent.ACTION_DOWN) finish()
            return true
        }
        // 菜单键（有些遥控器是字幕键）打开字幕列表：控制条弹出时也要能用，所以放在分流之前
        if (code == KeyEvent.KEYCODE_MENU || code == KeyEvent.KEYCODE_CAPTIONS) {
            if (event.action == KeyEvent.ACTION_DOWN) showTextMenu()
            return true
        }
        // 控制条弹出时整条交给 Media3：方向键在按钮之间移焦点、OK 选中。
        // 必须拦在「快退快进 / 上下切集 / OK 播放暂停」之前，否则焦点永远走不到右下角的齿轮
        if (controllerVisible) {
            if (event.action == KeyEvent.ACTION_UP) endSeek()
            return super.dispatchKeyEvent(event)
        }
        val seekDelta = when (code) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> -60_000L
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> 60_000L
            else -> 0L
        }
        if (seekDelta != 0L) {
            // 抬键自己吃掉：交给 PlayerView 会弹出控制条，后续重复键就全被 Media3 接走，长按等于失效
            if (event.action == KeyEvent.ACTION_UP) {
                if (seekHeld) {
                    endSeek()
                    return true
                }
                return super.dispatchKeyEvent(event)
            }
            if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
            val dir = if (seekDelta > 0) 1 else -1
            val step = if (dir > 0) 10_000L else -10_000L
            if (seekHeld && seekRepeatDir == dir) repeatSeek(step) else startSeek(seekDelta)
            return true
        }

        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
        when (code) {
            KeyEvent.KEYCODE_DPAD_UP -> { startEp(epIdx - 1); return true }
            KeyEvent.KEYCODE_DPAD_DOWN -> { startEp(epIdx + 1); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
                // 长按 OK 打开字幕列表（部分遥控器没有菜单键）；只在第一次重复时响应，免得一路刷过去
                if (event.repeatCount == 1) {
                    showTextMenu()
                    return true
                }
                if (event.repeatCount > 1) return true
                player?.let {
                    if (it.isPlaying) it.pause() else it.play()
                }
                showHelp()
                return true
            }
        }
        return super.dispatchKeyEvent(event)
    }

    private fun releasePlayer() {
        gen++
        endSeek()
        resolveJob?.cancel()
        resolveJob = null
        titleView.removeCallbacks(hideTitle)
        hintView.removeCallbacks(hideHint)
        playerView.player = null
        listener?.let { player?.removeListener(it) }
        listener = null
        player?.release()
        player = null
    }

    override fun onStop() {
        saveProgress()
        super.onStop()
    }

    override fun onDestroy() {
        saveProgress()
        clockHandler.removeCallbacks(clockTick)
        clockHandler.removeCallbacks(magnetTick)
        releasePlayer()
        // 磁力会话跟着播放页走：停引擎、删这次下载的缓存
        MagnetPlayback.stop()
        super.onDestroy()
    }
}
