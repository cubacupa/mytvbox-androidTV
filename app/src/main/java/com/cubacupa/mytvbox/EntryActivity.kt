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
        intent.getStringExtra(EXTRA_MAGNET_PROBE)?.let { probeMagnet(it) }
        intent.getStringExtra(EXTRA_SITE_PROBE)?.let { probeSite(it) }
        startActivity(i)
        finish()
    }

    /**
     * 磁力自检（只在可调试包里生效）：一条命令就能确认「引擎能不能起来、本地 HTTP 能不能吐数据」，
     * 不用在界面上点半天。结果同时进 logcat 与 cache/dbg/play.log。
     *
     * adb shell am start -n com.cubacupa.mytvbox/.EntryActivity \
     *   --es magnet_probe "magnet:?xt=urn:btih:..."
     */
    private fun probeMagnet(magnet: String) {
        val debuggable =
            applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        if (!debuggable) return
        Thread {
            val started = System.currentTimeMillis()
            try {
                val url =
                    kotlinx.coroutines.runBlocking {
                        MagnetPlayback.resolve(applicationContext, magnet) { msg ->
                            Trace.i("magnet", "自检 $msg")
                        }
                    }
                Trace.i("play", "MAGNET 自检就绪 ${System.currentTimeMillis() - started}ms $url")
                val bytes = readFewBytes(url)
                Trace.i("play", "MAGNET 自检读到 $bytes 字节，用时 ${System.currentTimeMillis() - started}ms")
            } catch (e: Throwable) {
                Trace.e("play", "MAGNET 自检失败：${e.message}")
            } finally {
                MagnetPlayback.stop()
            }
        }.start()
    }

    /**
     * 站点自检（只在可调试包里生效）：按站点自己那份 jar 拉一遍主页分类 + 第一页 + 第一条详情，
     * 用来确认「站点级 jar 有没有真的加载对」，不用在电视上点半天。
     *
     * adb shell am start -n com.cubacupa.mytvbox/.EntryActivity \
     *   --es site_probe '{"api":"csp_XYQHiker","jar":"https://…jar","ext":"https://…json"}'
     */
    private fun probeSite(json: String) {
        val debuggable =
            applicationInfo.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE != 0
        if (!debuggable) return
        val o = runCatching { org.json.JSONObject(json) }.getOrNull() ?: return
        val api = o.optString("api")
        val jar = o.optString("jar").takeIf { it.isNotBlank() }
        val ext = o.optString("ext").takeIf { it.isNotBlank() }
        val clazz = api.removePrefix("csp_")
        Thread {
            try {
                val home = kotlinx.coroutines.runBlocking { SpiderEngine.home(clazz, ext, jar) }
                Trace.i("play", "SITE 自检 $api 分类=${home.categories.size} 片=${home.videos.size} " +
                    home.categories.take(6).joinToString("|") { "${it.id}/${it.name}" })
                val cat = home.categories.firstOrNull() ?: return@Thread
                val page = kotlinx.coroutines.runBlocking {
                    SpiderEngine.categoryPage(clazz, cat.id, "1", ext, jar = jar)
                }
                Trace.i("play", "SITE 自检 分类「${cat.name}」第一页=${page.videos.size} 条")
                val first = page.videos.firstOrNull() ?: return@Thread
                val d = kotlinx.coroutines.runBlocking {
                    SpiderEngine.detailFor(clazz, ext, first, jar = jar)
                }
                Trace.i("play", "SITE 自检 详情「${first.name}」线路=${d?.lines?.size ?: -1} 条")
            } catch (e: Throwable) {
                Trace.e("play", "SITE 自检失败：${e.message}")
            }
        }.start()
    }

    /** 只有本地流真的按字节吐出来，播放器才可能起播；这里只取 256KB 验证 */
    private fun readFewBytes(url: String): Long {
        val conn = (java.net.URL(url).openConnection() as java.net.HttpURLConnection)
        conn.setRequestProperty("Range", "bytes=0-262143")
        conn.connectTimeout = 30_000
        conn.readTimeout = 30_000
        var total = 0L
        try {
            conn.inputStream.use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val n = input.read(buffer)
                    if (n <= 0) break
                    total += n
                    if (total >= 256 * 1024) break
                }
            }
        } finally {
            conn.disconnect()
        }
        return total
    }

    companion object {
        const val EXTRA_MAGNET_PROBE = "magnet_probe"
        const val EXTRA_SITE_PROBE = "site_probe"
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
