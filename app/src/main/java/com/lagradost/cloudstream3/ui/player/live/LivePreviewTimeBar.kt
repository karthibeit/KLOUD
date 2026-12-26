package com.lagradost.cloudstream3.ui.player.live

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import androidx.annotation.OptIn
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.ui.PlayerControlView
import androidx.media3.ui.PlayerView
import androidx.media3.ui.R
import com.github.rubensousa.previewseekbar.media3.PreviewTimeBar
import java.lang.ref.WeakReference


@OptIn(UnstableApi::class)
class LivePreviewTimeBar(val ctx: Context, attrs: AttributeSet) : PreviewTimeBar(ctx, attrs) {

    private var _currentPlayerView: WeakReference<PlayerView>? = null
    val currentPlayer: Player? get() = _currentPlayerView?.get()?.player

    // Kloud: flagged-scene ranges drawn as red segments on the
    // seek bar track. Color only — no text or descriptions, so
    // nothing kid-readable. Drawn after the bar/buffering but
    // the scrubber thumb is re-drawn by the parent on the next
    // frame pass over the same track; segments never intercept
    // touch or D-pad scrubbing (pure onDraw decoration).
    private var sceneMarkers: List<Pair<Long, Long>> = emptyList()
    private var sceneMarkerDurationMs: Long = 0L
    private val sceneMarkerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FF5252")
        style = Paint.Style.FILL
    }
    // Kloud song ranges: purple, distinct from red scenes.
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

    /** Set flagged-scene ranges (startMs to endMs) + duration. */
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
        val duration = sceneMarkerDurationMs
        if ((sceneMarkers.isEmpty() && songMarkers.isEmpty()) ||
            duration <= 0L
        ) {
            return
        }
        val trackLeft = paddingLeft.toFloat()
        val trackRight = (width - paddingRight).toFloat()
        val trackWidth = trackRight - trackLeft
        if (trackWidth <= 0f) return
        // Taller than the 2dp bar so segments read at TV distance,
        // centered on the track.
        val markerHeight = 6f * resources.displayMetrics.density
        val centerY = height / 2f
        val rect = RectF()
        // Songs first (purple), scenes (red) draw over them.
        val allMarkers = songMarkers.map { it to songMarkerPaint } +
            sceneMarkers.map { it to sceneMarkerPaint }
        for ((range, paint) in allMarkers) {
            val (startMs, endMs) = range
            val startFrac = (startMs.toFloat() / duration)
                .coerceIn(0f, 1f)
            val endFrac = (endMs.toFloat() / duration)
                .coerceIn(0f, 1f)
            if (endFrac <= startFrac) continue
            rect.set(
                trackLeft + trackWidth * startFrac,
                centerY - markerHeight / 2f,
                // Minimum visible width for very short scenes.
                maxOf(
                    trackLeft + trackWidth * endFrac,
                    trackLeft + trackWidth * startFrac + 3f
                ),
                centerY + markerHeight / 2f
            )
            canvas.drawRoundRect(
                rect, markerHeight / 2f, markerHeight / 2f,
                paint
            )
        }
    }

    fun registerPlayerView(player: PlayerView?) {
        _currentPlayerView = WeakReference(player)
        val controller =
            _currentPlayerView?.get()?.findViewById<PlayerControlView>(R.id.exo_controller)

        controller?.setProgressUpdateListener { position, bufferedPosition ->
            currentPlayer?.let { player ->
                if (isAtLiveEdge()) {
                    setPosition(player.duration)
                }
            }
        }
    }

    fun isAtLiveEdge(): Boolean {
        return LiveHelper.getLiveManager(currentPlayer)?.isAtLiveEdge() == true
    }
}
