package com.lagradost.cloudstream3.kloud

import android.app.Activity
import android.app.AlertDialog
import android.graphics.Color
import android.widget.Button
import android.widget.LinearLayout
import android.widget.Toast
import com.lagradost.cloudstream3.R
import com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment
import com.lagradost.cloudstream3.ui.subtitles.SubtitlesFragment.Companion.saveStyle

/**
 * Kloud quick subtitle styling: size scale, bold, background,
 * text color. Writes the same SaveCaptionStyle the full
 * subtitle settings screen uses, so both stay in sync.
 * Full options remain in Settings -> Subtitles.
 */
object KloudSubtitleStyle {

    fun summary(): String {
        val style = SubtitlesFragment.getCurrentSavedStyle()
        val size = style.fixedTextSize?.let { "${it.toInt()}sp" } ?: "default size"
        val color = if (style.foregroundColor == Color.YELLOW) {
            "yellow"
        } else {
            "white"
        }
        val bold = if (style.bold) ", bold" else ""
        val bg = if (style.backgroundColor != Color.TRANSPARENT) {
            ", background"
        } else {
            ""
        }
        return "$size, $color$bold$bg — tap to change"
    }

    fun showDialog(activity: Activity) {
        var style = SubtitlesFragment.getCurrentSavedStyle()

        val sizes = listOf<Float?>(null, 20f, 25f, 30f, 36f)
        val sizeNames = listOf(
            "Default", "Small (20sp)", "Medium (25sp)",
            "Large (30sp)", "Extra large (36sp)"
        )

        lateinit var sizeButton: Button
        lateinit var boldButton: Button
        lateinit var bgButton: Button
        lateinit var colorButton: Button

        fun refresh() {
            val sizeIndex = sizes.indexOfFirst {
                it == style.fixedTextSize
            }.takeIf { it >= 0 } ?: 0
            sizeButton.text = "Text size: ${sizeNames[sizeIndex]}"
            boldButton.text = "Bold: ${if (style.bold) "On" else "Off"}"
            bgButton.text = "Background: " +
                if (style.backgroundColor != Color.TRANSPARENT) {
                    "On"
                } else {
                    "Off"
                }
            colorButton.text = "Text color: " +
                if (style.foregroundColor == Color.YELLOW) {
                    "Yellow"
                } else {
                    "White"
                }
        }

        fun rowButton(onClick: () -> Unit): Button =
            Button(activity).apply {
                isFocusable = true
                setOnClickListener {
                    onClick()
                    refresh()
                }
            }

        sizeButton = rowButton {
            val current = sizes.indexOfFirst {
                it == style.fixedTextSize
            }.takeIf { it >= 0 } ?: 0
            style = style.copy(
                fixedTextSize = sizes[(current + 1) % sizes.size]
            )
        }
        boldButton = rowButton {
            style = style.copy(bold = !style.bold)
        }
        bgButton = rowButton {
            style = style.copy(
                backgroundColor = if (
                    style.backgroundColor == Color.TRANSPARENT
                ) {
                    Color.argb(160, 0, 0, 0)
                } else {
                    Color.TRANSPARENT
                }
            )
        }
        colorButton = rowButton {
            style = style.copy(
                foregroundColor = if (
                    style.foregroundColor == Color.YELLOW
                ) {
                    Color.WHITE
                } else {
                    Color.YELLOW
                }
            )
        }

        val container = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
            addView(sizeButton)
            addView(boldButton)
            addView(bgButton)
            addView(colorButton)
        }
        refresh()

        AlertDialog.Builder(activity, R.style.AlertDialogCustom)
            .setTitle("Subtitle style")
            .setMessage("Tap a row to change it, then Save.")
            .setView(container)
            .setPositiveButton("Save") { _, _ ->
                activity.saveStyle(style)
                SubtitlesFragment.applyStyleEvent.invoke(style)
                Toast.makeText(
                    activity, "Subtitle style saved", Toast.LENGTH_SHORT
                ).show()
            }
            .setNegativeButton("Cancel", null)
            .show()
        sizeButton.requestFocus()
    }
}
