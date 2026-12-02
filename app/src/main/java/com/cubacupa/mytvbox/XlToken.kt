package com.cubacupa.mytvbox

import android.webkit.WebView
import org.json.JSONTokener

/**
 * 迅雷网页登录成功后，账号凭据写在 localStorage 的 `credentials_<clientId>` 里：
 * `{ token_type, access_token, refresh_token, expires_in, sub, user_id, expires_at }`。
 *
 * 迅雷 API 只认 `Authorization: Token <access_token>`，光带 Cookie 会被判成未登录
 * （实测带不带 Cookie 都返回 401 unauthenticated），所以登录页跑完要把这份凭据抠出来存下。
 */
object XlToken {
    const val LOGIN = "https://pan.xunlei.com/login/"

    private const val JS = "(function(){" +
        "for(var i=0;i<localStorage.length;i++){" +
        "var k=localStorage.key(i);" +
        "if(k.indexOf('credentials_')===0){" +
        "var v=localStorage.getItem(k)||'';" +
        "try{var o=JSON.parse(v);" +
        "return (o.access_token||'')+'\\t'+(o.refresh_token||'')+'\\t'+(o.expires_at||0)}catch(e){}" +
        "}}" +
        "return ''})()"

    /** 在当前 WebView 里读凭据并存进 prefs；页面上没登录过就回调 false */
    fun grab(web: WebView, onDone: ((Boolean) -> Unit)? = null) {
        try {
            web.evaluateJavascript(JS) { raw ->
                val s = runCatching { JSONTokener(raw.orEmpty()).nextValue() as? String }
                    .getOrNull().orEmpty()
                val parts = s.split('\t')
                val access = parts.getOrNull(0).orEmpty()
                if (access.isBlank()) {
                    onDone?.invoke(false)
                    return@evaluateJavascript
                }
                val exp = parts.getOrNull(2)?.toLongOrNull() ?: 0L
                NetDiskResolver.saveXunleiToken(access, parts.getOrNull(1).orEmpty(), exp)
                onDone?.invoke(true)
            }
        } catch (_: Throwable) {
            onDone?.invoke(false)
        }
    }
}
