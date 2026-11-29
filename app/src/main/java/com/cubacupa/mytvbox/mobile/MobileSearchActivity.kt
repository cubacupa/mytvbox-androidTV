package com.cubacupa.mytvbox.mobile

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.inputmethod.EditorInfo
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.cubacupa.mytvbox.R
import com.cubacupa.mytvbox.SearchHistory
import com.cubacupa.mytvbox.Vod
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** 手机搜索页：搜索框 + 历史 chip + 单站/聚合，2 列结果 */
class MobileSearchActivity : AppCompatActivity() {

    private lateinit var input: EditText
    private lateinit var historyFlow: com.cubacupa.mytvbox.ChipFlowLayout
    private lateinit var status: TextView
    private lateinit var grid: RecyclerView
    private lateinit var empty: TextView
    private lateinit var siteBtn: TextView
    private var siteKey = ""
    private var job: Job? = null
    private val repo by lazy { MobileRepo(this) }
    private val adapter = ResultAdapter { openDetail(it) }

    companion object {
        fun open(ctx: Context, siteKey: String = "") {
            ctx.startActivity(Intent(ctx, MobileSearchActivity::class.java).putExtra("siteKey", siteKey))
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        siteKey = intent.getStringExtra("siteKey").orEmpty()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(MUi.color(this@MobileSearchActivity, R.color.m_bg))
        }
        root.addView(MUi.header(this, "搜索", back = { finish() }))

        val row = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply {
                setMargins(MUi.dp(this@MobileSearchActivity, 14), MUi.dp(this@MobileSearchActivity, 10),
                    MUi.dp(this@MobileSearchActivity, 14), 0)
            }
        }
        input = EditText(this).apply {
            hint = "输入片名"
            setTextColor(MUi.color(this@MobileSearchActivity, R.color.m_text))
            setHintTextColor(MUi.color(this@MobileSearchActivity, R.color.m_text_3))
            isSingleLine = true
            imeOptions = EditorInfo.IME_ACTION_SEARCH
            layoutParams = LinearLayout.LayoutParams(0, MUi.dp(this@MobileSearchActivity, 44), 1f)
            setPadding(MUi.dp(this@MobileSearchActivity, 12), 0, MUi.dp(this@MobileSearchActivity, 12), 0)
            background = MUi.round(this@MobileSearchActivity, MUi.color(this@MobileSearchActivity, R.color.m_surface), 22,
                MUi.color(this@MobileSearchActivity, R.color.m_line))
            setOnEditorActionListener { _, actionId, _ ->
                if (actionId == EditorInfo.IME_ACTION_SEARCH) { doSearch(); true } else false
            }
        }
        row.addView(input)
        val go = MUi.text(this, "搜索", 14f, R.color.m_on_accent, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.dp(this@MobileSearchActivity, 44)).apply {
                marginStart = MUi.dp(this@MobileSearchActivity, 8)
            }
            gravity = Gravity.CENTER
            setPadding(MUi.dp(this@MobileSearchActivity, 14), 0, MUi.dp(this@MobileSearchActivity, 14), 0)
            background = MUi.round(this@MobileSearchActivity, MUi.color(this@MobileSearchActivity, R.color.m_accent), 22)
            isClickable = true
            setOnClickListener { doSearch() }
        }
        row.addView(go)
        root.addView(row)

        siteBtn = MUi.text(this, "站点：全部", 12f, R.color.m_text_2).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.WRAP).apply {
                setMargins(MUi.dp(this@MobileSearchActivity, 16), MUi.dp(this@MobileSearchActivity, 10), 0, 0)
            }
            isClickable = true
            setOnClickListener { showSitePicker() }
        }
        root.addView(siteBtn)

        root.addView(MUi.text(this, "搜索历史", 12f, R.color.m_text_3).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.WRAP).apply {
                setMargins(MUi.dp(this@MobileSearchActivity, 16), MUi.dp(this@MobileSearchActivity, 12), 0, MUi.dp(this@MobileSearchActivity, 4))
            }
        })
        historyFlow = com.cubacupa.mytvbox.ChipFlowLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply {
                setMargins(MUi.dp(this@MobileSearchActivity, 12), 0, MUi.dp(this@MobileSearchActivity, 12), MUi.dp(this@MobileSearchActivity, 8))
            }
        }
        root.addView(historyFlow)
        renderHistory()

        status = MUi.text(this, "", 12f, R.color.m_text_3).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply {
                setMargins(MUi.dp(this@MobileSearchActivity, 16), 0, MUi.dp(this@MobileSearchActivity, 16), MUi.dp(this@MobileSearchActivity, 4))
            }
        }
        root.addView(status)

        val wrap = android.widget.FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, 0, 1f)
        }
        grid = RecyclerView(this).apply {
            layoutManager = GridLayoutManager(this@MobileSearchActivity, 2)
            adapter = this@MobileSearchActivity.adapter
            setPadding(MUi.dp(this@MobileSearchActivity, 10), 0, MUi.dp(this@MobileSearchActivity, 10), MUi.dp(this@MobileSearchActivity, 16))
        }
        wrap.addView(grid, android.widget.FrameLayout.LayoutParams(MUi.MATCH, MUi.MATCH))
        empty = MUi.text(this, "", 14f, R.color.m_text_3).apply {
            layoutParams = android.widget.FrameLayout.LayoutParams(MUi.WRAP, MUi.WRAP, Gravity.CENTER)
            visibility = View.GONE
        }
        wrap.addView(empty)
        root.addView(wrap)
        setContentView(root)

        repo.load()
        repo.onReady = { siteBtn.text = "站点：${repo.current?.name ?: "全部"}" }
        if (siteKey.isBlank()) siteKey = repo.current?.key.orEmpty()
    }

    private fun renderHistory() {
        historyFlow.removeAllViews()
        val words = SearchHistory.load(this)
        if (words.isEmpty()) {
            historyFlow.addView(MUi.text(this, "暂无", 12f, R.color.m_text_3))
            return
        }
        words.forEach { w ->
            val chip = MUi.chip(this, w) { input.setText(w); doSearch() }
            historyFlow.addView(chip)
        }
        historyFlow.addView(MUi.chip(this, "清空") {
            SearchHistory.clear(this)
            renderHistory()
        })
    }

    private fun showSitePicker() {
        val box = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        box.addView(MUi.text(this, "搜索范围", 16f, R.color.m_text, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.WRAP).apply { bottomMargin = MUi.dp(this@MobileSearchActivity, 10) }
        })
        fun item(label: String, key: String) {
            box.addView(MUi.text(this, label, 15f,
                if (key == siteKey) R.color.m_accent else R.color.m_text).apply {
                layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.dp(this@MobileSearchActivity, 46))
                gravity = Gravity.START or Gravity.CENTER_VERTICAL
                isClickable = true
                setOnClickListener {
                    siteKey = key
                    siteBtn.text = "站点：$label"
                    (parent?.parent as? View)?.let { (it.parent as? android.view.ViewGroup)?.removeView(it) }
                }
            })
        }
        item("全部站点", "")
        repo.sites.take(20).forEach { item(it.name, it.key) }
        val sheet = MUi.bottomSheet(this, box)
        (window.decorView as? android.view.ViewGroup)?.addView(sheet, android.widget.FrameLayout.LayoutParams(MUi.MATCH, MUi.MATCH))
    }

    private fun doSearch() {
        val key = input.text.toString().trim()
        if (key.isBlank()) { Toast.makeText(this, "请输入片名", Toast.LENGTH_SHORT).show(); return }
        SearchHistory.add(this, key)
        renderHistory()
        status.text = "正在搜索「$key」…"
        empty.visibility = View.GONE
        job?.cancel()
        job = lifecycleScope.launch {
            try {
                val targets = if (siteKey.isBlank()) repo.sites.filter { it.searchable }.take(8)
                else repo.sites.filter { it.key == siteKey }
                val found = mutableListOf<Vod>()
                for (s in targets) {
                    try {
                        found += repo.search(s, key, 1)
                    } catch (_: Throwable) {
                    }
                    if (found.size >= 80) break
                }
                adapter.submit(found)
                empty.visibility = if (found.isEmpty()) View.VISIBLE else View.GONE
                empty.text = "没有找到相关影片"
                status.text = "搜索到 ${found.size} 部 · ${targets.size} 个站点"
            } catch (e: Throwable) {
                status.text = "搜索失败：${e.message}"
            }
        }
    }

    private fun openDetail(v: Vod) {
        val s = repo.sites.firstOrNull { it.key == siteKey } ?: repo.current
        if (s == null) { Toast.makeText(this, "未找到站点", Toast.LENGTH_SHORT).show(); return }
        MobileDetailActivity.open(this, s, v, repo.config)
    }

    /** 结果卡片复用点播的样式，这里单独写一份避免耦合 View 内部类 */
    private inner class ResultAdapter(private val onClick: (Vod) -> Unit) : RecyclerView.Adapter<ResultAdapter.VH>() {
        private val items = mutableListOf<Vod>()
        fun submit(list: List<Vod>) { items.clear(); items += list; notifyDataSetChanged() }

        inner class VH(val row: LinearLayout, val name: TextView, val meta: TextView) : RecyclerView.ViewHolder(row)

        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.VERTICAL
                layoutParams = RecyclerView.LayoutParams(MUi.MATCH, MUi.WRAP).apply {
                    setMargins(MUi.dp(ctx, 4), MUi.dp(ctx, 6), MUi.dp(ctx, 4), MUi.dp(ctx, 6))
                }
                setPadding(MUi.dp(ctx, 12), MUi.dp(ctx, 12), MUi.dp(ctx, 12), MUi.dp(ctx, 12))
                background = MUi.ripple(ctx, MUi.round(ctx, MUi.color(ctx, R.color.m_surface), 10))
                isClickable = true
                minimumHeight = MUi.dp(ctx, 84)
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
            val v = items[position]
            holder.name.text = v.name
            holder.meta.text = listOf(v.year, v.type).filter { it.isNotBlank() }.joinToString(" · ")
            holder.row.setOnClickListener { onClick(v) }
        }
        override fun getItemCount() = items.size
    }
}
