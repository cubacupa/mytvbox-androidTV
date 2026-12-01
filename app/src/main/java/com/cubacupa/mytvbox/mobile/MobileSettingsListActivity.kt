package com.cubacupa.mytvbox.mobile

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.TextUtils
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
import com.cubacupa.mytvbox.MySitesStore
import com.cubacupa.mytvbox.R
import kotlinx.coroutines.launch

/**
 * 设置里的长列表页。
 *
 * 站点列表动辄上百条，全铺在设置首页会把「豆瓣和网盘登录」这类入口推到很下面，
 * 找一次要滑半天。首页只留一行入口，具体内容放到这里。
 */
class MobileSettingsListActivity : AppCompatActivity() {

    companion object {
        private const val KEY = "kind"
        const val SAVED = "saved"
        const val SITES = "sites"
        const val NETDISK = "netdisk"
        const val RULES = "rules"
        fun open(ctx: Context, kind: String) {
            ctx.startActivity(Intent(ctx, MobileSettingsListActivity::class.java).putExtra(KEY, kind))
        }
        fun titleOf(kind: String): String = when (kind) {
            SAVED -> "已保存接口"
            NETDISK -> "豆瓣和网盘登录"
            RULES -> "Kazumi 规则"
            else -> "站点列表"
        }
    }

    private lateinit var body: LinearLayout
    private var kind = SITES
    private var importing = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        kind = intent.getStringExtra(KEY) ?: SITES
        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.setBackgroundColor(MUi.color(this, R.color.m_bg))
        setContentView(root)
        root.addView(MUi.header(this, titleOf(kind), back = { finish() }))

        val scroll = NestedScrollView(this)
        body = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP)
        }
        scroll.addView(body)
        root.addView(scroll, LinearLayout.LayoutParams(MUi.MATCH, 0, 1f))
        render()
    }

    override fun onResume() {
        super.onResume()
        // 从登录页、切换源回来都要重新画一遍
        if (::body.isInitialized) render()
    }

    private fun render() {
        body.removeAllViews()
        when (kind) {
            SAVED -> renderSaved()
            NETDISK -> renderNetDisks()
            RULES -> renderRules()
            else -> renderSites()
        }
    }

    // ---------- 通用小件 ----------

    private fun note(text: String) {
        body.addView(MUi.text(this, text, 12f, R.color.m_text_3).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply {
                setMargins(MUi.dp(this@MobileSettingsListActivity, 16), MUi.dp(this@MobileSettingsListActivity, 12),
                    MUi.dp(this@MobileSettingsListActivity, 16), MUi.dp(this@MobileSettingsListActivity, 4))
            }
        })
    }

    /** 白底卡片，装一组行 */
    private fun listCard(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply {
            setMargins(MUi.dp(this@MobileSettingsListActivity, 14), MUi.dp(this@MobileSettingsListActivity, 8),
                MUi.dp(this@MobileSettingsListActivity, 14), MUi.dp(this@MobileSettingsListActivity, 14))
        }
        background = MUi.round(this@MobileSettingsListActivity,
            MUi.color(this@MobileSettingsListActivity, R.color.m_surface), 14)
        setPadding(MUi.dp(this@MobileSettingsListActivity, 10), MUi.dp(this@MobileSettingsListActivity, 4),
            MUi.dp(this@MobileSettingsListActivity, 10), MUi.dp(this@MobileSettingsListActivity, 10))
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
            setPadding(MUi.dp(this@MobileSettingsListActivity, 11), 0, MUi.dp(this@MobileSettingsListActivity, 11), 0)
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.dp(this@MobileSettingsListActivity, 30)).apply {
                marginStart = MUi.dp(this@MobileSettingsListActivity, 6)
            }
            background = MUi.round(
                this@MobileSettingsListActivity,
                MUi.color(this@MobileSettingsListActivity, if (active) R.color.m_accent_soft else R.color.m_surface),
                15,
                MUi.color(this@MobileSettingsListActivity, if (active) R.color.m_accent else R.color.m_line),
            )
            isClickable = true
            setOnClickListener { onClick() }
        }
    }

    private fun rowBox(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply {
            topMargin = MUi.dp(this@MobileSettingsListActivity, 6)
        }
        setPadding(MUi.dp(this@MobileSettingsListActivity, 10), MUi.dp(this@MobileSettingsListActivity, 8),
            MUi.dp(this@MobileSettingsListActivity, 8), MUi.dp(this@MobileSettingsListActivity, 8))
        background = MUi.round(this@MobileSettingsListActivity,
            MUi.color(this@MobileSettingsListActivity, R.color.m_surface_2), 10)
    }

    private fun twoLine(title: String, sub: String, bold: Boolean = false): LinearLayout {
        val col = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, MUi.WRAP, 1f)
        }
        col.addView(MUi.text(this, title, 13f, R.color.m_text, bold = bold).apply {
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.END
        })
        col.addView(MUi.text(this, sub, 10f, R.color.m_text_3).apply {
            isSingleLine = true
            ellipsize = TextUtils.TruncateAt.MIDDLE
        })
        return col
    }

    // ---------- 已保存接口 ----------

    private fun renderSaved() {
        note("「点播」设为当前点播源，「直播」设为当前直播源；一个接口里有多个直播站点时，直播页右上角会全部列出来")
        val card = listCard()
        val curCfg = ConfigRepository.getConfigUrl(this)
        val liveFrom = ConfigRepository.getLiveFrom(this)
        ConfigRepository.saved(this).forEach { s ->
            val vodActive = s.url == curCfg
            // 没单独绑接口时直播跟随点播，同一个接口也算「当前直播」
            val liveActive = if (liveFrom.isNotBlank()) s.url == liveFrom else vodActive
            val row = rowBox()
            row.addView(twoLine(s.name, if (s.url.isBlank()) "内置" else s.url, vodActive || liveActive))
            row.addView(chip("点播", vodActive) { switchVod(s) })
            row.addView(chip("直播", liveActive) { switchLive(s) })
            if (!BuiltinDefault.isBuiltinUrl(s.url)) {
                row.addView(chip("删除", false, danger = true) { deleteSaved(s) })
            }
            card.addView(row)
        }
        body.addView(card)
    }

    private fun switchVod(s: ConfigRepository.Saved) {
        ConfigRepository.saveConfigUrl(this, s.url, s.name)
        Toast.makeText(this, "点播源：${s.name}", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            ConfigRepository.load(this@MobileSettingsListActivity)
            renderSaved()
        }
    }

    private fun switchLive(s: ConfigRepository.Saved) {
        Toast.makeText(this, "正在读取该接口的直播源…", Toast.LENGTH_SHORT).show()
        lifecycleScope.launch {
            val lives = ConfigRepository.livesOf(this@MobileSettingsListActivity, s.url).getOrElse {
                Toast.makeText(this@MobileSettingsListActivity, "读取失败：${it.message}", Toast.LENGTH_SHORT).show()
                return@launch
            }.filterNot { isLocalAddr(it.url) }
            if (lives.isEmpty()) {
                Toast.makeText(this@MobileSettingsListActivity, "该接口没有可用的直播源", Toast.LENGTH_SHORT).show()
                return@launch
            }
            ConfigRepository.saveLiveFrom(this@MobileSettingsListActivity, s.url, s.name, lives)
            renderSaved()
            Toast.makeText(this@MobileSettingsListActivity,
                "直播源：${s.name}（${lives.size} 个站点）", Toast.LENGTH_SHORT).show()
        }
    }

    private fun deleteSaved(s: ConfigRepository.Saved) {
        if (BuiltinDefault.isBuiltinUrl(s.url)) return
        val wasVod = s.url == ConfigRepository.getConfigUrl(this)
        ConfigRepository.forget(this, s.url)
        if (wasVod) {
            lifecycleScope.launch {
                // 删掉正在用的接口，回落到 Default，别留空
                ConfigRepository.saveConfigUrl(this@MobileSettingsListActivity, BuiltinDefault.URL, BuiltinDefault.NAME)
                ConfigRepository.load(this@MobileSettingsListActivity)
                renderSaved()
            }
        } else {
            renderSaved()
        }
        Toast.makeText(this, "已删除 ${s.name}", Toast.LENGTH_SHORT).show()
    }

    /** 原 TVBox 配置里的 lives 常指向手机本地代理，盒子上不可达 */
    private fun isLocalAddr(url: String): Boolean {
        val u = url.lowercase()
        return u.contains("127.0.0.1") || u.contains("localhost") || u.contains("0.0.0.0")
    }

    // ---------- 站点列表 ----------

    private fun renderSites() {
        note("属于 Default 的可以删除，不属于的点「收录」加进 Default")
        val card = listCard()
        val sites = ConfigRepository.cachedConfig(this)?.sites.orEmpty()
        if (sites.isEmpty()) {
            card.addView(MUi.text(this, "当前配置里没有站点", 12f, R.color.m_text_3))
            body.addView(card)
            return
        }
        // 两个清单先取一次，上百个站点别逐行读 prefs
        val removedIds = MySitesStore.removed(this).toSet()
        val collectedIds = MySitesStore.collected(this).map { MySitesStore.siteId(it) }.toSet()
        sites.forEach { s ->
            val inDefault = if (MySitesStore.isBuiltin(s.api)) {
                MySitesStore.normApi(s.api) !in removedIds
            } else {
                MySitesStore.siteId(s) in collectedIds
            }
            val row = rowBox()
            row.addView(twoLine(s.name, s.api))
            if (inDefault) {
                row.addView(chip("删除", false, danger = true) {
                    val msg = MySitesStore.removeSite(this@MobileSettingsListActivity, s)
                    Toast.makeText(this@MobileSettingsListActivity, msg, Toast.LENGTH_SHORT).show()
                    renderSites()
                })
            } else if (!MySitesStore.canCollect(s)) {
                // 要配套 jar / 本地代理才跑得起来的站，收进 Default 也带不起来，不给收录入口
            } else {
                row.addView(chip("收录", true) {
                    val msg = MySitesStore.addToDefault(this@MobileSettingsListActivity, s)
                    Toast.makeText(this@MobileSettingsListActivity, msg, Toast.LENGTH_SHORT).show()
                    renderSites()
                })
            }
            card.addView(row)
        }
        body.addView(card)
    }

    // ---------- 豆瓣和网盘 ----------

    private fun renderNetDisks() {
        note("扫码登录一次，各站共用；换接口不用重新登录")
        val card = listCard()
        for (d in NetLoginActivity.ALL_DISKS) {
            val on = NetLoginActivity.isLogged(this, d)
            val row = rowBox().apply {
                isClickable = true
                setOnClickListener { NetLoginActivity.open(this@MobileSettingsListActivity, d.key) }
            }
            row.addView(twoLine(d.name, if (on) "已登录" else "未登录", on))
            row.addView(MUi.text(this, if (on) "管理" else "登录", 12f, R.color.m_accent).apply {
                gravity = Gravity.CENTER
                setPadding(MUi.dp(this@MobileSettingsListActivity, 12), 0, MUi.dp(this@MobileSettingsListActivity, 4), 0)
            })
            card.addView(row)
        }
        body.addView(card)
    }

    // ---------- Kazumi 规则 ----------

    private fun renderRules() {
        val card = listCard()
        val input = EditText(this).apply {
            hint = "粘贴规则 JSON 或订阅地址"
            isSingleLine = true
            textSize = 14f
            setTextColor(MUi.color(this@MobileSettingsListActivity, R.color.m_text))
            setHintTextColor(MUi.color(this@MobileSettingsListActivity, R.color.m_text_3))
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.dp(this@MobileSettingsListActivity, 44))
            setPadding(MUi.dp(this@MobileSettingsListActivity, 10), 0, MUi.dp(this@MobileSettingsListActivity, 10), 0)
            background = MUi.round(this@MobileSettingsListActivity,
                MUi.color(this@MobileSettingsListActivity, R.color.m_surface_2), 10)
        }
        card.addView(input)
        val btn = MUi.text(this, "导入规则", 14f, R.color.m_on_accent).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.dp(this@MobileSettingsListActivity, 42)).apply {
                topMargin = MUi.dp(this@MobileSettingsListActivity, 10)
            }
            gravity = Gravity.CENTER
            background = MUi.round(this@MobileSettingsListActivity,
                MUi.color(this@MobileSettingsListActivity, R.color.m_accent), 21)
            isClickable = true
            setOnClickListener {
                if (importing) return@setOnClickListener
                val raw = input.text.toString().trim()
                if (raw.isBlank()) {
                    Toast.makeText(this@MobileSettingsListActivity, "请输入规则", Toast.LENGTH_SHORT).show()
                    return@setOnClickListener
                }
                // 下载要几秒，先锁住按钮并显示进度，避免以为没反应反复点
                importing = true
                text = "正在导入…"
                alpha = 0.55f
                lifecycleScope.launch {
                    val r = runCatching { KazumiStore.import(this@MobileSettingsListActivity, raw) }
                    importing = false
                    val msg = r.fold({ "规则已导入" }, { "导入失败：${it.message}" })
                    Toast.makeText(this@MobileSettingsListActivity, msg, Toast.LENGTH_SHORT).show()
                    renderRules()
                }
            }
        }
        card.addView(btn)
        body.addView(card)

        val rules = KazumiStore.list(this)
        val listCard = listCard()
        if (rules.isEmpty()) {
            listCard.addView(MUi.text(this, "还没有规则", 12f, R.color.m_text_3).apply {
                setPadding(MUi.dp(this@MobileSettingsListActivity, 10), MUi.dp(this@MobileSettingsListActivity, 8),
                    MUi.dp(this@MobileSettingsListActivity, 10), MUi.dp(this@MobileSettingsListActivity, 8))
            })
        } else {
            rules.forEach { r ->
                val row = rowBox()
                row.addView(MUi.text(this, r.name, 13f, R.color.m_text).apply {
                    layoutParams = LinearLayout.LayoutParams(0, MUi.WRAP, 1f)
                    isSingleLine = true
                    ellipsize = TextUtils.TruncateAt.END
                })
                row.addView(chip("删除", false, danger = true) {
                    KazumiStore.remove(this@MobileSettingsListActivity, r.key)
                    renderRules()
                })
                listCard.addView(row)
            }
        }
        body.addView(listCard)
    }
}
