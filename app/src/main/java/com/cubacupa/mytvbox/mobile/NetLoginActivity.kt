package com.cubacupa.mytvbox.mobile

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import com.cubacupa.mytvbox.ChipFlowLayout
import com.cubacupa.mytvbox.DoubanStore
import com.cubacupa.mytvbox.NetDiskLogin
import com.cubacupa.mytvbox.NetDiskResolver
import com.cubacupa.mytvbox.R

/**
 * 网盘扫码登录页：四家全部直出二维码，不加载网盘官网。
 *  - 百度：自建 QR 页（WebView 同源三步，cookie 由 qrbdusslogin 写入）
 *  - 夸克/UC/阿里：纯 HTTP 拿 token → 本地画码 → 轮询换 cookie
 *  - 115：官网登录页跑在隐藏 WebView 里，码抠出来放大
 *
 * 登录态落到 WebView 进程级 CookieManager，播放页嗅探 WebView 打开分享链时自动带上，
 * 一次登录换源通用。
 *
 * 单家的出码流程在 [NetLoginFlow]；这里只负责「换哪一家」和「清掉登录」。
 */
class NetLoginActivity : AppCompatActivity() {

    companion object {
        private const val KEY = "disk"
        const val DOUBAN_KEY = "douban"
        /** 豆瓣不是网盘，登录态走 DoubanStore，单独造一个 Disk 进登录列表 */
        val DOUBAN_DISK = NetDiskLogin.Disk(DOUBAN_KEY, "豆瓣", "https://www.douban.com/", listOf("dbcl2"))
        val ALL_DISKS get() = NetDiskLogin.DISKS + DOUBAN_DISK

        /** 统一的登录态判断，设置页与登录页共用 */
        fun isLogged(ctx: Context, d: NetDiskLogin.Disk): Boolean = when (d.key) {
            DOUBAN_KEY -> DoubanStore.hasCookie()
            // 阿里播放取流要账号令牌，只有 cookie 标记的旧登录态等于播不了，按未登录处理
            "ali" -> NetDiskLogin.isLoggedIn(ctx, d) && NetDiskResolver.hasAliToken()
            else -> NetDiskLogin.isLoggedIn(ctx, d)
        }

        /** 清掉一家的登录态：豆瓣走 DoubanStore，其余删 cookie 与标记位 */
        fun clearLogged(ctx: Context, d: NetDiskLogin.Disk) {
            if (d.key == DOUBAN_KEY) DoubanStore.saveCookie("") else NetDiskLogin.clear(ctx, d)
        }

        fun open(ctx: Context, key: String) {
            ctx.startActivity(Intent(ctx, NetLoginActivity::class.java).putExtra(KEY, key))
        }
    }

    private lateinit var disk: NetDiskLogin.Disk
    private lateinit var chipsBox: ChipFlowLayout
    private lateinit var host: FrameLayout
    private lateinit var loggedView: LinearLayout
    private lateinit var clearBtn: TextView
    private var flow: NetLoginFlow? = null

    private fun isLogged(d: NetDiskLogin.Disk): Boolean = Companion.isLogged(this, d)

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val key = intent.getStringExtra(KEY).orEmpty()
        disk = ALL_DISKS.firstOrNull { it.key == key } ?: NetDiskLogin.DISKS.first()

        val root = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.setBackgroundColor(MUi.color(this, R.color.m_bg))
        root.addView(MUi.header(this, "豆瓣和网盘登录", back = { finish() },
            action = "完成" to { flow?.checkNow(); finish() }))

        // 网盘一行排不下就换行，手机上别硬挤成一条超出屏幕
        chipsBox = ChipFlowLayout(this).apply {
            centerRows = true
            setPadding(MUi.dp(this@NetLoginActivity, 14), MUi.dp(this@NetLoginActivity, 8),
                MUi.dp(this@NetLoginActivity, 14), 0)
        }
        root.addView(chipsBox)

        host = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, 0, 1f)
        }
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
        host.addView(loggedView)
        root.addView(host)

        clearBtn = MUi.text(this, "清除当前登录", 13f, R.color.m_danger).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.dp(this@NetLoginActivity, 46))
            gravity = Gravity.CENTER
            isClickable = true
            setOnClickListener {
                clearLogged(this@NetLoginActivity, disk)
                Toast.makeText(this@NetLoginActivity, "已清除 ${disk.name} 登录", Toast.LENGTH_SHORT).show()
                loadDisk()
            }
        }
        root.addView(clearBtn)
        setContentView(root)

        renderChips()
        loadDisk()
    }

    /** 已登录的直接显示状态，不再出码；未登录才直出二维码 */
    private fun loadDisk() {
        flow?.let {
            it.stop()
            host.removeView(it.view)
        }
        flow = null
        if (isLogged(disk)) {
            loggedView.visibility = View.VISIBLE
            clearBtn.visibility = View.VISIBLE
            return
        }
        loggedView.visibility = View.GONE
        clearBtn.visibility = View.GONE
        val f = NetLoginFlow(this, disk, qrDp = 260, fillHeight = true, headPadDp = 16,
            onLogged = { onLogged() })
        host.addView(f.view, FrameLayout.LayoutParams(MUi.MATCH, MUi.MATCH))
        flow = f
        f.start()
    }

    private fun onLogged() {
        if (isFinishing || isDestroyed) return
        Toast.makeText(this, "${disk.name} 已登录", Toast.LENGTH_SHORT).show()
        renderChips()
        loadDisk()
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
    }

    override fun onPause() {
        flow?.onHostPause()
        super.onPause()
    }

    override fun onResume() {
        super.onResume()
        flow?.onHostResume()
    }

    override fun onDestroy() {
        flow?.stop()
        flow = null
        super.onDestroy()
    }
}
