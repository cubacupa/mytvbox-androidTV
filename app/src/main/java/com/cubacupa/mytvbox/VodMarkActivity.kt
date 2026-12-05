package com.cubacupa.mytvbox

import android.app.AlertDialog
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/**
 * 点播收藏 / 播放记录。两页共用一套布局，进来时按 mode 区分。
 * 家长锁在数据层就剔掉受限项，不用 GONE 遮罩；两份解锁态独立。
 */
class VodMarkActivity : AppCompatActivity() {

    companion object {
        const val MODE_FAV = "fav"
        const val MODE_HISTORY = "history"
        private const val EXTRA_MODE = "mode"

        fun open(ctx: Context, mode: String) {
            ctx.startActivity(Intent(ctx, VodMarkActivity::class.java).putExtra(EXTRA_MODE, mode))
        }
    }

    private lateinit var navBar: LinearLayout
    private lateinit var title: TextView
    private lateinit var count: TextView
    private lateinit var hint: TextView
    private lateinit var unlockBtn: TextView
    private lateinit var clearBtn: TextView
    private lateinit var grid: RecyclerView
    private lateinit var empty: TextView
    private lateinit var adapter: VodAdapter

    private var mode = MODE_FAV
    private var pinCode = ""
    private var lockedCount = 0
    private var watchJob: Job? = null
    private var all: List<VodMark> = emptyList()
    private var shown: List<VodMark> = emptyList()
    private var firstRender = true

    private val isHistory get() = mode == MODE_HISTORY
    private fun unlocked() = if (isHistory) PinStore.isHistoryUnlocked() else PinStore.isVodUnlocked()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_vod_mark)
        mode = intent.getStringExtra(EXTRA_MODE) ?: MODE_FAV

        navBar = findViewById(R.id.navBar)
        title = findViewById(R.id.markTitle)
        count = findViewById(R.id.markCount)
        hint = findViewById(R.id.markHint)
        unlockBtn = findViewById(R.id.markUnlock)
        clearBtn = findViewById(R.id.markClear)
        grid = findViewById(R.id.markGrid)
        empty = findViewById(R.id.markEmpty)

        NavBar.build(this, navBar, if (isHistory) NavBar.HISTORY else NavBar.FAV)
        title.text = if (isHistory) "记录" else "收藏"

        adapter = VodAdapter(onClick = { v ->
            // 同一部片可能来自不同站点，按 Vod 引用找回对应记录
            shown.firstOrNull { it.vod === v }?.let { openDetail(it) }
        })
        grid.layoutManager = GridLayoutManager(this, 6)
        grid.adapter = adapter
        grid.addItemDecoration(object : RecyclerView.ItemDecoration() {
            override fun getItemOffsets(
                outRect: android.graphics.Rect,
                view: View,
                parent: RecyclerView,
                state: RecyclerView.State,
            ) {
                val half = dp(5)
                outRect.set(half, half, half, half)
            }
        })

        unlockBtn.setOnClickListener {
            if (unlocked()) {
                if (isHistory) PinStore.lockHistory() else PinStore.lockVod()
                render()
                Toast.makeText(this, "已重新上锁", Toast.LENGTH_SHORT).show()
            } else {
                PinPad.show(this, "家长锁", verify = { PinStore.verify(this, it) }, onOk = {
                    if (isHistory) PinStore.unlockHistory() else PinStore.unlockVod()
                    render()
                    Toast.makeText(this, "已解锁", Toast.LENGTH_SHORT).show()
                })
            }
        }
        clearBtn.setOnClickListener { confirmClear() }

        watchJob = lifecycleScope.launch {
            while (isActive) {
                delay(60_000)
                if (!isFinishing) checkPin()
            }
        }
        render()
    }

    override fun onResume() {
        super.onResume()
        NavBar.focusCurrent(navBar)
        // PIN 变了先收锁，再重建列表（详情页也可能刚改了收藏 / 历史）
        checkPin()
        if (!firstRender) render()
    }

    /** PIN 变了就两处一起重锁；自己的窗口过期就收自己的。变了都重建列表 */
    private fun checkPin() {
        val p = PinStore.get(this)
        if (p != pinCode) {
            pinCode = p
            PinStore.relock()
            render()
        } else if (lockedCount > 0 && !unlocked()) {
            render()
        }
    }

    private fun render() {
        all = if (isHistory) VodMarkStore.history(this) else VodMarkStore.favs(this)
        val pin = PinStore.get(this)
        val open = unlocked()
        shown = all.filterNot { PinStore.shouldHide(it.vod.type.ifBlank { it.vod.name }, pin, open) }
        lockedCount = all.size - shown.size

        adapter.submit(shown.map { it.vod })
        count.text = "${shown.size} 部"
        unlockBtn.visibility = if (pin.isNotBlank() && lockedCount > 0) View.VISIBLE else View.GONE
        unlockBtn.text = if (open) "重新上锁" else "解锁 $lockedCount"
        unlockBtn.setTextColor(
            ContextCompat.getColor(this, if (open) R.color.text_body else R.color.accent_text),
        )

        if (shown.isEmpty()) {
            grid.visibility = View.GONE
            empty.visibility = View.VISIBLE
            empty.text = when {
                pin.isBlank() -> if (isHistory) "还没有播放记录" else "还没有收藏的片子"
                lockedCount == all.size && all.isNotEmpty() ->
                    if (isHistory) "有 $lockedCount 条被家长锁隐藏，点右上「解锁」查看"
                    else "有 $lockedCount 部已按家长锁隐藏，解锁后可见"
                else -> if (isHistory) "还没有播放记录" else "还没有收藏的片子"
            }
            if (pin.isNotBlank() && lockedCount > 0 && shown.isEmpty()) title.text = "家长锁已开启"
        } else {
            grid.visibility = View.VISIBLE
            empty.visibility = View.GONE
            title.text = if (isHistory) "记录" else "收藏"
        }
        hint.text = if (lockedCount > 0 && shown.isNotEmpty()) {
            if (isHistory) "有 $lockedCount 条被家长锁隐藏" else "有 $lockedCount 部已隐藏"
        } else {
            ""
        }
        if (firstRender) {
            firstRender = false
            grid.post { if (shown.isNotEmpty()) grid.getChildAt(0)?.requestFocus() }
        }
    }

    /** 清空按钮清的是全部记录（含被隐藏的），不然家长锁会变成清不掉的理由 */
    private fun confirmClear() {
        val n = all.size
        if (n == 0) {
            Toast.makeText(this, "列表是空的", Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(if (isHistory) "清空播放记录" else "清空收藏")
            .setMessage("共 $n 部，清空后不能恢复")
            .setPositiveButton("清空") { _, _ ->
                if (isHistory) VodMarkStore.clearHistory(this) else VodMarkStore.clearFavs(this)
                render()
            }
            .setNegativeButton("取消", null)
            .show()
    }

    /** 站点可能被删或换源：按 key 在当前配置里找，找不到就提示 */
    private fun openDetail(mark: VodMark) {
        val cfg = ConfigRepository.cachedConfig(this)
        val site = cfg?.sites?.firstOrNull { it.key == mark.siteKey }
            ?: KazumiApi.sites(this).firstOrNull { it.key == mark.siteKey }
        if (site == null) {
            val from = mark.configName.ifBlank { "未知接口" }
            Toast.makeText(this, "这条记录来自「$from」，当前配置里没有它的站点", Toast.LENGTH_SHORT).show()
            return
        }
        DetailActivity.open(this, cfg, site, mark.vod)
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        watchJob?.cancel()
        super.onDestroy()
    }
}
