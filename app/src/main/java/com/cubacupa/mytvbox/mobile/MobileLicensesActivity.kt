package com.cubacupa.mytvbox.mobile

import android.content.Context
import android.content.Intent
import android.graphics.Typeface
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.NestedScrollView
import com.cubacupa.mytvbox.Licenses
import com.cubacupa.mytvbox.R

/** 手机开源许可页：第三方组件的版权与许可全文 */
class MobileLicensesActivity : AppCompatActivity() {

    companion object {
        fun open(ctx: Context) = ctx.startActivity(Intent(ctx, MobileLicensesActivity::class.java))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val scroll = NestedScrollView(this).apply {
            setBackgroundColor(MUi.color(this@MobileLicensesActivity, R.color.m_bg))
        }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP)
        }
        scroll.addView(box)
        setContentView(scroll)
        box.addView(MUi.header(this, "开源许可", back = { finish() }))

        box.addView(TextView(this).apply {
            text = Licenses.plain(this@MobileLicensesActivity)
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setLineSpacing(MUi.dp(this@MobileLicensesActivity, 2).toFloat(), 1f)
            setTextColor(MUi.color(this@MobileLicensesActivity, R.color.m_text))
            setPadding(
                MUi.dp(this@MobileLicensesActivity, 16), MUi.dp(this@MobileLicensesActivity, 12),
                MUi.dp(this@MobileLicensesActivity, 16), MUi.dp(this@MobileLicensesActivity, 28),
            )
        })
    }
}
