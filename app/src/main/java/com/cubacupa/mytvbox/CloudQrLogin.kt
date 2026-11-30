package com.cubacupa.mytvbox

import android.graphics.Bitmap
import android.webkit.CookieManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONObject
import java.net.URLEncoder
import java.util.Locale
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * 阿里云盘系（夸克 / UC）的扫码登录，照影视仓 CookieLoginDialog.Q() 的纯 HTTP 流程：
 *  1) getTokenForQrcodeLogin  → token
 *  2) token 拼成二维码链接    → 本地 ZXing 画二维码
 *  3) getServiceTicketByQrcodeToken 轮询 → service_ticket
 *  4) account/info?st=...     → 种下 __puus/__pus，收集 cookie
 *  5) 校验接口验证 cookie 有效 → 写入全局 CookieManager
 *
 * 不加载任何网页，不依赖源站点，登录态落到 WebView 进程级 cookie jar。
 */
object CloudQrLogin {

    data class Qr(val bitmap: Bitmap?, val text: String, val requestId: String)

    private data class Cfg(
        val cid: String,
        val uop: String,
        val info: String,
        val verify: String,
        val home: String,
        val qrPrefix: String,
        val biz: String,
    )

    private fun cfg(key: String): Cfg = if (key == "quark") Cfg(
        cid = "532",
        uop = "https://uop.quark.cn",
        info = "https://pan.quark.cn/account/info",
        verify = "https://drive-pc.quark.cn/1/clouddrive/file/sort?pr=ucpro&fr=pc&uc_param_str=&pdir_fid=0&_page=1&_size=1&_fetch_total=0",
        home = "https://pan.quark.cn/",
        qrPrefix = "https://su.quark.cn/4_eMHBJ?",
        biz = "S:custom|OPT:SAREA@0|OPT:IMMERSIVE@1|OPT:BACK_BTN_STYLE@0",
    ) else Cfg(
        cid = "381",
        uop = "https://api.open.uc.cn",
        info = "https://drive.uc.cn/account/info",
        verify = "https://pc-api.uc.cn/1/clouddrive/file/sort?pr=UCBrowser&fr=pc&pdir_fid=0&_page=1&_size=1&_t=" + System.currentTimeMillis(),
        home = "https://drive.uc.cn/",
        qrPrefix = "https://su.uc.cn/1_n0ZCv?",
        biz = "S:custom|C:titlebar_fix",
    )

    private val client = OkHttpClient.Builder()
        .connectTimeout(12, TimeUnit.SECONDS)
        .readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(20, TimeUnit.SECONDS)
        .followRedirects(true)
        .cookieJar(okhttp3.CookieJar.NO_COOKIES) // 手动管理 Set-Cookie，最后写进 WebView
        .build()

    private val UA = "Mozilla/5.0 (Windows NT 10.0; WOW64) AppleWebKit/537.36 " +
        "(KHTML, like Gecko) Chrome/72.0.3626.81 Safari/537.36 SE 2.X MetaSr 1.0"

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    /** 返回本次请求收集到的 Set-Cookie 原始串 */
    private data class Resp(val body: String, val cookies: String)

    private fun get(url: String, referer: String): Resp {
        val req = Request.Builder().url(url)
            .header("User-Agent", UA)
            .header("Referer", referer)
            .header("Accept", "application/json, text/plain, */*")
            .header("Accept-Language", "zh-CN,zh;q=0.9")
            .build()
        val resp = client.newCall(req).execute()
        resp.use {
            val set = it.headers("Set-Cookie")
            // 合并同名 cookie：后面的覆盖前面的
            val map = LinkedHashMap<String, String>()
            for (c in set) {
                val pair = c.substringBefore(";")
                val name = pair.substringBefore("=").trim()
                if (name.isNotEmpty()) map[name] = pair
            }
            val joined = map.values.joinToString("; ")
            return Resp(it.body?.string().orEmpty(), joined)
        }
    }

    private fun status(json: String): Int = try {
        val o = JSONObject(json)
        if (o.has("status") && !o.isNull("status")) o.getInt("status") else -1
    } catch (_: Throwable) { -1 }

    private fun tokenOf(json: String): String = try {
        JSONObject(json).getJSONObject("data").getJSONObject("members").getString("token")
    } catch (_: Throwable) { "" }

    private fun ticketOf(json: String): String = try {
        JSONObject(json).getJSONObject("data").getJSONObject("members").getString("service_ticket")
    } catch (_: Throwable) { "" }

    /**
     * 取 token 并生成二维码。成功返回 Qr(bitmap, text)，失败返回 Qr(null, 错误说明)。
     * 轮询在调用方协程里另起循环，见 [poll]。
     */
    suspend fun generate(key: String): Qr = withContext(Dispatchers.IO) {
        try {
            val c = cfg(key)
            val rid = if (key == "quark") UUID.randomUUID().toString()
                      else System.currentTimeMillis().toString()
            val tokenUrl = "${c.uop}/cas/ajax/getTokenForQrcodeLogin?client_id=${c.cid}" +
                "&v=1.2&request_id=$rid"
            val r = get(tokenUrl, c.home)
            if (status(r.body) != 2000000) {
                return@withContext Qr(null, "获取二维码失败（${status(r.body)}）", "")
            }
            val token = tokenOf(r.body)
            if (token.isBlank()) return@withContext Qr(null, "获取二维码失败：无 token", "")

            val qrText = c.qrPrefix + if (key == "quark") {
                "token=${enc(token)}&client_id=${c.cid}&ssb=weblogin&uc_param_str=&uc_biz_str=${enc(c.biz)}"
            } else {
                "uc_param_str=dsdnfrpfbivesscpgimibtbmnijblauputogpintnwktprchmt" +
                    "&token=${enc(token)}&client_id=${c.cid}&uc_biz_str=${enc(c.biz)}"
            }
            val bmp = QrCode.bitmap(qrText, 480)
            if (bmp == null) Qr(null, "二维码生成失败", "") else Qr(bmp, token, rid)
        } catch (e: Throwable) {
            Qr(null, "获取二维码失败：${e.message ?: "网络错误"}", "")
        }
    }

    /**
     * 轮询扫码结果。成功把 __puus/__pus 写进全局 CookieManager，返回 null；
     * 失败/超时返回错误文案。token 来自 [generate]。
     */
    suspend fun poll(key: String, token: String, rid: String): String? = withContext(Dispatchers.IO) {
        val c = cfg(key)
        val deadline = System.currentTimeMillis() + 180_000
        // 影视仓遇到 50004002/3/4 只是 return null 跳过本轮、继续轮询，
        // 只有最后一轮才报过期。UC 扫码确认后 ticket 接口会短暂返回这些中间态，
        // 一遇到就退出会把「已扫码成功」误判成「二维码过期」。
        var expiredStreak = 0
        while (System.currentTimeMillis() < deadline) {
            delay(2500)
            try {
                var ticketUrl = "${c.uop}/cas/ajax/getServiceTicketByQrcodeToken?client_id=${c.cid}" +
                    "&v=1.2&token=${enc(token)}&request_id=$rid"
                if (key != "quark") ticketUrl += "&__t=${System.currentTimeMillis()}"
                val tr = get(ticketUrl, c.home)
                val st = status(tr.body)
                android.util.Log.d("CloudQrLogin", "$key ticket status=$st body=${tr.body.take(240)}")
                if (st == 50004002 || st == 50004003 || st == 50004004) {
                    expiredStreak++
                    if (expiredStreak >= 12) return@withContext "二维码已过期，请刷新"
                    continue
                }
                expiredStreak = 0
                val ticket = ticketOf(tr.body)
                if (ticket.isBlank()) continue

                // 换 cookie：account/info?st=... 这一步已经吐出 __puus/__pus 就是登录凭证。
                // 影视仓后续校验对 UC 走的是另一条 POST 路径，file/sort 对 UC 不返回 cookie，
                // 不能拿它当成功前提，否则明明拿到凭证也会被 continue 掉、下一轮报过期。
                val ir = get("${c.info}?st=${enc(ticket)}&fr=pc&platform=pc", c.home)
                val cookies = ir.cookies
                android.util.Log.d("CloudQrLogin", "$key info status=${status(ir.body)} cookies=$cookies")
                if (!cookies.contains("__puus") && !cookies.contains("__pus")) continue

                // 校验接口只做辅助：能合并额外 cookie 就合并，失败也不影响已拿到的凭证
                var extra = ""
                try {
                    val vr = get(c.verify, c.home)
                    android.util.Log.d("CloudQrLogin", "$key verify status=${status(vr.body)} cookies=${vr.cookies}")
                    extra = vr.cookies
                } catch (_: Throwable) {
                }
                writeCookies(c.home, cookies + "; " + extra)
                return@withContext null
            } catch (e: Throwable) {
                android.util.Log.d("CloudQrLogin", "$key poll error=${e.message}")
            }
        }
        "二维码超时，请刷新重试"
    }

    /** 把 cookie 字符串按域名写进 WebView 进程级 CookieManager */
    private fun writeCookies(home: String, cookieHeader: String) {
        val cm = CookieManager.getInstance()
        val domain = home.removePrefix("https://").removePrefix("http://").substringBefore("/")
        val baseDomain = domain.split(".").takeLast(2).joinToString(".")
        for (part in cookieHeader.split(";")) {
            val pair = part.trim()
            val name = pair.substringBefore("=").trim()
            if (name.isEmpty() || !pair.contains("=")) continue
            val value = pair.substringAfter("=")
            for (dom in arrayOf(domain, ".$domain", baseDomain, ".$baseDomain")) {
                cm.setCookie(home, "$name=$value; Domain=$dom; Path=/")
            }
        }
        cm.flush()
    }
}
