package com.cubacupa.mytvbox

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import org.json.JSONArray
import org.json.JSONObject

/** 直播播放：左右换线路，上下换台，OK 出按键提示，返回退出 */
class LivePlayerActivity : AppCompatActivity() {

    private data class Station(val name: String, val key: String, val urls: List<String>)

    private var player: ExoPlayer? = null
    private var stations: List<Station> = emptyList()
    private var stationIdx = 0
    private var lines: List<String> = emptyList()
    private var index = 0
    private var playingAt = 0L
    private var listener: androidx.media3.common.Player.Listener? = null
    private lateinit var hint: TextView

    companion object {
        const val EX_RESULT_IDX = "result_idx"
        private const val EX_CHANNELS = "channels"
        private const val EX_CH_IDX = "ch_idx"
        private const val EX_START = "start"

        /** 带上整组频道，全屏里才能上下换台 */
        fun open(ctx: Context, list: List<LiveChannel>, chIdx: Int, start: Int): Intent {
            val arr = JSONArray()
            for (c in list) {
                val o = JSONObject()
                    .put("name", c.name)
                    .put("key", c.id.ifEmpty { c.name })
                    .put("url", c.url)
                val ls = JSONArray()
                for (l in c.lines) ls.put(l.url)
                o.put("lines", ls)
                arr.put(o)
            }
            return Intent(ctx, LivePlayerActivity::class.java).apply {
                putExtra(EX_CHANNELS, arr.toString())
                putExtra(EX_CH_IDX, chIdx)
                putExtra(EX_START, start)
            }
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        stations = parseStations(intent.getStringExtra(EX_CHANNELS).orEmpty())
        if (stations.isEmpty()) { finish(); return }

        val root = FrameLayout(this)
        val pv = PlayerView(this)
        root.addView(pv, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT,
        ))
        hint = TextView(this).apply {
            textSize = 14f
            setTextColor(Color.WHITE)
            gravity = Gravity.CENTER
            background = ContextCompat.getDrawable(this@LivePlayerActivity, R.drawable.player_hint_bg)
            visibility = View.GONE
            setLineSpacing(dp(4).toFloat(), 1f)
        }
        root.addView(hint, FrameLayout.LayoutParams(
            FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.CENTER_HORIZONTAL,
        ).apply { topMargin = dp(56) })
        setContentView(root)

        // 直播全屏只有换线/换台/退出，OK 弹出的控制条没有可用功能，直接关掉
        pv.useController = false
        player = PlayerEngine.build(this, live = true).also { pv.player = it }
        applyStation(intent.getIntExtra(EX_CH_IDX, 0), intent.getIntExtra(EX_START, 0))
    }

    private fun parseStations(json: String): List<Station> {
        val out = mutableListOf<Station>()
        try {
            val arr = JSONArray(json)
            for (i in 0 until arr.length()) {
                val o = arr.getJSONObject(i)
                val urls = mutableListOf<String>()
                val ls = o.optJSONArray("lines")
                if (ls != null) {
                    for (j in 0 until ls.length()) {
                        val u = ls.optString(j)
                        if (u.isNotEmpty()) urls.add(u)
                    }
                }
                if (urls.isEmpty()) {
                    o.optString("url").takeIf { it.isNotEmpty() }?.let { urls.add(it) }
                }
                if (urls.isNotEmpty()) {
                    out.add(Station(o.optString("name"), o.optString("key"), urls))
                }
            }
        } catch (_: Throwable) {
            // 传参异常就当没有频道，直接退出，不崩在播放页
        }
        return out
    }

    private fun applyStation(idx: Int, start: Int = -1) {
        stationIdx = (idx + stations.size) % stations.size
        val s = stations[stationIdx]
        lines = s.urls
        index = if (start in lines.indices) start else {
            val good = LiveMarkStore.lastGood(s.key)
            lines.indexOf(good).let { if (it >= 0) it else 0 }
        }
        playCurrent()
    }

    private fun playCurrent() {
        if (lines.isEmpty()) return
        val url = lines[index.coerceIn(lines.indices)]
        playingAt = 0
        listener?.let { player?.removeListener(it) }
        val key = stations[stationIdx].key
        val l = object : androidx.media3.common.Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                if (state == androidx.media3.common.Player.STATE_READY && playingAt == 0L) {
                    playingAt = System.currentTimeMillis()
                    // 真能播的线路记下来：下次预览/播放直接用它，跳过死的第一条
                    LiveMarkStore.markGood(key, url)
                }
            }

            override fun onPlayerError(error: androidx.media3.common.PlaybackException) {
                // 一条线路起不来自动换下一条，别让用户手动按 20 次左右键
                nextLine()
            }
        }
        listener = l
        player?.apply {
            addListener(l)
            setMediaItem(PlayerEngine.item(url))
            prepare()
            playWhenReady = true
        }
        Toast.makeText(
            this, "${stations[stationIdx].name} · 线路 ${index + 1}/${lines.size}", Toast.LENGTH_SHORT,
        ).show()
    }

    private fun nextLine() {
        if (lines.size <= 1) return
        index = (index + 1) % lines.size
        playCurrent()
    }

    private fun switchLine(delta: Int) {
        if (lines.size <= 1) {
            Toast.makeText(this, "该频道只有一条线路", Toast.LENGTH_SHORT).show()
            return
        }
        index = (index + delta + lines.size) % lines.size
        playCurrent()
    }

    private fun switchStation(delta: Int) {
        if (stations.size <= 1) {
            showHint("当前只有一个频道")
            return
        }
        applyStation(stationIdx + delta)
    }

    private val hideHint = Runnable { hint.visibility = View.GONE }

    private fun showHint(text: String) {
        hint.text = text
        hint.visibility = View.VISIBLE
        hint.removeCallbacks(hideHint)
        hint.postDelayed(hideHint, 4000)
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT -> { switchLine(-1); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { switchLine(1); return true }
            KeyEvent.KEYCODE_DPAD_UP -> { switchStation(-1); return true }
            KeyEvent.KEYCODE_DPAD_DOWN -> { switchStation(1); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER -> {
                showHint("左右键：换线路\n上下键：换台\n返回键：退出")
                return true
            }
            KeyEvent.KEYCODE_BACK -> {
                setResult(RESULT_OK, Intent().putExtra(EX_RESULT_IDX, stationIdx))
                finish()
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onDestroy() {
        player?.release(); player = null
        super.onDestroy()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
