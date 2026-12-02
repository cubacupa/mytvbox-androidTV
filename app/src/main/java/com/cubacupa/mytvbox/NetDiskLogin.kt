package com.cubacupa.mytvbox

import android.content.Context
import android.webkit.CookieManager

/**
 * App 级网盘登录态。
 *
 * WebView 的 CookieManager 是进程级单例：在设置页扫码登录后，cookie 落在全局，
 * 之后播放页的嗅探 WebView 打开同一个网盘的分享链接时会自动带上，
 * 所以登录不依赖任何一个点播源，换源也不用重登。
 *
 * 状态判定：cookie 里的关键字段（百度 BDUSS、夸克/UC __pus、阿里 access_token）。
 * 阿里云盘的 token 存在 localStorage，无法在设置页同步读取，
 * 因此登录页读到后用 [markLoggedIn] 落一个标记位兜底。
 */
object NetDiskLogin {

    data class Disk(val key: String, val name: String, val home: String, val markers: List<String>)

    val DISKS = listOf(
        Disk("baidu", "百度网盘", "https://pan.baidu.com/", listOf("BDUSS")),
        Disk("quark", "夸克网盘", "https://pan.quark.cn/", listOf("__puus", "__pus")),
        Disk("uc", "UC 网盘", "https://drive.uc.cn/", listOf("__puus", "__pus")),
        Disk("ali", "阿里云盘", "https://www.aliyundrive.com/", listOf("access_token", "refresh_token")),
        // 115 网页登录后种 UID/CID/SEID/KID 四件套，SEID 是会话凭证
        Disk("115", "115 网盘", "https://115.com/", listOf("SEID", "KID")),
        // 迅雷分享匿名可读，登录只为带账号 Cookie 换会员画质档；sessionid 是会话凭证
        Disk("xunlei", "迅雷网盘", "https://pan.xunlei.com/", listOf("sessionid")),
    )

    private const val PREFS = "netdisk_login"

    private fun prefs(context: Context) = context.applicationContext.getSharedPreferences(PREFS, 0)

    fun diskOf(key: String): Disk? = DISKS.firstOrNull { it.key == key }

    /** cookie 或 localStorage 文本里是否出现登录标志 */
    fun matches(disk: Disk, blob: String): Boolean =
        disk.markers.any { blob.contains(it, ignoreCase = true) }

    /** 只看当前进程 cookie jar，不读标记位 */
    fun hasCookies(disk: Disk): Boolean {
        val c = try {
            CookieManager.getInstance().getCookie(disk.home).orEmpty()
        } catch (_: Throwable) {
            ""
        }
        return matches(disk, c)
    }

    fun isLoggedIn(context: Context, disk: Disk): Boolean =
        prefs(context).getBoolean(disk.key, false) || hasCookies(disk)

    /** 登录页检测到登录态后调用，落标记位并立刻把 cookie 刷到磁盘 */
    fun markLoggedIn(context: Context, disk: Disk) {
        prefs(context).edit().putBoolean(disk.key, true).apply()
        try {
            CookieManager.getInstance().flush()
        } catch (_: Throwable) {
        }
    }

    /** 清除某个网盘：cookie 全删 + 标记位清掉 */
    fun clear(context: Context, disk: Disk) {
        try {
            val cm = CookieManager.getInstance()
            val all = cm.getCookie(disk.home).orEmpty()
            val names = all.split(";").mapNotNull { part ->
                val n = part.substringBefore("=").trim()
                n.ifEmpty { null }
            }
            if (names.isNotEmpty()) {
                // 登录 cookie 常种在父域（百度 BDUSS 属 .baidu.com），
                // 用 pan.baidu.com 这个 host 过期删不掉，必须显式带 Domain= 逐域清。
                val host = disk.home.removePrefix("https://").removePrefix("http://")
                    .substringBefore("/")
                val domains = LinkedHashSet<String>()
                domains += host
                domains += ".$host"
                var parent = host
                while (parent.contains(".")) {
                    parent = parent.substringAfter(".")
                    domains += parent
                    domains += ".$parent"
                }
                for (name in names) {
                    for (dom in domains) {
                        cm.setCookie(disk.home, "$name=; Max-Age=0; Path=/; Domain=$dom")
                    }
                }
            }
            cm.flush()
        } catch (_: Throwable) {
        }
        prefs(context).edit().putBoolean(disk.key, false).apply()
    }

    fun loggedCount(context: Context): Int = DISKS.count { isLoggedIn(context, it) }
}
