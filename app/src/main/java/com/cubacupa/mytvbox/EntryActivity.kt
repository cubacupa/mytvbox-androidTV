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
 * 判定优先级：uiMode=TELEVISION > FEATURE_LEANBACK > ro.hardware.type=television
 * > 无电话功能且屏幕够大。
 * 当贝等国产盒子常常三项标准 TV 标记全都不声明，只能靠最后一条兜底。
 * 手机一定有 FEATURE_TELEPHONY，不会误判。
 */
class EntryActivity : AppCompatActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 上次被系统杀掉留下的磁力缓存，进 App 顺手清掉
        Thread { MagnetPlayback.cleanStale(applicationContext) }.start()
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
            // 当贝 DBZ1pro 等国产盒子：uiMode=normal、无 leanback、无 television feature，
            // 三项全落空。手机必有 telephony，用「无电话 + 长边 dp 够大」兜底。
            // 不用对角线英寸：盒子 density 常是 2.0，1080p 算出来 6.88 英寸刚好漏掉。
            // 也不看 SCREENLAYOUT_SIZE：它按短边算，1080p@2.0 短边 540dp 只报 normal，同样漏。
            // 1080p@2.0 长边 960dp，稳过 720；手机有 telephony 挡着，不会误判。
            if (!ctx.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY)) {
                val cfg = ctx.resources.configuration
                if (maxOf(cfg.screenWidthDp, cfg.screenHeightDp) >= 720) return true
            }
            return false
        }
    }
}
