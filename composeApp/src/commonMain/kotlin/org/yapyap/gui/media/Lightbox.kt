package org.yapyap.gui.media

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.isCtrlPressed
import androidx.compose.ui.input.key.isMetaPressed
import androidx.compose.ui.input.key.isShiftPressed
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Copy
import compose.icons.fontawesomeicons.solid.Download
import compose.icons.fontawesomeicons.solid.FolderOpen
import compose.icons.fontawesomeicons.solid.Times
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.BackPressHandler
import org.yapyap.gui.components.SystemBars
import org.yapyap.gui.components.PictureButton
import org.yapyap.gui.components.TurnButtons
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.pictureDisc
import org.yapyap.gui.components.swallowTaps
import org.yapyap.gui.files.FileActions
import org.yapyap.gui.files.formatBytes
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.file.FileSource
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.attachment_copy_image
import yapyap.composeapp.generated.resources.attachment_open
import yapyap.composeapp.generated.resources.attachment_save_copy
import yapyap.composeapp.generated.resources.desc_close_lightbox
import yapyap.composeapp.generated.resources.desc_lightbox_image

/**
 * What the lightbox shows: one image, GIF or video, with no next or previous. A video starts at
 * [startAt] (0..[VIDEO_POSITION_MAX]), where its inline player was.
 */
data class LightboxMedia(
    val name: String,
    val mimeType: String?,
    val sizeBytes: Long,
    val source: FileSource,
    val kind: MediaKind,
    val startAt: Float = 0f,
)

/** Opens the lightbox; provided by the view that hosts the overlay. */
val LocalOpenLightbox = staticCompositionLocalOf<(LightboxMedia) -> Unit> { error("No lightbox provided") }

/**
 * W22: the media fit to the window over a 92 % black scrim; Esc, the close button or a click
 * outside the media closes it. A video plays here with its controls. An image or GIF zooms: pinch, double tap,
 * the scroll wheel or `+`, `-` and `0`, and pans by dragging once zoomed. It also turns by 90 degrees: two buttons, or `R` and
 * Shift+`R`.
 */
@Composable
fun Lightbox(
    media: LightboxMedia,
    actions: FileActions,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    val focus = remember { FocusRequester() }
    val zoomable = media.kind != MediaKind.Video
    var turn by remember(media) { mutableStateOf(Turn.None) }
    val zoom = remember(media, turn) { ZoomState() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    BackPressHandler(onBack = onClose)
    SystemBars(colors.scrimStrong, colors.scrimStrong)
    Box(
        modifier
            .fillMaxSize()
            .background(colors.scrimStrong)
            .onPreviewKeyEvent { event ->
                if (event.key == Key.Escape) {
                    onClose()
                    return@onPreviewKeyEvent true
                }
                if (!zoomable) return@onPreviewKeyEvent false
                if (event.key == Key.R && !event.isCtrlPressed && !event.isMetaPressed) {
                    if (event.type == KeyEventType.KeyDown) turn = turn.next(clockwise = !event.isShiftPressed)
                    return@onPreviewKeyEvent true
                }
                val step = when (event.key) {
                    Key.Equals, Key.Plus, Key.NumPadAdd -> KEY_ZOOM_STEP
                    Key.Minus, Key.NumPadSubtract -> 1 / KEY_ZOOM_STEP
                    Key.Zero, Key.NumPad0 -> 0f
                    else -> return@onPreviewKeyEvent false
                }
                if (event.type == KeyEventType.KeyDown) if (step == 0f) zoom.reset() else zoom.zoomBy(step)
                true
            }
            .focusRequester(focus)
            .focusable()
            .clickable(interactionSource = null, indication = null, onClick = onClose),
    ) {
        Column(
            Modifier.fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            // Only the media itself swallows clicks: a click anywhere around it closes the lightbox.
            Box(
                Modifier.weight(1f).fillMaxWidth().clipToBounds()
                    .then(
                        if (zoomable) {
                            Modifier.zoomViewport(
                                zoom,
                                onTap = { if (!zoom.isZoomed && !zoom.isOnContent(it)) onClose() },
                            )
                        } else {
                            Modifier
                        },
                    ),
                contentAlignment = Alignment.Center,
            ) {
                LightboxContent(media, if (zoomable) Modifier.zoomed(zoom).turned(turn) else Modifier.swallowTaps())
            }
            Row(
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // A long name gives way, so the buttons stay on a phone's screen.
                BasicText(
                    media.name,
                    style = yapType.bodyMdMedium.copy(color = colors.textStrong),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                BasicText(formatBytes(media.sizeBytes), style = yapType.bodySm.copy(color = colors.textMuted))
                YapButton(
                    stringResource(Res.string.attachment_open),
                    onClick = { actions.open(media.source, media.name, media.mimeType) },
                    variant = YapButtonVariant.Secondary,
                    compact = true,
                    icon = FontAwesomeIcons.Solid.FolderOpen,
                )
                YapButton(
                    stringResource(Res.string.attachment_save_copy),
                    onClick = { actions.saveCopy(media.source, media.name, media.mimeType) },
                    variant = YapButtonVariant.Secondary,
                    compact = true,
                    icon = FontAwesomeIcons.Solid.Download,
                )
            }
        }
        Row(
            Modifier.align(Alignment.TopEnd).padding(16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (media.kind.isImage) {
                PictureButton(
                    FontAwesomeIcons.Solid.Copy,
                    stringResource(Res.string.attachment_copy_image),
                    onClick = { actions.copyImage(media.source, media.name, media.mimeType) },
                    size = 20.dp,
                )
            }
            if (zoomable) TurnButtons({ turn = turn.next(it) }, Modifier.pictureDisc(), 20.dp, Color.White)
            PictureButton(FontAwesomeIcons.Solid.Times, stringResource(Res.string.desc_close_lightbox), onClose, size = 20.dp)
        }
    }
}

@Composable
private fun LightboxContent(media: LightboxMedia, modifier: Modifier) {
    when (media.kind) {
        MediaKind.Video -> VideoPlayer(
            source = media.source,
            // A video that played inline but not here is rare; the bar below still opens it.
            onError = {},
            startAt = media.startAt,
            modifier = modifier,
        )

        MediaKind.Animated -> AnimatedImage(
            source = media.source,
            contentDescription = stringResource(Res.string.desc_lightbox_image, media.name),
            contentScale = ContentScale.Fit,
            onError = {},
            modifier = modifier,
        )

        MediaKind.Image, MediaKind.Other -> AsyncImage(
            model = media.source,
            contentDescription = stringResource(Res.string.desc_lightbox_image, media.name),
            imageLoader = LocalYapImageLoader.current,
            contentScale = ContentScale.Fit,
            modifier = modifier,
        )
    }
}
