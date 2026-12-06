package com.cubacupa.mytvbox

import android.content.Context
import com.cubacupa.mytvbox.magnet.MagnetStream
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * 磁力播放会话的持有者。
 *
 * 一个进程同一时间只留一个会话：磁力要占带宽和磁盘，旧的不关新的起不来。
 * 播放页退出时调用 [stop]，会话自己会停引擎并删掉这次下载的缓存目录。
 */
object MagnetPlayback {

    @Volatile
    private var current: MagnetStream? = null

    /** 起一个会话并等到本地地址就绪；失败抛异常，消息可以直接显示给用户 */
    suspend fun resolve(
        context: Context,
        magnet: String,
        onStatus: (String) -> Unit,
    ): String = suspendCancellableCoroutine { cont ->
        stop()
        val stream = try {
            MagnetStream.start(context, magnet, object : MagnetStream.Listener {
                // MagnetStream 内部已经把回调 post 到主线程
                override fun progress(message: String) {
                    if (cont.isActive) onStatus(message)
                }

                override fun ready(url: String, mime: String, name: String) {
                    if (cont.isActive) cont.resume(url)
                }

                override fun error(message: String) {
                    if (cont.isActive) cont.resumeWithException(IllegalStateException(message))
                }
            })
        } catch (e: Throwable) {
            if (cont.isActive) cont.resumeWithException(e)
            return@suspendCancellableCoroutine
        }
        current = stream
        cont.invokeOnCancellation {
            stream.close()
            if (current === stream) current = null
        }
    }

    /** 播放页结束或换源时释放：停引擎、删缓存 */
    fun stop() {
        val s = current ?: return
        current = null
        runCatching { s.close() }
    }

    /** 磁力流的即时下载情况；不是磁力地址、会话已结束或还没采样到的，返回 null */
    class Speed(val rateBps: Long, val done: Long, val total: Long)

    fun speedOf(url: String): Speed? {
        if (!isMagnetUrl(url)) return null
        val s = current ?: return null
        if (s.isClosed) return null
        return Speed(s.rateBps(), s.doneBytes(), s.totalBytes())
    }

    /** 磁力播放走本机回环地址的 /stream/ 路径，没有别的线路是这个形态 */
    fun isMagnetUrl(url: String): Boolean =
        url.startsWith("http://127.0.0.1:") && url.contains("/stream/")

    /**
     * 磁力续播点超过这个时长就改成从头播。
     *
     * 磁力会话一退出就把下载缓存删了，下次是全新的下载；续播点越靠后，等于让引擎
     * 先把前面那一大段顺序下完才吐出第一个字，黑屏几分钟也未必等到。从头播反而是
     * 顺序下载最快出画面的位置，后面的分片引擎会自己接着补。
     */
    const val RESUME_LIMIT_MS = 60_000L

    /** 这一条地址该从哪个位置起播：磁力太靠后的续播点丢掉，其余照旧 */
    fun startPosition(url: String, saved: Long): Long =
        if (isMagnetUrl(url) && saved > RESUME_LIMIT_MS) 0L else saved

    /** 黑屏转圈时显示的那行字：只报速度与已下多少，不解释原因 */
    fun speedText(speed: Speed): String {
        val rate = speed.rateBps
        val mb = speed.done / (1024.0 * 1024.0)
        val perSec = when {
            rate >= 1024L * 1024L ->
                String.format(java.util.Locale.US, "%.1f MB/s", rate / 1048576.0)
            rate >= 1024L -> "${rate / 1024} KB/s"
            else -> ""
        }
        val size = if (mb >= 0.1) String.format(java.util.Locale.US, "已下 %.0f MB", mb) else ""
        return when {
            perSec.isNotEmpty() && size.isNotEmpty() -> "磁力下载 $perSec · $size"
            perSec.isNotEmpty() -> "磁力下载 $perSec"
            size.isNotEmpty() -> "磁力下载 · $size"
            else -> "正在寻找分享者…"
        }
    }

    /** App 启动时清掉上次被系统杀掉留下的缓存目录 */
    fun cleanStale(context: Context) {
        // 正在播的时候从桌面再点一次图标也会走到这里，不能把在用的目录删了
        if (current != null) return
        runCatching { MagnetStream.cleanStaleSessions(context) }
    }
}
