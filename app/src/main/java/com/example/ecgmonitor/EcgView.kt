package com.example.ecgmonitor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View

/**
 * Red-on-black ECG sweep display.
 *  - 128 virtual columns swept left to right in ~2 s, 2 samples per column
 *  - anti-aliased, thin continuous polyline (smooth, not blocky pixels)
 *  - top/bottom margins plus 40% headroom in the adaptive scale, so the
 *    trace never touches or clips the window edge
 *  - red trace, bright red sweep cursor line; the two columns ahead of the
 *    cursor are kept blank so old trace is erased as the line moves
 *  - no heart-rate logic here: HR and alarm come from the STM32
 */
class EcgView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private companion object {
        const val COLS = 128
        const val ROWS = 54
        const val SAMPLES_PER_COLUMN = 2
        const val ADC_FULL_SCALE = 4095
        const val WAVE_INIT_CENTER = 2048
        const val WAVE_INIT_SPAN = 992
        const val WAVE_MIN_SPAN = 160
        // Vertical margins in "row" units so the trace never reaches the edge.
        const val ROW_TOP = 3
        const val ROW_BOTTOM = ROWS - 4
    }

    private val lock = Any()
    private val density = resources.displayMetrics.density

    private val tracePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF3B30")
        style = Paint.Style.STROKE
        strokeWidth = 1.25f * density
        strokeJoin = Paint.Join.ROUND
        strokeCap = Paint.Cap.ROUND
    }
    private val cursorPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF1744")
        strokeWidth = 1.2f * density
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
    }
    private val leadPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FFB300")
        textSize = 18f * density
        typeface = Typeface.MONOSPACE
        textAlign = Paint.Align.CENTER
    }
    private val tracePath = Path()

    // Sweep display state: two raw ADC samples per column, -1 = empty column.
    private val colA = IntArray(COLS) { -1 }
    private val colB = IntArray(COLS) { -1 }
    private var cursorX = 0
    private var colSamples = 0
    private var curA = 0
    private var curB = 0

    // Adaptive vertical scale
    private var waveMin = WAVE_INIT_CENTER - WAVE_INIT_SPAN / 2
    private var waveMax = WAVE_INIT_CENTER + WAVE_INIT_SPAN / 2
    private var sweepMin = ADC_FULL_SCALE
    private var sweepMax = 0
    private var sweepCount = 0

    private var leadOff = false
    private var lastInvalidateMs = 0L

    fun reset() {
        synchronized(lock) {
            for (i in 0 until COLS) {
                colA[i] = -1
                colB[i] = -1
            }
            cursorX = 0
            colSamples = 0
            curA = 0
            curB = 0
            waveMin = WAVE_INIT_CENTER - WAVE_INIT_SPAN / 2
            waveMax = WAVE_INIT_CENTER + WAVE_INIT_SPAN / 2
            sweepMin = ADC_FULL_SCALE
            sweepMax = 0
            sweepCount = 0
            leadOff = false
        }
        postInvalidateOnAnimation()
    }

    /** Called from the Bluetooth reader thread for every parsed ADC value. */
    fun addSample(value: Int, nowMs: Long) {
        synchronized(lock) {
            leadOff = false
            val signalOk = value > 16 && value < ADC_FULL_SCALE - 16

            // Adaptive scale: grow at once so the trace is never clipped.
            if (signalOk) {
                if (value < sweepMin) sweepMin = value
                if (value > sweepMax) sweepMax = value
                if (sweepCount < 0xFFFF) sweepCount++
                if (value < waveMin || value > waveMax) {
                    val span = waveMax - waveMin
                    if (value < waveMin) waveMin = maxOf(0, value - span / 4)
                    if (value > waveMax) waveMax = minOf(ADC_FULL_SCALE, value + span / 4)
                }
            }

            // Collect two samples for the current column.
            if (colSamples == 0) {
                curA = value
                curB = value
            } else {
                curB = value
            }
            colSamples++

            // Column is full: commit it, blank the two columns ahead of the
            // cursor (erase bar), then move the cursor one column right.
            if (colSamples >= SAMPLES_PER_COLUMN) {
                commitColumn(cursorX, curA, curB)
                clearColumn(cursorX + 1)
                clearColumn(cursorX + 2)
                cursorX++
                if (cursorX >= COLS) {
                    cursorX = 0
                    finishSweep()
                }
                colSamples = 0
            }
        }
        postInvalidateThrottled(nowMs)
    }

    /** Called when the firmware reports a detached lead ('!'). */
    fun setLeadOff(nowMs: Long) {
        synchronized(lock) {
            leadOff = true
        }
        postInvalidateThrottled(nowMs)
    }

    private fun commitColumn(x: Int, a: Int, b: Int) {
        if (x !in 0 until COLS) return
        colA[x] = a
        colB[x] = b
    }

    private fun clearColumn(x: Int) {
        if (x !in 0 until COLS) return
        colA[x] = -1
        colB[x] = -1
    }

    private fun finishSweep() {
        if (sweepCount > 0) {
            var span = sweepMax - sweepMin
            if (span < WAVE_MIN_SPAN) span = WAVE_MIN_SPAN
            val center = (sweepMax + sweepMin) / 2
            val half = span * 7 / 10          // 40% headroom on each side
            waveMin = maxOf(0, center - half)
            waveMax = minOf(ADC_FULL_SCALE, center + half)
        }
        sweepMin = ADC_FULL_SCALE
        sweepMax = 0
        sweepCount = 0
    }

    /** Maps a raw ADC value to a Y coordinate inside the padded drawing area. */
    private fun yFor(value: Int, rowH: Float): Float {
        val range = (waveMax - waveMin).coerceAtLeast(1)
        val v = value.coerceIn(waveMin, waveMax)
        val frac = (v - waveMin).toFloat() / range          // 0 = bottom, 1 = top
        val row = ROW_BOTTOM - frac * (ROW_BOTTOM - ROW_TOP)
        return (row + 0.5f) * rowH
    }

    private fun postInvalidateThrottled(nowMs: Long) {
        if (nowMs - lastInvalidateMs >= 33L) {
            lastInvalidateMs = nowMs
            postInvalidateOnAnimation()
        }
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawColor(Color.BLACK)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        val colW = w / COLS
        val rowH = h / ROWS

        synchronized(lock) {
            tracePath.reset()
            var penDown = false
            for (x in 0 until COLS) {
                val a = colA[x]
                if (a < 0) {
                    penDown = false
                    continue
                }
                val b = colB[x]
                val x0 = (x + 0.25f) * colW
                val x1 = (x + 0.75f) * colW
                val y0 = yFor(a, rowH)
                val y1 = if (b >= 0) yFor(b, rowH) else y0
                if (penDown) {
                    tracePath.lineTo(x0, y0)
                } else {
                    tracePath.moveTo(x0, y0)
                    penDown = true
                }
                tracePath.lineTo(x1, y1)
            }
            canvas.drawPath(tracePath, tracePaint)

            // Red sweep cursor line at the leading edge of the erase gap.
            val cx = (cursorX + 1) * colW
            if (cx in 0f..w) {
                canvas.drawLine(cx, 0f, cx, h, cursorPaint)
            }

            if (leadOff) {
                canvas.drawText("LEAD OFF", w / 2f, h / 2f, leadPaint)
            }
        }
    }
}
