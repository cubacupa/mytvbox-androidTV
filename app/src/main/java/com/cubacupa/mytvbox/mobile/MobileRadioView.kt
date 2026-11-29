package com.cubacupa.mytvbox.mobile

import android.content.Context
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.cubacupa.mytvbox.R
import com.cubacupa.mytvbox.RadioApi
import com.cubacupa.mytvbox.RadioPlayer
import com.cubacupa.mytvbox.RadioStation
import coil.load
import kotlinx.coroutines.launch

/** 电台 Tab：分组 chips + 电台列表 + 底部迷你播放器 */
internal class MobileRadioView(private val activity: AppCompatActivity) :
    LinearLayout(activity), MobileTabLifecycle {

    private val ctx: Context get() = context
    private var stations: List<RadioStation> = emptyList()
    private var group = "全部电台"
    private val player by lazy { RadioPlayer(activity) }
    private var current: RadioStation? = null
    private var radioPlaying = false

    private lateinit var groupRow: LinearLayout
    private lateinit var statusView: TextView
    private lateinit var spinner: ProgressBar
    private lateinit var list: RecyclerView
    private lateinit var mini: LinearLayout
    private lateinit var miniLogo: android.widget.ImageView
    private lateinit var miniName: TextView
    private lateinit var miniPlay: TextView
    private val adapter = StationAdapter { play(it) }

    init {
        orientation = VERTICAL
        setBackgroundColor(MUi.color(ctx, R.color.m_bg))
        buildUi()
        player.onState = { s ->
            activity.runOnUiThread {
                radioPlaying = s == "playing"
                miniPlay.text = if (radioPlaying) "暂停" else "播放"
                // 播放器吐的是 'buffering'/'playing' 这类英文内部状态，界面上得是中文
                statusView.text = when (s) {
                    "buffering" -> "正在连接…"
                    "playing" -> "播放中"
                    "paused" -> "已暂停"
                    "error" -> "播放失败，换一个电台试试"
                    else -> idleText()
                }
            }
        }
        player.onFail = { s -> activity.runOnUiThread { Toast.makeText(ctx, s, Toast.LENGTH_SHORT).show() } }
        // 先把缓存/内置表铺出来，再后台补一次网络
        RadioApi.init(ctx)
        if (!RadioApi.has()) spinner.visibility = View.VISIBLE
        setData()
        if (!RadioApi.isFresh()) {
            activity.lifecycleScope.launch {
                RadioApi.load(ctx, false)
                activity.runOnUiThread { setData() }
            }
        }
    }

    private fun buildUi() {
        val head = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.dp(ctx, 56))
            setPadding(MUi.dp(ctx, 14), 0, MUi.dp(ctx, 14), 0)
            setBackgroundColor(MUi.color(ctx, R.color.m_surface))
        }
        head.addView(MUi.text(ctx, "电台", 17f, R.color.m_text, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(0, MUi.WRAP, 1f)
        })
        val refresh = MUi.text(ctx, "刷新", 13f, R.color.m_text_2).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.dp(ctx, 36))
            gravity = Gravity.CENTER
            setPadding(MUi.dp(ctx, 10), 0, MUi.dp(ctx, 10), 0)
            background = MUi.round(ctx, MUi.color(ctx, R.color.m_surface_2), 18)
            isClickable = true
            setOnClickListener {
                spinner.visibility = View.VISIBLE
                activity.lifecycleScope.launch {
                    val msg = RadioApi.load(ctx, true)
                    activity.runOnUiThread {
                        spinner.visibility = View.GONE
                        Toast.makeText(ctx, msg, Toast.LENGTH_SHORT).show()
                        setData()
                    }
                }
            }
        }
        head.addView(refresh)
        addView(head)

        val hs = android.widget.HorizontalScrollView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP)
            isHorizontalScrollBarEnabled = false
            setBackgroundColor(MUi.color(ctx, R.color.m_surface))
        }
        groupRow = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.WRAP)
            setPadding(MUi.dp(ctx, 12), MUi.dp(ctx, 8), MUi.dp(ctx, 12), MUi.dp(ctx, 8))
        }
        hs.addView(groupRow)
        addView(hs)

        statusView = MUi.text(ctx, "", 12f, R.color.m_text_3).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.WRAP).apply {
                setMargins(MUi.dp(ctx, 14), MUi.dp(ctx, 6), MUi.dp(ctx, 14), MUi.dp(ctx, 4))
            }
        }
        addView(statusView)

        val wrap = android.widget.FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, 0, 1f)
        }
        list = RecyclerView(ctx).apply {
            layoutManager = LinearLayoutManager(ctx)
            adapter = this@MobileRadioView.adapter
            setPadding(MUi.dp(ctx, 10), 0, MUi.dp(ctx, 10), MUi.dp(ctx, 12))
        }
        wrap.addView(list, android.widget.FrameLayout.LayoutParams(MUi.MATCH, MUi.MATCH))
        spinner = ProgressBar(ctx).apply {
            layoutParams = android.widget.FrameLayout.LayoutParams(MUi.dp(ctx, 36), MUi.dp(ctx, 36), Gravity.CENTER)
            visibility = View.GONE
        }
        wrap.addView(spinner)
        addView(wrap)

        mini = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(MUi.MATCH, MUi.dp(ctx, 60))
            setBackgroundColor(MUi.color(ctx, R.color.m_surface))
            elevation = MUi.dp(ctx, 6).toFloat()
            setPadding(MUi.dp(ctx, 14), 0, MUi.dp(ctx, 14), 0)
            visibility = View.GONE
        }
        miniLogo = android.widget.ImageView(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.dp(ctx, 32), MUi.dp(ctx, 26)).apply {
                marginEnd = MUi.dp(ctx, 10)
            }
            scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
        }
        mini.addView(miniLogo)
        miniName = MUi.text(ctx, "", 14f, R.color.m_text).apply {
            layoutParams = LinearLayout.LayoutParams(0, MUi.WRAP, 1f)
            isSingleLine = true
        }
        mini.addView(miniName)
        miniPlay = MUi.text(ctx, "播放", 14f, R.color.m_accent, bold = true).apply {
            layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.dp(ctx, 40))
            gravity = Gravity.CENTER
            isClickable = true
            setOnClickListener {
                // 按钮文案交给 onState 推，这里只管调用
                if (player.hasSource()) {
                    if (radioPlaying) player.pause() else player.resume()
                } else current?.let { play(it) }
            }
        }
        mini.addView(miniPlay)
        addView(mini)
    }

    override fun onShow() {
        if (!radioPlaying) statusView.text = idleText()
    }

    private fun setData() {
        spinner.visibility = View.GONE
        statusView.text = RadioApi.ageText()
        renderGroups()
        selectGroup(group)
    }

    private fun renderGroups() {
        groupRow.removeAllViews()
        RadioApi.groups().forEach { g ->
            groupRow.addView(MUi.chip(ctx, g, g == group) { selectGroup(g) })
        }
    }

    private fun selectGroup(g: String) {
        group = g
        stations = if (g == "全部电台") RadioApi.list() else RadioApi.list().filter { RadioApi.groupOf(it) == g }
        renderGroups()
        adapter.submit(stations)
        statusView.text = idleText()
    }

    private fun play(s: RadioStation) {
        current = s
        miniName.text = s.name
        bindRadioLogo(miniLogo, s.logo, pad = 2)
        mini.visibility = View.VISIBLE
        miniPlay.text = "暂停"
        player.prime(s.streams)
        player.open(s.streams, 80, true)
        adapter.notifyDataSetChanged()
    }

    /** 没在播时状态行显示分组概况；用内置表时没有更新时间，改说一句来源 */
    private fun idleText(): String {
        val tail = RadioApi.ageText().ifEmpty { if (RadioApi.isBuiltin()) "内置电台库" else "" }
        return listOf(group, "${stations.size} 个电台", tail)
            .filter { it.isNotEmpty() }
            .joinToString(" · ")
    }

    private class StationAdapter(private val onClick: (RadioStation) -> Unit) :
        RecyclerView.Adapter<StationAdapter.VH>() {
        private val items = mutableListOf<RadioStation>()
        fun submit(list: List<RadioStation>) { items.clear(); items += list; notifyDataSetChanged() }

        class VH(
            val row: LinearLayout,
            val logo: android.widget.ImageView,
            val name: TextView,
            val freq: TextView,
        ) : RecyclerView.ViewHolder(row)

        override fun onCreateViewHolder(parent: android.view.ViewGroup, viewType: Int): VH {
            val ctx = parent.context
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                layoutParams = RecyclerView.LayoutParams(MUi.MATCH, MUi.WRAP).apply {
                    setMargins(MUi.dp(ctx, 4), MUi.dp(ctx, 4), MUi.dp(ctx, 4), MUi.dp(ctx, 4))
                }
                setPadding(MUi.dp(ctx, 12), MUi.dp(ctx, 10), MUi.dp(ctx, 12), MUi.dp(ctx, 10))
                background = MUi.ripple(ctx, MUi.round(ctx, MUi.color(ctx, R.color.m_row), 10))
                isClickable = true
            }
            // 电台台标是方的：只留 36×36 的容器，不铺底色，只放台标本身
            val logo = android.widget.ImageView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(MUi.dp(ctx, 36), MUi.dp(ctx, 36)).apply {
                    marginEnd = MUi.dp(ctx, 10)
                }
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            }
            row.addView(logo)
            val name = MUi.text(ctx, "", 14f, R.color.m_text).apply {
                layoutParams = LinearLayout.LayoutParams(0, MUi.WRAP, 1f)
            }
            row.addView(name)
            val freq = MUi.text(ctx, "", 11f, R.color.m_text_3).apply {
                layoutParams = LinearLayout.LayoutParams(MUi.WRAP, MUi.WRAP)
            }
            row.addView(freq)
            return VH(row, logo, name, freq)
        }

        override fun onBindViewHolder(holder: VH, position: Int) {
            val s = items[position]
            holder.name.text = s.name
            holder.freq.text = s.loc.ifBlank { s.country }
            bindRadioLogo(holder.logo, s.logo)
            holder.row.setOnClickListener { onClick(s) }
        }

        override fun getItemCount() = items.size
    }
}

/** 电台台标：只放图本身，不铺底色；源里没有 logo 或图挂了就用地球仪占位 */
private fun bindRadioLogo(img: android.widget.ImageView, url: String, pad: Int = 6) {
    // 地址没变就不重复 load，避免滚动时闪
    if (img.tag == url) return
    img.tag = url
    val p = MUi.dp(img.context, pad)
    if (url.isBlank()) {
        img.setImageResource(R.drawable.ic_logo_globe)
        img.setPadding(p, p, p, p)
        return
    }
    img.setPadding(0, 0, 0, 0)
    img.load(url) {
        crossfade(false)
        listener(onError = { _, _ ->
            if (img.tag == url) {
                img.setImageResource(R.drawable.ic_logo_globe)
                img.setPadding(p, p, p, p)
            }
        })
    }
}
