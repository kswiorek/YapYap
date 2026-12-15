package org.yapyap.gui.screens.managespace

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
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
import compose.icons.fontawesomeicons.solid.Check
import compose.icons.fontawesomeicons.solid.Undo
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.ConfirmDialog
import org.yapyap.gui.components.NavPane
import org.yapyap.gui.components.NavPanel
import org.yapyap.gui.components.PaneTitle
import org.yapyap.gui.components.ScrimOverlay
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapTextField
import org.yapyap.gui.state.RoomListItem
import org.yapyap.gui.state.SpaceDraft
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.space.SpaceDetails
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoleId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.common_reset
import yapyap.composeapp.generated.resources.common_save
import yapyap.composeapp.generated.resources.desc_close
import yapyap.composeapp.generated.resources.manage_space_description_hint
import yapyap.composeapp.generated.resources.manage_space_discard_body
import yapyap.composeapp.generated.resources.manage_space_discard_confirm
import yapyap.composeapp.generated.resources.manage_space_discard_title
import yapyap.composeapp.generated.resources.manage_space_name_hint
import yapyap.composeapp.generated.resources.manage_space_overview
import yapyap.composeapp.generated.resources.manage_space_title
import yapyap.composeapp.generated.resources.manage_space_unsaved
import yapyap.composeapp.generated.resources.space_role_delete
import yapyap.composeapp.generated.resources.space_role_delete_confirm
import yapyap.composeapp.generated.resources.space_role_delete_title

private val DESCRIPTION_HEIGHT = 96.dp

/**
 * Manages a space on a local draft of [details] (its [rooms] give the permission rows their names), in the layout of the settings window: a nav of the overview and the
 * roles ([ManageSpaceNav]) beside the pane of the selection (the overview's name and description, or a role's
 * settings, [RolePane]). Nothing is written until Save, which hands the draft to [onSave]; the unsaved-changes bar
 * under the panel appears while the draft differs from [details] as the dialog opened, with Reset (back to that
 * baseline) and Save, which is enabled only while the draft is valid. A save that stops part-way hands back the draft
 * rebased on what it wrote, which replaces the dialog's draft, so the next Save writes only the rest. While [saving] is
 * set the inputs are disabled and Save shows a spinner. Closing with an unsaved draft asks before discarding it.
 */
@Composable
fun ManageSpaceDialog(
    details: SpaceDetails,
    rooms: List<RoomListItem>,
    accountNames: Map<AccountId, String>,
    saving: Boolean,
    onDismiss: () -> Unit,
    onSave: (draft: SpaceDraft, onStopped: (SpaceDraft) -> Unit) -> Unit,
) {
    var draft by remember(details.spaceId) { mutableStateOf(SpaceDraft.of(details)) }
    var selection by remember(details.spaceId) { mutableStateOf<ManageSelection>(ManageSelection.Overview) }
    var pushed by remember(details.spaceId) { mutableStateOf(false) }
    var confirmingDiscard by remember { mutableStateOf(false) }
    var deleting by remember { mutableStateOf<RoleId?>(null) }
    val current = selection.resolved(draft)
    val canSave = draft.dirty && draft.valid && !saving
    fun save() {
        if (!canSave) return
        val saved = draft
        onSave(saved) { rebased ->
            selection = selection.rebased(saved, rebased)
            draft = rebased
        }
    }

    fun close() {
        if (draft.dirty) confirmingDiscard = true else onDismiss()
    }
    Box(Modifier.fillMaxSize()) {
        ScrimOverlay(onDismiss = if (saving) null else ::close) {
            NavPanel(
                title = stringResource(Res.string.manage_space_title),
                paneTitle = when (current) {
                    ManageSelection.Overview -> stringResource(Res.string.manage_space_overview)
                    is ManageSelection.Role -> draft.role(current.roleId)?.let { roleDisplayName(it, draft) }.orEmpty()
                },
                pushed = pushed,
                onBack = { pushed = false },
                onClose = ::close,
                closeDescription = stringResource(Res.string.desc_close),
                closeEnabled = !saving,
                nav = { navModifier ->
                    ManageSpaceNav(
                        draft = draft,
                        selected = current,
                        onSelect = {
                            selection = it
                            pushed = true
                        },
                        onDraft = { draft = it },
                        enabled = !saving,
                        modifier = navModifier,
                    )
                },
                pane = { paneModifier ->
                    NavPane(paneModifier) {
                        when (current) {
                            ManageSelection.Overview -> OverviewPane(draft, { draft = it }, enabled = !saving)

                            is ManageSelection.Role -> draft.role(current.roleId)?.let { role ->
                                RolePane(role, draft, { draft = it }, rooms, accountNames, !saving) { deleting = it }
                            }
                        }
                    }
                },
                footer = {
                    if (draft.dirty) {
                        UnsavedChangesBar(
                            canSave = canSave,
                            saving = saving,
                            onReset = {
                                draft = SpaceDraft.of(draft.baseline)
                            },
                            onSave = ::save,
                        )
                    }
                },
            )
        }
        if (confirmingDiscard) {
            ConfirmDialog(
                title = stringResource(Res.string.manage_space_discard_title),
                body = stringResource(Res.string.manage_space_discard_body),
                confirmLabel = stringResource(Res.string.manage_space_discard_confirm),
                onConfirm = onDismiss,
                onCancel = { confirmingDiscard = false },
            )
        }
        deleting?.let { roleId ->
            ConfirmDialog(
                title = stringResource(Res.string.space_role_delete_title),
                body = stringResource(Res.string.space_role_delete_confirm),
                confirmLabel = stringResource(Res.string.space_role_delete),
                onConfirm = {
                    draft = draft.withoutRole(roleId)
                    deleting = null
                },
                onCancel = { deleting = null },
            )
        }
    }
}

/** The space's name and description. */
@Composable
private fun OverviewPane(draft: SpaceDraft, onDraft: (SpaceDraft) -> Unit, enabled: Boolean) {
    PaneTitle(stringResource(Res.string.manage_space_overview))
    YapTextField(
        draft.name,
        { onDraft(draft.withName(it)) },
        placeholder = stringResource(Res.string.manage_space_name_hint),
        enabled = enabled,
    )
    Spacer(Modifier.height(8.dp))
    YapTextField(
        draft.description,
        { onDraft(draft.withDescription(it)) },
        modifier = Modifier.height(DESCRIPTION_HEIGHT),
        placeholder = stringResource(Res.string.manage_space_description_hint),
        singleLine = false,
        enabled = enabled,
    )
}

/** The bar under the panel while there are unsaved changes: the notice, Reset to the baseline and Save. */
@Composable
private fun UnsavedChangesBar(canSave: Boolean, saving: Boolean, onReset: () -> Unit, onSave: () -> Unit) {
    val colors = yapColors
    Row(
        Modifier.fillMaxWidth().background(colors.bgRaised).padding(horizontal = 16.dp, vertical = 12.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.End,
    ) {
        BasicText(
            stringResource(Res.string.manage_space_unsaved),
            style = yapType.bodyMd.copy(color = colors.textDefault),
            modifier = Modifier.weight(1f),
        )
        YapButton(
            stringResource(Res.string.common_reset),
            onClick = onReset,
            variant = YapButtonVariant.Secondary,
            enabled = !saving,
            icon = FontAwesomeIcons.Solid.Undo,
        )
        Spacer(Modifier.width(8.dp))
        YapButton(
            stringResource(Res.string.common_save),
            onClick = onSave,
            enabled = canSave,
            icon = FontAwesomeIcons.Solid.Check,
            loading = saving,
        )
    }
}
