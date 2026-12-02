package com.cubacupa.mytvbox

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.MotionEvent
import android.webkit.WebView

/**
 * 迅雷网页登录页有两种形态，同一份代码都要处理：
 *
 *  - 宽屏（电视）：登录框直接就是二维码登录面板，二维码切换图标在框的右上角。
 *    登录区在第三方注入的 iframe 里，主文档的 elementFromPoint 只会命中 IFRAME 标签，
 *    算不出图标坐标，只能按比例往 WebView 发触摸事件。
 *  - 窄屏（手机）：官网给的是落地页，没有登录框，要先点「登录查看我的云盘」把手机号登录表单
 *    调出来；表单右上角自带扫码入口，点了就换成二维码。
 *
 * 所以先判断当前页面是哪一种，再决定点哪儿；另外官网登录面板写死 400px，手机上比可见宽度宽，
 * 会把表单右侧和扫码入口切掉，顺手收到 100vw。
 */
object XlQrPage {

    const val LOGIN = "https://pan.xunlei.com/login/"

    /**
     * 藏掉宣传图，然后回报形态：
     *  `F` 有登录框（iframe），`C` 窄屏落地页、已点开登录表单，`N` 什么也没找到
     */
    private const val JS_PREP = """(function(){
        var b=document.querySelector('.banner-wrap');
        if(b) b.style.display='none';
        if(document.querySelector('iframe')) return 'F';
        var els=document.querySelectorAll('a,button,div,span');
        for(var i=0;i<els.length;i++){
            var t=(els[i].innerText||'').trim();
            if(t==='登录查看我的云盘'){ els[i].click(); return 'C'; }
        }
        return 'N';
    })()"""

    private const val JS_HIDE_BANNER = """(function(){
        var b=document.querySelector('.banner-wrap');
        if(b) b.style.display='none';
    })()"""

    /** 登录表单弹出来后别让输入框自动抢焦点，否则手机键盘立刻弹起来把表单顶掉一半 */
    private const val JS_BLUR = """(function(){
        var a=document.activeElement;
        if(a&&a.blur) a.blur();
    })()"""

    /**
     * 官网登录面板写死 400px，比手机可见宽度（三百多）宽出一截，
     * 表单右侧「获取验证码」和右上角扫码入口会被屏幕边缘切掉。
     * 直接设内联的 max-width，比插 <style> 稳，SPA 换页也不会丢。
     */
    private const val JS_FIT = """(function(){
        var els=document.querySelectorAll('[class*="xluweb-login"]');
        for(var i=0;i<els.length;i++){
            els[i].style.setProperty('max-width','100vw','important');
            els[i].style.setProperty('box-sizing','border-box','important');
        }
    })()"""

    fun focus(web: WebView) {
        scrolled = false
        val handler = Handler(Looper.getMainLooper())
        // 宽屏才是电视那套（登录框 + 右上角图标）；窄屏是落地页，得靠点「登录查看我的云盘」
        val wide = web.resources.configuration.smallestScreenWidthDp >= 600
        // 页面是异步渲染的，早了点不到；多试几次，每次先看形态再动手
        for (delay in longArrayOf(2500, 4500, 6500)) {
            handler.postDelayed({ step(web, wide) }, delay)
        }
        // 有的机器出码慢，最后再补一次藏宣传图
        handler.postDelayed({
            try {
                web.evaluateJavascript(JS_HIDE_BANNER, null)
                web.evaluateJavascript(JS_FIT, null)
            } catch (_: Throwable) {}
        }, 8500)
    }

    private var scrolled = false

    private fun step(web: WebView, wide: Boolean) {
        if (web.width <= 0 || web.height <= 0) return
        try {
            web.evaluateJavascript(JS_FIT, null)
            web.evaluateJavascript(JS_PREP) { raw ->
                when (raw.orEmpty().trim('"')) {
                    // 登录框右上角的二维码切换图标：电视宽屏实测在 93% / 22% 处。
                    // 窄屏上出现 iframe 说明用户已经自己切到扫码页了，别再去点一下把它切回去
                    "F" -> {
                        if (!wide) return@evaluateJavascript
                        sendTap(web, web.width * 0.93f, web.height * 0.22f)
                        if (!scrolled) {
                            scrolled = true
                            // 宣传图藏掉后上面会空一块，往上滚一段让二维码整块露出来
                            try { web.scrollBy(0, 300) } catch (_: Throwable) {}
                        }
                    }
                    "C" -> web.postDelayed({
                        try { web.evaluateJavascript(JS_BLUR, null) } catch (_: Throwable) {}
                    }, 700)
                }
            }
        } catch (_: Throwable) {
        }
    }

    private fun sendTap(web: WebView, x: Float, y: Float) {
        val cx = x.coerceIn(4f, web.width - 4f)
        val cy = y.coerceIn(4f, web.height - 4f)
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, cx, cy, 0)
        val up = MotionEvent.obtain(now, now + 60, MotionEvent.ACTION_UP, cx, cy, 0)
        web.dispatchTouchEvent(down)
        web.dispatchTouchEvent(up)
        down.recycle()
        up.recycle()
        android.util.Log.d("XlQrPage", "tap $cx,$cy")
    }
}
