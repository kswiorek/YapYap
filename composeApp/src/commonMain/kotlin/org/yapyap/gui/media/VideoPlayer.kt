package org.yapyap.gui.media

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Expand
import compose.icons.fontawesomeicons.solid.Pause
import compose.icons.fontawesomeicons.solid.Play
import compose.icons.fontawesomeicons.solid.VolumeMute
import compose.icons.fontawesomeicons.solid.VolumeUp
import io.github.kdroidfilter.composemediaplayer.InitialPlayerState
import io.github.kdroidfilter.composemediaplayer.VideoPlayerState
import io.github.kdroidfilter.composemediaplayer.VideoPlayerSurface
import io.github.kdroidfilter.composemediaplayer.createVideoPlayerState
import kotlinx.coroutines.flow.first
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.file.FileSource
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.desc_video_full_view
import yapyap.composeapp.generated.resources.desc_video_mute
import yapyap.composeapp.generated.resources.desc_video_pause
import yapyap.composeapp.generated.resources.desc_video_play
import yapyap.composeapp.generated.resources.desc_video_unmute
import kotlin.math.abs

/** The player's position scale: `sliderPos` and `seekTo` run from 0 to this. */
const val VIDEO_POSITION_MAX = 1000f

/** Below this width the control bar drops the time text, so the buttons keep their room. */
private val TIME_TEXT_MIN_WIDTH = 220.dp

/** A player shape this far from the header's is the player's stale 16:9 default. */
private const val SHAPE_TOLERANCE = 0.02f

/**
 * A light video player: the picture, a click to play or pause, and a control bar shown while
 * hovered or paused (play/pause, position, time, mute and, when [onFullView] is set, full view).
 * It opens [source] when composed and releases the native player when it leaves composition.
 * [startAt] seeks there once the media is open (0..[VIDEO_POSITION_MAX]); [onError] fires once
 * if the player cannot open or decode it. [fallbackAspect] is the shape the message gave, used
 * until the header is read.
 */
@Composable
fun VideoPlayer(
    source: FileSource,
    onError: () -> Unit,
    modifier: Modifier = Modifier,
    startAt: Float = 0f,
    onFullView: ((position: Float) -> Unit)? = null,
    fallbackAspect: Float? = null,
) {
    val state = remember(source) { createVideoPlayerState() }
    DisposableEffect(state) { onDispose { state.dispose() } }
    val currentOnError by rememberUpdatedState(onError)
    RememberVideoShape(source)
    LaunchedEffect(state) {
        state.openUri(source.playerUri(), InitialPlayerState.PLAY)
        snapshotFlow { state.hasMedia }.first { it }
        if (startAt > 0f) state.seekTo(startAt)
        // The player reads the video's size once, as it opens; when the decoder had not reported it
        // yet, it keeps 16:9 and scales every frame to that. Opening it again reads the size it now has.
        val frame = videoShape(source)?.frameAspect ?: return@LaunchedEffect
        if (abs(state.aspectRatio - frame) / frame > SHAPE_TOLERANCE) {
            val position = state.sliderPos
            state.openUri(source.playerUri(), InitialPlayerState.PLAY)
            snapshotFlow { state.hasMedia }.first { it }
            if (position > 0f) state.seekTo(position)
        }
    }
    LaunchedEffect(state) {
        snapshotFlow { state.error }.first { it != null }
        currentOnError()
    }
    // Sized to the video's shape as shown, from its header, as the poster is: callers cap the size,
    // and height first keeps a fixed height with the video's width.
    Box(
        modifier
            .aspectRatio(
                videoAspect(source)
                    ?: fallbackAspect
                    ?: state.aspectRatio.takeIf { state.hasMedia && it.isFinite() && it > 0f }
                    ?: DEFAULT_VIDEO_ASPECT,
                matchHeightConstraintsFirst = true,
            )
            .background(Color.Black),
    ) {
        // FillBounds: the picture fills the box even while the player reports a stale shape. The
        // controls sit outside the surface, so a turned picture does not turn them.
        VideoPlayerSurface(
            playerState = state,
            contentScale = ContentScale.FillBounds,
            modifier = Modifier.turned(videoShape(source)?.quarterTurns ?: 0),
        )
        VideoControls(state, onFullView)
    }
}

/**
 * Fills the parent with the content turned [quarterTurns] clockwise. A quarter or three-quarter
 * turn lays the content out with width and height swapped, so once turned it covers the parent.
 */
fun Modifier.turned(quarterTurns: Int): Modifier {
    val turns = quarterTurns.mod(4)
    val laidOut = if (turns % 2 == 0) {
        fillMaxSize()
    } else {
        layout { measurable, constraints ->
            val width = constraints.maxWidth
            val height = constraints.maxHeight
            val placeable = measurable.measure(Constraints.fixed(height, width))
            layout(width, height) { placeable.place((width - height) / 2, (height - width) / 2) }
        }
    }
    return if (turns == 0) laidOut else laidOut.graphicsLayer { rotationZ = 90f * turns }
}

@Composable
private fun VideoControls(state: VideoPlayerState, onFullView: ((Float) -> Unit)?) {
    val colors = yapColors
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    Box(
        Modifier.fillMaxSize()
            .hoverable(hover)
            .clickable(interactionSource = null, indication = null) {
                if (state.isPlaying) state.pause() else state.play()
            },
    ) {
        if (!state.isPlaying && !state.isLoading) {
            Box(
                Modifier.align(Alignment.Center).size(56.dp).clip(CircleShape)
                    .background(Color.Black.copy(alpha = 0.6f)),
                contentAlignment = Alignment.Center,
            ) {
                Icon(
                    FontAwesomeIcons.Solid.Play,
                    stringResource(Res.string.desc_video_play),
                    Modifier.size(22.dp),
                    Color.White
                )
            }
        }
        if (hovered || !state.isPlaying) {
            // The seek bar has its own full-width row, so a narrow (portrait) video keeps a usable bar.
            BoxWithConstraints(
                Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                    .background(Color.Black.copy(alpha = 0.6f))
                    // Clicks on the bar stay on the bar instead of toggling playback underneath.
                    .clickable(interactionSource = null, indication = null) { }
                    .padding(horizontal = 6.dp),
            ) {
                val showTime = maxWidth >= TIME_TEXT_MIN_WIDTH
                Column {
                    Slider(
                        value = state.sliderPos,
                        onValueChange = { state.seekStart(it) },
                        onValueChangeFinished = { state.seekFinished() },
                        valueRange = 0f..VIDEO_POSITION_MAX,
                        colors = SliderDefaults.colors(
                            thumbColor = colors.brand,
                            activeTrackColor = colors.brand,
                            inactiveTrackColor = Color.White.copy(alpha = 0.3f),
                        ),
                        modifier = Modifier.fillMaxWidth().height(20.dp),
                    )
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        YapIconButton(
                            if (state.isPlaying) FontAwesomeIcons.Solid.Pause else FontAwesomeIcons.Solid.Play,
                            stringResource(if (state.isPlaying) Res.string.desc_video_pause else Res.string.desc_video_play),
                            onClick = { if (state.isPlaying) state.pause() else state.play() },
                            size = 14.dp,
                            tint = Color.White,
                        )
                        if (showTime) {
                            BasicText(
                                "${state.positionText} / ${state.durationText}",
                                style = yapType.bodyXs.copy(color = Color.White),
                                maxLines = 1,
                                modifier = Modifier.padding(horizontal = 6.dp),
                            )
                        }
                        Spacer(Modifier.weight(1f))
                        val muted = state.volume == 0f
                        YapIconButton(
                            if (muted) FontAwesomeIcons.Solid.VolumeMute else FontAwesomeIcons.Solid.VolumeUp,
                            stringResource(if (muted) Res.string.desc_video_unmute else Res.string.desc_video_mute),
                            onClick = { state.volume = if (muted) 1f else 0f },
                            size = 14.dp,
                            tint = Color.White,
                        )
                        if (onFullView != null) {
                            YapIconButton(
                                FontAwesomeIcons.Solid.Expand,
                                stringResource(Res.string.desc_video_full_view),
                                onClick = {
                                    state.pause()
                                    onFullView(state.sliderPos)
                                },
                                size = 14.dp,
                                tint = Color.White,
                            )
                        }
                    }
                }
            }
        }
    }
}
