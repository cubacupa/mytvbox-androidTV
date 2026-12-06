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

    /**
     * 站点身份键。
     *
     * 只看 api 会出事：同一个采集器（csp_PanWebShare 这类）下十几个站点 api 一模一样，
     * 真正区分它们的是 ext 里的站点地址（至臻 / 木偶 / 多多 / 快映 / 虎斑 都是这种）。
     * 所以 csp_ 开头的站点把 ext 里的站点地址也算进身份；其余站点仍然只认 api。
     */
    fun siteId(site: Site): String {
        val base = normApi(site.api)
        if (base.isBlank()) return ""
        if (!base.startsWith("csp_")) return base
        val k = extKey(site.ext)
        return if (k.isBlank()) base else "$base#$k"
    }

    /** ext 里第一个站点地址的主机加端口，做稳定指纹（同一份配置反复加载不会变） */
    private fun extKey(ext: String?): String {
        val e = ext?.trim().orEmpty()
        if (e.isBlank()) return ""
        val first = URL_RE.find(e)?.value?.trimEnd('/').orEmpty()
        if (first.isEmpty()) return e.lowercase(Locale.ROOT).take(60)
        return runCatching {
            val u = android.net.Uri.parse(first)
            val host = u.host.orEmpty().lowercase(Locale.ROOT)
            when {
                host.isEmpty() -> first.lowercase(Locale.ROOT)
                u.port > 0 -> "$host:${u.port}"
                else -> host
            }
        }.getOrDefault(first.lowercase(Locale.ROOT))
    }

    private val URL_RE = Regex("""https?://[^\s"'<>\]]+""")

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
                    jar = o.optString("jar").trim().takeIf { it.isNotEmpty() },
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
            // 站点自己那份解析库也要跟着走，否则收进来的 XYQHiker 类站换个接口就再也打不开；
            // 相对地址在这儿已经失去参照，能补成绝对地址就先补
            it.jar?.let { jar -> o.put("jar", SpiderEngine.siteJarUrl(jar) ?: jar) }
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

    /** 载入规则 / 导入站点时用：按身份键命中就原地换新，没有才追加，绝不删已有站 */
    fun save(ctx: Context, site: Site) {
        val id = siteId(site)
        if (id.isBlank()) return
        val rest = collected(ctx).filterNot { siteId(it) == id }
        persist(ctx, rest + site)
    }

    /**
     * 能不能收进 Default。
     *
     * Guard 系站点（csp_XxxGuard）靠配套的加壳 jar 和本地代理才跑得起来：
     * Default 只有一个 jar 位，这类站收进去会跟已有的普通站互相顶掉，整批变 0 源。
     * 所以列表里不给它们收录入口，只在当前接口下切换着看。
     */
    fun canCollect(site: Site): Boolean {
        if (site.type == 4) return false
        val cls = site.spiderClass ?: return true
        return !cls.endsWith("Guard", true)
    }

    /** 这个站点现在在不在 Default 里：内置站看移除清单，其它站看收集清单 */
    fun inDefault(ctx: Context, site: Site): Boolean {
        val id = siteId(site)
        if (id.isBlank()) return false
        if (isBuiltin(site.api)) return normApi(site.api) !in removed(ctx)
        return collected(ctx).any { siteId(it) == id }
    }

    /** 收进 Default：内置站从移除清单里恢复，其它站进收集清单 */
    fun addToDefault(ctx: Context, site: Site): String {
        val id = siteId(site)
        if (id.isBlank()) return "这个站点没有 api 地址，收不了"
        if (isBuiltin(site.api)) {
            persistRemoved(ctx, removed(ctx).filterNot { it == normApi(site.api) })
            return "已把「${site.name}」放回 Default"
        }
        if (site.type == 4) return "type=4 需要专门的解析引擎，暂时收不了"
        if (!canCollect(site)) return "这类站点要用配套组件才能跑，收进 Default 也带不起来"
        if (collected(ctx).any { siteId(it) == id }) return "「${site.name}」已经在 Default 里了"
        save(ctx, site)
        val total = BuiltinDefault.activeBuiltinCount(ctx) + collected(ctx).size
        return "已收进 Default「${site.name}」，现在共 $total 个站点"
    }

    /** 点播页的收藏操作：同一个入口两个方向 */
    fun toggle(ctx: Context, site: Site): String {
        val id = siteId(site)
        if (id.isBlank()) return "这个站点没有 api 地址，不能收"
        // 安卓盒子能跑 spider 引擎，type=3（含 csp_/js: 形式）照常收；
        // 只有 type=4 需要另一套 js 引擎，我们这边还没有。
        if (site.type == 4) return "type=4 需要专门的解析引擎，暂时收不了"
        if (isBuiltin(site.api)) return "这是 Default 自带的内置站点，不用收"
        val has = collected(ctx).any { siteId(it) == id }
        if (has) {
            persist(ctx, collected(ctx).filterNot { siteId(it) == id })
            return "已从 Default 移除「${site.name}」"
        }
        if (!canCollect(site)) return "这类站点要用配套组件才能跑，收进 Default 也带不起来"
        save(ctx, site)
        val total = BuiltinDefault.activeBuiltinCount(ctx) + collected(ctx).size
        return "已收进 Default「${site.name}」，现在共 $total 个站点"
    }

    /** 设置页删除：内置站写移除清单，收集站直接从清单删 */
    fun removeSite(ctx: Context, site: Site): String {
        val id = siteId(site)
        if (id.isBlank()) return "这个站点没有 api 地址，删不了"
        val mapi = normApi(site.api)
        if (isBuiltin(site.api)) {
            val removed = removed(ctx).toMutableList()
            if (mapi !in removed) removed += mapi
            persistRemoved(ctx, removed)
            return "已移除内置站点「${site.name}」，可在设置页恢复"
        }
        val all = collected(ctx)
        if (all.none { siteId(it) == id }) {
            return "这条站点不在你收集的 Default 清单里，不能删"
        }
        persist(ctx, all.filterNot { siteId(it) == id })
        return "已从 Default 删除「${site.name}」"
    }

    /** 恢复内置站是全量清空移除清单，不做逐条撤销 */
    fun restoreBuiltins(ctx: Context) {
        persistRemoved(ctx, emptyList())
    }
}
