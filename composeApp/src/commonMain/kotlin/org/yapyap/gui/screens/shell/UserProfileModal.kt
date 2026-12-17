package org.yapyap.gui.screens.shell

import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Pen
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.theme.yapColors
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.space.SpaceRoleView
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.profile_editor_title

/**
 * [account]'s profile as a modal; the local account also gets a button that switches to the editor via [onEdit].
 * [roles] are the custom roles the account holds in the space the profile was opened from, shown as chips.
 */
@Composable
fun UserProfileModal(
    account: AccountView,
    isLocal: Boolean,
    onEdit: () -> Unit,
    onDismiss: () -> Unit,
    roles: List<SpaceRoleView> = emptyList(),
) {
    ProfileModalFrame(onDismiss) {
        ProfileHeader(account, ringColor = yapColors.bgSurface)
        ProfileDetails(account, Modifier.padding(top = 8.dp))
        if (roles.isNotEmpty()) SpaceRoleChips(
            roles,
            Modifier.padding(start = 12.dp, end = 12.dp, top = 12.dp)
        )
        if (isLocal && !LocalReadOnly.current) {
            YapButton(
                stringResource(Res.string.profile_editor_title),
                onClick = onEdit,
                variant = YapButtonVariant.Secondary,
                modifier = Modifier.padding(start = 12.dp, top = 16.dp),
                icon = FontAwesomeIcons.Solid.Pen,
            )
        }
    }
}
