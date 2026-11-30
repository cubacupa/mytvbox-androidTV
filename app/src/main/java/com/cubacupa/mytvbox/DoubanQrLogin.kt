package com.cubacupa.mytvbox

import android.graphics.Bitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.Cookie
import okhttp3.CookieJar
import okhttp3.HttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 豆瓣网页版扫码登录，照 accounts.douban.com 登录页 JS 的协议：
 *  1) POST j/mobile/login/qrlogin_code → code + login_url（同时种 bid）
 *  2) login_url 本地 ZXing 画码（豆瓣图床 img 有防盗链，直接拉会 418）
 *  3) GET j/mobile/login/qrlogin_status?code= 每 3s 轮询 → pending / scan / login / invalid / cancel
 *  4) login 时从 cookie jar 收齐 dbcl2/bid/ck，拼成整段 Cookie 交调用方存进 DoubanStore
 *
 * 登录态落点是 DoubanStore 的 Cookie（OkHttp 手动带 header），不进 WebView CookieManager，
 * 因为豆瓣只用来补海报/评分，跟网盘播放的嗅探 WebView 无关。
 */
object DoubanQrLogin {

    data class Qr(val bitmap: Bitmap?, val code: String, val message: String)

    private const val BASE = "https://accounts.douban.com"
    private const val REFERER = "$BASE/passport/login"
    private const val UA =
        "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"

    /** 内存 cookie jar：generate 拿 bid，poll 带着 bid，login 后收齐 dbcl2 */
    private val jar = object : CookieJar {
        private val map = LinkedHashMap<String, Cookie>()
        override fun saveFromResponse(url: HttpUrl, cookies: List<Cookie>) {
            for (c in cookies) map[c.name] = c
        }
        override fun loadForRequest(url: HttpUrl): List<Cookie> = map.values.toList()
        fun all(): List<Cookie> = map.values.toList()
        fun clear() = map.clear()
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .cookieJar(jar)
        .build()

    private fun headers(b: Request.Builder) = b
        .header("User-Agent", UA)
        .header("Referer", REFERER)
        .header("Origin", BASE)
        .header("Accept", "application/json, text/plain, */*")
        .header("Accept-Language", "zh-CN,zh;q=0.9")

    /** 取 code 并用本地 ZXing 画码 */
    suspend fun generate(): Qr = withContext(Dispatchers.IO) {
        try {
            jar.clear()
            val req = headers(Request.Builder().url("$BASE/j/mobile/login/qrlogin_code"))
                .post(ByteArray(0).toRequestBody())
                .build()
            val body = client.newCall(req).execute().use { it.body?.string().orEmpty() }
            val o = JSONObject(body)
            if (o.optString("status") != "success") {
                return@withContext Qr(null, "", "获取二维码失败：${o.optString("message")}")
            }
            val payload = o.optJSONObject("payload")
            val code = payload?.optString("code").orEmpty()
            val loginUrl = payload?.optString("login_url").orEmpty()
            if (code.isBlank() || loginUrl.isBlank()) {
                return@withContext Qr(null, "", "获取二维码失败：无 code")
            }
            val bmp = QrCode.bitmap(loginUrl, 480)
            if (bmp == null) Qr(null, code, "二维码生成失败") else Qr(bmp, code, "")
        } catch (e: Throwable) {
            Qr(null, "", "获取二维码失败：${e.message ?: "网络错误"}")
        }
    }

    /**
     * 轮询扫码结果。返回 null 表示成功（Cookie 已备好，调用方 [cookieString] 取走存盘）；
     * 返回字符串是状态提示或错误。scan（已扫待确认）继续等到 login。
     */
    suspend fun poll(code: String): String? = withContext(Dispatchers.IO) {
        val enc = URLEncoder.encode(code, "UTF-8")
        var round = 0
        while (round < 100) { // 100 × 3s = 5 分钟
            round++
            delay(3000)
            try {
                val req = headers(Request.Builder().url("$BASE/j/mobile/login/qrlogin_status?code=$enc")).build()
                val body = client.newCall(req).execute().use { it.body?.string().orEmpty() }
                val o = JSONObject(body)
                if (o.optString("status") != "success") continue
                val st = o.optJSONObject("payload")?.optString("login_status").orEmpty()
                when (st) {
                    "pending", "scan" -> continue
                    "login" -> return@withContext null
                    "invalid" -> return@withContext "二维码已失效，请刷新"
                    "cancel" -> return@withContext "已取消，请刷新"
                }
            } catch (_: Throwable) {
            }
        }
        "二维码超时，请刷新重试"
    }

    /** login 成功后把 jar 里的 cookie 拼成整段，供 DoubanStore.saveCookie 使用 */
    fun cookieString(): String {
        val parts = jar.all().map { "${it.name}=${it.value}" }
        return parts.joinToString("; ")
    }
}
