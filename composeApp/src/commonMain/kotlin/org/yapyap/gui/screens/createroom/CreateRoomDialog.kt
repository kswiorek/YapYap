package org.yapyap.gui.screens.createroom

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import compose.icons.fontawesomeicons.solid.StickyNote
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.AccountMultiPicker
import org.yapyap.gui.components.WIDE_DIALOG_WIDTH
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapFormDialog
import org.yapyap.gui.components.YapModal
import org.yapyap.gui.components.YapTextField
import org.yapyap.gui.screens.shell.profileExcerpt
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.common_cancel
import yapyap.composeapp.generated.resources.common_create
import yapyap.composeapp.generated.resources.create_duplicate_many
import yapyap.composeapp.generated.resources.create_duplicate_one
import yapyap.composeapp.generated.resources.create_duplicate_show
import yapyap.composeapp.generated.resources.create_duplicate_title
import yapyap.composeapp.generated.resources.create_duplicate_yes
import yapyap.composeapp.generated.resources.create_empty_roster
import yapyap.composeapp.generated.resources.create_name_hint
import yapyap.composeapp.generated.resources.create_no_match
import yapyap.composeapp.generated.resources.create_search_hint
import yapyap.composeapp.generated.resources.create_title
import yapyap.composeapp.generated.resources.room_self_title

/**
 * Picks members for a new group room. While [creating] is set the confirm button and Enter are disabled,
 * so a double press cannot create two rooms. The local account is never offered. When [existing] finds a
 * conversation with the chosen members already, a prompt asks before a second room is made: Show opens that one
 * through [onShowExisting], Cancel closes the prompt, Yes creates the room anyway.
 */
@Composable
fun CreateRoomDialog(
    accounts: List<AccountView>,
    localId: AccountId?,
    defaults: Set<AccountId>,
    creating: Boolean,
    existing: (Set<AccountId>) -> RoomId?,
    onShowExisting: (RoomId) -> Unit,
    /** Opens the account's own room, which is no room to create; null while there is none. */
    onOpenNotes: (() -> Unit)?,
    onDismiss: () -> Unit,
    onCreate: (name: String, members: Set<AccountId>) -> Unit,
) {
    var name by remember { mutableStateOf("") }
    var selected by remember { mutableStateOf(setOf<AccountId>()) }
    var duplicate by remember { mutableStateOf<RoomId?>(null) }
    val others = remember(accounts, localId) { accounts.filter { it.accountId != localId } }
    YapFormDialog(
        title = stringResource(Res.string.create_title),
        maxContentWidth = WIDE_DIALOG_WIDTH,
        confirmLabel = stringResource(Res.string.common_create),
        confirmIcon = FontAwesomeIcons.Solid.Plus,
        confirmEnabled = selected.isNotEmpty() && !creating,
        onConfirm = {
            val found = existing(selected)
            if (found == null) onCreate(name.trim(), selected) else duplicate = found
        },
        onDismiss = onDismiss,
    ) {
        onOpenNotes?.let {
            YapButton(
                stringResource(Res.string.room_self_title),
                onClick = it,
                variant = YapButtonVariant.Secondary,
                modifier = Modifier.fillMaxWidth().padding(bottom = 8.dp),
                icon = FontAwesomeIcons.Solid.StickyNote,
            )
        }
        YapTextField(name, { name = it }, placeholder = stringResource(Res.string.create_name_hint))
        Spacer(Modifier.height(8.dp))
        AccountMultiPicker(
            candidates = others,
            defaults = defaults,
            selected = selected,
            onToggle = { selected = if (it in selected) selected - it else selected + it },
            searchPlaceholder = stringResource(Res.string.create_search_hint),
            emptyText = { query ->
                if (others.isEmpty()) stringResource(Res.string.create_empty_roster)
                else stringResource(Res.string.create_no_match, query)
            },
            modifier = Modifier.padding(top = 8.dp),
            subtitle = { profileExcerpt(it.accountId) },
        )
    }
    duplicate?.let { room ->
        DuplicateConversationPrompt(
            several = selected.size > 1,
            onShow = { onShowExisting(room) },
            onCancel = { duplicate = null },
            onYes = {
                duplicate = null
                onCreate(name.trim(), selected)
            },
        )
    }
}

/** The question when the chosen members already have a conversation: Show it, Cancel, or Yes to create another. */
@Composable
private fun DuplicateConversationPrompt(several: Boolean, onShow: () -> Unit, onCancel: () -> Unit, onYes: () -> Unit) {
    YapModal(onDismiss = onCancel, maxWidth = WIDE_DIALOG_WIDTH) {
        BasicText(
            stringResource(Res.string.create_duplicate_title),
            style = yapType.headingLg.copy(color = yapColors.textStrong),
        )
        BasicText(
            stringResource(if (several) Res.string.create_duplicate_many else Res.string.create_duplicate_one),
            style = yapType.bodySm.copy(color = yapColors.textSubtle),
            modifier = Modifier.padding(top = 8.dp),
        )
        Row(
            Modifier.fillMaxWidth().padding(top = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
        ) {
            YapButton(stringResource(Res.string.create_duplicate_show), onShow, variant = YapButtonVariant.Primary)
            YapButton(stringResource(Res.string.common_cancel), onCancel, variant = YapButtonVariant.Secondary)
            YapButton(stringResource(Res.string.create_duplicate_yes), onYes, variant = YapButtonVariant.Secondary)
        }
    }
}
