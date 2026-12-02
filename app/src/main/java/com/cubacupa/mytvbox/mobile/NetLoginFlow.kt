package com.cubacupa.mytvbox.mobile

import android.annotation.SuppressLint
import android.graphics.Color
import android.view.Gravity
import android.view.View
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.cubacupa.mytvbox.AliQrLogin
import com.cubacupa.mytvbox.AliToken
import com.cubacupa.mytvbox.BaiduQr
import com.cubacupa.mytvbox.CloudQrLogin
import com.cubacupa.mytvbox.DoubanQrLogin
import com.cubacupa.mytvbox.DoubanStore
import com.cubacupa.mytvbox.LoginHoldService
import com.cubacupa.mytvbox.NetDiskLogin
import com.cubacupa.mytvbox.P115QrPage
import com.cubacupa.mytvbox.R
import com.cubacupa.mytvbox.XlQrPage
import com.cubacupa.mytvbox.XlToken
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * 一家网盘的扫码登录流程：出码 / 轮询 / 过期换码 / 115 的前台保活。
 *
 * 自带一块视图（状态行 + 二维码层 + 藏在下面的 WebView），设置页的风琴式列表
 * 和独立登录页都用它；登录成功后干什么由调用方在 [onLogged] 里决定。
 * 用完必须 [stop]，否则 WebView 与后台轮询会一直留着。
 */
@SuppressLint("SetJavaScriptEnabled")
class NetLoginFlow(
    private val act: AppCompatActivity,
    private val disk: NetDiskLogin.Disk,
    private val qrDp: Int = 200,
    /** 0 = 按二维码高度推算；独立页用 [fillHeight] 撑满剩余空间 */
    private val stageDp: Int = 0,
    private val fillHeight: Boolean = false,
    private val layerColorId: Int = R.color.m_bg,
    /** 状态行左右留白：整页宿主没有卡片内边距，贴边会像被裁掉 */
    private val headPadDp: Int = 0,
    private val onLogged: (NetDiskLogin.Disk) -> Unit,
) {

    val view: LinearLayout
    private val status: TextView
    private val web: WebView
    private val qrImage: ImageView
    private val qrHint: TextView
    private val qrRefresh: TextView
    private val qrLayer: LinearLayout
    private var job: Job? = null
    private var qrGen = 0
    private var paused = false

    private fun dp(v: Int) = MUi.dp(act, v)

    init {
        status = MUi.text(act, "", 12f, R.color.m_text_3).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply { bottomMargin = dp(8) }
            if (headPadDp > 0) setPadding(dp(headPadDp), 0, dp(headPadDp), 0)
        }

        web = WebView(act).apply {
            layoutParams = FrameLayout.LayoutParams(MUi.MATCH, MUi.MATCH)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.userAgentString =
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(v: WebView?, url: String?) {
                    super.onPageFinished(v, url)
                    // 115 页面把码画在 DOM 里，页面一加载完就抠出来画到原生 ImageView
                    if (disk.key == "115") grab115()
                    checkLogin(silent = true)
                }
            }
        }

        qrImage = ImageView(act).apply {
            layoutParams = LinearLayout.LayoutParams(dp(qrDp), dp(qrDp))
            adjustViewBounds = true
            setBackgroundColor(Color.WHITE)
            setPadding(dp(8), dp(8), dp(8), dp(8))
        }
        qrHint = MUi.text(act, "", 13f, R.color.m_text_2).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply { topMargin = dp(14) }
        }
        qrRefresh = MUi.text(act, "刷新二维码", 13f, R.color.m_accent).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, dp(42)).apply { topMargin = dp(8) }
            isClickable = true
            setOnClickListener { start() }
        }
        qrLayer = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = FrameLayout.LayoutParams(MUi.MATCH, MUi.MATCH)
            setPadding(0, dp(10), 0, 0)
            // 115 / 百度的 WebView 要留在底下继续跑，这层挡住它并挡住误触
            setBackgroundColor(MUi.color(act, layerColorId))
            isClickable = true
            visibility = View.GONE
        }
        qrLayer.addView(qrImage)
        qrLayer.addView(qrHint)
        qrLayer.addView(qrRefresh)

        val stage = FrameLayout(act).apply {
            layoutParams = if (fillHeight) {
                LinearLayout.LayoutParams(MUi.MATCH, 0, 1f)
            } else {
                LinearLayout.LayoutParams(MUi.MATCH, dp(if (stageDp > 0) stageDp else qrDp + 96))
            }
        }
        stage.addView(web)
        stage.addView(qrLayer)

        view = LinearLayout(act).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, if (fillHeight) 0 else MUi.WRAP, if (fillHeight) 1f else 0f)
            addView(status)
            addView(stage)
        }

        web.addJavascriptInterface(object {
            @JavascriptInterface
            fun log(tag: String, msg: String) {
                android.util.Log.d("NetDiskQR", "$tag: $msg")
            }

            /** 百度 QR：JS 从 qrbdusslogin 的 JSON 里解析出凭证，回传这里写入 .baidu.com */
            @JavascriptInterface
            fun setBduss(bduss: String, ptoken: String, stoken: String) {
                act.runOnUiThread {
                    if (bduss.isBlank()) return@runOnUiThread
                    val cm = CookieManager.getInstance()
                    for (host in arrayOf("passport.baidu.com", "pan.baidu.com")) {
                        val url = "https://$host/"
                        cm.setCookie(url, "BDUSS=$bduss; Domain=.baidu.com; Path=/")
                        if (ptoken.isNotBlank()) cm.setCookie(url, "PTOKEN=$ptoken; Domain=.baidu.com; Path=/")
                        if (stoken.isNotBlank()) cm.setCookie(url, "STOKEN=$stoken; Domain=.baidu.com; Path=/")
                    }
                    cm.flush()
                    NetDiskLogin.markLoggedIn(act, disk)
                    job?.cancel()
                    web.visibility = View.GONE
                    qrLayer.visibility = View.GONE
                    notifyLogged()
                }
            }

            @JavascriptInterface
            fun done() {
                act.runOnUiThread {
                    NetDiskLogin.markLoggedIn(act, disk)
                    notifyLogged()
                }
            }
        }, "QrDone")
    }

    /** 出码入口：已登录的不用调，调用方先查 [NetLoginActivity.isLogged] */
    fun start() {
        job?.cancel()
        qrGen++
        // 切网盘 / 刷新先把保活停掉，只有 115 需要
        LoginHoldService.stop(act)
        if (NetLoginActivity.isLogged(act, disk)) {
            status.text = "${disk.name}：已登录"
            return
        }
        when (disk.key) {
            NetLoginActivity.DOUBAN_KEY -> {
                showQr()
                startDoubanQr()
            }
            "baidu" -> {
                showWeb()
                status.text = "百度网盘：请用 App 扫码，登录后自动完成"
                web.loadDataWithBaseURL(BaiduQr.BASE, BaiduQr.buildHtml(), "text/html", "utf-8", null)
            }
            "ali" -> {
                showQr()
                startAliQr()
            }
            // 迅雷：官网页面自己出码 / 出表单，由 XlQrPage 按页面形态自己找入口
            "xunlei" -> {
                showWeb()
                status.text = "迅雷网盘：扫码或按页面提示登录"
                web.loadUrl(XlQrPage.LOGIN)
                XlQrPage.focus(web)
                pollWebLogin()
                // 登录成功后网页会把 access_token 写进 localStorage，取回来存下
                for (ms in longArrayOf(8000, 14000, 22000, 35000)) {
                    web.postDelayed({ XlToken.grab(web) }, ms)
                }
            }
            // 115：WebView 在底下跑官网自己的登录轮询，码抠出来放大画在原生视图上
            "115" -> {
                showWeb()
                qrLayer.visibility = View.VISIBLE
                qrImage.setImageBitmap(null)
                qrHint.text = "正在生成二维码…"
                status.text = "115 网盘：用 115 生活 App 扫码登录"
                web.loadUrl(P115QrPage.HOME)
                // 扫码必然要切到 115 App，本 App 一进后台就会被系统冻结，
                // 网页那边的登录轮询跟着停摆 → 钉一个前台服务保命
                LoginHoldService.start(act)
                poll115()
            }
            else -> {
                showQr()
                startCloudQr(disk.key)
            }
        }
    }

    /** 收起 / 换网盘 / 页面销毁时必须调，WebView 与轮询都要收掉 */
    fun stop() {
        job?.cancel()
        job = null
        LoginHoldService.stop(act)
        try {
            web.destroy()
        } catch (_: Throwable) {
        }
    }

    private fun showWeb() {
        web.visibility = View.VISIBLE
        qrLayer.visibility = View.GONE
    }

    private fun showQr() {
        web.visibility = View.GONE
        qrLayer.visibility = View.VISIBLE
    }

    /** 登录成功后交给宿主：这里只改状态，具体收不收页面由调用方决定 */
    private fun notifyLogged() {
        status.text = "${disk.name}：已登录"
        // 回调可能来自 WebView 的 JS 调用栈，宿主会 destroy 这个 WebView，挪到下一帧再通知
        act.window.decorView.post { onLogged(disk) }
    }

    /** 豆瓣：POST qrlogin_code 出码 + 轮询 qrlogin_status，成功后把整段 Cookie 存进 DoubanStore */
    private fun startDoubanQr() {
        status.text = "正在生成二维码…"
        qrHint.text = "正在生成二维码…"
        qrImage.setImageBitmap(null)
        job?.cancel()
        job = act.lifecycleScope.launch {
            val qr = withContext(Dispatchers.IO) { DoubanQrLogin.generate() }
            if (!isActive) return@launch
            if (qr.bitmap == null) {
                qrHint.text = qr.message
                status.text = qr.message
                return@launch
            }
            qrImage.setImageBitmap(qr.bitmap)
            qrHint.text = "请用豆瓣 App 扫一扫，扫码后自动完成"
            status.text = "豆瓣：等待扫码"

            val err = withContext(Dispatchers.IO) { DoubanQrLogin.poll(qr.code) }
            if (!isActive) return@launch
            if (err == null) {
                // cookieString() 必须在 poll 成功后取
                DoubanStore.saveCookie(DoubanQrLogin.cookieString())
                notifyLogged()
            } else {
                qrHint.text = err
                status.text = err
            }
        }
    }

    /** 阿里：本地画码 + 轮询 token，成功后借隐藏 WebView 写 localStorage */
    private fun startAliQr() {
        status.text = "正在生成二维码…"
        qrHint.text = "正在生成二维码…"
        qrImage.setImageBitmap(null)
        job?.cancel()
        job = act.lifecycleScope.launch {
            val qr = withContext(Dispatchers.IO) { AliQrLogin.generate() }
            if (!isActive) return@launch
            if (qr.bitmap == null) {
                qrHint.text = qr.data
                status.text = qr.data
                return@launch
            }
            qrImage.setImageBitmap(qr.bitmap)
            qrHint.text = "请用阿里云盘 App 扫码，扫码后自动完成"
            status.text = "阿里云盘：等待扫码"

            val token = withContext(Dispatchers.IO) { AliQrLogin.poll(qr.data) }
            if (!isActive) return@launch
            if (token == null) {
                qrHint.text = "扫码超时"
                status.text = "扫码超时，请刷新"
                return@launch
            }
            if (!token.trimStart().startsWith("{")) {
                qrHint.text = token
                status.text = token
                return@launch
            }
            // 播放取流走 HTTP + Bearer，凭据存本地就够，不再借网页写 localStorage。
            // 只给 refresh_token 的那种要联网换 access_token，必须离开主线程
            val ok = withContext(Dispatchers.IO) { AliToken.saveJson(token) }
            if (!ok) {
                NetDiskLogin.clear(act, disk)
                qrHint.text = "登录失败，请点「刷新二维码」重试"
                status.text = "阿里云盘：没取到登录凭据，请重新扫码"
                return@launch
            }
            NetDiskLogin.markLoggedIn(act, disk)
            notifyLogged()
        }
    }

    /** 夸克/UC：本地画码 + 后台轮询，全程不碰网页 */
    private fun startCloudQr(key: String) {
        status.text = "正在生成二维码…"
        qrHint.text = "正在生成二维码…"
        qrImage.setImageBitmap(null)
        job?.cancel()
        job = act.lifecycleScope.launch {
            val qr = withContext(Dispatchers.IO) { CloudQrLogin.generate(key) }
            if (!isActive) return@launch
            if (qr.bitmap == null) {
                qrHint.text = qr.text
                status.text = qr.text
                return@launch
            }
            qrImage.setImageBitmap(qr.bitmap)
            qrHint.text = "请用${disk.name} App 扫码，扫码后自动完成"
            status.text = "${disk.name}：等待扫码"

            val err = withContext(Dispatchers.IO) { CloudQrLogin.poll(key, qr.text, qr.requestId) }
            if (!isActive) return@launch
            if (err == null) {
                NetDiskLogin.markLoggedIn(act, disk)
                notifyLogged()
            } else {
                qrHint.text = err
                status.text = err
            }
        }
    }

    /** 迅雷官网登录：SPA 登完不一定跳转，只能盯 cookie */
    private fun pollWebLogin() {
        job?.cancel()
        job = act.lifecycleScope.launch {
            repeat(180) {
                delay(2000)
                if (!isActive) return@launch
                checkLogin(silent = true)
                if (NetLoginActivity.isLogged(act, disk)) {
                    if (disk.key == "xunlei") XlToken.grab(web)
                    return@launch
                }
            }
        }
    }

    /** 把 115 页面里的码抠出来放大画到原生 ImageView，屏幕大小与网页布局无关 */
    private fun grab115() {
        val gen = ++qrGen
        P115QrPage.grab(web) qr@{ bmp ->
            if (gen != qrGen || act.isFinishing || act.isDestroyed) return@qr
            // 页面加载期间可能已经扫码成功，别把状态又盖回「等待扫码」
            if (NetLoginActivity.isLogged(act, disk)) return@qr
            if (bmp == null) {
                // 抠不出来就退回网页本身，至少还能扫，别让人对着空白屏
                qrLayer.visibility = View.GONE
                web.visibility = View.VISIBLE
                status.text = "115 网盘：请直接在页面上扫码"
                return@qr
            }
            qrImage.setImageBitmap(bmp)
            qrHint.text = "用 115 生活 App 扫码，扫完回到本页"
            status.text = "115 网盘：等待扫码"
        }
    }

    /**
     * 115 扫码成功后不会跳页面（就在原地刷成「已登录」），只能自己盯 cookie。
     * 二维码约两分钟失效，但**不能定时整页重载**：用户是拿 115 App 扫屏幕里的码，
     * 重载会换掉 uid，那次确认就落在旧码上白扫了。只有前台盯着屏幕看很久才换一张。
     */
    private fun poll115() {
        job?.cancel()
        job = act.lifecycleScope.launch {
            var ticks = 0
            var shownAt = 0
            var reloads = 0
            while (isActive && ticks < 300) {
                delay(2000)
                ticks++
                if (!isActive) return@launch
                checkLogin(silent = true)
                if (NetLoginActivity.isLogged(act, disk)) {
                    if (disk.key == "xunlei") XlToken.grab(web)
                    return@launch
                }
                if (shownAt == 0 && qrImage.drawable != null) shownAt = ticks
                if (paused) continue
                // 前台盯着超过 4 分钟还没扫，才换一张；最多换两次
                if (shownAt > 0 && ticks - shownAt >= 120 && reloads < 2) {
                    reloads++
                    shownAt = 0
                    qrHint.text = "二维码已过期，正在换新的…"
                    web.reload()
                }
            }
        }
    }

    /** 切到网盘 App 期间置 true，别趁用户不在偷偷换码 */
    fun onHostPause() {
        paused = true
    }

    fun onHostResume() {
        paused = false
        // 从 115 App 切回来：立刻看一眼，扫码成功的话这里就能显示出来
        if (disk.key == "115" && !NetLoginActivity.isLogged(act, disk)) checkLogin(silent = true)
    }

    /** 手动再查一次登录态，独立登录页的「完成」用 */
    fun checkNow() = checkLogin(silent = false)

    private fun checkLogin(silent: Boolean = false) {
        val js = """(function(){
            var c = document.cookie || '';
            var ls = '';
            try { for (var i=0;i<localStorage.length;i++) {
                var k = localStorage.key(i);
                ls += k + '=' + (localStorage.getItem(k)||'') + ';';
            } } catch(e) {}
            return c + '|' + ls;
        })()"""
        try {
            web.evaluateJavascript(js) { raw ->
                val page = raw?.trim('"')?.replace("\\/", "/").orEmpty()
                val jar = try {
                    CookieManager.getInstance().getCookie(disk.home).orEmpty()
                } catch (_: Throwable) {
                    ""
                }
                if (NetDiskLogin.matches(disk, page) || NetDiskLogin.matches(disk, jar)) {
                    NetDiskLogin.markLoggedIn(act, disk)
                    LoginHoldService.stop(act)
                    job?.cancel()
                    web.visibility = View.GONE
                    qrLayer.visibility = View.GONE
                    notifyLogged()
                    if (!silent) Toast.makeText(act, "${disk.name} 已登录", Toast.LENGTH_SHORT).show()
                } else if (!silent) {
                    Toast.makeText(act, "请扫码登录", Toast.LENGTH_SHORT).show()
                }
            }
        } catch (_: Throwable) {
            if (!silent) Toast.makeText(act, "检测失败", Toast.LENGTH_SHORT).show()
        }
    }
}
