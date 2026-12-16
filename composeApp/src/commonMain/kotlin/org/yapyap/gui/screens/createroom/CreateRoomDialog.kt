package org.yapyap.gui.screens.createroom

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Plus
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.AccountMultiPicker
import org.yapyap.gui.components.WIDE_DIALOG_WIDTH
import org.yapyap.gui.components.YapFormDialog
import org.yapyap.gui.components.YapTextField
import org.yapyap.gui.screens.shell.accountRoleText
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.protocol.AccountId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.common_create
import yapyap.composeapp.generated.resources.create_empty_roster
import yapyap.composeapp.generated.resources.create_name_hint
import yapyap.composeapp.generated.resources.create_no_match
import yapyap.composeapp.generated.resources.create_search_hint
import yapyap.composeapp.generated.resources.create_title

/**
 * Picks members for a new room. While [creating] is set the confirm button and Enter are disabled,
 * so a double press cannot create two rooms. The local account is never offered.
 */
@Composable
fun CreateRoomDialog(
    accounts: List<AccountView>,
    localId: AccountId?,
    creating: Boolean,
    onDismiss: () -> Unit,
    onCreate: (name: String, members: Set<AccountId>) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf(setOf<AccountId>()) }
    val others = remember(accounts, localId) { accounts.filter { it.accountId != localId } }
    YapFormDialog(
        title = stringResource(Res.string.create_title),
        maxContentWidth = WIDE_DIALOG_WIDTH,
        confirmLabel = stringResource(Res.string.common_create),
        confirmIcon = FontAwesomeIcons.Solid.Plus,
        confirmEnabled = selected.isNotEmpty() && !creating,
        onConfirm = { onCreate(name.trim(), selected) },
        onDismiss = onDismiss,
    ) {
        YapTextField(name, { name = it }, placeholder = stringResource(Res.string.create_name_hint))
        Spacer(Modifier.height(8.dp))
        AccountMultiPicker(
            candidates = others,
            selected = selected,
            onToggle = { selected = if (it in selected) selected - it else selected + it },
            searchPlaceholder = stringResource(Res.string.create_search_hint),
            emptyText = { query ->
                if (others.isEmpty()) stringResource(Res.string.create_empty_roster)
                else stringResource(Res.string.create_no_match, query)
            },
            modifier = Modifier.padding(top = 8.dp),
            subtitle = { accountRoleText(it.role) },
        )
    }
}
