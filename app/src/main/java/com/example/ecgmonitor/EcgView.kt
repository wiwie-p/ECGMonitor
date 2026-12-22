package com.example.ecgmonitor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.util.AttributeSet
import android.view.View

/**
 * Real-time ECG trace, modelled on the firmware's OLED layout:
 *  - top line: HR:xxx  ADC:xxxx  OK / LEAD OFF
 *  - waveform: 128 virtual columns swept left to right in 2 s, with a
 *    2-column erase cursor moving ahead of the trace
 *  - adaptive vertical scale: per-sweep min/max centring with 20% headroom
 *  - the same adaptive-threshold R-peak detector as the firmware computes BPM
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
        const val HR_REFRACTORY_MS = 250L
        const val HR_PEAK_MAX_MS = 250L
        const val HR_TIMEOUT_MS = 2000L
        const val HR_RAIL_MARGIN = 16
        const val HR_MIN_THRESHOLD = 24L
    }

    private val lock = Any()
    private val density = resources.displayMetrics.density

    private val wavePaint = Paint().apply {
        color = Color.rgb(0, 255, 102)
        style = Paint.Style.FILL
    }
    private val textPaint = Paint().apply {
        color = Color.rgb(0, 255, 102)
        textSize = 15f * density
        typeface = Typeface.MONOSPACE
        isAntiAlias = true
    }
    private val warnPaint = Paint().apply {
        color = Color.rgb(255, 170, 0)
        textSize = 15f * density
        typeface = Typeface.MONOSPACE
        isAntiAlias = true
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

    // Heart-rate detector
    private var baseline = 0L
    private var peakAmp = 0L
    private var beatAbs = 0L
    private var lastBeatMs = 0L
    private var beatTimeMs = 0L
    private var peakStartMs = 0L
    private val rrBuf = LongArray(4)
    private var rrCount = 0
    private var rrIndex = 0
    private var inPeak = false
    private var hrStarted = false
    private var hasLastBeat = false
    private var bpm = 0
    private var hrValid = false

    // Latest status
    private var leadOff = false
    private var lastAdc = 0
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
            resetHeartRate()
            leadOff = false
            lastAdc = 0
        }
        postInvalidateOnAnimation()
    }

    /** Called from the Bluetooth reader thread for every parsed ADC value. */
    fun addSample(value: Int, nowMs: Long) {
        synchronized(lock) {
            leadOff = false
            lastAdc = value
            val signalOk = value > HR_RAIL_MARGIN && value < ADC_FULL_SCALE - HR_RAIL_MARGIN
            updateHeartRate(value, nowMs, signalOk)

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
    fun addLeadOff(nowMs: Long) {
        synchronized(lock) {
            leadOff = true
            resetHeartRate()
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

    private fun resetHeartRate() {
        baseline = 0L
        peakAmp = 0L
        beatAbs = 0L
        lastBeatMs = 0L
        beatTimeMs = 0L
        peakStartMs = 0L
        rrCount = 0
        rrIndex = 0
        inPeak = false
        hrStarted = false
        hasLastBeat = false
        bpm = 0
        hrValid = false
    }

    private fun updateHeartRate(sample: Int, nowMs: Long, signalOk: Boolean) {
        if (!signalOk) {
            resetHeartRate()
            return
        }
        if (!hrStarted) {
            hrStarted = true
            baseline = sample.toLong()
            peakAmp = 0
            lastBeatMs = nowMs
            return
        }

        baseline += (sample.toLong() - baseline) shr 6
        val dev = sample.toLong() - baseline
        val absDev = if (dev < 0) -dev else dev

        if (absDev > peakAmp) {
            peakAmp = absDev
        } else {
            peakAmp -= peakAmp shr 8
        }
        var threshold = peakAmp / 2
        if (threshold < HR_MIN_THRESHOLD) threshold = HR_MIN_THRESHOLD

        if (!inPeak) {
            if (absDev > threshold && (nowMs - lastBeatMs) >= HR_REFRACTORY_MS) {
                inPeak = true
                beatAbs = absDev
                beatTimeMs = nowMs
                peakStartMs = nowMs
            }
        } else {
            if (absDev > beatAbs) {
                beatAbs = absDev
                beatTimeMs = nowMs
            }
            if (absDev <= threshold / 2 || (nowMs - peakStartMs) >= HR_PEAK_MAX_MS) {
                inPeak = false
                if (hasLastBeat) {
                    val rr = beatTimeMs - lastBeatMs
                    if (rr >= HR_REFRACTORY_MS && rr <= HR_TIMEOUT_MS) {
                        rrBuf[rrIndex] = rr
                        rrIndex = (rrIndex + 1) % rrBuf.size
                        if (rrCount < rrBuf.size) rrCount++
                        var sum = 0L
                        for (i in 0 until rrCount) sum += rrBuf[i]
                        if (sum > 0L) {
                            bpm = ((60000L * rrCount + sum / 2) / sum).toInt()
                            hrValid = bpm in 1..240
                        }
                    }
                }
                lastBeatMs = beatTimeMs
                hasLastBeat = true
            }
        }

        if (nowMs - lastBeatMs > HR_TIMEOUT_MS) {
            hrValid = false
            hasLastBeat = false
            rrCount = 0
            rrIndex = 0
            lastBeatMs = nowMs
        }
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

        val statusH = 34f * density
        val waveTop = statusH
        val waveH = h - waveTop
        val colW = w / COLS
        val rowH = waveH / ROWS

        val hrText: String
        val adc: Int
        val isLeadOff: Boolean

        synchronized(lock) {
            hrText = if (hrValid && bpm > 0) bpm.toString().padStart(3, '0') else "---"
            adc = lastAdc
            isLeadOff = leadOff

            for (x in 0 until COLS) {
                val mn = colMin[x]
                val mx = colMax[x]
                if (mn < 0 || mx < 0) continue
                val left = x * colW
                val top = waveTop + mx * rowH
                val bottom = waveTop + (mn + 1) * rowH
                canvas.drawRect(left, top, left + colW, bottom, wavePaint)
            }
        }

        val status = "HR:$hrText  ADC:$adc  " + if (isLeadOff) "LEAD OFF" else "OK"
        canvas.drawText(status, 8f * density, statusH * 0.72f, if (isLeadOff) warnPaint else textPaint)
    }
}
