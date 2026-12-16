package org.yapyap.gui.components

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.protocol.AccountId

/** The tallest an [AccountPickList] grows before it scrolls. */
val PICKER_HEIGHT = 240.dp

/**
 * A scrolling list of [AccountPickRow]s in the given order, up to [PICKER_HEIGHT] tall. The caller owns the [selected]
 * set and what [onPick] does with a click, so it serves single and multiple selection alike. [subtitle] adds a line
 * under a name, [trailing] sits before the radio mark and [detail] renders below a row (for example an expanded menu).
 */
@Composable
fun AccountPickList(
    accounts: List<AccountView>,
    selected: Set<AccountId>,
    onPick: (AccountId) -> Unit,
    modifier: Modifier = Modifier,
    subtitle: @Composable (AccountView) -> String? = { null },
    trailing: @Composable RowScope.(AccountView) -> Unit = {},
    detail: @Composable ColumnScope.(AccountView) -> Unit = {},
) {
    LazyColumn(modifier.fillMaxWidth().heightIn(max = PICKER_HEIGHT)) {
        items(accounts, key = { it.accountId.id }) { account ->
            Column(Modifier.fillMaxWidth()) {
                AccountPickRow(
                    account = account,
                    selected = account.accountId in selected,
                    onClick = { onPick(account.accountId) },
                    subtitle = subtitle(account),
                    trailing = { trailing(account) },
                )
                detail(account)
            }
        }
    }
}
