package com.cubacupa.mytvbox

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.SystemClock
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import org.json.JSONTokener
import java.util.concurrent.atomic.AtomicInteger
import kotlin.coroutines.resume

/**
 * Kazumi 的离屏 WebView：XPath 规则站要靠它跑 DOM，纯 XPath / nested 的播放页也要靠它嗅探。
 *
 * 用 1×1 的透明 Dialog 承载 WebView，而不是另开 Activity——Dialog 不会让前台 Activity
 * 走 pause/resume，电视上不会因为一次搜索把列表焦点顶回导航条。
 * 桌面 UA 是硬要求：番剧站按 UA 分流，手机 UA 拿到的是另一套模板，规则 XPath 会全部落空。
 */
object KazumiWeb {

    private val mutex = Mutex()
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private var hostActivity: Activity? = null
    private var dialog: Dialog? = null
    private var web: WebView? = null

    private var pending: CompletableDeferred<String?>? = null
    private var curMode: String = ""
    private var pageUrl: String = ""

    data class SearchHit(val name: String, val href: String, val pic: String)

    /** 搜索页：XPath 圈条目 */
    suspend fun searchPage(
        activity: Activity,
        url: String,
        headers: Map<String, String>,
        list: String,
        name: String,
        href: String,
        pic: String,
        timeoutMs: Long = 14_000,
    ): List<SearchHit> {
        val raw = run(activity, url, headers, "search", timeoutMs) {
            KzJs.search(list, name, href, pic)
        } ?: return emptyList()
        return try {
            val arr = JSONTokener(raw).nextValue() as? org.json.JSONArray ?: return emptyList()
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val h = o.optString("href")
                if (h.isBlank()) return@mapNotNull null
                SearchHit(o.optString("name"), h, o.optString("pic"))
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    data class DetailResult(val lines: List<PlayLine>, val title: String, val pic: String, val desc: String)

    /** 详情页：chapterRoads / chapterResult，顺带把 og 元信息抠出来 */
    suspend fun detailPage(
        activity: Activity,
        url: String,
        roads: String,
        result: String,
        timeoutMs: Long = 16_000,
    ): DetailResult? {
        val raw = run(activity, url, emptyMap(), "detail", timeoutMs) {
            KzJs.detail(roads, result)
        } ?: return null
        val lines = try {
            val arr = JSONTokener(raw).nextValue() as? org.json.JSONArray ?: return null
            val out = mutableListOf<PlayLine>()
            for (i in 0 until arr.length()) {
                val r = arr.optJSONObject(i) ?: continue
                val eps = r.optJSONArray("eps") ?: continue
                val urls = mutableListOf<String>()
                val names = mutableListOf<String>()
                for (j in 0 until eps.length()) {
                    val e = eps.optJSONObject(j) ?: continue
                    val u = e.optString("href")
                    if (u.isBlank()) continue
                    urls += u
                    names += e.optString("name").ifBlank { "第${urls.size}集" }
                }
                if (urls.isNotEmpty()) {
                    out += PlayLine(r.optString("name").ifBlank { "线路${out.size + 1}" }, urls, names)
                }
            }
            out
        } catch (_: Throwable) {
            return null
        }
        val meta = run(activity, url, emptyMap(), "meta", 6_000) { KzJs.meta() }
        val title = metaOf(meta, "title")
        val pic = metaOf(meta, "pic")
        val desc = metaOf(meta, "desc")
        return DetailResult(lines, title, pic, desc)
    }

    private fun metaOf(raw: String?, key: String): String = try {
        if (raw.isNullOrBlank()) "" else JSONTokener(raw).nextValue()
            .let { (it as? JSONObject)?.optString(key).orEmpty() }
    } catch (_: Throwable) {
        ""
    }

    data class Sniffed(val url: String, val referer: String)

    /** 播放页嗅探：URL 拦截 + video/performance 扫描，带回 Referer */
    suspend fun sniff(
        activity: Activity,
        url: String,
        headers: Map<String, String> = emptyMap(),
        timeoutMs: Long = 12_000,
    ): Sniffed? {
        val raw = run(activity, url, headers, "sniff", timeoutMs) { KzJs.sniff() } ?: return null
        return try {
            val o = JSONTokener(raw).nextValue() as? JSONObject ?: return null
            val u = o.optString("url")
            if (u.isBlank()) null else Sniffed(u, o.optString("referer"))
        } catch (_: Throwable) {
            null
        }
    }

    /** 所有操作串行：同一时间只跑一个页面 */
    private suspend fun run(
        activity: Activity,
        url: String,
        headers: Map<String, String>,
        mode: String,
        timeoutMs: Long,
        js: () -> String,
    ): String? = mutex.withLock {
        val marked = reqSeq.incrementAndGet()
        val d = CompletableDeferred<String?>()
        pending = d
        curMode = mode
        pageUrl = url
        val wv = withContext(Dispatchers.Main) { obtain(activity, marked) }
        if (wv == null) {
            pending = null
            return@withLock null
        }
        val script = js()
        withContext(Dispatchers.Main) {
            wv.stopLoading()
            wv.loadUrl(url, headers)
            scope.launch { poll(wv, script, mode, timeoutMs, marked) }
        }
        val r = withTimeoutOrNull(timeoutMs + 8_000) { d.await() }
        pending = null
        curMode = ""
        r
    }

    private val reqSeq = AtomicInteger(0)
    @Volatile private var curSeq = 0

    private suspend fun poll(wv: WebView, script: String, mode: String, timeoutMs: Long, seq: Int) {
        val t0 = SystemClock.elapsedRealtime()
        while (curSeq == seq && pending?.isActive == true) {
            delay(800)
            if (curSeq != seq) return
            if (SystemClock.elapsedRealtime() - t0 > timeoutMs) {
                finish(null)
                return
            }
            if (mode == "sniff") muteMedia(wv)
            val raw = eval(wv, script)
            if (!empty(mode, raw)) {
                finish(raw)
                return
            }
        }
    }

    private fun muteMedia(wv: WebView) {
        wv.evaluateJavascript(
            "(function(){try{var v=document.querySelectorAll('video,audio');" +
                "for(var i=0;i<v.length;i++){v[i].muted=true;v[i].volume=0;}}catch(e){}})()",
            null,
        )
    }

    private suspend fun eval(wv: WebView, js: String): String? = withTimeoutOrNull(4_000) {
        suspendCancellableCoroutine { cont ->
            try {
                wv.evaluateJavascript(js) { v -> cont.resume(unquote(v)) }
            } catch (_: Throwable) {
                cont.resume(null)
            }
        }
    }

    private fun unquote(v: String?): String? {
        if (v == null || v == "null") return null
        return try {
            when (val any = JSONTokener(v).nextValue()) {
                is String -> any
                null -> null
                else -> any.toString()
            }
        } catch (_: Throwable) {
            null
        }
    }

    /** 结果算不算「拿到了」：数组空、对象空都继续轮询 */
    private fun empty(mode: String, raw: String?): Boolean {
        if (raw.isNullOrBlank()) return true
        val s = raw.trim()
        if (s == "[]" || s == "null" || s == "{}") return true
        return when (mode) {
            "meta" -> s.contains("\"title\":\"\"") && s.contains("\"desc\":\"\"")
            "sniff" -> !s.contains("\"url\":\"http")
            else -> s.length <= 2
        }
    }

    private fun finish(raw: String?) {
        pending?.complete(raw)
    }

    private fun obtain(activity: Activity, seq: Int): WebView? {
        curSeq = seq
        val old = hostActivity
        if (old === activity && web != null && dialog?.isShowing == true) return web
        dismiss()
        if (activity.isFinishing || activity.isDestroyed) return null
        val wv = WebView(activity).apply {
            layoutParams = ViewGroup.LayoutParams(2, 2)
            setBackgroundColor(Color.TRANSPARENT)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.mediaPlaybackRequiresUserGesture = false
            settings.mixedContentMode = WebSettings.MIXED_CONTENT_ALWAYS_ALLOW
            settings.cacheMode = WebSettings.LOAD_DEFAULT
            settings.userAgentString = KzHttp.UA
            webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?,
                ): WebResourceResponse? {
                    if (curMode == "sniff") {
                        val u = request?.url?.toString().orEmpty()
                        if (isMedia(u)) {
                            val o = JSONObject()
                                .put("url", u)
                                .put("referer", pageUrl)
                            finish(o.toString())
                        }
                    }
                    return null
                }

                override fun onPageStarted(view: WebView?, url: String?, favicon: android.graphics.Bitmap?) {
                    super.onPageStarted(view, url, favicon)
                    if (!url.isNullOrBlank()) pageUrl = url
                }
            }
        }
        val dlg = Dialog(activity, android.R.style.Theme_Translucent_NoTitleBar)
        dlg.setContentView(wv)
        dlg.setCancelable(false)
        dlg.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            addFlags(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE)
            setGravity(Gravity.TOP or Gravity.START)
            setLayout(2, 2)
            attributes = attributes.apply {
                x = 0
                y = 0
                alpha = 0.01f
            }
        }
        try {
            dlg.show()
        } catch (_: Throwable) {
            return null
        }
        hostActivity = activity
        dialog = dlg
        web = wv
        return wv
    }

    private fun dismiss() {
        try {
            dialog?.dismiss()
        } catch (_: Throwable) {
        }
        try {
            web?.destroy()
        } catch (_: Throwable) {
        }
        dialog = null
        web = null
        hostActivity = null
    }

    private fun isMedia(u: String): Boolean {
        val s = u.lowercase()
        if (s.startsWith("data:") || s.startsWith("blob:")) return false
        return s.contains(".m3u8") || s.contains(".mp4") || s.contains(".flv") ||
            s.contains(".ts?") || s.endsWith(".ts")
    }
}

/** 注入页面的 JS 片段。注意这里全是原生字符串，不要出现 Kotlin 的 $ 模板 */
internal object KzJs {

    private const val HELPERS = """
function __q(xp,root){
  try{
    var r=document.evaluate(xp,root||document,null,XPathResult.ORDERED_NODE_SNAPSHOT_TYPE,null);
    var a=[];for(var i=0;i<r.snapshotLength;i++)a.push(r.snapshotItem(i));return a;
  }catch(e){return [];}
}
function __rel(xp){
  if(!xp)return '.';
  if(xp.indexOf('./')===0)return xp;
  if(xp.indexOf('.//')===0)return xp;
  if(xp.indexOf('//')===0)return '.'+xp;
  if(xp.charAt(0)==='/')return xp;
  return './'+xp;
}
function __top(xp){
  var a=__q(__rel(xp));
  if(a.length)return a;
  return __q(xp);
}
function __txt(n){
  if(!n)return '';
  var t=(n.textContent||'').replace(/\s+/g,' ').trim();
  if(t)return t;
  var a=n.getAttribute&&(n.getAttribute('title')||n.getAttribute('alt'));
  return a?a.trim():'';
}
function __href(n){
  if(!n)return '';
  if(n.getAttribute&&n.getAttribute('href'))return n.getAttribute('href');
  var a=n.querySelector?n.querySelector('a[href]'):null;
  return a?(a.getAttribute('href')||''):'';
}
function __abs(u){
  try{return new URL(u,location.href).href}catch(e){return u||''}
}
var __PH=/(placeholder|loading|lazy|blank|nopic|no[_-]?pic|default|^data:)/i;
function __pic(n){
  if(!n)return '';
  var c=[];
  var el=n.tagName==='IMG'?n:(n.querySelector?n.querySelector('img'):null);
  if(el)c=[el.getAttribute('data-src'),el.getAttribute('data-original'),el.getAttribute('data-lazy-src'),el.getAttribute('src')];
  if(!c.length&&n.getAttribute)c=[n.getAttribute('src'),n.getAttribute('data-src')];
  var first='';
  for(var i=0;i<c.length;i++){var v=c[i];if(!v)continue;if(!first)first=v;if(__PH.test(v))continue;return v;}
  return first;
}
"""

    private fun q(s: String): String = JSONObject.quote(s)

    fun search(list: String, name: String, href: String, pic: String): String = """
(function(){
$HELPERS
var out=[];
var items=__top(${q(list)});
for(var i=0;i<items.length;i++){
  var n=items[i];
  var nm='';
  if(${q(name)}){
    var cs=__q(__rel(${q(name)}),n);
    for(var k=0;k<cs.length;k++){var t=__txt(cs[k]);if(t){nm=t;break;}}
  }
  if(!nm)nm=__txt(n);
  var h='';
  if(${q(href)}){
    var hs=__q(__rel(${q(href)}),n);
    for(var k=0;k<hs.length;k++){var v=__href(hs[k]);if(v){h=v;break;}}
  }
  if(!h)h=__href(n);
  var p='';
  if(${q(pic)}){
    var ps=__q(__rel(${q(pic)}),n);
    for(var k=0;k<ps.length;k++){var v=__pic(ps[k]);if(v){p=v;break;}}
  }
  out.push({name:nm,href:__abs(h),pic:p?__abs(p):''});
}
return JSON.stringify(out);
})()
"""

    fun detail(roads: String, result: String): String = """
(function(){
$HELPERS
var rs=__top(${q(roads)});
var out=[];
for(var i=0;i<rs.length;i++){
  var r=rs[i];
  var nm='';
  if(r.getAttribute)nm=r.getAttribute('data-name')||'';
  if(!nm){
    var hd=r.querySelector?r.querySelector('h1,h2,h3,h4,h5,.title,.name,.road-name'):null;
    nm=hd?__txt(hd):'';
  }
  nm=(nm||'').replace(/\s+/g,'').slice(0,12);
  if(!nm)nm='线路'+(i+1);
  var links=__q(__rel(${q(result)}),r);
  if(!links.length)links=__q('.//a[@href]',r);
  var eps=[];
  for(var k=0;k<links.length;k++){
    var a=links[k];
    var h=__href(a);
    if(!h)continue;
    var t=__txt(a);
    if(!t)t='第'+(eps.length+1)+'集';
    eps.push({name:t,href:__abs(h)});
  }
  if(eps.length)out.push({name:nm,eps:eps});
}
return JSON.stringify(out);
})()
"""

    fun meta(): String = """
(function(){
$HELPERS
function m(sel){try{var e=document.querySelector(sel);return e?(e.getAttribute('content')||'').trim():''}catch(x){return ''}}
var t=m('meta[property="og:title"]')||m('meta[name="og:title"]')||(document.title||'');
var d=m('meta[property="og:description"]')||m('meta[name="description"]');
var p=m('meta[property="og:image"]')||m('meta[name="og:image"]');
if(p)p=__abs(p);
return JSON.stringify({title:t,desc:d,pic:p});
})()
"""

    fun sniff(): String = """
(function(){
var out=[];
function add(u){
  if(!u)return;
  if(!/\.(m3u8|mp4|flv|ts)(\?|$)/i.test(u)&&!/m3u8/i.test(u))return;
  for(var i=0;i<out.length;i++)if(out[i]===u)return;
  out.push(u);
}
try{var v=document.querySelectorAll('video,source');
  for(var i=0;i<v.length;i++){add(v[i].currentSrc||v[i].src||v[i].getAttribute('src'));}}catch(e){}
try{var ps=performance.getEntriesByType('resource')||[];
  for(var i=0;i<ps.length;i++)add(ps[i].name);}catch(e){}
try{var g=window.player_aaaa;if(g&&g.url)add(g.url);}catch(e){}
return JSON.stringify(out.length?{url:out[0],referer:location.href}:null);
})()
"""
}
