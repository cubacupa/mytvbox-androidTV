package com.cubacupa.mytvbox

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.os.Handler
import android.os.Looper
import android.util.Base64
import android.webkit.WebView

/**
 * 115 官网首页本身就是登录页，但码只有 216px，还被营销大图围着，电视上又小又偏。
 *
 * 这里不再给页面整容：115 的码是 JS 现场生成的 GIF data URI（334px 位图），
 * 直接从页面里抠出来、整数倍最近邻放大画在原生 ImageView 上——二值图整数倍放大
 * 不会失真，位置和大小全由我们自己定，跟屏幕尺寸无关。
 *
 * 页面仍在原地跑它自己的登录轮询（登录请求体已加密，只有它自己能签），
 * 扫码确认后 cookie 照旧落 CookieManager，解析器直接复用。
 */
object P115QrPage {

    const val HOME = "https://115.com/"

    private const val JS_SRC =
        "(function(){var q=document.getElementById('js_login_qrcode_img');" +
            "return q&&q.src?q.src:'';})()"

    /** 整数倍放大，1 份源图变 [SCALE] 份，源图越放大越糊所以只用整数倍最近邻 */
    private const val SCALE = 3

    /**
     * 轮询页面里的二维码，拿到能解的就回调位图；[tries] 次用完仍没有则回调 null。
     * 页面刷新后需要重新调一次（旧码已失效）。
     */
    fun grab(web: WebView, tries: Int = 40, cb: (Bitmap?) -> Unit) {
        val handler = Handler(Looper.getMainLooper())
        var left = tries
        val run = object : Runnable {
            override fun run() {
                left--
                try {
                    web.evaluateJavascript(JS_SRC) { raw ->
                        val bmp = decode(raw?.trim('"')?.replace("\\/", "/").orEmpty())
                        if (bmp != null) {
                            cb(bmp)
                        } else if (left > 0) {
                            handler.postDelayed(this, 700)
                        } else {
                            cb(null)
                        }
                    }
                } catch (_: Throwable) {
                    if (left > 0) handler.postDelayed(this, 700) else cb(null)
                }
            }
        }
        handler.post(run)
    }

    /** data URI → 位图 → 整数倍放大。 */
    private fun decode(src: String): Bitmap? {
        if (!src.startsWith("data:image")) return null
        val b64 = src.substringAfter("base64,", "")
        if (b64.length < 200) return null
        val raw = try {
            Base64.decode(b64, Base64.DEFAULT)
        } catch (_: Throwable) {
            return null
        }
        if (raw.size < 200) return null
        val bmp = BitmapFactory.decodeByteArray(raw, 0, raw.size) ?: return null
        // 源图至少得有这么多像素才是个像样的码，否则是占位图
        if (bmp.width < 100 || bmp.height < 100) {
            bmp.recycle()
            return null
        }
        val w = bmp.width * SCALE
        val h = bmp.height * SCALE
        val big = Bitmap.createScaledBitmap(bmp, w, h, false)
        if (big !== bmp) bmp.recycle()
        return big
    }
}
