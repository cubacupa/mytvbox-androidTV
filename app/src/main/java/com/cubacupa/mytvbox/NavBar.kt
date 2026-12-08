package com.cubacupa.mytvbox

import android.content.Intent
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/**
 * 左侧常驻导航：点播 / 直播 / 电台 / 设置。
 * 主页和设置页共用一个，当前页高亮，点自己是空操作、点别的走对应入口。
 *
 * active 的橙色底是独立胶囊（z 序最低，沉在图标下）。
 * 不做跨页滑动动画——低端机上掉帧，直接落位。
 */
object NavBar {

    const val VOD = 0
    const val LIVE = 1
    const val RADIO = 2
    const val SETTINGS = 3
    const val FAV = 4
    const val HISTORY = 5
    const val BGM = 6
    const val ABOUT = 7

    /**
     * 把焦点落到当前页对应的导航项。
     * 切页时新 Activity 默认会把焦点给第一个可聚焦控件（点播），
     * 导致从直播页按下键先跳到直播而不是电台；主页 singleTask 复用时同理。
     */
    fun focusCurrent(bar: LinearLayout) {
        bar.clearFocus()
        findSelected(bar)?.requestFocus()
    }

    private const val NAV_TAG = "nav_item"

    private fun findSelected(v: View): View? {
        if (v.tag === NAV_TAG && v.isSelected) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                val hit = findSelected(v.getChildAt(i))
                if (hit != null) return hit
            }
        }
        return null
    }

    private fun isInside(v: View, parent: ViewGroup): Boolean {
        var cur: View? = v
        while (cur != null) {
            if (cur === parent) return true
            cur = cur.parent as? View
        }
        return false
    }

    fun build(
        host: AppCompatActivity,
        bar: LinearLayout,
        current: Int,
        onSettings: (() -> Unit)? = null,
    ) {
        bar.removeAllViews()

        // 根容器：胶囊沉底，items 在上层
        val root = FrameLayout(host).apply {
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        bar.addView(root)

        val cap = View(host).apply {
            layoutParams = FrameLayout.LayoutParams(dp(host, 74), dp(host, 44)).apply {
                gravity = Gravity.TOP or Gravity.START
            }
            background = ContextCompat.getDrawable(host, R.drawable.nav_cap)
            isClickable = false
            alpha = 0f
        }
        root.addView(cap) // 第一个子 View → z 序最低

        val col = LinearLayout(host).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT,
            )
            setPadding(dp(host, 7), dp(host, 16), dp(host, 7), dp(host, 16))
        }
        root.addView(col)

        // 收藏 / 历史紧跟在点播下面；设置继续压在栏底
        val items = listOf(
            Triple("点播", R.drawable.ic_nav_vod, VOD),
            Triple("番剧", R.drawable.ic_nav_bgm, BGM),
            Triple("收藏", R.drawable.ic_nav_fav, FAV),
            Triple("记录", R.drawable.ic_nav_hist, HISTORY),
            Triple("直播", R.drawable.ic_nav_live, LIVE),
            Triple("电台", R.drawable.ic_nav_radio, RADIO),
            Triple("设置", R.drawable.ic_nav_set, SETTINGS),
            Triple("关于", R.drawable.ic_nav_about, ABOUT),
        )
        var activeView: View? = null
        val views = mutableMapOf<Int, View>()
        for ((label, icon, idx) in items) {
            val v = host.layoutInflater.inflate(R.layout.item_nav, col, false)
            // 每项独立 id + tag：显式 nextFocus 链必须指向唯一 View，
            // 否则系统算不清上下目标（电台和设置之间还隔着占位 View）。
            v.id = View.generateViewId()
            v.tag = NAV_TAG
            views[idx] = v
            v.findViewById<ImageView>(R.id.navIcon).apply {
                setImageResource(icon)
                imageTintList = ContextCompat.getColorStateList(host, R.color.nav_icon)
            }
            v.findViewById<TextView>(R.id.navLabel).text = label
            v.isSelected = idx == current
            if (idx == current) activeView = v
            v.setOnClickListener {
                if (idx == current) return@setOnClickListener
                // 先把旧页结束掉：栈里不叠着上一页，新页 resume 时系统少做一层冻结/保存，
                // 低端盒子上这一段就是点完导航到画面出现之间最明显的迟滞。
                // 主页不能 finish：它是 singleTask 的根，设置页要靠它接 ActivityResult。
                val keepHost = host is MainActivity
                when (idx) {
                    BGM -> BangumiActivity.open(host)
                    VOD -> if (host !is MainActivity) {
                        // 主页是 singleTask：直接起它会自动 finish 掉上面所有页面，
                        // 不能用 finish()——那只是返回上一页，从电台/设置进不去点播。
                        host.startActivity(Intent(host, MainActivity::class.java))
                    }
                    FAV -> VodMarkActivity.open(host, VodMarkActivity.MODE_FAV)
                    HISTORY -> VodMarkActivity.open(host, VodMarkActivity.MODE_HISTORY)
                    LIVE -> LiveActivity.open(host)
                    RADIO -> RadioActivity.open(host)
                    SETTINGS -> if (onSettings != null) onSettings() else SettingsActivity.open(host)
                    ABOUT -> AboutActivity.open(host)
                }
                // 主题里已经关了全局转场，这里再兜一层：低端盒子上别为切页等动画
                host.overridePendingTransition(0, 0)
                if (!keepHost) host.finish()
            }
            col.addView(v)
            // 设置/关于压到栏底，和上面几项拉开主次
            if (idx == RADIO) {
                col.addView(View(host).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f,
                    )
                    isFocusable = false
                })
            }
        }

        // 显式上下焦点链，跳过电台和设置之间的占位：
        // 点播↔收藏↔记录↔直播↔电台↔设置。
        val order = listOf(VOD, BGM, FAV, HISTORY, LIVE, RADIO, SETTINGS, ABOUT)
        for (i in order.indices) {
            if (i > 0) views[order[i]]!!.nextFocusUpId = views[order[i - 1]]!!.id
            if (i < order.lastIndex) views[order[i]]!!.nextFocusDownId = views[order[i + 1]]!!.id
        }

        // 布局完成后按 active 项真实坐标落位，不做动画
        col.post {
            val target = activeView ?: return@post
            cap.translationX = target.left.toFloat()
            cap.translationY = target.top.toFloat()
            cap.alpha = 1f
            // 系统默认焦点会落在第一个导航项（点播）；只要当前焦点还在侧栏里，
            // 就改落到本页对应项，这样从直播按下键直接到电台，而不是从点播重新走。
            val f = host.currentFocus
            if (f == null || isInside(f, bar)) focusCurrent(bar)
        }
    }

    private fun dp(host: AppCompatActivity, v: Int): Int =
        (v * host.resources.displayMetrics.density).toInt()
}
