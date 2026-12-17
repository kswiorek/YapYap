package org.yapyap.gui.screens.setup

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Times
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.OnboardingState
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.common_cancel
import yapyap.composeapp.generated.resources.newcomer_delivered
import yapyap.composeapp.generated.resources.newcomer_no_code_saved
import yapyap.composeapp.generated.resources.newcomer_read_only
import yapyap.composeapp.generated.resources.newcomer_sending
import yapyap.composeapp.generated.resources.newcomer_sending_note
import yapyap.composeapp.generated.resources.newcomer_syncing
import yapyap.composeapp.generated.resources.newcomer_tap_to_view
import yapyap.composeapp.generated.resources.newcomer_waiting_sponsor

/**
 * Newcomer-side progress banner (S1 step 2/3, live in the shell): the
 * orchestrator is already Running while the newcomer waits for the sponsor's
 * intro, so this renders from `runtime.onboarding.newcomerState`, not from
 * setup. Outside a running onboarding it shows only while [readOnly] (this device is not
 * confirmed yet, e.g. after its session ended), and then without Cancel.
 *
 * The banner is clickable while [onShowCode] is non-null: it reopens the
 * invite overlay (code + future QR), so dismissing the overlay never strands
 * the join. The Cancel button stays independent — pressing it does not open
 * the overlay.
 */
@Composable
fun NewcomerStatusBanner(
    state: OnboardingState,
    readOnly: Boolean,
    onShowCode: (() -> Unit)?,
    onCancel: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    val line = when (state) {
        OnboardingState.AWAITING_INTRO -> stringResource(Res.string.newcomer_waiting_sponsor)
        OnboardingState.REQUEST_SENT -> stringResource(Res.string.newcomer_sending)
        OnboardingState.REQUEST_DELIVERED -> stringResource(Res.string.newcomer_delivered)
        OnboardingState.SYNCING -> stringResource(Res.string.newcomer_syncing)
        OnboardingState.IDLE, OnboardingState.COMPLETE, OnboardingState.TIMED_OUT ->
            if (readOnly) stringResource(Res.string.newcomer_read_only) else return
    }
    val showsInvite = state == OnboardingState.AWAITING_INTRO && onShowCode != null
    Row(
        modifier.fillMaxWidth().background(colors.bgSurfaceHigh)
            .then(if (onShowCode != null && showsInvite) Modifier.clickable { onShowCode() } else Modifier)
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            BasicText(
                line,
                style = yapType.bodySm.copy(color = colors.textDefault),
            )
            when {
                showsInvite -> BasicText(
                    stringResource(Res.string.newcomer_tap_to_view),
                    style = yapType.bodyXs.copy(color = colors.textMuted),
                    modifier = Modifier.padding(top = 2.dp),
                )
                // Recovery path: there is no invite code at all, so never point at one.
                // Delivery can take minutes while Tor connects; the request keeps retrying.
                state == OnboardingState.REQUEST_SENT -> BasicText(
                    stringResource(Res.string.newcomer_sending_note),
                    style = yapType.bodyXs.copy(color = colors.textMuted),
                    modifier = Modifier.padding(top = 2.dp),
                )

                // Invite path with no staged bytes: setup codes live only in process memory, so a
                // restart (or an old Done) loses them while core's session persists. Never a dead
                // end — say so and point at the way out (cancel, reset, fresh setup).
                state == OnboardingState.AWAITING_INTRO -> BasicText(
                    stringResource(Res.string.newcomer_no_code_saved),
                    style = yapType.bodyXs.copy(color = colors.warning),
                    modifier = Modifier.padding(top = 2.dp),
                )
            }
        }
        if (state.inProgress) {
            YapButton(
                stringResource(Res.string.common_cancel),
                onClick = onCancel,
                variant = YapButtonVariant.Secondary,
                modifier = Modifier.padding(start = 12.dp),
                icon = FontAwesomeIcons.Solid.Times,
            )
        }
    }
}
