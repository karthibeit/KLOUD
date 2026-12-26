package com.lagradost.cloudstream3.ui.player

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.util.AttributeSet
import android.view.View

/**
 * Kloud: very thin always-visible progress line at the absolute
 * bottom edge, so movie progress is visible when controls are
 * hidden. Non-interactive decoration only. Red segments mark
 * flagged-scene ranges (color only, kid-safe).
 */
class KloudThinProgressBar @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null,
) : View(context, attrs) {

    private var progressFraction: Float = 0f
    private var sceneMarkers: List<Pair<Long, Long>> = emptyList()
    private var sceneMarkerDurationMs: Long = 0L

    private val trackPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#40FFFFFF")
        style = Paint.Style.FILL
    }
    private val progressPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#6D7CFF")
        style = Paint.Style.FILL
    }
    private val markerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF5252")
        style = Paint.Style.FILL
    }
    private var songMarkers: List<Pair<Long, Long>> = emptyList()
    private val songMarkerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#B388FF")
        style = Paint.Style.FILL
    }

    fun setSongMarkers(ranges: List<Pair<Long, Long>>, durationMs: Long?) {
        val newDuration = durationMs ?: 0L
        if (ranges == songMarkers &&
            newDuration == sceneMarkerDurationMs
        ) {
            return
        }
        songMarkers = ranges
        if (newDuration > 0L) sceneMarkerDurationMs = newDuration
        invalidate()
    }

    fun setProgress(fraction: Float) {
        val f = fraction.coerceIn(0f, 1f)
        if (f == progressFraction) return
        progressFraction = f
        invalidate()
    }

    fun setSceneMarkers(
        ranges: List<Pair<Long, Long>>,
        durationMs: Long?,
    ) {
        val newDuration = durationMs ?: 0L
        if (ranges == sceneMarkers &&
            newDuration == sceneMarkerDurationMs
        ) {
            return
        }
        sceneMarkers = ranges
        sceneMarkerDurationMs = newDuration
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        canvas.drawRect(0f, 0f, w, h, trackPaint)
        if (progressFraction > 0f) {
            canvas.drawRect(0f, 0f, w * progressFraction, h, progressPaint)
        }
        val duration = sceneMarkerDurationMs
        if ((sceneMarkers.isEmpty() && songMarkers.isEmpty()) ||
            duration <= 0L
        ) {
            return
        }
        val allMarkers = songMarkers.map { it to songMarkerPaint } +
            sceneMarkers.map { it to markerPaint }
        for ((range, paint) in allMarkers) {
            val (startMs, endMs) = range
            val startFrac = (startMs.toFloat() / duration)
                .coerceIn(0f, 1f)
            val endFrac = (endMs.toFloat() / duration)
                .coerceIn(0f, 1f)
            if (endFrac <= startFrac) continue
            canvas.drawRect(
                w * startFrac,
                0f,
                maxOf(w * endFrac, w * startFrac + 3f),
                h,
                paint,
            )
        }
    }
}
