package org.yapyap.gui.screens.createroom

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicText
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
import org.yapyap.gui.components.AccountPickRow
import org.yapyap.gui.components.YapFormDialog
import org.yapyap.gui.components.YapTextField
import org.yapyap.gui.screens.shell.accountRoleText
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.protocol.AccountId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.common_create
import yapyap.composeapp.generated.resources.create_empty_roster
import yapyap.composeapp.generated.resources.create_name_hint
import yapyap.composeapp.generated.resources.create_no_match
import yapyap.composeapp.generated.resources.create_search_hint
import yapyap.composeapp.generated.resources.create_title

private val DIALOG_MAX_WIDTH = 480.dp
private val ROSTER_HEIGHT = 240.dp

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
    val colors = yapColors
    var name by remember { mutableStateOf("") }
    var query by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf(setOf<AccountId>()) }
    val others = remember(accounts, localId) { accounts.filter { it.accountId != localId } }
    val filtered = remember(others, query) {
        if (query.isBlank()) others
        else others.filter { it.displayName.contains(query, ignoreCase = true) }
    }
    val canCreate = selected.isNotEmpty() && !creating
    fun create() {
        if (canCreate) onCreate(name.trim(), selected)
    }
    YapFormDialog(
        title = stringResource(Res.string.create_title),
        maxContentWidth = DIALOG_MAX_WIDTH,
        confirmLabel = stringResource(Res.string.common_create),
        confirmIcon = FontAwesomeIcons.Solid.Plus,
        confirmEnabled = canCreate,
        onConfirm = ::create,
        onDismiss = onDismiss,
    ) {
        YapTextField(name, { name = it }, placeholder = stringResource(Res.string.create_name_hint))
        Spacer(Modifier.height(8.dp))
        YapTextField(query, { query = it }, placeholder = stringResource(Res.string.create_search_hint))
        if (filtered.isEmpty()) {
            BasicText(
                if (others.isEmpty()) stringResource(Res.string.create_empty_roster)
                else stringResource(Res.string.create_no_match, query),
                style = yapType.bodySm.copy(color = colors.textMuted),
                modifier = Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 4.dp),
            )
        }
        LazyColumn(Modifier.fillMaxWidth().height(ROSTER_HEIGHT).padding(top = 8.dp)) {
            items(filtered, key = { it.accountId.id }) { account ->
                val isSelected = account.accountId in selected
                AccountPickRow(
                    account = account,
                    selected = isSelected,
                    onClick = {
                        selected = if (isSelected) selected - account.accountId else selected + account.accountId
                    },
                    subtitle = accountRoleText(account.role),
                )
            }
        }
    }
}
