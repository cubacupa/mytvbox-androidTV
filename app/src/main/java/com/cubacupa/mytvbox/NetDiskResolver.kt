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
import java.net.URLEncoder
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
            u.contains("pan.baidu.com/s/") || u.contains("pan.baidu.com/share/init") ||
                u.contains("pan.baidu.com/wap/init") -> "百度"
            u.contains("aliyundrive.com/s/") || u.contains("alipan.com/s/") -> "阿里云盘"
            else -> null
        }
    }

    /** 从分享链提取标识。夸克/UC 是 /s/<pwd_id>，百度是 /s/1<surl> 或 share/init?surl= */
    private enum class Disk { QUARK, UC, BAIDU, NONE }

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
            else -> Disk.NONE to ""
        }
    }

    /** 入口：分享链 → 直链。失败返回 null（调用方退回嗅探/报错）。 */
    suspend fun resolve(pageUrl: String): Result? = withContext(Dispatchers.IO) {
        lastError = ""
        val (disk, id) = detect(pageUrl)
        if (disk == Disk.NONE || id.isBlank()) return@withContext null
        Trace.i("netdisk", "resolve ${disk.name} id=$id")
        try {
            when (disk) {
                Disk.QUARK -> resolveQuark(id)
                Disk.UC -> resolveUc(id)
                Disk.BAIDU -> resolveBaidu(pageUrl)
                else -> null
            }
        } catch (e: Throwable) {
            Trace.e("netdisk", "resolve 异常: ${e.message}")
            if (lastError.isBlank()) lastError = "网盘接口异常"
            null
        }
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

    private fun resolveQuark(pwdId: String): Result? {
        var ck = cookie("pan.quark.cn")
        if (!ck.contains("__pus") && !ck.contains("__puus")) {
            lastError = "夸克未登录"; Trace.i("netdisk", "夸克未登录"); return null
        }
        // 扫码登录只种了 __pus，取直链前必须补齐 __puus
        ck = withPuus("$quarkHost/member?pr=ucpro&fr=pc&uc_param_str=", ck, QUARK_UA, quarkHome)
        // 1) stoken
        val t = JSONObject(post("$quarkHost/share/sharepage/token?pr=ucpro&fr=pc&uc_param_str=",
            "{\"passcode\":\"\",\"pwd_id\":\"$pwdId\"}", ck, QUARK_UA, quarkHome))
        if (t.optInt("status") != 200) {
            lastError = "分享链接已失效：" + t.optString("message")
            Trace.i("netdisk", "夸克 stoken 失败: ${t.optString("message")}"); return null
        }
        var stoken = (t.optJSONObject("data") ?: t).optString("stoken").replace(" ", "+")
        // 2) 分享详情（根）
        val detailUrl = "$quarkHost/share/sharepage/detail?pr=ucpro&fr=pc&uc_param_str=&pwd_id=$pwdId" +
            "&stoken=${enc(stoken)}&pdir_fid=0&force=0&_page=1&_size=100&_fetch_banner=1&_fetch_share=1&_fetch_total=1&_sort=file_type%3Aasc%2Cupdated_at%3Adesc"
        var detail = JSONObject(get(detailUrl, ck, QUARK_UA, quarkHome))
        // 3) 若根是单个文件夹，进去一层拿真正的视频
        var list = (detail.optJSONObject("data")?.optJSONArray("list")) ?: JSONArray()
        if (list.length() == 1 && list.optJSONObject(0)?.optInt("file_type", 0) == 0) {
            val subFid = list.optJSONObject(0)!!.optString("fid")
            val subUrl = detailUrl.replace("pdir_fid=0", "pdir_fid=$subFid")
            detail = JSONObject(get(subUrl, ck, QUARK_UA, quarkHome))
            list = detail.optJSONObject("data")?.optJSONArray("list") ?: JSONArray()
        }
        // 找到第一个视频文件（category=1）
        var fileFid = ""; var fileToken = ""; var videoName = ""
        for (i in 0 until list.length()) {
            val it = list.optJSONObject(i) ?: continue
            if (it.optInt("category", -1) == 1 || it.optString("file_name").contains(Regex("\\.(mp4|mkv|m3u8|ts|avi|mov)$", RegexOption.IGNORE_CASE))) {
                fileFid = it.optString("fid"); fileToken = it.optString("share_fid_token")
                videoName = it.optString("file_name")
                break
            }
        }
        if (fileFid.isBlank()) { lastError = "分享里没找到视频"; Trace.i("netdisk", "夸克分享里没找到视频"); return null }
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
        val fresh = JSONObject(get(detailUrl, ck, QUARK_UA, quarkHome))
        val freshList = fresh.optJSONObject("data")?.optJSONArray("list") ?: list
        val fidTok = ArrayList<Pair<String, String>>()
        for (i in 0 until freshList.length()) {
            val it = freshList.optJSONObject(i) ?: continue
            fidTok += it.optString("fid") to it.optString("share_fid_token")
        }
        val saveBody = JSONObject()
            .put("fid_list", JSONArray(fidTok.map { it.first }))
            .put("fid_token_list", JSONArray(fidTok.map { it.second }))
            .put("to_pdir_fid", toFid)
            .put("pwd_id", pwdId)
            .put("stoken", stoken)
            .put("pdir_fid", "0")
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

    private fun resolveUc(pwdId: String): Result? {
        var ck = cookie("drive.uc.cn")
        if (!ck.contains("__pus") && !ck.contains("__puus")) {
            lastError = "UC 未登录"; Trace.i("netdisk", "UC 未登录"); return null
        }
        // UC 扫码登录只返回 __pus，__puus 要单独向 member 接口要，否则取直链 403
        ck = withPuus("$ucHost/member?pr=UCBrowser&fr=pc", ck, UC_UA, ucHome)
        val t = JSONObject(post("$ucHost/share/sharepage/v2/detail?pr=UCBrowser&fr=pc",
            "{\"passcode\":\"\",\"pwd_id\":\"$pwdId\"}", ck, UC_UA, ucHome))
        if (t.optInt("status") != 200) { Trace.i("netdisk", "UC stoken 失败: ${t.optString("message")}"); return null }
        var stoken = (t.optJSONObject("data")?.optJSONObject("token_info")?.optString("stoken")
            ?: t.optJSONObject("data")?.optString("stoken") ?: "").replace(" ", "+")
        val detailUrl = "$ucHost/share/sharepage/detail?pr=UCBrowser&fr=pc&pwd_id=$pwdId&stoken=${enc(stoken)}" +
            "&pdir_fid=0&force=0&_page=1&_size=100&_fetch_banner=1&_fetch_share=1&_fetch_total=1&_sort=file_type%3Aasc%2Cupdated_at%3Adesc"
        var detail = JSONObject(get(detailUrl, ck, UC_UA, ucHome))
        var list = detail.optJSONObject("data")?.optJSONArray("list") ?: JSONArray()
        if (list.length() == 1 && list.optJSONObject(0)?.optInt("file_type", 0) == 0) {
            val subFid = list.optJSONObject(0)!!.optString("fid")
            detail = JSONObject(get(detailUrl.replace("pdir_fid=0", "pdir_fid=$subFid"), ck, UC_UA, ucHome))
            list = detail.optJSONObject("data")?.optJSONArray("list") ?: JSONArray()
        }
        var fileFid = ""; var videoName = ""
        for (i in 0 until list.length()) {
            val it = list.optJSONObject(i) ?: continue
            if (it.optInt("category", -1) == 1 || it.optString("file_name").contains(Regex("\\.(mp4|mkv|m3u8|ts|avi)$", RegexOption.IGNORE_CASE))) {
                fileFid = it.optString("fid"); videoName = it.optString("file_name"); break
            }
        }
        if (fileFid.isBlank()) { lastError = "UC 分享里没找到视频"; Trace.i("netdisk", "UC 分享里没找到视频"); return null }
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
        val fidTok = ArrayList<Pair<String, String>>()
        for (i in 0 until list.length()) {
            val it = list.optJSONObject(i) ?: continue
            fidTok += it.optString("fid") to it.optString("share_fid_token")
        }
        val saveBody = JSONObject()
            .put("fid_list", JSONArray(fidTok.map { it.first }))
            .put("fid_token_list", JSONArray(fidTok.map { it.second }))
            .put("to_pdir_fid", toFid).put("pwd_id", pwdId).put("stoken", stoken)
            .put("pdir_fid", "0").put("scene", "link").toString()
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
    // shareid + uk；转存到 /BaiduTemp 后用 api/filemetas 拿 dlink。
    // dlink 必须带 UA `netdisk;pan.baidu.com` 才给 206（换浏览器 UA 会 403）。
    private val baiduHost = "https://pan.baidu.com"
    private const val BD_UA = "netdisk;pan.baidu.com"
    private const val BD_DIR = "/BaiduTemp"

    private fun resolveBaidu(pageUrl: String): Result? {
        val surl = Regex("surl=([A-Za-z0-9_\\-]+)").find(pageUrl)?.groupValues?.get(1)
            ?: Regex("/s/1([A-Za-z0-9_\\-]+)").find(pageUrl)?.groupValues?.get(1)
            ?: return null
        val pwd = Regex("[?&]pwd=([A-Za-z0-9]{4})").find(pageUrl)?.groupValues?.get(1).orEmpty()
        val ck = cookie("pan.baidu.com")
        if (!ck.contains("BDUSS")) { lastError = "百度未登录"; Trace.i("netdisk", "百度未登录"); return null }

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
        fun wxlist(dir: String): JSONObject? = try {
            JSONObject(postForm(
                "$baiduHost/share/wxlist?channel=weixin&version=2.2.2&clienttype=25&web=1",
                mapOf(
                    "shorturl" to "1$surl", "dir" to dir,
                    "root" to if (dir.isBlank()) "1" else "0",
                    "pwd" to pwd, "page" to "1", "num" to "100", "order" to "time",
                ), ck, BD_UA, wxRef,
            ))
        } catch (_: Throwable) { null }

        val wx = wxlist("") ?: run { lastError = "百度接口异常"; return null }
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
        if (list.length() == 1 && list.optJSONObject(0)?.optString("isdir") == "1") {
            val sub = list.optJSONObject(0)?.optString("path").orEmpty()
            Trace.i("netdisk", "百度分享是文件夹，进一层: $sub")
            val w2 = wxlist(sub)
            if (w2 != null && w2.optInt("errno") == 0) {
                list = w2.optJSONObject("data")?.optJSONArray("list") ?: list
            }
        }
        var fsid = ""; var name = ""
        for (i in 0 until list.length()) {
            val it = list.optJSONObject(i) ?: continue
            if (it.optString("isdir") != "0") continue
            val n = it.optString("server_filename")
            if (n.contains(Regex("\\.(mp4|mkv|m3u8|ts|avi|mov|flv)$", RegexOption.IGNORE_CASE))) {
                fsid = it.optString("fs_id"); name = n; break
            }
        }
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
