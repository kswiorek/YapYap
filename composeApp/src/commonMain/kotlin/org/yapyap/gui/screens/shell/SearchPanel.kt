package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.InfoCircle
import compose.icons.fontawesomeicons.solid.Search
import compose.icons.fontawesomeicons.solid.Times
import org.jetbrains.compose.resources.pluralStringResource
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.Avatar
import org.yapyap.gui.components.EmptyState
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.components.YapTextField
import org.yapyap.gui.theme.YapColors
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.message.MessageDisplayItem
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.desc_clear_search
import yapyap.composeapp.generated.resources.room_unknown_user
import yapyap.composeapp.generated.resources.search_loaded_note
import yapyap.composeapp.generated.resources.search_none_body
import yapyap.composeapp.generated.resources.search_none_headline
import yapyap.composeapp.generated.resources.search_panel_title
import yapyap.composeapp.generated.resources.search_placeholder
import yapyap.composeapp.generated.resources.search_prompt_body
import yapyap.composeapp.generated.resources.search_prompt_headline
import yapyap.composeapp.generated.resources.search_result_count

/** Asks the chat view to scroll to a message; a new instance is a new request, even for the same id. */
class MessageJump(val messageId: MessageId)

/**
 * W20: search over the messages [items] the room has loaded so far (06-yapyap-mapping.md §4.3),
 * newest first. A click on a result calls [onJump].
 */
@Composable
fun SearchPanel(
    items: List<MessageDisplayItem>,
    names: Map<AccountId, String>,
    timestamps24h: Boolean,
    onJump: (MessageId) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    var query by remember { mutableStateOf("") }
    val hits = remember(items, query) { searchMessages(items, query) }
    val focus = remember { FocusRequester() }
    LaunchedEffect(Unit) { focus.requestFocus() }

    SidePanelFrame(stringResource(Res.string.search_panel_title), onClose, modifier) {
        Box(Modifier.padding(start = 12.dp, end = 12.dp, top = 12.dp)) {
            YapTextField(
                query,
                { query = it },
                Modifier.focusRequester(focus),
                placeholder = stringResource(Res.string.search_placeholder),
            )
            Row(Modifier.align(Alignment.CenterEnd).padding(end = 6.dp)) {
                if (query.isEmpty()) {
                    Icon(
                        FontAwesomeIcons.Solid.Search,
                        null,
                        Modifier.padding(end = 6.dp).size(14.dp),
                        colors.iconMuted,
                    )
                } else {
                    YapIconButton(
                        FontAwesomeIcons.Solid.Times,
                        stringResource(Res.string.desc_clear_search),
                        { query = "" },
                        size = 14.dp,
                        padding = 4.dp,
                    )
                }
            }
        }
        LoadedOnlyNote(Modifier.padding(horizontal = 12.dp, vertical = 8.dp))
        when {
            query.isBlank() -> EmptyState(
                FontAwesomeIcons.Solid.Search,
                stringResource(Res.string.search_prompt_headline),
                stringResource(Res.string.search_prompt_body),
            )

            hits.isEmpty() -> EmptyState(
                FontAwesomeIcons.Solid.Search,
                stringResource(Res.string.search_none_headline),
                stringResource(Res.string.search_none_body, query.trim()),
            )

            else -> {
                BasicText(
                    pluralStringResource(Res.plurals.search_result_count, hits.size, hits.size),
                    style = yapType.headingXs.copy(color = colors.textMuted),
                    modifier = Modifier.padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 4.dp),
                )
                LazyColumn(Modifier.fillMaxSize().padding(horizontal = 8.dp)) {
                    items(hits, key = { it.item.messageId.toString() }) { hit ->
                        SearchResultRow(hit, names, timestamps24h) { onJump(hit.item.messageId) }
                    }
                }
            }
        }
    }
}

@Composable
private fun LoadedOnlyNote(modifier: Modifier = Modifier) {
    val colors = yapColors
    Row(
        modifier.fillMaxWidth()
            .clip(RoundedCornerShape(YapRadius.sm))
            .background(colors.modSubtle)
            .padding(horizontal = 10.dp, vertical = 8.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Icon(
            FontAwesomeIcons.Solid.InfoCircle,
            null,
            Modifier.padding(top = 2.dp).size(13.dp),
            colors.iconMuted,
        )
        Spacer(Modifier.width(8.dp))
        BasicText(
            stringResource(Res.string.search_loaded_note),
            style = yapType.bodyXs.copy(color = colors.textMuted),
        )
    }
}

@Composable
private fun SearchResultRow(
    hit: SearchHit,
    names: Map<AccountId, String>,
    timestamps24h: Boolean,
    onClick: () -> Unit,
) {
    val colors = yapColors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val name = names[hit.item.accountId] ?: stringResource(Res.string.room_unknown_user)
    Row(
        Modifier.fillMaxWidth()
            .clip(RoundedCornerShape(YapRadius.sm))
            .background(if (hovered) colors.modHover else colors.modMuted)
            .hoverable(interaction)
            .clickable(onClick = onClick)
            .padding(10.dp),
    ) {
        Avatar(hit.item.accountId, name, size = 32.dp)
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BasicText(
                    name,
                    style = yapType.bodySmMedium.copy(color = colors.textStrong),
                    modifier = Modifier.weight(1f, fill = false),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.width(8.dp))
                BasicText(
                    groupStampText(hit.item.timestamp, timestamps24h),
                    style = yapType.bodyXs.copy(color = colors.textMuted),
                    maxLines = 1,
                )
            }
            BasicText(
                remember(hit, colors) { highlighted(hit, colors) },
                style = yapType.bodySm.copy(color = colors.textDefault),
                modifier = Modifier.padding(top = 2.dp),
                maxLines = 4,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

private fun highlighted(hit: SearchHit, colors: YapColors): AnnotatedString = buildAnnotatedString {
    append(hit.excerpt)
    val mark = SpanStyle(background = colors.mentionBg, color = colors.mentionFg, fontWeight = FontWeight.Medium)
    hit.matches.forEach { addStyle(mark, it.first, it.last + 1) }
}
