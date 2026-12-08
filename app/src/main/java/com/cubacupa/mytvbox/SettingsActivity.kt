package com.cubacupa.mytvbox

import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.Window
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.cubacupa.mytvbox.mobile.NetLoginActivity
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * 设置页：双栏。左=点播源 + 已保存接口 + 资源站 + 豆瓣和网盘登录，右=直播源 + Kazumi + 家长锁。
 * 载入成功后把 RESULT_RELOAD 带回主页，由主页重新拉配置与 jar。
 */
class SettingsActivity : AppCompatActivity() {

    companion object {
        const val RESULT_RELOAD = 1001

        private var pendingSites = 0
        private var pendingSite = ""
        private var pendingJar = false
        private var pendingSource = ""

        /** 主页把当前状态塞进来，设置页用来显示「当前配置 / 站点数」 */
        fun putPending(sites: Int, siteName: String, jarLoaded: Boolean, source: String) {
            pendingSites = sites
            pendingSite = siteName
            pendingJar = jarLoaded
            pendingSource = source
        }

        fun open(ctx: Context) = ctx.startActivity(Intent(ctx, SettingsActivity::class.java))
    }

    private lateinit var navBar: LinearLayout
    private lateinit var configName: EditText
    private lateinit var configUrl: EditText
    private lateinit var pushHint: TextView
    private lateinit var pushBtn: TextView
    private lateinit var savedList: LinearLayout

    // Kazumi 规则
    private lateinit var kzInput: EditText
    private lateinit var kzStatus: TextView
    private lateinit var kzList: LinearLayout
    private lateinit var kzLoadBtn: TextView

    // 直播源
    private lateinit var liveName: EditText
    private lateinit var liveUrl: EditText
    private lateinit var liveStatus: TextView
    // 家长锁
    private lateinit var pinInput: EditText
    private lateinit var pinStatus: TextView
    // 资源站：上百行的列表在二级页，这里只有入口
    private lateinit var siteEntrySum: TextView
    // 顶栏胶囊
    private lateinit var siteCountChip: TextView
    private lateinit var liveCountChip: TextView
    // 豆瓣和网盘登录
    private lateinit var netLoginSum: TextView

    private var pushJob: Job? = null
    private var kzJob: Job? = null
    private var qrDialog: Dialog? = null
    /** 当前推送目标，收到内容后决定写进点播还是直播 */
    private var pushTarget = "vod"

    /** 资源站二级页改过清单就带回 RESULT_RELOAD，主页据此重载 */
    private val sitesLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { r ->
        renderSitesEntry()
        if (r.resultCode == RESULT_RELOAD) setResult(RESULT_RELOAD)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_settings)
        ConfigRepository.ensureDefault(this)

        navBar = findViewById(R.id.navBar)
        configName = findViewById(R.id.configName)
        configUrl = findViewById(R.id.configUrl)
        pushHint = findViewById(R.id.pushHint)
        pushBtn = findViewById(R.id.pushBtn)
        savedList = findViewById(R.id.savedList)
        kzInput = findViewById(R.id.kzInput)
        kzStatus = findViewById(R.id.kzStatus)
        kzList = findViewById(R.id.kzList)
        kzLoadBtn = findViewById(R.id.kzLoadBtn)
        liveName = findViewById(R.id.liveName)
        liveUrl = findViewById(R.id.liveUrl)
        liveStatus = findViewById(R.id.liveStatus)
        pinInput = findViewById(R.id.pinInput)
        pinStatus = findViewById(R.id.pinStatus)
        siteEntrySum = findViewById(R.id.siteEntrySum)
        siteCountChip = findViewById(R.id.siteCountChip)
        liveCountChip = findViewById(R.id.liveCountChip)
        netLoginSum = findViewById(R.id.netLoginSum)
        // 资源站的整份列表在二级页，进页面不再一次性 inflate 上百行
        findViewById<LinearLayout>(R.id.siteEntry).setOnClickListener {
            sitesLauncher.launch(Intent(this, TvSitesActivity::class.java))
        }
        // 网盘行的入口：所有网盘都在同一个登录页里切，所以只留标题旁一个「管理」
        findViewById<TextView>(R.id.netLoginManage).setOnClickListener {
            TvNetLoginActivity.open(this)
        }

        NavBar.build(this, navBar, NavBar.SETTINGS)

        // ---------- 点播源 ----------
        findViewById<TextView>(R.id.loadBtn).setOnClickListener {
            val url = configUrl.text.toString().trim()
            val name = configName.text.toString().trim()
            if (url.isEmpty()) {
                Toast.makeText(this, "先填接口地址", Toast.LENGTH_SHORT).show()
                configUrl.requestFocus()
                return@setOnClickListener
            }
            if (!url.startsWith("http") && !BuiltinDefault.isBuiltinUrl(url)) {
                Toast.makeText(this, "地址要以 http 开头", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            applyVod(url, name)
        }
        findViewById<TextView>(R.id.clearBtn).setOnClickListener {
            configName.setText("")
            configUrl.setText("")
            pushHint.text = "输入框已清空，当前配置没变"
        }
        pushBtn.setOnClickListener { togglePush("vod") }

        // ---------- Kazumi 规则 ----------
        kzLoadBtn.setOnClickListener { importKazumi() }
        findViewById<TextView>(R.id.kzClearBtn).setOnClickListener {
            kzInput.setText("")
            kzStatus.text = ""
        }
        findViewById<TextView>(R.id.kzPushBtn).setOnClickListener { togglePush("rule") }
        kzInput.setOnEditorActionListener { _, actionId, _ ->
            if (actionId == EditorInfo.IME_ACTION_GO) {
                importKazumi()
                true
            } else false
        }

        if (ConfigRepository.hasConfig(this)) {
            configName.setText(ConfigRepository.getConfigName(this))
        }
        configUrl.setText(ConfigRepository.getConfigUrl(this))

        // ---------- 直播源 ----------
        liveName.setText(ConfigRepository.getLiveName(this).takeIf {
            ConfigRepository.getLiveUrl(this).isNotBlank()
        }.orEmpty())
        liveUrl.setText(ConfigRepository.getLiveUrl(this))
        findViewById<TextView>(R.id.liveLoadBtn).setOnClickListener { applyLive() }
        findViewById<TextView>(R.id.liveClearBtn).setOnClickListener {
            liveName.setText("")
            liveUrl.setText("")
            liveStatus.text = "输入框已清空"
        }
        findViewById<TextView>(R.id.liveFollowBtn).setOnClickListener {
            ConfigRepository.clearLiveUrl(this)
            liveName.setText("")
            liveUrl.setText("")
            renderLive()
        }
        findViewById<TextView>(R.id.livePushBtn).setOnClickListener { togglePush("live") }

        // ---------- 家长锁 ----------
        findViewById<TextView>(R.id.pinSetBtn).setOnClickListener { setPin() }
        findViewById<TextView>(R.id.pinClearBtn).setOnClickListener { clearPinWithVerify() }

        renderNow()
        renderLive()
        renderPin()
        renderNetLogin()
        renderSitesEntry()
        renderSaved()
        renderKazumi()

        // 进页面给焦点落点，别把软键盘顶出来
        val land = findViewById<TextView>(R.id.loadBtn)
        land.post { land.requestFocus() }
        land.postDelayed({ if (!land.isFocused) land.requestFocus() }, 200)
    }

    private fun renderNow() {
        // 配置只解析一次：cachedConfig 每次都把整份 JSON 重新 parse，三处各来一次白花一百毫秒
        val cfg = ConfigRepository.cachedConfig(this)
        val siteCount = cfg?.sites?.size ?: pendingSites
        val vodName = if (ConfigRepository.hasConfig(this)) {
            ConfigRepository.getConfigName(this)
        } else {
            "未配置"
        }
        siteCountChip.text = "$vodName · 站点 $siteCount"
        siteCountChip.setTextColor(ContextCompat.getColor(this, R.color.accent_text))

        val liveCount = countLive(cfg)
        liveCountChip.text = "${liveSourceName(cfg)} · 直播 $liveCount"
        liveCountChip.setTextColor(
            ContextCompat.getColor(
                this,
                if (liveCount > 0) R.color.green_ok else R.color.text_dim,
            ),
        )
    }

    /** 顶栏直播源名：独立源优先，否则取跟随配置里的第一个源 */
    private fun liveSourceName(cfg: TvConfig? = null): String {
        if (ConfigRepository.getLiveUrl(this).isNotBlank()) {
            return ConfigRepository.getLiveName(this)
        }
        val first = (cfg ?: ConfigRepository.cachedConfig(this))?.lives?.firstOrNull() ?: return "未配置"
        return first.name.ifBlank { ConfigRepository.labelOf(first.url) }
    }

    /** 直播源数量：独立源拉不到时用缓存配置里的 lives 数 */
    private fun countLive(cfg: TvConfig? = null): Int {
        val u = ConfigRepository.getLiveUrl(this)
        if (u.isNotBlank()) {
            // 独立源的地址存的是 m3u/txt，频道数从上次体检结果或缓存里数
            return getSharedPreferences("xhub_live", MODE_PRIVATE)
                .getInt("count", 0)
        }
        return (cfg ?: ConfigRepository.cachedConfig(this))?.lives?.size ?: 0
    }

    /** 保存并载入点播接口：留在设置页，回首页时主页按 siteSig 重载 */
    private fun applyVod(url: String, name: String) {
        ConfigRepository.saveConfigUrl(this, url, name)
        PushServer.stop()
        pushJob?.cancel()
        setResult(RESULT_RELOAD)
        configName.setText(ConfigRepository.getConfigName(this))
        configUrl.setText(url)
        renderSaved()
        pushHint.text = "已保存，正在载入…"
        lifecycleScope.launch {
            val r = ConfigRepository.load(this@SettingsActivity)
            val cfg = r.getOrNull()?.second?.let { TvConfig.parse(it) }
            runOnUiThread {
                pushHint.text = if (r.isSuccess) {
                    "已载入 · ${cfg?.sites?.size ?: 0} 个站点，回首页生效"
                } else {
                    "已保存，载入失败：${r.exceptionOrNull()?.message ?: "未知错误"}"
                }
                renderNow()
                renderSaved()
                renderSitesEntry()
            }
        }
    }

    // ---------------- 直播源 ----------------

    private fun applyLive() {
        val url = liveUrl.text.toString().trim()
        if (url.isEmpty()) {
            Toast.makeText(this, "先填直播源地址", Toast.LENGTH_SHORT).show()
            liveUrl.requestFocus()
            return
        }
        if (!url.startsWith("http") && url != BuiltinDefault.LIVE_URL) {
            Toast.makeText(this, "地址要以 http 开头", Toast.LENGTH_SHORT).show()
            return
        }
        applyLiveUrl(url, liveName.text.toString().trim())
    }

    /** 保存并校验直播源；两条入口（直播源面板 / 已保存接口的「直播」按钮）共用 */
    private fun applyLiveUrl(url: String, name: String) {
        if (!url.startsWith("http") && url != BuiltinDefault.LIVE_URL) {
            Toast.makeText(this, "直播源地址要以 http 开头", Toast.LENGTH_SHORT).show()
            return
        }
        ConfigRepository.saveLiveUrl(this, url, name)
        liveUrl.setText(url)
        liveName.setText(name)
        liveStatus.visibility = View.VISIBLE
        liveStatus.text = "正在校验直播源…"
        pushHint.text = ""
        lifecycleScope.launch {
            val groups = LiveApi.load(this@SettingsActivity, url)
            if (groups.isEmpty()) {
                runOnUiThread { liveStatus.text = "这个地址没解析出频道，检查一下直链" }
            } else {
                val n = groups.sumOf { it.channels.size }
                getSharedPreferences("xhub_live", MODE_PRIVATE).edit().putInt("count", n).apply()
                runOnUiThread {
                    liveStatus.visibility = View.VISIBLE
                    liveStatus.text = "已生效 · ${groups.size} 分组 / $n 频道"
                    renderNow()
                }
            }
        }
    }

    /** 把直播源绑到某个接口：取接口 lives 里的站点，一个接口可以有好几个 */
    private fun bindLiveFrom(url: String, name: String) {
        pushHint.text = "正在读取该接口的直播源…"
        lifecycleScope.launch {
            val lives = ConfigRepository.livesOf(this@SettingsActivity, url).getOrElse {
                runOnUiThread { pushHint.text = "读取失败：${it.message}" }
                return@launch
            }.filterNot { it.url.contains("127.0.0.1") || it.url.contains("localhost") }
            if (lives.isEmpty()) {
                runOnUiThread { pushHint.text = "该接口没有可用的直播源" }
                return@launch
            }
            ConfigRepository.saveLiveFrom(this@SettingsActivity, url, name, lives)
            runOnUiThread {
                liveUrl.setText(lives.first().url)
                liveName.setText(lives.first().name)
                pushHint.text = "直播源：$name · ${lives.size} 个站点"
                renderSaved()
            }
        }
    }

    /** 不再显示「当前源是谁」，只保留操作中的临时提示 */
    private fun renderLive() {
        liveStatus.text = ""
        liveStatus.visibility = View.GONE
    }

    // ---------------- Kazumi 规则 ----------------

    private fun importKazumi() {
        val raw = kzInput.text.toString().trim()
        if (raw.isEmpty()) {
            Toast.makeText(this, "先填规则名或链接", Toast.LENGTH_SHORT).show()
            kzInput.requestFocus()
            return
        }
        if (kzJob?.isActive == true) return
        kzLoadBtn.text = "载入中…"
        kzLoadBtn.isEnabled = false
        kzStatus.text = "正在获取规则…"
        kzJob = lifecycleScope.launch {
            val r = KazumiStore.import(this@SettingsActivity, raw)
            runOnUiThread {
                kzLoadBtn.text = "载入"
                kzLoadBtn.isEnabled = true
                r.onSuccess {
                    kzStatus.text = it.message
                    kzInput.setText("")
                    // 手动导入的规则直接进番剧站池并设为当前番剧站；
                    // 顺手销墓碑，否则同名站会被之前的删除记录挡在外面
                    val s = Site(
                        key = it.site.key,
                        name = it.site.name,
                        type = 9,
                        api = it.site.api,
                        searchable = true,
                        ext = it.site.ext,
                    )
                    BgmSites.revive(this@SettingsActivity, s)
                    BgmSites.select(this@SettingsActivity, s)
                    setResult(RESULT_RELOAD)
                    renderKazumi()
                }.onFailure {
                    kzStatus.text = "载入失败：${it.message}"
                }
            }
        }
    }

    private fun renderKazumi() {
        kzList.removeAllViews()
        val sites = BgmSites.all(this)
        if (sites.isEmpty()) {
            kzList.addView(TextView(this).apply {
                text = "还没有番剧站，导入一条 Kazumi 规则或载入带规则站的接口"
                textSize = 12f
                setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.text_faint))
                setPadding(0, dp(4), 0, 0)
            })
        }
        sites.forEach { s ->
            val row = layoutInflater.inflate(R.layout.item_saved, kzList, false)
            row.findViewById<TextView>(R.id.savedName).text = s.name
            row.findViewById<TextView>(R.id.savedUrl).text = s.api.removePrefix("kazumi://")
            val del = row.findViewById<TextView>(R.id.savedDel)
            del.text = "删除"
            del.setOnClickListener {
                BgmSites.remove(this, s)
                kzStatus.text = "已删除「${s.name}」"
                setResult(RESULT_RELOAD)
                renderKazumi()
            }
            kzList.addView(row)
        }
        // 删掉的站会记墓碑，否则下次载入配置又长回来；这里是唯一恢复出口
        val gone = BgmSites.goneCount(this)
        if (gone > 0) {
            kzList.addView(TextView(this).apply {
                text = "恢复已删除的 $gone 个"
                textSize = 12f
                setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.accent))
                setPadding(0, dp(6), 0, 0)
                isClickable = true
                setOnClickListener {
                    BgmSites.restoreAll(this@SettingsActivity)
                    kzStatus.text = "已恢复 $gone 个番剧站"
                    setResult(RESULT_RELOAD)
                    renderKazumi()
                }
            })
        }
    }

    // ---------------- 家长锁 ----------------

    private fun setPin() {
        val pin = pinInput.text.toString().trim()
        if (pin.length != 4 || !pin.all { it.isDigit() }) {
            Toast.makeText(this, "PIN 要 4 位数字", Toast.LENGTH_SHORT).show()
            return
        }
        PinStore.set(this, pin)
        pinInput.setText("")
        renderPin()
        Toast.makeText(this, "家长锁已设置", Toast.LENGTH_SHORT).show()
    }

    /** 清除前先用数字键盘验证 PIN，防止别人一按就关掉 */
    private fun clearPinWithVerify() {
        if (!PinStore.hasPin(this)) {
            Toast.makeText(this, "还没设置 PIN", Toast.LENGTH_SHORT).show()
            return
        }
        PinPad.show(this, "家长锁", verify = { PinStore.verify(this, it) }, onOk = {
            PinStore.clear(this)
            renderPin()
            Toast.makeText(this, "家长锁已清除", Toast.LENGTH_SHORT).show()
        })
    }

    private fun renderPin() {
        val on = PinStore.hasPin(this)
        pinStatus.text = if (on) "● 已设置" else "○ 未设置"
        pinStatus.setTextColor(
            ContextCompat.getColor(this, if (on) R.color.green_ok else R.color.text_dim),
        )
    }

    /**
     * 网盘状态只留一行摘要，点「管理」进登录页看详情。
     * 每家的登录态在登录页里切换，这里不再逐行铺开。
     */
    private fun renderNetLogin() {
        val all = NetLoginActivity.ALL_DISKS
        val on = all.count { NetLoginActivity.isLogged(this, it) }
        netLoginSum.text = "$on/${all.size} 已登录"
        netLoginSum.setTextColor(
            ContextCompat.getColor(this, if (on > 0) R.color.green_ok else R.color.text_dim),
        )
    }

    override fun onResume() {
        super.onResume()
        if (::netLoginSum.isInitialized) renderNetLogin()
    }

    // ---------------- 资源站 ----------------

    /** 资源站只在首页留一行入口，清单本身在 [TvSitesActivity] */
    private fun renderSitesEntry() {
        val n = ConfigRepository.cachedConfig(this)?.sites?.count { it.name.isNotBlank() } ?: 0
        siteEntrySum.text = if (n == 0) {
            "这份配置里没有站点"
        } else {
            "${ConfigRepository.getConfigName(this)} · $n 个"
        }
    }

    // ---------------- 手机推送 ----------------

    private fun togglePush(target: String) {
        pushTarget = target
        if (PushServer.isRunning()) {
            cancelPush()
            return
        }
        val ok = PushServer.start(target)
        val u = PushServer.url()
        if (!ok || u.isEmpty()) {
            val msg = "推送服务起不来：${PushServer.lastError}"
            when (target) {
                "live" -> { liveStatus.visibility = View.VISIBLE; liveStatus.text = msg }
                "rule" -> kzStatus.text = msg
                else -> pushHint.text = msg
            }
            return
        }
        val btn = when (target) {
            "live" -> findViewById<TextView>(R.id.livePushBtn)
            "rule" -> findViewById<TextView>(R.id.kzPushBtn)
            else -> pushBtn
        }
        btn.text = "停止推送"
        showQr(u)
        pushJob = lifecycleScope.launch {
            while (PushServer.isRunning()) {
                val url = PushServer.take()
                if (url != null && url.isNotBlank()) {
                    qrDialog?.dismiss()
                    when (target) {
                        "live" -> {
                            liveUrl.setText(url)
                            applyLive()
                        }
                        "rule" -> {
                            kzInput.setText(url)
                            kzStatus.text = "收到规则，正在载入…"
                            importKazumi()
                        }
                        else -> {
                            pushHint.text = "已收到推送，正在载入…"
                            applyVod(url, configName.text.toString().trim())
                        }
                    }
                    return@launch
                }
                delay(700)
            }
        }
    }

    private fun showQr(url: String) {
        qrDialog?.dismiss()
        val d = Dialog(this)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        val v = layoutInflater.inflate(R.layout.dialog_push_qr, null)
        val size = (200 * resources.displayMetrics.density).toInt()
        v.findViewById<ImageView>(R.id.qrImage).setImageBitmap(QrCode.bitmap(url, size))
        v.findViewById<TextView>(R.id.qrUrl).text = url
        val close = v.findViewById<TextView>(R.id.qrClose)
        close.setOnClickListener { d.dismiss() }
        d.setContentView(v)
        d.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        d.setOnDismissListener {
            qrDialog = null
            cancelPush()
        }
        d.show()
        close.post { close.requestFocus() }
        qrDialog = d
    }

    private fun cancelPush() {
        if (PushServer.isRunning()) PushServer.stop()
        pushJob?.cancel()
        pushJob = null
        pushBtn.text = "手机推送"
        findViewById<TextView>(R.id.livePushBtn).text = "手机推送"
        findViewById<TextView>(R.id.kzPushBtn).text = "手机推送"
        if (qrDialog?.isShowing == true) qrDialog?.dismiss()
        qrDialog = null
    }

    // ---------------- 已保存接口 ----------------

    private fun renderSaved() {
        savedList.removeAllViews()
        val cur = ConfigRepository.getConfigUrl(this)
        val list = ConfigRepository.saved(this)
        if (list.isEmpty()) {
            savedList.addView(TextView(this).apply {
                text = "还没有保存过接口"
                textSize = 12f
                setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.text_faint))
                setPadding(0, dp(10), 0, dp(4))
            })
            return
        }
        list.forEach { s -> addRow(s.name, s.url, isCurrent = cur == s.url) }
    }

    private fun addRow(name: String, url: String, isCurrent: Boolean) {
        val row = layoutInflater.inflate(R.layout.item_saved_source, savedList, false)
        row.findViewById<TextView>(R.id.savedName).text = name
        row.findViewById<TextView>(R.id.savedUrl).apply {
            val p = SourceProbe.label(url)
            text = if (p.isBlank()) url else "$p · $url"
            setTextColor(
                ContextCompat.getColor(
                    this@SettingsActivity,
                    when (SourceProbe.rank(url)) {
                        0 -> R.color.green_ok
                        1 -> R.color.bad_text
                        else -> R.color.text_faint
                    },
                ),
            )
        }
        row.isSelected = isCurrent
        // 直播源绑在这条接口上时，把「直播」按钮点亮；没绑定时直播跟随点播，同样算当前
        val liveFrom = ConfigRepository.getLiveFrom(this)
        val liveActive = if (liveFrom.isNotBlank()) liveFrom == url else isCurrent
        row.findViewById<TextView>(R.id.srcVodBtn).setTextColor(
            ContextCompat.getColor(this, if (isCurrent) R.color.accent_text else R.color.text_body),
        )
        row.findViewById<TextView>(R.id.srcLiveBtn).setTextColor(
            ContextCompat.getColor(this, if (liveActive) R.color.accent_text else R.color.text_body),
        )
        // Default 是常驻伪地址，不给删除按钮
        val isDefault = BuiltinDefault.isBuiltinUrl(url)
        val del = row.findViewById<TextView>(R.id.savedDel)
        del.visibility = if (isDefault) View.GONE else View.VISIBLE
        del.setOnClickListener {
            val wasCurrent = ConfigRepository.getConfigUrl(this) == url
            ConfigRepository.forget(this, url)
            if (wasCurrent) {
                // 删掉正在用的接口，回落到 Default，别把当前配置留成空指针
                ConfigRepository.saveConfigUrl(this, BuiltinDefault.URL, BuiltinDefault.NAME)
                lifecycleScope.launch {
                    ConfigRepository.load(this@SettingsActivity)
                    runOnUiThread {
                        configUrl.setText(BuiltinDefault.URL)
                        configName.setText(BuiltinDefault.NAME)
                        renderNow()
                        renderSaved()
                    }
                }
            } else {
                renderSaved()
            }
        }

        // OK 点整行仍是回填，交给用户改名称/网址后再「载入」
        row.setOnClickListener {
            configName.setText(if (isCurrent) ConfigRepository.getConfigName(this) else name)
            configUrl.setText(url)
            pushHint.text = "已回填，点「载入」生效"
        }

        // 点播 / 直播：把这条地址直接设为对应源，跟各自的「载入」一个效果
        row.findViewById<TextView>(R.id.srcVodBtn).setOnClickListener {
            if (isCurrent) {
                pushHint.text = "这条已经是当前点播源"
                return@setOnClickListener
            }
            applyVod(url, name)
        }
        row.findViewById<TextView>(R.id.srcLiveBtn).setOnClickListener {
            // Default 自带内置直播，点「直播」直接把它填进直播源
            if (isDefault) {
                applyLiveUrl(BuiltinDefault.LIVE_URL, "内置直播")
            } else {
                bindLiveFrom(url, name)
            }
        }
        // 行本身可聚焦，右键依次进「点播 / 直播 / 删除」；默认地址没有删除时跳过
        row.id = View.generateViewId()
        row.isFocusable = true
        val vod = row.findViewById<TextView>(R.id.srcVodBtn)
        val live = row.findViewById<TextView>(R.id.srcLiveBtn)
        row.nextFocusRightId = vod.id
        vod.nextFocusLeftId = row.id
        vod.nextFocusRightId = live.id
        live.nextFocusLeftId = vod.id
        live.nextFocusRightId = if (del.visibility == View.VISIBLE) del.id else View.NO_ID
        del.nextFocusLeftId = live.id
        savedList.addView(row)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        super.onDestroy()
        pushJob?.cancel()
        PushServer.stop()
    }
}
