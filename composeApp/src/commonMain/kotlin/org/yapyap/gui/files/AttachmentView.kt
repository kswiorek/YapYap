package org.yapyap.gui.files

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import coil3.compose.AsyncImagePainter
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Download
import compose.icons.fontawesomeicons.solid.FileAlt
import compose.icons.fontawesomeicons.solid.FolderOpen
import compose.icons.fontawesomeicons.solid.Times
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.markdown.highlighted
import org.yapyap.gui.media.AnimatedImage
import org.yapyap.gui.media.LightboxMedia
import org.yapyap.gui.media.LocalOpenLightbox
import org.yapyap.gui.media.LocalYapImageLoader
import org.yapyap.gui.media.MediaKind
import org.yapyap.gui.media.VideoPlayer
import org.yapyap.gui.media.VideoPoster
import org.yapyap.gui.media.decodedImageSize
import org.yapyap.gui.media.keepDecodedImageSize
import org.yapyap.gui.media.mediaKind
import org.yapyap.gui.media.videoPlaybackAvailable
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.runtime.message.SearchTerms
import org.yapyap.protocol.envelopes.MessageAttachment
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.attachment_cancel
import yapyap.composeapp.generated.resources.attachment_download
import yapyap.composeapp.generated.resources.attachment_failed
import yapyap.composeapp.generated.resources.attachment_no_space
import yapyap.composeapp.generated.resources.attachment_open
import yapyap.composeapp.generated.resources.attachment_receiving
import yapyap.composeapp.generated.resources.attachment_requesting
import yapyap.composeapp.generated.resources.attachment_save_copy
import yapyap.composeapp.generated.resources.attachment_unavailable
import yapyap.composeapp.generated.resources.attachment_waiting_source
import yapyap.composeapp.generated.resources.desc_attachment
import yapyap.composeapp.generated.resources.desc_image_preview
import yapyap.composeapp.generated.resources.desc_video_preview

val InlineImageMaxWidth = 400.dp
val InlineImageMaxHeight = 300.dp


/** One attachment of a message, drawn from what this device has of the file (docs/modules/gui/11-files-and-embeds.md §3). */
@Composable
fun AttachmentView(
    attachment: MessageAttachment,
    onError: (String) -> Unit,
    modifier: Modifier = Modifier,
    /** The words of the search this message was found by; they are marked in the file name. */
    highlight: SearchTerms? = null,
) {
    val files = LocalFilesController.current
    val fileId = attachment.fileId
    DisposableEffect(fileId) {
        files.watch(fileId)
        onDispose { files.unwatch(fileId) }
    }
    val states by files.states.collectAsState()
    val state = states[fileId]
    val actions = rememberFileActions(onError)
    var decodeFailed by remember(fileId) { mutableStateOf(false) }
    val kind = when {
        decodeFailed -> MediaKind.Other
        else -> mediaKind(attachment.mimeType).let { if (it == MediaKind.Video && !videoPlaybackAvailable()) MediaKind.Other else it }
    }
    when (val presentation = attachmentPresentation(state, kind)) {
        is AttachmentPresentation.Media -> InlineMedia(
            attachment = attachment,
            source = presentation.source,
            kind = presentation.kind,
            actions = actions,
            onDecodeFailed = { decodeFailed = true },
            highlight = highlight,
            modifier = modifier,
        )

        is AttachmentPresentation.Card -> FileCard(
            attachment = attachment,
            presentation = presentation,
            highlight = highlight,
            onAction = { action ->
                when (action) {
                    CardAction.Open -> presentation.source?.let { actions.open(it, attachment) }
                    CardAction.SaveCopy -> presentation.source?.let { actions.saveCopy(it, attachment) }
                    CardAction.Download -> files.download(fileId)
                    CardAction.Cancel -> files.cancel(fileId)
                }
            },
            modifier = modifier,
        )
    }
}

/**
 * An image, GIF or video in the message. Images and GIFs open the lightbox on click; a GIF plays
 * on its own with no controls. A video shows its first frame behind a play button ([VideoPoster]);
 * the player that plays it is only built once the user clicks. When the message carries the
 * picture's size, the box has its final size from the first frame, before anything is decoded.
 */
@Composable
private fun InlineMedia(
    attachment: MessageAttachment,
    source: FileSource,
    kind: MediaKind,
    actions: FileActions,
    onDecodeFailed: () -> Unit,
    highlight: SearchTerms?,
    modifier: Modifier = Modifier,
) {
    val openLightbox = LocalOpenLightbox.current
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    val boxed = Modifier.widthIn(max = InlineImageMaxWidth).heightIn(max = InlineImageMaxHeight)
        .clip(RoundedCornerShape(YapRadius.sm))
    val density = LocalDensity.current.density
    val knownSize = attachment.mediaSize ?: decodedImageSize(source)
    val reserved = knownSize?.let { size ->
        boxed.size(reservedImageBox(size, density, InlineImageMaxWidth, InlineImageMaxHeight))
    } ?: boxed
    val fallbackAspect = attachment.mediaSize?.aspect
    val openFull = { startAt: Float ->
        val media = LightboxMedia(attachment.fileName, attachment.mimeType, attachment.totalBytes, source, kind, startAt)
        openLightbox(media)
    }
    var playing by remember(source) { mutableStateOf(false) }
    Box(modifier.clip(RoundedCornerShape(YapRadius.sm)).hoverable(hover)) {
        when (kind) {
            MediaKind.Image -> AsyncImage(
                model = source,
                contentDescription = stringResource(Res.string.desc_image_preview, attachment.fileName),
                imageLoader = LocalYapImageLoader.current,
                contentScale = ContentScale.Inside,
                onState = { state ->
                    when (state) {
                        is AsyncImagePainter.State.Error -> onDecodeFailed()
                        is AsyncImagePainter.State.Success ->
                            if (attachment.mediaSize == null) keepDecodedImageSize(source, state.painter.intrinsicSize)

                        is AsyncImagePainter.State.Empty,
                        is AsyncImagePainter.State.Loading -> Unit
                    }
                },
                modifier = reserved.clickable { openFull(0f) },
            )

            MediaKind.Animated -> AnimatedImage(
                source = source,
                contentDescription = stringResource(Res.string.desc_image_preview, attachment.fileName),
                contentScale = ContentScale.Inside,
                onError = onDecodeFailed,
                modifier = reserved.clickable { openFull(0f) },
            )

            MediaKind.Video -> if (playing) {
                VideoPlayer(
                    source = source,
                    onError = onDecodeFailed,
                    onFullView = { position ->
                        playing = false
                        openFull(position)
                    },
                    modifier = boxed,
                    fallbackAspect = fallbackAspect,
                )
            } else {
                VideoPoster(
                    source = source,
                    contentDescription = stringResource(Res.string.desc_video_preview, attachment.fileName),
                    onPlay = { playing = true },
                    onError = onDecodeFailed,
                    modifier = boxed,
                    fallbackAspect = fallbackAspect,
                )
            }

            MediaKind.Other -> Unit
        }
        // A playing video keeps its own control bar; the info panel would cover it.
        if (hovered && !playing) {
            MediaHoverPanel(attachment, source, actions, highlight, Modifier.align(Alignment.TopEnd))
        }
    }
}

@Composable
private fun MediaHoverPanel(
    attachment: MessageAttachment,
    source: FileSource,
    actions: FileActions,
    highlight: SearchTerms?,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    Column(
        modifier.padding(6.dp)
            .clip(RoundedCornerShape(YapRadius.sm))
            .background(colors.bgApp.copy(alpha = 0.85f))
            .padding(8.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        BasicText(
            highlighted(attachment.fileName, highlight, colors),
            style = yapType.bodySmMedium.copy(color = colors.textStrong),
            maxLines = 1,
        )
        BasicText(formatBytes(attachment.totalBytes), style = yapType.bodyXs.copy(color = colors.textMuted))
        Row(horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            YapIconButton(
                icon = FontAwesomeIcons.Solid.FolderOpen,
                contentDescription = stringResource(Res.string.attachment_open),
                onClick = { actions.open(source, attachment) },
                size = 16.dp,
                tint = colors.textStrong,
            )
            YapIconButton(
                icon = FontAwesomeIcons.Solid.Download,
                contentDescription = stringResource(Res.string.attachment_save_copy),
                onClick = { actions.saveCopy(source, attachment) },
                size = 16.dp,
                tint = colors.textStrong,
            )
        }
    }
}

@Composable
private fun FileCard(
    attachment: MessageAttachment,
    presentation: AttachmentPresentation.Card,
    highlight: SearchTerms?,
    onAction: (CardAction) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    Row(
        modifier
            .fillMaxWidth()
            .widthIn(max = InlineImageMaxWidth)
            .clip(RoundedCornerShape(YapRadius.sm))
            .background(colors.bgRaised)
            .padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier
                .clip(RoundedCornerShape(YapRadius.sm))
                .background(colors.bgAccent)
                .padding(10.dp),
        ) {
            Icon(
                FontAwesomeIcons.Solid.FileAlt,
                stringResource(Res.string.desc_attachment),
                Modifier.size(20.dp),
                colors.textDefault,
            )
        }
        Column(Modifier.padding(start = 12.dp).weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            BasicText(
                highlighted(attachment.fileName, highlight, colors),
                style = yapType.bodySmMedium.copy(color = colors.textDefault),
            )
            BasicText(formatBytes(attachment.totalBytes), style = yapType.bodyXs.copy(color = colors.textMuted))
            CardStatusLine(presentation.status)
        }
        Row(Modifier.padding(start = 8.dp), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            presentation.actions.forEach { action ->
                YapIconButton(
                    icon = cardActionIcon(action),
                    contentDescription = cardActionLabel(action),
                    onClick = { onAction(action) },
                    size = 15.dp,
                    tint = if (action == CardAction.Cancel) colors.danger else colors.iconDefault,
                )
            }
        }
    }
}

@Composable
private fun CardStatusLine(status: CardStatus) {
    val colors = yapColors
    when (status) {
        CardStatus.None -> Unit
        is CardStatus.Receiving -> {
            val fraction = if (status.totalBytes > 0) status.receivedBytes.toFloat() / status.totalBytes else 0f
            LinearProgressIndicator(
                progress = { fraction.coerceIn(0f, 1f) },
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                color = colors.brand,
                trackColor = colors.modSubtle,
            )
            val progress = stringResource(
                Res.string.attachment_receiving,
                formatBytes(status.receivedBytes),
                formatBytes(status.totalBytes),
            )
            StatusText(if (status.stalled) "$progress · ${stringResource(Res.string.attachment_waiting_source)}" else progress)
        }

        CardStatus.Requesting -> {
            LinearProgressIndicator(
                modifier = Modifier.fillMaxWidth().padding(top = 4.dp),
                color = colors.brand,
                trackColor = colors.modSubtle,
            )
            StatusText(stringResource(Res.string.attachment_requesting))
        }

        CardStatus.Unavailable -> StatusText(stringResource(Res.string.attachment_unavailable))
        CardStatus.NoSpace -> StatusText(stringResource(Res.string.attachment_no_space), isError = true)
        CardStatus.Failed -> StatusText(stringResource(Res.string.attachment_failed), isError = true)
    }
}

@Composable
private fun StatusText(text: String, isError: Boolean = false) {
    val colors = yapColors
    BasicText(text, style = yapType.bodyXs.copy(color = if (isError) colors.danger else colors.textMuted))
}

@Composable
private fun cardActionLabel(action: CardAction): String = stringResource(
    when (action) {
        CardAction.Open -> Res.string.attachment_open
        CardAction.SaveCopy -> Res.string.attachment_save_copy
        CardAction.Download -> Res.string.attachment_download
        CardAction.Cancel -> Res.string.attachment_cancel
    },
)

private fun cardActionIcon(action: CardAction): ImageVector = when (action) {
    CardAction.Open -> FontAwesomeIcons.Solid.FolderOpen
    CardAction.SaveCopy, CardAction.Download -> FontAwesomeIcons.Solid.Download
    CardAction.Cancel -> FontAwesomeIcons.Solid.Times
}
