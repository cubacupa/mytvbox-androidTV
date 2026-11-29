package com.cubacupa.mytvbox

import android.content.Context

/**
 * 家长锁：4 位 PIN + 固定敏感词表，按「分类名」隐藏整块分类。
 *
 * - 没设 PIN = 不拦任何东西；
 * - 隐藏发生在数据层（列表构建时剔除），不用 GONE / alpha 遮罩；
 * - 点播、历史各有一份 30 分钟解锁窗口，互不相通；解锁态只在进程内存，不落盘；
 * - 改 PIN / 清 PIN 立刻把两个窗口一起收掉；读解锁态时顺手判过期。
 */
object PinStore {

    private const val PREF = "xhub_pin"
    private const val KEY_PIN = "pin"
    private const val UNLOCK_TTL_MS = 30 * 60 * 1000L

    /** 固定内置，不给编辑：「理论」是「伦理」的常见错写；「性」故意过宽，宁可多藏 */
    private val WORDS = listOf("伦理", "理论", "福利", "三级", "性", "色情", "情色", "写真", "擦边")

    private var vodUnlocked = false
    private var vodAt = 0L
    private var hisUnlocked = false
    private var hisAt = 0L

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)

    /** 没设置 / 不合法都当没设置 */
    fun get(ctx: Context): String {
        val p = prefs(ctx).getString(KEY_PIN, "").orEmpty().trim()
        return if (p.length == 4 && p.all { it.isDigit() }) p else ""
    }

    fun hasPin(ctx: Context): Boolean = get(ctx).isNotEmpty()

    fun verify(ctx: Context, pin: String): Boolean {
        val saved = get(ctx)
        return saved.isNotEmpty() && saved == pin.trim()
    }

    /** 改 PIN 不验旧 PIN，但立刻全部重新上锁 */
    fun set(ctx: Context, pin: String) {
        if (pin.length != 4 || !pin.all { it.isDigit() }) return
        prefs(ctx).edit().putString(KEY_PIN, pin).apply()
        relock()
    }

    fun clear(ctx: Context) {
        prefs(ctx).edit().remove(KEY_PIN).remove("hidden_cats").apply()
        relock()
    }

    // ---------------- 两份独立解锁态 ----------------

    fun unlockVod() {
        vodUnlocked = true
        vodAt = System.currentTimeMillis()
    }

    fun unlockHistory() {
        hisUnlocked = true
        hisAt = System.currentTimeMillis()
    }

    fun isVodUnlocked(): Boolean {
        if (vodUnlocked && System.currentTimeMillis() - vodAt >= UNLOCK_TTL_MS) vodUnlocked = false
        return vodUnlocked
    }

    fun isHistoryUnlocked(): Boolean {
        if (hisUnlocked && System.currentTimeMillis() - hisAt >= UNLOCK_TTL_MS) hisUnlocked = false
        return hisUnlocked
    }

    fun lockVod() {
        vodUnlocked = false
        vodAt = 0L
    }

    fun lockHistory() {
        hisUnlocked = false
        hisAt = 0L
    }

    /** 改 PIN / 清 PIN / 页面复核到 PIN 变了：两处窗口一起收 */
    fun relock() {
        lockVod()
        lockHistory()
    }

    // ---------------- 判定 ----------------

    fun isRestricted(name: String): Boolean = WORDS.any { name.contains(it) }

    /** 界面统一出口：没设 PIN / 已解锁 / 名字不命中，任一成立都不隐藏 */
    fun shouldHide(name: String, pin: String, unlocked: Boolean): Boolean =
        pin.length == 4 && !unlocked && isRestricted(name)

    /** 兼容旧调用；词表固定，不接受用户编辑 */
    fun hiddenCats(ctx: Context): Set<String> = WORDS.toSet()
}
