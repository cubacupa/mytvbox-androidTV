package com.cubacupa.mytvbox

import android.app.UiModeManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.os.Build
import android.os.Bundle
import androidx.appcompat.app.AppCompatActivity
import com.cubacupa.mytvbox.mobile.MobileHomeActivity

/**
 * 唯一导出入口：电视进 TV 主页，手机进竖屏主页。
 *
 * 判定优先级：uiMode=TELEVISION > FEATURE_LEANBACK > ro.hardware.type=television。
 * 三者任一命中就算电视。小米手机三项全都不成立，稳定走 MobileHomeActivity。
 */
class EntryActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val target = if (isTv(this)) MainActivity::class.java else MobileHomeActivity::class.java
        val i = Intent(this, target)
        // 把外部传入的 find/probe 等调试参数原样带过去
        intent.extras?.let { i.putExtras(it) }
        startActivity(i)
        finish()
    }

    companion object {
        fun isTv(ctx: Context): Boolean {
            val um = ctx.getSystemService(Context.UI_MODE_SERVICE) as? UiModeManager
            if (um?.currentModeType == Configuration.UI_MODE_TYPE_TELEVISION) return true
            if (ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_LEANBACK)) return true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP &&
                ctx.packageManager.hasSystemFeature("android.hardware.type.television")
            ) return true
            return false
        }
    }
}
