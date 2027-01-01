package org.yapyap.gui.components

import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.ChevronLeft
import compose.icons.fontawesomeicons.solid.Search
import compose.icons.fontawesomeicons.solid.Times
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.platform.longPressTextMenu
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.desc_back
import yapyap.composeapp.generated.resources.desc_clear_search

private val SHORT_HEIGHT = 600.dp
private val COMPACT_NAV_ROW = 48.dp
private val NAV_WIDTH = 253.dp

/**
 * The panel of the settings-style windows (settings, manage space): a header with [title] and a close button, a nav
 * column on the left and the pane on the right, an optional [footer] under both. The panel takes the live window size
 * (a full screen on a Compact or short window). A Compact window shows the nav first, in touch-sized rows, and, once
 * [pushed], the pane alone under [paneTitle] with a back button that calls [onBack], as a back event does. Both slots
 * get the modifier that sizes them.
 * [modifier] applies to the full-window box around the panel; the caller wraps the panel in a scrim.
 */
@Composable
fun NavPanel(
    title: String,
    paneTitle: String,
    pushed: Boolean,
    onBack: () -> Unit,
    onClose: () -> Unit,
    closeDescription: String,
    nav: @Composable (Modifier) -> Unit,
    pane: @Composable (Modifier) -> Unit,
    modifier: Modifier = Modifier,
    /** Off while the window must stay open (a save runs). */
    closeEnabled: Boolean = true,
    footer: @Composable () -> Unit = {},
) {
    val compact = LocalWidthClass.current == WidthClass.Compact
    // After the caller's scrim handler, so a pushed pane pops before the window closes.
    BackPressHandler(enabled = compact && pushed, onBack = onBack)
    if (compact) SystemBars(yapColors.bgChat, if (pushed) yapColors.bgChat else yapColors.bgApp)
    BoxWithConstraints(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
        val panelModifier = if (compact || maxHeight < SHORT_HEIGHT) {
            Modifier.fillMaxSize()
        } else {
            Modifier.width((maxWidth - 80.dp).coerceIn(320.dp, 1400.dp))
                .height((maxHeight - 80.dp).coerceIn(400.dp, 945.dp))
                .clip(RoundedCornerShape(YapRadius.md))
        }
        Column(
            panelModifier.background(yapColors.bgChat)
                .swallowTaps(),
        ) {
            NavPanelHeader(
                title = if (compact && pushed) paneTitle else title,
                onBack = if (compact && pushed) onBack else null,
                onClose = onClose,
                closeDescription = closeDescription,
                closeEnabled = closeEnabled,
            )
            Row(Modifier.weight(1f).fillMaxWidth()) {
                if (!compact || !pushed) {
                    nav(if (compact) Modifier.fillMaxSize() else Modifier.width(NAV_WIDTH).fillMaxHeight())
                }
                if (!compact || pushed) {
                    pane(Modifier.weight(1f).fillMaxHeight())
                }
            }
            footer()
        }
    }
}

@Composable
private fun NavPanelHeader(
    title: String,
    onBack: (() -> Unit)?,
    onClose: () -> Unit,
    closeDescription: String,
    closeEnabled: Boolean,
) {
    val colors = yapColors
    Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
        if (onBack != null) {
            YapIconButton(
                icon = FontAwesomeIcons.Solid.ChevronLeft,
                contentDescription = stringResource(Res.string.desc_back),
                onClick = onBack,
                tint = colors.textDefault,
            )
        }
        BasicText(
            title,
            style = yapType.headingXl.copy(color = colors.textStrong),
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        YapIconButton(
            icon = FontAwesomeIcons.Solid.Times,
            contentDescription = closeDescription,
            onClick = onClose,
            tint = colors.textMuted,
            enabled = closeEnabled,
        )
    }
}

/** The scrolling nav column of a [NavPanel]: [NavGroupLabel]s over [NavItem]s. */
@Composable
fun NavColumn(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Column(
        modifier.background(yapColors.bgApp).verticalScroll(rememberScrollState()).padding(12.dp),
        content = content,
    )
}

/** The uppercase label that starts a group of nav items. */
@Composable
fun NavGroupLabel(text: String) {
    BasicText(
        text.uppercase(),
        style = yapType.headingXs.copy(color = yapColors.textMuted),
        modifier = Modifier.padding(top = 16.dp, bottom = 4.dp),
    )
}

/** A nav row with a [leading] mark, its [text] and an optional [trailing] slot; the selected row is highlighted. */
@Composable
fun NavItem(
    text: String,
    selected: Boolean,
    onClick: () -> Unit,
    leading: @Composable () -> Unit,
    modifier: Modifier = Modifier,
    trailing: @Composable RowScope.() -> Unit = {},
) {
    val colors = yapColors
    Row(
        modifier.fillMaxWidth()
            .heightIn(min = if (LocalWidthClass.current == WidthClass.Compact) COMPACT_NAV_ROW else 0.dp)
            .yapClickable(selected = selected, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        leading()
        Spacer(Modifier.width(10.dp))
        BasicText(
            text,
            style = yapType.bodySmMedium.copy(color = if (selected) colors.textStrong else colors.textSubtle),
            modifier = Modifier.weight(1f),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        trailing()
    }
}

/** A nav row led by [icon]. */
@Composable
fun NavItem(text: String, icon: ImageVector, selected: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier) {
    val colors = yapColors
    NavItem(
        text,
        selected,
        onClick,
        leading = { Icon(icon, null, Modifier.size(16.dp), if (selected) colors.textStrong else colors.iconMuted) },
        modifier = modifier,
    )
}

/**
 * A nav row that is a text field, for a search of what the panel holds; [selected] while the results show. [onFocus] runs
 * when the field gets the focus, which may be to see the results of an older [query] again.
 */
@Composable
fun NavSearchField(
    query: String,
    onQueryChange: (String) -> Unit,
    placeholder: String,
    selected: Boolean,
    onFocus: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    val style = yapType.bodySmMedium
    BasicTextField(
        value = query,
        onValueChange = onQueryChange,
        modifier = modifier.longPressTextMenu().fillMaxWidth()
            .heightIn(min = if (LocalWidthClass.current == WidthClass.Compact) COMPACT_NAV_ROW else 0.dp)
            .clip(YapRowShape)
            .background(if (selected) colors.modActive else colors.modSubtle)
            .onFocusChanged { if (it.isFocused) onFocus() },
        textStyle = style.copy(color = colors.textStrong),
        cursorBrush = SolidColor(colors.textDefault),
        singleLine = true,
        decorationBox = { inner ->
            Row(Modifier.padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Icon(FontAwesomeIcons.Solid.Search, null, Modifier.size(16.dp), colors.iconMuted)
                Box(
                    Modifier.weight(1f).padding(start = 10.dp, end = 4.dp, top = 8.dp, bottom = 8.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (query.isEmpty()) {
                        BasicText(
                            placeholder,
                            style = style.copy(color = colors.textPlaceholder),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    inner()
                }
                if (query.isNotEmpty()) {
                    YapIconButton(
                        FontAwesomeIcons.Solid.Times,
                        stringResource(Res.string.desc_clear_search),
                        { onQueryChange("") },
                        size = 14.dp,
                        padding = 4.dp,
                    )
                }
            }
        },
    )
}

/**
 * The scrolling pane of a [NavPanel]; the content keeps to [maxContentWidth] at the left. The [opened] row, if any, is
 * highlighted and as high in the window as the search had it.
 */
@Composable
fun NavPane(
    modifier: Modifier = Modifier,
    maxContentWidth: Dp = 740.dp,
    scroll: ScrollState = rememberScrollState(),
    opened: OpenedRow? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    val place = remember(opened, scroll) { opened?.let { OpenedRowPlace(it, scroll) } }
    CompositionLocalProvider(LocalOpenedRow provides place) {
        Column(
            modifier.onPlaced { place?.viewport = it }
                .verticalScroll(scroll)
                .onPlaced { place?.content = it }
                .padding(24.dp),
        ) {
            Column(Modifier.fillMaxWidth().widthIn(max = maxContentWidth), content = content)
        }
    }
}
