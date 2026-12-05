package com.cubacupa.mytvbox.mobile

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.cubacupa.mytvbox.R
import com.cubacupa.mytvbox.VodMark
import com.cubacupa.mytvbox.VodMarkActivity
import com.cubacupa.mytvbox.VodMarkStore

/** 手机收藏 / 历史页 */
class MobileMarkActivity : AppCompatActivity() {

    private lateinit var favTab: TextView
    private lateinit var histTab: TextView
    private lateinit var list: RecyclerView
    private lateinit var empty: TextView
    private var mode = VodMarkActivity.MODE_FAV
    private val adapter = MarkAdapter { openDetail(it) }

    companion object {
        fun open(ctx: Context, mode: String) {
            ctx.startActivity(Intent(ctx, MobileMarkActivity::class.java).putExtra("mode", mode))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        mode = intent.getStringExtra("mode") ?: VodMarkActivity.MODE_FAV
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(MUi.color(this@MobileMarkActivity, R.color.m_bg))
        }
        root.addView(MUi.header(this, if (mode == VodMarkActivity.MODE_FAV) "我的收藏" else "观看历史",
            back = { finish() }))

        val tabs = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP)
            setBackgroundColor(MUi.color(this@MobileMarkActivity, R.color.m_surface))
        }
        favTab = MUi.text(this, "收藏", 14f, R.color.m_accent).apply {
            layoutParams = LinearLayout.LayoutParams(0, MUi.dp(this@MobileMarkActivity, 44), 1f)
            gravity = android.view.Gravity.CENTER; isClickable = true
            setOnClickListener { mode = VodMarkActivity.MODE_FAV; render() }
        }
        histTab = MUi.text(this, "历史", 14f, R.color.m_text_2).apply {
            layoutParams = LinearLayout.LayoutParams(0, MUi.dp(this@MobileMarkActivity, 44), 1f)
            gravity = android.view.Gravity.CENTER; isClickable = true
            setOnClickListener { mode = VodMarkActivity.MODE_HISTORY; render() }
        }
        tabs.addView(favTab); tabs.addView(histTab)
        root.addView(tabs)

        val wrap = android.widget.FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, 0, 1f)
        }
        list = RecyclerView(this).apply {
            layoutManager = LinearLayoutManager(this@MobileMarkActivity)
            adapter = this@MobileMarkActivity.adapter
            setPadding(MUi.dp(this@MobileMarkActivity, 10), MUi.dp(this@MobileMarkActivity, 8),
                MUi.dp(this@MobileMarkActivity, 10), MUi.dp(this@MobileMarkActivity, 12))
        }
        wrap.addView(list, android.widget.FrameLayout.LayoutParams(MUi.MATCH, MUi.MATCH))
        empty = MUi.text(this, "还没有记录", 14f, R.color.m_text_3).apply {
            layoutParams = android.widget.FrameLayout.LayoutParams(MUi.WRAP, MUi.WRAP, android.view.Gravity.CENTER)
            visibility = View.GONE
        }
        wrap.addView(empty)
        root.addView(wrap)
        setContentView(root)
        render()
    }

    private fun render() {
        favTab.setTextColor(MUi.color(this, if (mode == VodMarkActivity.MODE_FAV) R.color.m_accent else R.color.m_text_2))
        histTab.setTextColor(MUi.color(this, if (mode == VodMarkActivity.MODE_HISTORY) R.color.m_accent else R.color.m_text_2))
        val all = if (mode == VodMarkActivity.MODE_FAV) VodMarkStore.favs(this) else VodMarkStore.history(this)
        val shown = all
        adapter.submit(shown)
        empty.visibility = if (shown.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun openDetail(mark: VodMark) {
        val site = com.cubacupa.mytvbox.ConfigRepository.cachedConfig(this)?.sites
            ?.firstOrNull { it.key == mark.siteKey }
        if (site == null) {
            val from = mark.configName.ifBlank { "未知接口" }
            android.widget.Toast.makeText(this, "这条记录来自「$from」，当前配置里没有它的站点", android.widget.Toast.LENGTH_SHORT).show()
            return
        }
        MobileDetailActivity.open(this, site, mark.vod, null)
    }

    private inner class MarkAdapter(private val onClick: (VodMark) -> Unit) : RecyclerView.Adapter<MarkAdapter.VH>() {
        private val items = mutableListOf<VodMark>()
        fun submit(list: List<VodMark>) { items.clear(); items += list; notifyDataSetChanged() }

        inner class VH(val row: LinearLayout, val name: TextView, val meta: TextView) : RecyclerView.ViewHolder(row)

        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = RecyclerView.LayoutParams(MUi.MATCH, MUi.WRAP).apply {
                    setMargins(MUi.dp(ctx, 4), MUi.dp(ctx, 4), MUi.dp(ctx, 4), MUi.dp(ctx, 4))
                }
                setPadding(MUi.dp(ctx, 14), MUi.dp(ctx, 12), MUi.dp(ctx, 14), MUi.dp(ctx, 12))
                background = MUi.ripple(ctx, MUi.round(ctx, MUi.color(ctx, R.color.m_surface), 10))
                isClickable = true
            }
            val name = MUi.text(ctx, "", 14f, R.color.m_text)
            row.addView(name)
            val meta = MUi.text(ctx, "", 11f, R.color.m_text_3).apply {
                layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.WRAP).apply { topMargin = MUi.dp(ctx, 6) }
            }
            row.addView(meta)
            return VH(row, name, meta)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val m = items[position]
            holder.name.text = m.vod.name
            holder.meta.text = listOf(m.siteName, m.remarks.ifBlank { m.vod.type }).filter { it.isNotBlank() }.joinToString(" · ")
            holder.row.setOnClickListener { onClick(m) }
        }
        override fun getItemCount() = items.size
    }
}
