package org.yapyap.gui.screens.shell

import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Times
import compose.icons.fontawesomeicons.solid.UserPlus
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.AccountPickRow
import org.yapyap.gui.components.ScrimOverlay
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapDialogCard
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.components.YapTextField
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.protocol.AccountId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.common_cancel
import yapyap.composeapp.generated.resources.desc_close
import yapyap.composeapp.generated.resources.space_invite_confirm
import yapyap.composeapp.generated.resources.space_invite_empty
import yapyap.composeapp.generated.resources.space_invite_invited
import yapyap.composeapp.generated.resources.space_invite_search
import yapyap.composeapp.generated.resources.space_invite_title

private val INVITE_MAX_WIDTH = 480.dp

/**
 * Picks the accounts to invite to the space [spaceName] from [candidates]; [invited] are already invited and get their
 * offer again. [sending] disables the confirm while the invitations go out.
 */
@Composable
fun SpaceInviteDialog(
    spaceName: String,
    candidates: List<AccountView>,
    invited: Set<AccountId>,
    sending: Boolean,
    onDismiss: () -> Unit,
    onConfirm: (Set<AccountId>) -> Unit,
) {
    val colors = yapColors
    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf(emptySet<AccountId>()) }
    val filtered = remember(candidates, query) {
        candidates.filter { query.isBlank() || it.displayName.contains(query, ignoreCase = true) }
            .sortedBy { it.displayName.lowercase() }
    }
    val invitedNote = stringResource(Res.string.space_invite_invited)
    val canConfirm = selected.isNotEmpty() && !sending

    fun confirm() {
        if (canConfirm) onConfirm(selected)
    }
    ScrimOverlay(
        onDismiss = onDismiss,
        maxContentWidth = INVITE_MAX_WIDTH,
        onConfirm = ::confirm,
        confirmEnabled = canConfirm,
    ) {
        YapDialogCard {
            Row(verticalAlignment = Alignment.CenterVertically) {
                BasicText(
                    stringResource(Res.string.space_invite_title, spaceName),
                    style = yapType.headingXl.copy(color = colors.textStrong),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                YapIconButton(
                    FontAwesomeIcons.Solid.Times,
                    stringResource(Res.string.desc_close),
                    onClick = onDismiss,
                    size = 16.dp,
                    tint = colors.textMuted,
                    padding = 4.dp,
                )
            }
            Spacer(Modifier.height(12.dp))
            YapTextField(query, { query = it }, placeholder = stringResource(Res.string.space_invite_search))
            if (filtered.isEmpty()) {
                BasicText(
                    stringResource(Res.string.space_invite_empty),
                    style = yapType.bodySm.copy(color = colors.textMuted),
                    modifier = Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 4.dp),
                )
            }
            LazyColumn(Modifier.fillMaxWidth().height(240.dp).padding(top = 8.dp)) {
                items(filtered, key = { it.accountId.id }) { account ->
                    val id = account.accountId
                    AccountPickRow(
                        account = account,
                        selected = id in selected,
                        onClick = { selected = if (id in selected) selected - id else selected + id },
                        subtitle = invitedNote.takeIf { id in invited },
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            Row(Modifier.fillMaxWidth()) {
                Spacer(Modifier.weight(1f))
                YapButton(
                    stringResource(Res.string.common_cancel),
                    onClick = onDismiss,
                    variant = YapButtonVariant.Secondary,
                    icon = FontAwesomeIcons.Solid.Times,
                )
                Spacer(Modifier.width(8.dp))
                YapButton(
                    stringResource(Res.string.space_invite_confirm),
                    onClick = ::confirm,
                    enabled = canConfirm,
                    icon = FontAwesomeIcons.Solid.UserPlus,
                )
            }
        }
    }
}
