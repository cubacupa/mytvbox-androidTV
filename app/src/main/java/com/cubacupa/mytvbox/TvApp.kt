package com.cubacupa.mytvbox

import android.app.Application
import com.cubacupa.mytvbox.mobile.MobileTheme
import java.io.File

class TvApp : Application() {
    override fun onCreate() {
        super.onCreate()
        // 试跑接口解析库用的是独立进程（:spiderprobe），只需要最基础的绑定；
        // 其它进程才跑完整初始化，别让主题、豆瓣这些跟试跑无关的东西干扰判词。
        val probe = procName().endsWith(":spiderprobe")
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

    private fun procName(): String = runCatching {
        File("/proc/self/cmdline").readText().trimEnd('\u0000')
    }.getOrDefault("")
}
