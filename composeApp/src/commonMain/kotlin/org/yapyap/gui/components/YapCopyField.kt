package org.yapyap.gui.components

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Check
import compose.icons.fontawesomeicons.solid.Copy
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType

private const val MASKED_DOTS = "••••••••••••••••••••"

/**
 * A read-only secret field: one line of password dots that copies the real value when tapped. The secret never
 * enters the text layout — it only reaches the clipboard through [onCopy] — so a long invite code cannot wrap
 * or fill the window. [copyLabel] names the action for screen readers.
 */
@Composable
fun YapCopyField(
    copied: Boolean,
    copyLabel: String,
    onCopy: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    Row(
        modifier
            .yapTouchTarget()
            .fillMaxWidth()
            .clip(RoundedCornerShape(YapRadius.sm))
            .background(colors.bgApp.copy(alpha = 0.6f))
            .border(1.dp, if (copied) colors.positive else colors.borderNormal, RoundedCornerShape(YapRadius.sm))
            .clickable(role = Role.Button, onClickLabel = copyLabel, onClick = onCopy)
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .semantics(mergeDescendants = true) { contentDescription = copyLabel },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        BasicText(
            MASKED_DOTS,
            style = yapType.bodyMd.copy(color = colors.textMuted),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f).clearAndSetSemantics {},
        )
        Icon(
            if (copied) FontAwesomeIcons.Solid.Check else FontAwesomeIcons.Solid.Copy,
            contentDescription = null,
            modifier = Modifier.padding(start = 8.dp).size(16.dp),
            tint = if (copied) colors.positive else colors.iconMuted,
        )
    }
}
