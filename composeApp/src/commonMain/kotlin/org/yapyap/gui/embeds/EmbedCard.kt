package org.yapyap.gui.embeds

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Times
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.YapTooltip
import org.yapyap.gui.files.InlineImageMaxHeight
import org.yapyap.gui.files.InlineImageMaxWidth
import org.yapyap.gui.media.WebImage
import org.yapyap.gui.screens.shell.openUrl
import org.yapyap.gui.components.YapLinkShape
import org.yapyap.gui.components.yapClickable
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.desc_embed_image
import yapyap.composeapp.generated.resources.embed_hide

private const val LARGE_IMAGE_MIN_WIDTH = 400
private val ThumbnailSize = 80.dp
private val SkeletonHeight = 80.dp
private val AccentBarWidth = 4.dp

/** The preview of one link: fetched when the card is composed, dropped from the message when dismissed. */
@Composable
fun EmbedCard(url: String, gifPagesAsGifs: Boolean, onDismiss: () -> Unit, modifier: Modifier = Modifier) {
    val previews = LocalEmbedPreviews.current
    val preview by produceState(previews.cached(url), url) { value = previews.preview(url) }
    when (val loaded = preview) {
        null -> Skeleton(modifier)
        EmbedPreview.None -> Unit
        is EmbedPreview.Image -> Dismissible(onDismiss, modifier) { ImageEmbed(loaded.url, loaded.url) }
        is EmbedPreview.Page -> Dismissible(onDismiss, modifier) {
            val gifUrl = loaded.page.imageUrl.takeIf { gifPagesAsGifs && loaded.page.isGifPage }
            var gifFailed by remember(gifUrl) { mutableStateOf(false) }
            if (gifUrl != null && !gifFailed) {
                ImageEmbed(gifUrl, loaded.page.url) { gifFailed = true }
            } else {
                PageCard(loaded.page)
            }
        }
    }
}

@Composable
private fun Skeleton(modifier: Modifier) {
    Row(
        modifier.fillMaxWidth().widthIn(max = InlineImageMaxWidth).height(SkeletonHeight)
            .clip(RoundedCornerShape(YapRadius.sm)).background(yapColors.bgRaised),
    ) {
        Box(Modifier.width(AccentBarWidth).fillMaxHeight().background(yapColors.modSubtle))
    }
}

@Composable
private fun Dismissible(onDismiss: () -> Unit, modifier: Modifier, content: @Composable () -> Unit) {
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    Box(modifier.hoverable(hover)) {
        content()
        if (hovered) {
            val hide = stringResource(Res.string.embed_hide)
            Box(Modifier.align(Alignment.TopEnd).padding(6.dp)) {
                YapTooltip(hide) {
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(YapRadius.xs))
                            .background(yapColors.bgApp.copy(alpha = 0.85f))
                            .clickable(onClick = onDismiss)
                            .padding(6.dp),
                    ) {
                        Icon(
                            FontAwesomeIcons.Solid.Times,
                            hide,
                            Modifier.size(12.dp),
                            yapColors.textDefault
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ImageEmbed(imageUrl: String, linkUrl: String, onFailed: () -> Unit = {}) {
    var failed by remember(imageUrl) { mutableStateOf(false) }
    if (failed) return
    WebImage(
        url = imageUrl,
        contentDescription = stringResource(Res.string.desc_embed_image),
        contentScale = ContentScale.Inside,
        onError = {
            failed = true
            onFailed()
        },
        modifier = Modifier
            .clip(RoundedCornerShape(YapRadius.sm))
            .widthIn(max = InlineImageMaxWidth)
            .heightIn(max = InlineImageMaxHeight)
            .clickable { openUrl(linkUrl) },
    )
}

@Composable
private fun PageCard(page: PagePreview) {
    val colors = yapColors
    var imageFailed by remember(page.imageUrl) { mutableStateOf(false) }
    val image = page.imageUrl.takeUnless { imageFailed }
    val largeImage = (page.imageWidth ?: 0) >= LARGE_IMAGE_MIN_WIDTH
    Row(
        Modifier.fillMaxWidth().widthIn(max = InlineImageMaxWidth).height(IntrinsicSize.Min)
            .clip(RoundedCornerShape(YapRadius.sm)).background(colors.bgRaised),
    ) {
        Box(Modifier.width(AccentBarWidth).fillMaxHeight().background(colors.brand))
        Column(Modifier.weight(1f).padding(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            page.siteName?.let {
                BasicText(
                    it,
                    style = yapType.bodyXs.copy(color = colors.textMuted),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            page.title?.let {
                val titleHover = remember { MutableInteractionSource() }
                val titleHovered by titleHover.collectIsHoveredAsState()
                BasicText(
                    it,
                    style = yapType.bodySmMedium.copy(
                        color = colors.textBrand,
                        textDecoration = if (titleHovered) TextDecoration.Underline else null,
                    ),
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.yapClickable(YapLinkShape, interactionSource = titleHover) { openUrl(page.url) },
                )
            }
            page.description?.let {
                BasicText(
                    it,
                    style = yapType.bodySm.copy(color = colors.textDefault),
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis
                )
            }
            if (image != null && largeImage) PageImage(
                image,
                Modifier.fillMaxWidth().heightIn(max = InlineImageMaxHeight)
            ) { imageFailed = true }
        }
        if (image != null && !largeImage) {
            PageImage(image, Modifier.padding(12.dp).size(ThumbnailSize)) { imageFailed = true }
        }
    }
}

@Composable
private fun PageImage(imageUrl: String, modifier: Modifier, onFailed: () -> Unit) {
    WebImage(
        url = imageUrl,
        contentDescription = null,
        contentScale = ContentScale.Crop,
        onError = onFailed,
        modifier = modifier.clip(RoundedCornerShape(YapRadius.sm)),
    )
}
