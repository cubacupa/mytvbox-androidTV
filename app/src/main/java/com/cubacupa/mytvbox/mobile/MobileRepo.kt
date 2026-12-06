package com.cubacupa.mytvbox.mobile

import android.content.Context
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.cubacupa.mytvbox.CmsApi
import com.cubacupa.mytvbox.ConfigRepository
import com.cubacupa.mytvbox.KazumiApi
import com.cubacupa.mytvbox.Site
import com.cubacupa.mytvbox.SpiderEngine
import com.cubacupa.mytvbox.SpiderProbe
import com.cubacupa.mytvbox.Trace
import com.cubacupa.mytvbox.TvConfig
import com.cubacupa.mytvbox.Vod
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/**
 * 手机端数据门面。TV 端 MainActivity 里那套「配置 → jar → 三类站点分派」原样收进来，
 * 手机各页只调这里，保证两端拿到的是同一份数据、同一套过滤规则。
 */
internal class MobileRepo(private val activity: AppCompatActivity) {

    var config: TvConfig? = null
    var sites: List<Site> = emptyList()
    var current: Site? = null
    var jarLoaded = false
    var source = ""
    var onState: (String) -> Unit = {}
    var onReady: () -> Unit = {}

    private var loadJob: Job? = null
    private var seq = 0

    fun load() {
        val my = ++seq
        loadJob?.cancel()
        onState("正在读取配置…")
        loadJob = activity.lifecycleScope.launch {
            try {
                // 先按磁盘缓存起步，网络失败也有站点可看
                ConfigRepository.cachedConfig(activity)?.let { applyConfig(it, "缓存") }
                val r = ConfigRepository.load(activity)
                if (my != seq) return@launch
                if (r.isFailure) {
                    val kz = KazumiApi.sites(activity)
                    if (kz.isEmpty()) {
                        onState("配置加载失败：${r.exceptionOrNull()?.message ?: "未知错误"}")
                        onReady()
                        return@launch
                    }
                    sites = kz
                    current = restore(kz)
                    source = "Kazumi"
                    onState("Kazumi 规则站 · ${kz.size} 个")
                    onReady()
                    return@launch
                }
                val (src, json) = r.getOrThrow()
                val cfg = try { TvConfig.parse(json) } catch (e: Throwable) {
                    onState("配置格式错误：${e.message}")
                    onReady()
                    return@launch
                }
                applyConfig(cfg, src)
                onState("加载 spider 引擎…")
                val sample = sites.firstOrNull { it.isSpider && it.spiderClass != null }
                val jr = SpiderProbe.load(
                    activity, cfg.spider,
                    sampleClass = sample?.spiderClass, sampleExt = sample?.ext,
                )
                if (my != seq) return@launch
                jarLoaded = jr.isSuccess
                if (!jr.isSuccess) {
                    // jar 挂了仍保留 CMS / Kazumi 站
                    val usable = sites.filter { CmsApi.isCms(it) || KazumiApi.isKazumi(it) }
                    if (usable.isNotEmpty()) {
                        sites = usable
                        current = restore(usable)
                        onState("spider 不可用，已切到 ${usable.size} 个免 jar 站点")
                    } else {
                        onState("spider 加载失败：${jr.exceptionOrNull()?.message}")
                    }
                } else {
                    onState("已就绪 · ${sites.size} 个站点")
                }
                onReady()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Throwable) {
                Trace.e("MobileRepo", "load failed: ${e.message}")
                onState("加载失败：${e.message}")
                onReady()
            }
        }
    }

    private fun applyConfig(cfg: TvConfig, src: String) {
        config = cfg
        source = src
        sites = cfg.sites.filter {
            (it.isSpider && it.spiderClass != null) || CmsApi.isCms(it)
        } + KazumiApi.sites(activity)
        current = restore(sites)
    }

    private fun restore(list: List<Site>): Site? {
        if (list.isEmpty()) return null
        val saved = ConfigRepository.getSiteKey(activity)
        return list.firstOrNull { it.key == saved }
            ?: list.firstOrNull { it.key == "KanJu" }
            ?: list.first()
    }

    fun select(site: Site) {
        current = site
        ConfigRepository.saveSiteKey(activity, site.key)
    }

    suspend fun home(site: Site) = when {
        KazumiApi.isKazumi(site) -> KazumiApi.home(site)
        CmsApi.isCms(site) -> CmsApi.home(site)
        else -> {
            val clazz = site.spiderClass ?: throw IllegalStateException("这个站点没有播放器类")
            SpiderEngine.home(clazz, site.ext, site.jar)
        }
    }

    suspend fun category(site: Site, tid: String, page: Int, filters: Map<String, String> = emptyMap()) =
        when {
            KazumiApi.isKazumi(site) -> KazumiApi.categoryPage(site, tid, page)
            CmsApi.isCms(site) -> CmsApi.categoryPage(site, tid, page)
            else -> {
                val clazz = site.spiderClass ?: throw IllegalStateException("这个站点没有播放器类")
                SpiderEngine.categoryPage(clazz, tid, page.toString(), site.ext, filters, site.jar)
            }
        }

    suspend fun detail(site: Site, id: String): Vod? =
        when {
            KazumiApi.isKazumi(site) -> KazumiApi.detail(activity, site, id)
            CmsApi.isCms(site) -> CmsApi.detail(site, id)
            else -> {
                val clazz = site.spiderClass ?: return null
                SpiderEngine.detail(clazz, id, site.ext, jar = site.jar)
            }
        }

    /** 拿详情；列表项是目录（vod_tag=folder）的要先展开，别拿目录 id 当详情 id 调 */
    suspend fun detail(site: Site, v: Vod): Vod? =
        if (v.isFolder) {
            val clazz = site.spiderClass ?: return null
            SpiderEngine.detailFor(clazz, site.ext, v, jar = site.jar)
        } else {
            detail(site, v.id)
        }

    suspend fun search(site: Site, key: String, page: Int = 1): List<Vod> =
        when {
            KazumiApi.isKazumi(site) -> KazumiApi.search(activity, site, key)
            CmsApi.isCms(site) -> CmsApi.search(site, key, page)
            else -> {
                val clazz = site.spiderClass ?: return emptyList()
                SpiderEngine.search(clazz, key, site.ext, page.toString(), jar = site.jar)
            }
        }

    fun dispose() {
        seq++
        loadJob?.cancel()
    }
}
