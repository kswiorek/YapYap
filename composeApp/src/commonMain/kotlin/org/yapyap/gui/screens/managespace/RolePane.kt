package org.yapyap.gui.screens.managespace

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Times
import compose.icons.fontawesomeicons.solid.Trash
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.PaneTitle
import org.yapyap.gui.components.SettingsRow
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapSwitch
import org.yapyap.gui.components.YapTextField
import org.yapyap.gui.state.RoleDraft
import org.yapyap.gui.state.RoomListItem
import org.yapyap.gui.state.SpaceDraft
import org.yapyap.gui.state.SpaceRoles
import org.yapyap.gui.theme.parseHexColour
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoleId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.manage_space_display
import yapyap.composeapp.generated.resources.space_role_colour
import yapyap.composeapp.generated.resources.space_role_colour_none
import yapyap.composeapp.generated.resources.space_role_default_hint
import yapyap.composeapp.generated.resources.space_role_delete
import yapyap.composeapp.generated.resources.space_role_delete_desc
import yapyap.composeapp.generated.resources.space_role_hoist
import yapyap.composeapp.generated.resources.space_role_hoist_desc
import yapyap.composeapp.generated.resources.space_role_name_hint

private val SWATCH_SIZE = 22.dp
private val SECTION_GAP = 24.dp

/**
 * The settings of one role of [draft], for the pane of the manage dialog: Display (name, colour, and for a custom role
 * the hoist switch), Permissions ([RoleAccessMatrix]) and, for a custom role, Members ([RoleMembers]) and a Delete
 * row that asks [onDeleteRequest] (the dialog confirms). The default role is renamed and given access, never
 * hoisted, assigned or deleted. Every change goes to [onDraft]; while [enabled] is off (a save runs) the controls do
 * nothing.
 */
@Composable
internal fun RolePane(
    role: RoleDraft,
    draft: SpaceDraft,
    onDraft: (SpaceDraft) -> Unit,
    rooms: List<RoomListItem>,
    accountNames: Map<AccountId, String>,
    enabled: Boolean,
    onDeleteRequest: (RoleId) -> Unit,
) {
    val custom = role.roleId != draft.defaultRole.roleId
    PaneTitle(stringResource(Res.string.manage_space_display))
    RoleDisplay(role, custom, draft, onDraft, enabled)
    if (!custom) {
        BasicText(
            stringResource(Res.string.space_role_default_hint),
            style = yapType.bodySm.copy(color = yapColors.textMuted),
            modifier = Modifier.padding(top = 12.dp),
        )
    }
    Spacer(Modifier.height(SECTION_GAP))
    RoleAccessMatrix(role, draft, onDraft, rooms, enabled)
    if (custom) {
        Spacer(Modifier.height(SECTION_GAP))
        RoleMembers(role, draft, accountNames, onDraft, enabled)
        Spacer(Modifier.height(SECTION_GAP))
        SettingsRow(
            stringResource(Res.string.space_role_delete),
            stringResource(Res.string.space_role_delete_desc),
        ) {
            YapButton(
                stringResource(Res.string.space_role_delete),
                onClick = { onDeleteRequest(role.roleId) },
                variant = YapButtonVariant.Danger,
                enabled = enabled,
                compact = true,
                icon = FontAwesomeIcons.Solid.Trash,
            )
        }
    }
}

/** Name, colour swatches and, for a [custom] role, the hoist switch. */
@Composable
private fun RoleDisplay(
    role: RoleDraft,
    custom: Boolean,
    draft: SpaceDraft,
    onDraft: (SpaceDraft) -> Unit,
    enabled: Boolean,
) {
    val colors = yapColors
    YapTextField(
        role.name,
        { onDraft(draft.renamed(role.roleId, it)) },
        modifier = Modifier.fillMaxWidth(),
        placeholder = stringResource(Res.string.space_role_name_hint),
        enabled = enabled,
    )
    BasicText(
        stringResource(Res.string.space_role_colour),
        style = yapType.bodyXsMedium.copy(color = colors.textMuted),
        modifier = Modifier.padding(top = 12.dp, bottom = 6.dp),
    )
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Swatch(null, stringResource(Res.string.space_role_colour_none), role.colour == null, enabled) {
            onDraft(draft.coloured(role.roleId, null))
        }
        SpaceRoles.PALETTE.forEach { hex ->
            Swatch(hex, hex, role.colour.equals(hex, ignoreCase = true), enabled) {
                onDraft(draft.coloured(role.roleId, hex))
            }
        }
    }
    if (custom) {
        SettingsRow(
            stringResource(Res.string.space_role_hoist),
            stringResource(Res.string.space_role_hoist_desc),
            modifier = Modifier.padding(top = 4.dp),
        ) {
            YapSwitch(
                role.hoisted,
                { onDraft(draft.hoisted(role.roleId, it)) },
                enabled = enabled,
                label = stringResource(Res.string.space_role_hoist),
            )
        }
    }
}

/** A colour choice: the colour [hex] as a dot, or with a null [hex] the empty choice; ringed while [selected]. */
@Composable
private fun Swatch(hex: String?, label: String, selected: Boolean, enabled: Boolean, onClick: () -> Unit) {
    val colors = yapColors
    val fill: Color = parseHexColour(hex) ?: Color.Transparent
    Box(
        Modifier.size(SWATCH_SIZE).clip(CircleShape).background(fill)
            .border(if (selected) 2.dp else 1.dp, if (selected) colors.textStrong else colors.borderStrong, CircleShape)
            .clickable(enabled = enabled, onClick = onClick)
            .semantics { contentDescription = label },
        contentAlignment = Alignment.Center,
    ) {
        if (hex == null) {
            Icon(FontAwesomeIcons.Solid.Times, null, Modifier.size(10.dp), tint = colors.textMuted)
        }
    }
}
