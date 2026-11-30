package com.cubacupa.mytvbox.mobile

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.ContextCompat
import com.cubacupa.mytvbox.R

/** 手机端共用 UI 工具：全部代码构建，跟 TV 端一样不依赖 Material 包 */
internal object MUi {
    fun dp(ctx: Context, v: Int): Int =
        TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, v.toFloat(), ctx.resources.displayMetrics).toInt()

    fun color(ctx: Context, id: Int): Int = ContextCompat.getColor(ctx, id)

    fun text(
        ctx: Context, value: String, size: Float = 14f,
        colorId: Int = R.color.m_text, bold: Boolean = false,
    ) = TextView(ctx).apply {
        text = value
        setTextSize(TypedValue.COMPLEX_UNIT_SP, size)
        setTextColor(color(ctx, colorId))
        if (bold) paintFlags = paintFlags or android.graphics.Paint.FAKE_BOLD_TEXT_FLAG
        includeFontPadding = false
    }

    /** 圆角实心块，可当背景或按钮 */
    fun round(ctx: Context, fill: Int, radiusDp: Int = 10, stroke: Int = 0, strokePx: Int = 1): GradientDrawable =
        GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(ctx, radiusDp).toFloat()
            setColor(fill)
            if (stroke != 0) setStroke(strokePx, stroke)
        }

    /** 刷新 chip 的选中外观。isSelected 本身不会改变静态 drawable，必须显式重设 */
    fun chipState(chip: TextView, selected: Boolean) {
        val ctx = chip.context
        chip.setTextColor(color(ctx, if (selected) R.color.m_accent else R.color.m_text_2))
        chip.background = round(
            ctx,
            if (selected) color(ctx, R.color.m_accent_soft) else color(ctx, R.color.m_surface),
            radiusDp = 18,
            stroke = color(ctx, if (selected) R.color.m_accent else R.color.m_line),
        )
    }

    /** 可点击的胶囊 chip */
    fun chip(
        ctx: Context, label: String, selected: Boolean = false,
        onClick: ((View) -> Unit)? = null,
    ): TextView = text(ctx, label, 13f).apply {
        gravity = Gravity.CENTER
        setPadding(dp(ctx, 16), 0, dp(ctx, 16), 0)
        chipState(this, selected)
        isClickable = true
        isFocusable = true
        minHeight = dp(ctx, 36)
        if (onClick != null) setOnClickListener { onClick(this) }
    }

    /** 带水波纹的卡片 */
    fun card(ctx: Context, radiusDp: Int = 12): GradientDrawable = round(ctx, color(ctx, R.color.m_surface), radiusDp)

    fun ripple(ctx: Context, content: android.graphics.drawable.Drawable): RippleDrawable =
        RippleDrawable(
            ColorStateList.valueOf(color(ctx, R.color.m_ripple)),
            content, null,
        )

    fun divider(ctx: Context): View = View(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(MATCH, dp(ctx, 1))
        setBackgroundColor(color(ctx, R.color.m_line))
    }

    const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
    const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT

    /** 给底部导航条加系统手势条高度，避免被 Android 16 的手势条压住 */
    fun bottomInset(view: View) {
        view.setOnApplyWindowInsetsListener { v, insets ->
            val bars = insets.getInsets(android.view.WindowInsets.Type.navigationBars())
            v.setPadding(
                v.paddingLeft, v.paddingTop, v.paddingRight,
                maxOf(v.paddingBottom, bars.bottom),
            )
            insets
        }
    }

    fun lp(w: Int, h: Int, weight: Float = 0f) = LinearLayout.LayoutParams(w, h, weight)

    /** 顶部页标题栏（返回 + 标题 + 右侧动作） */
    fun header(
        ctx: Context, title: String,
        back: (() -> Unit)? = null,
        action: Pair<String, () -> Unit>? = null,
    ): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
        layoutParams = LinearLayout.LayoutParams(MATCH, dp(ctx, 52))
        setPadding(dp(ctx, 12), 0, dp(ctx, 12), 0)
        setBackgroundColor(color(ctx, R.color.m_surface))
        val backView = text(ctx, "‹", 28f, R.color.m_text).apply {
            layoutParams = lp(dp(ctx, 40), dp(ctx, 44))
            gravity = Gravity.CENTER
            isClickable = true
            if (back != null) setOnClickListener { back() } else visibility = View.INVISIBLE
        }
        addView(backView)
        addView(text(ctx, title, 17f, R.color.m_text, bold = true).apply {
            layoutParams = lp(0, WRAP, 1f)
            gravity = Gravity.CENTER
        })
        if (action != null) {
            addView(text(ctx, action.first, 14f, R.color.m_accent).apply {
                layoutParams = lp(WRAP, dp(ctx, 44))
                gravity = Gravity.CENTER
                setPadding(dp(ctx, 8), 0, dp(ctx, 8), 0)
                isClickable = true
                setOnClickListener { action.second() }
            })
        } else addView(View(ctx).apply { layoutParams = lp(dp(ctx, 40), dp(ctx, 44)) })
        // spider 插件的 Init 会往页面上注入「摸鱼弹幕搜索」入口，这里挡掉。
        // 注入时 TextView 还是空的，文字是随后才设上的，所以要延后检查。
        setOnHierarchyChangeListener(object : ViewGroup.OnHierarchyChangeListener {
            override fun onChildViewAdded(parent: View?, child: View?) {
                fun strip() {
                    val t = (child as? TextView)?.text?.toString().orEmpty()
                    if (t.contains("弹幕搜索") || t.contains("摸鱼")) {
                        (parent as? ViewGroup)?.removeView(child)
                    }
                }
                child?.post { strip() }
                child?.postDelayed({ strip() }, 800)
            }
            override fun onChildViewRemoved(parent: View?, child: View?) {}
        })
    }

    /** 底部弹层容器：半透明遮罩 + 从底部升起的圆角面板 */
    fun bottomSheet(ctx: Context, content: View): FrameLayout {
        val mask = View(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(MATCH, MATCH)
            setBackgroundColor(Color.parseColor("#99000000"))
        }
        val panel = FrameLayout(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(MATCH, WRAP, Gravity.BOTTOM).apply {
                setMargins(0, dp(ctx, 60), 0, 0)
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(color(ctx, R.color.m_surface))
                cornerRadii = floatArrayOf(
                    dp(ctx, 20).toFloat(), dp(ctx, 20).toFloat(),
                    dp(ctx, 20).toFloat(), dp(ctx, 20).toFloat(),
                    0f, 0f, 0f, 0f,
                )
            }
            addView(content)
        }
        return FrameLayout(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(MATCH, MATCH)
            addView(mask)
            addView(panel)
            mask.setOnClickListener { (parent as? ViewGroup)?.removeView(this@apply) }
        }
    }

    /** 右侧抽屉：窄窄一列贴右边，上下留边，四角圆。点遮罩关闭并回调 */
    fun sideSheet(ctx: Context, widthDp: Int, content: View, onDismiss: (() -> Unit)? = null): FrameLayout {
        val mask = View(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(MATCH, MATCH)
            setBackgroundColor(Color.parseColor("#99000000"))
        }
        val panel = FrameLayout(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(dp(ctx, widthDp), MATCH, Gravity.END).apply {
                setMargins(0, dp(ctx, 12), dp(ctx, 12), dp(ctx, 12))
            }
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                setColor(color(ctx, R.color.m_surface))
                cornerRadius = dp(ctx, 16).toFloat()
            }
        }
        panel.addView(content, FrameLayout.LayoutParams(MATCH, MATCH))
        return FrameLayout(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(MATCH, MATCH)
            addView(mask)
            addView(panel)
            mask.setOnClickListener {
                onDismiss?.invoke()
                (parent as? ViewGroup)?.removeView(this@apply)
            }
        }
    }
}
