package com.cubacupa.mytvbox

import android.content.Context
import android.net.Uri
import androidx.media3.common.AudioAttributes
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.MediaMetadata
import androidx.media3.common.MimeTypes
import androidx.media3.common.PlaybackException
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultDataSource
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.ResolvingDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import kotlinx.coroutines.CancellationException

/**
 * 播放引擎参数的唯一出处。电视播放页、手机播放页、直播页都从这里拿实例：
 * 缓冲水位、UA、超时、mime 判定、地址嗅探、错误文案只在这里改一次，
 * 两端不会再各调各的。交互层（遥控器 / 触屏）仍各写各的。
 */
object PlayerEngine {

    private const val TAG = "engine"

    /**
     * 分片签名透传。
     *
     * 一批「秒播」站的 m3u8 索引地址带整套签名（pid/uk/sign/ip/t），但 playlist 里每个分片
     * 写成裸绝对路径（/m3u8/xxx/seg_000000.ts），播放器按 RFC 解析相对地址会把 query 丢掉。
     * 这类 CDN 对不带签名的分片不返回 403，而是把速度压到 1KB/s——表现就是时长读到了、
     * 画面永远停在 0:00。原版 TVBox 靠本地 Go 代理重写分片地址，这里用请求拦截补上。
     *
     * 只在「索引地址本身带 query 且以 .m3u8 结尾」时登记，只补同 host、自己不带参数的请求。
     */
    private val hlsQuery = HashMap<String, String>()

    private fun rememberHlsQuery(url: String) {
        val u = try { Uri.parse(url) } catch (e: Throwable) { return }
        if (!u.path.orEmpty().endsWith(".m3u8", ignoreCase = true)) return
        val q = u.encodedQuery ?: return
        val h = u.host ?: return
        synchronized(hlsQuery) { hlsQuery[h] = q }
    }

    private fun passHlsQuery(spec: DataSpec): DataSpec {
        val u = spec.uri
        if (!u.scheme.orEmpty().startsWith("http", ignoreCase = true)) return spec
        if (!u.encodedQuery.isNullOrEmpty()) return spec
        val h = u.host ?: return spec
        val q = synchronized(hlsQuery) { hlsQuery[h] } ?: return spec
        return spec.withUri(u.buildUpon().encodedQuery(q).build())
    }

    /** 源站对 UA 很敏感：okhttp 默认 UA 常被吃回错误页，桌面 Chrome UA 命中率最高 */
    const val UA =
        "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"

    /** 点播：水箱 10~20 秒，起播够 2.5 秒就出画面，断流重连 2 秒 */
    private const val VOD_MIN = 10_000
    private const val VOD_MAX = 20_000
    private const val VOD_PLAY = 2_500
    private const val VOD_REBUFFER = 2_000

    /** 直播：水箱压到 6~12 秒，换台 / 换线不用干等，延迟也不会越攒越多 */
    private const val LIVE_MIN = 6_000
    private const val LIVE_MAX = 12_000
    private const val LIVE_PLAY = 3_000
    private const val LIVE_REBUFFER = 3_000

    private val DIRECT_SUFFIXES =
        listOf(".m3u8", ".mp4", ".flv", ".ts", ".mkv", ".avi", ".mov", ".webm")

    /**
     * 建一个 ExoPlayer。live=true 用直播水箱，false 用点播水箱。
     * headers 里若带 User-Agent 以它为准，否则用统一的桌面 UA。
     */
    fun build(
        ctx: Context,
        headers: Map<String, String> = emptyMap(),
        live: Boolean = false,
    ): ExoPlayer {
        val ua = headers.entries.firstOrNull { it.key.equals("User-Agent", true) }?.value ?: UA
        val http = DefaultHttpDataSource.Factory()
            .setUserAgent(ua)
            .setDefaultRequestProperties(headers)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(20_000)
            .setReadTimeoutMs(20_000)
        val load = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                if (live) LIVE_MIN else VOD_MIN,
                if (live) LIVE_MAX else VOD_MAX,
                if (live) LIVE_PLAY else VOD_PLAY,
                if (live) LIVE_REBUFFER else VOD_REBUFFER,
            )
            .setPrioritizeTimeOverSizeThresholds(true)
            .build()
        val attrs = AudioAttributes.Builder()
            .setUsage(C.USAGE_MEDIA)
            .setContentType(C.AUDIO_CONTENT_TYPE_MOVIE)
            .build()
        return ExoPlayer.Builder(ctx)
            .setAudioAttributes(attrs, true)
            .setLoadControl(load)
            .setMediaSourceFactory(
                DefaultMediaSourceFactory(
                    ResolvingDataSource.Factory(DefaultDataSource.Factory(ctx, http)) { spec -> passHlsQuery(spec) },
                ),
            )
            .build()
    }

    /**
     * 装媒体项。mime 必须自己判：.m3u8 藏在 query 里时 ExoPlayer 会误判成 MP4；
     * 标题也要显式设，否则控制条左下角会被片源元数据里的小广告占掉。
     */
    fun item(url: String, title: String = "", kind: String = ""): MediaItem {
        val net = NetUrl.parse(url)
        // 记住这一集 m3u8 的签名参数，分片请求要跟着带（见 passHlsQuery）
        rememberHlsQuery(net.url)
        val b = MediaItem.Builder().setUri(Uri.parse(net.url))
        mimeOf(net.url, kind)?.let { b.setMimeType(it) }
        if (title.isNotBlank()) {
            b.setMediaMetadata(MediaMetadata.Builder().setTitle(title).build())
        }
        return b.build()
    }

    fun mimeOf(url: String, kind: String = ""): String? {
        val u = url.lowercase()
        return when {
            kind.equals("HLS", true) || u.contains("m3u8") -> MimeTypes.APPLICATION_M3U8
            kind.equals("MP4", true) || u.contains(".mp4") -> MimeTypes.VIDEO_MP4
            else -> null
        }
    }

    /** 是不是能直接交给播放器的地址（否则得先网页嗅探） */
    fun looksDirect(u: String): Boolean {
        val s = u.lowercase()
        val path = s.substringBefore('?')
        if (DIRECT_SUFFIXES.any { path.endsWith(it) }) return true
        // 签名 CDN 的 path 常不带扩展名，把真实文件名放 query 里
        // （……/oIIreA…?x-signature=…&name=bgm.mp4）。这类也是直链，
        // 误判成网页会白屏等嗅探，而视频本来能直接播。
        val named = Regex("[?&](?:name|filename|file_name|fn)=([^&#]+)")
            .find(s)?.groupValues?.get(1).orEmpty()
        if (named.isNotBlank() && DIRECT_SUFFIXES.any { named.endsWith(it) }) return true
        return s.contains(".m3u8?") || s.contains("/m3u8/") || s.contains("getm3u8")
    }

    /**
     * 切集解析链，和详情页首集同一套：spider.play 拿真实地址 → 不是直链就走网页嗅探。
     * 返回 (播放地址, 请求头)。
     */
    suspend fun resolveEpisode(
        ctx: Context,
        spiderClass: String,
        flag: String,
        raw: String,
        siteExt: String?,
    ): Pair<String, Map<String, String>> {
        var page = raw
        var parse = ""
        val extra = HashMap<String, String>()
        if (spiderClass.isNotBlank()) {
            try {
                val pr = SpiderEngine.play(spiderClass, flag, raw, siteExt)
                if (pr.url.isNotBlank()) page = pr.url
                parse = pr.parse
                extra.putAll(pr.headers)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Trace.e(TAG, "spider.play 失败：${e.message}")
            }
        }
        // 插件可能把真实地址封在 127.0.0.1 的本机 Go 代理里（手机上根本没起这个代理），
        // 首集在 PlayLauncher 里解过，切集也必须解，否则会拿 127.0.0.1:9978 去嗅探 → 连不上
        PlayLauncher.unwrapLocalProxy(page)?.let { page = it }
        val net = NetUrl.parse(page)
        val headers = net.headers + extra
        if (parse == "1" || !looksDirect(net.url)) {
            val sniffed = try {
                SniffActivity.sniff(ctx, net.url, headers)
            } catch (e: Throwable) {
                null
            }
            if (sniffed != null) return sniffed.url to (headers + sniffed.headers)
        }
        return net.url to headers
    }

    /**
     * 续播位置必须在 prepare 之前设：READY 之后再 seek 会重新拉一遍分片，
     * 解码器丢一大波帧，画面黑好几秒。
     */
    fun startFrom(player: ExoPlayer, item: MediaItem, savedMs: Long) {
        player.setMediaItem(item)
        if (savedMs > 3_000) player.seekTo(savedMs)
        player.prepare()
        player.playWhenReady = true
    }

    /**
     * 上次退出时已经贴到片尾，续播点会直接落进 ENDED。READY 时校验一次。
     * @return true 表示位置太靠尾、已回到开头
     */
    fun fixOvershoot(player: ExoPlayer, savedMs: Long): Boolean {
        val d = player.duration
        if (savedMs > 3_000 && d != C.TIME_UNSET && savedMs >= d - 5_000) {
            player.seekTo(0)
            return true
        }
        return false
    }

    /** 失败文案：给用户看的结论，不是错误码 */
    fun classify(e: PlaybackException): String = when (e.errorCode) {
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
        PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT -> "连不上服务器"
        PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND -> "地址失效"
        PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED,
        PlaybackException.ERROR_CODE_PARSING_MANIFEST_UNSUPPORTED -> "格式不支持"
        PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
        PlaybackException.ERROR_CODE_DECODING_FAILED -> "解码失败"
        else -> e.errorCodeName
    }
}
