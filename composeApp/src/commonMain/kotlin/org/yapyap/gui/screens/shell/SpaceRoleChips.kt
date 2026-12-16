package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.state.SpaceRoles
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.space.SpaceRoleView
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.space_role_default_name
import yapyap.composeapp.generated.resources.space_role_unnamed

/** The name of [role]: its own, else "Everyone" for the default role and "Role" for a custom one. */
@Composable
fun roleDisplayName(role: SpaceRoleView, isDefault: Boolean): String =
    SpaceRoles.name(role) ?: stringResource(
        if (isDefault) Res.string.space_role_default_name else Res.string.space_role_unnamed,
    )

/** [roles] as chips that wrap: a dot and a border in each role's colour, then its name. */
@Composable
fun SpaceRoleChips(roles: List<SpaceRoleView>, modifier: Modifier = Modifier) {
    FlowRow(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(6.dp),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        roles.forEach { SpaceRoleChip(it) }
    }
}

@Composable
private fun SpaceRoleChip(role: SpaceRoleView) {
    val colors = yapColors
    val tint = SpaceRoles.colour(role)
    Row(
        Modifier.border(1.dp, tint ?: colors.borderStrong, RoundedCornerShape(50))
            .padding(horizontal = 8.dp, vertical = 3.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(10.dp).background(tint ?: colors.borderStrong, CircleShape))
        BasicText(
            roleDisplayName(role, isDefault = false),
            style = yapType.bodyXs.copy(color = colors.textDefault),
            modifier = Modifier.padding(start = 6.dp),
            maxLines = 1,
        )
    }
}
