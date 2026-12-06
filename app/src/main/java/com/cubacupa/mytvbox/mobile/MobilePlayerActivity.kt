package com.cubacupa.mytvbox.mobile

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.media.AudioManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import com.cubacupa.mytvbox.MagnetPlayback
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.Format
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackGroup
import androidx.media3.common.Tracks
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.cubacupa.mytvbox.R
import com.cubacupa.mytvbox.NetUrl
import com.cubacupa.mytvbox.PlayProgress
import com.cubacupa.mytvbox.PlayerEngine
import com.cubacupa.mytvbox.SubPrefs
import com.cubacupa.mytvbox.SubTracks
import com.cubacupa.mytvbox.Trace
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.json.JSONArray

/**
 * 手机横屏播放页。和 TV 播放页共用解析/进度/切集语义，
 * 但交互换成触屏：左半屏上下滑亮度、右半屏上下滑音量、横向滑快进退、
 * 双击暂停、单击唤出控制条，顶部有返回/切集按钮。
 */
class MobilePlayerActivity : AppCompatActivity() {

    private var player: ExoPlayer? = null
    private lateinit var rootView: FrameLayout
    private lateinit var playerView: PlayerView
    private lateinit var topBar: LinearLayout
    private lateinit var titleView: TextView
    private lateinit var hintView: TextView
    private lateinit var magnetView: TextView
    private lateinit var gestureHint: TextView
    private lateinit var spinner: ProgressBar
    private var controllerVisible = false
    /** 用户主动唤出过控制条才用长超时；刚进播放页没人要操作，尽快收起 */
    private var controlsTouched = false
    /** 播放中锁住触摸，防止误触改亮度/音量/进度/切集 */
    private var locked = false
    private lateinit var lockBtn: TextView
    private lateinit var lockShield: View
    private lateinit var unlockBtn: TextView
    /** 横向拖动起手时的播放位置，整段手势都以它为基准算目标位置 */
    private var seekAnchorPos = C.TIME_UNSET
    private var gen = 0
    /** 已经就「限速卡顿」提示过的代次，切集重新算 */
    private var stuck115Gen = -1
    private var resolveJob: Job? = null
    private lateinit var prevBtn: TextView
    private lateinit var nextBtn: TextView

    private var url = ""
    private var title = ""
    private var headers: Map<String, String> = emptyMap()
    private var kind = ""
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
    private var resumeHintShown = false
    private var completedAt = 0L

    /** 记住的字幕：轨道号 + 语言 + 位次，退出重进、切集都接着用 */
    private var preferredTextKey: String? = null
    private var preferredTextSoft: String? = null
    private var preferredTextPos = -1
    private var textRestored = false
    /** 字幕选择弹层；非空表示正开着 */
    private var subSheet: View? = null

    private val audio by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    private val handler = Handler(Looper.getMainLooper())
    private val hideHint = Runnable { hintView.visibility = View.GONE }
    /** 磁力播放缓冲时刷下载速度，省得用户以为卡死了 */
    private val magnetTick = object : Runnable {
        override fun run() {
            val p = player
            val live = MagnetPlayback.speedOf(url)
            if (p == null || live == null || p.playbackState != Player.STATE_BUFFERING) {
                magnetView.visibility = View.GONE
            } else {
                magnetView.text = MagnetPlayback.speedText(live)
                magnetView.visibility = View.VISIBLE
            }
            handler.postDelayed(this, 1_000)
        }
    }
    /** 只收控制条，且播放中才收；暂停时让控制条停住，方便调进度 */
    private val hideBars = Runnable {
        if (player?.isPlaying == true) playerView.hideController()
    }
    private fun scheduleHide() {
        handler.removeCallbacks(hideBars)
        handler.postDelayed(hideBars, if (controlsTouched) 6_000L else 2_000L)
    }
    private val hideUnlock = Runnable { unlockBtn.visibility = View.GONE }
    /**
     * 锁定后只认单击：滑动、双击都不弹解锁按钮。
     * 必须 lazy：GestureDetector 构造时读 ViewConfiguration→getResources()，
     * 字段初始化早于 attachBaseContext，直接写 `= GestureDetector(this,…)` 会 NPE，
     * 表现是「点播放进播放页立刻退回」。
     */
    private val lockTap by lazy {
        GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                unlockBtn.visibility = View.VISIBLE
                handler.removeCallbacks(hideUnlock)
                handler.postDelayed(hideUnlock, 3_000)
                return true
            }
        })
    }

    companion object {
        private const val TAG = "MPlayer"
        private const val EX_URL = "url"; private const val EX_TITLE = "title"
        private const val EX_HK = "hk"; private const val EX_HV = "hv"
        private const val EX_KIND = "kind"; private const val EX_PROG = "prog"
        private const val EX_BASE = "base"; private const val EX_NAME = "nameBase"
        private const val EX_EPS = "eps"; private const val EX_EP_NAMES = "epNames"
        private const val EX_EP_IDX = "epIdx"; private const val EX_SITE = "siteKey"
        private const val EX_SPIDER = "spider"; private const val EX_EXT = "ext"
        private const val EX_FLAG = "flag"

        fun open(
            ctx: Context, url: String, title: String,
            headers: Map<String, String> = emptyMap(), kind: String = "",
            progId: String = "", eps: List<String> = emptyList(),
            epNames: List<String> = emptyList(), epIdx: Int = -1,
            progBase: String = "", nameBase: String = "",
            siteKey: String = "", spiderClass: String = "",
            siteExt: String? = null, flag: String = "",
        ) {
            val i = Intent(ctx, MobilePlayerActivity::class.java).apply {
                putExtra(EX_URL, url); putExtra(EX_TITLE, title)
                putExtra(EX_KIND, kind); putExtra(EX_PROG, progId)
                putExtra(EX_BASE, progBase); putExtra(EX_NAME, nameBase)
                putExtra(EX_EP_IDX, epIdx); putExtra(EX_SITE, siteKey)
                putExtra(EX_SPIDER, spiderClass); putExtra(EX_EXT, siteExt)
                putExtra(EX_FLAG, flag)
                putExtra(EX_EPS, JSONArray(eps).toString())
                putExtra(EX_EP_NAMES, JSONArray(epNames).toString())
                if (headers.isNotEmpty()) {
                    putExtra(EX_HK, headers.keys.toTypedArray())
                    putExtra(EX_HV, headers.values.toTypedArray())
                }
            }
            ctx.startActivity(i)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 播放期间保持亮屏，避免系统超时熄屏；Activity 销毁时窗口自动释放
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
        setup(intent)
    }

    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        rootView = root
        playerView = PlayerView(this).apply {
            useController = true
            resizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
            setBackgroundColor(Color.BLACK)
            // 自己的计时器管收起，别让 Media3 在 showController 后立刻又收回去
            setControllerShowTimeoutMs(0)
        }
        root.addView(playerView, FrameLayout.LayoutParams(MUi.MATCH, MUi.MATCH))
        // 锁定层盖在画面上吞掉全部触摸；顶栏和解锁按钮在它上面，仍可点
        lockShield = View(this).apply {
            visibility = View.GONE
            isClickable = true
            setOnTouchListener { _, ev -> lockTap.onTouchEvent(ev); true }
        }
        root.addView(lockShield, FrameLayout.LayoutParams(MUi.MATCH, MUi.MATCH))
        // spider 插件也会往控制条里塞「摸鱼弹幕搜索」，注入时文字为空，延后两次检查
        playerView.setOnHierarchyChangeListener(object : ViewGroup.OnHierarchyChangeListener {
            override fun onChildViewAdded(parent: View?, child: View?) {
                fun strip() {
                    val t = (child as? TextView)?.text?.toString().orEmpty()
                    if (t.contains("弹幕搜索") || t.contains("摸鱼")) {
                        (parent as? ViewGroup)?.removeView(child)
                    }
                }
                child?.post { strip() }
                child?.postDelayed({ strip() }, 800)
            }
            override fun onChildViewRemoved(parent: View?, child: View?) {}
        })
        playerView.setControllerVisibilityListener(PlayerView.ControllerVisibilityListener { v ->
            controllerVisible = v == View.VISIBLE
            if (controllerVisible) {
                topBar.visibility = View.VISIBLE
                gestureHint.visibility = View.VISIBLE
                scheduleHide()
            } else {
                topBar.visibility = View.GONE
                gestureHint.visibility = View.GONE
                handler.removeCallbacks(hideBars)
            }
        })

        topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(MUi.dp(this@MobilePlayerActivity, 16), MUi.dp(this@MobilePlayerActivity, 10),
                MUi.dp(this@MobilePlayerActivity, 16), 0)
            setBackgroundColor(Color.parseColor("#99000000"))
            visibility = View.GONE
        }
        topBar.addView(btn("‹ 返回", 15f) { finish() })
        titleView = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 15f
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(0, MUi.WRAP, 1f)
            setShadowLayer(3f, 0f, 0f, Color.BLACK)
        }
        topBar.addView(titleView)
        // 手机没有菜单键，字幕入口放控制条右上
        topBar.addView(btn("字幕", 12f) { showTextMenu() }.apply {
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.WRAP).apply {
                marginEnd = MUi.dp(this@MobilePlayerActivity, 8)
            }
        })
        lockBtn = btn("锁定", 12f) { setLocked(true) }
        topBar.addView(lockBtn)
        prevBtn = btn("上一集", 12f) { startEp(epIdx - 1) }
        nextBtn = btn("下一集", 12f) { startEp(epIdx + 1) }.apply {
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.WRAP).apply { marginStart = MUi.dp(this@MobilePlayerActivity, 8) }
        }
        topBar.addView(prevBtn)
        topBar.addView(nextBtn)
        root.addView(topBar, FrameLayout.LayoutParams(MUi.MATCH, MUi.WRAP, Gravity.TOP))

        gestureHint = TextView(this).apply {
            text = "左半屏上下滑 亮度 · 右半屏上下滑 音量 · 左右滑 快进快退 · 双击 播放/暂停"
            setTextColor(Color.WHITE)
            textSize = 12f
            gravity = Gravity.CENTER
            alpha = 0.8f
            setPadding(MUi.dp(this@MobilePlayerActivity, 12), MUi.dp(this@MobilePlayerActivity, 5),
                MUi.dp(this@MobilePlayerActivity, 12), MUi.dp(this@MobilePlayerActivity, 5))
            setBackgroundColor(Color.parseColor("#99000000"))
            visibility = View.GONE
        }
        root.addView(gestureHint, FrameLayout.LayoutParams(MUi.MATCH, MUi.WRAP, Gravity.TOP).apply {
            topMargin = MUi.dp(this@MobilePlayerActivity, 58)
        })

        hintView = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 15f
            gravity = Gravity.CENTER
            background = androidx.core.content.ContextCompat.getDrawable(this@MobilePlayerActivity, R.drawable.player_hint_bg)
            visibility = View.GONE
        }
        root.addView(hintView, FrameLayout.LayoutParams(MUi.WRAP, MUi.WRAP, Gravity.CENTER))

        spinner = ProgressBar(this).apply {
            visibility = View.GONE
            indeterminateTintList = android.content.res.ColorStateList.valueOf(Color.WHITE)
        }
        root.addView(spinner, FrameLayout.LayoutParams(MUi.dp(this, 40), MUi.dp(this, 40), Gravity.CENTER))

        // 磁力下载速度贴在转圈下面
        magnetView = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 12f
            gravity = Gravity.CENTER
            background = androidx.core.content.ContextCompat.getDrawable(this@MobilePlayerActivity, R.drawable.player_hint_bg)
            setPadding(MUi.dp(this@MobilePlayerActivity, 10), MUi.dp(this@MobilePlayerActivity, 5),
                MUi.dp(this@MobilePlayerActivity, 10), MUi.dp(this@MobilePlayerActivity, 5))
            visibility = View.GONE
        }
        root.addView(magnetView, FrameLayout.LayoutParams(MUi.WRAP, MUi.WRAP, Gravity.CENTER).apply {
            topMargin = MUi.dp(this@MobilePlayerActivity, 62)
        })

        unlockBtn = btn("解锁", 15f) { setLocked(false) }.apply {
            visibility = View.GONE
            background = androidx.core.content.ContextCompat.getDrawable(
                this@MobilePlayerActivity, R.drawable.player_hint_bg)
        }
        root.addView(unlockBtn, FrameLayout.LayoutParams(MUi.WRAP, MUi.WRAP, Gravity.CENTER).apply {
            topMargin = MUi.dp(this@MobilePlayerActivity, 80)
        })

        val gesture = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            /** 必须吃下 DOWN，否则事件交给 PlayerView、单击判定不会走到这里 */
            override fun onDown(e: MotionEvent): Boolean {
                seekAnchorPos = C.TIME_UNSET
                return true
            }
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                if (controllerVisible) playerView.hideController() else {
                    controlsTouched = true
                    playerView.showController()
                }
                return true
            }
            override fun onDoubleTap(e: MotionEvent): Boolean {
                player?.let { if (it.isPlaying) it.pause() else it.play() }
                return true
            }
            override fun onScroll(e1: MotionEvent?, e2: MotionEvent, dx: Float, dy: Float): Boolean {
                if (player == null || e1 == null) return false
                val half = resources.displayMetrics.widthPixels / 2f
                // 用整段行程判断方向，避免手指刚落下抖一下就当成横向拖动
                val totalX = e2.x - e1.x
                val totalY = e2.y - e1.y
                if (kotlin.math.abs(totalX) > kotlin.math.abs(totalY) * 1.4f) {
                    val p = player ?: return true
                    if (p.duration == C.TIME_UNSET) return true
                    val threshold = MUi.dp(this@MobilePlayerActivity, 40).toFloat()
                    if (kotlin.math.abs(totalX) <= threshold) return true
                    // 整段手势共用起手位置：totalX 是从按下算的累计位移，
                    // 每次回调都往当前位置上叠加会越拖越离谱
                    if (seekAnchorPos == C.TIME_UNSET) seekAnchorPos = p.currentPosition
                    // 向右拖 = 快进，和常见播放器一致
                    val effective = totalX - Math.signum(totalX) * threshold
                    seekTo(seekAnchorPos + (effective / 12).toLong() * 1000, seekAnchorPos)
                } else if (e1.x < half) {
                    // GestureDetector 的 dy = 上次 y - 当前 y，上滑为正 → 调亮
                    brightness(dy / 400f)
                } else {
                    volume(dy / 200f)
                }
                return true
            }
        })
        val rootHeight = resources.displayMetrics.heightPixels
        val touch = View.OnTouchListener { v, event ->
            // 控制条区域的触摸交给它自己，同时把收起时间往后推
            if (controllerVisible && event.y > rootHeight * 0.7f) {
                if (event.actionMasked == MotionEvent.ACTION_UP) scheduleHide()
                return@OnTouchListener false
            }
            gesture.onTouchEvent(event)
        }
        playerView.setOnTouchListener(touch)
        setContentView(root)
    }

    private fun btn(label: String, size: Float, onClick: () -> Unit): TextView =
        MUi.text(this, label, size, android.R.color.white).apply {
            setPadding(MUi.dp(this@MobilePlayerActivity, 8), MUi.dp(this@MobilePlayerActivity, 6),
                MUi.dp(this@MobilePlayerActivity, 8), MUi.dp(this@MobilePlayerActivity, 6))
            isClickable = true
            setOnClickListener { onClick() }
        }

    private fun setBars(show: Boolean) {
        if (!isFinishing && show && !locked) topBar.visibility = View.VISIBLE
        else topBar.visibility = View.GONE
    }

    /** 锁定只吞触摸，不改播放状态；解锁按钮要先点一下画面才出现，避免误碰直接解开 */
    private fun setLocked(on: Boolean) {
        locked = on
        lockBtn.text = if (on) "解锁" else "锁定"
        lockShield.visibility = if (on) View.VISIBLE else View.GONE
        unlockBtn.visibility = View.GONE
        handler.removeCallbacks(hideUnlock)
        if (on) {
            playerView.hideController()
            topBar.visibility = View.GONE
            gestureHint.visibility = View.GONE
            showHint("已锁定 · 点画面显示解锁按钮", 4_000)
        } else {
            controlsTouched = true
            playerView.showController()
            scheduleHide()
            showHint("已解锁")
        }
    }

    private fun setup(src: Intent) {
        url = src.getStringExtra(EX_URL).orEmpty()
        title = src.getStringExtra(EX_TITLE).orEmpty()
        kind = src.getStringExtra(EX_KIND).orEmpty()
        progId = src.getStringExtra(EX_PROG).orEmpty()
        progBase = src.getStringExtra(EX_BASE).orEmpty()
        nameBase = src.getStringExtra(EX_NAME).orEmpty()
        epIdx = src.getIntExtra(EX_EP_IDX, -1)
        siteKey = src.getStringExtra(EX_SITE).orEmpty()
        spiderClass = src.getStringExtra(EX_SPIDER).orEmpty()
        siteExt = src.getStringExtra(EX_EXT)
        flag = src.getStringExtra(EX_FLAG).orEmpty()
        eps = src.getStringExtra(EX_EPS).orEmpty().let { json ->
            runCatching { JSONArray(json).let { a -> (0 until a.length()).map { a.optString(it) } } }.getOrDefault(emptyList())
        }
        epNames = src.getStringExtra(EX_EP_NAMES).orEmpty().let { json ->
            runCatching { JSONArray(json).let { a -> (0 until a.length()).map { a.optString(it) } } }.getOrDefault(emptyList())
        }
        headers = emptyMap()
        val hk = src.getStringArrayExtra(EX_HK); val hv = src.getStringArrayExtra(EX_HV)
        if (hk != null && hv != null) headers = hk.indices.filter { it < hv.size }.associate { hk[it] to hv[it] }
        if (url.isBlank()) { finish(); return }
        // 上次在这部片上挑的字幕，退出重进照样接着用
        textRestored = false
        SubPrefs.load(this, siteKey, nameBase, progBase, title).let {
            preferredTextKey = it.key
            preferredTextSoft = it.soft
            preferredTextPos = it.pos
        }
        Trace.i(TAG, "text 读到的字幕：${preferredTextKey ?: "无"} @$preferredTextPos 片=$siteKey|$nameBase")
        titleView.text = title + epBadge()
        // 单集（电影）没有上下集，按钮整个藏掉
        val multi = eps.size > 1
        prevBtn.visibility = if (multi) View.VISIBLE else View.GONE
        nextBtn.visibility = if (multi) View.VISIBLE else View.GONE
        buildPlayer()
    }

    private fun buildPlayer() {
        releasePlayer()
        controlsTouched = false
        val g = gen
        val net = NetUrl.parse(url)
        val finalHeaders = HashMap(headers).apply { putAll(net.headers) }
        val p = PlayerEngine.build(this, finalHeaders)
        player = p
        playerView.player = p
        spinner.visibility = View.VISIBLE
        handler.removeCallbacks(magnetTick)
        if (MagnetPlayback.isMagnetUrl(url)) handler.post(magnetTick)
        val saved =
            MagnetPlayback.startPosition(
                url,
                if (progId.isNotBlank()) PlayProgress.get(this, progId) else 0L,
            )
        p.addListener(object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (g != gen) return
                handler.removeCallbacks(stuck115Tip)
                if (state == Player.STATE_READY) {
                    spinner.visibility = View.GONE
                    magnetView.visibility = View.GONE
                    patchStrayTitle()
                    if (saved > 3_000 && !resumeHintShown) {
                        resumeHintShown = true
                        if (!PlayerEngine.fixOvershoot(p, saved)) showHint("从 ${fmt(saved)} 继续播放")
                    }
                } else if (state == Player.STATE_ENDED) onCompleted()
                else if (state == Player.STATE_BUFFERING && is115Stream()) {
                    handler.postDelayed(stuck115Tip, 8_000)
                }
            }
            override fun onPlayerError(error: PlaybackException) {
                if (g != gen) return
                spinner.visibility = View.GONE
                showHint("播放失败：${PlayerEngine.classify(error)}")
            }

            /** 起播前那几秒是缓冲，等真正播起来再开始计收起时间 */
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (g != gen) return
                if (isPlaying && controllerVisible) scheduleHide()
            }

            /** 字幕轨出来后把上次挑的那条套上去 */
            override fun onTracksChanged(tracks: Tracks) {
                if (g != gen) return
                val textGroups = tracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
                Trace.i(TAG, "text 轨道 ${textGroups.size} 组，已恢复=$textRestored")
                if (textGroups.isEmpty()) return
                restoreTextPreference(p, textGroups)
            }
        })
        // 标题要显式设，否则片源元数据会把控制条左下角占成「摸鱼弹幕搜索」
        PlayerEngine.startFrom(p, PlayerEngine.item(net.url, title, kind), saved)
        // 起播兜底：25 秒还没 READY 就是这条线路走不通，别让转圈一直转下去。
        // 磁力本来就慢（找分享者要几十秒），这条交给引擎自己的超时与速度提示。
        if (!MagnetPlayback.isMagnetUrl(url)) handler.postDelayed({
            if (g == gen && !isFinishing && p.playbackState != Player.STATE_READY) {
                spinner.visibility = View.GONE
                hintView.text = "加载失败，返回换一条线路"
                hintView.visibility = View.VISIBLE
                handler.removeCallbacks(hideHint)
            }
        }, 25_000)
        titleView.text = title + epBadge()
        if (locked) playerView.hideController() else {
            playerView.showController()
            scheduleHide()
        }
        for (delay in longArrayOf(300, 1_000, 2_000, 5_000, 10_000)) {
            handler.postDelayed({ if (g == gen) patchStrayTitle() }, delay)
        }
    }

    /**
     * spider 插件会把「摸鱼弹幕搜索」注入成无 id 的 TextView；
     * 直接移除而不是替换文字，避免先显示一下再跳成片名。
     * 有 id 的是 Media3 自己的控件，那种只改文字。
     */
    private fun patchStrayTitle() {
        fun walk(v: View) {
            if (v is TextView) {
                val t = v.text?.toString().orEmpty()
                if (t.contains("摸鱼弹幕搜索") || t.contains("61026")) {
                    if (v.id == View.NO_ID) {
                        (v.parent as? ViewGroup)?.removeView(v)
                    } else if (title.isNotBlank()) {
                        v.text = title
                    }
                    return
                }
            }
            if (v is ViewGroup) {
                for (i in v.childCount - 1 downTo 0) walk(v.getChildAt(i))
            }
        }
        walk(window.decorView)
    }

    // ---------- 内嵌字幕 ----------

    private inner class TextChoice(
        val group: TrackGroup,
        val index: Int,
        val format: Format,
        /** 在整条线路轨列表里的位次：文件没写简繁时，同语言多条靠它区分 */
        val pos: Int,
    ) {
        val key: String
            get() = "id:${format.id.orEmpty()}|lang:${format.language.orEmpty().lowercase()}|${format.label.orEmpty()}"
        val softKey: String
            get() = "lang:${format.language.orEmpty().lowercase()}|${format.label.orEmpty()}"
        val name: String get() = SubTracks.name(format)
    }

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

    private fun applyTextChoice(p: ExoPlayer, c: TextChoice?, quiet: Boolean = false) {
        val b = p.trackSelectionParameters.buildUpon().clearOverridesOfType(C.TRACK_TYPE_TEXT)
        if (c == null) {
            b.setTrackTypeDisabled(C.TRACK_TYPE_TEXT, true)
            preferredTextKey = SubTracks.KEY_OFF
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
        SubPrefs.save(this, siteKey, nameBase, progBase, title, preferredTextKey, preferredTextSoft, preferredTextPos)
    }

    /** 退出重进、切集后，把记住的那条字幕找回来 */
    private fun restoreTextPreference(p: ExoPlayer, groups: List<Tracks.Group>) {
        if (textRestored) return
        textRestored = true
        val key = preferredTextKey ?: return
        if (key == SubTracks.KEY_OFF) {
            applyTextChoice(p, null, quiet = true)
            return
        }
        val all = textChoices(groups)
        Trace.i(TAG, "text 恢复 key=$key pos=$preferredTextPos 候选=${all.size}")
        val hit = all.firstOrNull { it.key == key && it.pos == preferredTextPos }
            ?: all.firstOrNull { it.key == key }
            ?: preferredTextSoft?.let { s ->
                all.firstOrNull { it.softKey == s && it.pos == preferredTextPos }
                    ?: all.firstOrNull { it.softKey == s }
            }
            ?: run { Trace.i(TAG, "text 没找到匹配的轨"); return }
        Trace.i(TAG, "text 套用：${hit.name} @${hit.pos}")
        applyTextChoice(p, hit, quiet = true)
    }

    /** 字幕列表从右侧滑出，窄一列，一行一条，点一下即生效 */
    private fun showTextMenu() {
        val p = player ?: return
        if (subSheet != null) {
            hideTextMenu()
            return
        }
        val groups = p.currentTracks.groups.filter { it.type == C.TRACK_TYPE_TEXT }
        val all = textChoices(groups)
        if (all.isEmpty()) {
            showHint("这条线路没有字幕")
            return
        }
        val ordered = all.sortedBy { SubTracks.order(it.format) }
        val counts = ordered.groupingBy { it.name }.eachCount()
        val seq = mutableMapOf<String, Int>()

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

        val ctx = this
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(MUi.dp(ctx, 6), MUi.dp(ctx, 4), MUi.dp(ctx, 6), MUi.dp(ctx, 10))
        }
        col.addView(MUi.text(ctx, "字幕 · 共 ${ordered.size} 条", 12f, R.color.m_text_2).apply {
            maxLines = 1
            setPadding(MUi.dp(ctx, 8), MUi.dp(ctx, 10), MUi.dp(ctx, 8), MUi.dp(ctx, 8))
        })

        fun addRow(label: String, checked: Boolean, onClick: () -> Unit) {
            val row = MUi.text(
                ctx, (if (checked) "✓ " else "   ") + label, 14f,
                if (checked) R.color.m_accent else R.color.m_text,
            ).apply {
                gravity = Gravity.CENTER_VERTICAL
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setPadding(MUi.dp(ctx, 8), 0, MUi.dp(ctx, 8), 0)
                minHeight = MUi.dp(ctx, 44)
                isClickable = true
                background = MUi.ripple(ctx, MUi.round(ctx, MUi.color(ctx, R.color.m_surface), 8))
                setOnClickListener { onClick() }
            }
            col.addView(row, LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP))
        }

        addRow("关闭字幕", curKey == null) {
            applyTextChoice(p, null)
            hideTextMenu()
        }
        ordered.forEach { c ->
            val base = c.name
            val total = counts[base] ?: 1
            val n = (seq[base] ?: 0) + 1
            seq[base] = n
            addRow(if (total > 1) "$base（$n）" else base, c.key == curKey) {
                applyTextChoice(p, c)
                hideTextMenu()
            }
        }

        val scroll = ScrollView(ctx).apply {
            isVerticalScrollBarEnabled = true
            addView(col, LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP))
        }
        val content = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            addView(scroll, LinearLayout.LayoutParams(MUi.MATCH, MUi.MATCH))
        }
        // 窄条：最多 200dp，竖屏时不超过屏宽的 40%
        val wDp = minOf(200, (resources.displayMetrics.widthPixels / resources.displayMetrics.density * 0.40f).toInt())
        val sheet = MUi.sideSheet(ctx, wDp, content) { subSheet = null }
        subSheet = sheet
        playerView.hideController()
        rootView.addView(sheet, FrameLayout.LayoutParams(MUi.MATCH, MUi.MATCH))
    }

    private fun hideTextMenu() {
        val v = subSheet ?: return
        subSheet = null
        rootView.removeView(v)
        controlsTouched = true
        playerView.showController()
        scheduleHide()
    }

    private fun fmt(ms: Long): String {
        val s = ms / 1000
        return String.format("%02d:%02d", s / 60, s % 60)
    }

    private fun epBadge(): String =
        if (eps.size > 1 && epIdx in eps.indices) "  第 ${epIdx + 1}/${eps.size} 集" else ""

    /** 拖动手势用：目标位置是绝对值，from 是起手位置，用来算快进/快退多少 */
    private fun seekTo(targetMs: Long, from: Long) {
        val p = player ?: return
        if (p.duration == C.TIME_UNSET) return
        val target = targetMs.coerceIn(0, p.duration)
        val delta = target - from
        if (kotlin.math.abs(delta) < 500) return
        p.seekTo(target)
        showHint("${if (delta > 0) "快进" else "快退"} ${kotlin.math.abs(delta) / 1000} 秒 · ${fmt(target)}")
    }

    private fun brightness(delta: Float) {
        val lp = window.attributes
        lp.screenBrightness = (lp.screenBrightness.coerceIn(0.05f, 1f) + delta).coerceIn(0.05f, 1f)
        window.attributes = lp
        showHint("亮度 ${Math.round(lp.screenBrightness * 100)}%")
    }

    private fun volume(delta: Float) {
        val max = audio.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        val cur = audio.getStreamVolume(AudioManager.STREAM_MUSIC)
        val next = (cur + (delta * max).toInt()).coerceIn(0, max)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, next, 0)
        showHint("音量 ${Math.round(next * 100f / max)}%")
    }

    private fun is115Stream(): Boolean {
        val u = url.lowercase()
        return u.contains("115.com") || u.contains("115cdn.com")
    }

    /** 115 账号限速时一直转圈，缓冲超 8 秒提一句，每集只提一次 */
    private val stuck115Tip = Runnable {
        val p = player ?: return@Runnable
        if (stuck115Gen == gen || p.playbackState != Player.STATE_BUFFERING) return@Runnable
        stuck115Gen = gen
        Trace.i(TAG, "115 限速卡顿提示")
        hintView.text = "115 账号限速，卡就换个片源看"
        hintView.visibility = View.VISIBLE
        handler.removeCallbacks(hideHint)
        handler.postDelayed(hideHint, 4_000)
    }

    private fun showHint(s: String, ms: Long = 1_500) {
        hintView.text = s
        hintView.visibility = View.VISIBLE
        handler.removeCallbacks(hideHint)
        handler.postDelayed(hideHint, ms)
    }

    private fun saveProgress() {
        val p = player ?: return
        if (progId.isNotBlank() && p.duration != C.TIME_UNSET && p.currentPosition > 0) {
            PlayProgress.save(this, progId, p.currentPosition, p.duration)
        }
    }

    private fun onCompleted() {
        if (System.currentTimeMillis() - completedAt < 1_500) return
        completedAt = System.currentTimeMillis()
        saveProgress()
        if (eps.size > 1 && epIdx >= 0 && epIdx + 1 < eps.size) startEp(epIdx + 1)
        else showHint("已播完")
    }

    private fun startEp(idx: Int) {
        if (idx !in eps.indices) {
            showHint(if (idx < 0) "已经是第一集" else "已经是最后一集")
            return
        }
        saveProgress()
        epIdx = idx
        val ep = epNames.getOrNull(idx) ?: "第${idx + 1}集"
        progId = if (progBase.isNotBlank()) progBase + ep
        else PlayProgress.makeId(siteKey, nameBase, flag, ep)
        title = if (nameBase.isNotBlank()) "$nameBase · $ep" else ep
        resumeHintShown = false
        val g = gen
        resolveJob?.cancel()
        resolveJob = lifecycleScope.launch {
            try {
                val resolved = PlayerEngine.resolveEpisode(
                    this@MobilePlayerActivity, spiderClass, flag, eps[idx], siteExt,
                )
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

    override fun onBackPressed() { saveProgress(); finish() }

    private fun releasePlayer() {
        gen++
        resolveJob?.cancel()
        resolveJob = null
        handler.removeCallbacks(hideHint)
        handler.removeCallbacks(hideBars)
        handler.removeCallbacks(magnetTick)
        runCatching { magnetView.visibility = View.GONE }
        playerView.player = null
        player?.release()
        player = null
    }

    override fun onStop() { saveProgress(); super.onStop() }
    override fun onDestroy() {
        saveProgress()
        releasePlayer()
        // 磁力会话跟着播放页走：停引擎、删这次下载的缓存
        MagnetPlayback.stop()
        super.onDestroy()
    }
}
