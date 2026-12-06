package com.cubacupa.mytvbox

import android.app.ActivityManager
import android.app.Dialog
import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.Rect
import android.graphics.drawable.ColorDrawable
import android.os.Bundle
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.ContextCompat
import androidx.core.view.children
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class MainActivity : AppCompatActivity() {

    private lateinit var status: TextView
    private lateinit var loadingView: TextView
    /** 解析库故障提示只弹一次，别每次返回首页都盖一层 */
    private var engineWarned = false
    private lateinit var siteBtn: TextView
    private lateinit var searchBtn: TextView
    private lateinit var filterBtn: TextView
    private lateinit var lockBtn: TextView
    private lateinit var sortBtn: TextView
    private lateinit var topRowScroll: HorizontalScrollView
    private lateinit var topRow: LinearLayout
    private lateinit var categoryRow: LinearLayout
    private lateinit var grid: RecyclerView
    private lateinit var navBar: LinearLayout
    private lateinit var adapter: VodAdapter

    /** 上一次真正加载成功的配置来源（内置 / 缓存 / URL） */
    private var lastSource: String = ""
    private var config: TvConfig? = null
    private var spiderSites: List<Site> = emptyList()
    private var currentSite: Site? = null
    private var currentCategory: Category? = null
    private var currentCatView: TextView? = null
    /** 当前选中的一级分类（null = 无二级分类的站） */
    private var currentTop: Category? = null
    private var currentTopView: TextView? = null
    /** 首页推荐位的片子：分类全空时拿来兜底，别给用户一块空屏 */
    private var homeVideos: List<Vod> = emptyList()
    /** 已确认过是空的分类（站 key|分类 id|筛选）：下次直接走兜底，不再干等十几秒 */
    private val emptyCats = mutableSetOf<String>()
    /** 分类返回空时重拉同一分类的间隔；重拉本身未必有用，超过这点等待就该换招 */
    private val retryDelays = longArrayOf(1_200L, 2_000L)
    /** 单次分类请求磨到这个耗时还是空，就判定为源站没响应（插件内部超时 8~10 秒） */
    private val slowEmptyMs = 8_000L
    /**
     * 首屏第一个分类拿到空白时，自动重跑一次首页。
     * 实测：重启后第一次 home 刚回来时分类接口返回空，用户手点一次站点（等于重跑 home）立刻正常，
     * 而反复重拉同一分类十几次都是空——问题在 home 之后的站点状态，不在等待时间。
     */
    private var homeReloaded = false

    /** tid -> 二级筛选项（年份/地区/语言…） */
    private var filtersByTid: Map<String, List<FilterGroup>> = emptyMap()
    /** 当前生效的筛选值，key 是 spider 字段名 */
    private val filterValues = mutableMapOf<String, String>()
    /** 分类分页状态 */
    private var curPage = 1
    private var pageCount = 1
    private var catTotal = 0
    /** 插件不给总页数（网盘分享站），只能翻到空页才停 */
    private var catOpenEnded = false
    private var catExhausted = false
    private var loadingPage = false
    private var catJob: Job? = null
    /** 站点加载 / 分类请求序号：++ 后只认最新的，旧请求回来直接丢 */
    private var loadSeq = 0
    private var fetchSeq = 0
    /** 切分类前的列表指纹，用来识别站点分类接口没真筛 */
    private var lastSig = ""
    /** 上一批站点原始顺序，评分排序等豆瓣刮完一轮后整批重排 */
    private var rawItems: List<Vod> = emptyList()
    /** 没配置时只自动跳一次设置页，避免清空地址后反复弹 */
    private var askedForConfig = false
    /** 家长锁：点播窗口是否解锁，以及上次看到的 PIN（变了就全量重锁） */
    private var pinUnlocked = false
    private var pinCode = ""
    /** 60 秒巡检：一直停在页面上时，30 分钟到期也能自动收锁 */
    private var pinWatchJob: Job? = null
    /** 最近一次站点返回的分类，解锁后据此重绘分类栏 */
    private var lastCats: List<Category> = emptyList()
    /** 分类行解锁按钮上显示的受限分类数 */
    private var lockedCount = 0
    /** 已经载入过的「配置地址 + 规则站清单」签名，用来发现设置页改过但没回调的情况 */
    private var loadedSig = ""

    /** 设置页改完配置后回来，整体重载一次 */
    private val settingsLauncher = registerForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) { r ->
        if (r.resultCode == SettingsActivity.RESULT_RELOAD) reloadAll()
    }

    /** 清空列表再整页重载：设置页回来 / 导航条切回来发现配置变了都走这里 */
    private fun reloadAll() {
        loadSeq++
        fetchSeq++
        adapter.clear()
        rawItems = emptyList()
        currentCategory = null
        currentCatView = null
        currentTop = null
        currentTopView = null
        topRowScroll.visibility = View.GONE
        filtersByTid = emptyMap()
        filterValues.clear()
        filterBtn.alpha = 0.4f
        filterBtn.setTextColor(ContextCompat.getColor(this, R.color.text_faint))
        curPage = 1
        pageCount = 1
        catOpenEnded = false
        catExhausted = false
        catJob?.cancel()
        loadConfig()
    }

    /** 豆瓣补到评分 / 海报后刷新；评分排序时整批重排，不逐条插队 */
    private var sortDirty = false
    private var sortPollJob: Job? = null
    private val doubanListener: () -> Unit = {
        adapter.refreshDouban()
        if (VodSort.mode(this) == VodSort.RATING) sortDirty = true
    }

    /**
     * 评分排序：等豆瓣这一轮刮完再一次性重排。
     * DoubanStore 没有对外 pending()，用「1.5 秒没有新分数到货」判一轮结束，
     * 比逐条插队稳——电视上用遥控器正好点中正在挪的格子。
     */
    private fun startSortPoll() {
        sortPollJob?.cancel()
        sortPollJob = lifecycleScope.launch {
            while (isActive) {
                delay(1_500)
                if (sortDirty) {
                    sortDirty = false
                    sortItems()
                }
            }
        }
    }

    private fun sortItems() {
        if (rawItems.isEmpty()) return
        adapter.submit(VodSort.apply(this, rawItems))
    }

    override fun onResume() {
        super.onResume()
        // singleTask 复用主页时不走 onCreate：焦点会留在旧导航项或干脆落到点播。
        // 回前台时统一落到当前页（点播）这一项，按右键/下键才不会从头走。
        if (::navBar.isInitialized) NavBar.focusCurrent(navBar)
        syncPin()
        // 从导航条切回来时设置页是被 singleTask 顶掉的，onActivityResult 不会回调，
        // 不补重载的话新导入的规则站既不会自动选中也不会出现在站点下拉里
        if (loadedSig.isNotEmpty() && siteSig() != loadedSig) reloadAll()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        ConfigRepository.ensureDefault(this)
        DoubanStore.init(this)
        DoubanStore.addListener(doubanListener)
        status = findViewById(R.id.status)
        siteBtn = findViewById(R.id.siteBtn)
        searchBtn = findViewById(R.id.searchBtn)
        filterBtn = findViewById(R.id.filterBtn)
        lockBtn = findViewById(R.id.lockBtn)
        sortBtn = findViewById(R.id.sortBtn)
        topRowScroll = findViewById(R.id.topRowScroll)
        topRow = findViewById(R.id.topRow)
        categoryRow = findViewById(R.id.categoryRow)
        grid = findViewById(R.id.grid)
        loadingView = findViewById(R.id.loadingView)
        navBar = findViewById(R.id.navBar)

        buildNav()

        adapter = VodAdapter(onClick = { vod -> onVodClick(vod) })
        grid.layoutManager = GridLayoutManager(this, 6)
        grid.addItemDecoration(object : RecyclerView.ItemDecoration() {
            override fun getItemOffsets(
                outRect: Rect,
                view: View,
                parent: RecyclerView,
                state: RecyclerView.State,
            ) {
                val half = dp(5)
                outRect.set(half, half, half, half)
            }
        })
        grid.adapter = adapter
        grid.isFocusable = false
        // 焦点走到最后一排时自动续拉下一页
        grid.addOnScrollListener(object : RecyclerView.OnScrollListener() {
            override fun onScrolled(rv: RecyclerView, dx: Int, dy: Int) {
                if (dy > 0) maybeLoadMore()
            }
        })

        searchBtn.setOnClickListener { SearchActivity.open(this) }
        filterBtn.setOnClickListener {
            if (currentCategory?.let { filtersByTid[it.id] }.orEmpty().isEmpty()) return@setOnClickListener
            showFilterPanel()
        }
        lockBtn.setOnClickListener {
            if (PinStore.isVodUnlocked()) {
                PinStore.lockVod()
                pinUnlocked = false
                updateLockBtn()
                renderCategories(lastCats)
                focusFirstVisible()
                Toast.makeText(this, "已重新上锁：受限分类重新隐藏", Toast.LENGTH_SHORT).show()
            } else {
                askPin()
            }
        }
        siteBtn.setOnClickListener { showSitePicker() }
        sortBtn.text = VodSort.label(this)
        sortBtn.setOnClickListener {
            sortBtn.text = VodSort.next(this)
            sortItems()
        }

        pinWatchJob = lifecycleScope.launch {
            while (isActive) {
                delay(60_000)
                if (!isFinishing) syncPin()
            }
        }
        startSortPoll()
        loadConfig()
    }

    private fun dp(v: Int): Int = (v * resources.displayMetrics.density).toInt()

    /**
     * 面板里的选项带 focusableInTouchMode（这样遥控/触摸混用时方向键仍能走），
     * 但系统对这类控件第一次点击只给焦点不触发 onClick，这里自己把 ACTION_UP 当点击。
     */
    private fun View.tapToClick() {
        setOnTouchListener { v, e ->
            if (e.actionMasked == MotionEvent.ACTION_UP) v.performClick()
            true
        }
    }


    /** 左侧常驻导航（和设置页共用） */
    private fun buildNav() {
        NavBar.build(this, navBar, NavBar.VOD) { openSettings() }
    }

    private fun updateSiteBtn() {
        // 站点按钮直接显示当前站点名，「点播」后面留的是状态小字
        siteBtn.text = currentSite?.name ?: "站点"
    }

    /** 站点切换：点顶栏站点名弹出自渲染下拉面板 */
    private fun showSitePicker() {
        if (spiderSites.isEmpty()) {
            Toast.makeText(this, "站点还在加载", Toast.LENGTH_SHORT).show()
            return
        }
        val view = layoutInflater.inflate(R.layout.dialog_site_picker, null)
        val container = view.findViewById<LinearLayout>(R.id.sitePickerList)
        val scroll = view.findViewById<ScrollView>(R.id.sitePickerScroll)
        val dlg = Dialog(this)
        dlg.setContentView(view)
        dlg.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
            )
            setDimAmount(0f)
        }

        // 贴着站点按钮的下沿展开，右边缘和按钮对齐；原来居中挡住了半屏内容
        val loc = IntArray(2)
        siteBtn.getLocationOnScreen(loc)
        val lp = scroll.layoutParams as FrameLayout.LayoutParams
        lp.gravity = Gravity.TOP or Gravity.END
        lp.topMargin = loc[1] + siteBtn.height + dp(8)
        lp.rightMargin =
            (resources.displayMetrics.widthPixels - (loc[0] + siteBtn.width)).coerceAtLeast(dp(10))
        // 固定上限高度，条目多时在里面滚；不然贴顶展开会直接伸出屏幕
        lp.height = minOf(
            spiderSites.size * dp(42) + dp(16),
            dp(440),
            resources.displayMetrics.heightPixels - lp.topMargin - dp(12),
        )
        scroll.layoutParams = lp

        val currentKey = currentSite?.key
        var picked: Site? = null
        for (s in spiderSites) {
            val row = layoutInflater.inflate(R.layout.item_site_pick, container, false)
            row.findViewById<TextView>(R.id.sitePickName).text = s.name
            row.findViewById<TextView>(R.id.sitePickTag).text =
                if (s.key == currentKey) "✓" else ""
            row.isSelected = s.key == currentKey
            row.tapToClick()
            row.setOnClickListener {
                picked = s
                dlg.dismiss()
            }
            container.addView(row)
        }

        view.findViewById<View>(R.id.sitePickerRoot).setOnClickListener { dlg.dismiss() }

        // 关掉后把焦点还给站点选择按钮，遥控器不会失去落点
        dlg.setOnDismissListener {
            val s = picked ?: return@setOnDismissListener
            if (s.key == currentKey) return@setOnDismissListener
            loadSeq++
            fetchSeq++
            homeReloaded = false
            currentSite = s
            currentCategory = null
            currentCatView = null
            currentTop = null
            currentTopView = null
            topRowScroll.visibility = View.GONE
            filtersByTid = emptyMap()
            filterValues.clear()
            filterBtn.alpha = 0.4f
            filterBtn.setTextColor(ContextCompat.getColor(this, R.color.text_faint))
            curPage = 1
            pageCount = 1
            catOpenEnded = false
            catExhausted = false
            catJob?.cancel()
            getSharedPreferences("tvbox_cfg", MODE_PRIVATE).edit()
                .putString("site_key", s.key).apply()
            updateSiteBtn()
            adapter.clear()
            // 规则站和 macCMS 内置站都不需要 jar，别被 SpiderEngine 未加载卡住
            if (KazumiApi.isKazumi(s) || CmsApi.isCms(s) || SpiderEngine.isLoaded()) loadHome()
            siteBtn.post { siteBtn.requestFocus() }
        }
        dlg.show()
        // 弹窗刚显示时窗口还没拿到焦点，等一帧再给焦点到当前站点
        val idx = spiderSites.indexOfFirst { it.key == currentKey }
        val target = container.getChildAt(if (idx >= 0) idx else 0)
        view.post { target?.requestFocus() }
        view.postDelayed({ target?.requestFocus() }, 250)
    }

    private fun openSettings() {
        SettingsActivity.putPending(
            spiderSites.size,
            currentSite?.name.orEmpty(),
            SpiderEngine.isLoaded(),
            lastSource,
        )
        settingsLauncher.launch(Intent(this, SettingsActivity::class.java))
    }

    /** 影响可用站点集合的东西：点播源地址 + 规则站 + Default 的收藏/移除清单 */
    private fun siteSig(): String {
        val kz = KazumiStore.list(this).map { it.key }.sorted().joinToString(",")
        val my = MySitesStore.collected(this).map { MySitesStore.siteId(it) }.sorted().joinToString(",")
        val rm = MySitesStore.removed(this).sorted().joinToString(",")
        return ConfigRepository.getConfigUrl(this) + "|" + kz + "|" + my + "|" + rm
    }

    private fun loadConfig() {
        loadedSig = siteSig()
        val seq = ++loadSeq
        lifecycleScope.launch {
            val r = ConfigRepository.load(this@MainActivity)
            if (seq != loadSeq) return@launch
            if (r.isFailure) {
                val msg = r.exceptionOrNull()?.message ?: "未知错误"
                // 有 Kazumi 规则就先用规则站跑起来，别让用户对着空网格
                if (openKazumiOnly()) {
                    if (ConfigRepository.hasConfig(this@MainActivity)) {
                        status.text = "配置加载失败：$msg · 已用 Kazumi 规则站"
                    }
                    return@launch
                }
                status.text = if (ConfigRepository.hasConfig(this@MainActivity)) {
                    "配置加载失败：$msg"
                } else {
                    "还没有接口地址 · 先去设置里填一个"
                }
                // 首次启动没配置：直接把设置页推给用户，免得对着空网格发呆
                if (!ConfigRepository.hasConfig(this@MainActivity) && !askedForConfig) {
                    askedForConfig = true
                    openSettings()
                }
                return@launch
            }
            val (source, json) = r.getOrThrow()
            doLoadConfig(json, source, seq)
        }
    }

    /** 只靠 Kazumi 规则站也能用：没有点播源、jar 也加载不了时走这条 */
    private fun openKazumiOnly(): Boolean {
        val kz = KazumiApi.sites(this)
        if (kz.isEmpty()) return false
        spiderSites = kz
        val saved = getSharedPreferences("tvbox_cfg", MODE_PRIVATE).getString("site_key", null)
        currentSite = kz.firstOrNull { it.key == saved } ?: kz[0]
        config = null
        lastSource = "Kazumi"
        updateSiteBtn()
        status.text = "Kazumi 规则站 · ${kz.size} 个站点"
        loadHome()
        return true
    }

    private fun doLoadConfig(json: String, source: String, seq: Int) {
        try {
            val cfg = TvConfig.parse(json)
            config = cfg
            lastSource = source
            // 规则站和 spider 站混在一个列表里，切换站点的下拉里都能看到
            spiderSites = cfg.sites.filter {
                (it.isSpider && it.spiderClass != null) || CmsApi.isCms(it)
            } + KazumiApi.sites(this@MainActivity)
            status.text = "[$source] 可用站点 ${spiderSites.size} 个；正在下载 jar…"
            if (spiderSites.isEmpty()) {
                status.text = "还没有站点 · 去设置里添加接口"
                if (!askedForConfig) {
                    askedForConfig = true
                    openSettings()
                }
                return
            }

            val prefs = getSharedPreferences("tvbox_cfg", MODE_PRIVATE)
            // 恢复上次使用的站点；首次启动优先选实测能出流的站
            var initial = spiderSites.indexOfFirst { it.key == prefs.getString("site_key", null) }
            if (initial < 0) initial = spiderSites.indexOfFirst { it.key == "KanJu" }
            if (initial in spiderSites.indices) currentSite = spiderSites[initial]
            updateSiteBtn()

            lifecycleScope.launch {
                // 附带一个真实站点：试跑时把「初始化 + 真站点首页」都走一遍，
                // 只崩在真正用站点那一刻的情况也能提前发现
                val sample = spiderSites.firstOrNull { it.isSpider && it.spiderClass != null }
                // 2GB 级设备（小米 E55A 这类）扛不住「试跑进程 + 主进程」两套 Init.init：
                // 系统余量本来只剩几十 MB，试跑进程一被拉起就够把主进程挤到后台甚至杀掉。
                // 这类机器省掉试跑，直接在主进程加载，失败仍走下面的降级分支。
                val lowRam = runCatching {
                    val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
                    am.isLowRamDevice || am.memoryClass < 256
                }.getOrDefault(false)
                if (lowRam) status.text = "[$source] 可用站点 ${spiderSites.size} 个；正在加载解析库…"
                val r = if (lowRam) {
                    SpiderEngine.load(this@MainActivity, cfg.spider)
                } else {
                    SpiderProbe.load(
                        this@MainActivity, cfg.spider,
                        sampleClass = sample?.spiderClass, sampleExt = sample?.ext,
                    )
                }
                if (seq != loadSeq) return@launch
                if (r.isSuccess) {
                    status.text = "jar 已加载 ✓  ${spiderSites.size} 个站点  ·  ${currentSite?.name ?: ""}"
                    intent.getStringExtra("findone")?.takeIf { it.isNotBlank() }?.let { q ->
                        val key = intent.getStringExtra("findsite") ?: "Rebo"
                        val site = cfg.sites.firstOrNull { it.key == key }
                        val t0 = System.currentTimeMillis()
                        val sb = StringBuilder()
                        try {
                            val list = site?.spiderClass?.let { SpiderEngine.search(it, q, site.ext, jar = site.jar) }.orEmpty()
                            sb.append("one $key $q ${System.currentTimeMillis() - t0}ms count=${list.size}\n")
                            list.take(8).forEach { sb.append(it.name).append(" | ").append(it.id).append("\n") }
                        } catch (e: Throwable) {
                            sb.append("one $key ERR ${e.message} ${System.currentTimeMillis() - t0}ms\n")
                        }
                        Trace.i("find", sb.toString())
                        (SpiderEngine.debugDir ?: cacheDir).mkdirs()
                        java.io.File(SpiderEngine.debugDir ?: cacheDir, "findone.txt").writeText(sb.toString())
                    }
                    intent.getStringExtra("find")?.takeIf { it.isNotBlank() }?.let { q ->
                        val t0 = System.currentTimeMillis()
                        val hits = SpiderEngine.searchAll(cfg, q, null)
                        val sb = StringBuilder("find $q ${System.currentTimeMillis() - t0}ms\n")
                        hits.forEach { sb.append(it.site.name).append(" | ").append(it.vod.name).append(" | ").append(it.vod.id).append("\n") }
                        Trace.i("find", sb.toString())
                        (SpiderEngine.debugDir ?: cacheDir).mkdirs()
                        java.io.File(SpiderEngine.debugDir ?: cacheDir, "find.txt").writeText(sb.toString())
                    }
                    if (intent.hasExtra("probe")) {
                        val keys = intent.getStringExtra("probe")
                            ?.split(",")?.map { it.trim() }?.filter { it.isNotEmpty() }.orEmpty()
                        if (keys.isNotEmpty()) ProbeRunner.run(cfg, keys, SpiderEngine.debugDir ?: cacheDir, intent.getStringExtra("q").orEmpty())
                    }
                    val startSite = currentSite ?: spiderSites.firstOrNull()
                    if (startSite != null) {
                        currentSite = startSite
                        loadHome(seq)
                    }
                } else {
                    val err = r.exceptionOrNull()
                    val msg = err?.message ?: "未知错误"
                    // 原生崩溃没有堆栈，只有壳自己写的日志；有就带进弹窗，用户截图即可定位
                    val detail = (err as? SpiderProbe.UnsupportedException)?.wexLog
                    // jar 挂了不代表整页没得看：CMS 站和 Kazumi 规则站都不依赖 jar。
                    // 优先守住用户当前站（若本来就不吃 jar），否则回落到第一个能用的站。
                    fun noJar(s: Site) = KazumiApi.isKazumi(s) || CmsApi.isCms(s)
                    val fallback = currentSite?.takeIf { noJar(it) }
                        ?: spiderSites.firstOrNull { noJar(it) }
                    if (fallback != null) {
                        currentSite = fallback
                        updateSiteBtn()
                        status.text = "$msg · 已切到「${fallback.name}」"
                        notifyEngineProblem(msg, detail)
                        loadHome(seq)
                    } else {
                        status.text = msg
                        notifyEngineProblem(msg, detail)
                        Log.e("MainActivity", "jar load failed", err)
                    }
                }
            }
        } catch (e: Throwable) {
            status.text = "读配置失败：${e.message}"
        }
    }

    /**
     * 解析库起不来时说清楚「哪里坏了、现在还能看什么、怎么换」。
     * 远程用户看不到日志，这一条提示就是他唯一的诊断信息，一次会话只弹一次。
     */
    private fun notifyEngineProblem(reason: String, detail: String? = null) {
        if (engineWarned || isFinishing) return
        engineWarned = true
        val usable = spiderSites.count { CmsApi.isCms(it) || KazumiApi.isKazumi(it) }
        val tail = if (usable > 0) {
            "\n\n现在可用的是 $usable 个不依赖解析库的站点。"
        } else {
            "\n\n这个接口里的站点都依赖解析库，换一个接口才能正常看片。"
        }
        // null = 这次故障不是原生崩溃，没有壳日志，别硬塞一行「没有日志」误导人
        val log = when {
            detail == null -> ""
            detail.isBlank() -> "\n\n失败详情：壳没有留下日志（崩在加载库之前）"
            else -> "\n\n失败详情：\n$detail"
        }
        runCatching {
            android.app.AlertDialog.Builder(this)
                .setTitle("接口解析库不可用")
                .setMessage(
                    "$reason$log$tail\n\n" +
                        "换接口：设置 → 点播源\n重试解析库：设置 → 资源站 → 体检",
                )
                .setPositiveButton("知道了", null)
                .show()
        }
    }

    /**
     * 切站点：先把上一站的分类、海报、筛选全撤掉，只留「载入中」。
     * 原来是等结果回来才清，用户点了像没反应；失败时错误文案还会压在旧海报上。
     */
    private fun clearForSwitch() {
        rawItems = emptyList()
        grid.scrollToPosition(0)
        adapter.clear()
        categoryRow.removeAllViews()
        topRow.removeAllViews()
        topRowScroll.visibility = View.GONE
        lastCats = emptyList()
        homeVideos = emptyList()
        emptyCats.clear()
        currentCategory = null
        currentCatView = null
        currentTop = null
        currentTopView = null
        filterValues.clear()
        updateFilterBtn()
        loadingView.visibility = View.VISIBLE
    }

    private fun loadHome(seq: Int = loadSeq) {
        val site = currentSite ?: return
        clearForSwitch()
        if (KazumiApi.isKazumi(site)) {
            loadKazumiHome(site, seq)
            return
        }
        if (CmsApi.isCms(site)) {
            loadCmsHome(site, seq)
            return
        }
        val clazz = site.spiderClass ?: run {
            loadingView.visibility = View.GONE
            return
        }
        status.text = "【${site.name}】载入中…"
        var handed = false
        lifecycleScope.launch {
            try {
                val r = SpiderEngine.home(clazz, site.ext, site.jar)
                if (seq != loadSeq) return@launch
                Trace.i(
                    "cat",
                    "home ${site.key} cats=${r.categories.size} vids=${r.videos.size} " +
                        r.categories.take(8).joinToString(" | ") { "${it.id}/${it.name}/p=${it.parentId}" },
                )
                filtersByTid = r.filters
                filterValues.clear()
                val firstCat = renderCategories(r.categories)
                updateFilterBtn()
                homeVideos = r.videos
                setItems(r.videos)
                curPage = 1
                pageCount = 1
                catOpenEnded = false
                catExhausted = false
                // 首页推荐位不是真分类：没翻页没筛选。只要站点给了分类就直接进第一个可见分类
                // （站点常把「电影」这种空容器放在第一个，点进去 0 条）
                if (firstCat != null) {
                    (categoryRow.getChildAt(0) as? TextView)?.let { selectCategory(it, firstCat) }
                    // 转给分类请求接手，转圈由它关，这里别抢着关
                    handed = true
                    loadFirst(firstCat, fromHome = true)
                } else {
                    status.text = "【${site.name}】首页：${r.videos.size} 部"
                }
                if (r.videos.isEmpty() && r.categories.isEmpty()) {
                    Toast.makeText(this@MainActivity, "首页返回空，站点可能需要网络或已失效", Toast.LENGTH_LONG).show()
                }
            } catch (e: Throwable) {
                if (seq != loadSeq) return@launch
                status.text = "首页失败：${e.message}"
                Log.e("MainActivity", "home failed", e)
            } finally {
                if (seq == loadSeq && !handed) loadingView.visibility = View.GONE
            }
        }
    }

    /** 站点原始顺序进 rawItems，展示列表另出一份（排序 / 分页都改不了原始指纹） */
    private fun setItems(list: List<Vod>) {
        rawItems = list
        adapter.submit(VodSort.apply(this, list))
        DoubanStore.warm(list)
        grid.scrollToPosition(0)
    }

    private fun loadKazumiHome(site: Site, seq: Int = loadSeq) {
        status.text = "【${site.name}】载入中…"
        var handed = false
        lifecycleScope.launch {
            try {
                val r = KazumiApi.home(site)
                if (seq != loadSeq) return@launch
                filtersByTid = emptyMap()
                filterValues.clear()
                updateFilterBtn()
                val firstCat = renderCategories(r.categories)
                homeVideos = r.videos
                curPage = 1
                pageCount = 1
                catOpenEnded = false
                catExhausted = false
                catTotal = 0
                if (firstCat != null) {
                    (categoryRow.getChildAt(0) as? TextView)?.let { selectCategory(it, firstCat) }
                    handed = true
                    loadFirst(firstCat, fromHome = true)
                } else {
                    status.text = "【${site.name}】这条规则没有可用分类"
                    setItems(r.videos)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (seq != loadSeq) return@launch
                status.text = "首页失败：${e.message}"
                Log.e("MainActivity", "kazumi home failed", e)
            } finally {
                if (seq == loadSeq && !handed) loadingView.visibility = View.GONE
            }
        }
    }

    /** Default 里的 macCMS 内置站：先出分类，列表交给第一个分类请求 */
    private fun loadCmsHome(site: Site, seq: Int = loadSeq) {
        status.text = "【${site.name}】载入中…"
        var handed = false
        lifecycleScope.launch {
            try {
                val r = CmsApi.home(site)
                if (seq != loadSeq) return@launch
                filtersByTid = emptyMap()
                filterValues.clear()
                updateFilterBtn()
                val firstCat = renderCategories(r.categories)
                homeVideos = r.videos
                curPage = 1
                pageCount = 1
                catOpenEnded = false
                catExhausted = false
                catTotal = 0
                if (firstCat != null) {
                    (categoryRow.getChildAt(0) as? TextView)?.let { selectCategory(it, firstCat) }
                    handed = true
                    loadFirst(firstCat, fromHome = true)
                } else {
                    status.text = "【${site.name}】没有可用分类，检查接口地址"
                    setItems(r.videos)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (seq != loadSeq) return@launch
                status.text = "首页失败：${e.message}"
                Log.e("MainActivity", "cms home failed", e)
            } finally {
                if (seq == loadSeq && !handed) loadingView.visibility = View.GONE
            }
        }
    }

    private fun catChip(name: String): TextView = TextView(this).apply {
        text = name
        textSize = 12f
        gravity = Gravity.CENTER
        setPadding(dp(13), 0, dp(13), 0)
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.WRAP_CONTENT, dp(32),
        ).apply { marginEnd = dp(6) }
        setTextColor(ContextCompat.getColorStateList(this@MainActivity, R.color.pill_text))
        background = ContextCompat.getDrawable(this@MainActivity, R.drawable.pill_bg)
        isFocusable = true
        isClickable = true
    }

    /**
     * 渲染分类栏。有二级分类的站（醉影4K / 光速）一级单独一行，二级按当前一级显示；
     * 没有二级的站还是单行。返回当前行的第一个分类，加载时用它而不是 r.categories[0]
     * ——站点的第一个分类往往是「电影」这种空容器，点进去 0 条。
     */
    private fun renderCategories(cats: List<Category>): Category? {
        lastCats = cats
        val keepName = currentCategory?.name
        categoryRow.removeAllViews()
        topRow.removeAllViews()
        currentCategory = null
        currentCatView = null
        val pin = PinStore.get(this)
        val unlocked = PinStore.isVodUnlocked()
        pinUnlocked = unlocked
        // 家长锁在数据层直接剔掉受限分类，不保留占位
        val shown = cats.filterNot { PinStore.shouldHide(it.name, pin, unlocked) }
        val locked = cats.size - shown.size
        val tops = shown.filter { it.parentId.isBlank() }
        val subs = shown.filter { it.parentId.isNotBlank() }
        var first: Category? = null

        if (tops.isNotEmpty() && subs.isNotEmpty()) {
            topRowScroll.visibility = View.VISIBLE
            currentTop = tops.firstOrNull { it.id == currentTop?.id } ?: tops.first()
            for (t in tops) {
                val tv = catChip(t.name)
                tv.isSelected = t.id == currentTop?.id
                tv.setOnClickListener { pickTop(tv, t) }
                topRow.addView(tv)
            }
            currentTopView = (topRow.getChildAt(tops.indexOfFirst { it.id == currentTop?.id }) as? TextView)
            for (c in subs.filter { it.parentId == currentTop?.id }) {
                val tv = catChip(c.name)
                tv.setOnClickListener { pickCategory(tv, c) }
                categoryRow.addView(tv)
                if (first == null) first = c
                if (c.name == keepName) selectCategory(tv, c)
            }
        } else {
            topRowScroll.visibility = View.GONE
            currentTop = null
            currentTopView = null
            for (c in shown) {
                val tv = catChip(c.name)
                tv.setOnClickListener { pickCategory(tv, c) }
                categoryRow.addView(tv)
                if (first == null) first = c
                if (c.name == keepName) selectCategory(tv, c)
            }
        }
        lockedCount = locked
        updateLockBtn()
        return first
    }

    /** 解锁入口固定在次级分类行右侧，不跟着分类横向滚动，任何分类下都能看到 */
    private fun updateLockBtn() {
        if (!::lockBtn.isInitialized) return
        val unlocked = PinStore.isVodUnlocked()
        lockBtn.visibility = if (lockedCount > 0) View.VISIBLE else View.GONE
        lockBtn.text = if (unlocked) "🔓 重新上锁" else "🔒 解锁 $lockedCount"
        if (unlocked) {
            lockBtn.setTextColor(ContextCompat.getColorStateList(this, R.color.pill_text))
            lockBtn.background = ContextCompat.getDrawable(this, R.drawable.pill_bg)
        } else {
            lockBtn.setTextColor(ContextCompat.getColor(this, R.color.accent_text))
            lockBtn.background = ContextCompat.getDrawable(this, R.drawable.lock_chip_bg)
        }
    }

    /** 点一级分类：高亮并切到它下面的二级，加载第一个二级 */
    private fun pickTop(v: TextView, top: Category) {
        if (top.id == currentTop?.id) return
        currentTopView?.isSelected = false
        v.isSelected = true
        currentTopView = v
        currentTop = top
        val first = renderCategories(lastCats)
        if (first != null) {
            (categoryRow.getChildAt(0) as? TextView)?.let { selectCategory(it, first) }
            loadFirst(first)
        }
        v.post { v.requestFocus() }
    }

    /** 解锁：输满 4 位自动校验，不开软键盘 */
    private fun askPin() {
        PinPad.show(this, "家长锁", verify = { PinStore.verify(this, it) }, onOk = {
            PinStore.unlockVod()
            pinUnlocked = true
            updateLockBtn()
            renderCategories(lastCats)
            Toast.makeText(this, "已解锁", Toast.LENGTH_SHORT).show()
        })
    }

    /**
     * onResume / 60 秒巡检 / 设置页改 PIN 后复核：
     * PIN 变了就两处窗口一起收；解锁过期就只收点播窗口，并重建分类数组。
     */
    private fun syncPin() {
        if (!::categoryRow.isInitialized) return
        val p = PinStore.get(this)
        if (p != pinCode) {
            pinCode = p
            PinStore.relock()
            pinUnlocked = false
            if (lastCats.isNotEmpty()) {
                renderCategories(lastCats)
                focusFirstVisible()
            }
            return
        }
        val valid = PinStore.isVodUnlocked()
        if (pinUnlocked && !valid) {
            pinUnlocked = false
            if (lastCats.isNotEmpty()) {
                renderCategories(lastCats)
                focusFirstVisible()
            }
        } else if (pinUnlocked != valid) {
            pinUnlocked = valid
            if (lastCats.isNotEmpty()) renderCategories(lastCats)
        }
    }

    /** 重新上锁后当前分类被藏了：切回第一个可见分类并重新拉列表 */
    private fun focusFirstVisible() {
        val cur = currentCategory ?: return
        val pin = PinStore.get(this)
        if (!PinStore.shouldHide(cur.name, pin, pinUnlocked)) return
        // 有二级分类时只在当前一级的子项里找，别挑到「电影」这种空容器
        val pool = if (currentTop != null) {
            lastCats.filter { it.parentId == currentTop?.id }
        } else lastCats
        val first = pool.firstOrNull { !PinStore.shouldHide(it.name, pin, pinUnlocked) }
            ?: return
        val v = (0 until categoryRow.childCount).map { categoryRow.getChildAt(it) }
            .firstOrNull { it is TextView && it.text == first.name } as? TextView ?: return
        selectCategory(v, first)
        loadFirst(first)
    }

    /** 搜索结果兜底：老记录没有分类名时退回片名判定 */
    private fun filterVod(list: List<Vod>): List<Vod> {
        val pin = PinStore.get(this)
        if (pin.isEmpty() || PinStore.isVodUnlocked()) return list
        return list.filterNot { PinStore.shouldHide(it.type.ifBlank { it.name }, pin, false) }
    }

    private fun selectCategory(v: TextView, c: Category) {
        currentCatView?.isSelected = false
        v.isSelected = true
        currentCatView = v
        currentCategory = c
        // 筛选项是按分类给的（同一字段值也可能不同），换分类就回到默认
        filterValues.clear()
        updateFilterBtn()
    }

    private fun pickCategory(v: TextView, c: Category) {
        selectCategory(v, c)
        loadFirst(c)
    }

    /** 筛选按钮常驻顶栏；没筛选项就灰掉，避免焦点在分类之间跳动 */
    private fun updateFilterBtn() {
        val groups = currentCategory?.let { filtersByTid[it.id] }.orEmpty()
        val active = filterValues.count { it.value.isNotBlank() }
        filterBtn.text = if (active > 0 && groups.isNotEmpty()) "筛选 · $active" else "筛选"
        if (groups.isEmpty()) {
            filterBtn.alpha = 0.4f
            filterBtn.setTextColor(ContextCompat.getColor(this, R.color.text_faint))
        } else {
            filterBtn.alpha = 1f
            filterBtn.setTextColor(ContextCompat.getColorStateList(this, R.color.pill_text))
        }
    }

    /** 前 3 个 id 拼指纹：换分类却返回同一批片，明确提示站点没真筛 */
    private fun sigOf(list: List<Vod>): String = list.take(3).joinToString("|") { it.id }

    /** 分类身份：同一站、同一分类、同一组筛选才复用「已确认为空」的判断 */
    private fun catKey(site: Site, c: Category): String =
        site.key + "|" + c.id + "|" +
            filterValues.toSortedMap().entries.joinToString(",") { "${it.key}=${it.value}" }

    /** 分类第一页：三个数据源统一入口（spider jar / Kazumi 规则 / macCMS） */
    private suspend fun fetchCategoryPage(site: Site, c: Category): SpiderEngine.CategoryPage {
        val t0 = System.currentTimeMillis()
        return try {
            val r = when {
                KazumiApi.isKazumi(site) -> KazumiApi.categoryPage(site, c.id, 1)
                CmsApi.isCms(site) -> CmsApi.categoryPage(site, c.id, 1)
                else -> SpiderEngine.categoryPage(
                    site.spiderClass ?: error("站点没有解析类"),
                    c.id,
                    "1",
                    site.ext,
                    filterValues.toMap(),
                    site.jar,
                )
            }
            Trace.i(
                "cat",
                "${site.key} ${c.id}/${c.name} ${System.currentTimeMillis() - t0}ms " +
                    "n=${r.videos.size} total=${r.total} page=${r.page}/${r.pageCount} msg=${r.msg}",
            )
            r
        } catch (e: Throwable) {
            Trace.i("cat", "${site.key} ${c.id}/${c.name} ${System.currentTimeMillis() - t0}ms ERR ${e.message}")
            throw e
        }
    }

    /**
     * 首次进入一个分类：先直接拉，空了就在同一一级的兄弟分类里最多再试 2 个。
     * 不跨一级——否则高亮的父分类和实际内容对不上。规则站不走兜底（抓网页太慢）。
     */
    private fun loadFirst(cat: Category, fromHome: Boolean = false) {
        // 规则站不试空分类兜底：网页抓取太慢，空就提示去搜索
        if (KazumiApi.isKazumi(currentSite)) {
            loadFirstCandidate(cat, listOf(cat), 0, fromHome)
            return
        }
        // macCMS / spider 站的首分类常是空容器，在同级兄弟里最多再试 2 个
        val siblings = mutableListOf(cat)
        if (cat.parentId.isNotBlank()) {
            siblings += lastCats.filter {
                it.parentId == cat.parentId && it.id != cat.id &&
                    !PinStore.shouldHide(it.name, PinStore.get(this), PinStore.isVodUnlocked())
            }.take(2)
        }
        loadFirstCandidate(cat, siblings, 0, fromHome)
    }

    private fun loadFirstCandidate(
        cat: Category,
        candidates: List<Category>,
        idx: Int,
        fromHome: Boolean = false,
    ) {
        if (idx >= candidates.size) {
            loadingView.visibility = View.GONE
            // 首屏第一次就没内容：重跑一次首页（等价于用户手点一次站点），比反复重拉同一分类有效
            if (fromHome && !homeReloaded) {
                homeReloaded = true
                Trace.i("cat", "首屏分类全空（${cat.id}/${cat.name}），重跑一次首页")
                loadHome()
                return
            }
            // 全空也回到第一个，保持高亮和内容一致；首页有推荐位就先铺上，别留一块空屏
            val home = homeVideos
            if (home.isNotEmpty()) {
                setItems(home)
                status.text = "【${currentSite?.name.orEmpty()}】${cat.name} 暂无内容，先看首页推荐"
            } else {
                status.text = "【${currentSite?.name.orEmpty()} / ${cat.name}】这个分类没有返回内容，用「搜索」找片名"
            }
            return
        }
        val c = candidates[idx]
        val site = currentSite ?: return
        val seq = ++fetchSeq
        val prevSig = lastSig
        rawItems = emptyList()
        adapter.clear()
        loadingPage = true
        curPage = 1
        pageCount = 1
        catOpenEnded = false
        catExhausted = false
        catTotal = 0
        loadingView.visibility = View.VISIBLE
        status.text = "【${site.name}】${c.name} 载入中…"
        catJob?.cancel()
        catJob = lifecycleScope.launch {
            try {
                val t0 = System.currentTimeMillis()
                var res = fetchCategoryPage(site, c)
                val cost0 = System.currentTimeMillis() - t0
                Trace.i("cat", "${site.key} ${c.id}/${c.name} ${cost0}ms n=${res.videos.size} total=${res.total} msg=${res.msg}")
                // 「慢空」：一次就磨掉 8 秒还返回 0 条，说明源站根本没响应。
                // 这时候再重试、垫兄弟、换候选、重跑首页，只是把等待叠到一分钟，一次就收。
                val slowEmpty = res.videos.isEmpty() && cost0 >= slowEmptyMs
                // 刚开机 / 刚换接口时解析库的本地代理、站点令牌都还没热，首次请求常返回空列表。
                // 按总预算重拉（最多 5 次、累计约 17 秒），确认为空的分类记下来，下次不再干等。
                val emptyKey = catKey(site, c)
                if (slowEmpty) emptyCats += emptyKey
                var tries = 0
                while (!slowEmpty && idx == 0 && res.videos.isEmpty() && emptyKey !in emptyCats &&
                    tries < retryDelays.size
                ) {
                    status.text = "【${site.name}】${c.name} 载入中… 第 ${tries + 2} 次尝试"
                    delay(retryDelays[tries])
                    if (seq != fetchSeq) return@launch
                    res = fetchCategoryPage(site, c)
                    tries++
                }
                if (seq != fetchSeq) return@launch
                // 现象：首分类连续为空，但先点别的分类（成功一次）再切回来就有了。
                // 说明站点要「成功过一次其它分类」之后才给数据，这里照这个顺序垫一次再回头拉。
                if (idx == 0 && res.videos.isEmpty() && candidates.size > 1 && !slowEmpty) {
                    val pad = candidates[1]
                    runCatching { fetchCategoryPage(site, pad) }
                    if (seq != fetchSeq) return@launch
                    Trace.i("cat", "首分类空，先拉兄弟 ${pad.id}/${pad.name} 垫一次，再回头拉 ${c.id}/${c.name}")
                    res = fetchCategoryPage(site, c)
                }
                if (seq != fetchSeq) return@launch
                if (idx == 0 && res.videos.isEmpty()) emptyCats += emptyKey
                DoubanStore.warm(res.videos)
                if (res.videos.isEmpty() && idx + 1 < candidates.size && !slowEmpty) {
                    loadFirstCandidate(cat, candidates, idx + 1, fromHome)
                    return@launch
                }
                if (c.id != cat.id) {
                    // 落到了兄弟分类：把高亮同步过去，别让选中态停在空容器上
                    val v = (0 until categoryRow.childCount).map { categoryRow.getChildAt(it) }
                        .firstOrNull { it is TextView && it.text == c.name } as? TextView
                    if (v != null) selectCategory(v, c)
                }
                setItems(res.videos)
                curPage = res.page.coerceAtLeast(1)
                pageCount = res.pageCount.coerceAtLeast(curPage)
                catTotal = res.total
                catOpenEnded = res.openEnded
                val sig = sigOf(res.videos)
                val same = sig.isNotBlank() && sig == prevSig
                lastSig = sig
                status.text = when {
                    slowEmpty -> "【${site.name} / ${c.name}】站点没有响应，稍后再试"
                    same -> "这个站的分类接口没真筛：换了分类，返回的还是同一批影片"
                    catTotal > 0 -> "【${site.name} / ${c.name}】共 $catTotal 部 · 第 $curPage/$pageCount 页"
                    res.msg.isNotBlank() -> "【${site.name} / ${c.name}】${res.msg}"
                    catOpenEnded -> "【${site.name} / ${c.name}】已加载 ${res.videos.size} 部 · 继续下滑"
                    else -> "【${site.name} / ${c.name}】${res.videos.size} 部"
                }
                grid.post {
                    if (hasMorePages() && !grid.canScrollVertically(1)) maybeLoadMore()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                if (seq != fetchSeq) return@launch
                status.text = "分类失败：${e.message}"
                Log.e("MainActivity", "category failed", e)
            } finally {
                if (seq == fetchSeq) {
                    loadingPage = false
                    loadingView.visibility = View.GONE
                }
            }
        }
    }

    /** 还有没有下一页：插件给了页数就照页数，没给就只能翻到空页为止 */
    private fun hasMorePages(): Boolean = !catExhausted && (catOpenEnded || curPage < pageCount)

    /** 翻页：追加不重置焦点；空页把 pageCount 压住，别无限重试 */
    private fun loadMore(cat: Category) {
        val site = currentSite ?: return
        if (loadingPage || !hasMorePages()) return
        val seq = ++fetchSeq
        val page = curPage + 1
        loadingPage = true
        status.text = "【${site.name} / ${cat.name}】正在加载第 $page 页…"
        catJob = lifecycleScope.launch {
            try {
                val res = if (KazumiApi.isKazumi(site)) {
                    KazumiApi.categoryPage(site, cat.id, page)
                } else if (CmsApi.isCms(site)) {
                    CmsApi.categoryPage(site, cat.id, page)
                } else {
                    val clazz = site.spiderClass ?: return@launch
                    SpiderEngine.categoryPage(clazz, cat.id, page.toString(), site.ext, filterValues.toMap(), site.jar)
                }
                if (seq != fetchSeq) return@launch
                if (res.videos.isEmpty()) {
                    catExhausted = true
                    pageCount = page   // 网页列表翻到底：压住，不再请求
                    status.text = "【${site.name} / ${cat.name}】已加载 ${rawItems.size} 部 · 没有更多了"
                    return@launch
                }
                rawItems = rawItems + res.videos
                if (VodSort.mode(this@MainActivity) == VodSort.RATING ||
                    VodSort.asc(this@MainActivity)
                ) {
                    // 排序模式下整批重排，只排新一页会把顺序搅乱（不滚回顶部）
                    adapter.submit(VodSort.apply(this@MainActivity, rawItems))
                } else {
                    adapter.append(res.videos)
                }
                DoubanStore.warm(res.videos)
                curPage = page
                if (res.openEnded) catOpenEnded = true
                else pageCount = maxOf(res.pageCount, curPage)
                if (res.total > 0) catTotal = res.total
                status.text = when {
                    catTotal > 0 ->
                        "【${site.name} / ${cat.name}】共 $catTotal 部 · 第 $curPage/$pageCount 页"
                    catOpenEnded ->
                        "【${site.name} / ${cat.name}】已加载 ${rawItems.size} 部 · 第 $curPage 页"
                    else ->
                        "【${site.name} / ${cat.name}】已加载 ${rawItems.size} 部 · 第 $curPage/$pageCount 页"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Trace.e("MainActivity", "loadMore failed: ${e.message}")
            } finally {
                if (seq == fetchSeq) loadingPage = false
            }
        }
    }

    /** 焦点滑到倒数第二排附近就续拉下一页 */
    private fun maybeLoadMore() {
        val cat = currentCategory ?: return
        if (loadingPage || !hasMorePages()) return
        val lm = grid.layoutManager as? GridLayoutManager ?: return
        if (adapter.itemCount == 0) return
        if (lm.findLastVisibleItemPosition() >= adapter.itemCount - 7) {
            loadMore(cat)
        }
    }

    /** 二级分类（年份 / 地区 / 语言…），选中即按新条件重拉第一页 */
    private fun showFilterPanel() {
        val cat = currentCategory
        val groups = cat?.let { filtersByTid[it.id] }.orEmpty()
        if (cat == null || groups.isEmpty()) {
            Toast.makeText(this, "这个分类没有筛选项", Toast.LENGTH_SHORT).show()
            return
        }
        val view = layoutInflater.inflate(R.layout.dialog_filter, null)
        val panel = view.findViewById<View>(R.id.filterPanel)
        val slide = (resources.displayMetrics.widthPixels / 2f) + dp(24)
        panel.layoutParams = panel.layoutParams.apply {
            width = resources.displayMetrics.widthPixels / 2
        }
        panel.translationX = slide
        val container = view.findViewById<LinearLayout>(R.id.filterContainer)
        view.findViewById<TextView>(R.id.filterTitle).text = "筛选 · ${cat.name}"

        val dlg = Dialog(this)
        dlg.setContentView(view)
        dlg.window?.apply {
            setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
            setLayout(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
            )
            setDimAmount(0f)
        }

        val pillsByGroup = mutableMapOf<String, MutableList<TextView>>()

        fun render() {
            container.removeAllViews()
            pillsByGroup.clear()
            for (g in groups) {
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    ).apply { bottomMargin = dp(12) }
                }
                row.addView(TextView(this).apply {
                    text = g.name
                    textSize = 11.5f
                    setTextColor(ContextCompat.getColor(this@MainActivity, R.color.text_faint))
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    )
                })
                // 选项自动回行，横向不再套 ScrollView：右侧窄面板里横向滚动很难用遥控器走
                val flow = ChipFlowLayout(this).apply {
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                    )
                }
                val cur = filterValues[g.key].orEmpty()
                val pills = mutableListOf<TextView>()
                for (op in g.options) {
                    val tv = TextView(this).apply {
                        text = op.name.ifBlank { "全部" }
                        textSize = 12.5f
                        gravity = Gravity.CENTER
                        setPadding(dp(13), 0, dp(13), 0)
                        layoutParams = LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            dp(30),
                        )
                        setTextColor(
                            ContextCompat.getColorStateList(this@MainActivity, R.color.pill_text),
                        )
                        background = ContextCompat.getDrawable(this@MainActivity, R.drawable.pill_bg)
                        isFocusable = true
                        isFocusableInTouchMode = true
                        isClickable = true
                        tapToClick()
                        isSelected = if (cur.isEmpty()) op.value.isEmpty() else op.value == cur
                    }
                    tv.setOnClickListener {
                        tv.requestFocus()
                        pills.forEach { it.isSelected = false }
                        tv.isSelected = true
                        if (op.value.isBlank()) filterValues.remove(g.key)
                        else filterValues[g.key] = op.value
                        updateFilterBtn()
                        loadFirst(cat)
                    }
                    pills += tv
                    flow.addView(tv)
                }
                pillsByGroup[g.key] = pills
                row.addView(flow)
                container.addView(row)
            }
        }

        fun focusSelected() {
            val target = pillsByGroup.values
                .mapNotNull { list -> list.firstOrNull { it.isSelected } ?: list.firstOrNull() }
                .firstOrNull()
            target?.requestFocus()
        }

        fun close() {
            panel.animate().translationX(slide).setDuration(150)
                .withEndAction { dlg.dismiss() }.start()
        }

        view.findViewById<TextView>(R.id.filterReset).apply {
            isFocusableInTouchMode = true
            tapToClick()
            setOnClickListener {
                filterValues.clear()
                render()
                updateFilterBtn()
                loadFirst(cat)
                view.post { focusSelected() }
            }
        }
        view.findViewById<TextView>(R.id.filterDone).apply {
            isFocusableInTouchMode = true
            tapToClick()
            setOnClickListener { close() }
        }

        render()
        // 点击面板外的暗色区域关掉
        view.setOnClickListener { close() }
        // 关掉后把焦点还给筛选按钮，遥控器不会失去落点
        dlg.setOnDismissListener { filterBtn.post { filterBtn.requestFocus() } }
        dlg.show()
        panel.animate().translationX(0f).setDuration(180).start()
        // 弹窗刚显示时窗口还没拿到焦点，requestFocus 会失败，等一帧再给焦点
        view.post { focusSelected() }
        view.postDelayed({ focusSelected() }, 250)
    }

    private fun onVodClick(vod: Vod) {
        val site = currentSite ?: return
        if (!KazumiApi.isKazumi(site) && !CmsApi.isCms(site) && site.spiderClass == null) return
        DetailActivity.open(this, config, site, vod)
    }

    override fun onDestroy() {
        pinWatchJob?.cancel()
        sortPollJob?.cancel()
        DoubanStore.removeListener(doubanListener)
        super.onDestroy()
    }

}
