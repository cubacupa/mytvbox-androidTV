package com.cubacupa.mytvbox

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/** 开源许可页：第三方组件的版权与许可全文，遥控器返回键关闭。 */
class LicensesActivity : AppCompatActivity() {

    companion object {
        fun open(ctx: Context) = ctx.startActivity(Intent(ctx, LicensesActivity::class.java))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(ContextCompat.getColor(this@LicensesActivity, R.color.bg_root))
        }

        val bar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(20), 0, dp(20), 0)
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(46),
            )
        }
        bar.addView(TextView(this).apply {
            text = "开源许可"
            textSize = 22f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(ContextCompat.getColor(this@LicensesActivity, R.color.text_primary))
        })
        bar.addView(TextView(this).apply {
            text = "返回键关闭"
            textSize = 11.5f
            setTextColor(ContextCompat.getColor(this@LicensesActivity, R.color.text_dim))
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT,
            ).apply { marginStart = dp(10) }
        })
        root.addView(bar)

        val scroll = ScrollView(this).apply {
            isFocusable = true
            isVerticalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f,
            )
        }
        scroll.addView(TextView(this).apply {
            text = Licenses.plain(this@LicensesActivity)
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setLineSpacing(dp(2).toFloat(), 1f)
            setTextColor(ContextCompat.getColor(this@LicensesActivity, R.color.text_body))
            setPadding(dp(20), dp(2), dp(20), dp(16))
        })
        root.addView(scroll)

        setContentView(root)
        scroll.requestFocus()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
