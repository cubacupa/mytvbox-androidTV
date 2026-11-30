package com.cubacupa.mytvbox

import android.app.Application
import com.cubacupa.mytvbox.mobile.MobileTheme
import java.io.File

class TvApp : Application() {
    override fun onCreate() {
        super.onCreate()
        SpiderEngine.bind(this)
        DoubanStore.init(this)
        NetDiskResolver.bind(this)
        SpiderEngine.debugDir = File(cacheDir, "dbg")
        Trace.file = File(cacheDir, "dbg/play.log")
        // 手机端的浅色/深色偏好要在第一帧之前生效，否则启动会闪一下另一套配色。
        // 电视端固定深色配色，不参与主题切换。
        if (!EntryActivity.isTv(this)) MobileTheme.apply(this)
    }
}
