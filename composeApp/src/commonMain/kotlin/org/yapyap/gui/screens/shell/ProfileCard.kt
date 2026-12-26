package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Times
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.LocalWidthClass
import org.yapyap.gui.components.PROFILE_DIALOG_MAX_HEIGHT
import org.yapyap.gui.components.PROFILE_DIALOG_WIDTH
import org.yapyap.gui.components.ScrimOverlay
import org.yapyap.gui.components.StatusDot
import org.yapyap.gui.components.WidthClass
import org.yapyap.gui.components.YapAvatarImage
import org.yapyap.gui.components.YapBottomSheet
import org.yapyap.gui.components.YapDialogCard
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.copy.AccountText
import org.yapyap.gui.media.LightboxMedia
import org.yapyap.gui.media.LocalOpenLightbox
import org.yapyap.gui.media.LocalYapImageLoader
import org.yapyap.gui.media.mediaKind
import org.yapyap.gui.state.BIO_FIELD
import org.yapyap.gui.state.LINKS_FIELD
import org.yapyap.gui.state.PRONOUNS_FIELD
import org.yapyap.gui.state.rememberProfileView
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.runtime.identity.AccountProfile
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.identity.AvailabilityLabel
import org.yapyap.orchestrator.runtime.identity.ProfileImage
import org.yapyap.protocol.AccountId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.desc_close
import yapyap.composeapp.generated.resources.profile_avatar_label
import yapyap.composeapp.generated.resources.profile_banner_label
import yapyap.composeapp.generated.resources.profile_bio
import yapyap.composeapp.generated.resources.profile_image_file_name
import yapyap.composeapp.generated.resources.profile_links

private val BANNER_HEIGHT = 120.dp
val PROFILE_ICON_SIZE = 92.dp
val PROFILE_ICON_RING = 6.dp
val PROFILE_CONTENT_INSET = 16.dp
private val STATUS_DOT_SIZE = 16.dp
private val STATUS_DOT_RING = 5.dp
private const val CLOSE_BACKDROP_ALPHA = 0.85f

/**
 * A banner with an icon overlapping its bottom edge. The banner is [banner] over the [bannerBrush]; the [icon] (given
 * [PROFILE_ICON_SIZE]) sits in a [ringColor] ring of [ringShape] (the card's background) so it reads as a cut-out.
 * A click callback makes its image clickable. [bannerActions] are drawn in the banner's top-end corner,
 * [iconActions] beside the icon, [iconBadge] over the icon without its ring clipping it. A banner that fills the top
 * of a card has a rectangular [bannerShape].
 */
@Composable
fun ProfileBanner(
    bannerBrush: Brush,
    banner: FileSource?,
    ringColor: Color,
    icon: @Composable (size: Dp) -> Unit,
    modifier: Modifier = Modifier,
    ringShape: Shape = CircleShape,
    bannerShape: Shape = RoundedCornerShape(YapRadius.sm),
    onBannerClick: (() -> Unit)? = null,
    bannerActions: @Composable RowScope.() -> Unit = {},
    iconActions: @Composable RowScope.() -> Unit = {},
    iconBadge: @Composable BoxScope.() -> Unit = {},
) {
    val ringSize = PROFILE_ICON_SIZE + PROFILE_ICON_RING * 2
    Box(modifier.fillMaxWidth().height(BANNER_HEIGHT + ringSize / 2)) {
        Box(
            Modifier.fillMaxWidth().height(BANNER_HEIGHT).align(Alignment.TopCenter)
                .clip(bannerShape)
                .background(bannerBrush)
                .clickableIf(onBannerClick),
        ) {
            if (banner != null) {
                AsyncImage(
                    model = banner,
                    contentDescription = stringResource(Res.string.profile_banner_label),
                    imageLoader = LocalYapImageLoader.current,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            Row(Modifier.align(Alignment.TopEnd).padding(6.dp), content = bannerActions)
        }
        Row(
            Modifier.align(Alignment.BottomStart)
                .padding(start = PROFILE_CONTENT_INSET - PROFILE_ICON_RING + ringSize + 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            content = iconActions,
        )
        Box(
            Modifier.align(Alignment.BottomStart).padding(start = PROFILE_CONTENT_INSET - PROFILE_ICON_RING)
                .size(ringSize),
        ) {
            Box(Modifier.fillMaxSize().clip(ringShape).background(ringColor).padding(PROFILE_ICON_RING)) {
                icon(PROFILE_ICON_SIZE)
            }
            iconBadge()
        }
    }
}

/**
 * The modal around a profile card: on Compact a [YapBottomSheet], elsewhere a [ScrimOverlay] of
 * [PROFILE_DIALOG_WIDTH] holding a [YapDialogCard]. Its scrolling [content] starts with a banner that reaches the
 * card's edges, so the close button floats over its top-end corner instead of a title row. [content] gets the
 * background it is drawn on, for the ring around its icon.
 */
@Composable
fun ProfileModalFrame(onDismiss: () -> Unit, content: @Composable ColumnScope.(cardColor: Color) -> Unit) {
    val colors = yapColors
    if (LocalWidthClass.current == WidthClass.Compact) {
        YapBottomSheet(onDismiss) { ProfileModalContent(onDismiss) { content(colors.bgApp) } }
        return
    }
    ScrimOverlay(onDismiss = onDismiss, maxContentWidth = PROFILE_DIALOG_WIDTH) {
        YapDialogCard(Modifier.heightIn(max = PROFILE_DIALOG_MAX_HEIGHT), contentPadding = 0.dp) {
            ProfileModalContent(onDismiss) { content(colors.bgSurface) }
        }
    }
}

@Composable
private fun ProfileModalContent(onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    Box {
        Column(
            Modifier.verticalScroll(rememberScrollState()).padding(bottom = PROFILE_CONTENT_INSET),
            content = content,
        )
        YapIconButton(
            FontAwesomeIcons.Solid.Times,
            stringResource(Res.string.desc_close),
            onDismiss,
            // A backdrop keeps it visible over any banner picture.
            Modifier.align(Alignment.TopEnd).padding(8.dp).clip(CircleShape)
                .background(yapColors.bgSurface.copy(alpha = CLOSE_BACKDROP_ALPHA)),
            size = 14.dp,
        )
    }
}

/**
 * [ProfileBanner] of the committed profile of [account], with their availability as a dot on the avatar; a click on a
 * held image opens it in the lightbox.
 */
@Composable
fun ProfileHeader(
    account: AccountView,
    ringColor: Color,
    modifier: Modifier = Modifier,
    bannerShape: Shape = RoundedCornerShape(YapRadius.sm),
) {
    val view = rememberProfileView(account.accountId)
    val profile = view?.profile
    val name = profile?.displayName ?: account.displayName
    val openLightbox = LocalOpenLightbox.current
    val avatarLabel = stringResource(Res.string.profile_avatar_label)
    val bannerLabel = stringResource(Res.string.profile_banner_label)

    @Composable
    fun opener(label: String, image: ProfileImage?, source: FileSource?): (() -> Unit)? {
        if (image == null || source == null) return null
        val fileName = stringResource(Res.string.profile_image_file_name, name, label, extensionOf(image.mimeType))
        return { openLightbox(LightboxMedia(fileName, image.mimeType, image.totalBytes, source, mediaKind(image.mimeType))) }
    }
    val onAvatarClick = opener(avatarLabel, profile?.avatar, view?.avatar)
    ProfileBanner(
        bannerBrush = seededBannerBrush(account.accountId.id),
        banner = view?.background,
        ringColor = ringColor,
        icon = { size ->
            YapAvatarImage(
                account.accountId,
                name,
                view?.avatar,
                Modifier.clip(CircleShape).clickableIf(onAvatarClick),
                size
            )
        },
        modifier = modifier,
        bannerShape = bannerShape,
        onBannerClick = opener(bannerLabel, profile?.background, view?.background),
        iconBadge = {
            Box(
                Modifier.align(Alignment.BottomEnd).padding(STATUS_DOT_RING).clip(CircleShape).background(ringColor)
                    .padding(STATUS_DOT_RING),
            ) {
                StatusDot(account.availability.label == AvailabilityLabel.ONLINE, size = STATUS_DOT_SIZE)
            }
        },
    )
}

/**
 * The profile text under the banner: name with an optional [trailing] slot, pronouns and availability on one line,
 * the [actions], then about me, links and any other profile field, each only when it has text.
 */
@Composable
fun ProfileDetails(
    account: AccountView,
    modifier: Modifier = Modifier,
    trailing: @Composable () -> Unit = {},
    actions: @Composable () -> Unit = {},
) {
    val profile = rememberProfileView(account.accountId)?.profile
    val pronouns = profile?.fields?.get(PRONOUNS_FIELD)?.trim()?.takeIf { it.isNotEmpty() }
    val colors = yapColors
    Column(modifier.fillMaxWidth().padding(horizontal = PROFILE_CONTENT_INSET)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            BasicText(
                profile?.displayName ?: account.displayName,
                style = yapType.headingXl.copy(color = colors.textStrong),
                modifier = Modifier.weight(1f),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            trailing()
        }
        BasicText(
            listOfNotNull(pronouns, AccountText.availability(account.availability.label)).joinToString(" · "),
            style = yapType.bodySm.copy(color = colors.textSubtle),
            modifier = Modifier.padding(top = 2.dp),
        )
        actions()
        if (profile != null) ProfileSections(profile)
    }
}

/** One line about [accountId] for a picker row: their pronouns and the start of their about me, or null if neither. */
@Composable
fun profileExcerpt(accountId: AccountId): String? {
    val fields = rememberProfileView(accountId)?.profile?.fields ?: return null
    val pronouns = fields[PRONOUNS_FIELD]?.trim()?.takeIf { it.isNotEmpty() }
    val bio = fields[BIO_FIELD]?.lineSequence()?.map { it.trim() }?.firstOrNull { it.isNotEmpty() }
    return listOfNotNull(pronouns, bio).joinToString(" · ").ifEmpty { null }
}

@Composable
private fun ProfileSections(profile: AccountProfile) {
    val sections = listOf(
        stringResource(Res.string.profile_bio) to profile.fields[BIO_FIELD],
        stringResource(Res.string.profile_links) to profile.fields[LINKS_FIELD],
    ) + profile.fields.filterKeys { it !in SHOWN_APART }.entries.sortedBy { it.key }.map { it.key to it.value }
    sections.forEach { (label, text) ->
        if (!text.isNullOrBlank()) ProfileSection(label, text)
    }
}

@Composable
private fun ProfileSection(label: String, text: String) {
    Column(Modifier.padding(top = 16.dp)) {
        BasicText(label, style = yapType.headingXs.copy(color = yapColors.textMuted))
        BasicText(
            text,
            style = yapType.bodySm.copy(color = yapColors.textDefault),
            modifier = Modifier.padding(top = 2.dp)
        )
    }
}

private val SHOWN_APART = setOf(PRONOUNS_FIELD, BIO_FIELD, LINKS_FIELD)

fun Modifier.clickableIf(onClick: (() -> Unit)?): Modifier =
    if (onClick == null) this else pointerHoverIcon(PointerIcon.Hand).clickable(onClick = onClick)

private fun extensionOf(mimeType: String): String = when (val subtype = mimeType.substringAfter('/').lowercase()) {
    "jpeg" -> "jpg"
    else -> subtype
}

fun seededBannerBrush(seed: String): Brush {
    val h = (seed.fold(0) { acc, c -> acc * 31 + c.code } and 0x7FFFFFFF) % 360
    return Brush.linearGradient(
        listOf(Color.hsv(h.toFloat(), 0.45f, 0.45f), Color.hsv(((h + 60) % 360).toFloat(), 0.5f, 0.3f)),
    )
}
