package com.cubacupa.mytvbox.mobile

import android.content.Context
import android.graphics.Typeface
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import com.cubacupa.mytvbox.R
import com.cubacupa.mytvbox.VodMarkStore

/** 我的：收藏/历史/设置/关于四个入口，显示条目数 */
internal class MobileProfileView(private val activity: AppCompatActivity) : LinearLayout(activity),
    MobileTabLifecycle {

    private val ctx: Context get() = context

    init {
        orientation = LinearLayout.VERTICAL
        setBackgroundColor(MUi.color(ctx, R.color.m_bg))
        buildUi()
    }

    private fun buildUi() {
        addView(MUi.text(ctx, "我的", 20f, R.color.m_text, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply {
                setMargins(MUi.dp(ctx, 18), MUi.dp(ctx, 22), 0, MUi.dp(ctx, 14))
            }
        })
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply {
                setMargins(MUi.dp(ctx, 14), 0, MUi.dp(ctx, 14), MUi.dp(ctx, 14))
            }
            background = MUi.round(ctx, MUi.color(ctx, R.color.m_surface), 14)
            setPadding(MUi.dp(ctx, 4), MUi.dp(ctx, 4), MUi.dp(ctx, 4), MUi.dp(ctx, 4))
        }
        card.addView(row(R.drawable.ic_me_fav, "我的收藏", "${VodMarkStore.favs(ctx).size} 部") {
            MobileMarkActivity.open(activity, com.cubacupa.mytvbox.VodMarkActivity.MODE_FAV)
        })
        card.addView(MUi.divider(ctx))
        card.addView(row(R.drawable.ic_nav_hist, "观看历史", "${VodMarkStore.history(ctx).size} 部") {
            MobileMarkActivity.open(activity, com.cubacupa.mytvbox.VodMarkActivity.MODE_HISTORY)
        })
        card.addView(MUi.divider(ctx))
        card.addView(row(R.drawable.ic_me_set, "设置", "站点 / 规则 / 豆瓣") {
            MobileSettingsActivity.open(activity)
        })
        card.addView(MUi.divider(ctx))
        card.addView(row(R.drawable.ic_nav_about, "关于", "版本 / 打赏") {
            MobileAboutActivity.open(activity)
        })
        addView(card)
    }

    /** 四个入口用同一套线条图标（和电视导航栏同族），不再混 emoji 和符号字符 */
    private fun row(iconRes: Int, title: String, sub: String, onClick: () -> Unit): LinearLayout {
        val r = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.dp(ctx, 64))
            setPadding(MUi.dp(ctx, 14), 0, MUi.dp(ctx, 14), 0)
            isClickable = true
            setOnClickListener { onClick() }
        }
        r.addView(android.widget.ImageView(ctx).apply {
            setImageResource(iconRes)
            setColorFilter(MUi.color(ctx, R.color.m_accent))
            layoutParams = LinearLayout.LayoutParams(MUi.dp(ctx, 34), MUi.dp(ctx, 34))
            setPadding(MUi.dp(ctx, 6), MUi.dp(ctx, 6), MUi.dp(ctx, 6), MUi.dp(ctx, 6))
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        })
        val box = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(0, MUi.WRAP, 1f)
        }
        box.addView(MUi.text(ctx, title, 15f, R.color.m_text))
        box.addView(MUi.text(ctx, sub, 12f, R.color.m_text_3).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.WRAP).apply { topMargin = MUi.dp(ctx, 2) }
        })
        r.addView(box)
        r.addView(MUi.text(ctx, "›", 22f, R.color.m_text_3).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.WRAP)
        })
        return r
    }

    override fun onShow() {
        // 收藏数可能在详情页变了；重建数量那两行太重，这里只更新数字
        val card = getChildAt(1) as? LinearLayout ?: return
        val fav = card.getChildAt(0) as? LinearLayout ?: return
        val hist = card.getChildAt(2) as? LinearLayout ?: return
        (fav.getChildAt(1) as? LinearLayout)?.getChildAt(1)?.let {
            (it as TextView).text = "${VodMarkStore.favs(ctx).size} 部"
        }
        (hist.getChildAt(1) as? LinearLayout)?.getChildAt(1)?.let {
            (it as TextView).text = "${VodMarkStore.history(ctx).size} 部"
        }
    }
}
