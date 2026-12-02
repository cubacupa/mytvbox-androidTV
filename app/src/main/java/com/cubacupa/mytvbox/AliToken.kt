package com.cubacupa.mytvbox

import android.webkit.WebView
import org.json.JSONObject
import org.json.JSONTokener

/**
 * 阿里云盘网页登录成功后，账号凭据写在 localStorage 的 `token` 里：
 * `{ access_token, refresh_token, expires_in, token_type, user_id, default_drive_id, ... }`。
 *
 * 阿里分享视频取流（`get_share_link_video_preview_play_info`）匿名只回清晰度清单、
 * 不回播放地址，必须带 `Authorization: Bearer <access_token>`；所以登录完要把这份凭据存下来。
 */
object AliToken {

    private const val JS = "(function(){" +
        "var v=localStorage.getItem('token')||'';" +
        "try{var o=JSON.parse(v);" +
        "return (o.access_token||'')+'\\t'+(o.refresh_token||'')+'\\t'+(o.expires_in||0)}catch(e){return ''}" +
        "})()"

    /** 扫码成功时拿到的就是 token JSON 本体，直接存；没存下真正的令牌要返回 false，界面别谎报已登录 */
    fun saveJson(json: String): Boolean {
        val o = runCatching { JSONObject(json) }.getOrNull() ?: return false
        val at = o.optString("access_token")
        val rt = o.optString("refresh_token")
        if (at.isBlank()) {
            // 阿里扫码确认时可能只回 refresh_token，用它换一次 access_token 才算真登录
            return NetDiskResolver.saveAliRefresh(rt)
        }
        NetDiskResolver.saveAliToken(
            at,
            rt,
            System.currentTimeMillis() / 1000 + o.optLong("expires_in", 7200L),
        )
        return true
    }

    /** 在当前 WebView 里读 localStorage 里已有的登录态；没登录过回调 false */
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
                NetDiskResolver.saveAliToken(
                    access,
                    parts.getOrNull(1).orEmpty(),
                    System.currentTimeMillis() / 1000 + (parts.getOrNull(2)?.toLongOrNull() ?: 7200L),
                )
                onDone?.invoke(true)
            }
        } catch (_: Throwable) {
            onDone?.invoke(false)
        }
    }
}
