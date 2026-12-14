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
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Download
import compose.icons.fontawesomeicons.solid.FolderOpen
import compose.icons.fontawesomeicons.solid.Times
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.BackPressHandler
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.files.FileActions
import org.yapyap.gui.files.formatBytes
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.file.FileSource
import yapyap.composeapp.generated.resources.Res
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
 * outside the media closes it. A video plays here with its controls.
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
    LaunchedEffect(Unit) { focus.requestFocus() }
    BackPressHandler(onBack = onClose)
    Box(
        modifier
            .fillMaxSize()
            .background(colors.scrimStrong)
            .onPreviewKeyEvent { event ->
                (event.key == Key.Escape).also { if (it) onClose() }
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
            Box(Modifier.weight(1f).fillMaxWidth(), contentAlignment = Alignment.Center) {
                LightboxContent(media)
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
        Box(Modifier.align(Alignment.TopEnd).padding(16.dp)) {
            YapIconButton(
                FontAwesomeIcons.Solid.Times,
                stringResource(Res.string.desc_close_lightbox),
                onClose,
                size = 20.dp,
                tint = colors.textStrong,
            )
        }
    }
}

@Composable
private fun LightboxContent(media: LightboxMedia) {
    val swallow = Modifier.clickable(interactionSource = null, indication = null) { }
    when (media.kind) {
        MediaKind.Video -> VideoPlayer(
            source = media.source,
            // A video that played inline but not here is rare; the bar below still opens it.
            onError = {},
            startAt = media.startAt,
            modifier = swallow,
        )

        MediaKind.Animated -> AnimatedImage(
            source = media.source,
            contentDescription = stringResource(Res.string.desc_lightbox_image, media.name),
            contentScale = ContentScale.Fit,
            onError = {},
            modifier = swallow,
        )

        MediaKind.Image, MediaKind.Other -> AsyncImage(
            model = media.source,
            contentDescription = stringResource(Res.string.desc_lightbox_image, media.name),
            imageLoader = LocalYapImageLoader.current,
            contentScale = ContentScale.Fit,
            modifier = swallow,
        )
    }
}
