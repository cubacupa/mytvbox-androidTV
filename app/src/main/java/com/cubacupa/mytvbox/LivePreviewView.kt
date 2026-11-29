package com.cubacupa.mytvbox

import android.content.Context
import android.util.AttributeSet
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.widget.FrameLayout
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.PlayerView
import kotlin.random.Random

/**
 * 直播焦点卡的静音预览。
 *
 * 刻意不复用 PlayerActivity：那个播放器有字幕、音轨、换线路、进度条等一大套逻辑，
 * 拿来做列表预览会把焦点卡拖成第二个播放页。预览只需要「有画面 / 没画面」两件事，
 * 所以状态机做到 READY 就停，且**静音**。
 *
 * url 变化会重建播放器。旧实例的回调用代次号挡掉，避免焦点连续移动时
 * 上一个频道的回调把新频道的画面顶掉（串台）。
 *
 * 没画面时不是一块死黑：连接中显示雪花底 + 「连接中」，出错显示「信号中断」。
 */
class LivePreviewView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : FrameLayout(context, attrs) {

    /** 'connecting' | 'playing' | 'error' */
    var onStateChange: (String, String) -> Unit = { _, _ -> }

    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private var gotFrame = false

    /** 6 秒还没出首帧就当这条线路放不出来（死源常表现为 READY 后永远黑） */
    private val firstFrameWatch = Runnable {
        if (gotFrame) return@Runnable
        // 6 秒没首帧：换下一条；全试完才报信号中断
        if (idx + 1 < urls.size) {
            idx++
            open()
        } else {
            showOverlay("信号中断")
            onStateChange("error", url)
        }
    }

    // 用 TextureView：这台盒子上 SurfaceView 叠层在切换 visibility 后不重绘，表现就是「一直黑」
    // surface_type 在布局里设 app:surface_type="texture_view"
    /**
     * 必须用 TextureView（surface_type 只能走 XML 属性，代码里没有 setter）：
     * 这台盒子上 SurfaceView 放在叠层容器里拿不到可渲染的 Surface ——
     * 播放器状态能走到 READY、playlist 也拉到了，但永远不触发 onRenderedFirstFrame，
     * 表现就是「一直连接中 / 一直黑」。
     */
    private val playerView: PlayerView = (LayoutInflater.from(context)
        .inflate(R.layout.live_preview_inner, this, false) as PlayerView).apply {
        setKeepContentOnPlayerReset(true)
    }
    private val noise: NoiseView = NoiseView(context)
    private val label: TextView = TextView(context).apply {
        textSize = 12f
        setTextColor(0xFFD8D8E0.toInt())
        setBackgroundColor(0x99000000.toInt())
        val p = (8 * resources.displayMetrics.density).toInt()
        setPadding(p, p / 3, p, p / 3)
        gravity = Gravity.CENTER
    }

    private var player: ExoPlayer? = null
    private var gen = 0
    private var url = ""
    private var urls: List<String> = emptyList()
    private var idx = 0

    init {
        addView(playerView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(noise, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(label, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
            val m = (8 * resources.displayMetrics.density).toInt()
            setMargins(m, m, m, m)
        })
        showOverlay("连接中…")
    }

    /**
     * 换台：传入该频道全部线路，从 start 起播，失败自动往后轮换。
     * start 不同也要重建：探活改起点（列表没变、只是起点从死线路跳到活线路）时，
     * 只比列表会直接 return，把已经探到的那条活线路永远挡在外面。
     */
    fun setUrls(list: List<String>, start: Int = 0) {
        val clean = list.map { it.trim() }.filter { it.startsWith("http") }.distinct()
        val sameList = clean == urls
        val sameStart = start == idx
        if (sameList && sameStart) return
        urls = clean
        idx = start.coerceIn(0, (clean.size - 1).coerceAtLeast(0))
        url = clean.getOrNull(idx).orEmpty()
        open()
    }

    /** 兼容单条调用 */
    fun setUrl(u: String) = setUrls(listOf(u))

    /** 当前真正在播的线路（供外部记忆） */
    fun playingUrl(): String = if (gotFrame) url else ""

    private fun open() {
        release()
        url = urls.getOrNull(idx).orEmpty()
        if (!url.startsWith("http")) {
            showOverlay("信号中断")
            onStateChange("error", url)
            return
        }
        showOverlay("连接中…")
        val g = gen
        val p = ExoPlayer.Builder(context)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(context).setDataSourceFactory(
                    DefaultDataSource.Factory(
                        context,
                        DefaultHttpDataSource.Factory()
                            // UA 必须和体检器一致：这些 gslb 网关对不同 UA 走不同逻辑，
                            // 浏览器完整 UA 会拿到 403/空流，探活能过而播放器过不去
                            .setUserAgent("Mozilla/5.0")
                            .setAllowCrossProtocolRedirects(true)
                            // gslb 双跳 + token 型源首包 3~8 秒，8s 超时会把分片读取掐断
                            .setConnectTimeoutMs(15_000)
                            .setReadTimeoutMs(15_000),
                    )
                )
            )
            .build()
        player = p
        // 播放器必须绑到视图上：PlayerView.player 不设置的话只有状态机在跑，
        // 解码输出没有去处 —— 状态能走到 READY，画面永远不出来
        playerView.player = p
        p.volume = 0f
        p.addListener(object : Player.Listener {
            override fun onRenderedFirstFrame() {
                // 真正出画才算播起来：READY 只说明「准备好了」，死源/空流也会 READY
                if (g != gen) return
                showFrame()
                // 报的是真正出画的这条，不是最初那条——轮换到的线路才是能用的
                onStateChange("playing", url)
            }

            override fun onPlaybackStateChanged(state: Int) {
                if (g != gen) return
                when (state) {
                    Player.STATE_READY -> {
                        handler.postDelayed(firstFrameWatch, 6000)
                    }
                    Player.STATE_ENDED -> {
                        if (idx + 1 < urls.size) {
                            idx++
                            open()
                        } else {
                            showOverlay("信号中断")
                            onStateChange("error", url)
                        }
                    }
                    else -> Unit
                }
            }

            override fun onPlayerError(error: PlaybackException) {
                if (g != gen) return
                // 这条不通就试下一条：源里第一条死掉是常态，不该让用户看着黑屏
                if (idx + 1 < urls.size) {
                    idx++
                    open()
                } else {
                    showOverlay("信号中断")
                    onStateChange("error", url)
                }
            }
        })
        try {
            p.setMediaItem(MediaItem.fromUri(url))
            p.prepare()
            p.playWhenReady = true
        } catch (_: Throwable) {
            showOverlay("信号中断")
            onStateChange("error", url)
        }
    }

    /**
     * 只显示遮罩，**绝不能把视频层设成 INVISIBLE**：
     * ExoPlayer 要拿到可用的 Surface 才会渲染首帧，视频层不可见 → 没 Surface → 永远不出首帧
     * → 遮罩永远不消失。遮罩（雪花 + 状态字）叠在视频层上方，天然挡住空画面。
     */
    private fun showOverlay(txt: String) {
        gotFrame = false
        label.text = txt
        label.visibility = View.VISIBLE
        noise.visibility = View.VISIBLE
        playerView.visibility = View.VISIBLE
    }

    private fun showFrame() {
        gotFrame = true
        handler.removeCallbacks(firstFrameWatch)
        label.visibility = View.GONE
        noise.visibility = View.GONE
    }

    private fun release() {
        gen++
        gotFrame = false
        handler.removeCallbacks(firstFrameWatch)
        playerView.player = null   // 先解绑再释放，避免 TextureView 残留旧实例
        player?.let {
            it.stop()
            it.release()
        }
        player = null
    }

    /** 宿主（Activity）销毁时必须调：不释放会一直在后台拉流 */
    fun close() {
        release()
    }

    /** 雪花底：固定伪随机点阵，纯装饰，不依赖任何资源 */
    private class NoiseView(context: Context) : View(context) {
        private val dots = Array(72) { i ->
            floatArrayOf(
                ((i * 47 + 13) % 100) / 100f,
                ((i * 73 + 29) % 100) / 100f,
            )
        }
        private val paint = android.graphics.Paint().apply { isAntiAlias = false }

        override fun onDraw(canvas: android.graphics.Canvas) {
            canvas.drawColor(0xFF15171F.toInt())
            for ((i, d) in dots.withIndex()) {
                paint.color = when {
                    i % 5 == 0 -> 0xFF7A7D8A.toInt()
                    i % 3 == 0 -> 0xFF4A4D59.toInt()
                    else -> 0xFF292C36.toInt()
                }
                canvas.drawRect(
                    d[0] * width, d[1] * height,
                    d[0] * width + 2f, d[1] * height + 2f, paint,
                )
            }
        }
    }
}
