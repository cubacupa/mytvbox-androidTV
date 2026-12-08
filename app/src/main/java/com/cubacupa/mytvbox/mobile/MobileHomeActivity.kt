package com.cubacupa.mytvbox.mobile

import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.cubacupa.mytvbox.R

/**
 * 手机竖屏主页：底部 4 Tab（点播 / 直播 / 电台 / 我的）。
 * 各 Tab 是独立 View，切走时只改可见性——直播/电台播放器不因切 Tab 被杀掉。
 */
class MobileHomeActivity : AppCompatActivity() {

    private lateinit var content: FrameLayout
    private lateinit var tabBar: LinearLayout
    private val tabs = mutableListOf<Pair<String, () -> View>>()
    private val views = mutableMapOf<Int, View>()
    private var current = -1
    private var themeMode = MobileTheme.SYSTEM

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        themeMode = MobileTheme.mode(this)
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = android.graphics.drawable.ColorDrawable(MUi.color(this@MobileHomeActivity, R.color.m_bg))
        }
        content = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, 0, 1f)
        }
        root.addView(content)
        tabBar = buildTabBar()
        MUi.bottomInset(tabBar)
        root.addView(tabBar)
        setContentView(root)

        tabs += "点播" to { MobileVodView(this@MobileHomeActivity) }
        tabs += "番剧" to { MobileBangumiView(this@MobileHomeActivity) }
        tabs += "直播" to { MobileLiveView(this@MobileHomeActivity) }
        tabs += "电台" to { MobileRadioView(this@MobileHomeActivity) }
        tabs += "我的" to { MobileProfileView(this@MobileHomeActivity) }
        buildTabViews()
        select(0)
    }

    /** 在设置页换了主题后回到这里，颜色还是旧的，重建一次换另一套 */
    override fun onResume() {
        super.onResume()
        val now = MobileTheme.mode(this)
        if (now != themeMode) {
            themeMode = now
            recreate()
            return
        }
        // 从设置页退回来不一定经过切 Tab（比如直接从点播页点进设置），
        // 这里补一次自查：接口地址、站点清单、收藏数量变了的话，当前页自己会重载
        (views[current] as? MobileTabLifecycle)?.onShow()
    }

    private fun buildTabBar(): LinearLayout = LinearLayout(this).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.dp(this@MobileHomeActivity, 60))
        setBackgroundColor(MUi.color(this@MobileHomeActivity, R.color.m_surface))
        elevation = MUi.dp(this@MobileHomeActivity, 6).toFloat()
    }

    private fun buildTabViews() {
        tabBar.removeAllViews()
        tabs.forEachIndexed { idx, (label, _) ->
            tabBar.addView(TextView(this).apply {
                text = label
                gravity = Gravity.CENTER
                layoutParams = LinearLayout.LayoutParams(0, MUi.MATCH, 1f)
                setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14f)
                isClickable = true
                setOnClickListener { select(idx) }
                tag = label
            })
        }
    }

    private fun select(idx: Int) {
        if (idx !in tabs.indices) return
        if (current == idx) return
        current = idx
        val v = views.getOrPut(idx) { tabs[idx].second() }
        for (i in 0 until content.childCount) content.getChildAt(i).visibility = View.GONE
        if (v.parent == null) content.addView(v, FrameLayout.LayoutParams(MUi.MATCH, MUi.MATCH))
        v.visibility = View.VISIBLE
        for (i in 0 until tabBar.childCount) {
            val tv = tabBar.getChildAt(i) as TextView
            val on = i == idx
            tv.setTextColor(MUi.color(this, if (on) R.color.m_accent else R.color.m_text_3))
            tv.paintFlags = if (on) tv.paintFlags or android.graphics.Paint.FAKE_BOLD_TEXT_FLAG
            else tv.paintFlags and android.graphics.Paint.FAKE_BOLD_TEXT_FLAG.inv()
        }
        (v as? MobileTabLifecycle)?.onShow()
    }

    override fun onBackPressed() {
        // 主页直接退到桌面，不留一堆空页
        finish()
    }
}

/** Tab 切回前台时刷新（收藏变化等） */
internal interface MobileTabLifecycle {
    fun onShow() {}
}
