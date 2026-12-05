package com.cubacupa.mytvbox

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat

/** 关于页：纯信息，没有按钮和跳转。版本/包名/设备/系统全部运行时读，读不到显示 —。 */
class AboutActivity : AppCompatActivity() {

    companion object {
        fun open(ctx: Context) = ctx.startActivity(Intent(ctx, AboutActivity::class.java))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_about)

        NavBar.build(this, findViewById(R.id.navBar), NavBar.ABOUT)

        val version = safe { packageManager.getPackageInfo(packageName, 0).versionName.orEmpty() }
        val versionPill = findViewById<TextView>(R.id.aboutVersion)
        if (version.isBlank()) {
            versionPill.visibility = LinearLayout.GONE
        } else {
            versionPill.text = "v$version"
        }

        val pkg = safe { packageName }.ifBlank { "com.moviebox.tv" }
        val model = safe {
            listOf(Build.MANUFACTURER, Build.MODEL).filter { it.isNotBlank() }
                .distinct().joinToString(" ").ifBlank { "—" }
        }.ifBlank { "—" }
        val os = safe {
            val r = Build.VERSION.RELEASE.orEmpty()
            if (r.isBlank()) "—" else "$r · API ${Build.VERSION.SDK_INT}"
        }.ifBlank { "—" }
        val configName = safe {
            ConfigRepository.getConfigName(this).ifBlank { "未载入" }
        }.ifBlank { "未载入" }

        fillEnv(listOf(
            "包名" to pkg,
            "设备" to model,
            "系统" to os,
            "运行库" to "Android · Media3",
            "当前配置" to configName,
        ))
        fillCredits(listOf(
            "豆瓣公开接口" to "评分、类型、片长、剧照",
            "第三方采集站" to "片名、线路、播放地址",
            "Android · Media3" to "界面与媒体播放能力",
        ))
        fillDisclaimer()

        findViewById<TextView>(R.id.aboutLicense).setOnClickListener {
            LicensesActivity.open(this)
        }
    }

    private inline fun <T> safe(block: () -> T): T = try {
        block()
    } catch (_: Throwable) {
        null as T
    }

    /** 键宽 72，值占余下宽度；行距压紧，不加卡片内边距 */
    private fun fillEnv(rows: List<Pair<String, String>>) {
        val box = findViewById<LinearLayout>(R.id.aboutEnvBody)
        for ((k, v) in rows) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(3) }
            }
            row.addView(TextView(this).apply {
                text = k
                textSize = 11.5f
                setTextColor(ContextCompat.getColor(this@AboutActivity, R.color.text_dim))
                layoutParams = LinearLayout.LayoutParams(dp(72), LinearLayout.LayoutParams.WRAP_CONTENT)
            })
            row.addView(TextView(this).apply {
                text = v
                textSize = 11.5f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTextColor(ContextCompat.getColor(this@AboutActivity, R.color.text_body))
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                )
            })
            box.addView(row)
        }
    }

    /** 三行直接排，不撑高度，避免无背景时留大片空白 */
    private fun fillCredits(rows: List<Pair<String, String>>) {
        val box = findViewById<LinearLayout>(R.id.aboutCreditBody)
        for ((k, v) in rows) {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(3) }
            }
            row.addView(TextView(this).apply {
                text = k
                textSize = 11.5f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTextColor(ContextCompat.getColor(this@AboutActivity, R.color.text_body))
                layoutParams = LinearLayout.LayoutParams(dp(120), LinearLayout.LayoutParams.WRAP_CONTENT)
            })
            row.addView(TextView(this).apply {
                text = v
                textSize = 11.5f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                setTextColor(ContextCompat.getColor(this@AboutActivity, R.color.text_dim))
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                )
            })
            box.addView(row)
        }
    }

    private fun fillDisclaimer() {
        val box = findViewById<LinearLayout>(R.id.aboutDisclaimer)
        val lines = listOf(
            "本应用是本地播放器与配置工具，不提供、不上传、不缓存任何影视或直播内容。",
            "全部片源、直播源都来自你自己填入的第三方接口，版权归原权利人，与本应用无关。",
            "第三方源是否可用、是否合规由你自行判断，使用风险自负，请勿用于商业用途或二次分发。",
            "收藏、观看记录、源地址只保存在本机，不联网上报；豆瓣评分与剧照取自豆瓣公开接口。",
        )
        lines.forEachIndexed { i, line ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT,
                ).apply { topMargin = dp(6) }
            }
            row.addView(TextView(this).apply {
                text = "${i + 1}"
                textSize = 9.5f
                gravity = Gravity.CENTER
                setTextColor(ContextCompat.getColor(this@AboutActivity, R.color.on_accent))
                background = ContextCompat.getDrawable(this@AboutActivity, R.drawable.about_num_bg)
                layoutParams = LinearLayout.LayoutParams(dp(16), dp(16))
            })
            row.addView(TextView(this).apply {
                this.text = line
                textSize = 11.5f
                setLineSpacing(dp(3).toFloat(), 1f)
                setTextColor(ContextCompat.getColor(this@AboutActivity, R.color.text_body))
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f,
                ).apply { marginStart = dp(8) }
            })
            box.addView(row)
        }
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()
}
