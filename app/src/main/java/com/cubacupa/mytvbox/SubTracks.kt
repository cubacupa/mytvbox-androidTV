package com.cubacupa.mytvbox

import android.content.Context
import androidx.media3.common.Format
import androidx.media3.common.MimeTypes
import java.util.Locale

/**
 * 内嵌字幕轨的公共逻辑：语言名、排序用的语种判断、以及用户选择落盘。
 * 电视播放页（PlayerActivity）和手机播放页（MobilePlayerActivity）共用这一份，
 * 两端挑的字幕也互相认。
 */
object SubTracks {

    /** 字幕轨常见语言码 → 中文名，比 Locale 跟随系统语言稳 */
    private val LANG_NAMES = mapOf(
        "zh" to "中文", "zh-hans" to "简体中文", "zh-hant" to "繁体中文",
        "zh-cn" to "简体中文", "zh-sg" to "简体中文",
        "zh-tw" to "繁体中文", "zh-hk" to "繁体中文", "zh-mo" to "繁体中文",
        "chi" to "中文", "zho" to "中文", "chs" to "简体中文", "cht" to "繁体中文",
        "en" to "英语", "en-us" to "英语（美国）", "en-gb" to "英语（英国）",
        "eng" to "英语",
        "ja" to "日语", "jpn" to "日语", "ko" to "韩语", "kor" to "韩语",
        "fr" to "法语", "fre" to "法语", "fra" to "法语",
        "de" to "德语", "ger" to "德语", "deu" to "德语",
        "es" to "西班牙语", "spa" to "西班牙语",
        "es-es" to "西班牙语（西班牙）", "es-419" to "西班牙语（拉美）",
        "pt" to "葡萄牙语", "por" to "葡萄牙语",
        "pt-br" to "葡萄牙语（巴西）", "pt-pt" to "葡萄牙语（葡萄牙）",
        "ru" to "俄语", "rus" to "俄语", "uk" to "乌克兰语",
        "it" to "意大利语", "ita" to "意大利语",
        "nl" to "荷兰语", "dut" to "荷兰语", "nld" to "荷兰语",
        "pl" to "波兰语", "pol" to "波兰语",
        "tr" to "土耳其语", "tur" to "土耳其语",
        "th" to "泰语", "tha" to "泰语", "vi" to "越南语", "vie" to "越南语",
        "id" to "印尼语", "ind" to "印尼语", "ms" to "马来语", "may" to "马来语",
        "ms-ind" to "马来语（印尼）",
        "ar" to "阿拉伯语", "ara" to "阿拉伯语", "he" to "希伯来语", "heb" to "希伯来语",
        "hi" to "印地语", "hin" to "印地语", "fa" to "波斯语", "per" to "波斯语",
        "bg" to "保加利亚语", "bul" to "保加利亚语",
        "cs" to "捷克语", "cze" to "捷克语", "ces" to "捷克语",
        "da" to "丹麦语", "dan" to "丹麦语",
        "el" to "希腊语", "gre" to "希腊语", "ell" to "希腊语",
        "et" to "爱沙尼亚语", "est" to "爱沙尼亚语",
        "fi" to "芬兰语", "fin" to "芬兰语",
        "hu" to "匈牙利语", "hun" to "匈牙利语",
        "lt" to "立陶宛语", "lit" to "立陶宛语",
        "lv" to "拉脱维亚语", "lav" to "拉脱维亚语",
        "mk" to "马其顿语", "mac" to "马其顿语", "mkd" to "马其顿语",
        "no" to "挪威语", "nor" to "挪威语", "no-nob" to "挪威语（书面）",
        "ro" to "罗马尼亚语", "rum" to "罗马尼亚语", "ron" to "罗马尼亚语",
        "sk" to "斯洛伐克语", "slo" to "斯洛伐克语", "slk" to "斯洛伐克语",
        "sl" to "斯洛文尼亚语", "slv" to "斯洛文尼亚语",
        "sv" to "瑞典语", "swe" to "瑞典语",
        "hbs" to "塞尔维亚-克罗地亚语", "hbs-hrv" to "克罗地亚语",
        "hbs-srp" to "塞尔维亚语", "hr" to "克罗地亚语", "sr" to "塞尔维亚语",
    )

    /**
     * 播放器给 HLS 自动挂出来的「内嵌 CC」轨（CEA-608/708）。
     *
     * 这类轨不是文件里真有的字幕，是 TS 流解析时顺手建出来的：源文件没有字幕时，
     * 列表里也会多出一条没有语言、没有名字的轨（界面显示「未命名字幕」），
     * 选中后屏幕上一个字也不出。阿里转码流、采集站转码流基本都是这种情况，
     * 所以统一按「不算字幕」处理，不进列表、不自动套用。
     */
    fun isInbandCc(f: Format): Boolean {
        val m = f.sampleMimeType.orEmpty()
        return m == MimeTypes.APPLICATION_CEA608 || m == MimeTypes.APPLICATION_CEA708
    }

    /** 语言码转中文名。mkv 大多只写主语言（zh / en），带子标签的能认就认 */
    fun langLabel(raw: String): String {
        val l = raw.lowercase().trim()
        if (l.isBlank() || l == "und") return ""
        LANG_NAMES[l]?.let { return it }
        LANG_NAMES[l.substringBefore('-')]?.let { return it }
        return runCatching { Locale.forLanguageTag(l).displayName }.getOrDefault("").ifBlank { l }
    }

    fun isChinese(f: Format): Boolean {
        val l = f.language.orEmpty().lowercase()
        if (l.startsWith("zh") || l in setOf("chi", "zho", "cmn", "yue", "chs", "cht")) return true
        val s = (f.label.orEmpty() + " " + l).lowercase()
        return s.contains("中") || s.contains("chi") || s.contains("chs") || s.contains("cht")
    }

    fun name(f: Format): String {
        val label = f.label.orEmpty().trim()
        val langName = langLabel(f.language.orEmpty())
        val kind = when {
            f.sampleMimeType?.contains("pgs", true) == true -> "图形"
            f.sampleMimeType?.contains("ssa", true) == true -> "ASS"
            f.sampleMimeType?.contains("text", true) == true -> "文本"
            else -> ""
        }
        val parts = listOf(label, langName, kind).filter { it.isNotBlank() }.distinct()
        return parts.joinToString(" · ").ifBlank { "未命名字幕" }
    }

    /** 列表排序：中文最前、英语其次。几十条轨时不用翻 */
    fun order(f: Format): Int = when {
        isChinese(f) -> 0
        f.language.orEmpty().lowercase().startsWith("en") -> 1
        else -> 2
    }

    /** 用户主动关掉字幕，切集、换片后也保持关 */
    const val KEY_OFF = "off"
}

/** 字幕选择的落盘。按「片」存（站点 + 片名），不按集，电视和手机共用一份 */
object SubPrefs {
    private const val FILE = "tvbox_player"

    data class Pick(val key: String?, val soft: String?, val pos: Int)

    private fun k(siteKey: String, nameBase: String, progBase: String, title: String): String =
        "text|$siteKey|" + nameBase.ifBlank { progBase }.ifBlank { title }

    fun load(
        ctx: Context, siteKey: String, nameBase: String, progBase: String, title: String,
    ): Pick {
        val k = k(siteKey, nameBase, progBase, title)
        val sp = ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE)
        return Pick(sp.getString("$k|key", null), sp.getString("$k|soft", null), sp.getInt("$k|pos", -1))
    }

    fun save(
        ctx: Context, siteKey: String, nameBase: String, progBase: String, title: String,
        key: String?, soft: String?, pos: Int,
    ) {
        val k = k(siteKey, nameBase, progBase, title)
        ctx.getSharedPreferences(FILE, Context.MODE_PRIVATE).edit()
            .putString("$k|key", key)
            .putString("$k|soft", soft)
            .putInt("$k|pos", pos)
            .apply()
    }
}
