package com.example.ecgmonitor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View

/**
 * Red-on-black ECG sweep display.
 *  - 128 virtual columns swept left to right in 2 s
 *  - red trace, bright red sweep cursor line; the two columns ahead of the
 *    cursor are kept blank so old trace is erased as the line moves
 *  - adaptive vertical scale: per-sweep min/max centring with 20% headroom,
 *    immediate expansion on overflow
 *  - no heart-rate logic here: HR and alarm come from the STM32
 */
class EcgView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : View(context, attrs) {

    private companion object {
        const val COLS = 128
        const val ROWS = 54
        const val SWEEP_MS = 2000L
        const val ADC_FULL_SCALE = 4095
        const val WAVE_INIT_CENTER = 2048
        const val WAVE_INIT_SPAN = 992
        const val WAVE_MIN_SPAN = 160
    }

    private val lock = Any()
    private val density = resources.displayMetrics.density

    private val tracePaint = Paint().apply {
        color = Color.parseColor("#FF3B30")
        style = Paint.Style.FILL
    }
    private val cursorPaint = Paint().apply {
        color = Color.parseColor("#FF1744")
        strokeWidth = 2.5f * density
        style = Paint.Style.STROKE
        isAntiAlias = true
    }
    private val leadPaint = Paint().apply {
        color = Color.parseColor("#FFB300")
        textSize = 18f * density
        typeface = Typeface.MONOSPACE
        isAntiAlias = true
        textAlign = Paint.Align.CENTER
    }

    // Sweep display state
    private val colMin = IntArray(COLS) { -1 }
    private val colMax = IntArray(COLS) { -1 }
    private var cursorX = 0
    private var sweepStartMs = 0L
    private var curMin = 0
    private var curMax = 0
    private var curHas = false
    private var prevRow = -1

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
                colMin[i] = -1
                colMax[i] = -1
            }
            cursorX = 0
            sweepStartMs = 0L
            curHas = false
            prevRow = -1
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

            if (sweepStartMs == 0L) {
                sweepStartMs = nowMs
            }

            // Close any finished sweep before mapping this sample with the new scale.
            var target = (((nowMs - sweepStartMs) * COLS) / SWEEP_MS).toInt()
            if (target >= COLS) {
                while (cursorX < COLS) {
                    commitColumn(cursorX)
                    cursorX++
                    curHas = false
                }
                finishSweep()
                sweepStartMs = nowMs
                cursorX = 0
                prevRow = -1
                curHas = false
                target = 0
            }

            // Adaptive scale: grow at once so this sample never clips.
            if (signalOk) {
                if (value < sweepMin) sweepMin = value
                if (value > sweepMax) sweepMax = value
                if (sweepCount < 0xFFFF) sweepCount++
                if (value < waveMin || value > waveMax) {
                    val span = waveMax - waveMin
                    if (value < waveMin) waveMin = maxOf(0, value - span / 8)
                    if (value > waveMax) waveMax = minOf(ADC_FULL_SCALE, value + span / 8)
                }
            }

            val row = rowFor(value)

            // Advance the sweep cursor to the current time.
            while (cursorX < target) {
                commitColumn(cursorX)
                clearColumn(cursorX + 1)
                clearColumn(cursorX + 2)
                cursorX++
                curHas = false
            }

            // Accumulate this sample into the current column (min..max envelope).
            if (!curHas) {
                if (cursorX == 0 || prevRow < 0) {
                    curMin = row
                    curMax = row
                } else {
                    curMin = minOf(prevRow, row)
                    curMax = maxOf(prevRow, row)
                }
                curHas = true
            } else {
                if (row < curMin) curMin = row
                if (row > curMax) curMax = row
            }
            prevRow = row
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

    private fun commitColumn(x: Int) {
        if (x !in 0 until COLS) return
        if (curHas) {
            colMin[x] = curMin
            colMax[x] = curMax
        } else {
            colMin[x] = -1
            colMax[x] = -1
        }
    }

    private fun clearColumn(x: Int) {
        if (x !in 0 until COLS) return
        colMin[x] = -1
        colMax[x] = -1
    }

    private fun finishSweep() {
        if (sweepCount > 0) {
            var span = sweepMax - sweepMin
            if (span < WAVE_MIN_SPAN) span = WAVE_MIN_SPAN
            val center = (sweepMax + sweepMin) / 2
            val half = span * 6 / 10
            waveMin = maxOf(0, center - half)
            waveMax = minOf(ADC_FULL_SCALE, center + half)
        }
        sweepMin = ADC_FULL_SCALE
        sweepMax = 0
        sweepCount = 0
    }

    private fun rowFor(value: Int): Int {
        val range = (waveMax - waveMin).coerceAtLeast(1)
        if (value <= waveMin) return ROWS - 1
        if (value >= waveMax) return 0
        val span = (value - waveMin) * (ROWS - 1)
        return ROWS - 1 - (span + range / 2) / range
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
            for (x in 0 until COLS) {
                val mn = colMin[x]
                val mx = colMax[x]
                if (mn < 0 || mx < 0) continue
                // mn is the smallest row (top), mx the largest row (bottom).
                val left = x * colW
                val top = mn * rowH
                val bottom = (mx + 1) * rowH
                canvas.drawRect(left, top, left + colW, bottom, tracePaint)
            }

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
