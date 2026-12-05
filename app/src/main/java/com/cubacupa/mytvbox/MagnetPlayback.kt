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

    /** App 启动时清掉上次被系统杀掉留下的缓存目录 */
    fun cleanStale(context: Context) {
        // 正在播的时候从桌面再点一次图标也会走到这里，不能把在用的目录删了
        if (current != null) return
        runCatching { MagnetStream.cleanStaleSessions(context) }
    }
}
