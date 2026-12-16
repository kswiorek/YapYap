package org.yapyap.gui.screens.managespace

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntRect
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Popup
import androidx.compose.ui.window.PopupPositionProvider
import androidx.compose.ui.window.PopupProperties
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.FloatingSurface
import org.yapyap.gui.components.YapAvatar
import org.yapyap.gui.components.YapTextField
import org.yapyap.gui.components.isConfirmKeyPress
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.protocol.AccountId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.space_role_add_member
import yapyap.composeapp.generated.resources.space_role_no_candidates

private val DROPDOWN_MAX_HEIGHT = 240.dp
private val DROPDOWN_GAP = 4.dp

/** Places a popup under its anchor, flush with the left edge, or above it when there is no room below. */
internal class BelowAnchorPositionProvider(private val gapPx: Int) : PopupPositionProvider {
    override fun calculatePosition(
        anchorBounds: IntRect,
        windowSize: IntSize,
        layoutDirection: LayoutDirection,
        popupContentSize: IntSize,
    ): IntOffset {
        val x = anchorBounds.left.coerceIn(0, maxOf(0, windowSize.width - popupContentSize.width))
        val below = anchorBounds.bottom + gapPx
        val fitsBelow = below + popupContentSize.height <= windowSize.height
        val y = if (fitsBelow) below else maxOf(0, anchorBounds.top - popupContentSize.height - gapPx)
        return IntOffset(x, y)
    }
}

/**
 * A search field that, while focused, opens a scrollable dropdown (at most 240 dp tall) of the [active] members not in
 * [holders] whose name ([nameOf]) matches the text, avatar and name per row. Up/Down move the highlight, Enter or a
 * click calls [onPick] and clears the text; the field keeps focus so several members can be added in a row. The
 * dropdown never takes focus. [placeholder] hints what the field picks.
 */
@Composable
internal fun MemberPicker(
    active: List<AccountId>,
    holders: Set<AccountId>,
    nameOf: (AccountId) -> String,
    enabled: Boolean,
    onPick: (AccountId) -> Unit,
    modifier: Modifier = Modifier,
    placeholder: String = stringResource(Res.string.space_role_add_member),
) {
    var query by remember { mutableStateOf("") }
    var focused by remember { mutableStateOf(false) }
    var requestedIndex by remember { mutableStateOf(0) }
    var fieldWidth by remember { mutableStateOf(0) }
    val candidates = roleMemberCandidates(active, holders, query, nameOf)
    // The list shrinks as members are picked; never point past its end.
    val index = requestedIndex.coerceIn(0, (candidates.size - 1).coerceAtLeast(0))
    fun pick(member: AccountId) {
        onPick(member)
        query = ""
        requestedIndex = 0
    }
    Box(
        modifier.onPreviewKeyEvent { ev ->
            if (!focused || candidates.isEmpty() || ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
            when {
                ev.key == Key.DirectionDown -> {
                    requestedIndex = (index + 1).coerceAtMost(candidates.size - 1)
                    true
                }

                ev.key == Key.DirectionUp -> {
                    requestedIndex = (index - 1).coerceAtLeast(0)
                    true
                }

                isConfirmKeyPress(ev.key) -> {
                    pick(candidates[index])
                    true
                }

                else -> false
            }
        },
    ) {
        YapTextField(
            query,
            {
                query = it
                requestedIndex = 0
            },
            modifier = Modifier.onFocusChanged { focused = it.isFocused }.onSizeChanged { fieldWidth = it.width },
            placeholder = placeholder,
            enabled = enabled,
        )
        if (focused && enabled) {
            val gap = with(LocalDensity.current) { DROPDOWN_GAP.roundToPx() }
            Popup(
                popupPositionProvider = remember(gap) { BelowAnchorPositionProvider(gap) },
                properties = PopupProperties(focusable = false),
            ) {
                FloatingSurface(Modifier.width(with(LocalDensity.current) { fieldWidth.toDp() })) {
                    CandidateList(candidates, index, nameOf, onHover = { requestedIndex = it }, onPick = ::pick)
                }
            }
        }
    }
}

@Composable
private fun CandidateList(
    candidates: List<AccountId>,
    selected: Int,
    nameOf: (AccountId) -> String,
    onHover: (Int) -> Unit,
    onPick: (AccountId) -> Unit,
) {
    if (candidates.isEmpty()) {
        BasicText(
            stringResource(Res.string.space_role_no_candidates),
            style = yapType.bodySm.copy(color = yapColors.textMuted),
            modifier = Modifier.padding(12.dp),
        )
        return
    }
    val listState = rememberLazyListState()
    LaunchedEffect(selected) {
        val visible = listState.layoutInfo.visibleItemsInfo
        if (visible.isNotEmpty() && (selected <= visible.first().index || selected >= visible.last().index)) {
            listState.scrollToItem(maxOf(0, selected - 1))
        }
    }
    LazyColumn(state = listState, modifier = Modifier.heightIn(max = DROPDOWN_MAX_HEIGHT).padding(vertical = 6.dp)) {
        itemsIndexed(candidates, key = { _, member -> member.id }) { position, member ->
            CandidateRow(member, nameOf(member), position == selected, { onHover(position) }, { onPick(member) })
        }
    }
}

@Composable
private fun CandidateRow(member: AccountId, name: String, selected: Boolean, onHover: () -> Unit, onPick: () -> Unit) {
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
        YapAvatar(member, name, size = 24.dp)
        BasicText(
            name,
            style = yapType.bodySm.copy(color = colors.textDefault),
            modifier = Modifier.padding(start = 10.dp),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}
