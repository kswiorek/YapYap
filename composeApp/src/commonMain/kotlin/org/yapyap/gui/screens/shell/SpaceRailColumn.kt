package org.yapyap.gui.screens.shell

import androidx.compose.animation.core.animateDpAsState
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectDragGesturesAfterLongPress
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerInputChange
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.FolderOpen
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.components.YapSpaceIcon
import org.yapyap.gui.components.YapTooltip
import org.yapyap.gui.components.YapCountBadge
import org.yapyap.gui.prefs.RailSlot
import org.yapyap.gui.prefs.SpaceRail
import org.yapyap.gui.prefs.SpaceRailEntry
import org.yapyap.gui.platform.touchInput
import org.yapyap.gui.state.SpaceListItem
import org.yapyap.gui.state.SpaceRoles
import org.yapyap.gui.state.roomKey
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.protocol.SpaceId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.desc_space_folder
import kotlin.math.roundToInt

private val ROW_HEIGHT = 52.dp
private val ICON_SIZE = 48.dp
private val ROUND_CORNER = 24.dp
private val SQUARE_CORNER = 16.dp
private const val FOLDER_PREVIEW_COUNT = 4
private const val FOLDER_TINT_ALPHA = 0.2f
private const val ARCHIVED_ALPHA = 0.6f
private val FOLDER_NAME_MAX_WIDTH = 36.dp

/** The folder's own colour, else the brand colour, at the rail's tint. */
@Composable
private fun folderTint(folder: SpaceRailEntry.Folder): Color =
    (SpaceRoles.parseColour(folder.colour) ?: yapColors.brand).copy(alpha = FOLDER_TINT_ALPHA)

/** What the space part of the rail asks of the shell. */
class SpaceRailActions(
    val onSelect: (SpaceId) -> Unit,
    val onMoveSpace: (key: String, slot: RailSlot) -> Unit,
    val onMoveSpaceUp: (key: String) -> Unit,
    val onMoveSpaceDown: (key: String) -> Unit,
    val onMoveFolder: (id: String, index: Int) -> Unit,
    val onMoveFolderUp: (id: String) -> Unit,
    val onMoveFolderDown: (id: String) -> Unit,
    val onStack: (dragged: String, target: String) -> Unit,
    val onToggleFolder: (id: String) -> Unit,
    val onStyleFolder: (id: String, name: String?, colour: String?) -> Unit,
)

/**
 * The drag in progress and the icons' extents: the icon follows the pointer by [offset], and [drop] is where releasing
 * it would put it. The extents are frozen while an icon is dragged, as the dragged icon's own move would skew them.
 */
class RailDragState {
    private val bounds = HashMap<RailRef, RailItemBounds>()
    private var pointerStartY = 0f

    var dragged by mutableStateOf<RailRef?>(null)
        private set
    var offset by mutableStateOf(Offset.Zero)
        private set
    var drop by mutableStateOf<RailDrop?>(null)
        private set

    /** The window position of the scrolling content's top, for drawing in content coordinates. */
    var contentTop by mutableFloatStateOf(0f)

    fun report(item: RailItemBounds) {
        if (dragged == null) bounds[item.ref] = item
    }

    fun forget(ref: RailRef) {
        bounds.remove(ref)
    }

    fun start(ref: RailRef, localY: Float) {
        dragged = ref
        offset = Offset.Zero
        pointerStartY = (bounds[ref]?.top ?: 0f) + localY
        resolve()
    }

    fun move(delta: Offset) {
        offset += delta
        resolve()
    }

    /** Ends the drag and returns where it would have landed. */
    fun finish(): RailDrop? {
        val landing = drop
        dragged = null
        offset = Offset.Zero
        drop = null
        return landing
    }

    private fun resolve() {
        drop = dragged?.let { resolveRailDrop(it, pointerStartY + offset.y, bounds.values.toList()) }
    }
}

/**
 * The spaces and folders of [rail] in their own scrolling region (wheel and drag, no scrollbar). Icons are dragged to
 * reorder them: between icons inserts, over the middle of a space stacks into a folder.
 */
@Composable
fun SpaceRailColumn(
    rail: SpaceRail,
    spaces: List<SpaceListItem>,
    selected: SpaceId?,
    actions: SpaceRailActions,
    modifier: Modifier = Modifier,
) {
    val byKey = remember(spaces) { spaces.associateBy { roomKey(it.details.spaceId.roomId) } }
    val drag = remember { RailDragState() }
    val onDrop: (RailRef, RailDrop) -> Unit = { dragged, landing -> applyDrop(dragged, landing, actions) }
    Box(
        modifier.verticalScroll(rememberScrollState())
            .onGloballyPositioned { drag.contentTop = it.positionInRoot().y }) {
        Column(Modifier.fillMaxWidth()) {
            rail.entries.forEach { entry ->
                when (entry) {
                    is SpaceRailEntry.Space -> byKey[entry.key]?.let { space ->
                        SpaceRow(space, null, space.details.spaceId == selected, drag, actions, onDrop)
                    }

                    is SpaceRailEntry.Folder -> {
                        val members = entry.spaces.mapNotNull { byKey[it] }
                        if (entry.expanded) {
                            OpenFolder(entry, members, selected, drag, actions, onDrop)
                        } else {
                            ClosedFolder(entry, members, selected, drag, actions, onDrop)
                        }
                    }
                }
            }
        }
        val lineY = when (val landing = drag.drop) {
            is RailDrop.SpaceSlot -> landing.lineY
            is RailDrop.FolderSlot -> landing.lineY
            is RailDrop.IntoFolder, is RailDrop.Stack, null -> null
        }
        if (lineY != null) {
            Box(
                Modifier.offset { IntOffset(0, (lineY - drag.contentTop).roundToInt() - 1) }
                    .zIndex(2f)
                    .padding(horizontal = 12.dp).fillMaxWidth().height(3.dp)
                    .clip(CircleShape).background(yapColors.brand),
            )
        }
    }
}

private fun applyDrop(dragged: RailRef, landing: RailDrop, actions: SpaceRailActions) {
    when (landing) {
        is RailDrop.SpaceSlot -> if (dragged is RailRef.Space) actions.onMoveSpace(dragged.key, landing.slot)
        is RailDrop.IntoFolder ->
            if (dragged is RailRef.Space) actions.onMoveSpace(dragged.key, RailSlot(landing.folderId, landing.size))

        is RailDrop.Stack -> if (dragged is RailRef.Space) actions.onStack(dragged.key, landing.target)
        is RailDrop.FolderSlot -> if (dragged is RailRef.Folder) actions.onMoveFolder(dragged.id, landing.index)
    }
}

@Composable
private fun SpaceRow(
    space: SpaceListItem,
    container: String?,
    selected: Boolean,
    drag: RailDragState,
    actions: SpaceRailActions,
    onDrop: (RailRef, RailDrop) -> Unit,
) {
    val key = roomKey(space.details.spaceId.roomId)
    RailRow(
        ref = RailRef.Space(key),
        container = container,
        children = 0,
        drag = drag,
        onDrop = onDrop,
        selected = selected,
        badge = railBadge(listOf(space)),
        tooltip = space.details.name,
        restingCorner = ROUND_CORNER,
        onClick = { actions.onSelect(space.details.spaceId) },
    ) { shape ->
        YapSpaceIcon(
            space.details,
            ICON_SIZE,
            Modifier.alpha(if (space.details.archived) ARCHIVED_ALPHA else 1f),
            shape,
        )
    }
}

@Composable
private fun ClosedFolder(
    folder: SpaceRailEntry.Folder,
    members: List<SpaceListItem>,
    selected: SpaceId?,
    drag: RailDragState,
    actions: SpaceRailActions,
    onDrop: (RailRef, RailDrop) -> Unit,
) {
    RailRow(
        ref = RailRef.Folder(folder.id),
        container = null,
        children = members.size,
        drag = drag,
        onDrop = onDrop,
        selected = members.any { it.details.spaceId == selected },
        badge = railBadge(members),
        tooltip = folder.name ?: members.joinToString(", ") { it.details.name },
        restingCorner = SQUARE_CORNER,
        onClick = { actions.onToggleFolder(folder.id) },
    ) { shape ->
        FolderMenuHost(
            folder,
            { name, colour -> actions.onStyleFolder(folder.id, name, colour) },
            Modifier.size(ICON_SIZE).clip(shape).background(folderTint(folder)),
        ) {
            Column(Modifier.align(Alignment.Center), verticalArrangement = Arrangement.spacedBy(3.dp)) {
                members.take(FOLDER_PREVIEW_COUNT).chunked(2).forEach { pair ->
                    Row(horizontalArrangement = Arrangement.spacedBy(3.dp)) {
                        pair.forEach { YapSpaceIcon(it.details, 18.dp) }
                    }
                }
            }
        }
    }
}

@Composable
private fun OpenFolder(
    folder: SpaceRailEntry.Folder,
    members: List<SpaceListItem>,
    selected: SpaceId?,
    drag: RailDragState,
    actions: SpaceRailActions,
    onDrop: (RailRef, RailDrop) -> Unit,
) {
    val ref = RailRef.Folder(folder.id)
    DisposableEffect(ref) { onDispose { drag.forget(ref) } }
    Box(Modifier.fillMaxWidth().railDraggable(ref, null, members.size, drag, onDrop)) {
        Box(
            Modifier.matchParentSize().padding(start = 8.dp, end = 4.dp)
                .clip(RoundedCornerShape(SQUARE_CORNER))
                .background(folderTint(folder)),
        )
        Column(Modifier.fillMaxWidth()) {
            FolderMenuHost(
                folder,
                { name, colour -> actions.onStyleFolder(folder.id, name, colour) },
                Modifier.fillMaxWidth().height(32.dp),
            ) {
                Row(Modifier.align(Alignment.Center), verticalAlignment = Alignment.CenterVertically) {
                    YapIconButton(
                        FontAwesomeIcons.Solid.FolderOpen,
                        stringResource(Res.string.desc_space_folder),
                        { actions.onToggleFolder(folder.id) },
                        size = 14.dp,
                        padding = if (folder.name == null) 9.dp else 4.dp,
                    )
                    folder.name?.let {
                        YapTooltip(it) {
                            BasicText(
                                it,
                                style = yapType.bodyXs.copy(color = yapColors.textMuted),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.widthIn(max = FOLDER_NAME_MAX_WIDTH),
                            )
                        }
                    }
                }
            }
            members.forEach { space ->
                SpaceRow(space, folder.id, space.details.spaceId == selected, drag, actions, onDrop)
            }
        }
    }
}

/**
 * One draggable rail icon with its left pill (tall when selected, medium on hover, a dot when unread), tooltip and
 * mention badge. [content] draws the icon in its shape, a circle that turns into a rounded square on hover, while
 * selected or dragged, and while it is a drop target.
 */
@Composable
private fun RailRow(
    ref: RailRef,
    container: String?,
    children: Int,
    drag: RailDragState,
    onDrop: (RailRef, RailDrop) -> Unit,
    selected: Boolean,
    badge: RailBadge,
    tooltip: String,
    restingCorner: Dp,
    onClick: () -> Unit,
    content: @Composable (Shape) -> Unit,
) {
    val colors = yapColors
    DisposableEffect(ref) { onDispose { drag.forget(ref) } }
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val dragging = drag.dragged == ref
    val target = isDropTarget(drag.drop, ref)
    val corner by animateDpAsState(if (hovered || selected || dragging || target) SQUARE_CORNER else restingCorner)
    val pill by animateDpAsState(
        when {
            selected -> 40.dp
            hovered -> 20.dp
            badge.unread -> 8.dp
            else -> 0.dp
        },
    )
    val shape = RoundedCornerShape(corner)
    Row(
        Modifier.fillMaxWidth().height(ROW_HEIGHT).railDraggable(ref, container, children, drag, onDrop),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(
            Modifier.width(4.dp).height(pill).clip(RoundedCornerShape(topEnd = 2.dp, bottomEnd = 2.dp))
                .background(colors.textStrong)
        )
        Box(Modifier.weight(1f), contentAlignment = Alignment.Center) {
            YapTooltip(tooltip) {
                Box(
                    Modifier.size(ICON_SIZE)
                        .hoverable(interaction)
                        .clickable(
                            interactionSource = interaction,
                            indication = null,
                            role = Role.Button,
                            onClick = onClick
                        ),
                ) {
                    content(shape)
                    if (target) Box(Modifier.matchParentSize().border(2.dp, colors.brand, shape))
                    if (badge.mentions > 0) {
                        YapCountBadge(
                            badge.mentions,
                            Modifier.align(Alignment.BottomEnd).offset(4.dp, 4.dp),
                            ring = 3.dp,
                        )
                    }
                }
            }
        }
    }
}

private fun isDropTarget(landing: RailDrop?, ref: RailRef): Boolean = when (landing) {
    is RailDrop.Stack -> ref == RailRef.Space(landing.target)
    is RailDrop.IntoFolder -> ref == RailRef.Folder(landing.folderId)
    is RailDrop.SpaceSlot, is RailDrop.FolderSlot, null -> false
}

/** Reports the icon's extent, lifts and moves it while dragged; pointer drags at once, touch after a long press. */
@Composable
private fun Modifier.railDraggable(
    ref: RailRef,
    container: String?,
    children: Int,
    drag: RailDragState,
    onDrop: (RailRef, RailDrop) -> Unit,
): Modifier {
    val touch = touchInput()
    return this
        .onGloballyPositioned {
            val top = it.positionInRoot().y
            drag.report(RailItemBounds(ref, container, top, top + it.size.height, children))
        }
        .zIndex(if (drag.dragged == ref) 1f else 0f)
        .graphicsLayer {
            if (drag.dragged == ref) {
                translationX = drag.offset.x
                translationY = drag.offset.y
                shadowElevation = 12.dp.toPx()
            }
        }
        .pointerInput(ref, touch) {
            val start: (Offset) -> Unit = { drag.start(ref, it.y) }
            val move: (PointerInputChange, Offset) -> Unit = { change, amount ->
                change.consume()
                drag.move(amount)
            }
            val end: () -> Unit = { drag.finish()?.let { onDrop(ref, it) } }
            val cancel: () -> Unit = { drag.finish() }
            if (touch) {
                detectDragGesturesAfterLongPress(onDragStart = start, onDrag = move, onDragEnd = end, onDragCancel = cancel)
            } else {
                detectDragGestures(onDragStart = start, onDrag = move, onDragEnd = end, onDragCancel = cancel)
            }
        }
}
