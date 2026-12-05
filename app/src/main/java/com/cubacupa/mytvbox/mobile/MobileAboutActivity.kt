package com.cubacupa.mytvbox.mobile

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.widget.NestedScrollView
import com.cubacupa.mytvbox.R

/** 手机关于页：紧凑一屏，运行时设备信息 + 打赏码 */
class MobileAboutActivity : AppCompatActivity() {

    companion object {
        fun open(ctx: Context) = ctx.startActivity(Intent(ctx, MobileAboutActivity::class.java))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val scroll = NestedScrollView(this).apply { setBackgroundColor(MUi.color(this@MobileAboutActivity, R.color.m_bg)) }
        val box = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP)
        }
        scroll.addView(box)
        setContentView(scroll)
        box.addView(MUi.header(this, "关于", back = { finish() }))

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply {
                setMargins(MUi.dp(this@MobileAboutActivity, 14), MUi.dp(this@MobileAboutActivity, 16),
                    MUi.dp(this@MobileAboutActivity, 14), MUi.dp(this@MobileAboutActivity, 20))
            }
            background = MUi.round(this@MobileAboutActivity, MUi.color(this@MobileAboutActivity, R.color.m_surface), 14)
            setPadding(MUi.dp(this@MobileAboutActivity, 18), MUi.dp(this@MobileAboutActivity, 18),
                MUi.dp(this@MobileAboutActivity, 18), MUi.dp(this@MobileAboutActivity, 18))
        }
        val version = try { packageManager.getPackageInfo(packageName, 0).versionName.orEmpty() } catch (_: Throwable) { "" }
        val info = listOf(
            "版本" to version,
            "包名" to packageName,
            "设备" to android.os.Build.MODEL,
            "系统" to "Android ${android.os.Build.VERSION.RELEASE} (API ${android.os.Build.VERSION.SDK_INT})",
        )
        info.forEach { (k, v) ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply { bottomMargin = MUi.dp(this@MobileAboutActivity, 8) }
            }
            row.addView(MUi.text(this, k, 13f, R.color.m_text_3).apply {
                layoutParams = LinearLayout.LayoutParams(MUi.dp(this@MobileAboutActivity, 60), MUi.WRAP)
            })
            row.addView(MUi.text(this, v, 13f, R.color.m_text).apply {
                layoutParams = LinearLayout.LayoutParams(0, MUi.WRAP, 1f)
            })
            card.addView(row)
        }
        card.addView(MUi.divider(this).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.dp(this@MobileAboutActivity, 1)).apply {
                topMargin = MUi.dp(this@MobileAboutActivity, 10); bottomMargin = MUi.dp(this@MobileAboutActivity, 10)
            }
        })
        card.addView(MUi.text(this, "赞赏", 15f, R.color.m_text, bold = true))
        val qr = android.widget.ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.dp(this@MobileAboutActivity, 180), MUi.dp(this@MobileAboutActivity, 180)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                topMargin = MUi.dp(this@MobileAboutActivity, 10)
            }
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            setImageResource(R.drawable.supportme)
        }
        card.addView(qr)
        card.addView(MUi.text(this, "扫码请我喝杯咖啡 · 金额可改", 12f, R.color.m_text_3).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply { topMargin = MUi.dp(this@MobileAboutActivity, 8) }
            gravity = Gravity.CENTER_HORIZONTAL
        })
        card.addView(MUi.divider(this).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.dp(this@MobileAboutActivity, 1)).apply {
                topMargin = MUi.dp(this@MobileAboutActivity, 16)
            }
        })
        card.addView(LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isClickable = true
            setOnClickListener { MobileLicensesActivity.open(this@MobileAboutActivity) }
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.dp(this@MobileAboutActivity, 44))
            addView(MUi.text(this@MobileAboutActivity, "开源许可", 13f, R.color.m_text).apply {
                layoutParams = LinearLayout.LayoutParams(0, MUi.WRAP, 1f)
            })
            addView(MUi.text(this@MobileAboutActivity, "›", 16f, R.color.m_text_3))
        })
        box.addView(card)
    }
}
