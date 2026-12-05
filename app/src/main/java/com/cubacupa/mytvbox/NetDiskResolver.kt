package com.cubacupa.mytvbox

import android.content.Context
import android.webkit.CookieManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.UUID
import java.util.concurrent.TimeUnit

/**
 * 网盘分享链 → 在线播放直链。
 *
 * WebView 嗅探对网盘无效：分享页要么唤起原生 App（百度 bdnetdisk://、UC uclink://），
 * 要么媒体直链走鉴权 XHR 而非资源请求。这里照影视仓的做法，直接用已登录 cookie
 * 调网盘官方 API：把分享文件转存到自己的网盘 → 用客户端 UA 拿在线播放直链。
 *
 * 登录态来自设置页扫码后写入的 WebView 进程级 CookieManager，换源不用重登。
 * 转存会在自己网盘的 「TVBoxImport」 文件夹留一份文件（影视仓同理）。
 */
object NetDiskResolver {

    /** 解析结果：url=直链，headers=播放器必须带的鉴权头 */
    data class Result(val url: String, val headers: Map<String, String>)

    /** 上一次解析失败的具体原因（给界面用的短句，如「UC 网盘空间不足」） */
    @Volatile
    var lastError: String = ""
        private set

    /** 已经能直接给用户看的完整句子（比如「分享已失效」），有就用它，不再拼前缀 */
    @Volatile
    var lastTip: String = ""
        private set

    private val client = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(30, TimeUnit.SECONDS)
        .callTimeout(40, TimeUnit.SECONDS)
        .followRedirects(true)
        .build()

    // 客户端 UA 是绕过夸克/UC 大文件 size limit 的关键（浏览器 UA 会报 download file size limit）
    private const val QUARK_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "quark-cloud-drive/2.5.56 Chrome/100.0.4896.160 Electron/18.3.5.12 Safari/537.36 Channel/pckk_other_ch"
    private const val UC_UA =
        "Mozilla/5.0 (Linux; Android 13; PHB110 Build/TP1A.220905.001) AppleWebKit/537.36 " +
            "(KHTML, like Gecko) Version/4.0 Chrome/122.0.0.0 Mobile Safari/537.36 UCBrowser/18.7.0.2911"
    private const val XL_CLIENT_ID = "Xqp0kJBXWhwaTpB6"
    private const val XL_CLIENT_VERSION = "1.92.89"
    private const val XL_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/131.0.0.0 Safari/537.36"
    private const val XL_HOST = "https://api-pan.xunlei.com/drive/v1"
    private val XL_SALTS = listOf(
        "q1FLg", "OECaw0higFYs7qCdOWvMEe", "1UQvF/CWht+RATnmBnyakvJFHL1jaAb8MRYvdVHQLZ",
        "OV+xWBsbnAehPNmDEUnjcVT", "bbuvyCYHdJwBOtJ8Cdeg", "9ROgxnyRfQInpATpkchBTZW",
        "vXA2EpRk8", "oEd", "QCBQwX/", "P5NlYzyVtGjJUI/dIzi+SOL+mf0Wl17",
        "7GRbxu7OmpasI841c66J", "PEVQN9w+A4wRbGoX", "CJ3yz0fu1kqhPDOyL438W", "tD75Q",
    )

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
    private fun json(body: String) = body.toRequestBody("application/json;charset=UTF-8".toMediaType())

    /**
     * 读取全局 cookie。登录 cookie 常种在父域（夸克 .quark.cn / 百度 .baidu.com /
     * UC .uc.cn），按 host 读可能漏，所以把 host 与各级父域的全都合并、去重。
     */
    private fun cookie(host: String): String {
        val cm = try { CookieManager.getInstance() } catch (_: Throwable) { return "" }
        val hosts = LinkedHashSet<String>()
        hosts += host
        var parent = host
        while (parent.contains(".")) {
            parent = parent.substringAfter(".")
            hosts += parent
            hosts += ".$parent"
        }
        val seen = LinkedHashSet<String>()
        for (h in hosts) {
            val raw = try { cm.getCookie("https://$h/").orEmpty() } catch (_: Throwable) { continue }
            for (part in raw.split(";")) {
                val n = part.substringBefore("=").trim()
                if (n.isNotEmpty()) seen.add(part.trim())
            }
        }
        return seen.joinToString("; ")
    }

    /** 分享链属于哪个网盘（用于把「同一部片子的多个网盘链接」当备用源而不是分集） */
    fun diskLabel(url: String): String? {
        val u = url.lowercase()
        return when {
            u.contains("pan.quark.cn/s/") -> "夸克"
            u.contains("drive.uc.cn/s/") -> "UC"
            u.contains("pan.xunlei.com/s/") -> "迅雷"
            u.contains("pan.baidu.com/s/") || u.contains("pan.baidu.com/share/init") ||
                u.contains("pan.baidu.com/wap/init") -> "百度"
            u.contains("aliyundrive.com/s/") || u.contains("alipan.com/s/") -> "阿里云盘"
            Regex("(?:^|//)(?:115cdn\\.com|115\\.com)/s/").containsMatchIn(u) -> "115"
            else -> null
        }
    }

    /** 分享链属于哪个网盘，返回 NetDiskLogin 里的 key（详情页据此判断要不要先登录） */
    fun diskKeyOf(url: String): String? = when (diskLabel(url)) {
        "夸克" -> "quark"
        "UC" -> "uc"
        "百度" -> "baidu"
        "迅雷" -> "xunlei"
        "阿里云盘" -> "ali"
        "115" -> "115"
        else -> null
    }

    /** 哪几家真的能在 App 里播起来（阿里要登录后交给官方转码 HLS） */
    private val PLAYABLE_DISKS = setOf("quark", "uc", "baidu", "115", "ali")

    /**
     * 这条线路是不是「整条都是网盘分享链、而且对应网盘一个都没登录」。
     *
     * 只要还有一条地址能播就不拦：混着直链、或者其中某个网盘已登录（当备用源用），
     * 都直接放行。阿里云盘不在可播列表里，也不参与判断。
     */
    fun needLoginFor(line: PlayLine, logged: (String) -> Boolean): NetDiskLogin.Disk? {
        val urls = EpNames.urls(line)
        if (urls.isEmpty()) return null
        val keys = urls.map { diskKeyOf(it) ?: return null }   // 有非网盘地址 → 不拦
        if (keys.any { it !in PLAYABLE_DISKS }) return null     // 含阿里等播不了的 → 不拦
        if (keys.any { logged(it) }) return null
        return NetDiskLogin.diskOf(keys.first())
    }

    /** 从分享链提取标识。夸克/UC 是 /s/<pwd_id>，百度是 /s/1<surl> 或 share/init?surl= */
    private enum class Disk { QUARK, UC, BAIDU, ALI, P115, XUNLEI, NONE }

    private fun detect(url: String): Pair<Disk, String> {
        val u = url.replace("http://", "https://")
        return when {
            Regex("pan\\.quark\\.cn/s/([^/?#]+)").containsMatchIn(u) ->
                Disk.QUARK to Regex("pan\\.quark\\.cn/s/([^/?#]+)").find(u)!!.groupValues[1]
            Regex("drive\\.uc\\.cn/s/([0-9a-fA-F]+)").containsMatchIn(u) ->
                Disk.UC to Regex("drive\\.uc\\.cn/s/([0-9a-fA-F]+)").find(u)!!.groupValues[1]
            Regex("pan\\.baidu\\.com/(?:share|wap)/init\\?surl=([^&]+)").containsMatchIn(u) ->
                Disk.BAIDU to Regex("pan\\.baidu\\.com/(?:share|wap)/init\\?surl=([^&]+)").find(u)!!.groupValues[1]
            Regex("pan\\.baidu\\.com/s/1([^?]+)").containsMatchIn(u) ->
                Disk.BAIDU to Regex("pan\\.baidu\\.com/s/1([^?]+)").find(u)!!.groupValues[1]
            Regex("pan\\.xunlei\\.com/s/([^/?#]+)").containsMatchIn(u) ->
                Disk.XUNLEI to Regex("pan\\.xunlei\\.com/s/([^/?#]+)").find(u)!!.groupValues[1]
            Regex("(?:alipan|aliyundrive)\\.com/s/([A-Za-z0-9]+)").containsMatchIn(u) ->
                Disk.ALI to Regex("(?:alipan|aliyundrive)\\.com/s/([A-Za-z0-9]+)").find(u)!!.groupValues[1]
            // 115 分享码是 /s/<8~16 位小写字母数字>，提取码在 ?password=
            Regex("(?:115cdn\\.com|115\\.com)/s/([A-Za-z0-9]{6,20})").containsMatchIn(u) ->
                Disk.P115 to Regex("(?:115cdn\\.com|115\\.com)/s/([A-Za-z0-9]{6,20})").find(u)!!.groupValues[1]
            else -> Disk.NONE to ""
        }
    }

    /**
     * 入口：分享链 → 直链。失败返回 null（调用方退回嗅探/报错）。
     *
     * onProgress 会收到「转存到 myTVBox…」「转存中 40%」这类阶段性文案，
     * 只有阿里转存会用到；其余网盘不回调。
     */
    suspend fun resolve(pageUrl: String, onProgress: (String) -> Unit = {}): Result? =
        withContext(Dispatchers.IO) {
            lastError = ""
            lastTip = ""
            val (disk, id) = detect(pageUrl)
            if (disk == Disk.NONE || id.isBlank()) return@withContext null
            Trace.i("netdisk", "resolve ${disk.name} id=$id")
            try {
                when (disk) {
                    Disk.QUARK -> resolveQuark(id, fileIndex(pageUrl), wantedName(pageUrl))
                    Disk.UC -> resolveUc(id, fileIndex(pageUrl), wantedName(pageUrl))
                    Disk.BAIDU -> resolveBaidu(pageUrl)
                    Disk.XUNLEI -> resolveXunlei(pageUrl)
                    Disk.ALI -> resolveAli(id, pageUrl, onProgress)
                    Disk.P115 -> resolve115(id, pageUrl)
                    else -> null
                }
            } catch (e: Throwable) {
                Trace.e("netdisk", "resolve 异常: ${e.message}")
                if (lastError.isBlank()) lastError = "网盘接口异常"
                null
            }
        }

    /**
     * 分享里的视频文件名（按名称排序）。
     *
     * 站点常把一整季只塞一条分享链，集数信息在网盘目录里而不是在 play_url 里。
     * 这里只读目录、不转存，用来把「一条分享」展开成分集。
     * 夸克 / UC 的分享目录匿名（不登录）就能读。
     */
    suspend fun expandShare(pageUrl: String): List<String> = withContext(Dispatchers.IO) {
        val (disk, id) = detect(pageUrl)
        if (id.isBlank()) return@withContext emptyList()
        try {
            when (disk) {
                Disk.QUARK -> quarkVideos(id)
                Disk.UC -> ucVideos(id)
                Disk.P115 -> p115Videos(id, pageUrl)
                Disk.BAIDU -> shareTree(pageUrl).flatMap { n -> n.files.map { it.first } }
                Disk.XUNLEI -> shareTree(pageUrl).flatMap { n -> n.files.map { it.first } }
                Disk.ALI -> shareTree(pageUrl).flatMap { n -> n.files.map { it.first } }
                else -> emptyList()
            }
        } catch (e: Throwable) {
            Trace.i("netdisk", "expand 失败: ${e.message}")
            emptyList()
        }
    }

    /** 展开后的地址带「第几个文件」标记，播放时按它挑文件 */
    fun fileIndex(url: String): Int =
        Regex("#tvbox_fi=(\\d+)").find(url)?.groupValues?.get(1)?.toIntOrNull() ?: 0

    /** 单集封装带的精确文件名，优先按它定位，避免同一分享多文件时落到第一个 */
    fun wantedName(url: String): String =
        Regex("[#&]fn=([^&#]+)").find(url)?.groupValues?.get(1)
            ?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrNull() }.orEmpty()

    private val VID_RE = Regex("\\.(mp4|mkv|iso|m2ts|mts|m3u8|ts|avi|mov|flv|wmv|rmvb|rm|mpg|vob|m4v)$", RegexOption.IGNORE_CASE)

    private fun isVideo(o: JSONObject): Boolean =
        o.optInt("category", -1) == 1 || o.optString("file_name").contains(VID_RE)

    private fun quarkVideos(pwdId: String): List<String> {
        val t = JSONObject(post("$quarkHost/share/sharepage/token?pr=ucpro&fr=pc&uc_param_str=",
            "{\"passcode\":\"\",\"pwd_id\":\"$pwdId\"}", "", QUARK_UA, quarkHome))
        if (t.optInt("status") != 200) {
            Trace.i("netdisk", "夸克目录 token 失败: ${t.optString("message")}")
            return emptyList()
        }
        val stoken = (t.optJSONObject("data") ?: t).optString("stoken").replace(" ", "+")
        val detailUrl = "$quarkHost/share/sharepage/detail?pr=ucpro&fr=pc&uc_param_str=&pwd_id=$pwdId" +
            "&stoken=${enc(stoken)}&pdir_fid=0&force=0&_page=1&_size=100&_fetch_total=1"
        var list = JSONObject(get(detailUrl, "", QUARK_UA, quarkHome))
            .optJSONObject("data")?.optJSONArray("list") ?: JSONArray()
        // 根只有一个文件夹就进去一层，集数都在里面
        if (list.length() == 1 && list.optJSONObject(0)?.optInt("file_type", 0) == 0) {
            val sub = list.optJSONObject(0)!!.optString("fid")
            list = JSONObject(get(detailUrl.replace("pdir_fid=0", "pdir_fid=$sub"), "", QUARK_UA, quarkHome))
                .optJSONObject("data")?.optJSONArray("list") ?: JSONArray()
        }
        val out = ArrayList<String>()
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            if (isVideo(o)) out += o.optString("file_name")
        }
        out.sort()
        Trace.i("netdisk", "夸克分享 $pwdId 里 ${out.size} 个视频：${out.take(3)}…")
        return out
    }

    private fun ucVideos(pwdId: String): List<String> {
        val t = JSONObject(post("$ucHost/share/sharepage/v2/detail?pr=UCBrowser&fr=pc",
            "{\"passcode\":\"\",\"pwd_id\":\"$pwdId\"}", "", UC_UA, ucHome))
        if (t.optInt("status") != 200) {
            Trace.i("netdisk", "UC 目录 token 失败: ${t.optString("message")}")
            return emptyList()
        }
        val stoken = (t.optJSONObject("data")?.optJSONObject("token_info")?.optString("stoken")
            ?: t.optJSONObject("data")?.optString("stoken") ?: "").replace(" ", "+")
        val detailUrl = "$ucHost/share/sharepage/detail?pr=UCBrowser&fr=pc&pwd_id=$pwdId&stoken=${enc(stoken)}" +
            "&pdir_fid=0&force=0&_page=1&_size=100&_fetch_total=1"
        var list = JSONObject(get(detailUrl, "", UC_UA, ucHome))
            .optJSONObject("data")?.optJSONArray("list") ?: JSONArray()
        if (list.length() == 1 && list.optJSONObject(0)?.optInt("file_type", 0) == 0) {
            val sub = list.optJSONObject(0)!!.optString("fid")
            list = JSONObject(get(detailUrl.replace("pdir_fid=0", "pdir_fid=$sub"), "", UC_UA, ucHome))
                .optJSONObject("data")?.optJSONArray("list") ?: JSONArray()
        }
        val out = ArrayList<String>()
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            if (isVideo(o)) out += o.optString("file_name")
        }
        out.sort()
        Trace.i("netdisk", "UC 分享 $pwdId 里 ${out.size} 个视频：${out.take(3)}…")
        return out
    }

    // ---------------- 阿里云盘 ----------------
    private const val ALI_HOST = "https://api.alipan.com"
    private const val ALI_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/131.0.0.0 Safari/537.36"
    private const val ALI_REF = "https://www.alipan.com/"

    /** 分享的上下文：分享 id、提取码、匿名分享令牌（读目录用） */
    private class AliCtx(val shareId: String, val pwd: String, val shareToken: String)

    /** 分享令牌 2 小时有效，留 10 分钟余量；同一个分享反复展开别再申请 */
    private val aliShareTokens = HashMap<String, Pair<String, Long>>()

    private fun aliPost(path: String, body: String, shareToken: String, accessToken: String): String {
        val b = Request.Builder().url("$ALI_HOST$path")
            .header("User-Agent", ALI_UA)
            .header("Referer", ALI_REF)
            .header("Origin", "https://www.alipan.com")
            .post(json(body))
        if (shareToken.isNotBlank()) b.header("x-share-token", shareToken)
        if (accessToken.isNotBlank()) b.header("Authorization", "Bearer $accessToken")
        return client.newCall(b.build()).execute().use { it.body?.string().orEmpty() }
    }

    private fun aliShare(pageUrl: String): AliCtx? {
        val id = Regex("(?:alipan|aliyundrive)\\.com/s/([A-Za-z0-9]+)").find(pageUrl)
            ?.groupValues?.get(1) ?: return null
        val pwd = Regex("[?&]pwd=([A-Za-z0-9]+)").find(pageUrl)?.groupValues?.get(1).orEmpty()
        val tok = aliShareToken(id, pwd) ?: return null
        return AliCtx(id, pwd, tok)
    }

    /** 分享令牌：匿名也能申请（只用于读目录和给取流接口带 x-share-token） */
    private fun aliShareToken(shareId: String, pwd: String): String? {
        val now = System.currentTimeMillis()
        aliShareTokens[shareId]?.let { (t, exp) -> if (exp > now) return t }
        return runCatching {
            val body = JSONObject().put("share_id", shareId).put("share_pwd", pwd).toString()
            val o = JSONObject(aliPost("/v2/share_link/get_share_token", body, "", ""))
            val t = o.optString("share_token")
            if (t.isBlank()) {
                Trace.i("netdisk", "阿里分享令牌失败 ${o.optString("code")} ${o.optString("message")}")
                return@runCatching null
            }
            val ttl = o.optLong("expires_in", 7200L) * 1000 - 600_000
            aliShareTokens[shareId] = t to now + ttl
            t
        }.getOrNull()
    }

    /**
     * 列一层目录；dirId 空串表示分享根目录。
     *
     * 走网页版同一个口子 `adrive/v2/file/list_by_share`：它每条都带 drive_id，
     * 后面取流要拿这个当参数。v3/file/list 也能列，但不保证给 drive_id。
     */
    private fun aliChildren(ctx: AliCtx, dirId: String): List<Entry> {
        val body = JSONObject()
            .put("share_id", ctx.shareId)
            .put("parent_file_id", if (dirId.isBlank()) "root" else dirId)
            .put("limit", 200)
            .put("order_by", "name")
            .put("order_direction", "ASC")
            .toString()
        val raw = aliPost("/adrive/v2/file/list_by_share", body, ctx.shareToken, "")
        val arr = runCatching { JSONObject(raw).optJSONArray("items") }.getOrNull() ?: return emptyList()
        val out = ArrayList<Entry>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("name")
            val id = o.optString("file_id")
            if (name.isBlank() || id.isBlank()) continue
            out += Entry(name, id, o.optString("type") == "folder", o.optString("drive_id"), o.optLong("size"))
        }
        return out
    }

    /** 有没有可用的阿里账号令牌：阿里播放取流必须要它，光有登录标记播不了 */
    fun hasAliToken(): Boolean =
        prefs()?.getString("ali_access_token", "").orEmpty().isNotBlank()

    /**
     * 扫码只给了 refresh_token 的情况：先落盘再用它换 access_token。
     * 换到了返回 true，界面据此决定是否算登录成功。
     */
    fun saveAliRefresh(refresh: String): Boolean {
        if (refresh.isBlank()) return false
        prefs()?.edit()?.putString("ali_refresh_token", refresh)?.apply()
        return aliRefresh(refresh) != null
    }

    fun saveAliToken(access: String, refresh: String, expiresAt: Long) {
        val sec = if (expiresAt > 1_000_000_000_000L) expiresAt / 1000 else expiresAt
        prefs()?.edit()?.apply {
            putString("ali_access_token", access)
            if (refresh.isNotBlank()) putString("ali_refresh_token", refresh)
            putLong("ali_token_exp", sec)
        }?.apply()
    }

    /** 账号令牌：过期就 refresh；都没有返回空串，界面据此提示去登录 */
    private fun aliUserToken(): String {
        val p = prefs() ?: return ""
        val tk = p.getString("ali_access_token", "").orEmpty()
        val exp = p.getLong("ali_token_exp", 0L)
        val now = System.currentTimeMillis() / 1000
        if (tk.isNotBlank() && (exp <= 0L || exp > now + 120)) return tk
        val rt = p.getString("ali_refresh_token", "").orEmpty()
        if (rt.isBlank()) return ""
        return aliRefresh(rt).orEmpty()
    }

    private fun aliRefresh(refreshToken: String): String? {
        val body = JSONObject().put("grant_type", "refresh_token")
            .put("refresh_token", refreshToken).toString()
        for (host in arrayOf(ALI_HOST, "https://auth.alipan.com", "https://auth.aliyundrive.com")) {
            val raw = runCatching {
                val b = Request.Builder().url("$host/v2/account/token")
                    .header("User-Agent", ALI_UA)
                    .header("Referer", ALI_REF)
                    .post(json(body))
                client.newCall(b.build()).execute().use { it.body?.string().orEmpty() }
            }.getOrNull().orEmpty()
            val o = runCatching { JSONObject(raw) }.getOrNull() ?: continue
            val at = o.optString("access_token")
            if (at.isBlank()) continue
            saveAliToken(
                at,
                o.optString("refresh_token").ifBlank { refreshToken },
                System.currentTimeMillis() / 1000 + o.optLong("expires_in", 7200L),
            )
            Trace.i("netdisk", "阿里令牌已续期")
            return at
        }
        Trace.i("netdisk", "阿里令牌续期失败")
        return null
    }

    /**
     * 阿里云盘分享播放。
     *
     * 阿里的 `get_share_link_download_url` 已下线（410）。能出地址的是网页版在用的
     * `adrive/v2/file/get_video_preview_play_info`，见 [aliPlay]。登录不是硬前提
     * （实测匿名也回 u=anonymous 的签名地址），但登录后被风控降档的概率小一些，
     * 所以有令牌就带上。
     *
     * 登录状态下先转存到自己网盘的 myTVBox 再取流：分享文件那个口子只给 2 分钟试看，
     * 转存成自己的文件后同一个口子回的是全长 list。
     */
    private fun resolveAli(shareId: String, pageUrl: String, step: (String) -> Unit): Result? {
        val ctx = aliShare(pageUrl)
        if (ctx == null) {
            lastError = "阿里云盘分享打不开"
            lastTip = "阿里云盘分享已失效，或需要提取码"
            Trace.i("netdisk", "阿里分享令牌取不到 $shareId")
            return null
        }
        // 整季分享按封装好的文件 id 取；单文件分享（正片）就把里面唯一的视频挑出来
        val want = Regex("#tvbox_fid=([0-9A-Za-z]+)").find(pageUrl)?.groupValues?.get(1).orEmpty()
        val file = if (want.isNotBlank()) aliFile(ctx, want) else aliOnlyVideo(ctx)
        if (file == null) {
            lastError = "没找到视频文件"
            lastTip = "这个阿里云盘分享里没有可播的视频"
            return null
        }
        val access = aliUserToken()
        // 转存失败（空间不够 / 分享禁转存）不影响播放，继续走分享直取
        if (access.isNotBlank()) {
            val own = aliCopyToBox(ctx, file, access, step)
            if (own != null) {
                step("读取播放地址…")
                aliPlayOwn(own.first, own.second, access)?.let { return it }
                Trace.i("netdisk", "阿里转存成功但自己网盘取流失败，回退分享直取")
            } else {
                Trace.i("netdisk", "阿里转存跳过：$aliCopyErr")
            }
            // 没转存成就只能走试看，播起来要提前说一句，否则两分钟断掉莫名其妙
            lastTip = "这条线路没转存成，只能试看 2 分钟"
        }
        return aliPlay(ctx, file, access)
    }

    /** 单集定位：分享里按文件 id 反查这一个文件，顺便把它所属的 drive_id 带回来 */
    private fun aliFile(ctx: AliCtx, fileId: String): Entry? {
        val body = JSONObject()
            .put("drive_id", "")
            .put("share_id", ctx.shareId)
            .put("file_id", fileId)
            .put("fields", "*")
            .toString()
        val raw = aliPost("/adrive/v2/file/get_by_share", body, ctx.shareToken, "")
        val o = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val id = o.optString("file_id").ifBlank { fileId }
        return Entry(
            o.optString("name"), id, o.optString("type") == "folder",
            o.optString("drive_id"), o.optLong("size"),
        )
    }

    /**
     * 单文件分享（电影/正片）：返回里面唯一的视频；有多个就返回 null，让界面按集数选。
     * 先看根目录 —— 分享常是「根下一个视频 + 一个广告目录」，先钻目录会误判成多个。
     */
    private fun aliOnlyVideo(ctx: AliCtx): Entry? {
        val top = aliChildren(ctx, "")
        val topVids = top.filter { !it.folder && VID_RE.containsMatchIn(it.name) }
        if (topVids.size == 1) return topVids[0]
        if (topVids.size > 1) return null
        val vids = ArrayList<Entry>()
        fun walk(dir: String, depth: Int) {
            if (depth > 3 || vids.size > 1) return
            for (e in aliChildren(ctx, dir)) {
                if (vids.size > 1) return
                if (e.folder) walk(e.id, depth + 1)
                else if (VID_RE.containsMatchIn(e.name)) vids += e
            }
        }
        top.filter { it.folder }.forEach { walk(it.id, 1) }
        return if (vids.size == 1) vids[0] else null
    }

    /**
     * 阿里取流。
     *
     * 口子是 `adrive/v2/file/get_video_preview_play_info`，参数决定给什么：
     * - 不传 `get_preview_url` → task.url 是 `media.m3u8`，**完整 VOD 列表**（实测 637 段、
     *   时长与文件一致）。这条只对自己网盘里的文件有效，分享文件回空。
     * - 传 `get_preview_url=true` → task.preview_url 是 `ref_task.m3u8`，**试看 2 分钟**。
     *
     * drive_id 必须是文件真实所属盘、template_id 要具体档位（空串只回转码任务不回地址）。
     * 地址带 OSS 签名约 2 小时，每次起播现取，不缓存。
     */
    private fun aliPlay(ctx: AliCtx, file: Entry, access: String): Result? {
        val did = file.driveId.ifBlank { aliFile(ctx, file.id)?.driveId.orEmpty() }
        if (did.isNotBlank()) {
            for (tpl in arrayOf("FHD", "HD", "SD")) {
                aliTaskUrl(file.id, did, tpl, false, access, ctx.shareId, ctx.shareToken)?.let { (u, h) ->
                    Trace.i("netdisk", "阿里取流 ${h}p $tpl 完整")
                    return Result(u, aliHeaders())
                }
            }
        } else {
            Trace.i("netdisk", "阿里取流缺 drive_id file=${file.id.take(12)}")
        }
        // 兜底：老的分享专用口子，个别分享只有它给地址
        val old = JSONObject()
            .put("share_id", ctx.shareId)
            .put("file_id", file.id)
            .put("category", "live_transcoding")
            .put("template_id", "")
            .put("url_expire_sec", 14400)
            .toString()
        val raw = aliPost("/v2/file/get_share_link_video_preview_play_info", old, ctx.shareToken, access)
        runCatching { JSONObject(raw) }.getOrNull()?.let { o ->
            val info = o.optJSONObject("video_preview_play_info") ?: o
            info.optString("master_url").takeIf { it.startsWith("http") }?.let {
                Trace.i("netdisk", "阿里取流 master 兜底 ok")
                return Result(it, aliHeaders())
            }
            val arr = info.optJSONArray("live_transcoding_task_list") ?: JSONArray()
            for (i in 0 until arr.length()) {
                val u = arr.optJSONObject(i)?.optString("url").orEmpty()
                if (u.startsWith("http")) {
                    Trace.i("netdisk", "阿里取流 兜底 ok")
                    return Result(u, aliHeaders())
                }
            }
        }
        // 分享文件取不到完整列表时，宁可先给 2 分钟预览，也别直接报「没有可播地址」
        if (did.isNotBlank()) {
            for (tpl in arrayOf("FHD", "HD", "SD")) {
                aliTaskUrl(file.id, did, tpl, true, access, ctx.shareId, ctx.shareToken)?.let { (u, h) ->
                    Trace.i("netdisk", "阿里取流 ${h}p $tpl 仅试看 2 分钟")
                    return Result(u, aliHeaders())
                }
            }
        }
        if (access.isBlank()) {
            lastError = "阿里云盘未登录"
            lastTip = "阿里云盘要登录后才能播，去设置里扫码登录"
            Trace.i("netdisk", "阿里分享没拿到地址且未登录 ${ctx.shareId}")
        } else {
            lastError = "阿里云盘没有可播地址"
            lastTip = "这条阿里云盘线路暂时没有可播地址"
        }
        return null
    }

    /**
     * 取某一档的地址。preview=true 走试看（2 分钟），false 要完整片源。
     * 返回 (地址, 高度)，取不到返回 null。
     */
    private fun aliTaskUrl(
        fileId: String,
        driveId: String,
        tpl: String,
        preview: Boolean,
        access: String,
        shareId: String = "",
        shareToken: String = "",
    ): Pair<String, Int>? {
        val body = JSONObject()
            .put("drive_id", driveId)
            .put("file_id", fileId)
        // 自己网盘里的文件没有分享，带空 share_id 会被判参数非法
        if (shareId.isNotBlank()) body.put("share_id", shareId)
        body.put("template_id", tpl)
            .put("category", "live_transcoding")
            .put("url_expire_sec", 14400)
        if (preview) body.put("get_preview_url", true)
        val raw = aliPost("/adrive/v2/file/get_video_preview_play_info", body.toString(), shareToken, access)
        val o = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val code = o.optString("code")
        if (code.isNotBlank()) {
            Trace.i("netdisk", "阿里取流 $tpl 试看=$preview 失败 $code")
            return null
        }
        val arr = o.optJSONObject("video_preview_play_info")
            ?.optJSONArray("live_transcoding_task_list") ?: return null
        // 一次请求会把所有档位都列回来，顺序是 SD 在前：直接取第一条就是 540p。
        // 这里按高度挑最高的那档有地址的。
        var best: String? = null
        var bestH = -1
        for (i in 0 until arr.length()) {
            val t = arr.optJSONObject(i) ?: continue
            val u = if (preview) t.optString("preview_url") else t.optString("url")
            if (!u.startsWith("http")) continue
            val h = t.optInt("template_height", 0)
            if (h > bestH) {
                bestH = h
                best = u
            }
        }
        return best?.let { it to bestH }
    }

    /**
     * 自己网盘里的文件取流：不带 share_id，按档位从高到低试。
     * 转存过来的文件走这条，能拿到 media.m3u8 全长列表（分享直取只有 2 分钟）。
     */
    private fun aliPlayOwn(driveId: String, fileId: String, access: String): Result? {
        for (tpl in arrayOf("FHD", "HD", "SD")) {
            aliTaskUrl(fileId, driveId, tpl, false, access)?.let { (u, h) ->
                Trace.i("netdisk", "阿里取流 自己网盘 ${h}p $tpl 完整")
                return Result(u, aliHeaders())
            }
        }
        Trace.i("netdisk", "阿里取流 自己网盘没有地址 file=${fileId.take(12)}")
        return null
    }

    // ---------------- 阿里转存 ----------------

    /** 转存目录名，和个人网盘里其它东西分开 */
    private const val ALI_BOX = "myTVBox"

    private var aliDriveId = ""
    private var aliBoxId = ""

    /** 转存失败的原因，只用于日志和兜底提示 */
    private var aliCopyErr = ""

    /** 自己网盘的 drive_id，取流和转存都要它 */
    private fun aliOwnDriveId(access: String): String {
        if (aliDriveId.isNotBlank()) return aliDriveId
        val raw = aliPost("/v2/user/get", "{}", "", access)
        val o = runCatching { JSONObject(raw) }.getOrNull() ?: return ""
        val id = o.optString("default_drive_id").ifBlank { o.optString("resource_drive_id") }
        if (id.isNotBlank()) aliDriveId = id
        return id
    }

    /** 列自己网盘的一层目录（和分享无关，不需要 share token） */
    private fun aliOwnChildren(driveId: String, parent: String, access: String): List<Entry> {
        val body = JSONObject()
            .put("drive_id", driveId)
            .put("parent_file_id", parent)
            .put("limit", 200)
            .put("order_by", "name")
            .put("order_direction", "ASC")
            .toString()
        val raw = aliPost("/adrive/v2/file/list", body, "", access)
        val arr = runCatching { JSONObject(raw).optJSONArray("items") }.getOrNull() ?: return emptyList()
        val out = ArrayList<Entry>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val name = o.optString("name")
            val id = o.optString("file_id")
            if (name.isBlank() || id.isBlank()) continue
            out += Entry(name, id, o.optString("type") == "folder", driveId, o.optLong("size"))
        }
        return out
    }

    /** myTVBox 目录 id：没有就建一个（重复建会返回同一个，阿里按名字去重） */
    private fun aliBox(driveId: String, access: String): String {
        if (aliBoxId.isNotBlank()) return aliBoxId
        aliOwnChildren(driveId, "root", access)
            .firstOrNull { it.folder && it.name == ALI_BOX }?.let {
                aliBoxId = it.id
                return it.id
            }
        val body = JSONObject()
            .put("drive_id", driveId)
            .put("parent_file_id", "root")
            .put("name", ALI_BOX)
            .put("type", "folder")
            .put("check_name_mode", "refuse")
            .toString()
        val o = runCatching {
            JSONObject(aliPost("/adrive/v2/file/create", body, "", access))
        }.getOrNull()
        val id = o?.optString("file_id").orEmpty()
        if (id.isNotBlank()) aliBoxId = id
        return id
    }

    /**
     * 把分享里的文件转存到自己网盘的 myTVBox，返回 (drive_id, file_id)。
     *
     * 阿里转存多数是秒传：服务端已有同一份数据，`file/copy` 直接回 file_id、耗时几百毫秒，
     * 不产生异步任务，所以「转存」这一步本身很快。只有服务端没有的文件才会回
     * `async_task_id`，那时才需要盯进度。
     */
    private fun aliCopyToBox(
        ctx: AliCtx,
        file: Entry,
        access: String,
        step: (String) -> Unit,
    ): Pair<String, String>? {
        aliCopyErr = ""
        val did = aliOwnDriveId(access)
        if (did.isBlank()) {
            aliCopyErr = "读不到网盘信息"
            return null
        }
        step("准备转存目录…")
        val box = aliBox(did, access)
        if (box.isBlank()) {
            aliCopyErr = "转存目录建不出来"
            return null
        }
        // 已经存过同样大小的文件就复用，别重复占空间
        val boxItems = aliOwnChildren(did, box, access)
        boxItems.firstOrNull { !it.folder && it.name == file.name }?.let {
            Trace.i("netdisk", "阿里转存复用 myTVBox/${it.name.take(24)}")
            return did to it.id
        }
        if (file.size > 0) {
            boxItems.firstOrNull { !it.folder && it.size == file.size }?.let {
                Trace.i("netdisk", "阿里转存复用同尺寸 myTVBox/${it.name.take(24)}")
                return did to it.id
            }
        }
        // 源文件所属盘：单集定位时可能没带回来，补查一次
        val srcDrive = file.driveId.ifBlank { aliFile(ctx, file.id)?.driveId.orEmpty() }
        if (srcDrive.isBlank()) {
            aliCopyErr = "读不到文件所属盘"
            return null
        }
        step("转存到 myTVBox…")
        val body = JSONObject()
            .put("drive_id", srcDrive)
            .put("file_id", file.id)
            .put("share_id", ctx.shareId)
            .put("to_drive_id", did)
            .put("to_parent_file_id", box)
            .put("auto_rename", true)
            .toString()
        val o = runCatching {
            JSONObject(aliPost("/adrive/v2/file/copy", body, ctx.shareToken, access))
        }.getOrNull()
        if (o == null) {
            aliCopyErr = "转存接口无响应"
            return null
        }
        val code = o.optString("code")
        if (code.isNotBlank()) {
            aliCopyErr = o.optString("message").ifBlank { code }
            Trace.i("netdisk", "阿里转存失败 $code ${o.optString("message")}")
            return null
        }
        val fid = o.optString("file_id")
        val task = o.optString("async_task_id")
        if (task.isNotBlank()) {
            // 真复制：等它落地，期间把百分比报给界面
            if (!aliAwaitCopy(task, access, step)) return null
            if (fid.isNotBlank()) return did to fid
            val done = aliOwnChildren(did, box, access).firstOrNull { !it.folder && it.size == file.size }
            if (done == null) {
                aliCopyErr = "转存后找不到文件"
                return null
            }
            return did to done.id
        }
        if (fid.isBlank()) {
            aliCopyErr = "转存没有返回文件"
            return null
        }
        Trace.i("netdisk", "阿里转存秒传完成 ${file.name.take(24)}")
        return did to fid
    }

    /** 盯转存异步任务，最多 3 分钟；进度按 5% 的步长报，别刷屏 */
    private fun aliAwaitCopy(task: String, access: String, step: (String) -> Unit): Boolean {
        val deadline = System.currentTimeMillis() + 180_000
        var shown = -1
        while (System.currentTimeMillis() < deadline) {
            val body = JSONObject().put("async_task_id", task).toString()
            val o = runCatching {
                JSONObject(aliPost("/v2/async_task/get", body, "", access))
            }.getOrNull()
            val st = o?.optString("status").orEmpty()
            val p = o?.optInt("progress", -1) ?: -1
            if (p >= 0 && p / 5 != shown) {
                shown = p / 5
                step("转存中 $p%")
            }
            when (st) {
                "succeed" -> return true
                "failed", "cancelled" -> {
                    aliCopyErr = o?.optString("error_message").orEmpty().ifBlank { "转存中断" }
                    Trace.i("netdisk", "阿里转存任务失败 $st $aliCopyErr")
                    return false
                }
            }
            Thread.sleep(1200)
        }
        aliCopyErr = "转存超时"
        return false
    }

    private fun aliHeaders() = mapOf("User-Agent" to ALI_UA, "Referer" to ALI_REF)


    // ---------------- 115 ----------------
    private const val P115_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"
    private const val P115_REF = "https://115.com/"
    private const val P115_API = "https://webapi.115.com"

    /**
     * 分享里的一个视频文件。
     * - fid：分享内的文件 id，转「下载直链」要用它
     * - uid：分享者 uid，同样给下载直链用
     * - cid：所在目录 id（115 的文件项不带自己的 cid）
     * - pickcode：只有自己网盘里的文件才有，分享里的文件通常为空
     */
    private data class P115File(
        val name: String,
        val pickcode: String,
        val cid: String = "",
        val fid: String = "",
        val uid: String = "",
    )

    private fun p115Pwd(pageUrl: String): String =
        Regex("[?&]password=([A-Za-z0-9]+)").find(pageUrl)?.groupValues?.get(1).orEmpty()

    private fun p115FileOf(o: JSONObject): P115File = P115File(
        name = o.optString("n"),
        pickcode = o.optString("pc").ifBlank { o.optString("pick_code") },
        cid = o.optString("cid"),
        fid = o.optString("fid").ifBlank { o.optString("file_id") },
        uid = o.optString("uid").ifBlank { o.optString("user_id") },
    )

    /** 只看扩展名：目录项没有扩展名，文件项一定有 */
    private fun p115IsFolder(o: JSONObject): Boolean = !o.optString("n").contains(VID_RE)

    /**
     * 115 分享目录 → 视频文件。
     *
     * 全走 share/snap：老的 share/list 接口已经下线（固定回「服务器开小差了」），
     * snap 带 cid 就能列目录，登录后也不会多给 pickcode —— 分享里的文件本来就没有，
     * 所以播放改走 share/downurl 拿直链，见 [p115PlayUrl]。
     */
    /** 分享目录快照；带 cid 就是列某个子目录 */
    private fun p115Snap(
        shareCode: String, cid: String, pwd: String, ck: String, limit: Int,
    ): JSONArray? {
        val pwdQ = if (pwd.isNotBlank()) "&receive_code=$pwd" else ""
        val cidQ = if (cid.isBlank()) "" else "&cid=$cid"
        val url = "$P115_API/share/snap?share_code=$shareCode$cidQ&offset=0&limit=$limit$pwdQ"
        val o = runCatching { JSONObject(get(url, ck, P115_UA, P115_REF)) }.getOrNull()
        if (o == null || !o.optBoolean("state")) {
            lastError = "115 分享打不开：" + o?.optString("error").orEmpty().ifBlank { "参数错误" }
            Trace.i("netdisk", "115 snap 失败 cid=$cid: ${o?.optString("error")}")
            return null
        }
        return o.optJSONObject("data")?.optJSONArray("list")
    }

    /** 分享里一个「装了整季」的目录（版本目录/季目录/CD 目录都算），name 是目录名 */
    data class ShareNode(
        val name: String,
        val id: String,
        val files: List<Pair<String, String>>,
        val disk: String = "",
    )

    /**
     * 目录项：name 显示名，id 定位用（115 cid / 夸克 UC fid），folder 区分目录和文件。
     * driveId 只有阿里用得上：取流接口要「文件所属盘 + 文件 id」两把钥匙，缺一个不给地址。
     */
    private class Entry(
        val name: String,
        val id: String,
        val folder: Boolean,
        val driveId: String = "",
        /** 字节数，阿里转存用它判断「这个文件是不是已经存过了」 */
        val size: Long = 0,
    )

    /**
     * 分享目录树 → 所有「装了整季」的叶子目录，带目录名。
     *
     * 不假设层级（根 → 剧名 → 季 → 版本 → 集 都可能），一路下钻到有 ≥2 个视频的那层。
     * 各家网盘只负责实现「列一层」，遍历和判定在这里统一做 —— 版本拆分才不会只对 115 生效。
     */
    suspend fun shareTree(pageUrl: String): List<ShareNode> = withContext(Dispatchers.IO) {
        runCatching {
            val (disk, id) = detect(pageUrl)
            if (id.isBlank()) return@runCatching emptyList()
            val label = diskLabel(pageUrl).orEmpty()
            val children: (String) -> List<Entry> = when (disk) {
                Disk.P115 -> {
                    val ck = cookie("115.com")
                    val pwd = p115Pwd(pageUrl)
                    val lister: (String) -> List<Entry> = { cid -> p115Children(id, pwd, ck, cid) }
                    lister
                }
                Disk.QUARK -> {
                    val stoken = quarkToken(id) ?: return@runCatching emptyList()
                    val lister: (String) -> List<Entry> = { fid -> quarkChildren(id, stoken, fid) }
                    lister
                }
                Disk.UC -> {
                    val stoken = ucToken(id) ?: return@runCatching emptyList()
                    val lister: (String) -> List<Entry> = { fid -> ucChildren(id, stoken, fid) }
                    lister
                }
                Disk.BAIDU -> {
                    // 百度列目录必须带 BDUSS，未登录时 wxlist 会直接报 -130
                    val ck = cookie("pan.baidu.com")
                    if (!ck.contains("BDUSS")) return@runCatching emptyList()
                    val surl = baiduSurl(pageUrl) ?: return@runCatching emptyList()
                    val pwd = baiduPwd(pageUrl)
                    val lister: (String) -> List<Entry> = { dir -> baiduEntries(surl, pwd, dir, ck) }
                    lister
                }
                Disk.XUNLEI -> {
                    val ctx = xlShare(pageUrl) ?: return@runCatching emptyList()
                    val lister: (String) -> List<Entry> = { fid -> xlEntries(ctx, fid) }
                    lister
                }
                Disk.ALI -> {
                    // 阿里目录匿名可读，和百度/迅雷一样能直接摊成分集
                    val ctx = aliShare(pageUrl) ?: return@runCatching emptyList()
                    val lister: (String) -> List<Entry> = { dir -> aliChildren(ctx, dir) }
                    lister
                }
                else -> return@runCatching emptyList()
            }
            val nodes = walkTree(children, label)
            Trace.i("netdisk", "${label}分享分出 ${nodes.size} 个整季目录：${nodes.map { it.name to it.files.size }}")
            nodes
        }.getOrDefault(emptyList())
    }

    /** 一层层钻到「有 ≥2 个视频」的目录就收手；一个整季都没找到就返回空，调用方按单条展开 */
    private fun walkTree(children: (String) -> List<Entry>, disk: String): List<ShareNode> {
        val out = ArrayList<ShareNode>()
        val seen = HashSet<String>()
        fun walk(dirId: String, name: String, depth: Int) {
            if (depth > 4) return
            val rows = children(dirId)
            val folders = rows.filter { it.folder }
            val vids = rows.filterNot { it.folder }
                .sortedBy { EpNames.episodeNo(it.name) ?: Int.MAX_VALUE }
            if (vids.size >= 2) {
                out += ShareNode(name, dirId, vids.map { it.name to it.id }, disk)
                return
            }
            for (f in folders.take(20)) {
                if (f.id.isBlank() || !seen.add(f.id)) continue
                walk(f.id, f.name, depth + 1)
            }
        }
        walk("", "", 0)
        return out
    }

    private fun p115Children(shareCode: String, pwd: String, ck: String, cid: String): List<Entry> {
        val arr = p115Snap(shareCode, cid, pwd, ck, 200) ?: return emptyList()
        val out = ArrayList<Entry>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val folder = p115IsFolder(o)
            val id = if (folder) o.optString("cid") else o.optString("fid").ifBlank { o.optString("file_id") }
            out += Entry(o.optString("n"), id, folder)
        }
        return out
    }

    private fun quarkChildren(pwdId: String, stoken: String, fid: String): List<Entry> {
        val url = "$quarkHost/share/sharepage/detail?pr=ucpro&fr=pc&uc_param_str=&pwd_id=$pwdId" +
            "&stoken=${enc(stoken)}&pdir_fid=${fid.ifBlank { "0" }}&force=0&_page=1&_size=200&_fetch_total=1"
        val list = runCatching {
            JSONObject(get(url, "", QUARK_UA, quarkHome)).optJSONObject("data")?.optJSONArray("list")
        }.getOrNull() ?: return emptyList()
        val out = ArrayList<Entry>()
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            val folder = o.optInt("file_type", 1) == 0
            out += Entry(o.optString("file_name"), o.optString("fid"), folder)
        }
        return out
    }

    private fun ucChildren(pwdId: String, stoken: String, fid: String): List<Entry> {
        val url = "$ucHost/share/sharepage/detail?pr=UCBrowser&fr=pc&pwd_id=$pwdId&stoken=${enc(stoken)}" +
            "&pdir_fid=${fid.ifBlank { "0" }}&force=0&_page=1&_size=200&_fetch_total=1"
        val list = runCatching {
            JSONObject(get(url, "", UC_UA, ucHome)).optJSONObject("data")?.optJSONArray("list")
        }.getOrNull() ?: return emptyList()
        val out = ArrayList<Entry>()
        for (i in 0 until list.length()) {
            val o = list.optJSONObject(i) ?: continue
            val folder = o.optInt("file_type", 1) == 0
            out += Entry(o.optString("file_name"), o.optString("fid"), folder)
        }
        return out
    }

    /** 夸克分享的 stoken（列目录要带）；拿不到返回 null */
    private fun quarkToken(pwdId: String): String? {
        val t = runCatching {
            JSONObject(post("$quarkHost/share/sharepage/token?pr=ucpro&fr=pc&uc_param_str=",
                "{\"passcode\":\"\",\"pwd_id\":\"$pwdId\"}", "", QUARK_UA, quarkHome))
        }.getOrNull() ?: return null
        if (t.optInt("status") != 200) return null
        return (t.optJSONObject("data") ?: t).optString("stoken").replace(" ", "+")
    }

    private fun ucToken(pwdId: String): String? {
        val t = runCatching {
            JSONObject(post("$ucHost/share/sharepage/v2/detail?pr=UCBrowser&fr=pc",
                "{\"passcode\":\"\",\"pwd_id\":\"$pwdId\"}", "", UC_UA, ucHome))
        }.getOrNull() ?: return null
        if (t.optInt("status") != 200) return null
        return (t.optJSONObject("data")?.optJSONObject("token_info")?.optString("stoken")
            ?: t.optJSONObject("data")?.optString("stoken") ?: "").replace(" ", "+")
    }

    private fun p115Files(shareCode: String, pwd: String, ck: String): List<P115File> {
        val out = ArrayList<P115File>()
        val seen = HashSet<String>()

        /** 返回这一层拿到的视频数。目录可能套好几层（根 → 季 → 版本 → 集），逐层下钻。 */
        fun walk(cid: String, depth: Int): Int {
            if (depth > 4) return 0
            val arr = p115Snap(shareCode, cid, pwd, ck, if (depth == 0) 100 else 200) ?: return 0
            val folders = ArrayList<String>()
            val videos = ArrayList<P115File>()
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (p115IsFolder(o)) {
                    o.optString("cid").takeIf { it.isNotBlank() }?.let { folders += it }
                } else {
                    videos += p115FileOf(o)
                }
            }
            // 同一层里按集号排，别按字符串（S01E10 会排到 S01E2 前面）
            videos.sortBy { EpNames.episodeNo(it.name) ?: Int.MAX_VALUE }
            out += videos
            if (videos.isNotEmpty()) return videos.size
            if (folders.isEmpty()) return 0
            var got = 0
            var tried = 0
            for (f in folders) {
                if (!seen.add(f)) continue
                if (++tried > 20) break
                val n = walk(f, depth + 1)
                got += n
            }
            return got
        }

        walk("", 0)
        // 目录是逐层遍历的，层与层之间也得按集号排：否则根里散放的「第37-40集」
        // 会排到子目录「第01-36集」前面，选集顺序是乱的。认不出集号的比例高就不动（电影/杂项）
        if (out.size > 1 && out.count { EpNames.episodeNo(it.name) != null } * 2 > out.size) {
            out.sortBy { EpNames.episodeNo(it.name) ?: Int.MAX_VALUE }
        }
        Trace.i("netdisk", "115 分享 $shareCode 里 ${out.size} 个视频：${out.take(3).map { it.name }}")
        return out
    }

    /**
     * 115 播放地址。
     *
     * 自己网盘里的文件有 pickcode，直接要云端转码 HLS；分享里的文件没有 pickcode，
     * 用 share/downurl 换一个带签名的文件直链，播放器按普通 mp4 播（服务端支持 Range）。
     */
    private data class P115Play(val url: String, val ua: String)

    /**
     * 115 现在按客户端识别下载请求：网页接口对分享文件一律回「当前版本过低 / 文件大小超出限制」，
     * 只有 app 接口（proapi，请求体加密）才给真直链。取到的直链是按这个 UA 签的，
     * 播放时必须原样带上。
     */
    private val P115_CLIENT_UAS = listOf(
        "Mozilla/5.0 115disk/30.5.1",
        "Mozilla/5.0 (Windows NT 10.0; WOW64) AppleWebKit/537.36 (KHTML, like Gecko) " +
            "Chrome/122.0.0.0 Safari/537.36 115Browser/35.0.2.6",
    )

    /** 在解密后的 JSON 里翻出第一个 http 地址（不同接口字段层级不一样） */
    private fun findHttp(o: JSONObject): String {
        val keys = o.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            when (val v = o.opt(k)) {
                is String -> if (v.startsWith("http")) return v
                is JSONObject -> findHttp(v).takeIf { it.isNotBlank() }?.let { return it }
                is JSONArray -> for (i in 0 until v.length()) {
                    val e = v.opt(i)
                    if (e is JSONObject) {
                        findHttp(e).takeIf { s -> s.isNotBlank() }?.let { return it }
                    }
                }
            }
        }
        return ""
    }

    /** 解析各种 downurl 回执：data 可能是明文对象，也可能是加密串 */
    private fun p115ParseDown(o: JSONObject, tag: String): P115Play? {
        if (!o.optBoolean("state")) {
            val err = o.optString("error").ifBlank { o.optString("msg") }
            Trace.i("netdisk", "115 $tag 失败: $err ${o.optString("errno").ifBlank { o.optString("msg_code") }}")
            if (err.contains("登录")) lastError = "115 登录已失效，在设置里重新登录后再点"
            return null
        }
        val d = o.opt("data")
        var dec: JSONObject? = null
        if (d is JSONObject) dec = d
        if (d is String) {
            val plain = runCatching { P115Crypto.decrypt(d) }
            Trace.i("netdisk", "115 $tag 解密明文: ${plain.getOrNull()?.take(200) ?: plain.exceptionOrNull()?.message}")
            dec = plain.getOrNull()?.let { runCatching { JSONObject(it) }.getOrNull() }
        }
        if (dec == null) { Trace.i("netdisk", "115 $tag 解不开: ${o.toString().take(400)}"); return null }
        val link = findHttp(dec)
        if (link.isBlank()) { Trace.i("netdisk", "115 $tag 没有链接: ${dec.toString().take(160)}"); return null }
        Trace.i("netdisk", "115 $tag 命中：${link.take(70)}")
        return P115Play(link, P115_CLIENT_UAS[0])
    }

    /** 打 proapi 的 app 接口：请求体加密成 data 表单 */
    private fun p115AppDownUrl(
        payload: JSONObject, path: String, ck: String, tag: String,
    ): P115Play? {
        val body = runCatching { P115Crypto.encrypt(payload.toString()) }.getOrNull()
        if (body.isNullOrBlank()) { Trace.i("netdisk", "115 $tag 加密失败"); return null }
        // proapi 是另一套后端，按它自己的子域取 cookie（可能比 115.com 那份更全）
        val useCk = cookie("proapi.115.com").ifBlank { ck }
        val o = runCatching {
            val req = Request.Builder().url("https://proapi.115.com$path")
                .header("User-Agent", P115_CLIENT_UAS[0])
                .header("Cookie", useCk)
                .header("Referer", P115_REF)
                .header("Origin", "https://115.com")
                .header("Accept", "application/json, text/plain, */*")
                .post(("data=" + enc(body)).toRequestBody(
                    "application/x-www-form-urlencoded".toMediaType()))
                .build()
            JSONObject(client.newCall(req).execute().use { it.body?.string().orEmpty() })
        }.getOrNull()
        if (o == null) { Trace.i("netdisk", "115 $tag 无响应"); return null }
        return p115ParseDown(o, tag)
    }

    /** 桌面端明文接口：参数直接带在 URL 上，不用加密体 */
    private fun p115DesktopLink(f: P115File, shareCode: String, pwd: String, ck: String): P115Play? {
        if (f.fid.isBlank()) return null
        val u = StringBuilder("https://proapi.115.com/os_windows/2.0/share/downurl")
            .append("?share_code=").append(enc(shareCode))
            .append("&file_id=").append(enc(f.fid))
            .append("&dl=1")
        if (pwd.isNotBlank()) u.append("&receive_code=").append(enc(pwd))
        val o = runCatching {
            JSONObject(get(u.toString(), ck, P115_CLIENT_UAS[0], P115_REF))
        }.getOrNull()
        if (o == null) { Trace.i("netdisk", "115 桌面接口无响应"); return null }
        return p115ParseDown(o, "桌面接口")
    }

    /** 分享文件直链（不用转存，直接拿下载地址） */
    private fun p115ShareLink(f: P115File, shareCode: String, pwd: String, ck: String): P115Play? {
        if (f.fid.isBlank()) { lastError = "115 文件标识缺失"; return null }
        p115DesktopLink(f, shareCode, pwd, ck)?.let { return it }
        val p = JSONObject()
            .put("share_code", shareCode)
            .put("file_id", f.fid)
            .put("dl", 1)
        if (pwd.isNotBlank()) p.put("receive_code", pwd)
        return p115AppDownUrl(p, "/app/share/downurl", ck, "app分享")
    }

    /** 自己网盘文件的直链（按 pickcode） */
    private fun p115PickLink(pc: String, ck: String): P115Play? {
        val p = JSONObject().put("pickcode", pc)
        val selfId = Regex("UID=([0-9]+)").find(ck)?.groupValues?.get(1).orEmpty()
        if (selfId.isNotBlank()) p.put("user_id", selfId.toIntOrNull() ?: selfId)
        return p115AppDownUrl(p, "/app/chrome/downurl", ck, "app自盘")
    }

    // ---------------- 115 转存再播 ----------------

    /** 转存目标目录名（自己网盘根目录下的一个文件夹，便于识别和清理） */
    private const val P115_IMPORT_DIR = "mytvbox"

    @Volatile
    private var p115ImportCid: String? = null

    /** 取「转存目录」的 cid：有就复用，没有就建一个；建不出来退回根目录（空串） */
    private fun p115ImportDir(ck: String): String {
        p115ImportCid?.let { return it }
        val ua = P115_CLIENT_UAS[0]
        var cid = ""
        // 115 的列目录接口现在只认 POST，GET 直接回 405
        val ls = runCatching {
            JSONObject(postForm("$P115_API/files",
                mapOf("aid" to "1", "cid" to "0", "offset" to "0", "limit" to "1000",
                    "show_dir" to "1", "o" to "user_ptime", "asc" to "0"),
                ck, ua, P115_REF))
        }.getOrNull()
        val arr = ls?.optJSONArray("data")
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                if (o.optString("n") == P115_IMPORT_DIR && o.optInt("fc", -1) == 0) {
                    cid = o.optString("cid"); break
                }
            }
        }
        if (cid.isBlank()) {
            val add = runCatching {
                JSONObject(postForm("$P115_API/files/add",
                    mapOf("pid" to "0", "cname" to P115_IMPORT_DIR), ck, ua, P115_REF))
            }.getOrNull()
            cid = add?.optString("cid").orEmpty()
                .ifBlank { add?.optJSONObject("data")?.optString("cid").orEmpty() }
            Trace.i("netdisk", "115 建转存目录 $P115_IMPORT_DIR -> $cid")
        }
        p115ImportCid = cid
        return cid
    }

    /** 在自己网盘按文件名找同名视频，命中返回 pickcode（有就复用，不重复转存） */
    private fun p115OwnPick(name: String, ck: String): String? {
        if (name.isBlank()) return null
        val o = runCatching {
            JSONObject(get("$P115_API/files/search?aid=1&cid=0&offset=0&limit=20" +
                "&search_value=${enc(name)}", ck, P115_CLIENT_UAS[0], P115_REF))
        }.getOrNull() ?: return null
        val arr = o.optJSONArray("data") ?: return null
        for (i in 0 until arr.length()) {
            val it = arr.optJSONObject(i) ?: continue
            if (it.optString("n") != name) continue
            val pc = it.optString("pc").ifBlank { it.optString("pick_code") }
            if (pc.isNotBlank()) return pc
        }
        return null
    }

    /** 转存这一集到自己网盘；成功 true */
    private fun p115Receive(shareCode: String, pwd: String, fileId: String, ck: String): Boolean {
        val cid = p115ImportDir(ck)
        val form = linkedMapOf("share_code" to shareCode, "file_id" to fileId)
        if (pwd.isNotBlank()) form["receive_code"] = pwd
        if (cid.isNotBlank()) form["cid"] = cid
        val o = runCatching {
            JSONObject(postForm("$P115_API/share/receive", form, ck, P115_CLIENT_UAS[0], P115_REF))
        }.getOrNull()
        if (o == null) { lastError = "115 转存无响应"; return false }
        if (!o.optBoolean("state")) {
            val err = o.optString("error").ifBlank { o.optString("msg") }
            // 已经转过（同名）也算成功，后面按文件名找得到就行
            Trace.i("netdisk", "115 转存回执: $err")
            if (err.contains("已存在") || err.contains("已有")) return true
            lastError = "115 转存失败：" + err.ifBlank { "未知原因" }
            return false
        }
        Trace.i("netdisk", "115 转存成功: ${o.toString().take(160)}")
        return true
    }

    /** 转存是异步落盘，按文件名轮询几次 */
    private fun p115PollOwnPick(name: String, ck: String): String? {
        repeat(4) { i ->
            val pc = p115OwnPick(name, ck)
            if (!pc.isNullOrBlank()) return pc
            if (i < 3) runCatching { Thread.sleep(700L) }
        }
        return null
    }

    /** m3u8 主清单按客户端 UA 出，哪个 UA 能拿到 #EXTM3U 就用哪个；都拿不到返回 null */
    private fun p115M3u8Ua(url: String, ck: String): String? {
        for (ua in P115_CLIENT_UAS + P115_UA) {
            var code = 0
            val head = runCatching {
                val req = Request.Builder().url(url)
                    .header("User-Agent", ua).header("Cookie", ck).header("Referer", P115_REF)
                    .get().build()
                client.newCall(req).execute().use { r ->
                    code = r.code
                    r.body?.string()?.take(200).orEmpty()
                }
            }.getOrDefault("")
            Trace.i("netdisk", "115 m3u8 试 ua=${ua.takeLast(18)} -> $code ${head.take(60)}")
            if (head.contains("#EXTM3U")) return ua
        }
        return null
    }

    /**
     * 用 pickcode 换原始文件直链（老下载接口，给的是带签名的 115 CDN 地址，支持 Range）。
     * 走 app 客户端 UA 才放行，网页 UA 会被判「版本过低」。
     */
    private fun p115DownloadUrl(pc: String, ck: String): P115Play? {
        for (ua in P115_CLIENT_UAS + P115_UA) {
            val o = runCatching {
                JSONObject(get("$P115_API/files/download?pickcode=$pc", ck, ua, P115_REF))
            }.getOrNull() ?: continue
            if (o.optBoolean("state")) {
                val link = o.optString("file_url").ifBlank {
                    o.optJSONObject("data")?.optString("url").orEmpty()
                }
                if (link.isNotBlank()) {
                    Trace.i("netdisk", "115 download 命中 ua=${ua.takeLast(18)}：${link.take(70)}")
                    return P115Play(link, ua)
                }
            }
            Trace.i("netdisk", "115 download 试 ua=${ua.takeLast(18)} -> " +
                o.optString("error").ifBlank { o.toString().take(120) })
        }
        return null
    }

    /** 直链路线走不通时：转存到自己网盘，播自己那份 */
    private fun p115PlayViaSave(
        f: P115File, shareCode: String, pwd: String, ck: String,
    ): P115Play? {
        if (f.fid.isBlank()) { lastError = "115 文件标识缺失"; return null }
        var pc = p115OwnPick(f.name, ck)
        if (!pc.isNullOrBlank()) {
            Trace.i("netdisk", "115 网盘已有副本(${f.name.take(24)})，跳过转存")
        } else {
            if (!p115Receive(shareCode, pwd, f.fid, ck)) return null
            pc = p115PollOwnPick(f.name, ck)
        }
        if (pc.isNullOrBlank()) {
            lastError = "115 转存后没找到文件"
            return null
        }
        // app 接口直链优先（原始文件，画质原样、支持拖动）
        p115PickLink(pc, ck)?.let {
            Trace.i("netdisk", "115 转存播放（app 直链）pc=$pc")
            return it
        }
        p115DownloadUrl(pc, ck)?.let {
            Trace.i("netdisk", "115 转存播放（网页直链）pc=$pc")
            return it
        }
        val m3u8 = "https://115.com/api/video/m3u8/$pc.m3u8"
        val ua = p115M3u8Ua(m3u8, ck)
        if (ua != null) {
            Trace.i("netdisk", "115 转存播放（转码流）pc=$pc")
            return P115Play(m3u8, ua)
        }
        lastError = "115 取不到播放地址"
        return null
    }

    private fun p115Videos(shareCode: String, pageUrl: String): List<String> {
        val ck = cookie("115.com")
        // 未登录也能靠 share/snap 拿到分集名（只是拿不到播放标识），
        // 分集清单先显示对；真去播的时候 resolve115 会拦一次登录
        val files = p115Files(shareCode, p115Pwd(pageUrl), ck)
        return files.map { it.name }
    }

    /**
     * 115 在线播放：拿 pickcode 请求云端转码 HLS 主清单。
     * 直链形如 https://115.com/api/video/m3u8/<pickcode>.m3u8，
     * 必须带登录 cookie + 固定 UA + Referer，否则 403。
     */
    private fun resolve115(shareCode: String, pageUrl: String): Result? {
        val ck = cookie("115.com")
        if (!ck.contains("UID") && !ck.contains("SEID")) {
            lastError = "115 未登录"
            lastTip = "115 网盘未登录，在设置里扫码登录后再点"
            Trace.i("netdisk", "115 未登录")
            return null
        }
        val all = p115Files(shareCode, p115Pwd(pageUrl), ck)
        // 详情页把「超清高码 / 臻彩MAXPLUS」拆成了两条线路，播放只在本目录里找文件
        val wantDir = Regex("#tvbox_dir=([0-9A-Za-z]+)").find(pageUrl)?.groupValues?.get(1).orEmpty()
        val files = if (wantDir.isNotBlank()) all.filter { it.cid == wantDir }.ifEmpty { all } else all
        if (files.isEmpty()) {
            if (lastError.isBlank()) lastError = "分享里没找到视频"
            return null
        }
        // 单集封装会把文件 id 带在 #tvbox_fid= 上，优先按它精确定位；
        // 整季一条分享链则按 #tvbox_fi=<序号> 取。id 对不上时用封装里的文件名兜底，
        // 名称也对不上才退回序号——否则每一集都会落到第一个文件上。
        val wantId = Regex("#tvbox_fid=([0-9A-Za-z]+)").find(pageUrl)?.groupValues?.get(1).orEmpty()
        val wantName = Regex("[#&]fn=([^&#]+)").find(pageUrl)?.groupValues?.get(1)
            ?.let { runCatching { java.net.URLDecoder.decode(it, "UTF-8") }.getOrNull() }.orEmpty()
        val pick = fileIndex(pageUrl)
        val f = (if (wantId.isNotBlank()) files.firstOrNull { it.fid == wantId || it.cid == wantId } else null)
            ?: (if (wantName.isNotBlank()) files.firstOrNull { it.name == wantName } else null)
            ?: files.getOrNull(pick)
            ?: files.firstOrNull() ?: return null
        Trace.i("netdisk", "115 取第 ${pick + 1}/${files.size} 个：${f.name} fid=${f.fid} pc=${f.pickcode.length}字节")
        // app 接口直接取分享文件的下载直链（不占网盘空间）；拿不到再转存播自己那份
        val pwd = p115Pwd(pageUrl)
        val play = p115ShareLink(f, shareCode, pwd, ck)
            ?: p115PlayViaSave(f, shareCode, pwd, ck)?.also {
                lastError = ""
                lastTip = ""
            }
            ?: return null
        val headers = mapOf(
            "User-Agent" to play.ua,
            "Referer" to P115_REF,
            "Cookie" to ck,
        )
        return Result(play.url, headers)
    }

    private fun get(url: String, ck: String, ua: String, referer: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", ua)
            .header("Cookie", ck)
            .header("Referer", referer)
            .header("Accept", "application/json, text/plain, */*")
            .get().build()
        return client.newCall(req).execute().use { it.body?.string().orEmpty() }
    }

    private fun post(url: String, body: String, ck: String, ua: String, referer: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", ua)
            .header("Cookie", ck)
            .header("Referer", referer)
            .header("Accept", "application/json, text/plain, */*")
            .post(json(body)).build()
        return client.newCall(req).execute().use { it.body?.string().orEmpty() }
    }

    /** 表单提交（百度的接口全是 x-www-form-urlencoded） */
    private fun postForm(
        url: String, form: Map<String, String>,
        ck: String, ua: String, referer: String,
    ): String {
        val body = form.entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }
        val req = Request.Builder().url(url)
            .header("User-Agent", ua)
            .header("Cookie", ck)
            .header("Referer", referer)
            .header("Accept", "application/json, text/plain, */*")
            .post(body.toRequestBody("application/x-www-form-urlencoded".toMediaType())).build()
        return client.newCall(req).execute().use { it.body?.string().orEmpty() }
    }

    /**
     * 补全强登录凭证 __puus。
     *
     * 扫码登录拿到的只有 __pus（弱标识），网盘接口能读列表、能转存，但取播放直链时
     * OSS 回调会以「require login [auth miss]」403 拒绝。__puus 由 member 接口下发，
     * 调一次把它并进 cookie 即可（夸克/UC 同一套机制）。
     */
    private fun withPuus(url: String, ck: String, ua: String, referer: String): String {
        val req = Request.Builder().url(url)
            .header("User-Agent", ua)
            .header("Cookie", ck)
            .header("Referer", referer)
            .header("Accept", "application/json, text/plain, */*")
            .get().build()
        return try {
            client.newCall(req).execute().use { resp ->
                for (v in resp.headers("Set-Cookie")) {
                    if (!v.startsWith("__puus=")) continue
                    val puus = v.removePrefix("__puus=").substringBefore(";").trim()
                    if (puus.isBlank()) continue
                    Trace.i("netdisk", "拿到 __puus(${puus.length}字节)")
                    // 原来的 ck 里若已有同名项，替换掉
                    val kept = ck.split(";").map { it.trim() }
                        .filter { it.isNotEmpty() && !it.startsWith("__puus=") }
                    return (kept + "__puus=$puus").joinToString("; ")
                }
                ck
            }
        } catch (_: Throwable) {
            ck
        }
    }

    // ---------------- 夸克 ----------------
    private val quarkHost = "https://drive-pc.quark.cn/1/clouddrive"
    private val quarkHome = "https://pan.quark.cn/"

    private fun resolveQuark(pwdId: String, pick: Int = 0, wantName: String = ""): Result? {
        var ck = cookie("pan.quark.cn")
        if (!ck.contains("__pus") && !ck.contains("__puus")) {
            lastError = "夸克未登录"
            lastTip = "夸克网盘未登录，在设置里扫码登录后再点"
            Trace.i("netdisk", "夸克未登录"); return null
        }
        // 扫码登录只种了 __pus，取直链前必须补齐 __puus
        ck = withPuus("$quarkHost/member?pr=ucpro&fr=pc&uc_param_str=", ck, QUARK_UA, quarkHome)
        // 1) stoken
        val t = JSONObject(post("$quarkHost/share/sharepage/token?pr=ucpro&fr=pc&uc_param_str=",
            "{\"passcode\":\"\",\"pwd_id\":\"$pwdId\"}", ck, QUARK_UA, quarkHome))
        if (t.optInt("status") != 200) {
            val m = t.optString("message")
            // 服务端原话就是「分享地址已失效」，别再套一层，免得读成两段重复的话
            lastError = when {
                m.contains("失效") || m.contains("取消") -> "分享已失效"
                m.isBlank() -> "分享打不开"
                else -> "分享打不开：$m"
            }
            Trace.i("netdisk", "夸克 stoken 失败: $m"); return null
        }
        var stoken = (t.optJSONObject("data") ?: t).optString("stoken").replace(" ", "+")
        fun detailUrl(pdir: String) =
            "$quarkHost/share/sharepage/detail?pr=ucpro&fr=pc&uc_param_str=&pwd_id=$pwdId" +
                "&stoken=${enc(stoken)}&pdir_fid=$pdir&force=0&_page=1&_size=100" +
                "&_fetch_banner=1&_fetch_share=1&_fetch_total=1&_sort=file_type%3Aasc%2Cupdated_at%3Adesc"
        // 2) 分享详情（根）
        var pdir = "0"
        var detail = JSONObject(get(detailUrl(pdir), ck, QUARK_UA, quarkHome))
        // 3) 若根是单个文件夹，进去一层拿真正的视频
        var list = (detail.optJSONObject("data")?.optJSONArray("list")) ?: JSONArray()
        if (list.length() == 1 && list.optJSONObject(0)?.optInt("file_type", 0) == 0) {
            pdir = list.optJSONObject(0)!!.optString("fid")
            detail = JSONObject(get(detailUrl(pdir), ck, QUARK_UA, quarkHome))
            list = detail.optJSONObject("data")?.optJSONArray("list") ?: JSONArray()
        }
        // 视频按文件名排序，与 expandShare 展开分集时的顺序保持一致，按 pick 取那一集
        val vids = ArrayList<JSONObject>()
        for (i in 0 until list.length()) {
            val it = list.optJSONObject(i) ?: continue
            if (isVideo(it)) vids += it
        }
        vids.sortBy { it.optString("file_name") }
        // 单集封装带精确文件名时按名字定位；同一分享挂多个画质文件，按序号会全落到第一个
        val byName = if (wantName.isNotBlank()) vids.firstOrNull { it.optString("file_name") == wantName } else null
        if (wantName.isNotBlank() && byName == null)
            Trace.i("netdisk", "夸克分享里没有 ${wantName.take(50)}，退回第 ${pick + 1} 个")
        val picked = byName ?: vids.getOrNull(pick) ?: vids.firstOrNull()
        if (picked == null) { lastError = "分享里没找到视频"; Trace.i("netdisk", "夸克分享里没找到视频"); return null }
        val fileFid = picked.optString("fid")
        val fileToken = picked.optString("share_fid_token")
        val videoName = picked.optString("file_name")
        Trace.i("netdisk", "夸克取第 ${pick + 1}/${vids.size} 个：$videoName")
        // 4) 找/建导入文件夹
        val toFid = quarkImportFid(ck)
        // 已经转存过就直接复用，别每次都往网盘塞一份 7GB
        var existed = findExistingFid(quarkHost, "ucpro", toFid, videoName, ck, QUARK_UA, quarkHome)
        if (existed == null) {
            // 导入目录没有就在整个网盘搜（可能被转到过别的目录）
            existed = searchFile(quarkHost, "ucpro", videoName, ck, QUARK_UA, quarkHome)
        }
        if (existed != null) {
            Trace.i("netdisk", "夸克已有副本($videoName)，跳过转存")
            remember("quark", videoName)
            return quarkPlay(existed, videoName, ck)
        }
        // 要转存了：先把旧片冲掉（不然空间不够，尤其 UC 只有 10GB）
        recycleOld("quark", quarkHost, "ucpro", toFid, videoName, ck, QUARK_UA, quarkHome)
        // 5) 转存（用详情里的 fid/token，注意 share_fid_token 是一次性的，重新取一次详情）
        // 只转存这一集：整季动辄三十几 G，全拉进网盘直接爆空间
        val fresh = JSONObject(get(detailUrl(pdir), ck, QUARK_UA, quarkHome))
        val freshList = fresh.optJSONObject("data")?.optJSONArray("list") ?: list
        var freshFid = ""; var freshTok = ""
        for (i in 0 until freshList.length()) {
            val it = freshList.optJSONObject(i) ?: continue
            if (it.optString("file_name") == videoName) {
                freshFid = it.optString("fid"); freshTok = it.optString("share_fid_token"); break
            }
        }
        if (freshFid.isBlank()) { freshFid = fileFid; freshTok = fileToken }
        val saveBody = JSONObject()
            .put("fid_list", JSONArray(listOf(freshFid)))
            .put("fid_token_list", JSONArray(listOf(freshTok)))
            .put("to_pdir_fid", toFid)
            .put("pwd_id", pwdId)
            .put("stoken", stoken)
            .put("pdir_fid", pdir)
            .put("scene", "link").toString()
        val save = JSONObject(post("$quarkHost/share/sharepage/save?pr=ucpro&fr=pc&uc_param_str=&entry=update_share",
            saveBody, ck, QUARK_UA, quarkHome))
        if (save.optInt("status") != 200) {
            lastError = "夸克转存失败：" + save.optString("message")
            Trace.i("netdisk", "夸克转存失败: ${save.optString("message")}"); return null
        }
        // 外层恒 200，真结果在 task_resp（空间不足/超限时这里是 status=400）
        val qTaskResp = save.optJSONObject("data")?.optJSONObject("task_resp")
        if (qTaskResp != null && qTaskResp.optInt("status") != 200) {
            val msg = qTaskResp.optString("message")
            val sa = qTaskResp.optJSONObject("data")?.optJSONObject("save_as")
            lastError = if (msg.contains("capacity", true)) {
                "夸克网盘空间不足" + gbNote(sa?.optLong("remain_capacity", -1L) ?: -1L,
                    sa?.optLong("min_save_file_size", -1L) ?: -1L)
            } else "夸克转存失败：" + msg.ifBlank { "未知错误" }
            Trace.i("netdisk", "夸克转存被拒: $msg")
            return null
        }
        // 6) 查任务拿新 fid
        val taskId = save.optJSONObject("data")?.optString("task_id").orEmpty()
        var newFid = quarkTaskFids(taskId, ck).orEmpty().firstOrNull().orEmpty()
        // 7) task 没给就列导入目录按内容找（转存的可能是文件夹）
        if (newFid.isBlank()) {
            Trace.i("netdisk", "夸克 task 未给 fid，改为列目录查找")
            newFid = firstVideoFidRetry(quarkHost, "ucpro", toFid, ck, QUARK_UA, quarkHome).orEmpty()
        }
        // 转存的是文件夹时，savedFids 是文件夹 fid，需要进去列一层
        val sortUrl = "$quarkHost/file/sort?pr=ucpro&fr=pc&uc_param_str=&pdir_fid=$newFid&_page=1&_size=100&_fetch_total=1"
        val newly = JSONObject(get(sortUrl, ck, QUARK_UA, quarkHome))
        val newList = newly.optJSONObject("data")?.optJSONArray("list")
        var gotVideo = false
        if (newList != null && newList.length() > 0) {
            for (i in 0 until newList.length()) {
                val it = newList.optJSONObject(i) ?: continue
                if (it.optInt("category", -1) == 1 || it.optString("file_name").contains(Regex("\\.(mp4|mkv|m3u8|ts)$", RegexOption.IGNORE_CASE))) {
                    newFid = it.optString("fid"); gotVideo = true; break
                }
            }
        }
        // 转存还没落盘（异步）时列表是空的，等一下再按内容找一次
        if (!gotVideo) {
            newFid = firstVideoFidRetry(quarkHost, "ucpro", newFid.ifBlank { toFid }, ck, QUARK_UA, quarkHome)
                .orEmpty().ifBlank { newFid }
        }
        if (newFid.isBlank()) { lastError = "转存后找不到文件"; Trace.i("netdisk", "夸克转存后找不到文件"); return null }
        remember("quark", videoName)
        return quarkPlay(newFid, videoName, ck)
    }

    /**
     * 首选：转码播放地址（file/v2/play）。
     *
     * 原文件下载链（file/download）会被夸克限速：实测每条链先给几十 MB 全速，
     * 之后掉到 ~100KB/s，4K 片源播十秒就断流。网页播放器走的是转码流
     * （video-play-*.drive.quark.cn，h264，按档位限速 4k≈629KB/s），
     * 实测手机端能稳定 2.5MB/s，这才是能播的那条路。
     */
    private fun quarkPlay(fid: String, name: String, ck: String): Result? {
        val body = JSONObject()
            .put("fid", fid)
            .put("resolutions", PLAY_RESOLUTIONS)
            .put("supports", "fmp4,m3u8").toString()
        val r = try {
            JSONObject(post("$quarkHost/file/v2/play?pr=ucpro&fr=pc&uc_param_str=", body, ck, QUARK_UA, quarkHome))
        } catch (_: Throwable) { null }
        val url = playUrlOf(r?.optJSONObject("data")?.optJSONArray("video_list"))
        if (url.isNotBlank()) {
            Trace.i("netdisk", "夸克转码地址 OK ($name)")
            return Result(url, mapOf("User-Agent" to QUARK_UA, "Cookie" to ck, "Referer" to quarkHome))
        }
        Trace.i("netdisk", "夸克转码地址没拿到，退回原文件直链")
        return quarkDownload(fid, name, ck)
    }

    /** 清晰度优先级：4k → 2k → super → high → normal → low */
    private const val PLAY_RESOLUTIONS = "4k,2k,super,high,normal,low"

    /** 从 video_list 里挑一档可播的转码地址（url 在 video_info.url，不在外层） */
    private fun playUrlOf(list: JSONArray?): String {
        if (list == null || list.length() == 0) return ""
        val order = PLAY_RESOLUTIONS.split(",")
        for (want in order) {
            for (i in 0 until list.length()) {
                val it = list.optJSONObject(i) ?: continue
                if (!it.optString("resolution").equals(want, true)) continue
                if (!it.optBoolean("accessable", true)) continue
                val st = it.optString("trans_status")
                if (st.isNotEmpty() && st != "success" && st != "raw") continue
                val u = it.optJSONObject("video_info")?.optString("url").orEmpty()
                if (u.startsWith("http")) return u
            }
        }
        // 档位对不上兜底：任何带地址的一档
        for (i in 0 until list.length()) {
            val u = list.optJSONObject(i)?.optJSONObject("video_info")?.optString("url").orEmpty()
            if (u.startsWith("http")) return u
        }
        return ""
    }

    /** 用客户端 UA 拿直链（浏览器 UA 会被 size limit 挡） */
    private fun quarkDownload(fid: String, name: String, ck: String): Result? {
        val dl = JSONObject(post("$quarkHost/file/download?pr=ucpro&fr=pc",
            "{\"fids\":[\"$fid\"]}", ck, QUARK_UA, quarkHome))
        val urls = dl.optJSONArray("data")
        val url = if (urls != null && urls.length() > 0) urls.optJSONObject(0)?.optString("download_url").orEmpty()
                  else (dl.optJSONObject("data")?.optJSONArray("download_urls")?.optJSONObject(0)?.optString("download_url")).orEmpty()
        if (url.isBlank()) { Trace.i("netdisk", "夸克拿直链失败: ${dl.optString("message")}"); return null }
        Trace.i("netdisk", "夸克直链 OK ($name)")
        return Result(url, mapOf(
            "User-Agent" to QUARK_UA,
            "Cookie" to ck,
            "Referer" to quarkHome,
        ))
    }

    /**
     * 导入目录里是否已有这条片子的副本，有就返回视频文件的 fid。
     *
     * 转存进来的是分享根目录（一个文件夹），里面的文件名不变，而文件夹名会被网盘
     * 改成「xxx(1)(2)(3)」，所以不能按文件夹名比对——直接进每个子文件夹找同名视频，
     * 找不到再看导入目录顶层的文件。之前只比顶层文件名，于是每点一次就多转存一份。
     */
    private fun findExistingFid(
        host: String, pr: String, dirFid: String, videoName: String,
        ck: String, ua: String, referer: String,
    ): String? {
        if (videoName.isBlank() || dirFid.isBlank()) return null
        val list = sortList(host, pr, dirFid, ck, ua, referer) ?: return null
        for (i in 0 until list.length()) {
            val it = list.optJSONObject(i) ?: continue
            if (it.optInt("file_type", 0) == 0) continue
            if (it.optString("file_name").equals(videoName, true)) return it.optString("fid")
        }
        for (i in 0 until list.length()) {
            val it = list.optJSONObject(i) ?: continue
            if (it.optInt("file_type", 0) != 0) continue
            val sub = sortList(host, pr, it.optString("fid"), ck, ua, referer) ?: continue
            for (j in 0 until sub.length()) {
                val s = sub.optJSONObject(j) ?: continue
                if (s.optInt("file_type", 0) == 0) continue
                if (s.optString("file_name").equals(videoName, true)) return s.optString("fid")
            }
        }
        return null
    }

    /** 列目录（夸克/UC 同一个 file/sort 接口） */
    private fun sortList(
        host: String, pr: String, dirFid: String,
        ck: String, ua: String, referer: String,
    ): JSONArray? = try {
        val url = "$host/file/sort?pr=$pr&fr=pc&pdir_fid=$dirFid&_page=1&_size=200&_fetch_total=1"
        JSONObject(get(url, ck, ua, referer)).optJSONObject("data")?.optJSONArray("list")
    } catch (_: Throwable) {
        null
    }

    private fun quarkImportFid(ck: String): String {
        val root = JSONObject(get("$quarkHost/file/sort?pr=ucpro&fr=pc&uc_param_str=&pdir_fid=0&_page=1&_size=100&_fetch_total=1",
            ck, QUARK_UA, quarkHome))
        val list = root.optJSONObject("data")?.optJSONArray("list") ?: JSONArray()
        for (i in 0 until list.length()) {
            val it = list.optJSONObject(i) ?: continue
            if (it.optString("file_name") == "TVBoxImport") return it.optString("fid")
        }
        // 建文件夹
        val body = "{\"pdir_fid\":\"0\",\"file_name\":\"TVBoxImport\",\"file_type\":0}"
        val r = JSONObject(post("$quarkHost/file?pr=ucpro&fr=pc&uc_param_str=", body, ck, QUARK_UA, quarkHome))
        return (r.optJSONObject("data")?.optString("fid") ?: "").ifBlank { "0" }
    }

    // ---------------- 转存副本的记录与清理（夸克/UC 通用） ----------------

    private var appCtx: Context? = null

    fun bind(c: Context) { appCtx = c.applicationContext }

    private fun prefs() = appCtx?.getSharedPreferences("netdisk_import", Context.MODE_PRIVATE)

    private fun remembered(disk: String): List<String> =
        prefs()?.getString(disk, "").orEmpty().split('\n').map { it.trim() }.filter { it.isNotEmpty() }

    private fun remember(disk: String, name: String) {
        if (name.isBlank()) return
        val p = prefs() ?: return
        val set = LinkedHashSet(remembered(disk))
        set.remove(name); set.add(name)
        // 只留最近 12 个，避免记录无限长
        p.edit().putString(disk, set.toList().takeLast(12).joinToString("\n")).apply()
    }

    private fun forget(disk: String, name: String) {
        val p = prefs() ?: return
        val set = LinkedHashSet(remembered(disk))
        if (set.remove(name)) p.edit().putString(disk, set.joinToString("\n")).apply()
    }

    /** 整个网盘按文件名搜视频（导出全盘搜索，命中就能复用，不必再转存） */
    private fun searchFile(
        host: String, pr: String, name: String,
        ck: String, ua: String, referer: String,
    ): String? {
        if (name.isBlank()) return null
        val base = name.substringBeforeLast('.')
        // 全名常带分辨率/编码，搜索接口按词匹配更稳，从短到长试几组
        val keys = LinkedHashSet<String>()
        keys += base.split('.').take(2).joinToString(".")
        keys += base.take(12)
        keys += base.take(30)
        for (k in keys) {
            if (k.isBlank()) continue
            val list = try {
                JSONObject(get("$host/file/search?pr=$pr&fr=pc&q=${enc(k)}&_page=1&_size=50", ck, ua, referer))
                    .optJSONObject("data")?.optJSONArray("list")
            } catch (_: Throwable) { null }
            if (list == null) continue
            for (i in 0 until list.length()) {
                val it = list.optJSONObject(i) ?: continue
                if (it.optString("file_name") == name && it.optInt("file_type", 1) != 0) {
                    Trace.i("netdisk", "全盘搜索命中($name, q=$k)")
                    return it.optString("fid")
                }
            }
        }
        return null
    }

    /**
     * 删除若干文件并立刻从回收站彻底删除。
     * 只删进回收站是不释放容量的（回收站也占空间），必须再 remove 一次。
     */
    private fun purgeFids(
        host: String, pr: String, fids: List<String>,
        ck: String, ua: String, referer: String,
    ): Boolean {
        if (fids.isEmpty()) return true
        val arr = JSONArray(fids)
        val del = JSONObject().put("filelist", arr).put("action_type", 2).toString()
        val delResp = try {
            JSONObject(post("$host/file/delete?pr=$pr&fr=pc&uc_param_str=", del, ck, ua, referer))
        } catch (e: Throwable) { null }
        if (delResp == null || delResp.optInt("status") != 200) {
            Trace.i("netdisk", "清理失败: ${delResp?.optString("message")}")
            return false
        }
        val rm = JSONObject().put("fids", arr).put("select_mode", 1).toString()
        try {
            post("$host/file/recycle/remove?pr=$pr&fr=pc&uc_param_str=", rm, ck, ua, referer)
        } catch (_: Throwable) { }
        Trace.i("netdisk", "已清理 ${fids.size} 个旧副本")
        return true
    }

    /**
     * 冲掉旧片：导入目录里的旧副本 + 以前转存过的片子（可能落在别的目录）。
     * 只动本 App 自己转存的文件，用户自己的文件不碰。
     */
    private fun recycleOld(
        diskKey: String, host: String, pr: String, dirFid: String, keep: String,
        ck: String, ua: String, referer: String,
    ) {
        val victims = ArrayList<String>()
        if (dirFid.isNotBlank() && dirFid != "0") {
            val list = sortList(host, pr, dirFid, ck, ua, referer)
            if (list != null) {
                for (i in 0 until list.length()) {
                    val it = list.optJSONObject(i) ?: continue
                    val n = it.optString("file_name")
                    if (n == keep) continue
                    victims += it.optString("fid")
                }
            }
        }
        val olds = remembered(diskKey).filter { it != keep }
        for (old in olds) {
            val fid = searchFile(host, pr, old, ck, ua, referer) ?: run { forget(diskKey, old); null }
            if (fid != null && !victims.contains(fid)) victims += fid
        }
        if (victims.isEmpty()) return
        if (purgeFids(host, pr, victims, ck, ua, referer)) {
            // 删完把记录也清掉（keep 若被误删会在下次转存后重新记）
            olds.forEach { forget(diskKey, it) }
            // 等回收站刷新，容量释放有延迟
            Thread.sleep(600)
        }
    }

    private fun quarkTaskFids(taskId: String, ck: String): List<String>? {
        if (taskId.isBlank()) return null
        for (i in 0 until 20) {
            val r = JSONObject(get("$quarkHost/task?pr=ucpro&fr=pc&task_id=$taskId", ck, QUARK_UA, quarkHome))
            val fids = r.optJSONObject("data")?.optJSONObject("save_as")?.optJSONArray("save_as_top_fids")
            if (fids != null && fids.length() > 0) return (0 until fids.length()).map { fids.optString(it) }
            Thread.sleep(500)
        }
        return null
    }

    // ---------------- UC（与夸克同构，域名/参数不同）----------------
    private val ucHost = "https://pc-api.uc.cn/1/clouddrive"
    private val ucHome = "https://drive.uc.cn/"

    private fun resolveUc(pwdId: String, pick: Int = 0, wantName: String = ""): Result? {
        var ck = cookie("drive.uc.cn")
        if (!ck.contains("__pus") && !ck.contains("__puus")) {
            lastError = "UC 未登录"
            lastTip = "UC 网盘未登录，在设置里扫码登录后再点"
            Trace.i("netdisk", "UC 未登录"); return null
        }
        // UC 扫码登录只返回 __pus，__puus 要单独向 member 接口要，否则取直链 403
        ck = withPuus("$ucHost/member?pr=UCBrowser&fr=pc", ck, UC_UA, ucHome)
        val t = JSONObject(post("$ucHost/share/sharepage/v2/detail?pr=UCBrowser&fr=pc",
            "{\"passcode\":\"\",\"pwd_id\":\"$pwdId\"}", ck, UC_UA, ucHome))
        if (t.optInt("status") != 200) { Trace.i("netdisk", "UC stoken 失败: ${t.optString("message")}"); return null }
        var stoken = (t.optJSONObject("data")?.optJSONObject("token_info")?.optString("stoken")
            ?: t.optJSONObject("data")?.optString("stoken") ?: "").replace(" ", "+")
        fun detailUrl(pdir: String) =
            "$ucHost/share/sharepage/detail?pr=UCBrowser&fr=pc&pwd_id=$pwdId&stoken=${enc(stoken)}" +
                "&pdir_fid=$pdir&force=0&_page=1&_size=100&_fetch_banner=1&_fetch_share=1&_fetch_total=1" +
                "&_sort=file_type%3Aasc%2Cupdated_at%3Adesc"
        var pdir = "0"
        var detail = JSONObject(get(detailUrl(pdir), ck, UC_UA, ucHome))
        var list = detail.optJSONObject("data")?.optJSONArray("list") ?: JSONArray()
        if (list.length() == 1 && list.optJSONObject(0)?.optInt("file_type", 0) == 0) {
            pdir = list.optJSONObject(0)!!.optString("fid")
            detail = JSONObject(get(detailUrl(pdir), ck, UC_UA, ucHome))
            list = detail.optJSONObject("data")?.optJSONArray("list") ?: JSONArray()
        }
        // 与 expandShare 同序：按文件名排序后取第 pick 个
        val vids = ArrayList<JSONObject>()
        for (i in 0 until list.length()) {
            val it = list.optJSONObject(i) ?: continue
            if (isVideo(it)) vids += it
        }
        vids.sortBy { it.optString("file_name") }
        val byName = if (wantName.isNotBlank()) vids.firstOrNull { it.optString("file_name") == wantName } else null
        if (wantName.isNotBlank() && byName == null)
            Trace.i("netdisk", "UC 分享里没有 ${wantName.take(50)}，退回第 ${pick + 1} 个")
        val picked = byName ?: vids.getOrNull(pick) ?: vids.firstOrNull()
        if (picked == null) { lastError = "UC 分享里没找到视频"; Trace.i("netdisk", "UC 分享里没找到视频"); return null }
        val videoName = picked.optString("file_name")
        val fileFid = picked.optString("fid")
        Trace.i("netdisk", "UC 取第 ${pick + 1}/${vids.size} 个：$videoName")
        val toFid = ucImportFid(ck)
        // 已有同名副本就直接复用，避免重复占网盘空间
        var existed = findExistingFid(ucHost, "UCBrowser", toFid, videoName, ck, UC_UA, ucHome)
        if (existed == null) {
            // 导入目录没有就在整个网盘里搜：UC 免费号只有 10GB，副本常在别的目录里
            existed = searchFile(ucHost, "UCBrowser", videoName, ck, UC_UA, ucHome)
        }
        if (existed != null) {
            Trace.i("netdisk", "UC 已有副本($videoName)，跳过转存")
            remember("uc", videoName)
            return ucPlay(existed, videoName, ck)
        }
        // 要转存了：先把旧片冲掉（UC 免费号 10GB，不清就装不下）
        recycleOld("uc", ucHost, "UCBrowser", toFid, videoName, ck, UC_UA, ucHome)
        // 只转存这一集（整季三十几 G，免费号放不下）
        val fresh = JSONObject(get(detailUrl(pdir), ck, UC_UA, ucHome))
        val freshList = fresh.optJSONObject("data")?.optJSONArray("list") ?: list
        var freshFid = ""; var freshTok = ""
        for (i in 0 until freshList.length()) {
            val it = freshList.optJSONObject(i) ?: continue
            if (it.optString("file_name") == videoName) {
                freshFid = it.optString("fid"); freshTok = it.optString("share_fid_token"); break
            }
        }
        if (freshFid.isBlank()) {
            freshFid = fileFid
            freshTok = picked.optString("share_fid_token")
        }
        val saveBody = JSONObject()
            .put("fid_list", JSONArray(listOf(freshFid)))
            .put("fid_token_list", JSONArray(listOf(freshTok)))
            .put("to_pdir_fid", toFid).put("pwd_id", pwdId).put("stoken", stoken)
            .put("pdir_fid", pdir).put("scene", "link").toString()
        val save = JSONObject(post("$ucHost/share/sharepage/save?pr=UCBrowser&fr=pc&entry=update_share",
            saveBody, ck, UC_UA, ucHome))
        if (save.optInt("status") != 200) {
            lastError = "UC 转存失败：" + save.optString("message")
            Trace.i("netdisk", "UC 转存失败: ${save.optString("message")}"); return null
        }
        // 外层 status 恒为 200，真正结果在 task_resp（空间不足时这里是 capacity limit）
        val taskResp = save.optJSONObject("data")?.optJSONObject("task_resp")
        if (taskResp != null && taskResp.optInt("status") != 200) {
            val msg = taskResp.optString("message")
            val sa = taskResp.optJSONObject("data")?.optJSONObject("save_as")
            val remain = sa?.optLong("remain_capacity", -1L) ?: -1L
            val need = sa?.optLong("min_save_file_size", -1L) ?: -1L
            lastError = if (msg.contains("capacity", true)) {
                "UC 网盘空间不足" + gbNote(remain, need)
            } else {
                "UC 转存失败：" + msg.ifBlank { "未知错误" }
            }
            Trace.i("netdisk", "UC 转存被拒: $msg remain=$remain need=$need")
            return null
        }
        val taskId = save.optJSONObject("data")?.optString("task_id").orEmpty()
        var newFid = ucTaskFids(taskId, ck).orEmpty().firstOrNull().orEmpty()
        if (newFid.isBlank()) {
            // task 接口有时拿不到 save_as（同步转存/结构差异），直接列导入目录找刚转进来的视频
            Trace.i("netdisk", "UC task 未给 fid，改为列目录查找")
            newFid = firstVideoFidRetry(ucHost, "UCBrowser", toFid, ck, UC_UA, ucHome).orEmpty()
        }
        if (newFid.isBlank()) { Trace.i("netdisk", "UC 转存后找不到文件"); return null }
        val sortUrl = "$ucHost/file/sort?pr=UCBrowser&fr=pc&pdir_fid=$newFid&_page=1&_size=100"
        val newly = JSONObject(get(sortUrl, ck, UC_UA, ucHome))
        val newList = newly.optJSONObject("data")?.optJSONArray("list")
        var gotVideo = false
        if (newList != null && newList.length() > 0) {
            for (i in 0 until newList.length()) {
                val it = newList.optJSONObject(i) ?: continue
                if (it.optInt("category", -1) == 1 || it.optString("file_name").contains(Regex("\\.(mp4|mkv|m3u8|ts)$", RegexOption.IGNORE_CASE))) {
                    newFid = it.optString("fid"); gotVideo = true; break
                }
            }
        }
        if (!gotVideo) {
            newFid = firstVideoFidRetry(ucHost, "UCBrowser", newFid.ifBlank { toFid }, ck, UC_UA, ucHome)
                .orEmpty().ifBlank { newFid }
        }
        if (newFid.isBlank()) { lastError = "UC 转存后找不到文件"; Trace.i("netdisk", "UC 转存后找不到文件"); return null }
        remember("uc", videoName)
        return ucPlay(newFid, videoName, ck)
    }

    /** 容量提示后缀：剩 3.0GB / 需要 7.5GB */
    private fun gbNote(remain: Long, need: Long): String {
        fun gb(v: Long) = String.format("%.1fGB", v / 1073741824.0)
        return when {
            remain >= 0 && need >= 0 -> "（剩 ${gb(remain)}，需要 ${gb(need)}）"
            remain >= 0 -> "（剩 ${gb(remain)}）"
            else -> ""
        }
    }

    /** UC 与夸克同构，只是域名和 pr 参数不同；同样优先走转码流 */
    private fun ucPlay(fid: String, name: String, ck: String): Result? {
        val body = JSONObject()
            .put("fid", fid)
            .put("resolutions", PLAY_RESOLUTIONS)
            .put("supports", "fmp4,m3u8").toString()
        val r = try {
            JSONObject(post("$ucHost/file/v2/play?pr=UCBrowser&fr=pc", body, ck, UC_UA, ucHome))
        } catch (_: Throwable) { null }
        val url = playUrlOf(r?.optJSONObject("data")?.optJSONArray("video_list"))
        if (url.isNotBlank()) {
            Trace.i("netdisk", "UC 转码地址 OK ($name)")
            return Result(url, mapOf("User-Agent" to UC_UA, "Cookie" to ck, "Referer" to ucHome))
        }
        Trace.i("netdisk", "UC 转码地址没拿到，退回原文件直链")
        return ucDownload(fid, name, ck)
    }

    private fun ucDownload(fid: String, name: String, ck: String): Result? {
        val dl = JSONObject(post("$ucHost/file/download?pr=UCBrowser&fr=pc",
            "{\"fids\":[\"$fid\"]}", ck, UC_UA, ucHome))
        var url = ""
        val urls = dl.optJSONArray("data")
        if (urls != null && urls.length() > 0) url = urls.optJSONObject(0)?.optString("download_url").orEmpty()
        if (url.isBlank()) {
            val d = dl.optJSONObject("data")
            url = (d?.optJSONArray("download_urls")?.optJSONObject(0)?.optString("download_url")).orEmpty()
        }
        if (url.isBlank()) { Trace.i("netdisk", "UC 拿直链失败: ${dl.optString("message")}"); return null }
        Trace.i("netdisk", "UC 直链 OK ($name)")
        return Result(url, mapOf("User-Agent" to UC_UA, "Cookie" to ck, "Referer" to ucHome))
    }

    private fun ucImportFid(ck: String): String {
        val root = JSONObject(get("$ucHost/file/sort?pr=UCBrowser&fr=pc&pdir_fid=0&_page=1&_size=100",
            ck, UC_UA, ucHome))
        val list = root.optJSONObject("data")?.optJSONArray("list") ?: JSONArray()
        for (i in 0 until list.length()) {
            val it = list.optJSONObject(i) ?: continue
            if (it.optString("file_name") == "TVBoxImport") return it.optString("fid")
        }
        val r = JSONObject(post("$ucHost/file?pr=UCBrowser&fr=pc",
            "{\"pdir_fid\":\"0\",\"file_name\":\"TVBoxImport\",\"file_type\":0}", ck, UC_UA, ucHome))
        return (r.optJSONObject("data")?.optString("fid") ?: "").ifBlank { "0" }
    }

    private fun ucTaskFids(taskId: String, ck: String): List<String>? {
        if (taskId.isBlank()) return null
        for (i in 0 until 20) {
            val r = JSONObject(get("$ucHost/task?pr=UCBrowser&fr=pc&task_id=$taskId", ck, UC_UA, ucHome))
            val fids = r.optJSONObject("data")?.optJSONObject("save_as")?.optJSONArray("save_as_top_fids")
            if (fids != null && fids.length() > 0) return (0 until fids.length()).map { fids.optString(it) }
            Thread.sleep(500)
        }
        return null
    }

    /**
     * 在目录里递归找第一个视频文件。转存接口给的 fid 有时缺失、有时是文件夹，
     * 直接列目录按内容找最稳（夸克/UC 通用，host/pr/ua 由调用方给）。
     */
    private fun firstVideoFid(
        host: String, pr: String, dirFid: String,
        ck: String, ua: String, referer: String, depth: Int = 0,
    ): String? {
        if (dirFid.isBlank() || depth > 2) return null
        val url = "$host/file/sort?pr=$pr&fr=pc&pdir_fid=$dirFid&_page=1&_size=200&_fetch_total=1"
        val r = try { JSONObject(get(url, ck, ua, referer)) } catch (_: Throwable) { return null }
        val list = r.optJSONObject("data")?.optJSONArray("list") ?: return null
        var subDir: String? = null
        for (i in 0 until list.length()) {
            val it = list.optJSONObject(i) ?: continue
            val fid = it.optString("fid")
            val name = it.optString("file_name")
            if (it.optInt("file_type", 0) == 0) {
                if (subDir == null) subDir = fid
            } else if (it.optInt("category", -1) == 1 ||
                name.contains(Regex("\\.(mp4|mkv|m3u8|ts|avi|mov)$", RegexOption.IGNORE_CASE))
            ) {
                return fid
            }
        }
        // 没有直接的视频文件，进第一层子目录再找
        return subDir?.let { firstVideoFid(host, pr, it, ck, ua, referer, depth + 1) }
    }

    /** 刚转存时目录可能还是空的（服务端异步落盘），轮询几次再放弃 */
    private fun firstVideoFidRetry(
        host: String, pr: String, dirFid: String,
        ck: String, ua: String, referer: String,
    ): String? {
        var fid = firstVideoFid(host, pr, dirFid, ck, ua, referer)
        var i = 0
        while (fid == null && i < 5) {
            Thread.sleep(800)
            fid = firstVideoFid(host, pr, dirFid, ck, ua, referer)
            i++
        }
        return fid
    }

    // ---------------- 百度 ----------------
    //
    // 百度网页分享走 wxlist（微信小程序通道，不需要 BDCLND），返回文件列表 + seckey +
    // ---------------- 迅雷云盘 ----------------
    // 分享目录匿名可读，但每次请求要带一个短时效 captcha token；
    // token 的签名是固定盐 + MD5 链，按网页客户端的字段本地生成，不需要登录。

    private data class XlCtx(
        val id: String, val pwd: String, val captcha: String,
        val device: String, val passCodeToken: String,
    )

    private fun xlDevice(): String {
        val p = prefs() ?: return "tvbox-android"
        val old = p.getString("xunlei_device_id", "").orEmpty()
        if (old.isNotBlank()) return old
        val fresh = UUID.randomUUID().toString().replace("-", "")
        p.edit().putString("xunlei_device_id", fresh).apply()
        return fresh
    }

    private fun xlMd5(s: String): String {
        val bytes = MessageDigest.getInstance("MD5").digest(s.toByteArray(Charsets.UTF_8))
        return bytes.joinToString("") { "%02x".format(it) }
    }

    private fun xlCaptchaToken(device: String): String? {
        val ts = System.currentTimeMillis().toString()
        var sign = XL_CLIENT_ID + XL_CLIENT_VERSION + "pan.xunlei.com" + device + ts
        XL_SALTS.forEach { sign = xlMd5(sign + it) }
        val meta = JSONObject()
            .put("username", "").put("phone_number", "").put("email", "")
            .put("package_name", "pan.xunlei.com").put("client_version", XL_CLIENT_VERSION)
            .put("captcha_sign", "1.$sign").put("timestamp", ts).put("user_id", "0")
        val body = JSONObject()
            .put("client_id", XL_CLIENT_ID).put("action", "get:/drive/v1/share")
            .put("device_id", device).put("meta", meta).toString()
        val raw = try {
            val req = Request.Builder()
                .url("https://xluser-ssl.xunlei.com/v1/shield/captcha/init")
                .header("Content-Type", "application/json")
                .header("User-Agent", XL_UA)
                .header("X-Client-Id", XL_CLIENT_ID)
                .header("X-Client-Version", XL_CLIENT_VERSION)
                .header("X-Device-Id", device)
                .post(json(body)).build()
            client.newCall(req).execute().use { it.body?.string().orEmpty() }
        } catch (e: Throwable) {
            Trace.i("netdisk", "迅雷 captcha 失败: ${e.message}")
            return null
        }
        val tk = runCatching { JSONObject(raw) }.getOrNull()?.optString("captcha_token")?.ifBlank { null }
        if (tk == null) Trace.i("netdisk", "迅雷 captcha 无 token -> ${raw.take(120)}")
        return tk
    }

    /**
     * 迅雷网页登录后从 localStorage 抠出来的账号凭据。它的 API 认
     * `Authorization: Token <access_token>`，光带 Cookie 会被判成未登录。
     * 过期就用 refresh_token 换一份；换不到就按匿名请求。
     */
    private fun xlToken(): String {
        val p = prefs() ?: return ""
        val tk = p.getString("xunlei_access_token", "").orEmpty()
        val exp = p.getLong("xunlei_token_exp", 0L)
        val now = System.currentTimeMillis() / 1000
        if (tk.isNotBlank() && (exp <= 0L || exp > now + 60)) return tk
        val rt = p.getString("xunlei_refresh_token", "").orEmpty()
        if (rt.isBlank()) return ""
        return xlRefresh(rt).orEmpty()
    }

    private fun xlRefresh(refreshToken: String): String? = runCatching {
        val url = "https://xluser-ssl.xunlei.com/v1/auth/refresh_token" +
            "?client_id=$XL_CLIENT_ID&refresh_token=${enc(refreshToken)}"
        val req = Request.Builder().url(url)
            .header("User-Agent", XL_UA)
            .header("X-Client-Id", XL_CLIENT_ID)
            .header("X-Client-Version", XL_CLIENT_VERSION)
            .get().build()
        val raw = client.newCall(req).execute().use { it.body?.string().orEmpty() }
        val o = JSONObject(raw)
        val at = o.optString("access_token")
        if (at.isBlank()) {
            Trace.i("netdisk", "迅雷 token 刷新失败: ${raw.take(120)}")
            return@runCatching null
        }
        saveXunleiToken(
            at,
            o.optString("refresh_token").ifBlank { refreshToken },
            System.currentTimeMillis() / 1000 + o.optLong("expires_in", 3600L),
        )
        at
    }.getOrNull()

    /** expires_at 可能是秒也可能是毫秒，统一按秒存 */
    fun saveXunleiToken(access: String, refresh: String, expiresAt: Long) {
        val sec = if (expiresAt > 1_000_000_000_000L) expiresAt / 1000 else expiresAt
        prefs()?.edit()?.apply {
            putString("xunlei_access_token", access)
            if (refresh.isNotBlank()) putString("xunlei_refresh_token", refresh)
            putLong("xunlei_token_exp", sec)
        }?.apply()
    }

    private fun xlApi(
        path: String,
        params: Map<String, String>,
        ctx: XlCtx,
        auth: Boolean = false,
    ): JSONObject? {
        val query = params.entries.joinToString("&") { "${enc(it.key)}=${enc(it.value)}" }
        val builder = Request.Builder().url("$XL_HOST$path?$query")
            .header("Accept", "application/json, text/plain, */*")
            .header("User-Agent", XL_UA)
            .header("X-Client-Id", XL_CLIENT_ID)
            .header("X-Client-Version", XL_CLIENT_VERSION)
            .header("X-Device-Id", ctx.device)
            .header("X-Captcha-Token", ctx.captcha)
            .header("Referer", "https://pan.xunlei.com/")
        // 登录过就带上账号 Cookie：匿名也能读分享，但会员画质档要认登录态
        val ck = cookie("pan.xunlei.com")
        if (ck.isNotBlank()) builder.header("Cookie", ck)
        // 分享目录接口不接受账号凭据（带上去反而 permission_denied），只有取文件信息时才用。
        // 前缀必须是 Bearer：写成 Token 会被拒成 permission_denied。
        val tk = if (auth) xlToken() else ""
        if (tk.isNotBlank()) builder.header("Authorization", "Bearer $tk")
        val req = builder.get().build()
        val raw = try {
            client.newCall(req).execute().use { it.body?.string().orEmpty() }
        } catch (e: Throwable) {
            Trace.i("netdisk", "迅雷接口失败 $path: ${e.message}")
            return null
        }
        val o = runCatching { JSONObject(raw) }.getOrNull() ?: run {
            Trace.i("netdisk", "迅雷接口非 JSON $path -> ${raw.take(120)}")
            return null
        }
        if (o.opt("data") == null && o.optString("error").isNotBlank()) {
            Trace.i("netdisk", "迅雷接口报错 $path -> ${raw.take(160)} (token=${tk.isNotBlank()})")
        }
        // 有的响应把正文包在 data 里，有的直接铺在顶层
        return if (o.opt("data") is JSONObject) o.optJSONObject("data") else o
    }

    private fun xlShare(pageUrl: String): XlCtx? {
        val id = Regex("pan\\.xunlei\\.com/s/([^/?#]+)").find(pageUrl)?.groupValues?.get(1) ?: return null
        val pwd = Regex("[?&](?:pwd|pass_code)=([^&#]+)").find(pageUrl)?.groupValues?.get(1).orEmpty()
        val device = xlDevice()
        val captcha = xlCaptchaToken(device) ?: return null
        val seed = XlCtx(id, pwd, captcha, device, "")
        val params = mutableMapOf(
            "share_id" to id, "limit" to "100", "space" to "",
            "thumbnail_size" to "SIZE_MEDIUM", "scene" to "NORMAL",
        )
        if (pwd.isNotBlank()) params["pass_code"] = pwd
        val root = xlApi("/share", params, seed) ?: return null
        if (root.optString("share_status") == "ERROR") {
            lastError = "迅雷分享已失效"
            return null
        }
        return seed.copy(passCodeToken = root.optString("pass_code_token"))
    }

    private fun xlEntries(ctx: XlCtx, parentId: String): List<Entry> {
        val params = mutableMapOf(
            "share_id" to ctx.id, "limit" to "100", "space" to "",
            "thumbnail_size" to "SIZE_MEDIUM", "scene" to "NORMAL",
        )
        val path: String
        if (parentId.isBlank()) {
            params["pass_code"] = ctx.pwd
            if (ctx.passCodeToken.isNotBlank()) params["pass_code_token"] = ctx.passCodeToken
            path = "/share"
        } else {
            params["parent_id"] = parentId
            params["pass_code_token"] = ctx.passCodeToken
            path = "/share/detail"
        }
        val r = xlApi(path, params, ctx) ?: return emptyList()
        val arr = r.optJSONArray("files") ?: return emptyList()
        val out = ArrayList<Entry>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id").ifBlank { o.optString("file_id") }
            val name = o.optString("name").ifBlank { o.optString("file_name") }
            if (id.isBlank() || name.isBlank()) continue
            val folder = o.optString("kind").contains("folder", true) ||
                o.optString("file_category").equals("FOLDER", true) || o.optBoolean("is_dir")
            out += Entry(name, id, folder)
        }
        return out
    }

    /** 迅雷的 file_info 会给出多档画质，取第一档带真实直链的（4K/1080P 常要会员） */
    private fun resolveXunlei(pageUrl: String): Result? {
        val ctx = xlShare(pageUrl) ?: return null
        val rawDir = Regex("#tvbox_dir=([^&\\s]+)").find(pageUrl)?.groupValues?.get(1).orEmpty()
        val dir = if (rawDir.isBlank()) "" else try {
            URLDecoder.decode(rawDir, "UTF-8")
        } catch (_: Throwable) { rawDir }
        var rows = xlEntries(ctx, dir)
        var parentId = dir
        if (dir.isBlank()) {
            // 分享根往往是一两层目录，一路下钻到真正装视频的那层
            repeat(4) {
                if (rows.any { !it.folder && VID_RE.containsMatchIn(it.name) }) return@repeat
                val sub = rows.firstOrNull { it.folder } ?: return@repeat
                parentId = sub.id
                rows = xlEntries(ctx, sub.id)
            }
        }
        val videos = rows.filter { !it.folder && VID_RE.containsMatchIn(it.name) }
        val wantFid = Regex("#tvbox_fid=([0-9A-Za-z]+)").find(pageUrl)?.groupValues?.get(1).orEmpty()
        val wantIdx = fileIndex(pageUrl)
        val picked = when {
            wantFid.isNotBlank() -> videos.firstOrNull { it.id == wantFid }
            wantIdx > 0 -> videos.getOrNull(wantIdx)
            else -> videos.firstOrNull()
        } ?: run { lastError = "迅雷分享里没找到视频"; return null }

        val fiParams = mapOf(
            "share_id" to ctx.id, "file_id" to picked.id, "pass_code" to ctx.pwd,
            "pass_code_token" to ctx.passCodeToken, "folder_id" to parentId,
            "space" to "", "scene" to "NORMAL",
        )
        val info = xlApi("/share/file_info", fiParams, ctx, auth = true)
            ?: run { lastError = "迅雷文件信息读取失败"; return null }
        val file = info.optJSONObject("file_info") ?: info
        // optString 遇到 JSON null 会返回字符串 "null"，不挡住就会把 null 当 URL 起播
        fun usableLink(s: String) = s.startsWith("http", true)
        var url = file.optString("web_content_link").takeIf(::usableLink).orEmpty()
        if (url.isBlank()) {
            val medias = file.optJSONArray("medias")
            var bestHeight = -1
            if (medias != null) for (i in 0 until medias.length()) {
                val m = medias.optJSONObject(i) ?: continue
                // link 在迅雷 API 里是对象 {"url": "..."}，不是裸字符串
                val lj = m.optJSONObject("link")
                val link = (lj?.optString("url") ?: m.optString("link"))
                    .takeIf(::usableLink).orEmpty()
                if (link.isBlank()) continue
                val h = m.optJSONObject("video")?.optInt("height", 0) ?: 0
                if (h > bestHeight) { bestHeight = h; url = link }
            }
        }
        if (url.isBlank()) {
            lastError = "迅雷这条线路没给可播直链"
            Trace.i("netdisk", "迅雷 ${picked.name} 没有可用 media link")
            return null
        }
        return Result(url, mapOf("User-Agent" to XL_UA, "Referer" to "https://pan.xunlei.com/"))
    }

    // shareid + uk；转存到 /BaiduTemp 后用 api/filemetas 拿 dlink。
    // dlink 必须带 UA `netdisk;pan.baidu.com` 才给 206（换浏览器 UA 会 403）。
    private val baiduHost = "https://pan.baidu.com"
    private const val BD_UA = "netdisk;pan.baidu.com"
    private const val BD_DIR = "/BaiduTemp"

    private fun baiduSurl(url: String): String? =
        Regex("surl=([A-Za-z0-9_\\-]+)").find(url)?.groupValues?.get(1)
            ?: Regex("/s/1([A-Za-z0-9_\\-]+)").find(url)?.groupValues?.get(1)

    private fun baiduPwd(url: String): String =
        Regex("[?&]pwd=([A-Za-z0-9]{4})").find(url)?.groupValues?.get(1).orEmpty()

    /** 列一层百度分享目录：dir 为空是根，子目录用上一层的 path */
    private fun baiduWxList(surl: String, pwd: String, dir: String, ck: String): JSONObject? = try {
        JSONObject(postForm(
            "$baiduHost/share/wxlist?channel=weixin&version=2.2.2&clienttype=25&web=1",
            mapOf(
                "shorturl" to "1$surl", "dir" to dir,
                "root" to if (dir.isBlank()) "1" else "0",
                "pwd" to pwd, "page" to "1", "num" to "100", "order" to "time",
            ), ck, BD_UA, "$baiduHost/disk/home",
        ))
    } catch (_: Throwable) {
        null
    }

    private fun baiduEntries(surl: String, pwd: String, dir: String, ck: String): List<Entry> {
        val r = baiduWxList(surl, pwd, dir, ck) ?: return emptyList()
        if (r.optInt("errno") != 0) return emptyList()
        val arr = r.optJSONObject("data")?.optJSONArray("list") ?: return emptyList()
        val out = ArrayList<Entry>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val folder = o.optString("isdir") == "1"
            // 目录用 path 继续下钻，文件用 fs_id 精确定位分集
            val id = if (folder) o.optString("path") else o.optString("fs_id")
            if (id.isBlank()) continue
            out += Entry(o.optString("server_filename"), id, folder)
        }
        return out
    }

    private fun resolveBaidu(pageUrl: String): Result? {
        val surl = baiduSurl(pageUrl) ?: return null
        val pwd = baiduPwd(pageUrl)
        val ck = cookie("pan.baidu.com")
        if (!ck.contains("BDUSS")) {
            lastError = "百度未登录"
            lastTip = "百度网盘未登录，在设置里扫码登录后再点"
            Trace.i("netdisk", "百度未登录"); return null
        }

        // bdstoken 从登录态接口取（页面里那个会过期）
        val st = try {
            JSONObject(get("$baiduHost/api/loginStatus?clienttype=0&app_id=250528&web=1", ck, BD_UA, "$baiduHost/"))
        } catch (_: Throwable) { null }
        if (st == null || st.optInt("errno") != 0) {
            lastError = "百度未登录"; Trace.i("netdisk", "百度登录态无效"); return null
        }
        val bdstoken = st.optJSONObject("login_info")?.optString("bdstoken").orEmpty()
        if (bdstoken.isBlank()) { lastError = "百度登录态无效"; return null }

        // 1) 分享文件列表
        val wxRef = "$baiduHost/disk/home"
        val wx = baiduWxList(surl, pwd, "", ck) ?: run { lastError = "百度接口异常"; return null }
        if (wx.optInt("errno") != 0) {
            val msg = wx.optString("show_msg")
            lastError = if (msg.isNotBlank()) "百度：$msg" else "百度分享解析失败"
            Trace.i("netdisk", "百度 wxlist 失败: ${wx.optInt("errno")} $msg")
            return null
        }
        val wd = wx.optJSONObject("data") ?: run { lastError = "百度分享解析失败"; return null }
        var list = wd.optJSONArray("list") ?: JSONArray()
        val seckey = wd.optString("seckey")
        val shareid = wd.optString("shareid")
        val uk = wd.optString("uk")
        // 分集地址带 tvbox_dir 时直接列那一层；普通分享仍是「根目录一个文件夹就进一层」
        val rawDir = Regex("#tvbox_dir=([^&\\s]+)").find(pageUrl)?.groupValues?.get(1).orEmpty()
        val dir = if (rawDir.isBlank()) "" else try {
            URLDecoder.decode(rawDir, "UTF-8")
        } catch (_: Throwable) { rawDir }
        if (dir.isNotBlank()) {
            val w2 = baiduWxList(surl, pwd, dir, ck)
            if (w2 != null && w2.optInt("errno") == 0) {
                list = w2.optJSONObject("data")?.optJSONArray("list") ?: list
            } else {
                lastError = "百度目录读取失败"
                Trace.i("netdisk", "百度目录 $dir 读取失败: ${w2?.optInt("errno")}")
                return null
            }
        } else if (list.length() == 1 && list.optJSONObject(0)?.optString("isdir") == "1") {
            val sub = list.optJSONObject(0)?.optString("path").orEmpty()
            Trace.i("netdisk", "百度分享是文件夹，进一层: $sub")
            val w2 = baiduWxList(surl, pwd, sub, ck)
            if (w2 != null && w2.optInt("errno") == 0) {
                list = w2.optJSONObject("data")?.optJSONArray("list") ?: list
            }
        }
        val videos = (0 until list.length()).mapNotNull { i ->
            val it = list.optJSONObject(i) ?: return@mapNotNull null
            if (it.optString("isdir") != "0") return@mapNotNull null
            val n = it.optString("server_filename")
            if (!n.contains(Regex("\\.(mp4|mkv|m3u8|ts|avi|mov|flv|iso|m2ts|wmv|rmvb|vob|m4v)$", RegexOption.IGNORE_CASE))) return@mapNotNull null
            it
        }
        // tvbox_fid 是目录展开时写进 URL 的 fs_id，优先按它精确取；老的分集标记按顺序取
        val wantFid = Regex("#tvbox_fid=([0-9A-Za-z]+)").find(pageUrl)?.groupValues?.get(1).orEmpty()
        val wantIdx = fileIndex(pageUrl)
        val picked = when {
            wantFid.isNotBlank() -> videos.firstOrNull { it.optString("fs_id") == wantFid }
            wantIdx > 0 -> videos.getOrNull(wantIdx)
            else -> videos.firstOrNull()
        } ?: run { lastError = "百度分享里没找到视频"; return null }
        val fsid = picked.optString("fs_id")
        val name = picked.optString("server_filename")
        if (fsid.isBlank()) { lastError = "百度分享里没找到视频"; return null }

        // 2) 已有副本直接复用
        val cached = listDir(BD_DIR, ck, bdstoken)?.let { arr ->
            (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                .firstOrNull { it.optString("server_filename") == name }
                ?.optString("path")
        }
        if (cached != null) {
            Trace.i("netdisk", "百度已有副本($name)，跳过转存")
            remember("baidu", name)
            return baiduPlay(cached, name, ck, bdstoken)
        }

        // 3) 冲掉旧片，腾出空间（百度删进回收站就立释放容量，无需再彻底删）
        baiduRecycleOld(name, ck, bdstoken)

        // 4) 建目录 + 转存
        try {
            postForm("$baiduHost/api/create?a=commit&channel=chunlei&web=1&app_id=250528&bdstoken=$bdstoken&clienttype=0",
                mapOf("path" to BD_DIR, "isdir" to "1", "block_list" to "[]"), ck, BD_UA, "$baiduHost/disk/home")
        } catch (_: Throwable) { }
        val raw = seckey.replace("-", "+").replace("~", "=").replace("_", "/")
        val tr = try {
            JSONObject(postForm(
                "$baiduHost/share/transfer?shareid=$shareid&from=$uk&sekey=${enc(raw)}" +
                    "&ondup=overwrite&async=1&channel=chunlei&web=1&app_id=250528&bdstoken=$bdstoken&clienttype=0",
                mapOf("fsidlist" to "[$fsid]", "path" to BD_DIR), ck, BD_UA, wxRef,
            ))
        } catch (_: Throwable) { null }
        if (tr == null || tr.optInt("errno") != 0) {
            val code = tr?.optInt("errno") ?: -1
            lastError = when (code) {
                12 -> "百度网盘空间不足"
                -33 -> "百度网盘文件数超限"
                else -> "百度转存失败($code)"
            }
            Trace.i("netdisk", "百度转存失败: $code ${tr?.optString("show_msg")}")
            return null
        }
        // ondup=overwrite：同名已存在时返回 duplicated（不新增副本、不占空间）
        var toPath = tr.optJSONObject("extra")?.optJSONArray("list")?.optJSONObject(0)?.optString("to").orEmpty()
        if (toPath.isBlank()) {
            toPath = tr.optJSONObject("duplicated")?.optJSONArray("list")?.optJSONObject(0)
                ?.optString("path").orEmpty()
        }
        if (toPath.isBlank()) {
            // 异步转存时落地路径可能还没返回，列目录兜一下
            for (i in 0 until 6) {
                Thread.sleep(800)
                val arr = listDir(BD_DIR, ck, bdstoken) ?: continue
                val hit = (0 until arr.length()).mapNotNull { arr.optJSONObject(it) }
                    .firstOrNull { it.optString("server_filename") == name }
                if (hit != null) { toPath = hit.optString("path"); break }
            }
        }
        if (toPath.isBlank()) { lastError = "百度转存后找不到文件"; return null }
        Trace.i("netdisk", "百度转存完成: $toPath")
        remember("baidu", name)
        return baiduPlay(toPath, name, ck, bdstoken)
    }

    /** 百度删文件：端点是 filemanager/operate?opera=delete，删进回收站即释放容量 */
    private fun baiduDelete(paths: List<String>, ck: String, bdstoken: String): Boolean {
        if (paths.isEmpty()) return true
        val body = JSONArray().apply { paths.forEach { put(it) } }.toString()
        val r = try {
            JSONObject(postForm(
                "$baiduHost/api/filemanager/operate?opera=delete&channel=chunlei&web=1&app_id=250528" +
                    "&clienttype=0&bdstoken=$bdstoken",
                mapOf("filelist" to body), ck, BD_UA, "$baiduHost/disk/main",
            ))
        } catch (_: Throwable) { null }
        if (r == null || r.optInt("errno") != 0) {
            Trace.i("netdisk", "百度清理失败: ${r?.optInt("errno")}")
            return false
        }
        Trace.i("netdisk", "百度已清理 ${paths.size} 个旧副本")
        return true
    }

    /** 冲掉旧片：BD_DIR 里除当前片外的内容，加上以前转存过、可能落在别处的旧片 */
    private fun baiduRecycleOld(keep: String, ck: String, bdstoken: String) {
        val victims = ArrayList<String>()
        val arr = listDir(BD_DIR, ck, bdstoken)
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val it = arr.optJSONObject(i) ?: continue
                if (it.optString("server_filename") == keep) continue
                val p = it.optString("path")
                if (p.isNotBlank()) victims += p
            }
        }
        val olds = remembered("baidu").filter { it != keep }
        for (old in olds) {
            val p = baiduSearchPath(old, ck, bdstoken) ?: run { forget("baidu", old); null }
            if (p != null && !victims.contains(p)) victims += p
        }
        if (victims.isEmpty()) return
        if (baiduDelete(victims, ck, bdstoken)) {
            olds.forEach { forget("baidu", it) }
            Thread.sleep(600)
        }
    }

    /** 全盘按文件名找视频，返回 path（百度回收站里原有用户自己的文件，只按精确名删） */
    private fun baiduSearchPath(name: String, ck: String, bdstoken: String): String? {
        if (name.isBlank()) return null
        val base = name.substringBeforeLast('.')
        val keys = LinkedHashSet<String>()
        keys += base.split('.').take(2).joinToString(".")
        keys += base.take(12)
        keys += base.take(30)
        for (k in keys) {
            if (k.isBlank()) continue
            val list = try {
                JSONObject(get("$baiduHost/api/search?key=${enc(k)}&dir=%2F&recursion=1&web=1&app_id=250528" +
                    "&bdstoken=$bdstoken&channel=chunlei&clienttype=0&page=1&num=50",
                    ck, BD_UA, "$baiduHost/disk/main")).optJSONArray("list")
            } catch (_: Throwable) { null }
            if (list == null) continue
            for (i in 0 until list.length()) {
                val it = list.optJSONObject(i) ?: continue
                if (it.optString("server_filename") == name) return it.optString("path")
            }
        }
        return null
    }

    private fun listDir(dir: String, ck: String, bdstoken: String): JSONArray? = try {
        JSONObject(get("$baiduHost/api/list?dir=${enc(dir)}&order=time&desc=1&web=1&app_id=250528" +
            "&bdstoken=$bdstoken&channel=chunlei&clienttype=0&page=1&num=100",
            ck, BD_UA, "$baiduHost/disk/home")).optJSONArray("list")
    } catch (_: Throwable) { null }

    private fun baiduPlay(path: String, name: String, ck: String, bdstoken: String): Result? {
        val target = enc(JSONArray().put(path).toString())
        val r = try {
            JSONObject(get("$baiduHost/api/filemetas?target=$target&dlink=1&bdstoken=$bdstoken" +
                "&web=1&app_id=250528&channel=chunlei&clienttype=0",
                ck, BD_UA, "$baiduHost/disk/home"))
        } catch (e: Throwable) { null }
        if (r == null || r.optInt("errno") != 0) {
            lastError = "百度取播放地址失败"
            Trace.i("netdisk", "百度 filemetas 失败: ${r?.optInt("errno")} ${r?.optString("errmsg")}")
            return null
        }
        val dlink = (0 until (r.optJSONArray("info")?.length() ?: 0))
            .mapNotNull { r.optJSONArray("info")?.optJSONObject(it) }
            .firstOrNull { it.optString("dlink").isNotBlank() }
            ?.optString("dlink").orEmpty()
        if (dlink.isBlank()) { lastError = "百度没返回播放地址"; return null }
        Trace.i("netdisk", "百度 dlink OK ($name)")
        return Result(dlink, mapOf("User-Agent" to BD_UA, "Cookie" to ck, "Referer" to "$baiduHost/"))
    }
}
