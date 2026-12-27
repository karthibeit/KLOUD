package com.lagradost.cloudstream3.ui.player

import android.annotation.SuppressLint
import android.app.Activity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.ActivityInfo
import android.graphics.Color
import java.util.Locale
import android.graphics.drawable.Animatable2
import android.graphics.drawable.AnimatedImageDrawable
import android.graphics.drawable.AnimatedVectorDrawable
import android.graphics.drawable.Drawable
import android.media.metrics.PlaybackErrorEvent
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.text.format.DateUtils
import android.util.AttributeSet
import android.util.Log
import android.view.View
import android.view.WindowManager
import android.view.WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.ProgressBar
import android.widget.RelativeLayout
import android.widget.TextView
import android.widget.Toast
import androidx.annotation.MainThread
import androidx.annotation.OptIn
import androidx.core.view.isGone
import androidx.core.view.isInvisible
import androidx.core.view.isVisible
import androidx.core.widget.doOnTextChanged
import androidx.fragment.app.FragmentActivity
import androidx.media3.common.PlaybackException
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.session.MediaSession
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.ui.DefaultTimeBar
import androidx.media3.ui.SubtitleView
import androidx.media3.ui.TimeBar
import androidx.preference.PreferenceManager
import androidx.vectordrawable.graphics.drawable.Animatable2Compat
import androidx.vectordrawable.graphics.drawable.AnimatedVectorDrawableCompat
import com.github.rubensousa.previewseekbar.PreviewBar
import com.github.rubensousa.previewseekbar.media3.PreviewTimeBar
import com.lagradost.cloudstream3.CommonActivity.isInPIPMode
import com.lagradost.cloudstream3.CommonActivity.screenWidth
import com.lagradost.cloudstream3.CommonActivity.showToast
import com.lagradost.cloudstream3.ErrorLoadingException
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.kloud.KloudVoiceBoost
import com.lagradost.cloudstream3.mvvm.logError
import com.lagradost.cloudstream3.mvvm.safe
import com.lagradost.cloudstream3.ui.player.live.LivePreviewTimeBar
import com.lagradost.cloudstream3.ui.settings.Globals.EMULATOR
import com.lagradost.cloudstream3.ui.settings.Globals.PHONE
import com.lagradost.cloudstream3.ui.settings.Globals.TV
import com.lagradost.cloudstream3.ui.settings.Globals.isLayout
import com.lagradost.cloudstream3.ui.subtitles.SaveCaptionStyle
import com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment
import com.lagradost.cloudstream3.utils.AppContextUtils
import com.lagradost.cloudstream3.utils.AppContextUtils.requestLocalAudioFocus
import com.lagradost.cloudstream3.utils.DataStoreHelper
import com.lagradost.cloudstream4.AppSettings
import com.lagradost.cloudstream3.utils.UIHelper.hideKeyboard
import com.lagradost.cloudstream3.utils.UIHelper.hideSystemUI
import com.lagradost.cloudstream3.utils.UIHelper.popCurrentPage
import com.lagradost.cloudstream3.utils.UIHelper.showSystemUI
import com.lagradost.cloudstream3.utils.UserPreferenceDelegate
import com.lagradost.cloudstream3.utils.videoskip.VideoSkipStamp
import java.net.SocketTimeoutException

/**
 * Shared player view - manages ExoPlayer setup, view binding, lifecycle, and event
 * dispatching.  Gesture/volume/brightness/key-event input is handled by [gestureHelper]
 * ([PlayerGestureHelper]), which is exposed via delegate properties for easier access.
 */
@OptIn(UnstableApi::class)
class PlayerView @JvmOverloads constructor(
    context: Context,
    attrs: AttributeSet? = null
) : FrameLayout(context, attrs) {

    companion object {
        private const val TAG = "PlayerView"
    }

    /** All gesture, volume, brightness and key-event logic lives here. */
    val gestureHelper = PlayerGestureHelper(this)

    /** Delegate properties (forwarded to gestureHelper for external callers to have easier access) */
    var isFullScreen: Boolean
        get() = gestureHelper.isFullScreen
        set(value) { gestureHelper.isFullScreen = value }

    var isLocked: Boolean
        get() = gestureHelper.isLocked
        set(value) { gestureHelper.isLocked = value }

    var videoOutline: View?
        get() = gestureHelper.videoOutline
        set(value) { gestureHelper.videoOutline = value }

    /** Delegate methods */
    fun handleVolumeKey(keyCode: Int) = gestureHelper.handleVolumeKey(keyCode)
    fun verifyVolume() = gestureHelper.verifyVolume()
    fun setupKeyEventListener() = gestureHelper.setupKeyEventListener()
    fun releaseKeyEventListener() = gestureHelper.releaseKeyEventListener()
    fun requestUpdateBrightnessOverlayOnNextLayout() = gestureHelper.requestUpdateBrightnessOverlayOnNextLayout()
    fun releaseOverlayLayoutListener() = gestureHelper.releaseOverlayLayoutListener()

    /** Callbacks */

    /** Host-fragment-level callbacks invoked by [mainCallback]. */
    interface Callbacks {
        fun nextEpisode() {}
        fun prevEpisode() {}
        fun playerPositionChanged(position: Long, duration: Long) {}
        fun playerStatusChanged() {}
        fun playerDimensionsLoaded(width: Int, height: Int) {}
        fun subtitlesChanged() {}
        fun embeddedSubtitlesFetched(subtitles: List<SubtitleData>) {}
        fun onTracksInfoChanged() {}
        fun onTimestamp(timestamp: VideoSkipStamp?) {}
        fun onTimestampSkipped(timestamp: VideoSkipStamp) {}
        fun exitedPipMode() {}
        fun hasNextMirror(): Boolean = false
        fun nextMirror() {}
        fun onDownload(event: DownloadEvent) {}
        fun playerError(exception: Throwable) {}
        /** Called after [PlayerView] finishes its own player-attached setup (MediaSession, ExoPlayer view). */
        fun playerUpdated(player: Any?) {}
        /** Called on a short single-tap on empty player area (no swipe, no double-tap). */
        fun onSingleTap() {}
        /** Called whenever the user interacts with the player controls (tap, button click, etc.). */
        fun onPlayerInteraction() {}
        /** Kloud: mark custom scene-skip start/end tapped. */
        fun onKloudMarkSkip() {}
        /** Kloud: long-press mark icon cancels a pending start. */
        fun onKloudMarkSkipCancel() {}
        /** Called when the hold-for-speedup gesture starts (show=true) or ends (show=false). */
        fun onHoldSpeedUp(show: Boolean) {}
        /** Called during brightness swipe with the current extra-brightness alpha (0–1). */
        fun onBrightnessExtra(alpha: Float) {}

        /** Touch event callbacks */

        /** Returns whether the player UI (controls overlay) is currently visible. */
        fun isUIShowing(): Boolean = false
        /** Called on a valid ACTION_DOWN; use for e.g. dismissing an episode overlay. */
        fun onTouchDown() {}
        /** Called with seek-preview text during a horizontal-swipe, or null to clear it. */
        fun onSeekPreviewText(text: String?) {}
        /** Called when a swipe gesture begins; hide the player UI if desired. */
        fun onHidePlayerUI() {}
        /**
         * Called at the end of each touch sequence.
         *  @param hadSwipe   true if a swipe (brightness/volume/time) was in progress.
         *  @param wasUiShowing true if the UI was visible when the swipe began.
         */
        fun onGestureEnd(hadSwipe: Boolean, wasUiShowing: Boolean) {}
        /**
         * Called when the auto-hide timer fires: UI is showing, no touch is active.
         * Implement to hide the player controls.
         */
        fun onAutoHideUI() {}
    }

    var callbacks: Callbacks? = null

    /** Player state */

    var player: IPlayer = CS3IPlayer()
    var resizeMode: Int = 0
    var hasPipModeSupport: Boolean = true
    var currentPlayerStatus: CSPlayerLoading = CSPlayerLoading.IsBuffering
    var mMediaSession: MediaSession? = null
    private var pipReceiver: BroadcastReceiver? = null

    /** Auto-hide */
    private var autoHideToken = 0
    private val autoHideHandler = Handler(Looper.getMainLooper())

    /** View references (populated by bindViews) */

    var subView: SubtitleView? = null
    var playerPausePlayHolderHolder: FrameLayout? = null
    var playerPausePlay: ImageView? = null
    var playerBuffering: ProgressBar? = null
    var playerBufferingPercent: TextView? = null
    var playerBufferingDetails: TextView? = null
    var playerSubtitleToggle: ImageView? = null
    var playerStatsOverlayToggle: ImageView? = null
    var playerMarkSkip: ImageView? = null
    var playerVoiceBoost: View? = null
    var playerVoiceBoostIcon: ImageView? = null
    var playerVoiceBoostLevel: TextView? = null
    var playerBufferHealth: TextView? = null
    var playerDownloadSpeed: TextView? = null
    var playerKloudStatsOverlay: android.view.View? = null
    var playerBufferHealthOverlay: TextView? = null
    var playerDownloadSpeedOverlay: TextView? = null
    var playerEndTimeOverlay: TextView? = null
    var playerThinProgress: KloudThinProgressBar? = null
    private val kloudStatsHandler = Handler(Looper.getMainLooper())
    private val kloudStatsRunnable = object : Runnable {
        override fun run() {
            updateKloudStats()
            // Keep end clock time correct while paused (it shifts
            // with wall-clock time even when position doesn't).
            if (durationMode) updateRemainingTime()
            kloudStatsHandler.postDelayed(this, 1000)
        }
    }
    private val bufferingHandler = Handler(Looper.getMainLooper())
    private val bufferingRunnable = object : Runnable {
        override fun run() {
            updateBufferingDetails()
            bufferingHandler.postDelayed(this, 500)
        }
    }
    /** The Media3/ExoPlayer [androidx.media3.ui.PlayerView] widget. */
    var exoPlayerView: androidx.media3.ui.PlayerView? = null
    var piphide: FrameLayout? = null
    var subtitleHolder: FrameLayout? = null
    internal var playerRew: View? = null
    internal var playerFfwd: View? = null
    internal var exoRewText: TextView? = null
    internal var exoFfwdText: TextView? = null
    internal var playerCenterMenu: View? = null
    internal var playerRewHolder: View? = null
    internal var playerFfwdHolder: View? = null
    internal var playerVideoHolder: View? = null
    var playerProgressbarLeftHolder: RelativeLayout? = null
    var playerProgressbarLeftIcon: ImageView? = null
    var playerProgressbarLeftLevel1: ProgressBar? = null
    var playerProgressbarLeftLevel2: ProgressBar? = null
    var playerProgressbarRightHolder: RelativeLayout? = null
    var playerProgressbarRightIcon: ImageView? = null
    var playerProgressbarRightLevel1: ProgressBar? = null
    var playerProgressbarRightLevel2: ProgressBar? = null
    /** Accessed by [PlayerGestureHelper.showOrHideSpeedUp]. */
    internal var playerSpeedupButton: View? = null
    var playerHolder: FrameLayout? = null
    private var exoDuration: TextView? = null
    private var timeLeft: TextView? = null
    private var exoPosition: TextView? = null
    private var timeLive: View? = null
    private var exoProgress: LivePreviewTimeBar? = null

    /** Seek delta used by the basic rew/ffwd click listeners. Read from settings in [initialize]. */
    var seekTime: Long = 10_000L

    /** True when the current video is taller than it is wide. Set by [mainCallback] on [ResizedEvent]. */
    var isVerticalOrientation: Boolean = false

    /** When true, [dynamicOrientation] returns portrait for portrait videos. Read from settings in [initialize]. */
    var autoPlayerRotateEnabled: Boolean = false

    var durationMode: Boolean by UserPreferenceDelegate("duration_mode", false)

    // Kept so SubtitlesFragment can unsubscribe the exact same reference.
    private val subStyleListener: (SaveCaptionStyle) -> Unit = ::onSubStyleChanged

    /** View discovery */

    /**
     * Discovers player-related views from [root].  IDs absent in compact layouts (e.g. trailer) simply
     * remain null, all usage is null-safe.
     */
    fun bindViews(root: View) {
        exoDuration = root.findViewById(androidx.media3.ui.R.id.exo_duration)
        exoFfwdText = root.findViewById(R.id.exo_ffwd_text)
        exoPlayerView = root.findViewById(R.id.player_view)
        exoPosition = root.findViewById(R.id.exo_position)
        exoRewText = root.findViewById(R.id.exo_rew_text)
        piphide = root.findViewById(R.id.piphide)
        playerBuffering = root.findViewById(R.id.player_buffering)
        playerBufferingPercent = root.findViewById(R.id.player_buffering_percent)
        playerBufferingDetails = root.findViewById(R.id.player_buffering_details)
        playerSubtitleToggle = root.findViewById(R.id.player_subtitle_toggle)
        playerStatsOverlayToggle = root.findViewById(R.id.player_stats_overlay_toggle)
        playerMarkSkip = root.findViewById(R.id.player_mark_skip)
        playerVoiceBoost = root.findViewById(R.id.player_voice_boost)
        playerVoiceBoostIcon =
            root.findViewById(R.id.player_voice_boost_icon)
        playerVoiceBoostLevel =
            root.findViewById(R.id.player_voice_boost_level)
        playerBufferHealth = root.findViewById(R.id.player_buffer_health)
        playerDownloadSpeed = root.findViewById(R.id.player_download_speed)
        playerKloudStatsOverlay = root.findViewById(R.id.player_kloud_stats_overlay)
        playerBufferHealthOverlay =
            root.findViewById(R.id.player_buffer_health_overlay)
        playerDownloadSpeedOverlay =
            root.findViewById(R.id.player_download_speed_overlay)
        playerEndTimeOverlay =
            root.findViewById(R.id.player_end_time_overlay)
        playerThinProgress =
            root.findViewById(R.id.player_kloud_thin_progress)
        playerCenterMenu = root.findViewById(R.id.player_center_menu)
        playerFfwd = root.findViewById(R.id.player_ffwd)
        playerFfwdHolder = root.findViewById(R.id.player_ffwd_holder)
        playerHolder = root.findViewById(R.id.player_holder)
        playerPausePlay = root.findViewById(R.id.player_pause_play)
        playerPausePlayHolderHolder = root.findViewById(R.id.player_pause_play_holder_holder)
        playerProgressbarLeftHolder = root.findViewById(R.id.player_progressbar_left_holder)
        playerProgressbarLeftIcon = root.findViewById(R.id.player_progressbar_left_icon)
        playerProgressbarLeftLevel1 = root.findViewById(R.id.player_progressbar_left_level1)
        playerProgressbarLeftLevel2 = root.findViewById(R.id.player_progressbar_left_level2)
        playerProgressbarRightHolder = root.findViewById(R.id.player_progressbar_right_holder)
        playerProgressbarRightIcon = root.findViewById(R.id.player_progressbar_right_icon)
        playerProgressbarRightLevel1 = root.findViewById(R.id.player_progressbar_right_level1)
        playerProgressbarRightLevel2 = root.findViewById(R.id.player_progressbar_right_level2)
        playerRew = root.findViewById(R.id.player_rew)
        playerRewHolder = root.findViewById(R.id.player_rew_holder)
        playerSpeedupButton = root.findViewById(R.id.player_speedup_button)
        playerVideoHolder = root.findViewById(R.id.player_video_holder)
        subtitleHolder = root.findViewById(R.id.subtitle_holder)
        timeLeft = root.findViewById(R.id.time_left)
        timeLive = root.findViewById(R.id.time_live)
    }

    /**
     * Called once after [bindViews].  Sets up the preview seek-bar, subtitle style listener,
     * player callbacks and basic controls; then delegates gesture/input setup to [gestureHelper].
     */
    // Kloud: buffer health (seconds buffered ahead, color-coded)
    // + live measured download speed. Badges live in the bottom
    // button row (auto-hide with controls) AND in an
    // always-visible corner overlay controlled by Settings ->
    // Player -> Kloud (master + per-item toggles + position,
    // applied live on this 1s tick).
    private fun updateKloudStats() {
        val subsOn = (player as? CS3IPlayer)?.areKloudSubtitlesVisible() ?: false
        playerSubtitleToggle?.apply {
            contentDescription = if (subsOn) "Subtitles on" else "Subtitles off"
            alpha = if (subsOn) 1f else 0.55f
            setBackgroundResource(
                if (subsOn) R.drawable.kloud_icon_chip_on else R.drawable.kloud_icon_chip_off
            )
        }
        val prefs = try {
            AppSettings(context).player
        } catch (e: Exception) {
            null
        }
        val overlayOn = prefs?.kloudAlwaysStats?.get() ?: true
        val overlayBuffer = overlayOn &&
            (prefs?.kloudAlwaysBuffer?.get() ?: true)
        val overlaySpeed = overlayOn &&
            (prefs?.kloudAlwaysSpeed?.get() ?: true)
        val overlayEndTime = overlayOn &&
            (prefs?.kloudAlwaysEndTime?.get() ?: true)
        playerStatsOverlayToggle?.apply {
            contentDescription = if (overlayOn) {
                "Buffer, speed and end time overlay on"
            } else {
                "Buffer, speed and end time overlay off"
            }
            alpha = if (overlayOn) 1f else 0.55f
            setBackgroundResource(
                if (overlayOn) R.drawable.kloud_icon_chip_on
                else R.drawable.kloud_icon_chip_off
            )
        }
        // Kloud: voice boost / background less button state.
        // Same pref as Settings -> Player -> Kloud; this 1s
        // tick syncs Settings -> player, tap syncs back.
        // Processor reads targetStrength per buffer, so both
        // directions apply live.
        val voiceLevel = prefs?.kloudVoiceBoostLevel?.get()
            ?: "off"
        KloudVoiceBoost.State.targetStrength =
            KloudVoiceBoost.strengthForLevel(voiceLevel)
        updateVoiceBoostButton(voiceLevel)
        playerKloudStatsOverlay?.apply {
            // Dead-corner fixed position (default bottom-right):
            // tight 12dp corner margins, never lifts/moves when
            // controls show.
            val position = prefs?.kloudStatsPosition?.get()
                ?: "bottom_right"
            val lp = layoutParams as? FrameLayout.LayoutParams
            if (lp != null) {
                val density = resources.displayMetrics.density
                val corner = (12 * density).toInt()
                when (position) {
                    "bottom_left" -> {
                        lp.gravity = android.view.Gravity.BOTTOM or
                            android.view.Gravity.START
                        lp.topMargin = 0
                        lp.bottomMargin = corner
                        lp.marginStart = corner
                        lp.marginEnd = 0
                    }
                    "bottom_right" -> {
                        lp.gravity = android.view.Gravity.BOTTOM or
                            android.view.Gravity.END
                        lp.topMargin = 0
                        lp.bottomMargin = corner
                        lp.marginStart = 0
                        lp.marginEnd = corner
                    }
                    "top_right" -> {
                        lp.gravity = android.view.Gravity.TOP or
                            android.view.Gravity.END
                        lp.topMargin = corner
                        lp.bottomMargin = 0
                        lp.marginStart = 0
                        lp.marginEnd = corner
                    }
                    else -> { // bottom_right (default)
                        lp.gravity = android.view.Gravity.BOTTOM or
                            android.view.Gravity.END
                        lp.topMargin = 0
                        lp.bottomMargin = corner
                        lp.marginStart = 0
                        lp.marginEnd = corner
                    }
                }
                layoutParams = lp
            }
        }
        var overlayAnyVisible = false
        val pos = player.getPosition()
        val buffered = player.getBufferedPosition()
        if (pos != null && buffered != null) {
            val aheadSec = ((buffered - pos) / 1000).coerceAtLeast(0)
            val label = if (aheadSec >= 120) {
                "\u25CF +${aheadSec / 60}m%02ds".format(aheadSec % 60)
            } else {
                "\u25CF +${aheadSec}s"
            }
            val color = when {
                aheadSec >= 30 -> Color.parseColor("#4ADE80")
                aheadSec >= 10 -> Color.parseColor("#FBBF24")
                else -> Color.parseColor("#F87171")
            }
            playerBufferHealth?.apply {
                text = label
                setTextColor(color)
                isVisible = true
            }
            playerBufferHealthOverlay?.apply {
                text = label
                setTextColor(color)
                isVisible = overlayBuffer
                if (overlayBuffer) overlayAnyVisible = true
            }
        } else {
            playerBufferHealth?.isVisible = false
            playerBufferHealthOverlay?.isVisible = false
        }
        val mbps = player.getDownloadSpeedMbps()
        if (mbps != null) {
            val label = if (mbps < 10) {
                String.format(Locale.US, "%.1f Mbps", mbps)
            } else {
                String.format(Locale.US, "%.0f Mbps", mbps)
            }
            playerDownloadSpeed?.apply {
                text = label
                isVisible = true
            }
            playerDownloadSpeedOverlay?.apply {
                text = label
                isVisible = overlaySpeed
                if (overlaySpeed) overlayAnyVisible = true
            }
        } else {
            playerDownloadSpeed?.isVisible = false
            playerDownloadSpeedOverlay?.isVisible = false
        }
        // Kloud: end clock time always visible next to speed,
        // e.g. "9:00 PM". Speed-adjusted; device 12/24h format;
        // hidden for live / unknown duration.
        val duration = player.getDuration()
        if (overlayEndTime && pos != null && duration != null &&
            duration > 1 && exoProgress?.isAtLiveEdge() != true
        ) {
            val remainingMs = (duration - pos).coerceAtLeast(0)
            val speed = player.getPlaybackSpeed()
                .takeIf { it > 0f } ?: 1f
            val endAtMs = System.currentTimeMillis() +
                (remainingMs / speed).toLong()
            playerEndTimeOverlay?.apply {
                text = android.text.format.DateFormat
                    .getTimeFormat(context)
                    .format(java.util.Date(endAtMs))
                isVisible = true
            }
            overlayAnyVisible = true
        } else {
            playerEndTimeOverlay?.isVisible = false
        }
        playerKloudStatsOverlay?.isVisible = overlayAnyVisible
        // Kloud: thin progress line at absolute bottom, visible
        // when controls hidden (real seek bar shows then, so no
        // double bars). Red scene segments drawn by the view.
        val progressOn = prefs?.kloudAlwaysProgress?.get() ?: true
        val uiShowing = callbacks?.isUIShowing() == true
        if (progressOn && !uiShowing && pos != null &&
            duration != null && duration > 1 &&
            exoProgress?.isAtLiveEdge() != true
        ) {
            playerThinProgress?.apply {
                setProgress(pos.toFloat() / duration)
                isVisible = true
            }
        } else {
            playerThinProgress?.isVisible = false
        }
    }

    // Kloud: CC toggle stays in the player row; volume boost /
    // night mode / dialogue boost live in Settings -> Player ->
    // Kloud only (same prefs, applied at playback start).
    // Kloud: gauge icon before CC toggles the whole
    // always-overlay (buffer + speed + end time). Same master
    // pref as Settings -> Player -> Kloud, synced both ways,
    // live + persisted. Individual toggles still apply when ON.
    private fun setupStatsOverlayToggle() {
        playerStatsOverlayToggle?.setOnClickListener {
            try {
                val pref = AppSettings(context).player.kloudAlwaysStats
                pref.set(!pref.get())
            } catch (e: Exception) {
                // Settings unavailable: leave overlay as-is.
            }
            updateKloudStats()
            callbacks?.onPlayerInteraction()
        }
    }

    private fun setupSubtitleToggle() {
        playerSubtitleToggle?.setOnClickListener {
            val cs3 = player as? CS3IPlayer
            cs3?.setKloudSubtitlesVisible(!(cs3.areKloudSubtitlesVisible()))
            updateKloudStats()
            callbacks?.onPlayerInteraction()
        }
    }

    // Kloud: voice boost / background less in the player row
    // (after bookmark, before Lock/Skip OP). Tap cycles
    // Off -> Low -> Medium -> High -> Off. Same pref as
    // Settings -> Player -> Kloud, synced both ways,
    // persisted; processor reads targetStrength per buffer
    // so the change is live. Passthrough bitstream still
    // cycles; the one-time stereo hint logic is unchanged.
    private fun setupVoiceBoostToggle() {
        playerVoiceBoost?.setOnClickListener {
            val next = try {
                val pref = AppSettings(context).player
                    .kloudVoiceBoostLevel
                val nextLevel = when (pref.get()) {
                    "low" -> "medium"
                    "medium" -> "high"
                    "high" -> "off"
                    else -> "low"
                }
                pref.set(nextLevel)
                nextLevel
            } catch (e: Exception) {
                // Settings unavailable: leave level as-is.
                null
            }
            if (next != null) {
                KloudVoiceBoost.State.targetStrength =
                    KloudVoiceBoost.strengthForLevel(next)
                updateVoiceBoostButton(next)
                // Diagnostic: show what audio actually
                // reaches the processor, so passthrough
                // (no processing possible) is obvious
                // instead of silently sounding identical.
                showToast(
                    "Voice boost: " + when (next) {
                        "low" -> "Low"
                        "medium" -> "Medium"
                        "high" -> "High"
                        else -> "Off"
                    } + if (next == "off") "" else
                        " • " +
                            KloudVoiceBoost.State
                                .audioStateLabel(),
                    Toast.LENGTH_SHORT
                )
            }
            callbacks?.onPlayerInteraction()
        }
    }

    /** Dimmed Off; indigo chip + 1/2/3 badge for levels. */
    private fun updateVoiceBoostButton(level: String) {
        val badge = when (level) {
            "low" -> "1"
            "medium" -> "2"
            "high" -> "3"
            else -> null
        }
        playerVoiceBoost?.apply {
            contentDescription = "Voice boost " + when (level) {
                "low" -> "low"
                "medium" -> "medium"
                "high" -> "high"
                else -> "off"
            }
            setBackgroundResource(
                if (badge != null) R.drawable.kloud_icon_chip_on
                else R.drawable.kloud_icon_chip_off
            )
        }
        playerVoiceBoostIcon?.alpha =
            if (badge != null) 1f else 0.55f
        playerVoiceBoostLevel?.apply {
            text = badge ?: ""
            isVisible = badge != null
        }
    }

    /** Kloud: pending custom-skip start marked -> icon lit. */
    fun setKloudMarkPending(pending: Boolean) {
        playerMarkSkip?.apply {
            alpha = if (pending) 1f else 0.55f
            setBackgroundResource(
                if (pending) R.drawable.kloud_icon_chip_on
                else R.drawable.kloud_icon_chip_off
            )
            contentDescription = if (pending) {
                "Mark custom scene skip end"
            } else {
                "Mark custom scene skip start"
            }
        }
    }

    fun initialize() {
        setupStatsOverlayToggle()
        setupSubtitleToggle()
        setupVoiceBoostToggle()
        setKloudMarkPending(false)
        playerMarkSkip?.setOnClickListener {
            callbacks?.onKloudMarkSkip()
            callbacks?.onPlayerInteraction()
        }
        playerMarkSkip?.setOnLongClickListener {
            callbacks?.onKloudMarkSkipCancel()
            true
        }
        kloudStatsHandler.removeCallbacks(kloudStatsRunnable)
        kloudStatsHandler.post(kloudStatsRunnable)
        resizeMode = DataStoreHelper.resizeMode
        resize(resizeMode, false)

        player.releaseCallbacks()
        player.initCallbacks(
            eventHandler = ::mainCallback,
            requestedListeningPercentages = listOf(
                SKIP_OP_VIDEO_PERCENTAGE,
                PRELOAD_NEXT_EPISODE_PERCENTAGE,
                NEXT_WATCH_EPISODE_PERCENTAGE,
                UPDATE_SYNC_PROGRESS_PERCENTAGE,
            ),
        )

        if (player is CS3IPlayer) {
            // Preview bar
            val progressBar: PreviewTimeBar? = exoPlayerView?.findViewById(R.id.exo_progress)
            exoProgress = progressBar as? LivePreviewTimeBar
            val previewImageView: ImageView? = exoPlayerView?.findViewById(R.id.previewImageView)
            val previewFrameLayout: FrameLayout? =
                exoPlayerView?.findViewById(R.id.previewFrameLayout)

            /** Hide the previewFrameLayout on TV to make the skip op button not float,
             * as previewFrameLayout is normally invisible */
            if(isLayout(TV)) {
                previewFrameLayout?.isVisible = false
            }

            if (progressBar != null && previewImageView != null && previewFrameLayout != null && !isLayout(TV)) {
                var resume = false
                progressBar.addOnScrubListener(object : PreviewBar.OnScrubListener {
                    override fun onScrubStart(previewBar: PreviewBar?) {
                        val cs3 = player as? CS3IPlayer ?: return
                        val hasPreview = cs3.hasPreview()
                        progressBar.isPreviewEnabled = hasPreview
                        resume = cs3.getIsPlaying()
                        if (resume) cs3.handleEvent(CSPlayerEvent.Pause, PlayerEventSource.Player)
                        // No clashing UI
                        if (hasPreview) subView?.isVisible = false
                    }

                    override fun onScrubMove(previewBar: PreviewBar?, progress: Int, fromUser: Boolean) {}

                    override fun onScrubStop(previewBar: PreviewBar?) {
                        val cs3 = player as? CS3IPlayer ?: return
                        if (resume) cs3.handleEvent(CSPlayerEvent.Play, PlayerEventSource.Player)
                        // Delay to prevent the small flicker of subtitle before seeking.
                        subView?.postDelayed({
                            // If we are not scrubbing then show subtitles again.
                            if (previewBar == null || !previewBar.isPreviewEnabled || !previewBar.isShowingPreview) {
                                subView?.isVisible = true
                            }
                        }, 200)
                    }
                })
                progressBar.attachPreviewView(previewFrameLayout)
                progressBar.setPreviewLoader { currentPosition, max ->
                    val cs3 = player as? CS3IPlayer ?: return@setPreviewLoader
                    val bitmap = cs3.getPreview(currentPosition.toFloat().div(max.toFloat()))
                    previewImageView.isGone = bitmap == null
                    previewImageView.setImageBitmap(bitmap)
                }
            }

            subView = exoPlayerView?.findViewById(androidx.media3.ui.R.id.exo_subtitles)
            (player as? CS3IPlayer)?.initSubtitles(subView, subtitleHolder, CustomDecoder.style)
            (player as? CS3IPlayer)?.let {
                (it.imageGenerator as? PreviewGenerator)?.params =
                    ImageParams.new16by9(screenWidth)
            }

            /**
             * This might seam a bit fucky and that is because it is, the seek event is captured twice, once by the player
             * and once by the UI even if it should only be registered once by the UI.
             */
            exoPlayerView?.findViewById<DefaultTimeBar>(R.id.exo_progress)
                ?.addListener(object : TimeBar.OnScrubListener {
                    override fun onScrubStart(timeBar: TimeBar, position: Long) = Unit
                    override fun onScrubMove(timeBar: TimeBar, position: Long) = Unit
                    override fun onScrubStop(timeBar: TimeBar, position: Long, canceled: Boolean) {
                        if (canceled) return
                        val playerDuration = player.getDuration() ?: return
                        val playerPosition = player.getPosition() ?: return
                        mainCallback(
                            PositionEvent(
                                source = PlayerEventSource.UI,
                                durationMs = playerDuration,
                                fromMs = playerPosition,
                                toMs = position
                            )
                        )
                    }
                })

            // Read seek time and rotation settings.
            try {
                val sm = PreferenceManager.getDefaultSharedPreferences(context)
                seekTime = sm.getInt(context.getString(R.string.double_tap_seek_time_key), 10)
                    .toLong() * 1000L
                autoPlayerRotateEnabled = sm.getBoolean(
                    context.getString(R.string.auto_rotate_video_key), true
                )
            } catch (_: Exception) {
            }

            val seekSecs = (seekTime / 1000).toInt()
            exoRewText?.text = context.getString(R.string.rew_text_regular_format).format(seekSecs)
            exoFfwdText?.text = context.getString(R.string.ffw_text_regular_format).format(seekSecs)

            playerPausePlay?.setOnClickListener {
                callbacks?.onPlayerInteraction()
                scheduleAutoHide()
                if (currentPlayerStatus == CSPlayerLoading.IsEnded && isLayout(PHONE)) {
                    player.handleEvent(CSPlayerEvent.Restart, PlayerEventSource.UI)
                } else {
                    player.handleEvent(CSPlayerEvent.PlayPauseToggle, PlayerEventSource.UI)
                }
            }
            playerRew?.setOnClickListener  {
                callbacks?.onPlayerInteraction()
                scheduleAutoHide()
                gestureHelper.rewind()
            }
            playerFfwd?.setOnClickListener {
                callbacks?.onPlayerInteraction()
                scheduleAutoHide()
                gestureHelper.fastForward()
            }

            SubtitlesFragment.applyStyleEvent += subStyleListener

            try {
                val ctx = context
                val settingsManager = PreferenceManager.getDefaultSharedPreferences(ctx)
                val cs3 = player as? CS3IPlayer ?: return
                cs3.cacheSize =
                    settingsManager.getInt(context.getString(R.string.video_buffer_size_key), 0) * 1024L * 1024L
                cs3.simpleCacheSize =
                    settingsManager.getInt(context.getString(R.string.video_buffer_disk_key), 0) * 1024L * 1024L
                cs3.videoBufferMs =
                    settingsManager.getInt(context.getString(R.string.video_buffer_length_key), 0) * 1000L
            } catch (e: Exception) {
                logError(e)
            }

            // Duration toggle click listeners
            exoDuration?.setOnClickListener { setRemainingTimeCounter(true) }
            timeLeft?.setOnClickListener { setRemainingTimeCounter(false) }
            // Keep remaining-time text in sync with playback position
            exoPosition?.doOnTextChanged { _, _, _, _ -> updateRemainingTime() }

            // Delegate gesture/input setup (settings, brightness overlay, touch gestures, key listener)
            gestureHelper.initialize()
            setupKeyEventListener()

            // Apply duration-mode display (remaining time vs elapsed); TV always shows remaining
            setRemainingTimeCounter(durationMode || isLayout(TV))
        }
    }

    /** Lifecycle delegation */

    var fullscreenNotch: Boolean = true // TODO SETTING

    fun enterFullscreen(updateOrientation: () -> Unit = {}) {
        val activity = context as? Activity
        if (isFullScreen) {
            activity?.hideSystemUI()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && fullscreenNotch) {
                val params = activity?.window?.attributes
                params?.layoutInDisplayCutoutMode = LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
                activity?.window?.attributes = params
            }
        }
        updateOrientation()
    }

    fun exitFullscreen() {
        val activity = context as? Activity
        gestureHelper.resetZoomToDefault()
        activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_USER
        // Simply resets brightness and notch settings that might have been overridden.
        val lp = activity?.window?.attributes
        lp?.screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            lp?.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_DEFAULT
        }
        activity?.window?.attributes = lp
        activity?.showSystemUI()
    }

    fun onStop() {
        player.onStop()
    }

    fun onResume(ctx: Context) {
        player.onResume(ctx)
    }

    /** Releases all player resources. */
    fun release() {
        player.release()
        player.releaseCallbacks()
        player = CS3IPlayer()

        // keyEventListener is deregistered in onPause so that the incoming player's
        // onResume can register its own listener without racing against release().

        PlayerPipHelper.updatePIPModeActions(
            context as? Activity,
            CSPlayerLoading.IsPaused,
            false,
            null
        )

        mMediaSession?.release()
        mMediaSession = null
        exoPlayerView?.player = null

        SubtitlesFragment.applyStyleEvent -= subStyleListener

        gestureHelper.release()
        kloudStatsHandler.removeCallbacks(kloudStatsRunnable)
        autoHideHandler.removeCallbacksAndMessages(null)

        keepScreenOn(false)
    }

    fun onPictureInPictureModeChanged(
        isInPictureInPictureMode: Boolean,
        activity: Activity?
    ) {
        try {
            isInPIPMode = isInPictureInPictureMode
            if (isInPictureInPictureMode) {
                // Hide the full-screen UI (controls, etc.) while in picture-in-picture mode.
                piphide?.isVisible = false
                pipReceiver = object : BroadcastReceiver() {
                    override fun onReceive(context: Context, intent: Intent) {
                        if (ACTION_MEDIA_CONTROL != intent.action) return
                        player.handleEvent(
                            CSPlayerEvent.entries[intent.getIntExtra(EXTRA_CONTROL_TYPE, 0)],
                            source = PlayerEventSource.UI
                        )
                    }
                }
                val filter = IntentFilter().apply { addAction(ACTION_MEDIA_CONTROL) }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    activity?.registerReceiver(pipReceiver, filter, Context.RECEIVER_EXPORTED)
                } else {
                    @SuppressLint("UnspecifiedRegisterReceiverFlag")
                    activity?.registerReceiver(pipReceiver, filter)
                }
                val isPlaying = player.getIsPlaying()
                val status = if (isPlaying) CSPlayerLoading.IsPlaying else CSPlayerLoading.IsPaused
                updateIsPlaying(status, status)
            } else {
                // Restore the full-screen UI.
                piphide?.isVisible = true
                callbacks?.exitedPipMode()
                pipReceiver?.let {
                    // Prevents java.lang.IllegalArgumentException: Receiver not registered
                    safe { activity?.unregisterReceiver(it) }
                }
                activity?.hideSystemUI()
                hideKeyboard(this)
            }
        } catch (e: Exception) {
            logError(e)
        }
    }

    /** Player UI helpers */

    private fun keepScreenOn(on: Boolean) {
        val window = (context as? Activity)?.window ?: return
        if (on) window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        else window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
    }

    // Defined outside updateIsPlaying to prevent redundant object creation.
    private val pausePlayAnimatable2CompatCallback = object : Animatable2Compat.AnimationCallback() {
        override fun onAnimationEnd(drawable: Drawable?) {
            playerPausePlay?.setImageResource(
                if (player.getIsPlaying()) R.drawable.netflix_pause else R.drawable.netflix_play
            )
            super.onAnimationEnd(drawable)
        }
    }

    private val pausePlayAnimatable2Callback = object : Animatable2.AnimationCallback() {
        override fun onAnimationEnd(drawable: Drawable?) {
            playerPausePlay?.setImageResource(
                if (player.getIsPlaying()) R.drawable.netflix_pause else R.drawable.netflix_play
            )
            super.onAnimationEnd(drawable)
        }
    }

    private fun formatBufferTime(ms: Long): String {
        val totalSec = (ms / 1000).coerceAtLeast(0)
        val h = totalSec / 3600
        val m = (totalSec % 3600) / 60
        val sec = totalSec % 60
        return if (h > 0) {
            "%d:%02d:%02d".format(h, m, sec)
        } else {
            "%d:%02d".format(m, sec)
        }
    }

    private fun updateBufferingDetails() {
        val percent = player.getBufferedPercentage()
        playerBufferingPercent?.text =
            if (percent != null) "$percent%" else "…"
        val pos = player.getPosition()
        val dur = player.getDuration()
        val buffered = player.getBufferedPosition()
        playerBufferingDetails?.text = buildString {
            append("Buffering…")
            if (pos != null && dur != null && dur > 0) {
                append("  ")
                append(formatBufferTime(pos))
                append(" / ")
                append(formatBufferTime(dur))
            }
            if (pos != null && buffered != null && buffered > pos) {
                append("  •  +")
                append(((buffered - pos) / 1000).coerceAtLeast(0))
                append("s buffered")
            }
        }
    }

    fun updateIsPlaying(wasPlaying: CSPlayerLoading, isPlaying: CSPlayerLoading) {
        val isPlayingRightNow = CSPlayerLoading.IsPlaying == isPlaying
        val isBuffering = CSPlayerLoading.IsBuffering == isPlaying
        currentPlayerStatus = isPlaying

        val currentPlayerDrawable = playerPausePlay?.drawable
        if (currentPlayerDrawable is Animatable2Compat) {
            currentPlayerDrawable.clearAnimationCallbacks()
        } else if (currentPlayerDrawable is Animatable2) {
            currentPlayerDrawable.clearAnimationCallbacks()
        }

        keepScreenOn(isPlayingRightNow || isBuffering)

        if (isBuffering) {
            playerPausePlayHolderHolder?.isVisible = false
            playerBuffering?.isVisible = true
            // Kloud: big buffered percent + details below spinner.
            playerBufferingPercent?.isVisible = true
            playerBufferingDetails?.isVisible = true
            updateBufferingDetails()
            bufferingHandler.removeCallbacks(bufferingRunnable)
            bufferingHandler.postDelayed(bufferingRunnable, 500)
        } else {
            playerPausePlayHolderHolder?.isVisible = true
            playerBuffering?.isVisible = false
            playerBufferingPercent?.isVisible = false
            playerBufferingDetails?.isVisible = false
            bufferingHandler.removeCallbacks(bufferingRunnable)

            if (isPlaying == CSPlayerLoading.IsEnded && isLayout(PHONE)) {
                playerPausePlay?.setImageResource(R.drawable.ic_baseline_replay_24)
            } else if (wasPlaying != isPlaying) {
                playerPausePlay?.setImageResource(
                    if (isPlayingRightNow) R.drawable.play_to_pause else R.drawable.pause_to_play
                )
                val drawable = playerPausePlay?.drawable
                var startedAnimation = false
                if (Build.VERSION.SDK_INT > Build.VERSION_CODES.P) {
                    if (drawable is AnimatedImageDrawable) { drawable.start(); startedAnimation = true }
                }
                if (drawable is AnimatedVectorDrawable) { drawable.start(); startedAnimation = true }
                if (drawable is AnimatedVectorDrawableCompat) { drawable.start(); startedAnimation = true }
                // Somehow the phone is wacked
                if (!startedAnimation) {
                    playerPausePlay?.setImageResource(
                        if (isPlayingRightNow) R.drawable.netflix_pause else R.drawable.netflix_play
                    )
                } else {
                    // Some devices cannot animate SVGs well. They get a pixel-wide gap in the play icon.
                    // Therefore, we need to manually set a static SVG on animation end
                    if (drawable is Animatable2Compat) {
                        drawable.registerAnimationCallback(pausePlayAnimatable2CompatCallback)
                    } else if (drawable is Animatable2) {
                        drawable.registerAnimationCallback(pausePlayAnimatable2Callback)
                    }
                }
            } else {
                playerPausePlay?.setImageResource(
                    if (isPlayingRightNow) R.drawable.netflix_pause else R.drawable.netflix_play
                )
            }
        }

        PlayerPipHelper.updatePIPModeActions(
            context as? Activity,
            isPlaying,
            hasPipModeSupport,
            player.getAspectRatio()
        )
    }

    private fun requestAudioFocus() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            (context as? Activity)?.requestLocalAudioFocus(AppContextUtils.getFocusRequest())
        }
    }

    private fun playerUpdated(player: Any?) {
        if (player is ExoPlayer) {
            mMediaSession?.release()
            mMediaSession = MediaSession.Builder(context, player)
                // Ensure unique ID for concurrent players.
                .setId(System.currentTimeMillis().toString())
                .build()

            // Necessary for multiple combined videos.
            @Suppress("DEPRECATION")
            exoPlayerView?.setShowMultiWindowTimeBar(true)
            exoPlayerView?.player = player
            exoPlayerView?.performClick()
        }
        callbacks?.playerUpdated(player)
    }

    private fun onSubStyleChanged(style: SaveCaptionStyle) {
        player.updateSubtitleStyle(style)
        // Forcefully update the subtitle encoding in case the edge size is changed.
        player.seekTime(-1)
    }

    /** Error handling */

    @MainThread
    fun playerError(exception: Throwable) {
        fun showErrorToast(message: String) {
            if (callbacks?.hasNextMirror() == true) {
                showToast(message, Toast.LENGTH_SHORT)
                callbacks?.nextMirror()
            } else {
                showToast(
                    context.getString(R.string.no_links_found_toast) + "\n" + message,
                    Toast.LENGTH_LONG
                )
                (context as? FragmentActivity)?.popCurrentPage()
            }
        }

        when (exception) {
            is PlaybackException -> {
                val msg = exception.message ?: ""
                val errorName = exception.errorCodeName
                when (val code = exception.errorCode) {
                    PlaybackException.ERROR_CODE_IO_FILE_NOT_FOUND,
                    PlaybackException.ERROR_CODE_IO_NO_PERMISSION,
                    PlaybackException.ERROR_CODE_IO_READ_POSITION_OUT_OF_RANGE,
                    PlaybackException.ERROR_CODE_IO_UNSPECIFIED,
                    PlaybackException.ERROR_CODE_PARSING_CONTAINER_UNSUPPORTED ->
                        showErrorToast("${context.getString(R.string.source_error)}\n$errorName ($code)\n$msg")

                    PlaybackException.ERROR_CODE_REMOTE_ERROR,
                    PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS,
                    PlaybackException.ERROR_CODE_TIMEOUT,
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_FAILED,
                    PlaybackException.ERROR_CODE_IO_NETWORK_CONNECTION_TIMEOUT,
                    PlaybackException.ERROR_CODE_IO_INVALID_HTTP_CONTENT_TYPE ->
                        showErrorToast("${context.getString(R.string.remote_error)}\n$errorName ($code)\n$msg")

                    PlaybackErrorEvent.ERROR_AUDIO_TRACK_INIT_FAILED,
                    PlaybackErrorEvent.ERROR_AUDIO_TRACK_OTHER,
                    PlaybackException.ERROR_CODE_DECODING_FAILED,
                    PlaybackException.ERROR_CODE_AUDIO_TRACK_WRITE_FAILED,
                    PlaybackException.ERROR_CODE_DECODER_INIT_FAILED,
                    PlaybackException.ERROR_CODE_DECODER_QUERY_FAILED ->
                        showErrorToast("${context.getString(R.string.render_error)}\n$errorName ($code)\n$msg")

                    PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED,
                    PlaybackException.ERROR_CODE_DECODING_FORMAT_EXCEEDS_CAPABILITIES ->
                        showErrorToast("${context.getString(R.string.unsupported_error)}\n$errorName ($code)\n$msg")

                    PlaybackException.ERROR_CODE_PARSING_CONTAINER_MALFORMED,
                    PlaybackException.ERROR_CODE_PARSING_MANIFEST_MALFORMED ->
                        showErrorToast("${context.getString(R.string.encoding_error)}\n$errorName ($code)\n$msg")

                    else ->
                        showErrorToast("${context.getString(R.string.unexpected_error)}\n$errorName ($code)\n$msg")
                }
            }

            is SocketTimeoutException ->
                showErrorToast("${context.getString(R.string.remote_error)}\n${exception.message}")

            is ErrorLoadingException ->
                exception.message?.let { showErrorToast(it) }
                    ?: showErrorToast(exception.toString())

            else ->
                exception.message?.let { showErrorToast(it) }
                    ?: showErrorToast(exception.toString())
        }
    }

    /** Resize */

    fun nextResize() {
        resizeMode = (resizeMode + 1) % PlayerResize.entries.size
        resize(resizeMode, true)
    }

    fun resize(resize: Int, showToast: Boolean) {
        // Clear all zoom state before applying the new resize mode
        gestureHelper.clearZoomState()
        resize(PlayerResize.entries[resize], showToast)
    }

    fun resize(resize: PlayerResize, showToast: Boolean) {
        DataStoreHelper.resizeMode = resize.ordinal
        val type = when (resize) {
            PlayerResize.Fill -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            PlayerResize.Fit -> AspectRatioFrameLayout.RESIZE_MODE_FIT
            PlayerResize.Zoom -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
        }
        exoPlayerView?.resizeMode = type
        if (showToast) showToast(resize.nameRes, Toast.LENGTH_SHORT)
    }

    /** Orientation */

    /**
     * Returns the desired [ActivityInfo] orientation constant based on [isVerticalOrientation]
     * and [autoPlayerRotateEnabled].  TV/emulator always returns sensor-landscape.
     * Host fragments call this from [Callbacks.playerDimensionsLoaded] to apply rotation.
     */
    fun dynamicOrientation(): Int {
        if (isLayout(TV or EMULATOR)) return ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        return if (autoPlayerRotateEnabled && isVerticalOrientation)
            ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT
        else ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
    }

    /** Event dispatch */

    /**
     * This receives the events from the player, if you want to append functionality
     * you do it here, do note that this only receives events for UI changes,
     * and returning early WON'T stop it from changing in e.g. the player time
     * or pause status.
     */
    @MainThread
    fun mainCallback(event: PlayerEvent) {
        // We don't want to spam DownloadEvent.
        if (event !is DownloadEvent) Log.i(TAG, "Handle event: $event")
        when (event) {
            is DownloadEvent -> callbacks?.onDownload(event)
            is ResizedEvent -> {
                // Skip 0x0 dimensions that the player emits when going to STATE_IDLE
                // to avoid incorrectly resetting the auto-detected orientation.
                if (event.width > 0 && event.height > 0) {
                    // TV never rotates; otherwise track whether the video is portrait.
                    isVerticalOrientation = !isLayout(TV or EMULATOR) && event.height > event.width
                }
                callbacks?.playerDimensionsLoaded(event.width, event.height)
            }
            is PlayerAttachedEvent -> playerUpdated(event.player)
            is SubtitlesUpdatedEvent -> callbacks?.subtitlesChanged()
            is TimestampSkippedEvent -> callbacks?.onTimestampSkipped(event.timestamp)
            is TimestampInvokedEvent -> callbacks?.onTimestamp(event.timestamp)
            is TracksChangedEvent -> callbacks?.onTracksInfoChanged()
            is EmbeddedSubtitlesFetchedEvent -> callbacks?.embeddedSubtitlesFetched(event.tracks)
            is ErrorEvent -> callbacks?.playerError(event.error) ?: playerError(event.error)
            is RequestAudioFocusEvent -> requestAudioFocus()
            is EpisodeSeekEvent -> when (event.offset) {
                -1 -> callbacks?.prevEpisode()
                1 -> callbacks?.nextEpisode()
            }
            is StatusEvent -> {
                updateIsPlaying(wasPlaying = event.wasPlaying, isPlaying = event.isPlaying)
                scheduleAutoHide()
                callbacks?.playerStatusChanged()
            }
            is PositionEvent -> callbacks?.playerPositionChanged(
                position = event.toMs,
                duration = event.durationMs
            )
            is VideoEndedEvent -> {
                // Only play next episode if autoplay is on (default).
                val ctx = context
                if (PreferenceManager.getDefaultSharedPreferences(ctx)
                        ?.getBoolean(ctx.getString(R.string.autoplay_next_key), true) == true
                ) {
                    player.handleEvent(CSPlayerEvent.NextEpisode, source = PlayerEventSource.Player)
                }
            }
            is PauseEvent -> {
                if (event.source == PlayerEventSource.UI) {
                    callbacks?.onPlayerInteraction()
                }
            }
            is PlayEvent -> Unit
        }
    }

    /** Duration display */

    fun setRemainingTimeCounter(showRemaining: Boolean) {
        durationMode = showRemaining
        exoDuration?.isInvisible = showRemaining
        timeLeft?.isVisible = showRemaining
        if (showRemaining) updateRemainingTime()
    }

    fun updateRemainingTime() {
        val duration = player.getDuration()
        val position = player.getPosition()

        if (exoProgress?.isAtLiveEdge() == true) {
            timeLeft?.alpha = 0f
            exoDuration?.alpha = 0f
            timeLive?.isVisible = true
        } else {
            timeLeft?.alpha = 1f
            exoDuration?.alpha = 1f
            timeLive?.isVisible = false
        }

        if (duration != null && duration > 1 && position != null) {
            val remainingMs = (duration - position).coerceAtLeast(0)
            val remainingTimeSeconds = (remainingMs + 500) / 1000
            // Kloud: append end clock time, e.g. "-1:00:00 \u2022 9:00 PM"
            // (no "ends" word). Adjusted for playback speed; format
            // respects the device 12/24-hour setting.
            val speed = player.getPlaybackSpeed().takeIf { it > 0f } ?: 1f
            val endAtMs = System.currentTimeMillis() +
                (remainingMs / speed).toLong()
            val endClock = android.text.format.DateFormat
                .getTimeFormat(context).format(java.util.Date(endAtMs))
            @SuppressLint("SetTextI18n")
            timeLeft?.text =
                "-${DateUtils.formatElapsedTime(remainingTimeSeconds)} \u2022 $endClock"
        } else {
            // Duration unknown: nothing meaningful to show.
            timeLeft?.text = ""
        }
    }

    /** Auto-hide */

    /**
     * Schedules a delayed auto-hide of the player UI after [delayMs] ms.
     * Any previously pending hide is canceled first.
     * The hide fires only when no touch is active and [Callbacks.isUIShowing] is true;
     * the actual hide action is delegated to [Callbacks.onAutoHideUI].
     */
    fun scheduleAutoHide(delayMs: Long = 3000L) {
        val token = ++autoHideToken
        autoHideHandler.removeCallbacksAndMessages(null)
        autoHideHandler.postDelayed({
            if (token != autoHideToken) return@postDelayed
            if (gestureHelper.isCurrentTouchValid) return@postDelayed
            if (callbacks?.isUIShowing() != true) return@postDelayed
            callbacks?.onAutoHideUI()
        }, delayMs)
    }

    /** Cancels any pending auto-hide scheduled by [scheduleAutoHide]. */
    fun cancelAutoHide() {
        autoHideToken++
        autoHideHandler.removeCallbacksAndMessages(null)
    }
}
