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
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import com.cubacupa.mytvbox.mobile.NetLoginActivity
import kotlinx.coroutines.Job
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeout
import java.util.concurrent.atomic.AtomicInteger

/**
 * 设置页：双栏。左=点播源 + 已保存接口 + 资源站，右=直播源 + Kazumi + 家长锁。
 * 载入成功后把 RESULT_RELOAD 带回主页，由主页重新拉配置与 jar。
 */
class SettingsActivity : AppCompatActivity() {

    companion object {
        const val RESULT_RELOAD = 1001

        /** 资源站列表一帧建多少行：几十行一次全建会在弱盒子上卡一秒多 */
        private const val SITE_ROWS_PER_FRAME = 12
        private val SPIDER_FAILS = setOf("首页空", "超时", "失败", "jar 载入失败")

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
    // 资源站
    private lateinit var siteList: LinearLayout
    private lateinit var probeBtn: TextView
    private lateinit var probeStatus: TextView
    private lateinit var restoreBtn: TextView
    // 顶栏胶囊
    private lateinit var siteCountChip: TextView
    private lateinit var liveCountChip: TextView
    // 豆瓣和网盘登录
    private lateinit var netLoginList: LinearLayout

    private var pushJob: Job? = null
    private var kzJob: Job? = null
    private var qrDialog: Dialog? = null
    private var probeRunning = false
    /** 插件站真实调用结果：key=site.key，value=「N类/M片」或失败原因 */
    private val spiderResults = HashMap<String, String>()
    /** 当前推送目标，收到内容后决定写进点播还是直播 */
    private var pushTarget = "vod"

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
        siteList = findViewById(R.id.siteList)
        probeBtn = findViewById(R.id.probeBtn)
        probeStatus = findViewById(R.id.probeStatus)
        restoreBtn = findViewById(R.id.restoreBtn)
        siteCountChip = findViewById(R.id.siteCountChip)
        liveCountChip = findViewById(R.id.liveCountChip)
        netLoginList = findViewById(R.id.netLoginList)
        // 网盘行的入口：页面里自己切网盘，所以只留标题旁一个「管理」
        findViewById<TextView>(R.id.netLoginManage).setOnClickListener {
            TvNetLoginActivity.open(this)
        }

        NavBar.build(this, navBar, NavBar.SETTINGS)

        probeBtn.setOnClickListener { runProbe() }
        restoreBtn.tag = "restore"
        restoreBtn.setOnClickListener {
            MySitesStore.restoreBuiltins(this)
            Toast.makeText(this, "内置站已全部恢复", Toast.LENGTH_SHORT).show()
            afterDefaultListChange("restore", -1)
        }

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
        renderSites()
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
                renderSites()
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
                    // 加完直接设为当前站点：返回主页就落在这条规则上
                    ConfigRepository.saveSiteKey(this@SettingsActivity, it.site.key)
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
        val rules = KazumiStore.list(this)
        if (rules.isEmpty()) {
            kzList.addView(TextView(this).apply {
                text = "还没有导入 Kazumi 规则"
                textSize = 12f
                setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.text_faint))
                setPadding(0, dp(4), 0, 0)
            })
            return
        }
        rules.forEach { r ->
            val row = layoutInflater.inflate(R.layout.item_saved, kzList, false)
            row.findViewById<TextView>(R.id.savedName).text = r.name
            row.findViewById<TextView>(R.id.savedUrl).text = r.host
            val del = row.findViewById<TextView>(R.id.savedDel)
            del.text = "删除"
            del.setOnClickListener {
                KazumiStore.remove(this, r.key)
                kzStatus.text = "已删除「${r.name}」"
                setResult(RESULT_RELOAD)
                renderKazumi()
            }
            kzList.addView(row)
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

    /** 豆瓣 + 四家网盘：每家一行，点进去对应扫码页 */
    /**
     * 六家网盘进的是同一个登录页（页内自己切），所以行里不再放按钮，
     * 只在右边显示状态；入口统一是标题旁的「管理」。
     */
    private fun renderNetLogin() {
        netLoginList.removeAllViews()
        for (d in NetLoginActivity.ALL_DISKS) {
            val on = NetLoginActivity.isLogged(this, d)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    topMargin = dp(6)
                }
                setPadding(dp(10), dp(8), dp(10), dp(8))
                background = ContextCompat.getDrawable(this@SettingsActivity, R.drawable.btn_ghost_bg)
            }
            row.addView(TextView(this).apply {
                text = d.name
                textSize = 13f
                setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.text_primary))
                layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            })
            row.addView(TextView(this).apply {
                text = if (on) "已登录" else "未登录"
                textSize = 11.5f
                setTextColor(ContextCompat.getColor(this@SettingsActivity,
                    if (on) R.color.green_ok else R.color.text_dim))
            })
            netLoginList.addView(row)
        }
    }

    override fun onResume() {
        super.onResume()
        if (::netLoginList.isInitialized) renderNetLogin()
    }

    // ---------------- 资源站 ----------------

    private fun renderSites() {
        siteList.removeAllViews()
        val removed = MySitesStore.removed(this).size
        restoreBtn.visibility = if (removed > 0) View.VISIBLE else View.GONE
        restoreBtn.text = "恢复内置站（已移除 $removed 个）"

        val cfg = ConfigRepository.cachedConfig(this)
        if (cfg == null || cfg.sites.isEmpty()) {
            siteList.addView(TextView(this).apply {
                text = "这份配置里没有可用的采集站，换一个接口"
                textSize = 12f
                setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.text_faint))
                setPadding(0, dp(8), 0, dp(4))
            })
            return
        }
        val isDefault = BuiltinDefault.isBuiltinUrl(ConfigRepository.getConfigUrl(this))
        val curKey = ConfigRepository.getSiteKey(this)
        val collectedApis = MySitesStore.collected(this).map { MySitesStore.siteId(it) }.toSet()
        val shown = cfg.sites.filter { it.name.isNotBlank() }
        // 上百行一次全建要 1.2 秒左右（弱盒子），先出第一批，剩下的分帧补上
        var next = 0
        fun addBatch() {
            if (!::siteList.isInitialized) return
            val end = (next + SITE_ROWS_PER_FRAME).coerceAtMost(shown.size)
            for (i in next until end) {
                siteList.addView(buildSiteRow(shown[i], i, isDefault, curKey, collectedApis))
            }
            next = end
            if (next < shown.size) siteList.post { addBatch() }
        }
        addBatch()
    }

    /** 一行资源站：左边整块切站，右边按钮删除/收录 */
    private fun buildSiteRow(
        s: Site, rowIndex: Int, isDefault: Boolean, curKey: String, collectedApis: Set<String>,
    ): View {
        val row = layoutInflater.inflate(R.layout.item_saved, siteList, false)
        row.findViewById<TextView>(R.id.savedName).text = s.name

        val spiderProbe = spiderResults[s.key]
        // target 只解一次：labelOf / rankOf 各自会把 ext 里的地址再解析一遍
        val target = if (spiderProbe == null) SourceProbe.targetOf(s) else ""
        val probe = spiderProbe ?: SourceProbe.label(target)
        val rank = when {
            spiderProbe == null -> SourceProbe.rank(target)
            spiderProbe in SPIDER_FAILS -> 1
            else -> 0
        }
        row.findViewById<TextView>(R.id.savedUrl).apply {
            text = "${probe.ifBlank { "type ${s.type}" }} · ${ConfigRepository.labelOf(s.api)}"
            setTextColor(
                ContextCompat.getColor(
                    this@SettingsActivity,
                    when (rank) {
                        0 -> R.color.green_ok
                        1 -> R.color.bad_text
                        else -> R.color.text_faint
                    },
                ),
            )
        }

        // 「切换」和「删除/收藏」做成平级点击区：左边整块可聚焦，右边独立按钮
        row.background = null
        row.isClickable = false
        row.isFocusable = false
        val left = (row as ViewGroup).getChildAt(0)
        left.background = ContextCompat.getDrawable(this, R.drawable.row_focus_bar)
        left.isClickable = true
        left.isFocusable = true
        left.isSelected = s.key == curKey
        left.tag = "row:${s.key}"
        left.setOnClickListener {
            if (s.key == curKey) return@setOnClickListener
            ConfigRepository.saveSiteKey(this, s.key)
            afterDefaultListChange(left.tag as String, rowIndex)
            Toast.makeText(this, "已切到「${s.name}」，回首页生效", Toast.LENGTH_SHORT).show()
        }

        val btn = row.findViewById<TextView>(R.id.savedDel)
        btn.tag = "act:${s.key}"
        if (KazumiApi.isKazumi(s)) {
            // 规则站有自己的删除入口，别在这里按「站点删除」处理
            btn.visibility = View.GONE
        } else if (isDefault) {
            btn.text = "删除"
            btn.setTextColor(ContextCompat.getColor(this, R.color.bad_text))
            btn.setOnClickListener {
                val msg = MySitesStore.removeSite(this, s)
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                afterDefaultListChange(btn.tag as String, rowIndex)
            }
        } else if (!MySitesStore.canCollect(s)) {
            // 要配套 jar / 本地代理才跑得起来的站，收进 Default 会跟已有站互相顶掉，不给收录入口
            btn.visibility = View.GONE
        } else {
            val has = MySitesStore.siteId(s) in collectedApis
            btn.text = if (has) "已收录" else "收进Default"
            btn.setTextColor(ContextCompat.getColor(this, R.color.pill_text))
            btn.setOnClickListener {
                val msg = MySitesStore.toggle(this, s)
                Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()
                afterDefaultListChange(btn.tag as String, rowIndex)
            }
        }
        return row
    }

    /**
     * Default 清单变动后：重拼配置、重绘顶栏和列表，并让主页回来时整体重载。
     * focusTag 是刚才按下的控件；行还在就保持原位，行被删了就落到上一条的同类按钮。
     */
    private fun afterDefaultListChange(focusTag: String? = null, rowIndex: Int = -1) {
        renderSites()
        renderNow()
        setResult(RESULT_RELOAD)
        siteList.post {
            var target = focusTag?.let { siteList.findViewWithTag<View>(it) }
            if (target == null && focusTag?.startsWith("act:") == true) {
                // 行被删掉了：落到上一条的「删除 / 收进Default」
                val prev = (rowIndex - 1).coerceAtLeast(0)
                if (prev < siteList.childCount) {
                    val b = (siteList.getChildAt(prev) as? ViewGroup)
                        ?.findViewById<TextView>(R.id.savedDel)
                    if (b?.visibility == View.VISIBLE) target = b
                }
            }
            if (target == null && focusTag == "restore" && restoreBtn.visibility != View.VISIBLE) {
                target = (siteList.getChildAt(0) as? ViewGroup)?.getChildAt(0)
            }
            (target ?: (siteList.getChildAt(0) as? ViewGroup)?.getChildAt(0)
                ?: restoreBtn).requestFocus()
        }
    }

    /**
     * 体检：普通地址只看响应头；spider 站真跑一次首页（jar 里解密后的地址裸 GET 看不到）。
     * 全程显示「当前第几个 / 哪个站」，结果直接写在资源站行上。
     */
    private fun runProbe() {
        if (probeRunning || SourceProbe.isRunning()) return
        probeRunning = true
        spiderResults.clear()
        // 不要置 isEnabled=false：焦点按钮被禁用会立刻掉焦，电视上会跳到左侧导航条
        probeBtn.text = "体检中…"
        probeBtn.setTextColor(ContextCompat.getColor(this, R.color.text_dim))
        probeStatus.visibility = View.VISIBLE
        probeStatus.text = "准备体检…"
        lifecycleScope.launch {
            val cfg = ConfigRepository.cachedConfig(this@SettingsActivity)
            // 只体检下面列表里真正显示出来的这批资源站（和 renderSites 同一份清单）：
            // 不碰接口地址簿里的其它接口，也不碰直播源
            val shown = cfg?.sites?.filter { it.name.isNotBlank() }.orEmpty()
            val names = mutableMapOf<String, String>()
            val targets = mutableListOf<String>()
            val spiderSites = shown.filter { it.isSpider && it.spiderClass != null }
            shown.forEach { s ->
                if (s.isSpider && s.spiderClass != null) return@forEach
                val t = SourceProbe.targetOf(s)
                if (t.isNotBlank()) {
                    targets += t
                    if (!names.containsKey(t)) names[t] = s.name
                }
            }
            val httpTodo = targets.filter { it.startsWith("http", true) }
                .distinct().count { SourceProbe.result(it) == null }
            val total = httpTodo + spiderSites.size
            var done = 0
            fun show(cur: String) {
                runOnUiThread {
                    probeBtn.text = if (total > 0) "$done/$total" else "体检"
                    probeStatus.text = if (total == 0) "没有可体检的地址" else "($done/$total) $cur"
                }
            }
            show("准备体检…")

            SourceProbe.run(targets) { d, _, url ->
                done = d
                show(names[url] ?: ConfigRepository.labelOf(url))
            }

            if (spiderSites.isNotEmpty()) {
                val spec = ConfigRepository.getSpiderSpec(this@SettingsActivity)
                if (!SpiderEngine.isLoaded()) {
                    val r = SpiderEngine.load(this@SettingsActivity, spec)
                    if (r.isFailure) {
                        val msg = "jar 载入失败"
                        spiderSites.forEach { spiderResults[it.key] = msg }
                        show(msg)
                    }
                }
                if (SpiderEngine.isLoaded()) {
                    val counter = AtomicInteger(0)
                    val sem = Semaphore(4)
                    val oldDebug = SpiderEngine.debugDir
                    // 111 个站逐个 dump 会把 cache/dbg 塞满，体检期间关掉落盘
                    SpiderEngine.debugDir = null
                    try {
                        coroutineScope {
                            spiderSites.map { s ->
                                async {
                                    sem.withPermit {
                                        val label = try {
                                            withTimeout(10_000) {
                                                val r = SpiderEngine.home(s.spiderClass!!, s.ext)
                                                when {
                                                    r.categories.isNotEmpty() || r.videos.isNotEmpty() ->
                                                        "${r.categories.size}类/${r.videos.size}片"
                                                    r.filters.isNotEmpty() -> "有筛选"
                                                    else -> "首页空"
                                                }
                                            }
                                        } catch (_: TimeoutCancellationException) {
                                            "超时"
                                        } catch (_: Throwable) {
                                            "失败"
                                        }
                                        spiderResults[s.key] = label
                                        done = httpTodo + counter.incrementAndGet()
                                        show("${s.name} · $label")
                                    }
                                }
                            }.awaitAll()
                        }
                    } finally {
                        SpiderEngine.debugDir = oldDebug
                    }
                }
            }

            probeRunning = false
            probeBtn.text = "体检"
            probeBtn.setTextColor(ContextCompat.getColor(this@SettingsActivity, R.color.on_accent))
            probeStatus.text = if (total == 0) "没有可体检的地址" else "体检完成 · $total 个"
            renderSaved()
            renderSites()
            // 重绘列表会把原来聚焦的行移除；焦点丢了就回到刚点的体检按钮，别落到导航条
            val f = currentFocus
            if (f == null || !f.isAttachedToWindow || insideNav(f)) probeBtn.requestFocus()
        }
    }

    private fun insideNav(v: View): Boolean {
        var cur: View? = v
        while (cur != null) {
            if (cur === navBar) return true
            cur = cur.parent as? View
        }
        return false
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
