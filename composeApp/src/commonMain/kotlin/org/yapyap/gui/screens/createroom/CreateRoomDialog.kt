package org.yapyap.gui.screens.createroom

import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Plus
import compose.icons.fontawesomeicons.solid.Times
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.AccountPickRow
import org.yapyap.gui.components.LocalWidthClass
import org.yapyap.gui.components.WidthClass
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.components.YapModal
import org.yapyap.gui.components.YapTextField
import org.yapyap.gui.screens.shell.accountRoleText
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.protocol.AccountId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.common_cancel
import yapyap.composeapp.generated.resources.common_create
import yapyap.composeapp.generated.resources.create_empty_roster
import yapyap.composeapp.generated.resources.create_name_hint
import yapyap.composeapp.generated.resources.create_no_match
import yapyap.composeapp.generated.resources.create_search_hint
import yapyap.composeapp.generated.resources.create_title
import yapyap.composeapp.generated.resources.desc_close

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
    val compact = LocalWidthClass.current == WidthClass.Compact
    fun create() {
        if (canCreate) onCreate(name.trim(), selected)
    }
    YapModal(
        onDismiss = onDismiss,
        maxWidth = DIALOG_MAX_WIDTH,
        onConfirm = ::create,
        confirmEnabled = canCreate,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            BasicText(
                stringResource(Res.string.create_title),
                style = yapType.headingXl.copy(color = colors.textStrong),
                modifier = Modifier.weight(1f),
            )
            YapIconButton(
                FontAwesomeIcons.Solid.Times,
                stringResource(Res.string.desc_close),
                onDismiss,
                size = 16.dp,
                tint = colors.textMuted,
                padding = 4.dp,
            )
        }
        Spacer(Modifier.height(12.dp))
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
        // A full screen (Compact) gives the roster the room the buttons leave.
        val rosterHeight = if (compact) Modifier.weight(1f) else Modifier.height(ROSTER_HEIGHT)
        LazyColumn(Modifier.fillMaxWidth().then(rosterHeight).padding(top = 8.dp)) {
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
        Spacer(Modifier.height(12.dp))
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.End) {
            YapButton(
                stringResource(Res.string.common_cancel),
                onClick = onDismiss,
                variant = YapButtonVariant.Secondary,
                icon = FontAwesomeIcons.Solid.Times,
            )
            Spacer(Modifier.width(8.dp))
            YapButton(
                stringResource(Res.string.common_create),
                onClick = ::create,
                enabled = canCreate,
                icon = FontAwesomeIcons.Solid.Plus,
            )
        }
    }
}
