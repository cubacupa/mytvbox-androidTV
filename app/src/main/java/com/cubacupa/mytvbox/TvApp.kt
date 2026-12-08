package com.cubacupa.mytvbox

import android.app.Application
import android.webkit.WebView
import coil.ImageLoader
import coil.ImageLoaderFactory
import coil.disk.DiskCache
import coil.memory.MemoryCache
import com.cubacupa.mytvbox.mobile.MobileTheme
import okhttp3.Dispatcher
import okhttp3.OkHttpClient
import java.io.File
import java.util.concurrent.TimeUnit

class TvApp : Application(), ImageLoaderFactory {

    override fun onCreate() {
        super.onCreate()
        // 试跑接口解析库用的是独立进程（:spiderprobe），只需要最基础的绑定；
        // 其它进程才跑完整初始化，别让主题、豆瓣这些跟试跑无关的东西干扰判词。
        val probe = procName().endsWith(":spiderprobe")
        // 试跑进程跑真实站点时会碰到 WebView。WebView 不允许两个进程共用同一个数据目录，
        // 否则主进程一创建 WebView 就崩（进程还活着时）。给试跑进程单独一套目录。
        if (probe) runCatching { WebView.setDataDirectorySuffix("spiderprobe") }
        SpiderEngine.bind(this)
        NetDiskResolver.bind(this)
        SpiderEngine.debugDir = File(cacheDir, "dbg")
        Trace.file = File(cacheDir, "dbg/play.log")
        if (!probe) {
            DoubanStore.init(this)
            // 手机端的浅色/深色偏好要在第一帧之前生效，否则启动会闪一下另一套配色。
            // 电视端固定深色配色，不参与主题切换。
            if (!EntryActivity.isTv(this)) MobileTheme.apply(this)
        }
    }

    /**
     * 海报墙的图一手都是境外 CDN（Bangumi 封面要过图片代理），一条 TCP 只跑五个请求时，
     * 一屏十几张会排成好几轮，一轮又常被超时打断，看起来就是「半天只出来一张」。
     * 放开到单主机 10 个并发：图已统一缩到 300 宽，单张二三十 KB，总带宽压力不大。
     */
    override fun newImageLoader(): ImageLoader = ImageLoader.Builder(this)
        .okHttpClient {
            OkHttpClient.Builder()
                .dispatcher(Dispatcher().apply {
                    maxRequests = 24
                    maxRequestsPerHost = 10
                })
                .connectTimeout(12, TimeUnit.SECONDS)
                .readTimeout(25, TimeUnit.SECONDS)
                .build()
        }
        .diskCache {
            DiskCache.Builder()
                .directory(cacheDir.resolve("img_cache"))
                .maxSizeBytes(96L * 1024 * 1024)
                .build()
        }
        .memoryCache {
            MemoryCache.Builder(this)
                .maxSizePercent(0.2)
                .build()
        }
        // 低端盒子上淡入动画本身也是负担，压到最短
        .crossfade(100)
        .build()

    private fun procName(): String = runCatching {
        File("/proc/self/cmdline").readText().trimEnd('\u0000')
    }.getOrDefault("")
}
