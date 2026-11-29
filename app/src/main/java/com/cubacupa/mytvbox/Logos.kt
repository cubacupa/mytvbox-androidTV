package com.cubacupa.mytvbox

/**
 * 缩写方块规则：源里没有 logo、或图挂了，就用名称缩写 + 稳定底色顶上。
 * 同名永远同色（散列，不是随机），直播和电台共用同一份配色。
 */
object Logos {

    /**
     * 整圈色相都取，红橙粉也留着——方块里只有白字缩写，没有真台标压在上面，
     * 不用担心红底吞掉 CCTV 那种红色台标。每个色都和白色字保持 4.5:1 以上的对比度。
     */
    private val PALETTE = intArrayOf(
        0xFF2F6FD0.toInt(), // 蓝
        0xFF4A6FA5.toInt(), // 石板蓝
        0xFF12A38F.toInt(), // 青
        0xFF7A4CD9.toInt(), // 紫
        0xFF3B9A4E.toInt(), // 深绿
        0xFF1B4F9C.toInt(), // 深蓝
        0xFF00838F.toInt(), // 深青
        0xFF5E35B1.toInt(), // 深紫
        0xFFC0392B.toInt(), // 砖红
        0xFFC25A16.toInt(), // 橙棕
        0xFFB03A6E.toInt(), // 玫红
        0xFF9A6A10.toInt(), // 暗金
    )

    /** 同名永远同色（散列，不是随机） */
    fun color(name: String): Int {
        var h = 0
        for (c in name) h = (h * 31 + c.code) % 9973
        return PALETTE[h % PALETTE.size]
    }

    private val CCTV = Regex("^CCTV\\s*[-－—]?\\s*(\\d{1,2})\\s*(\\+)?", RegexOption.IGNORE_CASE)
    private val CETV = Regex("^CETV\\s*[-－—]?\\s*(\\d)", RegexOption.IGNORE_CASE)

    /**
     * 方块里显示的文字缩写，最多 3 个字符：
     * CCTV-1 → C01（CCTV-5+ → C5+），CETV-3 → CE3，
     * 汉字台名取前两个汉字（湖南卫视 → 湖南），英文台名取前三个字母（CGTN → CGT）。
     */
    fun text(name: String): String {
        val n = name.trim()
        if (n.isEmpty()) return "·"

        CCTV.find(n)?.let { m ->
            val num = m.groupValues[1]
            // 带 + 的（CCTV-5+）留出位置，不做两位补零
            return if (m.groupValues[2].isNotEmpty()) "C$num+" else "C" + num.padStart(2, '0')
        }
        CETV.find(n)?.let { m -> return "CE" + m.groupValues[1] }

        val cjk = n.takeWhile { it.code in 0x4E00..0x9FFF }.take(2)
        if (cjk.isNotEmpty()) return cjk

        val ascii = n.filter { it.code < 128 && it.isLetterOrDigit() }.uppercase()
        return if (ascii.isEmpty()) n.take(1) else ascii.take(3)
    }
}
