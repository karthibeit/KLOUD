package com.lagradost.cloudstream3.ui.settings

import android.text.format.Formatter.formatShortFileSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.integerArrayResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringArrayResource
import androidx.compose.ui.res.stringResource
import com.lagradost.cloudstream3.CommonActivity.activity
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.actions.VideoClickActionHolder
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import com.lagradost.cloudstream3.kloud.KloudCustomSkips
import com.lagradost.cloudstream3.kloud.KloudSafety
import com.lagradost.cloudstream3.kloud.KloudSubtitleStyle
import com.lagradost.cloudstream3.ui.player.source_priority.QualityProfileDialog
import com.lagradost.cloudstream3.ui.settings.SettingsFragment.Companion.getFolderSize
import com.lagradost.cloudstream3.ui.subtitles.ChromecastSubtitlesFragment
import com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment
import com.lagradost.cloudstream3.utils.Coroutines.ioSafe
import com.lagradost.cloudstream3.utils.videoskip.SkipType
import com.lagradost.cloudstream3.utils.videoskip.res
import com.lagradost.cloudstream4.SoftwareDecoding
import com.lagradost.cloudstream4.compose.EMULATOR
import com.lagradost.cloudstream4.compose.PHONE
import com.lagradost.cloudstream4.compose.TV
import com.lagradost.cloudstream4.compose.isLayout
import com.lagradost.cloudstream4.rememberAppSettings
import com.mihon.presentation.settings.Preference
import com.mihon.presentation.settings.SearchableSettings
import com.mihon.presentation.settings.collectAsState
import kotlinx.collections.immutable.persistentListOf
import kotlinx.collections.immutable.persistentMapOf
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlin.reflect.jvm.jvmName

object SettingsPlayerScreen : SearchableSettings {
    @Composable
    override fun getTitleRes(): String = stringResource(R.string.category_player)

    @Composable
    override fun getPreferences(): List<Preference> {
        val settings = rememberAppSettings()

        val context = LocalContext.current
        val defaultPlayerName = stringResource(R.string.player_settings_play_in_app)
        val players = remember(context) {
            mapOf("" to defaultPlayerName) + VideoClickActionHolder.getPlayers()
                .associate { player ->
                    player.uniqueId() to (player.name.asStringNull(context)
                        ?: player::class.simpleName ?: player::class.jvmName)
                }
        }

        var cacheSize by remember { mutableLongStateOf(0L) }
        var cacheCleared by remember { mutableIntStateOf(0) }
        val cacheDir = LocalContext.current.cacheDir
        LaunchedEffect(cacheCleared) {
            withContext(Dispatchers.IO) {
                cacheSize = getFolderSize(cacheDir)
            }
        }

        val autoSkipEnabled by settings.player.autoSkipEnabled.collectAsState()

        // Kloud custom scene skips export/import (SAF). On TV the
        // system file picker may be missing; launch failures are
        // caught and reported, share export remains available.
        val exportCustomSkips = rememberLauncherForActivityResult(
            ActivityResultContracts.CreateDocument("application/json")
        ) { uri ->
            if (uri != null) {
                try {
                    context.contentResolver.openOutputStream(uri)?.use {
                        it.write(
                            KloudCustomSkips.exportJson(context)
                                .toByteArray(Charsets.UTF_8)
                        )
                    }
                    Toast.makeText(
                        context, "Custom scene skips exported",
                        Toast.LENGTH_SHORT
                    ).show()
                } catch (e: Exception) {
                    Toast.makeText(
                        context, "Export failed: ${e.message}",
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        }
        val importCustomSkips = rememberLauncherForActivityResult(
            ActivityResultContracts.OpenDocument()
        ) { uri ->
            if (uri != null) {
                val added = try {
                    val text = context.contentResolver
                        .openInputStream(uri)?.use {
                            it.readBytes().toString(Charsets.UTF_8)
                        } ?: ""
                    KloudCustomSkips.importJson(context, text)
                } catch (e: Exception) {
                    -1
                }
                Toast.makeText(
                    context,
                    when {
                        added < 0 ->
                            "Import failed: not a Kloud custom skips file"
                        added == 0 ->
                            "Import done: no new ranges (already present)"
                        else -> "Imported $added new skip range(s)"
                    },
                    Toast.LENGTH_LONG
                ).show()
            }
        }

        return persistentListOf(
            Preference.PreferenceGroup(
                title = "Kloud",
                preferenceItems = persistentListOf(
                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.kloudKidsMode,
                        title = "Kloud kids mode",
                        subtitle = "Before a movie plays, check CringeMDB for flagged scenes and ask Play or Cancel",
                        icon = painterResource(R.drawable.play_arrow_24px),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.kloudSceneSkip,
                        title = "Kloud scene skip",
                        subtitle = "Auto-skip flagged scenes in movies using CringeMDB/Filmiway timestamps",
                        icon = painterResource(R.drawable.skip_next_24px),
                    ),
                    Preference.PreferenceItem.ListPreference(
                        preference = settings.player.kloudSongSkipMode,
                        title = "Song skip",
                        subtitle = "Detect songs and suggest skipping. Works without subtitles (audio analysis); exact with subtitle song markers. Surround passthrough cannot be analyzed — use stereo/PCM audio",
                        icon = painterResource(R.drawable.skip_next_24px),
                        entries = mapOf(
                            "off" to "Off",
                            "suggest" to "Suggest (popup)",
                            "auto" to "Auto-skip",
                        ),
                    ),
                    Preference.PreferenceItem.ListPreference(
                        preference = settings.player.kloudSongSensitivity,
                        title = "Song detection sensitivity",
                        subtitle = "Audio-only detection (no subtitles): higher = suggests sooner, more false alarms in action scenes",
                        icon = painterResource(R.drawable.skip_next_24px),
                        entries = mapOf(
                            "low" to "Low (safer)",
                            "normal" to "Normal",
                            "high" to "High (sooner)",
                        ),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.kloudSongForceStereo,
                        title = "Force stereo for song detection",
                        subtitle = "Prefer stereo/PCM audio so songs can be analyzed. Surround sound is lost while on (applies on next playback)",
                        icon = painterResource(R.drawable.play_arrow_24px),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.kloudAutoTamilAudio,
                        title = "Auto Tamil audio",
                        subtitle = "If a Tamil audio track exists, select it automatically",
                        icon = painterResource(R.drawable.play_arrow_24px),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.kloudAutoEnglishSubs,
                        title = "Auto English subtitles",
                        subtitle = "Select English subtitles automatically when available",
                        icon = painterResource(R.drawable.subtitles_gear_24px),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.kloudFilterSubWords,
                        title = "Filter subtitle words",
                        subtitle = "Replace vulgar words in subtitles with ****",
                        icon = painterResource(R.drawable.subtitles_gear_24px),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.kloudMuteVulgarAudio,
                        title = "Mute vulgar audio",
                        subtitle = "When subtitles contain a filtered word, also mute the audio for that word. Needs subtitles; stereo/PCM audio (passthrough may ignore volume)",
                        icon = painterResource(R.drawable.subtitles_gear_24px),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.kloudAlwaysStats,
                        title = "Always show buffer & speed",
                        subtitle = "Keep buffer health and download speed visible during playback",
                        icon = painterResource(R.drawable.play_arrow_24px),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.kloudAlwaysBuffer,
                        title = "Always show buffer health",
                        subtitle = "Seconds buffered ahead, color-coded",
                        icon = painterResource(R.drawable.play_arrow_24px),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.kloudAlwaysSpeed,
                        title = "Always show download speed",
                        subtitle = "Live measured Mbps",
                        icon = painterResource(R.drawable.play_arrow_24px),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.kloudAlwaysEndTime,
                        title = "Always show end time",
                        subtitle = "Clock time playback finishes, next to download speed",
                        icon = painterResource(R.drawable.play_arrow_24px),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.kloudAlwaysProgress,
                        title = "Always show progress bar",
                        subtitle = "Thin progress line at the very bottom when controls are hidden",
                        icon = painterResource(R.drawable.play_arrow_24px),
                    ),
                    Preference.PreferenceItem.ListPreference(
                        preference = settings.player.kloudStatsPosition,
                        title = "Buffer & speed position",
                        subtitle = "Corner for the always-visible overlay",
                        icon = painterResource(R.drawable.play_arrow_24px),
                        entries = mapOf(
                            "bottom_left" to "Bottom left",
                            "bottom_right" to "Bottom right",
                            "top_right" to "Top right",
                        ),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.kloudSkipIntro,
                        title = "Skip intro / credits",
                        subtitle = "Skip button for series intros and credits",
                        icon = painterResource(R.drawable.skip_next_24px),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.kloudVolumeBoost,
                        title = "Volume boost",
                        subtitle = "Boost quiet audio (applies on next playback)",
                        icon = painterResource(R.drawable.play_arrow_24px),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.kloudNightMode,
                        title = "Night mode",
                        subtitle = "Compress loud sounds, lift quiet dialogue (applies on next playback)",
                        icon = painterResource(R.drawable.play_arrow_24px),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.kloudDialogueBoost,
                        title = "Dialogue boost",
                        subtitle = "Lift voices (speech band) so dialogue is clearer (applies on next playback)",
                        icon = painterResource(R.drawable.play_arrow_24px),
                    ),
                    Preference.PreferenceItem.ListPreference(
                        preference = settings.player.kloudVoiceBoostLevel,
                        title = "Voice boost / background less",
                        subtitle = "Boost dialogue and reduce music/background (stereo: center voice up, wide music down; 5.1: center channel up). Needs stereo/PCM audio — surround passthrough cannot be processed, switch audio track/output to stereo",
                        icon = painterResource(R.drawable.play_arrow_24px),
                        entries = mapOf(
                            "off" to "Off",
                            "low" to "Low",
                            "medium" to "Medium",
                            "high" to "High",
                        ),
                    ),
                    Preference.PreferenceItem.ListPreference(
                        preference = settings.player.kloudSubOffsetMs,
                        title = "Subtitle offset (default)",
                        subtitle = "Applied at playback start; adjust live in player",
                        icon = painterResource(R.drawable.subtitles_gear_24px),
                        entries = (-5000..5000 step 250).associateWith { ms ->
                            when {
                                ms == 0 -> "0 ms (off)"
                                ms > 0 -> "+$ms ms (later)"
                                else -> "$ms ms (earlier)"
                            }
                        },
                    ),
                    Preference.PreferenceItem.TextPreference(
                        title = "Subtitle style",
                        subtitle = KloudSubtitleStyle.summary(),
                        icon = painterResource(R.drawable.subtitles_gear_24px),
                        onClick = {
                            activity?.let { KloudSubtitleStyle.showDialog(it) }
                        }),
                    Preference.PreferenceItem.TextPreference(
                        title = "Parent PIN",
                        subtitle = KloudSafety.parentPinSummary(context),
                        icon = painterResource(R.drawable.play_arrow_24px),
                        onClick = {
                            activity?.let { KloudSafety.showPinSettings(it) }
                        }),
                    Preference.PreferenceItem.TextPreference(
                        title = "Custom scene skips",
                        subtitle = KloudCustomSkips.summary(context),
                        icon = painterResource(R.drawable.skip_next_24px),
                        onClick = {
                            activity?.let { act ->
                                KloudSafety.requireParentPin(act) {
                                    KloudCustomSkips.showManager(
                                        act,
                                        onExportFile = {
                                            try {
                                                exportCustomSkips.launch(
                                                    "kloud-custom-skips.json"
                                                )
                                            } catch (e: Exception) {
                                                Toast.makeText(
                                                    act,
                                                    "No file picker on this device — use Share export",
                                                    Toast.LENGTH_LONG
                                                ).show()
                                            }
                                        },
                                        onImportFile = {
                                            try {
                                                importCustomSkips.launch(
                                                    arrayOf(
                                                        "application/json",
                                                        "text/plain",
                                                        "*/*",
                                                    )
                                                )
                                            } catch (e: Exception) {
                                                Toast.makeText(
                                                    act,
                                                    "No file picker on this device",
                                                    Toast.LENGTH_LONG
                                                ).show()
                                            }
                                        },
                                    )
                                }
                            }
                        }),
                    Preference.PreferenceItem.TextPreference(
                        title = "Scene details (last check)",
                        subtitle = KloudSafety.lastCheckSummary(context),
                        icon = painterResource(R.drawable.play_arrow_24px),
                        onClick = {
                            activity?.let { KloudSafety.showLastDetails(it) }
                        }),
                ),
            ),
            Preference.PreferenceGroup(
                title = stringResource(R.string.pref_category_subtitles),
                preferenceItems = persistentListOf(
                    Preference.PreferenceItem.TextPreference(
                        title = stringResource(R.string.player_subtitles_settings),
                        subtitle = stringResource(R.string.player_subtitles_settings_des),
                        icon = painterResource(R.drawable.subtitles_gear_24px),
                        onClick = {
                            SubtitlesFragment.push(activity, false)
                        }),
                    Preference.PreferenceItem.TextPreference(
                        title = stringResource(R.string.chromecast_subtitles_settings),
                        subtitle = stringResource(R.string.chromecast_subtitles_settings_des),
                        icon = painterResource(R.drawable.cast),
                        onClick = {
                            ChromecastSubtitlesFragment.push(activity, false)
                        }),
                ),
            ),
            Preference.PreferenceGroup(
                title = stringResource(R.string.pref_category_player_features),
                preferenceItems = persistentListOf(
                    Preference.PreferenceItem.ListPreference(
                        title = stringResource(R.string.player_pref),
                        icon = painterResource(R.drawable.play_arrow_24px),
                        preference = settings.player.defaultPlayer,
                        entries = players,
                    ),

                    Preference.PreferenceItem.TextPreference(
                        title = stringResource(R.string.source_priority),
                        subtitle = stringResource(R.string.source_priority_help),
                        icon = painterResource(R.drawable.ic_baseline_people_24),
                        onClick = {
                            ioSafe {
                                val defaultSources = QualityProfileDialog.getAllDefaultSources()
                                val activity = activity ?: return@ioSafe
                                activity.runOnUiThread {
                                    QualityProfileDialog(
                                        activity,
                                        R.style.DialogFullscreenPlayer,
                                        defaultSources,
                                    ).show()
                                }
                            }
                        }),

                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.pipEnabled,
                        title = stringResource(R.string.picture_in_picture),
                        subtitle = stringResource(R.string.picture_in_picture_des),
                        icon = painterResource(R.drawable.pip_24px),
                    ),

                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.resizeEnabled,
                        title = stringResource(R.string.player_size_settings),
                        subtitle = stringResource(R.string.player_size_settings_des),
                        icon = painterResource(R.drawable.aspect_ratio_24px),
                    ),

                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.speedEnabled,
                        title = stringResource(R.string.eigengraumode_settings),
                        subtitle = stringResource(R.string.speed_setting_summary),
                        icon = painterResource(R.drawable.ic_baseline_speed_24),
                    ),

                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.compressorEnabled,
                        title = stringResource(R.string.compressor_setting),
                        subtitle = stringResource(R.string.compressor_setting_summary),
                        icon = painterResource(R.drawable.ic_compressor_24),
                    ),

                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.tiktokEnabled,
                        title = stringResource(R.string.speedup_title),
                        subtitle = stringResource(R.string.speedup_summary),
                        icon = painterResource(R.drawable.speedup),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.autoPlayEnabled,
                        title = stringResource(R.string.autoplay_next_settings),
                        subtitle = stringResource(R.string.autoplay_next_settings_des),
                        icon = painterResource(R.drawable.skip_next_24px),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.startPaused,
                        title = stringResource(R.string.start_paused_settings),
                        subtitle = stringResource(R.string.start_paused_settings_des),
                        icon = painterResource(R.drawable.pause_24px),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.skipOpEnabled,
                        title = stringResource(R.string.video_skip_op),
                        subtitle = stringResource(R.string.enable_skip_op_from_database_des),
                        icon = painterResource(R.drawable.keyboard_double_arrow_right_24px),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.autoSkipEnabled,
                        title = stringResource(R.string.auto_skip_popup_settings),
                        subtitle = stringResource(R.string.auto_skip_popup_settings_des),
                        icon = painterResource(R.drawable.skip_next_24px),
                    ),
                    Preference.PreferenceItem.SliderPreference(
                        preference = settings.player.autoSkipCountdown,
                        title = stringResource(R.string.auto_skip_countdown_settings),
                        subtitle = stringResource(R.string.auto_skip_countdown_settings_des),
                        icon = painterResource(R.drawable.hourglass_24),
                        valueRange = 0..10,
                        enabled = autoSkipEnabled,
                    ),
                    Preference.PreferenceItem.MultiSelectListPreference(
                        preference = settings.player.autoSkipTypes,
                        title = stringResource(R.string.auto_skip_types_settings),
                        icon = painterResource(R.drawable.filter_alt_24px),
                        entries = SkipType.entries.associateWith { stringResource(it.res) },
                        enabled = autoSkipEnabled,
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.autoRotateEnabled,
                        title = stringResource(R.string.auto_rotate_video),
                        subtitle = stringResource(R.string.auto_rotate_video_desc),
                        icon = painterResource(R.drawable.screen_rotation_alt_24px),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.rotateButtonEnabled,
                        title = stringResource(R.string.rotate_video),
                        subtitle = stringResource(R.string.rotate_video_desc),
                        icon = painterResource(R.drawable.screen_rotation),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.previewBarEnabled,
                        enabled = isLayout(PHONE or EMULATOR),
                        title = stringResource(R.string.preview_seekbar),
                        subtitle = stringResource(R.string.preview_seekbar_desc),
                        icon = painterResource(R.drawable.picture_in_picture_center_24px),
                    ),
                    Preference.PreferenceItem.ListPreference(
                        preference = settings.player.videoSoftwareDecoding,
                        title = stringResource(R.string.software_decoding_video),
                        subtitle = stringResource(R.string.software_decoding_desc),
                        icon = painterResource(R.drawable.memory_24px),
                        entries = persistentMapOf(
                            SoftwareDecoding.Automatic to stringResource(R.string.automatic),
                            SoftwareDecoding.Hardware to stringResource(R.string.hardware_decoding),
                            SoftwareDecoding.SoftwareThenHardware to stringResource(R.string.software_decoding),
                            SoftwareDecoding.HardwareThenSoftware to stringResource(R.string.hardware_then_software_decoding),
                        )
                    ),
                    Preference.PreferenceItem.ListPreference(
                        preference = settings.player.audioSoftwareDecoding,
                        title = stringResource(R.string.software_decoding_audio),
                        subtitle = stringResource(R.string.software_decoding_audio_desc),
                        icon = painterResource(R.drawable.no_sound),
                        entries = persistentMapOf(
                            SoftwareDecoding.Automatic to stringResource(R.string.automatic),
                            SoftwareDecoding.Hardware to stringResource(R.string.hardware_decoding),
                            SoftwareDecoding.SoftwareThenHardware to stringResource(R.string.software_decoding),
                            SoftwareDecoding.HardwareThenSoftware to stringResource(R.string.hardware_then_software_decoding),
                        )
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.extraBrightnessEnabled,
                        title = stringResource(R.string.extra_brightness_settings),
                        subtitle = stringResource(R.string.extra_brightness_settings_des),
                        icon = painterResource(R.drawable.light_mode_24px),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.episodeSync,
                        title = stringResource(R.string.episode_sync_settings),
                        subtitle = stringResource(R.string.episode_sync_settings_des),
                        icon = painterResource(R.drawable.autorenew_24px)
                    ),
                ),
            ),
            Preference.PreferenceGroup(
                title = stringResource(R.string.pref_category_gestures),
                preferenceItems = persistentListOf(
                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.swipeHorizontalEnabled,
                        title = stringResource(R.string.swipe_to_seek_settings),
                        subtitle = stringResource(R.string.swipe_to_seek_settings_des),
                        icon = painterResource(R.drawable.swipe_24px),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.swipeVerticalEnabled,
                        title = stringResource(R.string.swipe_to_change_settings),
                        subtitle = stringResource(R.string.swipe_to_change_settings_des),
                        icon = painterResource(R.drawable.swipe_vertical_24px),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.doubleTapToSeekEnabled,
                        title = stringResource(R.string.double_tap_to_seek_settings),
                        subtitle = stringResource(R.string.double_tap_to_seek_settings_des),
                        icon = painterResource(R.drawable.touch_double_24px),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.doubleTapToPauseEnabled,
                        title = stringResource(R.string.double_tap_to_pause_settings),
                        subtitle = stringResource(R.string.double_tap_to_pause_settings_des),
                        icon = painterResource(R.drawable.touch_double_24px),
                    ),

                    Preference.PreferenceItem.SliderPreference(
                        preference = settings.player.doubleTapTime,
                        title = stringResource(R.string.double_tap_to_seek_amount_settings),
                        icon = painterResource(R.drawable.go_forward_30),
                        valueRange = 5..60,
                        //steps = 10,
                    ),
                )
            ),
            Preference.PreferenceGroup(
                title = stringResource(R.string.pref_category_android_tv),
                enabled = isLayout(TV or EMULATOR),
                preferenceItems = persistentListOf(
                    Preference.PreferenceItem.SliderPreference(
                        preference = settings.player.tvSeekOnTime,
                        title = stringResource(R.string.android_tv_interface_on_seek_settings),
                        subtitle = stringResource(R.string.android_tv_interface_on_seek_settings_summary),
                        icon = painterResource(R.drawable.go_forward_30),
                        valueRange = 5..60,
                        //steps = 10,
                    ),
                    Preference.PreferenceItem.SliderPreference(
                        preference = settings.player.tvSeekOffTime,
                        title = stringResource(R.string.android_tv_interface_off_seek_settings),
                        subtitle = stringResource(R.string.android_tv_interface_off_seek_settings_summary),
                        icon = painterResource(R.drawable.go_forward_30),
                        valueRange = 5..60,
                        //steps = 10,
                    ),
                )
            ),
            Preference.PreferenceGroup(
                title = stringResource(R.string.pref_category_player_layout),
                preferenceItems = persistentListOf(
                    Preference.PreferenceItem.ListPreference(
                        preference = settings.player.limitPlayerTitle,
                        title = stringResource(R.string.limit_title),
                        icon = painterResource(R.drawable.match_word_24px),
                        entries = integerArrayResource(R.array.limit_title_pref_values).zip(
                            stringArrayResource(R.array.limit_title_pref_names)
                        ).toMap()
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        enabled = isLayout(PHONE or EMULATOR),
                        preference = settings.player.hidePlayerControlNames,
                        icon = painterResource(R.drawable.visibility_off_24px),
                        title = stringResource(R.string.hide_player_control_names),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.showName,
                        icon = painterResource(R.drawable.label_24px),
                        title = stringResource(R.string.source_name),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.showMediaInfo,
                        icon = painterResource(R.drawable.movie_info_24px),
                        title = stringResource(R.string.video_info),
                    ),
                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.showResolution,
                        title = stringResource(R.string.resolution),
                        icon = painterResource(R.drawable.high_res_24px),
                    ),

                    // Unsure if we want to have MultiSelectListPreference or boolean
                    /*Preference.PreferenceItem.MultiSelectListPreference(
                        preference = settings.player.showPlayerInfo,
                        title = stringResource(R.string.limit_title_rez),
                        icon = painterResource(R.drawable.ic_baseline_text_format_24),
                        entries = persistentMapOf(
                            ShowPlayerInfo.Name to stringResource(R.string.source_name),
                            ShowPlayerInfo.Resolution to stringResource(R.string.resolution),
                            ShowPlayerInfo.VideoInfo to stringResource(R.string.video_info),
                        )
                    ), */
                )
            ),
            Preference.PreferenceGroup(
                title = stringResource(R.string.pref_category_cache),
                preferenceItems = persistentListOf(
                    Preference.PreferenceItem.SwitchPreference(
                        preference = settings.player.tunneledPlayback,
                        title = stringResource(R.string.tunneled_playback),
                        subtitle = stringResource(R.string.tunneled_playback_desc),
                        icon = painterResource(R.drawable.subway)
                    ),
                    Preference.PreferenceItem.ListPreference(
                        preference = settings.player.bufferDiskMB,
                        title = stringResource(R.string.video_buffer_disk_settings),
                        subtitle = "%s\n" + stringResource(R.string.video_disk_description),
                        icon = painterResource(R.drawable.hard_drive_24px),
                        entries = integerArrayResource(R.array.video_buffer_size_values).zip(
                            stringArrayResource(R.array.video_buffer_size_names)
                        ).toMap()
                    ),

                    Preference.PreferenceItem.ListPreference(
                        preference = settings.player.bufferRamMB,
                        title = stringResource(R.string.video_buffer_size_settings),
                        subtitle = "%s\n" + stringResource(R.string.video_ram_description),
                        icon = painterResource(R.drawable.memory_alt_24px),
                        entries = integerArrayResource(R.array.video_buffer_size_values).zip(
                            stringArrayResource(R.array.video_buffer_size_names)
                        ).toMap()
                    ),

                    Preference.PreferenceItem.ListPreference(
                        preference = settings.player.bufferTimeSec,
                        title = stringResource(R.string.video_buffer_length_settings),
                        subtitle = "%s\n" + stringResource(R.string.video_ram_description),
                        icon = painterResource(R.drawable.history_toggle_off_24px),
                        entries = integerArrayResource(R.array.video_buffer_length_values).zip(
                            stringArrayResource(R.array.video_buffer_length_names)
                        ).toMap()
                    ),

                    Preference.PreferenceItem.TextPreference(
                        icon = painterResource(R.drawable.ic_baseline_delete_outline_24),
                        title = stringResource(R.string.video_buffer_clear_settings),
                        subtitle = formatShortFileSize(LocalContext.current, cacheSize),
                        onClick = {
                            ioSafe {
                                cacheDir.deleteRecursively()
                                cacheCleared += 1
                            }
                        })
                )
            ),

            )
    }
}
