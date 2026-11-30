package com.cubacupa.mytvbox.mobile

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.NestedScrollView
import androidx.lifecycle.lifecycleScope
import com.cubacupa.mytvbox.BuiltinDefault
import com.cubacupa.mytvbox.ConfigRepository
import com.cubacupa.mytvbox.KazumiStore
import com.cubacupa.mytvbox.LiveApi
import com.cubacupa.mytvbox.MySitesStore
import com.cubacupa.mytvbox.R
import kotlinx.coroutines.launch

/** 手机设置页：点播接口 / 体检 / 直播源 / 豆瓣 / Kazumi 规则 */
class MobileSettingsActivity : AppCompatActivity() {

    private lateinit var scroll: NestedScrollView
    private lateinit var body: LinearLayout
    private lateinit var cfgUrl: EditText
    private lateinit var cfgName: EditText
    private lateinit var cfgStatus: TextView
    private lateinit var liveUrl: EditText
    private lateinit var liveName: EditText
    private lateinit var liveStatus: TextView
    private lateinit var themeBox: LinearLayout
    private lateinit var savedBox: LinearLayout
    private lateinit var sitesBox: LinearLayout
    private lateinit var ruleBox: LinearLayout
    private lateinit var netDiskBox: LinearLayout
    private var importing = false

    companion object {
        fun open(ctx: Context) = ctx.startActivity(Intent(ctx, MobileSettingsActivity::class.java))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        scroll = NestedScrollView(this).apply { setBackgroundColor(MUi.color(this@MobileSettingsActivity, R.color.m_bg)) }
        body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP)
        }
        scroll.addView(body)
        setContentView(scroll)
        body.addView(MUi.header(this, "设置", back = { finish() }))
        addThemeBlock()
        addConfigBlock()
        addLiveBlock()
        addSavedBlock()
        addSitesBlock()
        addNetDiskBlock()
        addRuleBlock()
        renderRules()
    }

    override fun onResume() {
        super.onResume()
        if (::cfgStatus.isInitialized) {
            cfgStatus.text = configStatusText()
            cfgUrl.setText(ConfigRepository.getConfigUrl(this))
            cfgName.setText(ConfigRepository.getConfigName(this))
        }
        refreshLiveStatus()
        renderSaved()
        renderSites()
        if (::netDiskBox.isInitialized) renderNetDisks()
    }

    private fun section(title: String): LinearLayout {
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply {
                setMargins(MUi.dp(this@MobileSettingsActivity, 14), MUi.dp(this@MobileSettingsActivity, 12),
                    MUi.dp(this@MobileSettingsActivity, 14), 0)
            }
            background = MUi.round(this@MobileSettingsActivity, MUi.color(this@MobileSettingsActivity, R.color.m_surface), 14)
            setPadding(MUi.dp(this@MobileSettingsActivity, 14), MUi.dp(this@MobileSettingsActivity, 12),
                MUi.dp(this@MobileSettingsActivity, 14), MUi.dp(this@MobileSettingsActivity, 14))
        }
        box.addView(MUi.text(this, title, 15f, R.color.m_text, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.WRAP).apply { bottomMargin = MUi.dp(this@MobileSettingsActivity, 10) }
        })
        return box
    }

    private fun addThemeBlock() {
        themeBox = section("主题")
        body.addView(themeBox)
        renderTheme()
    }

    private fun renderTheme() {
        themeBox.findViewWithTag<LinearLayout>("theme_row")?.let { themeBox.removeView(it) }
        val cur = MobileTheme.mode(this)
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            tag = "theme_row"
        }
        listOf(
            MobileTheme.LIGHT to "浅色",
            MobileTheme.DARK to "深色",
            MobileTheme.SYSTEM to "跟随系统",
        ).forEach { (m, label) ->
            row.addView(chip(label, active = m == cur) { switchTheme(m) })
        }
        themeBox.addView(row)
    }

    /** 换主题只改 night mode，配色是另一套同名资源，重建后自动生效 */
    private fun switchTheme(m: String) {
        if (MobileTheme.mode(this) == m) return
        MobileTheme.setMode(this, m)
        renderTheme()
        recreate()
    }

    private fun field(hint: String, value: String): EditText = EditText(this).apply {
        this.hint = hint
        setText(value)
        isSingleLine = true
        textSize = 14f
        setTextColor(MUi.color(this@MobileSettingsActivity, R.color.m_text))
        setHintTextColor(MUi.color(this@MobileSettingsActivity, R.color.m_text_3))
        layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.dp(this@MobileSettingsActivity, 44))
        setPadding(MUi.dp(this@MobileSettingsActivity, 10), 0, MUi.dp(this@MobileSettingsActivity, 10), 0)
        background = MUi.round(this@MobileSettingsActivity, MUi.color(this@MobileSettingsActivity, R.color.m_surface_2), 10)
    }

    /** 名字 + 网址同一行，名字占 30% */
    private fun sourceRow(
        box: LinearLayout,
        nameHint: String, nameValue: String,
        urlHint: String, urlValue: String,
    ): Pair<EditText, EditText> {
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        val name = field(nameHint, nameValue).apply {
            layoutParams = LinearLayout.LayoutParams(0, MUi.dp(this@MobileSettingsActivity, 44), 3f).apply {
                marginEnd = MUi.dp(this@MobileSettingsActivity, 8)
            }
        }
        val url = field(urlHint, urlValue).apply {
            layoutParams = LinearLayout.LayoutParams(0, MUi.dp(this@MobileSettingsActivity, 44), 7f)
        }
        row.addView(name)
        row.addView(url)
        box.addView(row)
        return name to url
    }

    private fun action(label: String, onClick: () -> Unit): TextView = MUi.text(this, label, 14f, R.color.m_on_accent).apply {
        layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.dp(this@MobileSettingsActivity, 40)).apply {
            topMargin = MUi.dp(this@MobileSettingsActivity, 10)
        }
        gravity = Gravity.CENTER
        setPadding(MUi.dp(this@MobileSettingsActivity, 18), 0, MUi.dp(this@MobileSettingsActivity, 18), 0)
        background = MUi.round(this@MobileSettingsActivity, MUi.color(this@MobileSettingsActivity, R.color.m_accent), 20)
        isClickable = true
        setOnClickListener { onClick() }
    }

    private fun addConfigBlock() {
        val box = section("点播接口")
        val (cfgN, cfgU) = sourceRow(box, "源名", ConfigRepository.getConfigName(this),
            "接口地址（JSON 订阅）", ConfigRepository.getConfigUrl(this))
        cfgName = cfgN
        cfgUrl = cfgU
        cfgStatus = MUi.text(this, configStatusText(), 12f, R.color.m_text_3).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.WRAP).apply { topMargin = MUi.dp(this@MobileSettingsActivity, 8) }
        }
        box.addView(cfgStatus)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(action("保存并加载") {
            val url = cfgUrl.text.toString().trim()
            if (url.isBlank()) { Toast.makeText(this, "请输入地址", Toast.LENGTH_SHORT).show(); return@action }
            // 换了地址但名字没改，就别把旧接口名带过去，交给域名自动命名
            val typed = cfgName.text.toString().trim()
            val old = ConfigRepository.getConfigName(this)
            val name = if (typed == old && url != ConfigRepository.getConfigUrl(this)) "" else typed
            ConfigRepository.saveConfigUrl(this, url, name)
            cfgName.setText(ConfigRepository.getConfigName(this))
            cfgStatus.text = "正在加载…"
            lifecycleScope.launch {
                val r = ConfigRepository.load(this@MobileSettingsActivity)
                cfgStatus.text = if (r.isSuccess) "已加载 ${TvConfigParseCount(r.getOrThrow().second)} 个站点"
                else "加载失败：${r.exceptionOrNull()?.message}"
                renderSaved()
                renderSites()
            }
        })
        box.addView(row)
        body.addView(box)
    }

    private fun configStatusText(): String =
        "当前：${ConfigRepository.getConfigName(this)} · ${ConfigRepository.cachedConfig(this)?.sites?.size ?: 0} 个站点"

    private fun TvConfigParseCount(json: String): Int = try {
        com.cubacupa.mytvbox.TvConfig.parse(json).sites.size
    } catch (_: Throwable) { 0 }

    private fun addLiveBlock() {
        val box = section("直播源")
        val (liveN, liveU) = sourceRow(box, "源名", ConfigRepository.getLiveName(this),
            "m3u / txt 地址", ConfigRepository.getLiveUrl(this))
        liveName = liveN
        liveUrl = liveU
        liveStatus = MUi.text(this, liveStatusText(), 12f, R.color.m_text_3).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.WRAP).apply { topMargin = MUi.dp(this@MobileSettingsActivity, 8) }
        }
        box.addView(liveStatus)
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(action("保存并校验") {
            val url = liveUrl.text.toString().trim()
            if (url.isBlank()) { Toast.makeText(this, "请输入地址", Toast.LENGTH_SHORT).show(); return@action }
            liveStatus.text = "正在读取频道表…"
            lifecycleScope.launch {
                val r = runCatching { LiveApi.load(this@MobileSettingsActivity, url) }
                liveStatus.text = if (r.isSuccess) "可用 · ${r.getOrThrow().sumOf { it.channels.size }} 个频道"
                else "读取失败：${r.exceptionOrNull()?.message}"
                if (r.isSuccess) {
                    // 手填地址优先于接口绑定，绑定关系一并清掉，免得状态行对不上
                    ConfigRepository.clearLiveFrom(this@MobileSettingsActivity)
                    ConfigRepository.saveLiveUrl(this@MobileSettingsActivity, url, liveName.text.toString().trim())
                    liveStatus.text = "当前：${ConfigRepository.getLiveName(this@MobileSettingsActivity)} · 可用"
                    renderSaved()
                }
            }
        })
        val follow = MUi.text(this, "跟随点播源", 14f, R.color.m_accent).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.dp(this@MobileSettingsActivity, 40)).apply {
                topMargin = MUi.dp(this@MobileSettingsActivity, 10); marginStart = MUi.dp(this@MobileSettingsActivity, 10)
            }
            gravity = Gravity.CENTER; isClickable = true
            setOnClickListener {
                ConfigRepository.clearLiveUrl(this@MobileSettingsActivity)
                liveUrl.setText(ConfigRepository.getLiveUrl(this@MobileSettingsActivity))
                liveName.setText(ConfigRepository.getLiveName(this@MobileSettingsActivity))
                refreshLiveStatus()
                renderSaved()
                Toast.makeText(this@MobileSettingsActivity, "已跟随点播源", Toast.LENGTH_SHORT).show()
            }
        }
        row.addView(follow)
        box.addView(row)
        body.addView(box)
    }

    private fun liveStatusText(): String {
        if (ConfigRepository.getLiveFrom(this).isNotBlank()) {
            val n = ConfigRepository.liveFromSites(this).size
            return "当前：${ConfigRepository.getLiveFromName(this)} · $n 个直播站点"
        }
        val cfgLive = ConfigRepository.cachedConfig(this)?.lives?.firstOrNull { it.url.isNotBlank() }
        val name = ConfigRepository.getLiveName(this).ifBlank { cfgLive?.name.orEmpty().ifBlank { "未配置" } }
        val fromCfg = ConfigRepository.getLiveUrl(this) == cfgLive?.url
        return "当前：$name" + if (fromCfg) "（跟随点播源）" else ""
    }

    /** 原 TVBox 配置里的 lives 常指向手机本地代理，盒子上不可达 */
    private fun isLocalAddr(url: String): Boolean {
        val u = url.lowercase()
        return u.contains("127.0.0.1") || u.contains("localhost") || u.contains("0.0.0.0")
    }

    private fun refreshLiveStatus() {
        if (::liveStatus.isInitialized) {
            liveStatus.text = liveStatusText()
            liveUrl.setText(ConfigRepository.getLiveUrl(this))
            liveName.setText(ConfigRepository.getLiveName(this))
        }
    }

    /** 豆瓣 + 网盘登录：App 级，一次登录换源通用 */
    private fun addNetDiskBlock() {
        netDiskBox = section("豆瓣和网盘登录")
        netDiskBox.addView(MUi.text(this,
            "扫码登录一次，各站共用；换接口不用重新登录",
            12f, R.color.m_text_3).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply {
                bottomMargin = MUi.dp(this@MobileSettingsActivity, 8)
            }
        })
        body.addView(netDiskBox)
        renderNetDisks()
    }

    private fun renderNetDisks() {
        if (!::netDiskBox.isInitialized) return
        netDiskBox.findViewWithTag<LinearLayout>("netdisk_list")?.let { netDiskBox.removeView(it) }
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            tag = "netdisk_list"
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP)
        }
        for (d in NetLoginActivity.ALL_DISKS) {
            val on = NetLoginActivity.isLogged(this, d)
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply { topMargin = MUi.dp(this@MobileSettingsActivity, 6) }
                setPadding(MUi.dp(this@MobileSettingsActivity, 10), MUi.dp(this@MobileSettingsActivity, 7),
                    MUi.dp(this@MobileSettingsActivity, 8), MUi.dp(this@MobileSettingsActivity, 7))
                background = MUi.round(this@MobileSettingsActivity,
                    MUi.color(this@MobileSettingsActivity, R.color.m_surface_2), 10)
                isClickable = true
                setOnClickListener { NetLoginActivity.open(this@MobileSettingsActivity, d.key) }
            }
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, MUi.WRAP, 1f)
            }
            col.addView(MUi.text(this, d.name, 13f, R.color.m_text, bold = on))
            col.addView(MUi.text(this, if (on) "已登录" else "未登录", 11f,
                if (on) R.color.m_accent else R.color.m_text_3))
            row.addView(col)
            row.addView(MUi.text(this, if (on) "管理" else "登录", 12f, R.color.m_accent).apply {
                gravity = Gravity.CENTER
                setPadding(MUi.dp(this@MobileSettingsActivity, 12), 0, MUi.dp(this@MobileSettingsActivity, 4), 0)
            })
            list.addView(row)
        }
        netDiskBox.addView(list)
    }

    private fun addRuleBlock() {
        val box = section("Kazumi 规则")
        val input = field("粘贴规则 JSON 或订阅地址", "")
        box.addView(input)
        val importBtn = action("导入规则") {}.apply {
            setOnClickListener {
                if (importing) return@setOnClickListener
                val raw = input.text.toString().trim()
                if (raw.isBlank()) {
                    Toast.makeText(this@MobileSettingsActivity, "请输入规则", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                // 下载要几秒，先把按钮锁住并显示进度，避免以为没反应反复点
                importing = true
                text = "正在导入…"
                alpha = 0.55f
                lifecycleScope.launch {
                    val r = runCatching { KazumiStore.import(this@MobileSettingsActivity, raw) }
                    importing = false
                    text = "导入规则"
                    alpha = 1f
                    val msg = r.fold({ "规则已导入" }, { "导入失败：${it.message}" })
                    Toast.makeText(this@MobileSettingsActivity, msg, Toast.LENGTH_SHORT).show()
                    renderRules()
                }
            }
        }
        box.addView(importBtn)
        ruleBox = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply { topMargin = MUi.dp(this@MobileSettingsActivity, 10) }
        }
        box.addView(ruleBox)
        body.addView(box)
    }

    private fun renderRules() {
        ruleBox.removeAllViews()
        val rules = KazumiStore.list(this)
        if (rules.isEmpty()) {
            ruleBox.addView(MUi.text(this, "还没有规则", 12f, R.color.m_text_3))
            return
        }
        rules.forEach { r ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.dp(this@MobileSettingsActivity, 38))
            }
            row.addView(MUi.text(this, r.name, 13f, R.color.m_text).apply {
                layoutParams = LinearLayout.LayoutParams(0, MUi.WRAP, 1f)
            })
            row.addView(MUi.text(this, "删除", 12f, R.color.m_danger).apply {
                isClickable = true
                setOnClickListener {
                    KazumiStore.remove(this@MobileSettingsActivity, r.key)
                    renderRules()
                }
            })
            ruleBox.addView(row)
        }
    }

    /** 当前配置的站点列表：已在 Default 里的给「删除」，不在的给「收录」 */
    private fun addSitesBlock() {
        sitesBox = section("站点列表")
        sitesBox.addView(MUi.text(this, "属于 Default 的可以删除，不属于的点「收录」加进 Default",
            12f, R.color.m_text_3).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply {
                bottomMargin = MUi.dp(this@MobileSettingsActivity, 4)
            }
        })
        body.addView(sitesBox)
        renderSites()
    }

    private fun renderSites() {
        if (!::sitesBox.isInitialized) return
        sitesBox.findViewWithTag<LinearLayout>("site_list")?.let { sitesBox.removeView(it) }
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            tag = "site_list"
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP)
        }
        val sites = ConfigRepository.cachedConfig(this)?.sites.orEmpty()
        if (sites.isEmpty()) {
            list.addView(MUi.text(this, "当前配置里没有站点", 12f, R.color.m_text_3))
            sitesBox.addView(list)
            return
        }
        // 两个清单先取一次，111 个站点别逐行读 prefs
        val removedIds = MySitesStore.removed(this).toSet()
        val collectedIds = MySitesStore.collected(this).map { MySitesStore.siteId(it) }.toSet()
        sites.forEach { s ->
            val inDefault = if (MySitesStore.isBuiltin(s.api)) {
                MySitesStore.normApi(s.api) !in removedIds
            } else {
                MySitesStore.siteId(s) in collectedIds
            }
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply {
                    topMargin = MUi.dp(this@MobileSettingsActivity, 6)
                }
                setPadding(MUi.dp(this@MobileSettingsActivity, 10), MUi.dp(this@MobileSettingsActivity, 7),
                    MUi.dp(this@MobileSettingsActivity, 8), MUi.dp(this@MobileSettingsActivity, 7))
                background = MUi.round(
                    this@MobileSettingsActivity,
                    MUi.color(this@MobileSettingsActivity, R.color.m_surface_2), 10,
                )
            }
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, MUi.WRAP, 1f)
            }
            col.addView(MUi.text(this, s.name, 13f, R.color.m_text).apply {
                isSingleLine = true
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            col.addView(MUi.text(this, s.api, 10f, R.color.m_text_3).apply {
                isSingleLine = true
                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            })
            row.addView(col)
            if (inDefault) {
                row.addView(chip("删除", false, danger = true) {
                    val msg = MySitesStore.removeSite(this@MobileSettingsActivity, s)
                    Toast.makeText(this@MobileSettingsActivity, msg, Toast.LENGTH_SHORT).show()
                    renderSites()
                    renderSaved()
                })
            } else {
                row.addView(chip("收录", true) {
                    val msg = MySitesStore.addToDefault(this@MobileSettingsActivity, s)
                    Toast.makeText(this@MobileSettingsActivity, msg, Toast.LENGTH_SHORT).show()
                    renderSites()
                    renderSaved()
                })
            }
            list.addView(row)
        }
        sitesBox.addView(list)
        // 删/收了站点，上面那行站点数也跟着变；正在加载时别抢状态
        if (::cfgStatus.isInitialized && !cfgStatus.text.toString().startsWith("正在")) {
            cfgStatus.text = configStatusText()
        }
    }

    /** 已保存的接口：每行带 点播 / 直播 / 删除，点哪个就把对应的当前源切过去 */
    private fun addSavedBlock() {
        savedBox = section("已保存接口")
        savedBox.addView(MUi.text(this,
            "「点播」设为当前点播源，「直播」设为当前直播源；一个接口里有多个直播站点时，直播页右上角会全部列出来",
            12f, R.color.m_text_3).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply {
                bottomMargin = MUi.dp(this@MobileSettingsActivity, 4)
            }
        })
        body.addView(savedBox)
        renderSaved()
    }

    private fun chip(label: String, active: Boolean, danger: Boolean = false, onClick: () -> Unit): TextView {
        val fg = when {
            danger -> MUi.color(this, R.color.m_danger)
            active -> MUi.color(this, R.color.m_accent)
            else -> MUi.color(this, R.color.m_text_2)
        }
        return MUi.text(this, label, 12f, R.color.m_text_2, bold = active).apply {
            setTextColor(fg)
            gravity = Gravity.CENTER
            setPadding(MUi.dp(this@MobileSettingsActivity, 11), 0, MUi.dp(this@MobileSettingsActivity, 11), 0)
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.dp(this@MobileSettingsActivity, 30)).apply {
                marginStart = MUi.dp(this@MobileSettingsActivity, 6)
            }
            background = MUi.round(
                this@MobileSettingsActivity,
                MUi.color(this@MobileSettingsActivity, if (active) R.color.m_accent_soft else R.color.m_surface),
                15,
                MUi.color(this@MobileSettingsActivity, if (active) R.color.m_accent else R.color.m_line),
            )
            isClickable = true
            setOnClickListener { onClick() }
        }
    }

    private fun renderSaved() {
        if (!::savedBox.isInitialized) return
        savedBox.findViewWithTag<LinearLayout>("saved_list")?.let { savedBox.removeView(it) }
        val list = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            tag = "saved_list"
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP)
        }
        val curCfg = ConfigRepository.getConfigUrl(this)
        val liveFrom = ConfigRepository.getLiveFrom(this)
        ConfigRepository.saved(this).forEach { s ->
            val vodActive = s.url == curCfg
            // 没单独绑接口时直播跟随点播，同一个接口也算「当前直播」
            val liveActive = if (liveFrom.isNotBlank()) s.url == liveFrom else vodActive
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply {
                    topMargin = MUi.dp(this@MobileSettingsActivity, 8)
                }
                setPadding(MUi.dp(this@MobileSettingsActivity, 10), MUi.dp(this@MobileSettingsActivity, 8),
                    MUi.dp(this@MobileSettingsActivity, 8), MUi.dp(this@MobileSettingsActivity, 8))
                background = MUi.round(
                    this@MobileSettingsActivity,
                    MUi.color(this@MobileSettingsActivity, R.color.m_surface_2), 10,
                )
            }
            val col = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = LinearLayout.LayoutParams(0, MUi.WRAP, 1f)
            }
            col.addView(MUi.text(this, s.name, 14f, R.color.m_text, bold = vodActive || liveActive).apply {
                isSingleLine = true
                ellipsize = android.text.TextUtils.TruncateAt.END
            })
            col.addView(MUi.text(this, if (s.url.isBlank()) "内置" else s.url, 10f, R.color.m_text_3).apply {
                isSingleLine = true
                ellipsize = android.text.TextUtils.TruncateAt.MIDDLE
            })
            row.addView(col)
            row.addView(chip("点播", vodActive) { switchVod(s) })
            row.addView(chip("直播", liveActive) { switchLive(s) })
            if (!BuiltinDefault.isBuiltinUrl(s.url)) {
                row.addView(chip("删除", false, danger = true) { deleteSaved(s) })
            }
            list.addView(row)
        }
        savedBox.addView(list)
    }

    private fun switchVod(s: ConfigRepository.Saved) {
        ConfigRepository.saveConfigUrl(this, s.url, s.name)
        cfgUrl.setText(s.url)
        cfgName.setText(s.name)
        cfgStatus.text = "正在加载…"
        renderSaved()
        Toast.makeText(this, "点播源：${s.name}", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val r = ConfigRepository.load(this@MobileSettingsActivity)
            cfgStatus.text = if (r.isSuccess) "已加载 ${TvConfigParseCount(r.getOrThrow().second)} 个站点"
            else "加载失败：${r.exceptionOrNull()?.message}"
            refreshLiveStatus()
            renderSaved()
            renderSites()
        }
    }

    private fun switchLive(s: ConfigRepository.Saved) {
        Toast.makeText(this, "正在读取该接口的直播源…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val lives = ConfigRepository.livesOf(this@MobileSettingsActivity, s.url).getOrElse {
                Toast.makeText(this@MobileSettingsActivity, "读取失败：${it.message}", Toast.LENGTH_SHORT).show()
                return@launch
            }.filterNot { isLocalAddr(it.url) }
            if (lives.isEmpty()) {
                Toast.makeText(this@MobileSettingsActivity, "该接口没有可用的直播源", Toast.LENGTH_SHORT).show()
                return@launch
            }
            ConfigRepository.saveLiveFrom(this@MobileSettingsActivity, s.url, s.name, lives)
            refreshLiveStatus()
            renderSaved()
            Toast.makeText(this@MobileSettingsActivity,
                "直播源：${s.name}（${lives.size} 个站点）", Toast.LENGTH_SHORT).show()
        }
    }

    private fun deleteSaved(s: ConfigRepository.Saved) {
        if (BuiltinDefault.isBuiltinUrl(s.url)) return
        val wasVod = s.url == ConfigRepository.getConfigUrl(this)
        ConfigRepository.forget(this, s.url)
        if (wasVod) {
            // 删掉正在用的接口，回落到 Default，不留空指针
            ConfigRepository.saveConfigUrl(this, BuiltinDefault.URL, BuiltinDefault.NAME)
            cfgUrl.setText(BuiltinDefault.URL)
            cfgName.setText(BuiltinDefault.NAME)
            lifecycleScope.launch {
                ConfigRepository.load(this@MobileSettingsActivity)
                cfgStatus.text = configStatusText()
                refreshLiveStatus()
                renderSaved()
                renderSites()
            }
        }
        cfgStatus.text = configStatusText()
        refreshLiveStatus()
        renderSaved()
        renderSites()
        Toast.makeText(this, "已删除 ${s.name}", Toast.LENGTH_SHORT).show()
    }
}
