package com.cubacupa.mytvbox

import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 起播：拿播放地址 → 探测 / 嗅探 → 打开播放页。
 * 列表页和详情页共用。解析是异步的，遥控器连按 OK 会并发起多个协程、
 * 每个都 startActivity 一次 → 播放页叠两层、两个 ExoPlayer 同时出声，
 * 所以同一时间只允许一条解析流程。
 *
 * onResult(true)：地址已解析完成、播放页即将启动（调用方只改提示，别在此时关窗，
 * 关窗要等新页面可见之后，否则会露出旧页面）；
 * onResult(false)：这条线路失败，调用方保留原列表让用户换线路。
 */
class PlayLauncher(
    private val activity: AppCompatActivity,
    private val onStatus: (String) -> Unit,
) {
    @Volatile
    private var job: Job? = null

    fun play(
        owner: Site,
        flag: String,
        directUrl: String,
        label: String,
        progId: String = "",
        eps: List<String> = emptyList(),
        epNames: List<String> = emptyList(),
        epIdx: Int = -1,
        progBase: String = "",
        nameBase: String = "",
        /** 手机端传 true，打开竖屏包里的横屏播放页 */
        mobile: Boolean = false,
        onResult: (Boolean) -> Unit = {},
    ) {
        if (job?.isActive == true) {
            Toast.makeText(activity, "正在解析，请稍候", Toast.LENGTH_SHORT).show()
            onResult(false)
            return
        }
        onStatus("获取播放地址…")
        val j = activity.lifecycleScope.launch {
            var launched = false
            try {
                if (KazumiApi.isKazumi(owner)) {
                    // 规则站：直链 → player_aaaa 静态解 → 无头 WebView 嗅探
                    val r = KazumiPlay.resolve(activity, owner, directUrl) { onStatus(it) }
                    if (r == null || r.url.isBlank()) {
                        onStatus("这条线路没抓到地址，换一条试试")
                        Toast.makeText(
                            activity,
                            "这条线路没抓到播放地址，换一条线路试试",
                            Toast.LENGTH_LONG,
                        ).show()
                        return@launch
                    }
                    onStatus("播放：$label")
                    Trace.i("play", "KAZUMI ${r.url} headers=${r.headers}")
                    launched = true
                    onResult(true)
                    openPlayer(mobile, r.url, label, r.headers, r.kind,
                        progId, eps, epNames, epIdx, progBase, nameBase,
                        owner.key, owner.spiderClass.orEmpty(), owner.ext, flag)
                    return@launch
                }
                // macCMS 内置站拿到的就是直链，没有 spider 类可走，直接进下面的探活/起播
                val clazz = owner.spiderClass
                var page = directUrl
                var parse = ""
                var extra: Map<String, String> = emptyMap()
                var pluginMsg = ""
                if (clazz != null) {
                    try {
                        val pr = withTimeoutOrNull(15_000) { SpiderEngine.play(clazz, flag, directUrl, owner.ext, owner.jar) }
                        if (pr != null) {
                            if (pr.url.isNotBlank()) page = pr.url
                            parse = pr.parse
                            extra = pr.headers
                            pluginMsg = pr.msg
                        }
                    } catch (e: Throwable) {
                        Trace.e("play", "playerContent 失败: ${e.message}")
                    }
                }

                // 磁力站点给的是 magnet: 链接：本机拉起引擎边下边播，转成本地地址再进播放页
                if (page.startsWith("magnet:", ignoreCase = true)) {
                    onStatus("磁力链接，正在找资源…")
                    val local = try {
                        withTimeout(6 * 60_000) { MagnetPlayback.resolve(activity, page, onStatus) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Throwable) {
                        val tip = e.message?.takeIf { it.isNotBlank() } ?: "磁力播放失败"
                        Trace.e("play", "MAGNET 失败: $tip")
                        onStatus(tip)
                        Toast.makeText(activity, tip, Toast.LENGTH_LONG).show()
                        return@launch
                    }
                    onStatus("播放：$label")
                    Trace.i("play", "MAGNET $local")
                    launched = true
                    onResult(true)
                    openPlayer(
                        mobile, local, label, emptyMap(), "",
                        progId, eps, epNames, epIdx, progBase, nameBase,
                        owner.key, owner.spiderClass.orEmpty(), owner.ext, flag,
                    )
                    return@launch
                }

                // 部分插件站（爱新/花卷系）把网盘分享封成 base64 JSON 当线路地址，
                // 又要求插件自己配置网盘 Cookie 才肯解。这里直接拆出里面的分享 id，
                // 转成标准分享链走 App 自己的网盘解析（用已登录的 WebView cookie）。
                val unwrapped = unwrapNetDisk(page)
                    ?: unwrapShareJson(page)
                    ?: unwrapShareJson(directUrl)
                if (unwrapped != null) {
                    Trace.i("play", "解开网盘封装: ${page.take(40)}… -> $unwrapped")
                    page = unwrapped
                } else if (pluginMsg.isNotBlank() && page.length > 4 && !page.startsWith("http")) {
                    // 插件明确拒绝，且这串东西也拆不出网盘分享链（拆得出的情况走上面的 unwrap）。
                    // 别把 base64 当 URL 送进 WebView 弹错误网页，也别让用户去配插件。
                    onStatus("这条线路的地址解不开，换一条线路")
                    Toast.makeText(activity, "这条线路暂时播不了，换一条线路试试", Toast.LENGTH_LONG).show()
                    Trace.i("play", "插件拒绝: $pluginMsg")
                    return@launch
                }
                // 插件把真实地址封在本机 Go 代理里（127.0.0.1:-1/proxy?url=...），代理在手机上没起，
                // 解出 url 参数直接用真实地址
                val unproxied = unwrapLocalProxy(page)
                if (unproxied != null) {
                    Trace.i("play", "解开本机代理: ${page.take(60)}… -> $unproxied")
                    page = unproxied
                }
                val net = NetUrl.parse(page)
                var headers = net.headers + extra
                var finalUrl = net.url
                var kind = ""
                // 网盘分集标记会被 URL 解析当 fragment 丢掉，这里整段补回去。
                // 不只是 #tvbox_fi=N：115 带 fid/fn，百度分集还带 tvbox_dir，少一段就播错集。
                val fiTag = Regex("#tvbox_[^\\s]+").find(directUrl)?.value
                    ?: Regex("#tvbox_[^\\s]+").find(page)?.value
                if (fiTag != null && !finalUrl.contains("#tvbox_")) finalUrl += fiTag
                Trace.i("play", "page=$finalUrl parse=$parse headers=$headers")

                // 网盘分享链：WebView 嗅探抓不到（唤起原生 App / 鉴权 XHR），
                // 直接用已登录 cookie 走网盘官方 API 转存 + 拿在线播放直链。
                var apiResolved = false
                if (isNetDiskShare(finalUrl)) {
                    onStatus("网盘解析中…")
                    Trace.i("play", "NETDISK try $finalUrl")
                    // 阿里会先把文件转存到自己网盘（只有转存后才是全长），进度回报到状态行
                    val r = NetDiskResolver.resolve(finalUrl) { s ->
                        activity.runOnUiThread { onStatus(s) }
                    }
                    if (r != null && r.url.isNotBlank()) {
                        finalUrl = r.url
                        headers = r.headers
                        kind = "MP4"
                        apiResolved = true
                        Trace.i("play", "NETDISK OK $finalUrl")
                    } else {
                        val why = NetDiskResolver.lastError
                        // 解析器能给整句（比如「分享已失效」）就直接用，别再套「网盘解析失败」前缀
                        val tip = NetDiskResolver.lastTip.ifBlank {
                            if (why.isBlank()) "网盘解析失败" else "网盘解析失败：$why"
                        }
                        onStatus(tip)
                        Toast.makeText(activity, tip, Toast.LENGTH_LONG).show()
                        Trace.i("play", "NETDISK fail $finalUrl why=$why")
                        return@launch
                    }
                }

                // 已经是网盘 API 给的直链，别再丢进 WebView 嗅探
                if (apiResolved) {
                    Trace.i("play", "NETDISK 直链直接起播，跳过嗅探")
                    // 解析成功但仍留了 tip 的只有一种情况：阿里没转存成，拿到的是试看
                    val note = NetDiskResolver.lastTip
                    if (note.isNotBlank()) Toast.makeText(activity, note, Toast.LENGTH_LONG).show()
                } else if (parse != "1" && PlayerEngine.looksDirect(finalUrl)) {
                    // 带签名参数的 CDN 直链（x-signature / auth_key / expires 等）：
                    // 探测用的裸 UA 过不了防盗链，最多白等 30 秒；播放器带原请求头能直接播。
                    val signed = Regex(
                        "[?&](?:x-signature|signature|auth_key|authkey|token|expires|sign)=",
                        RegexOption.IGNORE_CASE,
                    ).containsMatchIn(finalUrl)
                    if (signed) {
                        Trace.i("play", "签名直链，跳过探测直接起播")
                    } else {
                        // 探测：源站常按 UA 区分，okhttp 的 UA 有时直接吃回错误页
                        val chk = probe(finalUrl, headers)
                        kind = chk.kind
                        val noRange = withTimeoutOrNull(10_000) {
                            withContext(Dispatchers.IO) { StreamProbe.check(finalUrl, headers, withRange = false) }
                        }
                        Trace.i("play", "probe1 ${chk.head} | noRange=${noRange?.head}")
                        if (chk.kind !in STREAM_KINDS) {
                            val alt = headers.filterKeys { !it.equals("User-Agent", true) } +
                                ("User-Agent" to PlayerEngine.UA)
                            val chk2 = probe(finalUrl, alt)
                            Trace.i("play", "probe2(ua) ${chk2.head}")
                            if (chk2.kind in STREAM_KINDS) { headers = alt; kind = chk2.kind }
                        }
                    }
                } else {
                    onStatus("解析播放地址…")
                    val sniffed = try {
                        SniffActivity.sniff(activity, finalUrl, headers)
                    } catch (e: Throwable) {
                        null
                    }
                    if (sniffed != null) {
                        finalUrl = sniffed.url
                        headers = headers + sniffed.headers
                    } else if (parse == "1") {
                        onStatus("解析失败，换个来源试试")
                        Toast.makeText(activity, "这个来源需要网页解析，没抓到地址", Toast.LENGTH_LONG).show()
                        return@launch
                    }
                }
                if (!finalUrl.startsWith("http")) {
                    Trace.e("play", "无有效地址: $finalUrl")
                    onStatus("这条线路没有可用地址，换一条线路或来源")
                    Toast.makeText(
                        activity,
                        "这条线路没有可用地址，换一条线路或换个来源",
                        Toast.LENGTH_LONG,
                    ).show()
                    return@launch
                }
                onStatus("播放：$label")
                Trace.i("play", "PLAY $finalUrl headers=$headers")
                launched = true
                onResult(true)
                openPlayer(mobile, finalUrl, label, headers, kind,
                    progId, eps, epNames, epIdx, progBase, nameBase,
                    owner.key, owner.spiderClass.orEmpty(), owner.ext, flag)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Trace.e("play", "解析异常: ${e.message}")
                onStatus("解析失败：${e.message}")
            } finally {
                if (!launched) onResult(false)
            }
        }
        job = j
        j.invokeOnCompletion { if (job === j) job = null }
    }


    private fun openPlayer(
        mobile: Boolean, url: String, label: String,
        headers: Map<String, String>, kind: String,
        progId: String, eps: List<String>, epNames: List<String>, epIdx: Int,
        progBase: String, nameBase: String,
        siteKey: String, spiderClass: String, siteExt: String?, flag: String,
    ) {
        if (mobile) {
            com.cubacupa.mytvbox.mobile.MobilePlayerActivity.open(
                activity, url, label, headers, kind, progId, eps, epNames, epIdx,
                progBase, nameBase, siteKey, spiderClass, siteExt, flag,
            )
        } else {
            PlayerActivity.open(
                activity, url, label, headers, kind, progId, eps, epNames, epIdx,
                progBase, nameBase, siteKey, spiderClass, siteExt, flag,
            )
        }
    }
    private suspend fun probe(url: String, headers: Map<String, String>): StreamProbe.Check =
        withTimeoutOrNull(10_000) {
            withContext(Dispatchers.IO) { StreamProbe.check(url, headers) }
        } ?: StreamProbe.Check("TIMEOUT", "timeout")

    companion object {
        /**
         * 爱新/花卷系插件把网盘分享封成 base64 JSON 当线路地址：
         *   {"a":"quark", "b":"{\"c\":\"54611796d383\", ...}", "c":"original"}
         * 并且要求插件自己配置的网盘 Cookie 才肯解码（playerContent 返回空 list + msg）。
         * App 有自己的登录态，这里直接拆出分享 id 拼成标准分享链，交给 NetDiskResolver。
         * 不是这种封装（普通 URL / 其它格式）返回 null，走原来的流程。
         */
        fun unwrapNetDisk(raw: String): String? {
            if (!raw.startsWith("eyJ")) return null // base64 的 '{"'
            val decoded = try {
                val pad = "=".repeat((4 - raw.length % 4) % 4)
                String(android.util.Base64.decode(raw + pad, android.util.Base64.DEFAULT), Charsets.UTF_8)
            } catch (e: Throwable) {
                return null
            }
            if (!decoded.trimStart().startsWith("{")) return null
            val o = try { org.json.JSONObject(decoded) } catch (e: Throwable) { return null }
            val disk = o.optString("a").lowercase()
            if (disk.isBlank()) return null
            val inner = try { org.json.JSONObject(o.optString("b")) } catch (e: Throwable) { return null }
            return when (disk) {
                "quark" -> {
                    val id = inner.optString("c")
                    if (id.length !in 8..16) null else
                        withFileName("https://pan.quark.cn/s/$id", inner.optString("e"))
                }
                "uc" -> {
                    val id = inner.optString("c")
                    if (id.length !in 8..24) null else
                        withFileName("https://drive.uc.cn/s/$id", inner.optString("e"))
                }
                "baidu" -> {
                    // e 是 surl（去掉前缀 1），f 是提取码
                    val surl = inner.optString("e")
                    val pwd = inner.optString("f")
                    if (surl.isNotBlank() && pwd.isNotBlank())
                        "https://pan.baidu.com/s/1$surl?pwd=$pwd" else null
                }
                // 115：a=分享码 b=提取码 c=文件 cid d=文件名 e=大小
                "pan115", "115" -> {
                    val code = inner.optString("a")
                    val pwd = inner.optString("b")
                    val cid = inner.optString("c")
                    val name = inner.optString("d")
                    if (code.length !in 6..20) null else {
                        val base = "https://115.com/s/$code" + if (pwd.isNotBlank()) "?password=$pwd" else ""
                        // cid 有时对不上登录后列表里的 cid，把文件名也带上做兜底定位
                        val tags = ArrayList<String>()
                        if (cid.isNotBlank()) tags += "tvbox_fid=$cid"
                        if (name.isNotBlank()) tags += "fn=" + java.net.URLEncoder.encode(name, "UTF-8")
                        if (tags.isEmpty()) base else "$base#" + tags.joinToString("&")
                    }
                }
                else -> null
            }
        }

        /** 把封装里的真实文件名带在 URL 上，播放时按名字精确定位，别落到分享里第一个文件 */
        private fun withFileName(base: String, name: String): String =
            if (name.isBlank()) base else "$base#fn=" + java.net.URLEncoder.encode(name, "UTF-8")

        /**
         * 玩偶哥哥这类站把线路地址直接写成网盘 App 的分享码 JSON：
         *   夸克 {"sId":"76e5e2f9aa52","sToken":"...",...}
         *   百度 {"surl":"1QvEIybu2bUvELrKY3Ax2mg","uk":"...",...}
         * 插件拿到后会跳 App、弹二维码（实际起播的是 track.lc.quark.cn 埋点），
         * 这里拆出分享 id 拼成标准分享链，走 App 自己的网盘解析（已登录的 cookie）。
         */
        private fun unwrapShareJson(raw: String): String? {
            val t = raw.trim()
            if (!t.startsWith("{") || !t.endsWith("}")) return null
            val o = try { org.json.JSONObject(t) } catch (e: Throwable) { return null }
            val sid = o.optString("sId")
            if (sid.length in 8..24 && sid.matches(Regex("[0-9a-zA-Z]+"))) {
                return "https://pan.quark.cn/s/$sid"
            }
            val surl = o.optString("surl")
            if (surl.length in 8..40) {
                val s = if (surl.startsWith("1")) surl else "1$surl"
                return "https://pan.baidu.com/s/$s"
            }
            return null
        }

        /**
         * 插件（TVBox/饭太硬系）把真实地址封成本机 Go 代理：
         *   http://127.0.0.1:-1/proxy?do=m3u8&url=https%3A%2F%2F真实地址...&seg=1
         * 代理在手机上没起（端口甚至是 -1），但真实地址就在 url 参数里，解出来直接用。
         * 不是这种本机代理地址返回 null。
         */
        private fun unwrapLocalProxy(raw: String): String? {
            if (!raw.contains("127.0.0.1") && !raw.contains("localhost")) return null
            val q = raw.substringAfter('?', "")
            if (q.isBlank()) return null
            val real = q.split('&').firstOrNull { it.startsWith("url=", true) }?.substringAfter('=')
                ?: return null
            val decoded = try {
                java.net.URLDecoder.decode(real, "UTF-8")
            } catch (e: Throwable) {
                real
            }
            if (!decoded.startsWith("http")) return null
            return decoded
        }

        private val STREAM_KINDS = setOf("HLS", "MP4", "TS")
        private val NET_DISK = Regex(
            "pan\\.baidu\\.com|pan\\.quark\\.cn|drive\\.uc\\.cn|www\\.aliyundrive\\.com|www\\.alipan\\.com" +
                "|pan\\.xunlei\\.com" +
                "|(?:^|//)(?:115cdn\\.com|115\\.com)/s/",
            RegexOption.IGNORE_CASE,
        )
        private fun isNetDiskShare(url: String) = NET_DISK.containsMatchIn(url)

        /** 详情页据此把按钮文案换成「网盘解析中…」：网盘要拆目录、找直链，比直链慢得多 */
        fun isNetDiskUrl(url: String): Boolean = isNetDiskShare(url)
    }
}
