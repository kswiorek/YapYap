package org.yapyap.gui.media

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.focusable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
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
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.files.FileActions
import org.yapyap.gui.files.formatBytes
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.file.FileSource
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.attachment_open
import yapyap.composeapp.generated.resources.attachment_save_copy
import yapyap.composeapp.generated.resources.desc_lightbox_image

/** The image the lightbox shows: one, with no next or previous. */
data class LightboxImage(val name: String, val sizeBytes: Long, val source: FileSource)

/** Opens the lightbox on an image; provided by the view that hosts the overlay. */
val LocalOpenLightbox = staticCompositionLocalOf<(LightboxImage) -> Unit> { error("No lightbox provided") }

private val LightboxScrim = Color.Black.copy(alpha = 0.92f)

/** W22: the image fit to the window over a 92 % black scrim; Esc or a scrim click closes it. */
@Composable
fun Lightbox(
    image: LightboxImage,
    actions: FileActions,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }
    Box(
        modifier
            .fillMaxSize()
            .background(LightboxScrim)
            .onPreviewKeyEvent { event ->
                (event.key == Key.Escape).also { if (it) onClose() }
            }
            .focusRequester(focus)
            .focusable()
            .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { onClose() },
    ) {
        Column(Modifier.fillMaxSize().padding(24.dp), verticalArrangement = Arrangement.spacedBy(16.dp)) {
            AsyncImage(
                model = image.source,
                contentDescription = stringResource(Res.string.desc_lightbox_image, image.name),
                imageLoader = LocalYapImageLoader.current,
                contentScale = ContentScale.Inside,
                modifier = Modifier
                    .weight(1f)
                    .fillMaxSize()
                    .clickable(interactionSource = remember { MutableInteractionSource() }, indication = null) { },
            )
            Row(
                Modifier.align(Alignment.CenterHorizontally),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(image.name, style = yapType.bodyMdMedium.copy(color = colors.textStrong), maxLines = 1)
                BasicText(formatBytes(image.sizeBytes), style = yapType.bodySm.copy(color = colors.textMuted))
                YapButton(
                    stringResource(Res.string.attachment_open),
                    onClick = { actions.open(image.source) },
                    variant = YapButtonVariant.Secondary,
                    compact = true,
                )
                YapButton(
                    stringResource(Res.string.attachment_save_copy),
                    onClick = { actions.saveCopy(image.source, image.name) },
                    variant = YapButtonVariant.Secondary,
                    compact = true,
                )
            }
        }
    }
}
