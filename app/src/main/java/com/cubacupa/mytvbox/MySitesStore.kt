package com.cubacupa.mytvbox

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale

/**
 * Default 的两个用户清单：
 * - 收集站（tvbox_my_sites）：字段与配置 sites 元素一致，直接拼回 Default；
 * - 移除清单（tvbox_removed_builtin）：归一化后的内置站 api。
 *
 * 身份键只认 api（trim + 小写 + 去尾部斜杠），不用 key/name。
 * 两者都不参与「清空配置」，清空只是重置接口地址。
 */
object MySitesStore {

    private const val PREF_SITES = "tvbox_my_sites"
    private const val PREF_REMOVED = "tvbox_removed_builtin"
    private const val KEY_LIST = "list"

    fun normApi(api: String): String = api.trim().lowercase(Locale.ROOT).trimEnd('/')

    fun isBuiltin(api: String): Boolean {
        val n = normApi(api)
        return n.isNotBlank() && n in BuiltinDefault.BUILTIN_APIS
    }

    fun collected(ctx: Context): List<Site> {
        val raw = ctx.getSharedPreferences(PREF_SITES, Context.MODE_PRIVATE)
            .getString(KEY_LIST, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                val api = o.optString("api")
                if (api.isBlank()) null else Site(
                    key = o.optString("key").ifBlank { normApi(api) },
                    name = o.optString("name").ifBlank { ConfigRepository.labelOf(api) },
                    type = o.optInt("type", 1),
                    api = api,
                    searchable = o.optInt("searchable", 1) == 1,
                    ext = when (val e = o.opt("ext")) {
                        null, JSONObject.NULL -> null
                        is String -> e
                        else -> e.toString()
                    },
                )
            }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    fun removed(ctx: Context): List<String> {
        val raw = ctx.getSharedPreferences(PREF_REMOVED, Context.MODE_PRIVATE)
            .getString(KEY_LIST, "").orEmpty()
        if (raw.isBlank()) return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { arr.optString(it).takeIf { v -> v.isNotBlank() } }
        } catch (_: Throwable) {
            emptyList()
        }
    }

    private fun persist(ctx: Context, sites: List<Site>) {
        val arr = JSONArray()
        sites.forEach {
            val o = JSONObject()
                .put("key", it.key)
                .put("name", it.name)
                .put("type", it.type)
                .put("api", it.api)
                .put("searchable", if (it.searchable) 1 else 0)
                .put("quickSearch", 1)
                .put("filterable", 0)
            it.ext?.let { ext -> o.put("ext", ext) }
            arr.put(o)
        }
        ctx.getSharedPreferences(PREF_SITES, Context.MODE_PRIVATE).edit()
            .putString(KEY_LIST, arr.toString()).apply()
    }

    private fun persistRemoved(ctx: Context, apis: List<String>) {
        val arr = JSONArray()
        apis.forEach { arr.put(it) }
        ctx.getSharedPreferences(PREF_REMOVED, Context.MODE_PRIVATE).edit()
            .putString(KEY_LIST, arr.toString()).apply()
    }

    /** 载入规则 / 导入站点时用：按 api 命中就原地换新，没有才追加，绝不删已有站 */
    fun save(ctx: Context, site: Site) {
        val id = normApi(site.api)
        if (id.isBlank()) return
        val rest = collected(ctx).filterNot { normApi(it.api) == id }
        persist(ctx, rest + site)
    }

    /** 这个站点现在在不在 Default 里：内置站看移除清单，其它站看收集清单 */
    fun inDefault(ctx: Context, api: String): Boolean {
        val id = normApi(api)
        if (id.isBlank()) return false
        if (isBuiltin(api)) return id !in removed(ctx)
        return collected(ctx).any { normApi(it.api) == id }
    }

    /** 收进 Default：内置站从移除清单里恢复，其它站进收集清单 */
    fun addToDefault(ctx: Context, site: Site): String {
        val id = normApi(site.api)
        if (id.isBlank()) return "这个站点没有 api 地址，收不了"
        if (isBuiltin(site.api)) {
            persistRemoved(ctx, removed(ctx).filterNot { it == id })
            return "已把「${site.name}」放回 Default"
        }
        if (site.type == 4) return "type=4 需要专门的解析引擎，暂时收不了"
        if (collected(ctx).any { normApi(it.api) == id }) return "「${site.name}」已经在 Default 里了"
        save(ctx, site)
        val total = BuiltinDefault.activeBuiltinCount(ctx) + collected(ctx).size
        return "已收进 Default「${site.name}」，现在共 $total 个站点"
    }

    /** 点播页的收藏操作：同一个入口两个方向 */
    fun toggle(ctx: Context, site: Site): String {
        val id = normApi(site.api)
        if (id.isBlank()) return "这个站点没有 api 地址，不能收"
        // 安卓盒子能跑 spider 引擎，type=3（含 csp_/js: 形式）照常收；
        // 只有 type=4 需要另一套 js 引擎，我们这边还没有。
        if (site.type == 4) return "type=4 需要专门的解析引擎，暂时收不了"
        if (isBuiltin(site.api)) return "这是 Default 自带的内置站点，不用收"
        val has = collected(ctx).any { normApi(it.api) == id }
        if (has) {
            persist(ctx, collected(ctx).filterNot { normApi(it.api) == id })
            return "已从 Default 移除「${site.name}」"
        }
        save(ctx, site)
        val total = BuiltinDefault.activeBuiltinCount(ctx) + collected(ctx).size
        return "已收进 Default「${site.name}」，现在共 $total 个站点"
    }

    /** 设置页删除：内置站写移除清单，收集站直接从清单删 */
    fun removeSite(ctx: Context, site: Site): String {
        val id = normApi(site.api)
        if (id.isBlank()) return "这个站点没有 api 地址，删不了"
        if (isBuiltin(site.api)) {
            val removed = removed(ctx).toMutableList()
            if (id !in removed) removed += id
            persistRemoved(ctx, removed)
            return "已移除内置站点「${site.name}」，可在设置页恢复"
        }
        val all = collected(ctx)
        if (all.none { normApi(it.api) == id }) {
            return "这条站点不在你收集的 Default 清单里，不能删"
        }
        persist(ctx, all.filterNot { normApi(it.api) == id })
        return "已从 Default 删除「${site.name}」"
    }

    /** 恢复内置站是全量清空移除清单，不做逐条撤销 */
    fun restoreBuiltins(ctx: Context) {
        persistRemoved(ctx, emptyList())
    }
}
