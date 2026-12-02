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

    /** 轮询拿到的那坨 JSON 里可能套了几层，递归找带 access_token 的那一层 */
    private fun dig(o: Any?, depth: Int = 0): JSONObject? {
        if (depth > 4) return null
        when (o) {
            is JSONObject -> {
                // 阿里的字段是驼峰（pds_login_result 里 refreshToken / accessToken），也兼容下划线写法
                if (o.hasAny("access_token", "accessToken", "refresh_token", "refreshToken")) return o
                for (k in o.keys()) {
                    dig(o.opt(k), depth + 1)?.let { return it }
                }
            }
            is org.json.JSONArray -> {
                for (i in 0 until o.length()) dig(o.opt(i), depth + 1)?.let { return it }
            }
            is String -> {
                val t = o.trim()
                if (t.isEmpty() || t.length > 20000) return null
                // 有的是直接 JSON 字符串，有的是 base64 过的 JSON（bizExt 就是这种）
                runCatching { JSONObject(t) }.getOrNull()?.let { j ->
                    dig(j, depth + 1)?.let { return it }
                }
                // 阿里用驼峰 refreshToken/accessToken，不能靠找字面量判断，解出来就得试着当 JSON 读
                val pad = (4 - t.length % 4) % 4
                for (flags in intArrayOf(
                    android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP,
                    android.util.Base64.DEFAULT,
                )) {
                    val dec = runCatching {
                        String(android.util.Base64.decode(t + "=".repeat(pad), flags))
                    }.getOrNull() ?: continue
                    val j = runCatching { JSONObject(dec.trim()) }.getOrNull() ?: continue
                    dig(j, depth + 1)?.let { return it }
                }
            }
        }
        return null
    }

    private fun JSONObject.hasAny(vararg keys: String) =
        keys.any { optString(it).isNotBlank() }

    /** 两种写法都认：驼峰优先（阿里自己的），下划线是 alist 那边常见的 */
    private fun JSONObject.pick(vararg keys: String): String {
        for (k in keys) {
            val v = optString(k)
            if (v.isNotBlank() && v != "null") return v
        }
        return ""
    }

    /** 归一化成一份统一的凭据 JSON；只有 refresh_token 也算拿到了（后面换 access_token） */
    private fun normalizeObj(t: JSONObject): String? {
        val at = t.pick("access_token", "accessToken")
        val rt = t.pick("refresh_token", "refreshToken")
        if (at.isBlank() && rt.isBlank()) return null
        val exp = t.optLong("expires_in", t.optLong("expiresIn", 7200L))
        return JSONObject()
            .put("access_token", at)
            .put("refresh_token", rt)
            .put("expires_in", exp)
            .put("token_type", "Bearer")
            .put("user_id", t.pick("user_id", "userId"))
            .put("default_drive_id", t.pick("default_drive_id", "defaultDriveId"))
            .toString()
    }

    private val RE_ACCESS = Regex("\"access_?[tT]oken\"\\s*:\\s*\"([^\"]{16,})\"")
    private val RE_REFRESH = Regex("\"refresh_?[tT]oken\"\\s*:\\s*\"([^\"]{16,})\"")
    private val RE_EXPIRES = Regex("\"expires_?[iI]n\"\\s*:\\s*(\\d+)")

    /** 文本兜底：字段名不管驼峰还是下划线，直接从原文里抠 */
    private fun normalizeText(s: String): String? {
        var at = RE_ACCESS.find(s)?.groupValues?.get(1).orEmpty()
        var rt = RE_REFRESH.find(s)?.groupValues?.get(1).orEmpty()
        // 也有一部分返回是 query 串（refreshToken=xxx&...），没有引号
        if (at.isBlank()) {
            at = Regex("access_?[tT]oken=([A-Za-z0-9._\\-]{16,})").find(s)?.groupValues?.get(1).orEmpty()
        }
        if (rt.isBlank()) {
            rt = Regex("refresh_?[tT]oken=([A-Za-z0-9._\\-]{16,})").find(s)?.groupValues?.get(1).orEmpty()
        }
        if (at.isBlank() && rt.isBlank()) return null
        val exp = RE_EXPIRES.find(s)?.groupValues?.get(1)?.toLongOrNull() ?: 7200L
        return JSONObject()
            .put("access_token", at)
            .put("refresh_token", rt)
            .put("expires_in", exp)
            .put("token_type", "Bearer")
            .toString()
    }

    /** 只报结构不报值：诊断失败时定位字段名，不会把令牌写进日志 */
    private fun shape(o: Any?, depth: Int = 0): String {
        if (depth > 2) return "…"
        return when (o) {
            is JSONObject -> o.keys().asSequence().joinToString(",", "{", "}") { k ->
                "$k:" + shape(o.opt(k), depth + 1)
            }
            is org.json.JSONArray -> "arr${o.length()}"
            is String -> "str${o.length}"
            is Number -> "num"
            is Boolean -> "bool"
            else -> "null"
        }
    }

    private fun decodeOne(s: String): String? {
        val t = s.trim()
        if (t.length < 8) return null
        val pad = (4 - t.length % 4) % 4
        for (flags in intArrayOf(
            android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP,
            android.util.Base64.DEFAULT,
        )) {
            val dec = runCatching { String(android.util.Base64.decode(t + "=".repeat(pad), flags)) }.getOrNull()
            if (dec != null && dec.contains('{')) return dec
        }
        return null
    }

    /** 把一段文本里像 base64 的片段解开（bizExt 就是这种） */
    private fun decodeRuns(s: String): String {
        val out = StringBuilder()
        for (m in Regex("[A-Za-z0-9+/=_-]{40,}").findAll(s).take(6)) {
            val run = m.value
            val pad = (4 - run.length % 4) % 4
            for (flags in intArrayOf(
                android.util.Base64.URL_SAFE or android.util.Base64.NO_WRAP,
                android.util.Base64.DEFAULT,
            )) {
                val dec = runCatching {
                    String(android.util.Base64.decode(run + "=".repeat(pad), flags))
                }.getOrNull() ?: continue
                if (dec.contains('{')) {
                    out.append(dec).append('\n')
                    break
                }
            }
        }
        return out.toString()
    }

    /** 三级兜底：结构化解析 → 原文正则 → 解开 base64 再正则/解析 */
    private fun extract(body: String): String? {
        runCatching { JSONObject(body) }.getOrNull()?.let { root ->
            dig(root)?.let { normalizeObj(it)?.let { r -> return r } }
        }
        normalizeText(body)?.let { return it }
        var layer = decodeRuns(body)
        repeat(2) {
            if (layer.isBlank()) return null
            normalizeText(layer)?.let { return it }
            runCatching { JSONObject(layer) }.getOrNull()?.let { root ->
                dig(root)?.let { normalizeObj(it)?.let { r -> return r } }
            }
            layer = decodeRuns(layer)
        }
        return null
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
                        // 确认后返回的不是 token 本体，真正的凭据可能藏在 bizExt（base64 JSON）
                        // 或 user_data 里，挖出来归一化成 localStorage 那份格式
                        val norm = extract(text)
                        if (norm == null) {
                            val b = data.optString("bizExt")
                            val bShape = decodeOne(b)?.let { d ->
                                runCatching { shape(JSONObject(d)) }.getOrNull()
                            } ?: "bizExt 解不开"
                            Trace.i("aliqr", "确认成功但没挖到凭据 结构=" +
                                shape(data).take(400) + " | bizExt=" + bShape.take(300))
                            return@withContext "登录成功但没取到凭据，请刷新二维码重试"
                        }
                        Trace.i("aliqr", "已取到阿里凭据 rt=${norm.contains("refresh_token")}")
                        return@withContext norm
                    }
                }
            } catch (_: Throwable) {
            }
        }
        "二维码超时，请刷新重试"
    }
}
