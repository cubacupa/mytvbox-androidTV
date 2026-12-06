package com.cubacupa.mytvbox.mobile

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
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
import com.cubacupa.mytvbox.R
import kotlinx.coroutines.launch

/**
 * 手机设置页：主题 / 点播源 / 直播源 + 四个长列表入口。
 *
 * 站点列表动辄上百条，铺在首页会把下面几个入口推到很远，所以列表全部挪进
 * [MobileSettingsListActivity]，首页只留一行入口。
 */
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
    private lateinit var savedSum: TextView
    private lateinit var sitesSum: TextView
    private lateinit var netDiskSum: TextView
    private lateinit var ruleSum: TextView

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
        addEntryCard()
        addConfigBlock()
        addLiveBlock()
    }

    override fun onResume() {
        super.onResume()
        if (::cfgStatus.isInitialized) {
            cfgStatus.text = configStatusText()
            cfgUrl.setText(ConfigRepository.getConfigUrl(this))
            cfgName.setText(ConfigRepository.getConfigName(this))
        }
        refreshLiveStatus()
        refreshSummaries()
    }

    /** 首页四行入口的副标题，从二级页回来要跟着变 */
    private fun refreshSummaries() {
        if (::savedSum.isInitialized) savedSum.text = savedSummary()
        if (::sitesSum.isInitialized) sitesSum.text = sitesSummary()
        if (::netDiskSum.isInitialized) netDiskSum.text = netDiskSummary()
        if (::ruleSum.isInitialized) ruleSum.text = ruleSummary()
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

    // ---------- 主题 + 四个入口：全部一行，标题在左、状态在右 ----------

    private fun addEntryCard() {
        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply {
                setMargins(MUi.dp(this@MobileSettingsActivity, 14), MUi.dp(this@MobileSettingsActivity, 12),
                    MUi.dp(this@MobileSettingsActivity, 14), 0)
            }
            background = MUi.round(this@MobileSettingsActivity,
                MUi.color(this@MobileSettingsActivity, R.color.m_surface), 14)
            setPadding(0, MUi.dp(this@MobileSettingsActivity, 2), 0, MUi.dp(this@MobileSettingsActivity, 2))
        }
        body.addView(card)

        // 主题：右边是三个小胶囊，点一下直接换
        themeBox = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
        }
        addRow(card, "主题", themeBox, clickable = false, onClick = null)
        renderTheme()

        savedSum = textRow(card, "已保存接口", savedSummary()) {
            MobileSettingsListActivity.open(this, MobileSettingsListActivity.SAVED)
        }
        sitesSum = textRow(card, "站点列表", sitesSummary()) {
            MobileSettingsListActivity.open(this, MobileSettingsListActivity.SITES)
        }
        netDiskSum = textRow(card, "网盘登录", netDiskSummary()) {
            MobileSettingsListActivity.open(this, MobileSettingsListActivity.NETDISK)
        }
        ruleSum = textRow(card, "Kazumi 规则", ruleSummary()) {
            MobileSettingsListActivity.open(this, MobileSettingsListActivity.RULES)
        }
    }

    /** 右侧灰字 + ›，长度不够就省略，别把左边的标题挤没了 */
    private fun valueText(value: String): TextView = MUi.text(this, value, 13f, R.color.m_text_2).apply {
        isSingleLine = true
        ellipsize = android.text.TextUtils.TruncateAt.END
        gravity = Gravity.END
    }

    /**
     * 一行：左边标题，右边任意视图（文字 / 胶囊 / ›）。
     */
    private fun addRow(
        card: LinearLayout,
        title: String,
        right: View,
        clickable: Boolean = true,
        onClick: (() -> Unit)?,
    ) {
        if (card.childCount > 0) {
            card.addView(View(this).apply {
                layoutParams = LinearLayout.LayoutParams(MUi.MATCH, 1).apply {
                    marginStart = MUi.dp(this@MobileSettingsActivity, 16)
                }
                setBackgroundColor(MUi.color(this@MobileSettingsActivity, R.color.m_line))
            })
        }
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.dp(this@MobileSettingsActivity, 50))
            setPadding(MUi.dp(this@MobileSettingsActivity, 16), 0,
                MUi.dp(this@MobileSettingsActivity, 10), 0)
            if (clickable) {
                isClickable = true
                setOnClickListener { onClick?.invoke() }
            }
        }
        row.addView(MUi.text(this, title, 15f, R.color.m_text).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.WRAP)
        })
        val holder = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, MUi.WRAP, 1f).apply {
                marginStart = MUi.dp(this@MobileSettingsActivity, 10)
            }
        }
        holder.addView(right, LinearLayout.LayoutParams(MUi.WRAP, MUi.WRAP))
        if (clickable) {
            holder.addView(MUi.text(this, "›", 20f, R.color.m_text_3).apply {
                setPadding(MUi.dp(this@MobileSettingsActivity, 8), 0, 0, 0)
            })
        }
        row.addView(holder)
        card.addView(row)
    }

    /** 一行「标题 + 右侧说明 + ›」，返回右侧那行说明，方便回来刷新 */
    private fun textRow(card: LinearLayout, title: String, value: String, onClick: () -> Unit): TextView {
        val v = valueText(value)
        addRow(card, title, v, clickable = true, onClick = onClick)
        return v
    }

    private fun renderTheme() {
        themeBox.removeAllViews()
        val cur = MobileTheme.mode(this)
        listOf(
            MobileTheme.LIGHT to "浅色",
            MobileTheme.DARK to "深色",
            MobileTheme.SYSTEM to "跟随系统",
        ).forEach { (m, label) ->
            themeBox.addView(themeChip(label, active = m == cur) { switchTheme(m) })
        }
    }

    private fun themeChip(label: String, active: Boolean, onClick: () -> Unit): TextView =
        MUi.text(this, label, 12f, R.color.m_text_2, bold = active).apply {
            setTextColor(MUi.color(this@MobileSettingsActivity,
                if (active) R.color.m_accent else R.color.m_text_3))
            gravity = Gravity.CENTER
            setPadding(MUi.dp(this@MobileSettingsActivity, 9), 0, MUi.dp(this@MobileSettingsActivity, 9), 0)
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.dp(this@MobileSettingsActivity, 28)).apply {
                marginStart = MUi.dp(this@MobileSettingsActivity, 4)
            }
            background = MUi.round(this@MobileSettingsActivity,
                MUi.color(this@MobileSettingsActivity,
                    if (active) R.color.m_accent_soft else R.color.m_surface_2),
                14,
                MUi.color(this@MobileSettingsActivity,
                    if (active) R.color.m_accent else R.color.m_line))
            isClickable = true
            setOnClickListener { onClick() }
        }

    /** 换主题只改 night mode，配色是另一套同名资源，重建后自动生效 */
    private fun switchTheme(m: String) {
        if (MobileTheme.mode(this) == m) return
        MobileTheme.setMode(this, m)
        renderTheme()
        recreate()
    }

    // ---------- 表单小件 ----------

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
        bindAutoName(url, name, nameValue)
        return name to url
    }

    /**
     * 输入网址就跟着填名字：有汉字用汉字（`.../王二小.json` → 王二小），
     * 没有就用文件名（`.../fty.json` → fty）。
     * 用户手改过名字就不再覆盖，只在名字还空着或还是上次自动填的值时才跟。
     */
    private fun bindAutoName(url: EditText, name: EditText, initialName: String) {
        var lastAuto = initialName.trim()
        var programmatic = false
        url.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                if (programmatic) return
                val u = s?.toString()?.trim().orEmpty()
                val typed = name.text.toString().trim()
                if (typed.isNotEmpty() && typed != lastAuto) return
                val auto = if (u.isBlank()) "" else ConfigRepository.labelOf(u)
                if (auto == typed) return
                lastAuto = auto
                programmatic = true
                name.setText(auto)
                name.setSelection(auto.length)
                programmatic = false
            }
        })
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

    /** 次级按钮：清空这种不该比「保存」更抢眼 */
    private fun ghost(label: String, danger: Boolean = false, onClick: () -> Unit): TextView =
        MUi.text(this, label, 14f, if (danger) R.color.m_danger else R.color.m_text_2).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.dp(this@MobileSettingsActivity, 40)).apply {
                topMargin = MUi.dp(this@MobileSettingsActivity, 10)
                marginStart = MUi.dp(this@MobileSettingsActivity, 10)
            }
            gravity = Gravity.CENTER
            setPadding(MUi.dp(this@MobileSettingsActivity, 16), 0, MUi.dp(this@MobileSettingsActivity, 16), 0)
            background = MUi.round(this@MobileSettingsActivity,
                MUi.color(this@MobileSettingsActivity, R.color.m_surface_2), 20)
            isClickable = true
            setOnClickListener { onClick() }
        }

    // ---------- 点播源 ----------

    private fun addConfigBlock() {
        val box = section("点播源")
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
            // 换了地址但名字没改，就别把旧接口名带过去，交给地址自动命名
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
                refreshSummaries()
            }
        })
        row.addView(ghost("清空", danger = true) { clearConfig() })
        box.addView(row)
        body.addView(box)
    }

    /** 点播源不能真的空着，清空就是回到内置 Default */
    private fun clearConfig() {
        ConfigRepository.saveConfigUrl(this, BuiltinDefault.URL, BuiltinDefault.NAME)
        cfgUrl.setText(ConfigRepository.getConfigUrl(this))
        cfgName.setText(ConfigRepository.getConfigName(this))
        cfgStatus.text = "正在加载…"
        lifecycleScope.launch {
            ConfigRepository.load(this@MobileSettingsActivity)
            cfgStatus.text = configStatusText()
            refreshSummaries()
        }
        Toast.makeText(this, "已清空，切回 Default", Toast.LENGTH_SHORT).show()
    }

    private fun configStatusText(): String =
        "当前：${ConfigRepository.getConfigName(this)} · ${ConfigRepository.cachedConfig(this)?.sites?.size ?: 0} 个站点"

    private fun TvConfigParseCount(json: String): Int = try {
        com.cubacupa.mytvbox.TvConfig.parse(json).sites.size
    } catch (_: Throwable) { 0 }

    // ---------- 直播源 ----------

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
                    refreshSummaries()
                }
            }
        })
        row.addView(ghost("跟随点播源") { followLive() })
        row.addView(ghost("清空", danger = true) { clearLive() })
        box.addView(row)
        body.addView(box)
    }

    /** 回到「跟随点播源」：手填地址和接口绑定一起清掉，直播页用点播配置里的 lives */
    private fun followLive() {
        ConfigRepository.clearLiveUrl(this)
        liveName.setText(ConfigRepository.getLiveName(this))
        liveUrl.setText(ConfigRepository.getLiveUrl(this))
        liveStatus.text = liveStatusText()
        refreshSummaries()
        Toast.makeText(this, "已跟随点播源", Toast.LENGTH_SHORT).show()
    }

    /** 清空就是真空：地址、源名、绑定、跟随回退一起清掉，不再自动填入点播源的直播源 */
    private fun clearLive() {
        ConfigRepository.clearLiveReally(this)
        liveName.setText("")
        liveUrl.setText("")
        liveStatus.text = liveStatusText()
        refreshSummaries()
        Toast.makeText(this, "已清空", Toast.LENGTH_SHORT).show()
    }

    private fun liveStatusText(): String {
        if (ConfigRepository.liveCleared(this)) return "当前：未配置"
        if (ConfigRepository.getLiveFrom(this).isNotBlank()) {
            val n = ConfigRepository.liveFromSites(this).size
            return "当前：${ConfigRepository.getLiveFromName(this)} · $n 个直播站点"
        }
        val cfgLive = ConfigRepository.cachedConfig(this)?.lives?.firstOrNull { it.url.isNotBlank() }
        val name = ConfigRepository.getLiveName(this).ifBlank { cfgLive?.name.orEmpty().ifBlank { "未配置" } }
        val fromCfg = ConfigRepository.getLiveUrl(this) == cfgLive?.url
        return "当前：$name" + if (fromCfg) "（跟随点播源）" else ""
    }

    private fun refreshLiveStatus() {
        if (::liveStatus.isInitialized) {
            liveStatus.text = liveStatusText()
            liveUrl.setText(ConfigRepository.getLiveUrl(this))
            liveName.setText(ConfigRepository.getLiveName(this))
        }
    }

    // ---------- 摘要文案 ----------

    private fun savedSummary(): String {
        val n = ConfigRepository.saved(this).size
        return "$n 个 · 当前 ${ConfigRepository.getConfigName(this)}"
    }

    private fun sitesSummary(): String {
        val n = ConfigRepository.cachedConfig(this)?.sites?.size ?: 0
        return if (n == 0) "当前配置里没有站点" else "$n 个站点"
    }

    private fun netDiskSummary(): String {
        val all = NetLoginActivity.ALL_DISKS
        val on = all.count { NetLoginActivity.isLogged(this, it) }
        return "$on/${all.size} 已登录"
    }

    private fun ruleSummary(): String {
        val n = KazumiStore.list(this).size
        return if (n == 0) "还没有规则" else "$n 条规则"
    }
}
