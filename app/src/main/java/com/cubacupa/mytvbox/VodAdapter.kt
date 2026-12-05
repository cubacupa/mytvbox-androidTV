package com.cubacupa.mytvbox

import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.TextView
import androidx.recyclerview.widget.RecyclerView
import coil.load

class VodAdapter(
    private val items: MutableList<Vod> = mutableListOf(),
    private val onClick: (Vod) -> Unit,
    /** 搜索结果在片名右侧标出来源站；其它页面不传，保持原样 */
    private val siteNameOf: (Vod) -> String = { "" },
) : RecyclerView.Adapter<VodAdapter.VH>() {

    class VH(v: View) : RecyclerView.ViewHolder(v) {
        val card: View = v.findViewById(R.id.card)
        val poster: ImageView = v.findViewById(R.id.poster)
        val badge: TextView = v.findViewById(R.id.badge)
        val name: TextView = v.findViewById(R.id.name)
        val siteName: TextView = v.findViewById(R.id.siteName)
        val remark: TextView = v.findViewById(R.id.remark)
    }

    /** 每个位置上一次画出来的样子，豆瓣数据补上后只刷新变了的那几张 */
    private val rendered = HashMap<Int, String>()

    fun submit(list: List<Vod>) {
        items.clear(); items.addAll(list); rendered.clear(); notifyDataSetChanged()
    }

    /** 翻页追加：不动已显示的行，避免 notifyDataSetChanged 把焦点踢走 */
    fun append(list: List<Vod>) {
        if (list.isEmpty()) return
        val start = items.size
        items.addAll(list)
        notifyItemRangeInserted(start, list.size)
    }

    fun clear() {
        items.clear(); rendered.clear(); notifyDataSetChanged()
    }

    /** 豆瓣那边补到新数据了：只刷新内容真的变了的格子 */
    fun refreshDouban() {
        for (i in items.indices) {
            if (rendered[i] != displayKey(items[i])) notifyItemChanged(i)
        }
    }

    private fun displayKey(v: Vod): String = DoubanStore.scoreOf(v) + "|" + DoubanStore.coverOf(v)

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH {
        val v = LayoutInflater.from(parent.context).inflate(R.layout.item_vod, parent, false)
        return VH(v)
    }

    override fun onBindViewHolder(holder: VH, position: Int) {
        val v = items[position]
        holder.name.text = v.name
        val siteName = siteNameOf(v)
        holder.siteName.text = siteName
        holder.siteName.visibility = if (siteName.isBlank()) View.GONE else View.VISIBLE
        holder.remark.text = v.remark

        val score = DoubanStore.scoreOf(v)
        if (score.isBlank()) {
            holder.badge.visibility = View.GONE
        } else {
            holder.badge.text = score
            holder.badge.visibility = View.VISIBLE
        }

        // 站点没图就用豆瓣补的，两者都没有就留空底
        val raw = v.pic.ifBlank { DoubanStore.coverOf(v) }
        val poster = NetUrl.parse(raw)
        if (poster.url.isBlank()) {
            holder.poster.setImageDrawable(null)
        } else {
            holder.poster.load(poster.url) {
                crossfade(true)
                val hb = okhttp3.Headers.Builder()
                DoubanStore.headersFor(poster.url).forEach { (k, value) -> hb.set(k, value) }
                poster.headers.forEach { (k, value) -> hb.set(k, value) }
                val h = hb.build()
                if (h.size > 0) headers(h)
            }
        }
        rendered[position] = displayKey(v)
        holder.card.setOnClickListener { onClick(v) }
    }

    override fun getItemCount() = items.size
}
