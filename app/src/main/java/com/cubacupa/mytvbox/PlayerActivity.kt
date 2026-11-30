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
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.media3.common.C
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.Tracks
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
    private lateinit var playerView: PlayerView
    private lateinit var titleView: TextView
    private lateinit var hintView: TextView
    private lateinit var resView: TextView
    private lateinit var clockView: TextView

    /** 每次重建播放器 ++，所有回调入口先比代次 */
    private var gen = 0
    private var resolveJob: Job? = null
    /** 音轨提示每部片只说一次 */
    private var audioWarned = false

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
        val root = FrameLayout(this)
        playerView = PlayerView(this).apply {
            useController = true
            resizeMode = androidx.media3.ui.AspectRatioFrameLayout.RESIZE_MODE_FIT
            setBackgroundColor(Color.BLACK)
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
        playerView.setControllerVisibilityListener(
            PlayerView.ControllerVisibilityListener { visible ->
                controllerVisible = visible == View.VISIBLE
                resView.visibility = if (controllerVisible) View.VISIBLE else View.GONE
                clockView.visibility = if (controllerVisible) View.VISIBLE else View.GONE
            },
        )

        hintView = TextView(this).apply {
            textSize = 16f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            setBackgroundColor(resources.getColor(R.color.player_hint_bg_color, theme))
            visibility = View.GONE
        }
        root.addView(
            hintView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER,
            ),
        )

        clockTick.run()
        setContentView(root)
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
        headers = emptyMap()
        val hk = src.getStringArrayExtra(EXTRA_HK)
        val hv = src.getStringArrayExtra(EXTRA_HV)
        if (hk != null && hv != null) {
            headers = hk.indices.filter { it < hv.size }.associate { hk[it] to hv[it] }
        }
        if (url.isBlank()) { finish(); return }
        resolveJob?.cancel()
        seekedOnReady = false
        completedFired = 0L
        audioWarned = false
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

        val saved = if (progId.isNotBlank()) PlayProgress.get(this, progId) else 0L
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
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (g != gen) return
                when (state) {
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
        showHint("← → 快退/快进 60 秒（长按连续）\n↑ ↓ 切集    OK 播放/暂停", 5_000)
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
                buildPlayer()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                showHint("这一集没抓到地址：${e.message}")
            }
        }
    }

    private fun seekBy(deltaMs: Long, quiet: Boolean = false) {
        val p = player ?: return
        if (p.duration == C.TIME_UNSET) return
        val target = (p.currentPosition + deltaMs).coerceIn(0, p.duration)
        p.seekTo(target)
        if (!quiet) {
            val sec = deltaMs / 1000
            showHint("${if (deltaMs > 0) "快进" else "快退"} $sec 秒 · ${fmtTime(target)}")
        }
    }

    /** 长按遥控器时按小步连续走，别每次重复事件都跳 60 秒 */
    private fun repeatSeek(deltaMs: Long) {
        val now = SystemClock.uptimeMillis()
        if (now - lastRepeatSeek < 150) return
        lastRepeatSeek = now
        seekBy(deltaMs, quiet = true)
    }

    /**
     * 在 dispatchKeyEvent 层分流：控制条可见时整条事件交给 Media3，
     * 遥控器上下左右才能在控制条按钮之间移动焦点、OK 才能选中按钮。
     * onKeyDown 太晚——焦点在控制条按钮上时事件根本走不到 Activity。
     */
    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val code = event.keyCode
        if (code == KeyEvent.KEYCODE_BACK || code == KeyEvent.KEYCODE_ESCAPE) {
            if (event.action == KeyEvent.ACTION_DOWN) finish()
            return true
        }
        if (controllerVisible) return super.dispatchKeyEvent(event)

        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
        when (code) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_MEDIA_REWIND -> {
                if (event.repeatCount > 0) repeatSeek(-10_000) else seekBy(-60_000)
                return true
            }
            KeyEvent.KEYCODE_DPAD_RIGHT, KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> {
                if (event.repeatCount > 0) repeatSeek(10_000) else seekBy(60_000)
                return true
            }
            KeyEvent.KEYCODE_DPAD_UP -> { startEp(epIdx - 1); return true }
            KeyEvent.KEYCODE_DPAD_DOWN -> { startEp(epIdx + 1); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE -> {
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
        releasePlayer()
        super.onDestroy()
    }
}
