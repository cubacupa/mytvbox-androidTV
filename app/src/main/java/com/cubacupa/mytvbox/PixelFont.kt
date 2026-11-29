package com.cubacupa.mytvbox

import android.content.Context
import android.graphics.Typeface

/**
 * 点阵字体：只给电台页左下那块跑马灯点阵屏用。
 *
 * - 中文走「方舟像素 12px」（SIL OFL，已裁到 GB2312 + Big5 常用字，1.6MB）。
 *   文泉驿点阵宋体是 PCF / EBDT 位图字体，Android 的字体栈只认矢量轮廓，塞进去不出字，
 *   所以同等效果的替代品是这种「按 12px 网格画成矢量」的像素字体。
 * - 纯英文台名（BBC RADIO 4 这类）换 Silkscreen，更像电子表的字符段。
 *
 * 要点是字体必须按「设计像素 = 整数个屏幕像素」来排，字形才是硬边方格。两个字体各自的
 * 设计栅格不同，得分别换算：
 *   方舟像素 12px：em = 1200 单位 = 12 设计像素 → 一个设计像素顶 1 格
 *   Silkscreen：em = 1000 单位 = 8 设计像素，大写只有 5 像素高
 * 所以英文若也 1 格/像素，在 14 行高的屏上只占 5 行，太矮；改 2 格/像素，10 行高和中文的
 * 11 行基本齐平，笔画也随之变粗，远看更像同一块屏。
 */
object PixelFont {

    /** 一套点阵字体：字形 + 换算参数。pxPerEm=1em 有几个设计像素；cellsPerPx=一个设计像素占几格 */
    class Face(val typeface: Typeface, val pxPerEm: Int, val cellsPerPx: Int)

    private var cjkFace: Typeface? = null
    private var latinFace: Typeface? = null

    private fun cjk(ctx: Context): Typeface =
        cjkFace ?: Typeface.createFromAsset(ctx.applicationContext.assets, "fonts/ark-pixel-12.ttf")
            .also { cjkFace = it }

    private fun latin(ctx: Context): Typeface =
        latinFace ?: Typeface.createFromAsset(ctx.applicationContext.assets, "fonts/silkscreen.ttf")
            .also { latinFace = it }

    /**
     * 按台名挑字体。字体文件读不出来返回 null，调用方退回系统字体，
     * 不能因为一块点阵屏把整个电台页带崩。
     */
    fun forText(ctx: Context, text: String): Face? = runCatching {
        val ascii = text.isNotBlank() && text.all { it.code < 128 }
        if (ascii) Face(latin(ctx), 8, 2) else Face(cjk(ctx), 12, 1)
    }.getOrNull()
}
