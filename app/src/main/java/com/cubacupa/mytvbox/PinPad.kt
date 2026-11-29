package com.cubacupa.mytvbox

import android.app.Dialog
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.Window
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 家长锁数字键盘：3×4 网格，不用 EditText + 软键盘。
 * 输满 4 位立刻校验，对则回调并关闭，错则提示并清空；打开后焦点落在 5。
 */
object PinPad {

    /**
     * @param verify 返回 PIN 是否正确；正确时调用 onOk
     */
    fun show(
        ctx: Context,
        title: String,
        verify: (String) -> Boolean,
        onOk: (String) -> Unit,
        onCancel: () -> Unit = {},
    ) {
        val d = Dialog(ctx)
        d.requestWindowFeature(Window.FEATURE_NO_TITLE)
        d.setCancelable(true)
        d.setOnCancelListener { onCancel() }

        val root = FrameLayout(ctx).apply {
            setBackgroundColor(Color.parseColor("#B3000000"))
            setOnClickListener { d.cancel() }
        }
        val pad = dp(ctx, 22)
        val card = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = FrameLayout.LayoutParams(dp(ctx, 340), FrameLayout.LayoutParams.WRAP_CONTENT)
                .apply { gravity = Gravity.CENTER }
            setPadding(pad, pad, pad, dp(ctx, 18))
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#14151C"))
                setStroke(dp(ctx, 1), Color.parseColor("#1AFFFFFF"))
                cornerRadius = dp(ctx, 22).toFloat()
            }
            elevation = dp(ctx, 32).toFloat()
            isClickable = true
        }
        root.addView(card)

        card.addView(TextView(ctx).apply {
            text = title
            textSize = 19f
            setTextColor(Color.parseColor("#FFFFFFFF"))
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            )
        })

        val dots = mutableListOf<View>()
        val dotRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(ctx, 18) }
        }
        repeat(4) { i ->
            val dot = View(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(dp(ctx, 13), dp(ctx, 13)).apply {
                    marginStart = if (i == 0) 0 else dp(ctx, 8)
                }
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(Color.parseColor("#26FFFFFF"))
                }
            }
            dots += dot
            dotRow.addView(dot)
        }
        card.addView(dotRow)

        val err = TextView(ctx).apply {
            textSize = 12f
            setTextColor(Color.parseColor("#FF8B7A"))
            gravity = Gravity.CENTER
            minHeight = dp(ctx, 18)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(ctx, 6) }
        }
        card.addView(err)

        fun paintDots(n: Int) {
            dots.forEachIndexed { i, v ->
                (v.background as? GradientDrawable)?.setColor(
                    Color.parseColor(if (i < n) "#FF8A3D" else "#26FFFFFF"),
                )
            }
        }

        val keys = mutableMapOf<String, TextView>()
        val labels = listOf("1", "2", "3", "4", "5", "6", "7", "8", "9", "清空", "0", "取消")
        val keyColors = ColorStateList(
            arrayOf(intArrayOf(android.R.attr.state_focused), intArrayOf()),
            intArrayOf(Color.parseColor("#150A04"), Color.parseColor("#F5F5F5")),
        )
        val grid = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { topMargin = dp(ctx, 6) }
        }
        for (r in 0..3) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = if (r == 0) 0 else dp(ctx, 10) }
            }
            for (c in 0..2) {
                val label = labels[r * 3 + c]
                val key = TextView(ctx).apply {
                    id = View.generateViewId()
                    text = label
                    textSize = 18f
                    setTextColor(keyColors)
                    gravity = Gravity.CENTER
                    background = ctx.getDrawable(R.drawable.pin_key_bg)
                    isFocusable = true
                    isClickable = true
                    layoutParams = LinearLayout.LayoutParams(
                        0, dp(ctx, 54), 1f,
                    ).apply { marginStart = if (c == 0) 0 else dp(ctx, 10) }
                }
                keys[label] = key
                row.addView(key)
            }
            grid.addView(row)
        }
        card.addView(grid)

        var input = ""
        keys.forEach { (label, key) ->
            key.setOnClickListener {
                when (label) {
                    "清空" -> {
                        input = ""
                        err.text = ""
                        paintDots(0)
                    }
                    "取消" -> { d.cancel() }
                    else -> {
                        if (err.text.isNotEmpty()) err.text = ""
                        input += label
                        paintDots(input.length)
                        if (input.length == 4) {
                            if (verify(input)) {
                                onOk(input)
                                d.dismiss()
                            } else {
                                err.text = "PIN 不对"
                                input = ""
                                paintDots(0)
                            }
                        }
                    }
                }
            }
        }
        for (r in 0..3) {
            for (c in 0..2) {
                val k = keys[labels[r * 3 + c]] ?: continue
                if (r > 0) k.nextFocusUpId = keys[labels[(r - 1) * 3 + c]]!!.id
                if (r < 3) k.nextFocusDownId = keys[labels[(r + 1) * 3 + c]]!!.id
                if (c > 0) k.nextFocusLeftId = keys[labels[r * 3 + c - 1]]!!.id
                if (c < 2) k.nextFocusRightId = keys[labels[r * 3 + c + 1]]!!.id
            }
        }

        d.setContentView(root)
        d.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT)
        }
        d.show()
        keys["5"]?.postDelayed({ if (d.isShowing) keys["5"]?.requestFocus() }, 80)
    }

    private fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()
}
