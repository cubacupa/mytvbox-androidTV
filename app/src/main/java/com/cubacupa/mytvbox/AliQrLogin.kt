package com.cubacupa.mytvbox

import android.graphics.Bitmap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONObject
import java.net.URLEncoder
import java.util.concurrent.TimeUnit

/**
 * 阿里云盘扫码登录（纯 HTTP，本地画码，不加载登录网页）。
 *
 * generate.do → codeContent + ck + t + XSRF-TOKEN(cookie)
 *   本地 ZXing 画 codeContent
 * query.do（POST，body 带 t/ck/hsiz=ck/_csrf_token，全程带 cookie）轮询：
 *   NEW 未扫 / SCANED 已扫待确认 / CONFIRMED 成功（content.data 即 token 对象）
 * 成功后把 token JSON 写进 WebView 的 localStorage["token"]（域名 aliyundrive.com）。
 *
 * 【关键】hsiz 必须等于 ck，_csrf_token 取自 generate 种下的 XSRF-TOKEN cookie，
 * 否则 query.do 一直返回 EXPIRED。
 */
object AliQrLogin {

    data class Qr(val bitmap: Bitmap?, val data: String)
    data class Session(val ck: String, val t: String, val csrf: String, val cookie: String)

    private const val REFERRER =
        "https://passport.aliyundrive.com/mini_login.htm?lang=zh_cn&appName=aliyun_drive&appEntrance=web_default"
    private const val UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .callTimeout(15, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    /** generate：拿二维码内容与会话参数 */
    suspend fun generate(): Qr = withContext(Dispatchers.IO) {
        try {
            val url = "https://passport.aliyundrive.com/newlogin/qrcode/generate.do?" +
                "appName=aliyun_drive&fromSite=52&appEntrance=web_default&isMobile=false&lang=zh_CN"
            val req = Request.Builder().url(url)
                .header("User-Agent", UA).header("Referer", REFERRER).build()
            client.newCall(req).execute().use { resp ->
                val body = resp.body?.string().orEmpty()
                val data = JSONObject(body).getJSONObject("content").getJSONObject("data")
                val code = data.getString("codeContent")
                val ck = data.getString("ck")
                val t = data.optLong("t", System.currentTimeMillis()).toString()
                val csrf = resp.headers("Set-Cookie")
                    .firstOrNull { it.startsWith("XSRF-TOKEN=") }
                    ?.substringAfter("XSRF-TOKEN=")?.substringBefore(";").orEmpty()
                val cookie = resp.headers("Set-Cookie")
                    .map { it.substringBefore(";") }.joinToString("; ")
                val bmp = QrCode.bitmap(code, 480)
                // 会话参数塞进 Qr.text（用 "|" 分隔），poll 时解析
                if (bmp == null) Qr(null, "二维码生成失败")
                else Qr(bmp, listOf(ck, t, csrf, cookie).joinToString("|"))
            }
        } catch (e: Throwable) {
            Qr(null, "获取二维码失败：${e.message ?: "网络错误"}")
        }
    }

    /** query 轮询；成功返回 token JSON 字符串（写 localStorage），失败返回错误文案 */
    suspend fun poll(sessionText: String): String? = withContext(Dispatchers.IO) {
        val p = sessionText.split("|")
        if (p.size < 4) return@withContext "会话参数错误"
        val ck = p[0]; val t = p[1]; val csrf = p[2]; val cookie = p[3]
        val deadline = System.currentTimeMillis() + 180_000
        while (System.currentTimeMillis() < deadline) {
            delay(2000)
            try {
                val body = buildString {
                    append("t=").append(enc(t))
                    append("&ck=").append(enc(ck))
                    append("&hsiz=").append(enc(ck))   // 关键：hsiz == ck
                    append("&appName=aliyun_drive")
                    append("&appEntrance=web_default")
                    append("&fromSite=52")
                    if (csrf.isNotBlank()) append("&_csrf_token=").append(enc(csrf))
                    append("&_bx-v=2.2.5")
                }
                val url = "https://passport.aliyundrive.com/newlogin/qrcode/query.do?" +
                    "appName=aliyun_drive&fromSite=52"
                val req = Request.Builder().url(url)
                    .header("User-Agent", UA)
                    .header("Referer", REFERRER)
                    .header("Origin", "https://passport.aliyundrive.com")
                    .header("Cookie", cookie)
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .post(body.toRequestBody("application/x-www-form-urlencoded".toMediaType()))
                    .build()
                val resp = client.newCall(req).execute()
                val text = resp.body?.string().orEmpty()
                val o = JSONObject(text)
                val data = o.optJSONObject("content")?.optJSONObject("data") ?: continue
                when (data.optString("qrCodeStatus")) {
                    "EXPIRED", "CANCELED" -> return@withContext "二维码已过期，请刷新"
                    "ERROR" -> return@withContext "登录失败：${data.optString("titleMsg", "请重试")}"
                    "CONFIRMED" -> {
                        // content.data 即要存进 localStorage["token"] 的对象
                        data.remove("user_data")
                        return@withContext data.toString()
                    }
                }
            } catch (_: Throwable) {
            }
        }
        "二维码超时，请刷新重试"
    }
}
