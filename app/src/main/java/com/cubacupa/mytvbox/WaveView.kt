package com.cubacupa.mytvbox

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View
import kotlin.math.ceil
import kotlin.math.max
import kotlin.random.Random

/**
 * 液晶屏点阵动效：40×14 小方块。
 *
 * 两种模式：
 *   marquee（默认）：把台名用点阵字体画到离屏画布，按网格采样成亮/暗格，从右向左滚动。
 *   sparks：随机点亮、渐暗的老式 LED 点阵屏。
 *
 * 只有播放中才动；停了留一屏暗格。每帧只重画这一小块。
 */
class WaveView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    companion object {
        private const val COLS = 40
        private const val ROWS = 14
        private const val SS = 4              // 采样超倍率：先画大图再缩成点阵，字形更清楚
        private const val SCROLL_STEP = 0.16f
        private const val INK = -14142436     // #28341C 深墨绿，在浅绿屏纸上对比明显
        private const val DECAY = 0.88f
        private const val TEXT_FILL = 0.86f   // 台名点亮格填满一些：笔画只有一格宽，留缝会断
        private const val SPARK_FILL = 0.72f  // 随机点阵留大缝才像老 LED
    }

    private val paint = Paint().also {
        it.isAntiAlias = false
        it.color = INK
    }
    private val textPaint = Paint().apply {
        color = Color.WHITE
        isAntiAlias = false        // 点阵字体必须关抗锯齿，否则格子里出灰边
        isSubpixelText = false     // 否则字形落在半像素上，采样时整行错位
        isLinearText = false
    }

    /** true=台名跑马灯，false=随机点阵 */
    var marquee = true

    /** 台名；变化时重建点阵 */
    var text = ""
        set(v) {
            if (field == v) return
            field = v
            rebuildText()
        }

    private var textBits: BooleanArray? = null
    private var textCols = 0
    private var scrollX = 0f
    private val cells = FloatArray(COLS * ROWS)

    private val runnable = object : Runnable {
        override fun run() {
            if (live) {
                if (marquee) scrollX += SCROLL_STEP
                else stepSparks()
                invalidate()
            }
            postOnAnimation(this)
        }
    }

    /** 由 RadioActivity 按「真的在出声」置位；停播时留一屏暗格 */
    var live = false
        set(v) {
            if (field == v) return   // renderLcd 会反复赋同一个值，不能打断正在滚的跑马灯
            field = v
            if (v) {
                scrollX = 0f
                removeCallbacks(runnable)
                postOnAnimation(runnable)
            } else {
                removeCallbacks(runnable)
                for (i in cells.indices) cells[i] = 0f
                invalidate()
            }
        }

    /** 把台名画到离屏画布，逐格采样 alpha 生成点阵 */
    private fun rebuildText() {
        val s = text.trim()
        if (s.isEmpty()) {
            textBits = null
            textCols = 0
            return
        }
        // 中英文各用一套点阵字体；字体读不出来就退回系统字体，字号取原来那档
        val face = PixelFont.forText(context, s)
        val pxPerCell = face?.let { SS * it.cellsPerPx } ?: SS
        textPaint.typeface = face?.typeface ?: Typeface.DEFAULT
        textPaint.textSize = (face?.let { it.pxPerEm * pxPerCell } ?: ((ROWS - 2) * SS)).toFloat()

        // 离屏画布 1:1 像素，格子宽 SS：列数按 SS 算，跟字体一个设计像素占几格无关
        // （英文 1 个设计像素横跨 2 格，按 pxPerCell 算会把画布建窄一半，字被裁掉）
        val widthPx = textPaint.measureText(s)
        textCols = ceil(widthPx / SS).toInt() + 3   // 前后各留一格空距

        // 基线对到整格：ink 顶端落在格线上，采样才是 1 格 = 1 个设计像素
        val bounds = Rect()
        textPaint.getTextBounds(s, 0, s.length, bounds)
        val inkRows = ceil(bounds.height() / SS.toFloat()).toInt()
        val topCell = ((ROWS - inkRows) / 2).coerceAtLeast(0)
        val baseline = (topCell * SS - bounds.top).toFloat()

        val bmp = Bitmap.createBitmap(textCols * SS, ROWS * SS, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.TRANSPARENT)
        c.drawText(s, SS.toFloat(), baseline, textPaint)

        val bits = BooleanArray(textCols * ROWS)
        for (row in 0 until ROWS) {
            for (col in 0 until textCols) {
                // 取格内平均 alpha 而非最大值：笔画边缘的淡像素不算亮点，字不糊成一团
                var sum = 0
                for (dy in 0 until SS) {
                    val y = row * SS + dy
                    for (dx in 0 until SS) {
                        sum += Color.alpha(bmp.getPixel(col * SS + dx, y))
                    }
                }
                bits[row * textCols + col] = sum > 127 * SS * SS
            }
        }
        textBits = bits
        scrollX = 0f
        bmp.recycle()
    }

    /** 随机点阵模式：已有亮点渐暗，再随机点亮几格（偶尔连带邻格成簇） */
    private fun stepSparks() {
        for (i in cells.indices) {
            if (cells[i] > 0f) cells[i] *= DECAY
        }
        repeat(3 + Random.nextInt(4)) {
            val i = Random.nextInt(cells.size)
            cells[i] = 0.55f + Random.nextFloat() * 0.45f
            if (Random.nextInt(100) < 30) {
                val row = i / COLS
                val col = i % COLS
                val j = when (Random.nextInt(2)) {
                    0 -> if (col + 1 < COLS) i + 1 else i
                    else -> if (row + 1 < ROWS) i + COLS else i
                }
                cells[j] = max(cells[j], 0.35f + Random.nextFloat() * 0.4f)
            }
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val cw = w / COLS
        val ch = h / ROWS
        paint.color = INK

        if (!live) {
            val size = minOf(cw, ch) * SPARK_FILL
            val ox = (cw - size) * 0.5f
            val oy = (ch - size) * 0.5f
            paint.alpha = 34
            for (row in 0 until ROWS) {
                val y = row * ch + oy
                for (col in 0 until COLS) {
                    val x = col * cw + ox
                    canvas.drawRect(x, y, x + size, y + size, paint)
                }
            }
            paint.alpha = 255
            return
        }

        if (marquee) drawMarquee(canvas, cw, ch) else drawSparks(canvas, cw, ch)
        paint.alpha = 255
    }

    private fun drawMarquee(c: Canvas, cw: Float, ch: Float) {
        val bits = textBits
        if (bits == null) {
            drawSparks(c, cw, ch)
            return
        }
        val size = minOf(cw, ch) * TEXT_FILL
        val ox = (cw - size) * 0.5f
        val oy = (ch - size) * 0.5f
        paint.alpha = 232
        if (textCols <= COLS) {
            val off = (COLS - textCols) / 2
            for (col in 0 until textCols) {
                for (row in 0 until ROWS) {
                    if (bits[row * textCols + col]) {
                        val x = (off + col) * cw + ox
                        val y = row * ch + oy
                        c.drawRect(x, y, x + size, y + size, paint)
                    }
                }
            }
        } else {
            // 按「文字宽度 + 一小段留白」取模，永不重置——留白只够断句，字接着跑
            val period = textCols + 6
            val offset = (scrollX.toInt() % period + period) % period
            for (col in 0 until COLS) {
                val sx = offset + col
                if (sx in 0 until textCols) {
                    for (row in 0 until ROWS) {
                        if (bits[row * textCols + sx]) {
                            val x = col * cw + ox
                            val y = row * ch + oy
                            c.drawRect(x, y, x + size, y + size, paint)
                        }
                    }
                }
            }
        }
    }

    private fun drawSparks(c: Canvas, cw: Float, ch: Float) {
        val size = minOf(cw, ch) * SPARK_FILL
        val ox = (cw - size) * 0.5f
        val oy = (ch - size) * 0.5f
        for (row in 0 until ROWS) {
            val y = row * ch + oy
            for (col in 0 until COLS) {
                val b = cells[row * COLS + col]
                paint.alpha = if (b <= 0.01f) 34 else (40 + b * 205).toInt()
                val x = col * cw + ox
                c.drawRect(x, y, x + size, y + size, paint)
            }
        }
    }
}
