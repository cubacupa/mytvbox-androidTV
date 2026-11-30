package com.cubacupa.mytvbox

import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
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
                if (clazz != null) {
                    try {
                        val pr = withTimeoutOrNull(15_000) { SpiderEngine.play(clazz, flag, directUrl, owner.ext) }
                        if (pr != null) {
                            if (pr.url.isNotBlank()) page = pr.url
                            parse = pr.parse
                            extra = pr.headers
                        }
                    } catch (e: Throwable) {
                        Trace.e("play", "playerContent 失败: ${e.message}")
                    }
                }

                val net = NetUrl.parse(page)
                var headers = net.headers + extra
                var finalUrl = net.url
                var kind = ""
                // 网盘分集标记（#tvbox_fi=N）会被 URL 解析当 fragment 丢掉，这里补回去
                val fiTag = Regex("#tvbox_fi=\\d+").find(directUrl)?.value
                    ?: Regex("#tvbox_fi=\\d+").find(page)?.value
                if (fiTag != null && !finalUrl.contains("#tvbox_fi=")) finalUrl += fiTag
                Trace.i("play", "page=$finalUrl parse=$parse headers=$headers")

                // 网盘分享链：WebView 嗅探抓不到（唤起原生 App / 鉴权 XHR），
                // 直接用已登录 cookie 走网盘官方 API 转存 + 拿在线播放直链。
                var apiResolved = false
                if (isNetDiskShare(finalUrl)) {
                    onStatus("网盘解析中…")
                    Trace.i("play", "NETDISK try $finalUrl")
                    val r = NetDiskResolver.resolve(finalUrl)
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
                } else if (parse != "1" && PlayerEngine.looksDirect(finalUrl)) {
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
                        else if (chk.kind == "HTML" || chk2.kind == "HTML") {
                            onStatus("解析播放地址…")
                            val sniffed = withTimeoutOrNull(70_000) {
                                SniffActivity.sniff(activity, finalUrl, headers)
                            }
                            if (sniffed != null) {
                                finalUrl = sniffed.url
                                headers = headers + sniffed.headers
                            }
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
        private val STREAM_KINDS = setOf("HLS", "MP4", "TS")
        private val NET_DISK = Regex(
            "pan\\.baidu\\.com|pan\\.quark\\.cn|drive\\.uc\\.cn|www\\.aliyundrive\\.com|www\\.alipan\\.com",
            RegexOption.IGNORE_CASE,
        )
        private fun isNetDiskShare(url: String) = NET_DISK.containsMatchIn(url)
    }
}
