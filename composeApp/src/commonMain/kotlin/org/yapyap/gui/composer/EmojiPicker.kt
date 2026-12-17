package org.yapyap.gui.composer

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.grid.GridCells
import androidx.compose.foundation.lazy.grid.GridItemSpan
import androidx.compose.foundation.lazy.grid.LazyVerticalGrid
import androidx.compose.foundation.lazy.grid.rememberLazyGridState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.selection.DisableSelection
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupProperties
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Regular
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.regular.Lightbulb
import compose.icons.fontawesomeicons.regular.Smile
import compose.icons.fontawesomeicons.solid.Car
import compose.icons.fontawesomeicons.solid.Futbol
import compose.icons.fontawesomeicons.solid.Hamburger
import compose.icons.fontawesomeicons.solid.Heart
import compose.icons.fontawesomeicons.solid.Paw
import compose.icons.fontawesomeicons.solid.Search
import compose.icons.fontawesomeicons.solid.ThumbsUp
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.FloatingSurface
import org.yapyap.gui.components.YapTooltip
import org.yapyap.gui.platform.touchInput
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.emoji_cat_activities
import yapyap.composeapp.generated.resources.emoji_cat_animals
import yapyap.composeapp.generated.resources.emoji_cat_food
import yapyap.composeapp.generated.resources.emoji_cat_objects
import yapyap.composeapp.generated.resources.emoji_cat_people
import yapyap.composeapp.generated.resources.emoji_cat_smileys
import yapyap.composeapp.generated.resources.emoji_cat_symbols
import yapyap.composeapp.generated.resources.emoji_cat_travel
import yapyap.composeapp.generated.resources.emoji_empty
import yapyap.composeapp.generated.resources.emoji_pick_hint
import yapyap.composeapp.generated.resources.emoji_search_hint

private val PickerWidth = 352.dp
private val PickerHeight = 380.dp
private val CellSize = 40.dp

private sealed interface GridEntry {
    data class Header(val category: EmojiCategory) : GridEntry
    data class Cell(val emoji: Emoji) : GridEntry
}

private fun categoryTitle(category: EmojiCategory): StringResource = when (category) {
    EmojiCategory.SMILEYS -> Res.string.emoji_cat_smileys
    EmojiCategory.PEOPLE -> Res.string.emoji_cat_people
    EmojiCategory.ANIMALS -> Res.string.emoji_cat_animals
    EmojiCategory.FOOD -> Res.string.emoji_cat_food
    EmojiCategory.ACTIVITIES -> Res.string.emoji_cat_activities
    EmojiCategory.TRAVEL -> Res.string.emoji_cat_travel
    EmojiCategory.OBJECTS -> Res.string.emoji_cat_objects
    EmojiCategory.SYMBOLS -> Res.string.emoji_cat_symbols
}

private fun categoryIcon(category: EmojiCategory): ImageVector = when (category) {
    EmojiCategory.SMILEYS -> FontAwesomeIcons.Regular.Smile
    EmojiCategory.PEOPLE -> FontAwesomeIcons.Solid.ThumbsUp
    EmojiCategory.ANIMALS -> FontAwesomeIcons.Solid.Paw
    EmojiCategory.FOOD -> FontAwesomeIcons.Solid.Hamburger
    EmojiCategory.ACTIVITIES -> FontAwesomeIcons.Solid.Futbol
    EmojiCategory.TRAVEL -> FontAwesomeIcons.Solid.Car
    EmojiCategory.OBJECTS -> FontAwesomeIcons.Regular.Lightbulb
    EmojiCategory.SYMBOLS -> FontAwesomeIcons.Solid.Heart
}

/**
 * Emoji picker popup anchored above its parent's right edge (the desktop's, and a wider window's on touch). It takes
 * focus for its search field and closes itself through [onDismiss] on Escape, an outside click, or [onPick].
 */
@Composable
internal fun EmojiPickerPopup(onPick: (Emoji) -> Unit, onDismiss: () -> Unit) {
    Popup(
        popupPositionProvider = rememberAbovePositionProvider(alignEnd = true),
        onDismissRequest = onDismiss,
        properties = PopupProperties(focusable = true),
    ) {
        // A popup is its own layout hierarchy but inherits the selection registrar of a SelectionContainer
        // around its caller (a message group): its text must not join that selection (see YapContextMenu).
        DisableSelection {
            FloatingSurface(Modifier.width(PickerWidth).height(PickerHeight)) {
                EmojiPicker(onPick, focusSearch = true, Modifier.fillMaxSize())
            }
        }
    }
}

/**
 * The emoji picker: a search field, category tabs that jump to their section, a grid, and (with a pointer that
 * hovers) a footer naming the hovered emoji's `:shortcode:`. [focusSearch] focuses the search field on open: not in a
 * sheet on touch, where it would raise the soft keyboard over the grid.
 */
@Composable
internal fun EmojiPicker(onPick: (Emoji) -> Unit, focusSearch: Boolean, modifier: Modifier = Modifier) {
    val colors = yapColors
    var query by remember { mutableStateOf("") }
    var hovered by remember { mutableStateOf<Emoji?>(null) }
    val entries = remember(query) { gridEntries(query) }
    val gridState = rememberLazyGridState()
    val scope = rememberCoroutineScope()
    val focus = remember { FocusRequester() }
    LaunchedEffect(focusSearch) { if (focusSearch) focus.requestFocus() }

    Column(modifier) {
        SearchField(query, { query = it }, Modifier.padding(12.dp).focusRequester(focus))
        if (query.isBlank()) {
            CategoryTabs { category ->
                val index = entries.indexOf(GridEntry.Header(category))
                if (index >= 0) scope.launch { gridState.scrollToItem(index) }
            }
        }
        Box(Modifier.weight(1f).fillMaxWidth()) {
            if (entries.isEmpty()) {
                BasicText(
                    stringResource(Res.string.emoji_empty),
                    style = yapType.bodySm.copy(color = colors.textMuted),
                    modifier = Modifier.align(Alignment.Center),
                )
            } else {
                // As many columns of at least a cell as fit: eight in the popup, more across a phone's sheet.
                LazyVerticalGrid(
                    columns = GridCells.Adaptive(CellSize),
                    state = gridState,
                    modifier = Modifier.fillMaxSize().padding(horizontal = 6.dp),
                ) {
                    entries.forEach { entry ->
                        when (entry) {
                            is GridEntry.Header -> item(
                                key = "h:${entry.category}",
                                span = { GridItemSpan(maxLineSpan) }) {
                                BasicText(
                                    stringResource(categoryTitle(entry.category)).uppercase(),
                                    style = yapType.bodyXsMedium.copy(color = colors.textMuted),
                                    modifier = Modifier.padding(start = 6.dp, top = 8.dp, bottom = 4.dp),
                                )
                            }

                            is GridEntry.Cell -> item(key = "e:${entry.emoji.shortcode}") {
                                EmojiCell(
                                    entry.emoji,
                                    onHover = { hovered = entry.emoji },
                                    onClick = { onPick(entry.emoji) })
                            }
                        }
                    }
                }
            }
        }
        if (!touchInput()) Footer(hovered)
    }
}

private fun gridEntries(query: String): List<GridEntry> =
    if (query.isBlank()) {
        EmojiCategory.entries.flatMap { category ->
            listOf<GridEntry>(GridEntry.Header(category)) + EmojiData.inCategory(category).map { GridEntry.Cell(it) }
        }
    } else {
        EmojiData.search(query).map { GridEntry.Cell(it) }
    }

@Composable
private fun SearchField(query: String, onChange: (String) -> Unit, modifier: Modifier) {
    val colors = yapColors
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(YapRadius.sm)).background(colors.bgApp)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicTextField(
            value = query,
            onValueChange = onChange,
            singleLine = true,
            textStyle = yapType.bodySm.copy(color = colors.textDefault),
            cursorBrush = SolidColor(colors.textDefault),
            modifier = modifier.weight(1f),
            decorationBox = { inner ->
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.CenterStart) {
                    if (query.isEmpty()) {
                        BasicText(
                            stringResource(Res.string.emoji_search_hint),
                            style = yapType.bodySm.copy(color = colors.textPlaceholder),
                        )
                    }
                    inner()
                }
            },
        )
        Icon(FontAwesomeIcons.Solid.Search, null, Modifier.padding(start = 8.dp).size(14.dp), colors.iconMuted)
    }
}

@Composable
private fun CategoryTabs(onSelect: (EmojiCategory) -> Unit) {
    val colors = yapColors
    Row(
        Modifier.fillMaxWidth().padding(horizontal = 8.dp).padding(bottom = 4.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        EmojiCategory.entries.forEach { category ->
            val source = remember { MutableInteractionSource() }
            val hover by source.collectIsHoveredAsState()
            val title = stringResource(categoryTitle(category))
            YapTooltip(title) {
                Box(
                    Modifier.size(34.dp).clip(RoundedCornerShape(YapRadius.xs))
                        .background(if (hover) colors.modHover else Color.Transparent)
                        .hoverable(source)
                        .clickable(role = Role.Button) { onSelect(category) },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        categoryIcon(category),
                        title,
                        Modifier.size(16.dp),
                        if (hover) colors.iconHover else colors.iconDefault
                    )
                }
            }
        }
    }
}

@Composable
private fun EmojiCell(emoji: Emoji, onHover: () -> Unit, onClick: () -> Unit) {
    val colors = yapColors
    val source = remember { MutableInteractionSource() }
    val hover by source.collectIsHoveredAsState()
    LaunchedEffect(hover) { if (hover) onHover() }
    Box(
        Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(YapRadius.xs))
            .background(if (hover) colors.modActive else Color.Transparent)
            .hoverable(source)
            .clickable(role = Role.Button, onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(emoji.char, style = yapType.bodyMd.copy(fontSize = 24.sp))
    }
}

@Composable
private fun Footer(hovered: Emoji?) {
    val colors = yapColors
    Row(
        Modifier.fillMaxWidth().background(colors.bgSurface).padding(horizontal = 12.dp).height(44.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (hovered == null) {
            BasicText(stringResource(Res.string.emoji_pick_hint), style = yapType.bodySm.copy(color = colors.textMuted))
        } else {
            BasicText(hovered.char, style = yapType.bodyMd.copy(fontSize = 26.sp))
            BasicText(
                ":${hovered.shortcode}:",
                style = yapType.bodySm.copy(color = colors.textDefault),
                modifier = Modifier.padding(start = 10.dp),
            )
        }
    }
}
