package org.yapyap.gui.components

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.prefs.StreamFrameRate
import org.yapyap.gui.prefs.StreamPriority
import org.yapyap.gui.prefs.StreamResolution
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.call_share_fps
import yapyap.composeapp.generated.resources.call_share_fps_source
import yapyap.composeapp.generated.resources.call_share_priority_detail
import yapyap.composeapp.generated.resources.call_share_priority_motion
import yapyap.composeapp.generated.resources.call_share_source

/** A screen share's size as a label: its height in pixels, or "Source" for the screen's own size. */
@Composable
fun streamResolutionLabel(resolution: StreamResolution): String = when (resolution) {
    StreamResolution.P360 -> "360p"
    StreamResolution.P480 -> "480p"
    StreamResolution.P720 -> "720p"
    StreamResolution.P1080 -> "1080p"
    StreamResolution.P1440 -> "1440p"
    StreamResolution.SOURCE -> stringResource(Res.string.call_share_source)
}

/** A video's frame rate as a label, or "Source fps" for as often as the screen draws. */
@Composable
fun streamFrameRateLabel(frameRate: StreamFrameRate): String =
    frameRate.fps?.let { stringResource(Res.string.call_share_fps, it) } ?: stringResource(Res.string.call_share_fps_source)

/** The video sizes as chips, one selected. */
@Composable
fun StreamResolutionChips(selected: StreamResolution, onSelect: (StreamResolution) -> Unit, modifier: Modifier = Modifier) {
    YapChipChoice(
        options = StreamResolution.entries.map { streamResolutionLabel(it) to it },
        selected = selected,
        onSelect = onSelect,
        modifier = modifier,
    )
}

/** The video frame rates as chips, one selected. */
@Composable
fun StreamFrameRateChips(selected: StreamFrameRate, onSelect: (StreamFrameRate) -> Unit, modifier: Modifier = Modifier) {
    YapChipChoice(
        options = StreamFrameRate.entries.map { streamFrameRateLabel(it) to it },
        selected = selected,
        onSelect = onSelect,
        modifier = modifier,
    )
}

/** What a screen share keeps when it can't have both, a sharp picture or smooth movement, as chips, one selected. */
@Composable
fun StreamPriorityChips(selected: StreamPriority, onSelect: (StreamPriority) -> Unit, modifier: Modifier = Modifier) {
    YapChipChoice(
        options = listOf(
            stringResource(Res.string.call_share_priority_detail) to StreamPriority.DETAIL,
            stringResource(Res.string.call_share_priority_motion) to StreamPriority.MOTION,
        ),
        selected = selected,
        onSelect = onSelect,
        modifier = modifier,
    )
}
