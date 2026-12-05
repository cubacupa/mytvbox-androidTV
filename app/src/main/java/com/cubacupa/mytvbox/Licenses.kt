package com.cubacupa.mytvbox

import android.content.Context

/** 随 APK 打包的第三方许可全文，取自 assets/third_party_notices.txt。 */
object Licenses {

    private const val ASSET = "third_party_notices.txt"

    fun text(ctx: Context): String = runCatching {
        ctx.assets.open(ASSET).bufferedReader().use { it.readText() }
    }.getOrNull().orEmpty().ifBlank { "许可文件缺失" }

    /**
     * 界面上直接显示用的版本：去掉 Markdown 标记。
     * 只处理标题、加粗、链接、代码块围栏，许可正文里的 `*` 等原样保留。
     */
    fun plain(ctx: Context): String = text(ctx).lineSequence().joinToString("\n") { raw ->
        raw
            .replace(Regex("^```[a-zA-Z]*\\s*$"), "")
            .replace(Regex("^#{1,6}\\s*"), "")
            .replace(Regex("\\*\\*(.+?)\\*\\*"), "$1")
            .replace(Regex("`([^`]*)`"), "$1")
            .replace(Regex("\\[([^\\]]+)]\\([^)]*\\)"), "$1")
            .trimEnd()
    }.replace(Regex("\n{3,}"), "\n\n")
}
