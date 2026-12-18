package org.yapyap.gui.composer

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Hashtag
import compose.icons.fontawesomeicons.solid.Users
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.FloatingSurface
import org.yapyap.gui.components.LocalWindowPixels
import org.yapyap.gui.components.YapAvatar
import org.yapyap.gui.components.popupProperties
import org.yapyap.gui.components.popupWindowSize
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.suggest_everyone_hint
import yapyap.composeapp.generated.resources.suggest_header_emoji
import yapyap.composeapp.generated.resources.suggest_header_members
import yapyap.composeapp.generated.resources.suggest_header_rooms

private val PopupWidth = 360.dp
private val PopupMaxHeight = 300.dp
private val PopupGap = 8.dp

/** Places a popup directly above its anchor, flush with its left (or right) edge and kept inside the window. */
internal class AboveAnchorPositionProvider(
    private val alignEnd: Boolean,
    private val gapPx: Int,
    private val window: IntSize,
) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val wanted = if (alignEnd) anchorBounds.right - popupContentSize.width else anchorBounds.left
        val x = wanted.coerceIn(0, maxOf(0, popupWindowSize(windowSize, window).width - popupContentSize.width))
        val y = maxOf(0, anchorBounds.top - popupContentSize.height - gapPx)
        return IntOffset(x, y)
    }
}

@Composable
internal fun rememberAbovePositionProvider(alignEnd: Boolean): PopupPositionProvider {
    val gap = with(LocalDensity.current) { PopupGap.roundToPx() }
    val window = LocalWindowPixels.current
    return remember(alignEnd, gap, window) { AboveAnchorPositionProvider(alignEnd, gap, window) }
}

/**
 * Autocomplete list shown above the composer. It never takes focus, so the text field keeps the
 * keyboard; the composer drives [selected] with Up/Down and calls [onPick] on Enter/Tab, while a
 * mouse hover moves the selection through [onHover] and a click picks.
 */
@Composable
internal fun SuggestionPopup(
    suggestions: List<ComposerSuggestion>,
    selected: Int,
    onHover: (Int) -> Unit,
    onPick: (ComposerSuggestion) -> Unit,
) {
    val colors = yapColors
    val listState = rememberLazyListState()
    LaunchedEffect(selected) {
        val visible = listState.layoutInfo.visibleItemsInfo
        if (visible.isNotEmpty() && (selected <= visible.first().index || selected >= visible.last().index)) {
            listState.scrollToItem(maxOf(0, selected - 1))
        }
    }
    Popup(
        popupPositionProvider = rememberAbovePositionProvider(alignEnd = false),
        properties = popupProperties(focusable = false),
    ) {
        FloatingSurface(Modifier.width(PopupWidth)) {
            Column(Modifier.padding(vertical = 8.dp)) {
                BasicText(
                    stringResource(headerFor(suggestions.first())).uppercase(),
                    style = yapType.bodyXsMedium.copy(color = colors.textMuted),
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                )
                LazyColumn(state = listState, modifier = Modifier.heightIn(max = PopupMaxHeight)) {
                    itemsIndexed(suggestions) { index, suggestion ->
                        SuggestionRow(
                            suggestion,
                            selected = index == selected,
                            onHover = { onHover(index) },
                            onPick = { onPick(suggestion) })
                    }
                }
            }
        }
    }
}

private fun headerFor(suggestion: ComposerSuggestion): StringResource = when (suggestion) {
    is ComposerSuggestion.Member, ComposerSuggestion.Everyone -> Res.string.suggest_header_members
    is ComposerSuggestion.Room -> Res.string.suggest_header_rooms
    is ComposerSuggestion.EmojiEntry -> Res.string.suggest_header_emoji
}

@Composable
private fun SuggestionRow(suggestion: ComposerSuggestion, selected: Boolean, onHover: () -> Unit, onPick: () -> Unit) {
    val colors = yapColors
    val source = remember { MutableInteractionSource() }
    val hovered by source.collectIsHoveredAsState()
    LaunchedEffect(hovered) { if (hovered) onHover() }
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 6.dp)
            .clip(RoundedCornerShape(YapRadius.xs))
            .background(if (selected) colors.modHover else Color.Transparent)
            .hoverable(source)
            .clickable(onClick = onPick)
            .padding(horizontal = 8.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        when (suggestion) {
            is ComposerSuggestion.Member -> {
                YapAvatar(suggestion.candidate.accountId, suggestion.candidate.name, size = 24.dp)
                RowLabel(suggestion.candidate.name, secondary = null)
            }

            ComposerSuggestion.Everyone -> {
                GlyphBadge(FontAwesomeIcons.Solid.Users)
                RowLabel("@everyone", stringResource(Res.string.suggest_everyone_hint))
            }

            is ComposerSuggestion.Room -> {
                GlyphBadge(FontAwesomeIcons.Solid.Hashtag)
                RowLabel(suggestion.candidate.name, secondary = null)
            }

            is ComposerSuggestion.EmojiEntry -> {
                BasicText(
                    suggestion.emoji.char,
                    style = yapType.bodyMd.copy(fontSize = 20.sp),
                    modifier = Modifier.width(24.dp)
                )
                RowLabel(":${suggestion.emoji.shortcode}:", secondary = null)
            }
        }
    }
}

@Composable
private fun GlyphBadge(icon: ImageVector) {
    val colors = yapColors
    Box(Modifier.size(24.dp).clip(CircleShape).background(colors.mentionBg), contentAlignment = Alignment.Center) {
        Icon(icon, null, Modifier.size(12.dp), colors.mentionFg)
    }
}

@Composable
private fun RowLabel(primary: String, secondary: String?) {
    val colors = yapColors
    BasicText(
        primary,
        style = yapType.bodySm.copy(color = colors.textDefault),
        maxLines = 1,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.padding(start = 10.dp),
    )
    if (secondary != null) {
        BasicText(
            secondary,
            style = yapType.bodyXs.copy(color = colors.textMuted),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 10.dp),
        )
    }
}
