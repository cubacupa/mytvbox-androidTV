package com.cubacupa.mytvbox.mobile

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebSettings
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
import com.cubacupa.mytvbox.BaiduQr
import com.cubacupa.mytvbox.ChipFlowLayout
import com.cubacupa.mytvbox.CloudQrLogin
import com.cubacupa.mytvbox.DoubanQrLogin
import com.cubacupa.mytvbox.DoubanStore
import com.cubacupa.mytvbox.LoginHoldService
import com.cubacupa.mytvbox.NetDiskLogin
import com.cubacupa.mytvbox.P115QrPage
import com.cubacupa.mytvbox.R
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Dispatchers
import org.json.JSONObject

/**
 * 网盘扫码登录页：四家全部直出二维码，不加载网盘官网。
 *  - 百度：自建 QR 页（WebView 同源三步，cookie 由 qrbdusslogin 写入）
 *  - 夸克/UC：CloudQrLogin 纯 HTTP 拿 token → 本地 ZXing 画码 → 轮询换 cookie
 *
 * 登录态落到 WebView 进程级 CookieManager，播放页嗅探 WebView 打开分享链时自动带上，
 * 一次登录换源通用。
 */
class NetLoginActivity : AppCompatActivity() {

    companion object {
        private const val KEY = "disk"
        const val DOUBAN_KEY = "douban"
        /** 豆瓣不是网盘，登录态走 DoubanStore，单独造一个 Disk 进登录列表 */
        val DOUBAN_DISK = NetDiskLogin.Disk(DOUBAN_KEY, "豆瓣", "https://www.douban.com/", listOf("dbcl2"))
        val ALL_DISKS get() = NetDiskLogin.DISKS + DOUBAN_DISK

        /** 统一的登录态判断，设置页与登录页共用 */
        fun isLogged(ctx: Context, d: NetDiskLogin.Disk): Boolean =
            if (d.key == DOUBAN_KEY) DoubanStore.hasCookie() else NetDiskLogin.isLoggedIn(ctx, d)
        fun open(ctx: Context, key: String) {
            ctx.startActivity(Intent(ctx, NetLoginActivity::class.java).putExtra(KEY, key))
        }
        fun open(ctx: Context) = open(ctx, NetDiskLogin.DISKS.first().key)
    }

    private lateinit var disk: NetDiskLogin.Disk
    private lateinit var web: WebView
    private lateinit var status: TextView
    private lateinit var chipsBox: ChipFlowLayout
    private lateinit var qrView: LinearLayout
    private lateinit var loggedView: LinearLayout
    private lateinit var qrImage: ImageView
    private lateinit var qrHint: TextView
    private lateinit var qrRefresh: TextView
    private var qrJob: Job? = null
    private var pendingAliToken: String? = null

    private fun isLogged(d: NetDiskLogin.Disk): Boolean = Companion.isLogged(this, d)

    private fun markLogged(d: NetDiskLogin.Disk) {
        if (d.key == DOUBAN_KEY) DoubanStore.saveCookie(DoubanQrLogin.cookieString())
        else NetDiskLogin.markLoggedIn(this, d)
    }

    private fun clearLogged(d: NetDiskLogin.Disk) {
        if (d.key == DOUBAN_KEY) DoubanStore.saveCookie("")
        else NetDiskLogin.clear(this, d)
    }

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val key = intent.getStringExtra(KEY).orEmpty()
        disk = ALL_DISKS.firstOrNull { it.key == key } ?: NetDiskLogin.DISKS.first()

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.setBackgroundColor(MUi.color(this, R.color.m_bg))
        root.addView(MUi.header(this, "豆瓣和网盘登录", back = { finish() },
            action = "完成" to { checkLogin(); finish() }))

        // 六家一行排不下就换行，手机上别硬挤成一条超出屏幕
        chipsBox = ChipFlowLayout(this).apply {
            centerRows = true
            setPadding(MUi.dp(this@NetLoginActivity, 14), MUi.dp(this@NetLoginActivity, 8),
                MUi.dp(this@NetLoginActivity, 14), MUi.dp(this@NetLoginActivity, 2))
        }
        root.addView(chipsBox)

        status = MUi.text(this, "", 12f, R.color.m_text_3).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply {
                setMargins(MUi.dp(this@NetLoginActivity, 14), 0, MUi.dp(this@NetLoginActivity, 14), 0)
            }
        }
        root.addView(status)

        // 内容区：WebView（百度）/ 原生二维码（夸克 UC 阿里）二选一
        val stage = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, 0, 1f)
        }

        web = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(MUi.MATCH, MUi.MATCH)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.userAgentString =
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    // 阿里：token 写进 aliyundrive.com 域的 localStorage
                    pendingAliToken?.let { token ->
                        pendingAliToken = null
                        val js = "(function(){try{" +
                            "localStorage.setItem('token', " + JSONObject.quote(token) + ");" +
                            "}catch(e){}})()"
                        view?.evaluateJavascript(js) {
                            NetDiskLogin.markLoggedIn(this@NetLoginActivity, disk)
                            runOnUiThread {
                                Toast.makeText(this@NetLoginActivity, "阿里云盘已登录", Toast.LENGTH_SHORT).show()
                                finish()
                            }
                        }
                        return
                    }
                    // 115 页面把码画在 DOM 里，页面一加载完就抠出来画到原生 ImageView
                    if (disk.key == "115") grab115()
                    checkLogin(silent = true)
                }
            }
        }
        stage.addView(web)

        // 原生二维码视图
        qrImage = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.dp(this@NetLoginActivity, 260), MUi.dp(this@NetLoginActivity, 260))
            adjustViewBounds = true
            setBackgroundColor(Color.WHITE)
            setPadding(MUi.dp(this@NetLoginActivity, 8), MUi.dp(this@NetLoginActivity, 8),
                MUi.dp(this@NetLoginActivity, 8), MUi.dp(this@NetLoginActivity, 8))
        }
        qrHint = MUi.text(this, "", 13f, R.color.m_text_2).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply {
                topMargin = MUi.dp(this@NetLoginActivity, 16)
            }
        }
        qrRefresh = MUi.text(this, "刷新二维码", 13f, R.color.m_accent).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.dp(this@NetLoginActivity, 44)).apply {
                topMargin = MUi.dp(this@NetLoginActivity, 12)
            }
            isClickable = true
        }
        qrView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            layoutParams = FrameLayout.LayoutParams(MUi.MATCH, MUi.MATCH)
            setPadding(0, MUi.dp(this@NetLoginActivity, 24), 0, 0)
            // 115 的 WebView 要留在底下继续跑登录轮询，这层挡住它并挡住误触
            setBackgroundColor(MUi.color(this@NetLoginActivity, R.color.m_bg))
            isClickable = true
            visibility = View.GONE
        }
        qrView.addView(qrImage)
        qrView.addView(qrHint)
        qrView.addView(qrRefresh)
        stage.addView(qrView)

        // 已登录状态面板：不出码，只提示播放时自动使用；点底部「清除」可重新登录
        loggedView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(MUi.MATCH, MUi.MATCH)
            visibility = View.GONE
        }
        loggedView.addView(MUi.text(this, "✓", 42f, R.color.m_accent).apply {
            gravity = Gravity.CENTER
        })
        loggedView.addView(MUi.text(this, "已登录", 18f, R.color.m_text_2).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply {
                topMargin = MUi.dp(this@NetLoginActivity, 12)
            }
        })
        loggedView.addView(MUi.text(this, "播放网盘分享链时会自动使用当前登录态", 13f, R.color.m_text_3).apply {
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply {
                topMargin = MUi.dp(this@NetLoginActivity, 8)
            }
        })
        stage.addView(loggedView)
        root.addView(stage)

        val clear = MUi.text(this, "清除当前登录", 13f, R.color.m_danger).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.dp(this@NetLoginActivity, 46)).apply {
                gravity = Gravity.CENTER
            }
            gravity = Gravity.CENTER
            isClickable = true
            setOnClickListener {
                clearLogged(disk)
                web.clearCache(true)
                Toast.makeText(this@NetLoginActivity, "已清除 ${disk.name} 登录", Toast.LENGTH_SHORT).show()
                qrJob?.cancel()
                renderChips()
                loadDisk()
            }
        }
        root.addView(clear)
        setContentView(root)

        web.addJavascriptInterface(object {
            @JavascriptInterface
            fun log(tag: String, msg: String) {
                android.util.Log.d("NetDiskQR", "$tag: $msg")
            }

            /** 百度 QR：JS 从 qrbdusslogin 的 JSON 里解析出凭证，回传这里写入 .baidu.com */
            @JavascriptInterface
            fun setBduss(bduss: String, ptoken: String, stoken: String) {
                runOnUiThread {
                    if (bduss.isNotBlank()) {
                        val cm = CookieManager.getInstance()
                        for (host in arrayOf("passport.baidu.com", "pan.baidu.com")) {
                            val url = "https://$host/"
                            cm.setCookie(url, "BDUSS=$bduss; Domain=.baidu.com; Path=/")
                            if (ptoken.isNotBlank()) cm.setCookie(url, "PTOKEN=$ptoken; Domain=.baidu.com; Path=/")
                            if (stoken.isNotBlank()) cm.setCookie(url, "STOKEN=$stoken; Domain=.baidu.com; Path=/")
                        }
                        cm.flush()
                        NetDiskLogin.markLoggedIn(this@NetLoginActivity, disk)
                        // 扫码成功后立刻收掉二维码，别让用户对着旧码再扫
                        qrJob?.cancel()
                        web.visibility = View.GONE
                        qrView.visibility = View.GONE
                        loggedView.visibility = View.VISIBLE
                        status.text = "${disk.name}：已登录，播放时会自动使用"
                    }
                }
            }

            @JavascriptInterface
            fun done() {
                runOnUiThread {
                    NetDiskLogin.markLoggedIn(this@NetLoginActivity, disk)
                    Toast.makeText(this@NetLoginActivity, "百度网盘已登录", Toast.LENGTH_SHORT).show()
                    finish()
                }
            }
        }, "QrDone")

        renderChips()
        loadDisk()
    }

    /** 已登录的直接显示状态，不再出码；未登录才直出二维码 */
    private fun loadDisk() {
        qrJob?.cancel()
        qrGen++
        // 切到别的网盘就把保活停掉，只有 115 需要
        LoginHoldService.stop(this)
        if (isLogged(disk)) {
            web.visibility = View.GONE
            qrView.visibility = View.GONE
            loggedView.visibility = View.VISIBLE
            qrImage.setImageBitmap(null)
            status.text = if (disk.key == DOUBAN_KEY) "豆瓣：已登录，海报与评分会用登录态加载"
                          else "${disk.name}：已登录，播放时会自动使用"
            return
        }
        loggedView.visibility = View.GONE
        when (disk.key) {
            DOUBAN_KEY -> {
                web.visibility = View.GONE
                qrView.visibility = View.VISIBLE
                qrRefresh.setOnClickListener { loadDisk() }
                startDoubanQr()
            }
            "baidu" -> {
                web.visibility = View.VISIBLE
                qrView.visibility = View.GONE
                status.text = "百度网盘：请用 App 扫码，登录后自动完成"
                web.loadDataWithBaseURL(BaiduQr.BASE, BaiduQr.buildHtml(), "text/html", "utf-8", null)
            }
            "ali" -> {
                web.visibility = View.GONE
                qrView.visibility = View.VISIBLE
                qrRefresh.setOnClickListener { loadDisk() }
                startAliQr()
            }
            // 115：WebView 在底下跑官网自己的登录轮询，码抠出来放大画在原生视图上
            "115" -> {
                web.visibility = View.VISIBLE
                qrView.visibility = View.VISIBLE
                qrImage.setImageBitmap(null)
                qrHint.text = "正在生成二维码…"
                qrRefresh.setOnClickListener { loadDisk() }
                status.text = "115 网盘：用 115 生活 App 扫码登录"
                web.loadUrl(P115QrPage.HOME)
                // 扫码必然要切到 115 App，本 App 一进后台就会被系统冻结，
                // 网页那边的登录轮询跟着停摆 → 钉一个前台服务保命
                LoginHoldService.start(this)
                poll115()
            }
            else -> {
                web.visibility = View.GONE
                qrView.visibility = View.VISIBLE
                qrRefresh.setOnClickListener { loadDisk() }
                startCloudQr(disk.key)
            }
        }
    }

    /** 豆瓣：POST qrlogin_code 出码 + 轮询 qrlogin_status，成功后把整段 Cookie 存进 DoubanStore */
    private fun startDoubanQr() {
        status.text = "正在生成二维码…"
        qrHint.text = "正在生成二维码…"
        qrImage.setImageBitmap(null)
        qrJob?.cancel()
        qrJob = lifecycleScope.launch {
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
                markLogged(disk) // cookieString() 必须在 poll 成功后取
                renderChips()
                Toast.makeText(this@NetLoginActivity, "豆瓣已登录", Toast.LENGTH_SHORT).show()
                finish()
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
        qrJob?.cancel()
        qrJob = lifecycleScope.launch {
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
            if (token.startsWith("二维码") || token.startsWith("登录失败")) {
                qrHint.text = token
                status.text = token
                return@launch
            }
            // 借 WebView 在 aliyundrive.com 域写 localStorage["token"]
            pendingAliToken = token
            web.visibility = View.GONE
            web.loadUrl("https://www.aliyundrive.com/sign/in")
        }
    }

    /** 夸克/UC：本地画码 + 后台轮询，全程不碰网页 */
    private fun startCloudQr(key: String) {
        status.text = "正在生成二维码…"
        qrHint.text = "正在生成二维码…"
        qrImage.setImageBitmap(null)
        qrJob?.cancel()
        qrJob = lifecycleScope.launch {
            val qr = withContext(Dispatchers.IO) { CloudQrLogin.generate(key) }
            if (!isActive) return@launch
            if (qr.bitmap == null) {
                qrHint.text = qr.text
                status.text = qr.text
                return@launch
            }
            qrImage.setImageBitmap(qr.bitmap)
            qrHint.text = "请用${disk.name} App 扫码，扫码后自动完成"
            status.text = "${disk.name}：等待扫码（" + if (key == "quark") "夸克" else "UC" + "）"

            val err = withContext(Dispatchers.IO) { CloudQrLogin.poll(key, qr.text, qr.requestId) }
            if (!isActive) return@launch
            if (err == null) {
                markLogged(disk)
                renderChips()
                Toast.makeText(this@NetLoginActivity, "${disk.name} 已登录", Toast.LENGTH_SHORT).show()
                finish()
            } else {
                qrHint.text = err
                status.text = err
            }
        }
    }

    private fun renderChips() {
        chipsBox.removeAllViews()
        for (d in ALL_DISKS) {
            val on = d.key == disk.key
            val label = d.name + if (isLogged(d)) " ✓" else ""
            val chip = MUi.text(this, label, 13f, R.color.m_text_2, bold = on).apply {
                setTextColor(MUi.color(this@NetLoginActivity,
                    if (on) R.color.m_accent else R.color.m_text_2))
                gravity = Gravity.CENTER
                setPadding(MUi.dp(this@NetLoginActivity, 12), 0, MUi.dp(this@NetLoginActivity, 12), 0)
                layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.dp(this@NetLoginActivity, 34))
                background = MUi.round(this@NetLoginActivity,
                    MUi.color(this@NetLoginActivity, if (on) R.color.m_accent_soft else R.color.m_surface),
                    17, MUi.color(this@NetLoginActivity, if (on) R.color.m_accent else R.color.m_line))
                isClickable = true
                setOnClickListener {
                    if (d.key == disk.key) return@setOnClickListener
                    disk = d
                    renderChips()
                    loadDisk()
                }
            }
            chipsBox.addView(chip)
        }
        refreshStatus()
    }

    private fun refreshStatus() {
        if (isLogged(disk)) {
            status.text = if (disk.key == DOUBAN_KEY) "豆瓣：已登录，海报与评分会用登录态加载"
                          else "${disk.name}：已登录，播放时会自动使用"
        }
    }

    /** 刷新一次就作废上一次抠码的回调，避免旧码盖掉新码 */
    private var qrGen = 0

    /** 把 115 页面里的码抠出来放大画到原生 ImageView，屏幕大小与网页布局无关 */
    private fun grab115() {
        val gen = ++qrGen
        P115QrPage.grab(web) qr@{ bmp ->
            if (gen != qrGen || isFinishing || isDestroyed) return@qr
            // 页面加载期间可能已经扫码成功，别把状态又盖回「等待扫码」
            if (isLogged(disk)) return@qr
            if (bmp == null) {
                // 抠不出来就退回网页本身，至少还能扫，别让人对着空白屏
                qrView.visibility = View.GONE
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
     * 二维码约两分钟失效，但**不能定时整页重载**：用户是拿 115 App 扫截图里的码，
     * 重载会换掉 uid，那次确认就落在旧码上白扫了。只有在前台盯着屏幕时，
     * 确认码已经放了很久才换一张。
     */
    private fun poll115() {
        qrJob?.cancel()
        qrJob = lifecycleScope.launch {
            var ticks = 0
            var shownAt = 0
            var reloads = 0
            while (isActive && ticks < 300) {
                delay(2000)
                ticks++
                if (!isActive) return@launch
                // 成功后 checkLogin 里会 cancel 掉本协程
                checkLogin(silent = true)
                if (isLogged(disk)) return@launch
                if (shownAt == 0 && qrImage.drawable != null) shownAt = ticks
                // 前台盯着超过 4 分钟还没扫，才换一张；最多换两次
                if (paused) continue
                if (shownAt > 0 && ticks - shownAt >= 120 && reloads < 2) {
                    reloads++
                    shownAt = 0
                    qrHint.text = "二维码已过期，正在换新的…"
                    web.reload()
                }
            }
        }
    }

    /** 切到 115 App 期间这里是 true，别趁用户不在偷偷换码 */
    private var paused = false

    override fun onPause() {
        paused = true
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        paused = false
        // 从 115 App 切回来：立刻看一眼，扫码成功的话这里就能显示出来
        if (::disk.isInitialized && disk.key == "115" && !isLogged(disk)) checkLogin(silent = true)
    }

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
                    val was = isLogged(disk)
                    markLogged(disk)
                    LoginHoldService.stop(this@NetLoginActivity)
                    qrJob?.cancel()
                    web.visibility = View.GONE
                    qrView.visibility = View.GONE
                    loggedView.visibility = View.VISIBLE
                    status.text = "${disk.name}：已登录，播放时会自动使用"
                    refreshStatus()
                    renderChips()
                    if (!was && !silent) Toast.makeText(this, "${disk.name} 已登录", Toast.LENGTH_SHORT).show()
                } else if (!silent) {
                    Toast.makeText(this, "请扫码登录", Toast.LENGTH_SHORT).show()
                }
            }
        } catch (_: Throwable) {
            if (!silent) Toast.makeText(this, "检测失败", Toast.LENGTH_SHORT).show()
        }
    }

    override fun onDestroy() {
        qrJob?.cancel()
        LoginHoldService.stop(this)
        try {
            web.destroy()
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }
}
