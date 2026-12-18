package org.yapyap.gui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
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
import org.yapyap.gui.state.pickerCandidates
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.protocol.AccountId

/**
 * A search field over an [AccountPickList]. The picker owns the search text; what it lists is [pickerCandidates]: the
 * [defaults] of the [candidates] (friends and the members of the Main list), narrowed by the text, and anyone else only
 * on an exact name. The caller owns which candidates are eligible and the [selected] set.
 * [emptyText] is shown while nothing matches and receives the current search text. [subtitle] adds a line under a
 * name, [trailing] sits before the radio mark and [detail] renders below a row (for example an expanded menu).
 * On Compact (a dialog that fills the window) the list takes the height its column leaves; elsewhere a fixed height.
 */
@Composable
fun ColumnScope.AccountMultiPicker(
    candidates: List<AccountView>,
    defaults: Set<AccountId>,
    selected: Set<AccountId>,
    onToggle: (AccountId) -> Unit,
    searchPlaceholder: String,
    emptyText: @Composable (query: String) -> String,
    modifier: Modifier = Modifier,
    subtitle: @Composable (AccountView) -> String? = { null },
    trailing: @Composable RowScope.(AccountView) -> Unit = {},
    detail: @Composable ColumnScope.(AccountView) -> Unit = {},
) {
    var query by remember { mutableStateOf("") }
    val filtered = remember(candidates, defaults, query) { pickerCandidates(candidates, defaults, query) }
    val compact = LocalWidthClass.current == WidthClass.Compact
    Column(if (compact) modifier.weight(1f) else modifier) {
        YapTextField(query, { query = it }, placeholder = searchPlaceholder)
        if (filtered.isEmpty()) {
            BasicText(
                emptyText(query),
                style = yapType.bodySm.copy(color = yapColors.textMuted),
                modifier = Modifier.fillMaxWidth().padding(top = 12.dp, bottom = 4.dp),
            )
        }
        AccountPickList(
            accounts = filtered,
            selected = selected,
            onPick = onToggle,
            modifier = (if (compact) Modifier.weight(1f) else Modifier.height(PICKER_HEIGHT)).padding(top = 8.dp),
            subtitle = subtitle,
            trailing = trailing,
            detail = detail,
        )
    }
}
