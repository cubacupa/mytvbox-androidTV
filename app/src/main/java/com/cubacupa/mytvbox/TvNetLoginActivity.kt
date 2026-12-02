package com.cubacupa.mytvbox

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
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.cubacupa.mytvbox.mobile.NetLoginActivity
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * 电视端「豆瓣和网盘登录」：电视出二维码，用手机 App 的实时相机扫（两台设备，
 * 豆瓣禁止相册截图识别，所以电视显示 + 手机扫正好满足）。登录态落 [CookieManager]
 * 与 [DoubanStore]，和手机端共用——单 APK，一次登录两端都认。
 *
 * 协议全部复用：百度 [BaiduQr]（WebView 同源三步）、夸克/UC [CloudQrLogin]、阿里
 * [AliQrLogin]、豆瓣 [DoubanQrLogin]。五家入口复用 [NetLoginActivity.ALL_DISKS]。
 */
class TvNetLoginActivity : AppCompatActivity() {

    companion object {
        private const val KEY = "disk"
        private const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        fun open(ctx: Context) {
            ctx.startActivity(Intent(ctx, TvNetLoginActivity::class.java))
        }
        fun open(ctx: Context, key: String) {
            ctx.startActivity(Intent(ctx, TvNetLoginActivity::class.java).putExtra(KEY, key))
        }
    }

    private lateinit var disk: NetDiskLogin.Disk
    private lateinit var web: WebView
    private lateinit var status: TextView
    private lateinit var chipsBox: ChipFlowLayout
    private lateinit var qrImage: ImageView
    private lateinit var qrHint: TextView
    private lateinit var qrRefresh: TextView
    private lateinit var qrView: LinearLayout
    private lateinit var loggedView: LinearLayout
    private var qrJob: Job? = null

    /**
     * 关闭与返回一律回设置页：从详情页进来的也一样，不让 WebView 的回退历史截胡。
     * 不能只 finish()——设置页在堆栈里被回收时，finish 会直接落回首页点播。
     */
    private fun closeToSettings() {
        startActivity(Intent(this, SettingsActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
        })
        finish()
        overridePendingTransition(0, 0)
    }

    override fun onBackPressed() = closeToSettings()

    private fun isLogged(d: NetDiskLogin.Disk) = NetLoginActivity.isLogged(this, d)
    private fun markLogged(d: NetDiskLogin.Disk) {
        if (d.key == NetLoginActivity.DOUBAN_KEY) DoubanStore.saveCookie(DoubanQrLogin.cookieString())
        else NetDiskLogin.markLoggedIn(this, d)
    }
    private fun clearLogged(d: NetDiskLogin.Disk) {
        if (d.key == NetLoginActivity.DOUBAN_KEY) DoubanStore.saveCookie("")
        else NetDiskLogin.clear(this, d)
    }
    private fun dp(v: Int) = (v * resources.displayMetrics.density).toInt()

    @SuppressLint("SetJavaScriptEnabled")
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // 这台盒子的 autofill 服务是 null：WebView 切可见性 / 页面退出时
        // notifyViewVisibilityChanged 会直接 NPE 崩掉。本页没有原生输入框，整页关掉 autofill。
        if (android.os.Build.VERSION.SDK_INT >= 26) {
            runCatching {
                getSystemService(android.view.autofill.AutofillManager::class.java)
                    ?.disableAutofillServices()
            }
        }
        val key = intent.getStringExtra(KEY).orEmpty()
        disk = NetLoginActivity.ALL_DISKS.firstOrNull { it.key == key }
            ?: NetLoginActivity.ALL_DISKS.first()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setBackgroundColor(ContextCompat.getColor(this@TvNetLoginActivity, R.color.bg_root))
        }
        // 顶部：标题居中，关闭按钮固定在左边（沿用其它二级页的惯例）
        val header = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        header.addView(TextView(this).apply {
            text = "豆瓣和网盘登录"
            textSize = 28f
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(this@TvNetLoginActivity, R.color.text_primary))
            setPadding(dp(28), dp(18), dp(28), dp(6))
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            layoutParams = FrameLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT)
        })
        header.addView(TextView(this).apply {
            text = "✕ 关闭"
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(this@TvNetLoginActivity, R.color.text_body))
            background = ContextCompat.getDrawable(this@TvNetLoginActivity, R.drawable.btn_ghost_bg)
            setPadding(dp(14), dp(6), dp(14), dp(6))
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                marginStart = dp(24)
            }
            isClickable = true
            isFocusable = true
            setOnClickListener { closeToSettings() }
        })
        root.addView(header)
        root.addView(TextView(this).apply {
            text = "电视显示二维码，用手机对应 App 扫码登录"
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(this@TvNetLoginActivity, R.color.text_dim))
            setPadding(dp(28), 0, dp(28), dp(10))
            layoutParams = LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT)
        })

        // 网盘 chip：一行排不下就换行，别硬挤成一条超出屏幕
        chipsBox = ChipFlowLayout(this).apply {
            centerRows = true
            setPadding(dp(28), 0, dp(28), dp(10))
            layoutParams = LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        root.addView(chipsBox)

        status = TextView(this).apply {
            textSize = 13f
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(this@TvNetLoginActivity, R.color.accent_text))
            layoutParams = LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6)
            }
        }
        root.addView(status)

        // 舞台：WebView（百度）/ 原生二维码 / 已登录，三选一
        val stage = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(MATCH, 0, 1f)
        }

        web = WebView(this).apply {
            layoutParams = FrameLayout.LayoutParams(MATCH, MATCH)
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            // 这台盒子的 autofill 服务是坏的：WebView 切可见性时会在
            // notifyViewVisibilityChanged 里 NPE（IAutoFillManager 为 null），直接退出 autofill
            if (android.os.Build.VERSION.SDK_INT >= 26) {
                importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO_EXCLUDE_DESCENDANTS
            }
            settings.userAgentString =
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/122.0.0.0 Safari/537.36"
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(view: WebView?, url: String?) {
                    super.onPageFinished(view, url)
                    // 115 页面把码画在 DOM 里，页面一加载完就抠出来画到原生 ImageView
                    if (disk.key == "115") grab115()
                    checkLogin(silent = true)
                }
            }
        }
        stage.addView(web)

        qrImage = ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(260), dp(260)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
            }
            adjustViewBounds = true
            setBackgroundColor(Color.WHITE)
            setPadding(dp(10), dp(10), dp(10), dp(10))
        }
        qrHint = TextView(this).apply {
            textSize = 15f
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(this@TvNetLoginActivity, R.color.text_body))
            layoutParams = LinearLayout.LayoutParams(MATCH, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(18)
            }
        }
        qrRefresh = TextView(this).apply {
            text = "刷新二维码"
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(this@TvNetLoginActivity, R.color.accent_text))
            background = ContextCompat.getDrawable(this@TvNetLoginActivity, R.drawable.btn_ghost_bg)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(38)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = dp(18)
            }
            isClickable = true
            isFocusable = true
        }
        qrView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(MATCH, MATCH)
            // 115 的 WebView 要留在底下继续跑登录轮询，这层得挡住它
            setBackgroundColor(ContextCompat.getColor(this@TvNetLoginActivity, R.color.bg_root))
            visibility = View.GONE
        }
        qrView.addView(qrImage)
        qrView.addView(qrHint)
        qrView.addView(qrRefresh)
        stage.addView(qrView)

        loggedView = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(MATCH, MATCH)
            visibility = View.GONE
        }
        loggedView.addView(TextView(this).apply {
            text = "✓"
            textSize = 48f
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(this@TvNetLoginActivity, R.color.green_ok))
        })
        loggedView.addView(TextView(this).apply {
            text = "已登录"
            textSize = 22f
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(this@TvNetLoginActivity, R.color.text_body))
            setPadding(0, dp(12), 0, 0)
        })
        loggedView.addView(TextView(this).apply {
            text = "播放分享链时会自动使用当前登录态"
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(this@TvNetLoginActivity, R.color.text_dim))
            setPadding(0, dp(8), 0, 0)
        })
        loggedView.addView(TextView(this).apply {
            text = "清除登录"
            textSize = 14f
            gravity = Gravity.CENTER
            setTextColor(ContextCompat.getColor(this@TvNetLoginActivity, R.color.bad_text))
            background = ContextCompat.getDrawable(this@TvNetLoginActivity, R.drawable.btn_ghost_bg)
            setPadding(dp(14), dp(6), dp(14), dp(6))
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                topMargin = dp(28)
            }
            isClickable = true
            isFocusable = true
            setOnClickListener {
                clearLogged(disk)
                web.clearCache(true)
                Toast.makeText(this@TvNetLoginActivity, "已清除 ${disk.name} 登录", Toast.LENGTH_SHORT).show()
                qrJob?.cancel()
                renderChips()
                loadDisk()
            }
        })
        stage.addView(loggedView)
        root.addView(stage)

        setContentView(root)

        web.addJavascriptInterface(object {
            @JavascriptInterface
            fun log(tag: String, msg: String) {
                android.util.Log.d("TvNetQR", "$tag: $msg")
            }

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
                        NetDiskLogin.markLoggedIn(this@TvNetLoginActivity, disk)
                        qrJob?.cancel()
                        web.visibility = View.GONE
                        qrView.visibility = View.GONE
                        loggedView.visibility = View.VISIBLE
                        status.text = "百度网盘：已登录"
                        renderChips()
                    }
                }
            }

            @JavascriptInterface
            fun done() {
                runOnUiThread {
                    NetDiskLogin.markLoggedIn(this@TvNetLoginActivity, disk)
                    Toast.makeText(this@TvNetLoginActivity, "百度网盘已登录", Toast.LENGTH_SHORT).show()
                    renderChips()
                    loadDisk()
                }
            }
        }, "QrDone")

        renderChips()
        loadDisk()
    }

    /** 已登录的直接显示状态，不再出码 */
    private fun loadDisk() {
        qrJob?.cancel()
        qrGen++
        if (isLogged(disk)) {
            web.visibility = View.GONE
            qrView.visibility = View.GONE
            loggedView.visibility = View.VISIBLE
            qrImage.setImageBitmap(null)
            status.text = if (disk.key == NetLoginActivity.DOUBAN_KEY)
                "豆瓣：已登录，海报与评分会用登录态加载"
            else "${disk.name}：已登录，播放时会自动使用"
            // 已登录时不再加载网页：WebView 里带表单的页面参与 autofill，
            // 在这台盒子上切可见性会触发系统 NPE。凭据在登录成功那一刻已经取到了。
            return
        }
        loggedView.visibility = View.GONE
        web.isFocusable = true
        when (disk.key) {
            NetLoginActivity.DOUBAN_KEY -> {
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
            // 迅雷：官网页面自己出码，自动切到扫码页并把登录框居中
            "xunlei" -> {
                web.visibility = View.VISIBLE
                web.isFocusable = false
                qrView.visibility = View.GONE
                status.text = "迅雷网盘：用手机扫码登录"
                web.loadUrl(XlQrPage.LOGIN)
                XlQrPage.focus(web)
                pollWebLogin()
                // 登录成功后网页会把 access_token 写进 localStorage，取回来存下
                web.postDelayed({ XlToken.grab(web) }, 8000)
                web.postDelayed({ XlToken.grab(web) }, 14000)
            }
            // 115：WebView 在底下跑官网自己的登录轮询，码抠出来放大画在原生视图上
            "115" -> {
                web.visibility = View.VISIBLE
                web.isFocusable = false
                qrView.visibility = View.VISIBLE
                qrImage.setImageBitmap(null)
                qrHint.text = "正在生成二维码…"
                qrRefresh.setOnClickListener { loadDisk() }
                status.text = "115 网盘：用 115 生活 App 扫码登录"
                web.loadUrl(P115QrPage.HOME)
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
                markLogged(disk)
                renderChips()
                Toast.makeText(this@TvNetLoginActivity, "豆瓣已登录", Toast.LENGTH_SHORT).show()
                loadDisk()
            } else {
                qrHint.text = err
                status.text = err
            }
        }
    }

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
            // 只有真拿到 JSON 凭据才算成功，其它都是错误文案（过期/超时/没挖到凭据）
            if (!token.trimStart().startsWith("{")) {
                qrHint.text = token
                status.text = token
                return@launch
            }
            // 播放取流走 HTTP + Bearer，凭据存本地就够，不必再借网页写 localStorage。
            // 只给 refresh_token 的那种要联网换 access_token，必须离开主线程
            val ok = withContext(Dispatchers.IO) { AliToken.saveJson(token) }
            if (!ok) {
                NetDiskLogin.clear(this@TvNetLoginActivity, disk)
                qrHint.text = "登录失败，请点「刷新二维码」重试"
                status.text = "阿里云盘：没取到登录凭据，请重新扫码"
                return@launch
            }
            NetDiskLogin.markLoggedIn(this@TvNetLoginActivity, disk)
            Toast.makeText(this@TvNetLoginActivity, "阿里云盘已登录", Toast.LENGTH_SHORT).show()
            renderChips()
            loadDisk()
        }
    }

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
            status.text = "${disk.name}：等待扫码"
            val err = withContext(Dispatchers.IO) { CloudQrLogin.poll(key, qr.text, qr.requestId) }
            if (!isActive) return@launch
            if (err == null) {
                markLogged(disk)
                renderChips()
                Toast.makeText(this@TvNetLoginActivity, "${disk.name} 已登录", Toast.LENGTH_SHORT).show()
                loadDisk()
            } else {
                qrHint.text = err
                status.text = err
            }
        }
    }

    private fun renderChips() {
        chipsBox.removeAllViews()
        for (d in NetLoginActivity.ALL_DISKS) {
            val on = d.key == disk.key
            val label = d.name + if (isLogged(d)) " ✓" else ""
            val chip = TextView(this).apply {
                text = label
                textSize = 15f
                gravity = Gravity.CENTER
                setTextColor(ContextCompat.getColor(this@TvNetLoginActivity,
                    if (on) R.color.on_accent else R.color.text_body))
                typeface = if (on) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
                background = ContextCompat.getDrawable(this@TvNetLoginActivity,
                    if (on) R.drawable.btn_play_bg else R.drawable.btn_ghost_bg)
                setPadding(dp(18), 0, dp(18), 0)
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, dp(38))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    if (d.key == disk.key) return@setOnClickListener
                    disk = d
                    renderChips()
                    loadDisk()
                    chipsBox.post {
                        chipsBox.findViewWithTag<View>(d.key)?.requestFocus()
                    }
                }
                tag = d.key
            }
            chipsBox.addView(chip)
        }
        refreshStatus()
    }

    private fun refreshStatus() {
        if (isLogged(disk)) {
            status.text = if (disk.key == NetLoginActivity.DOUBAN_KEY)
                "豆瓣：已登录，海报与评分会用登录态加载"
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
                web.isFocusable = true
                status.text = "115 网盘：请直接在页面上扫码"
                return@qr
            }
            qrImage.setImageBitmap(bmp)
            qrHint.text = "请用 115 生活 App 扫码，登录后自动完成"
            status.text = "115 网盘：等待扫码"
        }
    }

    /** 迅雷官网登录：SPA 登完不一定跳转，只能盯 cookie */
    private fun pollWebLogin() {
        qrJob?.cancel()
        qrJob = lifecycleScope.launch {
            repeat(180) {
                delay(2000)
                if (!isActive) return@launch
                checkLogin(silent = true)
                if (isLogged(disk)) {
                    // 登录成功后网页会把 access_token 写进 localStorage，顺手取回来
                    if (disk.key == "xunlei") XlToken.grab(web)
                    return@launch
                }
            }
        }
    }

    /**
     * 115 扫码成功后不会跳页面（就在原地刷成「已登录」），只能自己盯 cookie。
     * 二维码约两分钟失效，页面上的「点击刷新」遥控器够不着，所以定期整页重载换一张新的。
     */
    private fun poll115() {
        qrJob?.cancel()
        qrJob = lifecycleScope.launch {
            var ticks = 0
            var reloads = 0
            while (isActive && ticks < 240) {
                delay(2000)
                ticks++
                if (!isActive) return@launch
                if (NetDiskLogin.hasCookies(disk)) {
                    val was = isLogged(disk)
                    NetDiskLogin.markLoggedIn(this@TvNetLoginActivity, disk)
                    web.visibility = View.GONE
                    qrView.visibility = View.GONE
                    loggedView.visibility = View.VISIBLE
                    status.text = "${disk.name}：已登录"
                    renderChips()
                    if (!was) Toast.makeText(this@TvNetLoginActivity, "${disk.name} 已登录", Toast.LENGTH_SHORT).show()
                    return@launch
                }
                // 每 90 秒（3 分钟）换一张二维码，最多换 3 次，避免一直刷新打断扫码
                if (ticks % 90 == 0 && reloads < 3) {
                    reloads++
                    web.reload()
                }
            }
        }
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
                    NetDiskLogin.markLoggedIn(this@TvNetLoginActivity, disk)
                    qrJob?.cancel()
                    web.visibility = View.GONE
                    qrView.visibility = View.GONE
                    loggedView.visibility = View.VISIBLE
                    status.text = "${disk.name}：已登录"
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
        try {
            web.destroy()
        } catch (_: Throwable) {
        }
        super.onDestroy()
    }
}
