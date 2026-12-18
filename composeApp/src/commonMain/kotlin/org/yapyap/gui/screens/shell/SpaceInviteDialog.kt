package org.yapyap.gui.screens.shell

import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.UserPlus
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.AccountMultiPicker
import org.yapyap.gui.components.WIDE_DIALOG_WIDTH
import org.yapyap.gui.components.YapFormDialog
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.protocol.AccountId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.space_invite_confirm
import yapyap.composeapp.generated.resources.space_invite_empty
import yapyap.composeapp.generated.resources.space_invite_invited
import yapyap.composeapp.generated.resources.space_invite_search
import yapyap.composeapp.generated.resources.space_invite_title

/**
 * Picks the accounts to invite to the space [spaceName] from [candidates]; [invited] are already invited and get their
 * offer again. [sending] disables the confirm while the invitations go out.
 */
@Composable
fun SpaceInviteDialog(
    spaceName: String,
    candidates: List<AccountView>,
    defaults: Set<AccountId>,
    invited: Set<AccountId>,
    sending: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (Set<AccountId>) -> Unit,
) {
    var selected by remember { mutableStateOf(emptySet<AccountId>()) }
    val sorted = remember(candidates) { candidates.sortedBy { it.displayName.lowercase() } }
    val invitedNote = stringResource(Res.string.space_invite_invited)
    YapFormDialog(
        title = stringResource(Res.string.space_invite_title, spaceName),
        maxContentWidth = WIDE_DIALOG_WIDTH,
        confirmLabel = stringResource(Res.string.space_invite_confirm),
        confirmIcon = FontAwesomeIcons.Solid.UserPlus,
        confirmEnabled = selected.isNotEmpty() && !sending,
        onConfirm = { onConfirm(selected) },
        onDismiss = onDismiss,
    ) {
        AccountMultiPicker(
            candidates = sorted,
            defaults = defaults,
            selected = selected,
            onToggle = { selected = if (it in selected) selected - it else selected + it },
            searchPlaceholder = stringResource(Res.string.space_invite_search),
            emptyText = { stringResource(Res.string.space_invite_empty) },
            subtitle = { if (it.accountId in invited) invitedNote else null },
        )
    }
}
