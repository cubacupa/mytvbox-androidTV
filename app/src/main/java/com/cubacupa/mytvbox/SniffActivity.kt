package com.cubacupa.mytvbox

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.ViewGroup
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.TextView
import kotlinx.coroutines.CompletableDeferred
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull

/**
 * 解析嗅探：spider 返回 parse=1 时，url 是一个网页（jx.xxx/?url=...）。
 * 用不可见 WebView 打开，拦截所有网络请求，抓出真正的 m3u8/mp4/flv。
 */
// 用系统 Activity：Manifest 配的是 @android:style/Theme.Black.NoTitleBar.Fullscreen，
// 继承 AppCompatActivity 会在 onCreate 抛「需要 AppCompat 主题」直接崩掉。
class SniffActivity : android.app.Activity() {

    /** 抓取结果：地址 + 从 WebView 带出的鉴权头（网盘在线播放必需） */
    data class Result(val url: String, val headers: Map<String, String>)

    companion object {
        private var pending: CompletableDeferred<Result?>? = null

        /** 返回真实播放地址；失败返回 null */
        suspend fun sniff(ctx: Context, pageUrl: String, headers: Map<String, String> = emptyMap()): Result? {
            if (pending != null) return null
            val d = CompletableDeferred<Result?>()
            pending = d
            val i = Intent(ctx, SniffActivity::class.java).apply {
                putExtra("url", pageUrl)
                if (headers.isNotEmpty()) {
                    putExtra("hk", headers.keys.toTypedArray())
                    putExtra("hv", headers.values.toTypedArray())
                }
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            ctx.startActivity(i)
            val r = withTimeoutOrNull(70_000) { d.await() }
            pending = null
            return r
        }

        private fun isMedia(u: String): Boolean {
            val s = u.lowercase()
            if (s.startsWith("data:") || s.startsWith("blob:")) return false
            val host = try { java.net.URI(s).host.orEmpty() } catch (_: Throwable) { "" }
            // 埋点上报域名（夸克 track.lc.quark.cn/collect 的 title 参数里带 .mp4，曾误判）
            if (host.contains("track.") || host.contains("collect") || host.contains("log.") ||
                host.contains("stat") || host.contains("beacon") || host.contains("analytics") ||
                host.contains("report") || host.contains("metric") || host.contains("monitor")) return false
            // 只看 path 的扩展名，不匹配 query —— query 里的 .mp4 多为文件名/统计参数
            val path = try { java.net.URI(s).path.orEmpty() } catch (_: Throwable) { s }
            return path.endsWith(".m3u8") || path.endsWith(".mp4") || path.endsWith(".flv") ||
                path.endsWith(".ts") || path.endsWith(".mkv") || path.contains("m3u8") ||
                path.endsWith("/video") || path.endsWith("/play")
        }
    }

    private var web: WebView? = null
    private var done = false
    private val doneGuard = AtomicBoolean(false)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val pageUrl = intent.getStringExtra("url").orEmpty()
        val hk = intent.getStringArrayExtra("hk")
        val hv = intent.getStringArrayExtra("hv")
        val headers = HashMap<String, String>()
        if (hk != null && hv != null) for (i in hk.indices) if (i < hv.size) headers[hk[i]] = hv[i]
        if (pageUrl.isBlank()) { finishWith(null, ""); return }

        // 极简遮罩：黑底 + 一行提示，WebView 铺满但在底层
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val webView = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
            )
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.cacheMode = WebSettings.LOAD_NO_CACHE
            settings.userAgentString =
                "Mozilla/5.0 (Linux; Android 11) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(view: WebView?, request: WebResourceRequest?): WebResourceResponse? {
                    val u = request?.url?.toString() ?: return null
                    Trace.i("sniff", "req $u")
                    if (isMedia(u)) finishWith(u, pageUrl)
                    return null
                }

                override fun shouldOverrideUrlLoading(view: WebView?, request: WebResourceRequest?): Boolean = false

                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    // 补一刀：有些页面把地址放在 video 标签 / 全局变量里
                    view?.evaluateJavascript(
                        """(function(){
                            try{ var v=document.querySelectorAll('video,source');
                              for(var i=0;i<v.length;i++){var s=v[i].src||v[i].getAttribute('src');
                                if(s&&/\.(m3u8|mp4|flv)/.test(s)) return s;}
                            }catch(e){}
                            try{ var p=performance.getEntriesByType('resource')||[];
                              for(var i=0;i<p.length;i++){var n=p[i].name||'';
                                if(/\.(m3u8|mp4|flv)/.test(n)) return n;}
                            }catch(e){}
                            return '';
                        })()""",
                    ) { value ->
                        val u = value?.trim('"')?.replace("\\/", "/").orEmpty()
                        Trace.i("sniff", "js $u")
                        if (u.startsWith("http") && isMedia(u)) finishWith(u, pageUrl)
                    }
                }
                override fun onReceivedError(view: WebView?, request: WebResourceRequest?, error: android.webkit.WebResourceError?) {
                    Trace.i("sniff", "err ${request?.url} ${error?.errorCode} ${error?.description}")
                }
            }
            loadUrl(pageUrl, headers)
        }
        root.addView(webView)
        root.addView(
            TextView(this).apply {
                text = "请在页面里点开文件，开始播放后自动接管"
                setTextColor(Color.WHITE)
                textSize = 18f
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
                ).apply { gravity = Gravity.CENTER; topMargin = 40 }
            },
        )
        setContentView(root)
        web = webView

        // 兜底：65 秒还没抓到就退出（网盘分享页要手动点文件夹、加载慢，给足时间）
        MainScope().launch {
            kotlinx.coroutines.delay(66_000)
            if (!done) finishWith(null, pageUrl)
        }
    }

    /** 把媒体所在域的 cookie + 页面 Referer 带回给外部播放器，网盘在线播放的鉴权就靠这两个头 */
    private fun authHeaders(mediaUrl: String, pageUrl: String): Map<String, String> {
        val h = HashMap<String, String>()
        try {
            val host = java.net.URI(mediaUrl).host.orEmpty()
            if (host.isNotBlank()) {
                val cookie = android.webkit.CookieManager.getInstance().getCookie(mediaUrl).orEmpty()
                if (cookie.isNotBlank()) h["Cookie"] = cookie
            }
        } catch (_: Throwable) {
        }
        if (pageUrl.startsWith("http")) h["Referer"] = pageUrl
        return h
    }

    private fun finishWith(url: String?, pageUrl: String) {
        // shouldInterceptRequest 跑在 WebView 工作线程，WebView 方法和 finish()
        // 必须在主线程调用，否则抛 "A WebView method was called on thread 'ThreadPoolForeg'" 直接崩。
        // 同时这个入口会被拦截线程 / JS 回调 / 超时协程并发命中，用 AtomicBoolean 只放行一次。
        if (!doneGuard.compareAndSet(false, true)) return
        runOnUiThread {
            done = true
            val result = if (url.isNullOrBlank()) null else Result(url, authHeaders(url, pageUrl))
            if (url != null) Trace.i("sniff", "HIT $url headers=${result?.headers}")
            pending?.complete(result)
            web?.stopLoading()
            finish()
        }
    }

    override fun onDestroy() {
        web?.destroy()
        web = null
        if (doneGuard.compareAndSet(false, true)) {
            done = true
            pending?.complete(null)
        }
        super.onDestroy()
    }
}
