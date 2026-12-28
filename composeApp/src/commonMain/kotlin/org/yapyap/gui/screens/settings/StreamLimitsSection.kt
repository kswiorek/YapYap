package org.yapyap.gui.screens.settings

import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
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
import compose.icons.fontawesomeicons.solid.Pen
import compose.icons.fontawesomeicons.solid.TachometerAlt
import compose.icons.fontawesomeicons.solid.TrashAlt
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.AccountPickList
import org.yapyap.gui.components.PaneTitle
import org.yapyap.gui.components.PersonRow
import org.yapyap.gui.components.WIDE_DIALOG_WIDTH
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapDialogFrame
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.prefs.ViewerLimit
import org.yapyap.gui.screens.shell.ViewerLimitDialog
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.IdentityStatus
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.call_limit_data_hour
import yapyap.composeapp.generated.resources.call_share_fps
import yapyap.composeapp.generated.resources.room_unknown_user
import yapyap.composeapp.generated.resources.settings_voice_limits
import yapyap.composeapp.generated.resources.settings_voice_limits_add
import yapyap.composeapp.generated.resources.settings_voice_limits_change
import yapyap.composeapp.generated.resources.settings_voice_limits_desc
import yapyap.composeapp.generated.resources.settings_voice_limits_pick
import yapyap.composeapp.generated.resources.settings_voice_limits_remove

/**
 * The people sent less of this user's screen share, by `AccountId.id` in [limits], and a way to add one before any call:
 * the same limits as a call's own ([ViewerLimitDialog]). [onChange] with [ViewerLimit.NONE] lifts them.
 */
@Composable
fun StreamLimitsSection(
    accounts: List<AccountView>,
    limits: Map<String, ViewerLimit>,
    onChange: (AccountId, ViewerLimit) -> Unit,
) {
    var picking by remember { mutableStateOf(false) }
    var editing by remember { mutableStateOf<AccountId?>(null) }
    val names = accounts.associate { it.accountId to it.displayName }
    val unknown = stringResource(Res.string.room_unknown_user)
    val others = accounts.filter { !it.isLocal && it.status == IdentityStatus.ACTIVE && it.accountId.id !in limits }

    Spacer(Modifier.height(16.dp))
    PaneTitle(stringResource(Res.string.settings_voice_limits))
    BasicText(
        stringResource(Res.string.settings_voice_limits_desc),
        style = yapType.bodySm.copy(color = yapColors.textMuted),
        modifier = Modifier.padding(bottom = 8.dp),
    )
    limits.map { (id, limit) -> Triple(AccountId(id), names[AccountId(id)] ?: unknown, limit) }
        .sortedBy { (_, name) -> name.lowercase() }
        .forEach { (account, name, limit) ->
            PersonRow(account, name, Modifier.padding(vertical = 6.dp), subtitle = limitLine(limit)) {
                YapIconButton(
                    FontAwesomeIcons.Solid.Pen,
                    stringResource(Res.string.settings_voice_limits_change, name),
                    onClick = { editing = account },
                    size = 14.dp,
                )
                YapIconButton(
                    FontAwesomeIcons.Solid.TrashAlt,
                    stringResource(Res.string.settings_voice_limits_remove, name),
                    onClick = { onChange(account, ViewerLimit.NONE) },
                    size = 14.dp,
                    tint = yapColors.danger,
                )
            }
        }
    YapButton(
        stringResource(Res.string.settings_voice_limits_add),
        onClick = { picking = true },
        modifier = Modifier.padding(top = 4.dp),
        variant = YapButtonVariant.Secondary,
        compact = true,
        enabled = others.isNotEmpty(),
        icon = FontAwesomeIcons.Solid.TachometerAlt,
    )

    if (picking) {
        SettingsDialog {
            YapDialogFrame(
                stringResource(Res.string.settings_voice_limits_pick),
                onDismiss = { picking = false },
                maxContentWidth = WIDE_DIALOG_WIDTH,
            ) {
                AccountPickList(
                    others.sortedBy { it.displayName.lowercase() },
                    selected = emptySet(),
                    onPick = {
                        picking = false
                        editing = it
                    },
                )
            }
        }
    }
    editing?.let { account ->
        SettingsDialog {
            ViewerLimitDialog(
                name = names[account] ?: unknown,
                limit = limits[account.id] ?: ViewerLimit.NONE,
                onChange = { onChange(account, it) },
                onDismiss = { editing = null },
            )
        }
    }
}

/** What [limit] holds a person to, in one line. */
@Composable
private fun limitLine(limit: ViewerLimit): String = listOfNotNull(
    limit.data?.let { stringResource(Res.string.call_limit_data_hour, it.megabytesPerHour) },
    limit.size?.let { "${it.size.height}p" },
    limit.frameRate?.let { stringResource(Res.string.call_share_fps, it.fps) },
).joinToString(" · ")
