package org.yapyap.gui.screens.managespace

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.unit.dp
import androidx.compose.ui.zIndex
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.ChevronDown
import compose.icons.fontawesomeicons.solid.ChevronUp
import compose.icons.fontawesomeicons.solid.InfoCircle
import compose.icons.fontawesomeicons.solid.Plus
import compose.icons.fontawesomeicons.solid.Users
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.NavColumn
import org.yapyap.gui.components.NavGroupLabel
import org.yapyap.gui.components.NavItem
import org.yapyap.gui.components.ReorderDrag
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.state.RoleDraft
import org.yapyap.gui.state.SpaceDraft
import org.yapyap.gui.state.SpaceRoles
import org.yapyap.gui.theme.yapColors
import org.yapyap.protocol.RoleId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.manage_space_members
import yapyap.composeapp.generated.resources.manage_space_nav_membership
import yapyap.composeapp.generated.resources.manage_space_nav_roles
import yapyap.composeapp.generated.resources.manage_space_nav_space
import yapyap.composeapp.generated.resources.manage_space_overview
import yapyap.composeapp.generated.resources.space_role_default_name
import yapyap.composeapp.generated.resources.space_role_move_down
import yapyap.composeapp.generated.resources.space_role_move_up
import yapyap.composeapp.generated.resources.space_role_new
import yapyap.composeapp.generated.resources.space_role_new_name
import yapyap.composeapp.generated.resources.space_role_unnamed
import kotlin.uuid.Uuid

private val DOT_SIZE = 12.dp

/** The name a role shows in the nav and as its pane's title: its own name, else "Everyone" for the default role. */
@Composable
internal fun roleDisplayName(role: RoleDraft, draft: SpaceDraft): String =
    role.name.trim().ifEmpty { null } ?: stringResource(
        if (role.roleId == draft.defaultRole.roleId) Res.string.space_role_default_name else Res.string.space_role_unnamed,
    )

/**
 * The nav of the manage dialog: a Space group with the overview, a Roles group with the default role, the custom
 * roles in draft order (each with its colour dot; a custom role is reordered by dragging it, or with the up/down
 * buttons the selected one gets) and a New role item that creates a role at the top and selects it, then a Membership
 * group with the members. Reordering and
 * creating change [draft] through [onDraft]; a drag moves the role in the draft each time it passes a neighbour's
 * middle ([ReorderDrag]).
 */
@Composable
internal fun ManageSpaceNav(
    draft: SpaceDraft,
    selected: ManageSelection,
    onSelect: (ManageSelection) -> Unit,
    onDraft: (SpaceDraft) -> Unit,
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    val newRoleName = stringResource(Res.string.space_role_new_name)
    val drag = remember { ReorderDrag<RoleId>() }
    // The drag gesture outlives recompositions: it reads the latest draft, not the one it started with.
    val currentDraft by rememberUpdatedState(draft)
    val currentOnDraft by rememberUpdatedState(onDraft)
    NavColumn(modifier) {
        NavGroupLabel(stringResource(Res.string.manage_space_nav_space))
        NavItem(
            stringResource(Res.string.manage_space_overview),
            FontAwesomeIcons.Solid.InfoCircle,
            selected == ManageSelection.Overview,
            { onSelect(ManageSelection.Overview) },
        )
        NavGroupLabel(stringResource(Res.string.manage_space_nav_roles))
        RoleNavItem(
            draft.defaultRole,
            draft,
            selected,
            onSelect,
            onDraft,
            enabled,
            canMoveUp = false,
            canMoveDown = false
        )
        draft.roles.forEachIndexed { index, role ->
            // Keyed so a role keeps its node, and its running drag, as it moves through the list.
            key(role.roleId) {
                val dragging = drag.dragged == role.roleId
                RoleNavItem(
                    role, draft, selected, onSelect, onDraft, enabled,
                    canMoveUp = index > 0,
                    canMoveDown = index < draft.roles.lastIndex,
                    modifier = Modifier
                        .onSizeChanged { drag.report(role.roleId, it.height.toFloat()) }
                        .zIndex(if (dragging) 1f else 0f)
                        .graphicsLayer {
                            if (dragging) {
                                translationY = drag.offset
                                shadowElevation = 8.dp.toPx()
                            }
                        }
                        .pointerInput(role.roleId, enabled) {
                            if (!enabled) return@pointerInput
                            detectDragGestures(
                                onDragStart = { drag.start(role.roleId) },
                                onDrag = { change, amount ->
                                    change.consume()
                                    val step = drag.move(amount.y, currentDraft.roles.map { it.roleId })
                                    if (step != 0) currentOnDraft(currentDraft.moved(role.roleId, up = step < 0))
                                },
                                onDragEnd = { drag.finish() },
                                onDragCancel = { drag.finish() },
                            )
                        },
                )
            }
        }
        NavItem(
            stringResource(Res.string.space_role_new),
            FontAwesomeIcons.Solid.Plus,
            selected = false,
            onClick = {
                if (enabled) {
                    val created = RoleId(Uuid.random())
                    onDraft(draft.withNewRole(created, newRoleName))
                    onSelect(ManageSelection.Role(created))
                }
            },
        )
        NavGroupLabel(stringResource(Res.string.manage_space_nav_membership))
        NavItem(
            stringResource(Res.string.manage_space_members),
            FontAwesomeIcons.Solid.Users,
            selected == ManageSelection.Members,
            { onSelect(ManageSelection.Members) },
        )
    }
}

@Composable
private fun RoleNavItem(
    role: RoleDraft,
    draft: SpaceDraft,
    selected: ManageSelection,
    onSelect: (ManageSelection) -> Unit,
    onDraft: (SpaceDraft) -> Unit,
    enabled: Boolean,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    val isSelected = selected == ManageSelection.Role(role.roleId)
    val custom = role.roleId != draft.defaultRole.roleId
    NavItem(
        roleDisplayName(role, draft),
        isSelected,
        { onSelect(ManageSelection.Role(role.roleId)) },
        modifier = modifier,
        leading = {
            val colour = SpaceRoles.parseColour(role.colour)
            Box(
                Modifier.size(DOT_SIZE).background(colour ?: colors.borderStrong, CircleShape)
                    .border(1.dp, colors.borderStrong, CircleShape),
            )
        },
        trailing = {
            if (isSelected && custom) {
                Row {
                    YapIconButton(
                        FontAwesomeIcons.Solid.ChevronUp,
                        stringResource(Res.string.space_role_move_up),
                        { onDraft(draft.moved(role.roleId, up = true)) },
                        size = 12.dp,
                        padding = 4.dp,
                        enabled = canMoveUp && enabled,
                    )
                    YapIconButton(
                        FontAwesomeIcons.Solid.ChevronDown,
                        stringResource(Res.string.space_role_move_down),
                        { onDraft(draft.moved(role.roleId, up = false)) },
                        size = 12.dp,
                        padding = 4.dp,
                        enabled = canMoveDown && enabled,
                    )
                }
            }
        },
    )
}
