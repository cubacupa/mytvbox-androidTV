package com.cubacupa.mytvbox

import android.content.Context
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory

/**
 * 电台播放器：ExoPlayer 纯音频薄封装。
 *
 * 只做三件播放页关心的、而播放器不会替你做的事：
 *   1) 一条线路起不来就自动换下一条（电台流时效性差，三条线路很常见，
 *      第一条挂掉的概率不低，让用户手动换线路是最后手段而不是第一选择）；
 *   2) 换台时把旧实例彻底释放，并用代次号丢弃旧实例迟到的回调——
 *      不这么做会出现「刚切到 A 台，两秒后被 B 台残留的 error 顶掉」；
 *   3) 音量走播放器自己，不碰系统音量：在电台里调的音量不该影响 App 之外。
 */
class RadioPlayer(context: Context) {

    /** 'buffering' | 'playing' | 'paused' | 'error' */
    var onState: (String) -> Unit = {}
    /** 真正播不出来时的原因（所有线路都失败才报） */
    var onFail: (String) -> Unit = {}

    private val appContext = context.applicationContext
    private val main = Handler(Looper.getMainLooper())
    private var player: ExoPlayer? = null
    private var urls: List<String> = emptyList()
    private var idx = 0
    /** 代次：每次换台 +1，旧实例的回调看到代次不符就全部丢弃 */
    private var gen = 0
    private var vol = 65
    /** 用户意图（想听 / 想停），决定恢复之后到底播不播 */
    private var want = false
    /** 本线路第一次出声的时刻，用来判断「真播过一段，还是刚出声就断」 */
    private var playedAt = 0L
    /** 播着播着断掉后已经自动重连过几次（每次 open 归零，别无限重连） */
    private var reconnected = 0
    private var focusRequest: AudioFocusRequest? = null
    /** 最后一条线路的错误码，全线路失败时一起报出去，免得只看到「都连不上」查不动 */
    private var lastError: String = ""

    private val audioAttrs = AudioAttributes.Builder()
        .setUsage(C.USAGE_MEDIA)
        .setContentType(C.AUDIO_CONTENT_TYPE_MUSIC)
        .build()

    private inner class L(private val g: Int) : Player.Listener {
        override fun onPlaybackStateChanged(state: Int) {
            if (g != gen) return
            when (state) {
                Player.STATE_READY -> {
                    if (playedAt == 0L) playedAt = System.currentTimeMillis()
                    onState(if (player?.isPlaying == true) "playing" else "paused")
                }
                Player.STATE_ENDED -> {
                    // 直播流走到 ENDED 只有两种可能：服务器只吐一小段就关连接（播几秒就断），
                    // 或真播了一阵链路自己断了。前者别重连——重连也一样几秒就断；后者重连一次通常能接上
                    val ms = if (playedAt > 0) System.currentTimeMillis() - playedAt else 0
                    playedAt = 0
                    if (ms < 4000) {
                        nextOnFail()
                    } else if (reconnected < 1 && want) {
                        reconnected++
                        onState("buffering")
                        main.postDelayed({ if (g == gen) start(idx) }, 800)
                    } else {
                        failHard("线路已断开，点播放重连")
                    }
                }
                else -> Unit
            }
        }

        override fun onIsPlayingChanged(isPlaying: Boolean) {
            if (g != gen) return
            if (isPlaying) {
                if (playedAt == 0L) playedAt = System.currentTimeMillis()
                onState("playing")
            }
        }

        override fun onPlayerError(error: PlaybackException) {
            if (g != gen) return
            lastError = "${error.errorCodeName}: ${error.message?.take(110)}"
            nextOnFail()
        }
    }

    fun open(list: List<String>, volume: Int, autoplay: Boolean) {
        vol = volume.coerceIn(0, 100)
        want = autoplay
        reconnected = 0
        playedAt = 0
        urls = list
        start(0)
    }

    private fun start(i: Int) {
        val g = ++gen
        drop()
        if (i >= urls.size) {
            failHard("这个台的线路都连不上，换个台试试")
            return
        }
        idx = i
        onState("buffering")
        val p = ExoPlayer.Builder(appContext)
            .setAudioAttributes(audioAttrs, true)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(appContext).setDataSourceFactory(
                    DefaultDataSource.Factory(
                        appContext,
                        DefaultHttpDataSource.Factory()
                            .setUserAgent(RadioApi.UA)
                            .setAllowCrossProtocolRedirects(true)
                            .setConnectTimeoutMs(12_000)
                            .setReadTimeoutMs(12_000),
                    )
                )
            )
            .build()
        p.addListener(L(g))
        player = p
        try {
            acquireFocus()
            p.setMediaItem(MediaItem.fromUri(urls[i]))
            p.prepare()
            p.volume = vol / 100f
            p.playWhenReady = want
        } catch (_: Throwable) {
            nextOnFail()
            return
        }
        // 起播太慢也换下一条：8 秒没声基本就是这条线路堵死
        main.postDelayed({
            if (g == gen && playedAt == 0L) {
                nextOnFail()
            }
        }, 12000)
    }

    private fun nextOnFail() {
        if (idx + 1 < urls.size) start(idx + 1) else failHard("这个台的线路都连不上，换个台试试")
    }

    /**
     * 彻底放不出来：把实例收掉、回到第一条线路。
     * 不收拾干净的话，用户看到红字后点「播放」会打到已经 error 的旧实例上，
     * 屏幕从「已暂停」变成「播放中」但一点声音都没有。
     */
    private fun failHard(msg: String) {
        val detail = lastError
        lastError = ""
        idx = 0
        playedAt = 0
        reconnected = 0
        want = true
        drop()
        onState("error")
        onFail(if (detail.isEmpty()) msg else "$msg（$detail）")
    }

    /** 释放当前实例（不动 want：换台时用户还是想听的） */
    private fun drop() {
        player?.let {
            it.stop()
            it.release()
        }
        player = null
    }

    fun setVolume(v: Int) {
        vol = v.coerceIn(0, 100)
        player?.volume = vol / 100f
    }

    fun pause() {
        want = false
        player?.pause()
        onState("paused")
    }

    fun resume() {
        want = true
        val p = player
        if (p == null) {
            // 已经释放（切走过）或者压根没起过播：urls 可能还是空的，必须整条重开
            start(idx)
            return
        }
        p.play()
    }

    /** 有可播线路（进页面选台但没自动播时，点播放才有东西可放） */
    fun hasSource(): Boolean = urls.isNotEmpty()

    /** 只记住线路、不出声：进页面时先选台，等用户按播放 */
    fun prime(list: List<String>) {
        if (urls == list) return
        urls = list
        idx = 0
    }

    fun close() {
        want = false
        gen++
        drop()
        releaseFocus()
    }

    private fun acquireFocus() {
        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            if (focusRequest == null) {
                focusRequest = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).build()
            }
            am.requestAudioFocus(focusRequest!!)
        } else {
            @Suppress("DEPRECATION")
            am.requestAudioFocus(null, AudioManager.STREAM_MUSIC, AudioManager.AUDIOFOCUS_GAIN)
        }
    }

    private fun releaseFocus() {
        val am = appContext.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            focusRequest?.let { am.abandonAudioFocusRequest(it) }
            focusRequest = null
        } else {
            @Suppress("DEPRECATION")
            am.abandonAudioFocus(null)
        }
    }
}
