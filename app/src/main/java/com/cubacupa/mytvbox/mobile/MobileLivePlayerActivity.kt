package com.cubacupa.mytvbox.mobile

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import com.cubacupa.mytvbox.R
import com.cubacupa.mytvbox.LiveChannel
import com.cubacupa.mytvbox.LiveMarkStore
import com.cubacupa.mytvbox.PlayerEngine
import org.json.JSONArray
import kotlin.math.abs

/** 手机横屏直播播放：上/下换台、左/右换线路，点击显示操作提示 */
class MobileLivePlayerActivity : AppCompatActivity() {

    private var player: ExoPlayer? = null
    private lateinit var pv: PlayerView
    private lateinit var hint: TextView
    private lateinit var title: TextView
    private var stations: List<LiveChannel> = emptyList()
    private var idx = 0
    private var line = 0
    private var bars = true
    private lateinit var gestures: GestureDetector
    private lateinit var top: LinearLayout
    /** 锁住触摸，防止躺着看时误碰换台/换线路 */
    private var locked = false
    private lateinit var lockBtn: TextView
    private lateinit var lockShield: View
    private lateinit var unlockBtn: TextView
    private val hideUnlock = Runnable { unlockBtn.visibility = View.GONE }
    /**
     * 锁定后只认单击：滑动不弹解锁按钮。
     * 必须 lazy：GestureDetector 构造时读 ViewConfiguration→getResources()，
     * 字段初始化早于 attachBaseContext，直接写 `= GestureDetector(this,…)` 会 NPE。
     */
    private val lockTap by lazy {
        GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                unlockBtn.visibility = View.VISIBLE
                unlockBtn.removeCallbacks(hideUnlock)
                unlockBtn.postDelayed(hideUnlock, 3_000)
                return true
            }
        })
    }
    /** 当前频道已经播不通的线路地址，防止错误回调在原地反复重试 */
    private val tried = mutableSetOf<String>()

    companion object {
        const val EX_RESULT_IDX = "result_idx"
        fun open(ctx: Context, list: List<LiveChannel>, idx: Int) {
            val arr = JSONArray()
            list.forEach { c ->
                val o = org.json.JSONObject().put("name", c.name)
                // id 要带过去：线路记忆和收藏都按「频道 key」存，用名字当 key 会跟电视端对不上
                o.put("id", c.id.ifEmpty { c.name })
                val lines = JSONArray()
                c.lines.forEach { lines.put(it.url) }
                o.put("lines", lines)
                arr.put(o)
            }
            ctx.startActivity(Intent(ctx, MobileLivePlayerActivity::class.java)
                .putExtra("list", arr.toString()).putExtra("idx", idx))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 播放期间保持亮屏，避免系统超时熄屏；Activity 销毁时窗口自动释放
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        stations = parse(intent.getStringExtra("list").orEmpty())
        if (stations.isEmpty()) { finish(); return }
        idx = intent.getIntExtra("idx", 0).coerceIn(0, stations.lastIndex)

        // 换线路走左右滑动；PlayerView 会吃掉触摸，所以在这里统一分发
        gestures = GestureDetector(this, object : GestureDetector.SimpleOnGestureListener() {
            override fun onDown(e: MotionEvent): Boolean = true

            /** 单击（不是滑动）才收放顶栏 */
            override fun onSingleTapConfirmed(e: MotionEvent): Boolean {
                toggleBars()
                return true
            }

            override fun onFling(e1: MotionEvent?, e2: MotionEvent, vx: Float, vy: Float): Boolean {
                if (e1 == null) return false
                val dx = e2.x - e1.x
                val dy = e2.y - e1.y
                if (abs(dx) > abs(dy) && abs(dx) > MUi.dp(this@MobileLivePlayerActivity, 56)) {
                    switchLine(if (dx > 0) -1 else 1)
                    return true
                }
                return false
            }
        })
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        pv = PlayerView(this).apply { useController = false }
        root.addView(pv, FrameLayout.LayoutParams(MUi.MATCH, MUi.MATCH))
        // 画面上叠一层透明层接手势：SurfaceView 会吞掉 DOWN 之后的 MOVE/UP，父层收不到滑动
        val touchLayer = View(this).apply {
            isClickable = true
            setOnTouchListener { _, ev ->
                gestures.onTouchEvent(ev)
                true
            }
        }
        root.addView(touchLayer, FrameLayout.LayoutParams(MUi.MATCH, MUi.MATCH))
        // 锁定层盖在手势层上吞掉全部触摸；解锁按钮在它上面
        lockShield = View(this).apply {
            visibility = View.GONE
            isClickable = true
            setOnTouchListener { _, ev -> lockTap.onTouchEvent(ev); true }
        }
        root.addView(lockShield, FrameLayout.LayoutParams(MUi.MATCH, MUi.MATCH))
        top = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(MUi.dp(this@MobileLivePlayerActivity, 16), MUi.dp(this@MobileLivePlayerActivity, 12), 0, 0)
            setBackgroundColor(Color.parseColor("#99000000"))
        }
        top.addView(btn("‹ 返回") { finish() })
        title = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 16f
            layoutParams = LinearLayout.LayoutParams(0, MUi.WRAP, 1f)
            gravity = Gravity.CENTER
        }
        top.addView(title)
        top.addView(btn("上一个") { switch(-1) })
        top.addView(btn("下一个") { switch(1) })
        lockBtn = btn("锁定") { setLocked(true) }
        top.addView(lockBtn)
        root.addView(top, FrameLayout.LayoutParams(MUi.MATCH, MUi.WRAP, Gravity.TOP))
        hint = TextView(this).apply {
            setTextColor(Color.WHITE); textSize = 15f
            gravity = Gravity.CENTER
            background = androidx.core.content.ContextCompat.getDrawable(this@MobileLivePlayerActivity, R.drawable.player_hint_bg)
            visibility = View.GONE
        }
        root.addView(hint, FrameLayout.LayoutParams(MUi.WRAP, MUi.WRAP, Gravity.CENTER))
        unlockBtn = btn("解锁") { setLocked(false) }.apply {
            textSize = 15f
            visibility = View.GONE
            background = androidx.core.content.ContextCompat.getDrawable(
                this@MobileLivePlayerActivity, R.drawable.player_hint_bg)
        }
        root.addView(unlockBtn, FrameLayout.LayoutParams(MUi.WRAP, MUi.WRAP, Gravity.CENTER).apply {
            topMargin = MUi.dp(this@MobileLivePlayerActivity, 80)
        })
        // 顶栏显隐交给 onSingleTapConfirmed：用 click 监听会把「滑动」也判成点击
        setContentView(root)

        LiveMarkStore.init(this)
        player = PlayerEngine.build(this, live = true).also { pv.player = it }
        player?.addListener(object : Player.Listener {
            /** 这条线路不通就换下一条；整张线路表都试完才告诉用户 */
            override fun onPlayerError(error: PlaybackException) {
                val c = stations.getOrNull(idx) ?: return
                c.lines.getOrNull(line)?.let { tried += it.url }
                val next = c.lines.indices.firstOrNull { c.lines[it].url !in tried }
                if (next != null) {
                    line = next
                    play()
                    showHint("线路不通，换下一条")
                } else {
                    showHint("这个频道的线路都试过了")
                }
            }

            /** 真出画面了才记成「这条能播」，下次直接从它起播 */
            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (!isPlaying) return
                val c = stations.getOrNull(idx) ?: return
                c.lines.getOrNull(line)?.let { LiveMarkStore.markGood(keyOf(c), it.url) }
            }
        })
        apply()
        showHint("左右滑动换线路")
    }

    private fun toggleBars() {
        if (locked) return
        bars = !bars
        top.visibility = if (bars) View.VISIBLE else View.GONE
    }

    /** 锁定只吞触摸，不改播放状态；点画面才出解锁按钮，再点一下才解开 */
    private fun setLocked(on: Boolean) {
        locked = on
        lockShield.visibility = if (on) View.VISIBLE else View.GONE
        unlockBtn.visibility = View.GONE
        unlockBtn.removeCallbacks(hideUnlock)
        bars = !on
        top.visibility = if (bars) View.VISIBLE else View.GONE
        showHint(if (on) "已锁定 · 点画面显示解锁按钮" else "已解锁", if (on) 4_000L else 2_000L)
    }

    private fun btn(label: String, onClick: () -> Unit): TextView = MUi.text(this, label, 13f, android.R.color.white).apply {
        setPadding(MUi.dp(this@MobileLivePlayerActivity, 10), MUi.dp(this@MobileLivePlayerActivity, 8),
            MUi.dp(this@MobileLivePlayerActivity, 10), MUi.dp(this@MobileLivePlayerActivity, 8))
        isClickable = true
        setOnClickListener { onClick() }
    }

    private fun parse(json: String): List<LiveChannel> {
        val out = mutableListOf<LiveChannel>()
        try {
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val c = LiveChannel(id = o.optString("id").ifBlank { o.optString("name") }, name = o.optString("name"))
                o.optJSONArray("lines")?.let { ls ->
                    for (j in 0 until ls.length()) {
                        val u = ls.optString(j)
                        if (u.isNotBlank()) c.addLine("线路${j + 1}", u)
                    }
                }
                if (c.lines.isNotEmpty()) out += c
            }
        } catch (_: Throwable) {
        }
        return out
    }

    private fun apply(resetLine: Boolean = true) {
        val c = stations.getOrNull(idx) ?: return
        if (resetLine) line = startLine(c)
        if (line !in c.lines.indices) line = 0
        tried.clear()
        play()
    }

    /** 频道 key 与电视端一致：tvg-id 优先，没有才用名字 */
    private fun keyOf(c: LiveChannel): String = c.id.ifEmpty { c.name }

    /** 起播线路：上次验证能播的那条优先，跳过源里常失效的第一条 */
    private fun startLine(c: LiveChannel): Int {
        val good = LiveMarkStore.lastGood(keyOf(c))
        if (good.isEmpty()) return 0
        val i = c.lines.indexOfFirst { it.url == good }
        return if (i >= 0) i else 0
    }

    private fun play() {
        val c = stations.getOrNull(idx) ?: return
        val l = c.lines.getOrNull(line) ?: return
        title.text = "${c.name} · ${l.name}"
        player?.apply {
            stop()
            clearMediaItems()
            setMediaItem(PlayerEngine.item(l.url))
            prepare()
            playWhenReady = true
        }
    }

    private fun switch(delta: Int) {
        val next = idx + delta
        if (next !in stations.indices) {
            showHint(if (delta < 0) "已经是第一个台" else "已经是最后一个台")
            return
        }
        idx = next
        apply()
        showHint(stations[idx].name)
    }

    private fun switchLine(delta: Int) {
        val c = stations.getOrNull(idx) ?: return
        val next = line + delta
        if (next !in c.lines.indices) {
            showHint(if (delta < 0) "已经是第一条线路" else "已经是最后一条线路")
            return
        }
        line = next
        apply(resetLine = false)
        showHint("${c.name} · ${c.lines[line].name}")
    }

    override fun onBackPressed() {
        setResult(RESULT_OK, Intent().putExtra(EX_RESULT_IDX, idx))
        finish()
    }

    private fun showHint(s: String, ms: Long = 2_000) {
        hint.text = s
        hint.visibility = View.VISIBLE
        hint.removeCallbacks(hideHint)
        hint.postDelayed(hideHint, ms)
    }

    private val hideHint = Runnable { hint.visibility = View.GONE }

    override fun onDestroy() {
        player?.release()
        player = null
        super.onDestroy()
    }
}
