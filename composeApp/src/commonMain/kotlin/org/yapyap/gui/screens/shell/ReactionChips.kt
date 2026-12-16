package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.hoverable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Regular
import compose.icons.fontawesomeicons.regular.Smile
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.YapTooltip
import org.yapyap.gui.state.Mark
import org.yapyap.gui.state.MarkKey
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.message.ReactionSummary
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.msg_action_add_reaction
import yapyap.composeapp.generated.resources.room_unknown_user

private val ChipHeight = 24.dp

/**
 * [reactions] of [target] as the user wants them: the pending [marks] of the local account [me] applied,
 * so a toggled chip counts them in or out before the core has published it. A chip left with nobody is dropped.
 */
internal fun reactionsWithMarks(
    reactions: List<ReactionSummary>,
    marks: Map<MarkKey, Mark>,
    target: MessageId,
    me: AccountId?,
): List<ReactionSummary> {
    if (me == null) return reactions
    val wanted = marks.mapNotNull { (key, mark) ->
        (key as? MarkKey.Reaction)?.takeIf { it.target == target }?.let { it.key to mark.desired }
    }.toMap()
    if (wanted.isEmpty()) return reactions
    val applied = reactions.mapNotNull { summary ->
        when (wanted[summary.key]) {
            true -> if (summary.includesMe) summary else summary.copy(
                accounts = summary.accounts + me,
                includesMe = true
            )

            false -> if (summary.includesMe) summary.copy(
                accounts = summary.accounts - me,
                includesMe = false
            ) else summary

            null -> summary
        }
    }.filter { it.accounts.isNotEmpty() }
    val shown = reactions.mapTo(HashSet()) { it.key }
    return applied + wanted.filter { (key, add) -> add && key !in shown }.keys.map {
        ReactionSummary(
            it,
            listOf(me),
            true
        )
    }
}

/** The chips under a message: one per reaction key with its count, and a trailing one that adds another. */
@Composable
internal fun ReactionChips(
    reactions: List<ReactionSummary>,
    names: Map<AccountId, String>,
    onToggle: (key: String, add: Boolean) -> Unit,
    onAdd: () -> Unit,
    /** False where the room withholds `REACT`: the chips only show, and nothing adds one. */
    canReact: Boolean,
    modifier: Modifier = Modifier,
) {
    val unknown = stringResource(Res.string.room_unknown_user)
    FlowRow(
        modifier,
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        reactions.forEach { summary ->
            YapTooltip(summary.accounts.joinToString(", ") { names[it] ?: unknown }) {
                ReactionChip(summary, enabled = canReact, onClick = { onToggle(summary.key, !summary.includesMe) })
            }
        }
        if (canReact) {
            YapTooltip(stringResource(Res.string.msg_action_add_reaction)) {
                ChipFrame(selected = false, enabled = true, onClick = onAdd) {
                    Icon(
                        FontAwesomeIcons.Regular.Smile,
                        stringResource(Res.string.msg_action_add_reaction),
                        Modifier.size(14.dp),
                        yapColors.iconDefault,
                    )
                }
            }
        }
    }
}

@Composable
private fun ReactionChip(summary: ReactionSummary, enabled: Boolean, onClick: () -> Unit) {
    val colors = yapColors
    ChipFrame(summary.includesMe, enabled, onClick) {
        BasicText(summary.key, style = yapType.bodyMd, maxLines = 1)
        Spacer(Modifier.width(6.dp))
        BasicText(
            summary.accounts.size.toString(),
            style = yapType.bodyXsMedium.copy(color = if (summary.includesMe) colors.textBrand else colors.textSubtle),
            maxLines = 1,
        )
    }
}

@Composable
private fun ChipFrame(selected: Boolean, enabled: Boolean, onClick: () -> Unit, content: @Composable () -> Unit) {
    val colors = yapColors
    val shape = RoundedCornerShape(YapRadius.sm)
    val hover = remember { MutableInteractionSource() }
    val hovered by hover.collectIsHoveredAsState()
    Row(
        Modifier.height(ChipHeight)
            .clip(shape)
            .background(
                when {
                    selected -> colors.mentionBg
                    hovered && enabled -> colors.bgSurfaceHigh
                    else -> colors.bgSurface
                },
            )
            .border(1.dp, if (selected) colors.brand else colors.borderNormal, shape)
            .hoverable(hover)
            .clickable(
                interactionSource = hover,
                indication = null,
                enabled = enabled,
                role = Role.Button,
                onClick = onClick
            )
            .padding(horizontal = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        content()
    }
}
