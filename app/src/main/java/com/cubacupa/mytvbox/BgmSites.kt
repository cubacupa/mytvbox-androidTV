package com.cubacupa.mytvbox

import android.content.Context

/**
 * 番剧站（Kazumi 规则站，type=9）的集合与当前站。
 *
 * 和点播是两条独立链路：
 * - 点播只认配置里的采集/蜘蛛站，规则站不混进去（不然点播站列表里会多出一串只有
 *   「最新更新」的站，纯干扰）；
 * - 番剧站来源有两处：手动导入的规则库（KazumiStore）与当前配置里写的 type=9，
 *   两处合并去重后才对外暴露，换接口不会把手动导入的规则冲掉。
 *
 * 删除是真的删：光从规则库移除不够，配置里若还写着同一个 type=9，下次载入又会长回来，
 * 所以配墓碑（bgm_gone），只有「恢复已删除」能把它们放出来。
 */
object BgmSites {

    private const val PREF = "bgm_sites"
    private const val KEY_CUR = "bgm_key"
    private const val KEY_GONE = "gone"

    fun prefs(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    /** 站身份：规则站的 api（kazumi://host）就是唯一标识，空 api 退回 key */
    fun idOf(site: Site): String {
        val api = site.api.trim().lowercase().trimEnd('/')
        return api.ifBlank { site.key.trim().lowercase() }
    }

    fun goneIds(ctx: Context): Set<String> =
        prefs(ctx).getStringSet(KEY_GONE, emptySet())?.toSet().orEmpty()

    fun goneCount(ctx: Context): Int = goneIds(ctx).size

    /** 手动导入的规则 + 当前配置里的 type=9，去重、去掉墓碑 */
    fun all(ctx: Context): List<Site> {
        val gone = goneIds(ctx)
        val out = LinkedHashMap<String, Site>()
        for (s in KazumiApi.sites(ctx)) {
            val id = idOf(s)
            if (id in gone) continue
            out[id] = s
        }
        val cfg = runCatching { ConfigRepository.cachedConfig(ctx) }.getOrNull()
        cfg?.sites.orEmpty().forEach { s ->
            if (s.type != 9) return@forEach
            val id = idOf(s)
            if (id in gone) return@forEach
            // 规则库里已有同站就不覆盖：手动导入的那份是用户自己选的规则版本
            if (out.containsKey(id)) return@forEach
            out[id] = s
        }
        return out.values.toList()
    }

    fun current(ctx: Context): Site? {
        val list = all(ctx)
        if (list.isEmpty()) return null
        val saved = prefs(ctx).getString(KEY_CUR, "").orEmpty()
        return list.firstOrNull { idOf(it) == saved } ?: list.first()
    }

    fun currentId(ctx: Context): String = current(ctx)?.let { idOf(it) }.orEmpty()

    fun select(ctx: Context, site: Site) {
        prefs(ctx).edit().putString(KEY_CUR, idOf(site)).apply()
    }

    /** 删站：规则库移除 + 记墓碑；删除当前站由调用方决定回落到哪个站 */
    fun remove(ctx: Context, site: Site) {
        val id = idOf(site)
        KazumiStore.remove(ctx, site.key)
        val gone = goneIds(ctx).toMutableSet()
        gone += id
        prefs(ctx).edit().putStringSet(KEY_GONE, gone).apply()
        if (currentId(ctx) == id) {
            // 当前站被删：先清指针，下次 current() 自然回落到第一个
            prefs(ctx).edit().remove(KEY_CUR).apply()
        }
    }

    /** 恢复已删除：清墓碑。规则库那份已经删掉了，只能靠配置里再吸收回来 */
    fun restoreAll(ctx: Context) {
        prefs(ctx).edit().remove(KEY_GONE).apply()
    }

    /** 手动导入规则后顺手销墓碑，否则刚导的站会被自己之前的删除记录挡住 */
    fun revive(ctx: Context, site: Site) {
        val gone = goneIds(ctx).toMutableSet()
        if (gone.remove(idOf(site))) {
            prefs(ctx).edit().putStringSet(KEY_GONE, gone).apply()
        }
    }
}
