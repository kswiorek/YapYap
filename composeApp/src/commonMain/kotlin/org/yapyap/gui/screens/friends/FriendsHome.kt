package org.yapyap.gui.screens.friends

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Ban
import compose.icons.fontawesomeicons.solid.UserPlus
import compose.icons.fontawesomeicons.solid.Users
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.EmptyState
import org.yapyap.gui.components.PAGE_CONTENT_WIDTH
import org.yapyap.gui.components.PersonRow
import org.yapyap.gui.components.StatusDot
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapChip
import org.yapyap.gui.components.YapTextField
import org.yapyap.gui.copy.AccountText
import org.yapyap.gui.platform.touchInput
import org.yapyap.gui.screens.shell.AccountMenuArea
import org.yapyap.gui.screens.shell.LocalReadOnly
import org.yapyap.gui.screens.shell.dateText
import org.yapyap.gui.state.FriendsController
import org.yapyap.gui.state.FriendsListing
import org.yapyap.gui.state.IncomingRequest
import org.yapyap.gui.state.RejectedRequest
import org.yapyap.gui.state.RelationOption
import org.yapyap.gui.state.relationOption
import org.yapyap.gui.state.searchAccounts
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.friend.Relations
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.identity.AvailabilityLabel
import org.yapyap.protocol.AccountId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.account_add_friend
import yapyap.composeapp.generated.resources.friends_accept
import yapyap.composeapp.generated.resources.friends_add
import yapyap.composeapp.generated.resources.friends_add_hint
import yapyap.composeapp.generated.resources.friends_add_later
import yapyap.composeapp.generated.resources.friends_block
import yapyap.composeapp.generated.resources.friends_decline
import yapyap.composeapp.generated.resources.friends_dismiss
import yapyap.composeapp.generated.resources.friends_empty_all_body
import yapyap.composeapp.generated.resources.friends_empty_all_headline
import yapyap.composeapp.generated.resources.friends_empty_blocked_body
import yapyap.composeapp.generated.resources.friends_empty_blocked_headline
import yapyap.composeapp.generated.resources.friends_empty_online_body
import yapyap.composeapp.generated.resources.friends_empty_online_headline
import yapyap.composeapp.generated.resources.friends_empty_pending_body
import yapyap.composeapp.generated.resources.friends_empty_pending_headline
import yapyap.composeapp.generated.resources.friends_message
import yapyap.composeapp.generated.resources.friends_rejected_notice
import yapyap.composeapp.generated.resources.friends_rejected_notice_again
import yapyap.composeapp.generated.resources.friends_request_sent_on
import yapyap.composeapp.generated.resources.friends_request_waiting
import yapyap.composeapp.generated.resources.friends_search_empty
import yapyap.composeapp.generated.resources.friends_search_hint
import yapyap.composeapp.generated.resources.friends_section_incoming
import yapyap.composeapp.generated.resources.friends_section_outgoing
import yapyap.composeapp.generated.resources.friends_section_rejected
import yapyap.composeapp.generated.resources.friends_tab_all
import yapyap.composeapp.generated.resources.friends_tab_blocked
import yapyap.composeapp.generated.resources.friends_tab_online
import yapyap.composeapp.generated.resources.friends_tab_pending
import yapyap.composeapp.generated.resources.friends_title
import yapyap.composeapp.generated.resources.friends_unblock
import yapyap.composeapp.generated.resources.friends_withdraw
import yapyap.composeapp.generated.resources.friends_remove
import kotlin.time.Clock
import kotlin.time.Instant

private enum class FriendsTab(val label: StringResource) {
    Online(Res.string.friends_tab_online),
    All(Res.string.friends_tab_all),
    Pending(Res.string.friends_tab_pending),
    Blocked(Res.string.friends_tab_blocked),
}

private val TOUCH_TARGET = 48.dp

/**
 * The friends home (docs/friends/friends.md §7.2): tabs Online, All, Pending and Blocked, and Add friend, a search over
 * the `ACTIVE` accounts of the network. Opening Pending marks the incoming requests it shows as seen.
 */
@Composable
fun FriendsHome(
    listing: FriendsListing,
    relations: Relations,
    accounts: List<AccountView>,
    controller: FriendsController,
    onMessage: (AccountId) -> Unit,
    onProfile: (AccountId) -> Unit,
    onBlock: (AccountId) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    var tab by remember { mutableStateOf(FriendsTab.Online) }
    var adding by remember { mutableStateOf(false) }
    LaunchedEffect(tab, listing.incoming) { if (tab == FriendsTab.Pending) controller.markPendingSeen() }
    Column(modifier.fillMaxSize().background(colors.bgChat), horizontalAlignment = Alignment.CenterHorizontally) {
        Column(Modifier.widthIn(max = PAGE_CONTENT_WIDTH * 1.5f).fillMaxSize().padding(horizontal = 16.dp)) {
            Row(
                Modifier.fillMaxWidth().padding(top = 16.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(
                    stringResource(Res.string.friends_title),
                    style = yapType.headingLg.copy(color = colors.textStrong),
                    modifier = Modifier.weight(1f),
                )
                YapButton(
                    stringResource(Res.string.friends_add),
                    onClick = { adding = !adding },
                    variant = if (adding) YapButtonVariant.Secondary else YapButtonVariant.Primary,
                    icon = FontAwesomeIcons.Solid.UserPlus,
                    modifier = Modifier.defaultMinSize(minHeight = if (touchInput()) TOUCH_TARGET else 0.dp),
                )
            }
            if (adding) {
                AddFriend(accounts, relations, controller, onMessage, onProfile, Modifier.weight(1f))
            } else {
                Row(Modifier.fillMaxWidth().padding(bottom = 8.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FriendsTab.entries.forEach { entry ->
                        YapChip(
                            stringResource(entry.label),
                            selected = tab == entry,
                            onClick = { tab = entry },
                            modifier = Modifier.heightIn(min = if (touchInput()) TOUCH_TARGET else 0.dp),
                        )
                    }
                }
                when (tab) {
                    FriendsTab.Online -> PeopleList(
                        listing.online,
                        emptyIcon = FontAwesomeIcons.Solid.Users,
                        emptyHeadline = Res.string.friends_empty_online_headline,
                        emptyBody = Res.string.friends_empty_online_body,
                        onProfile = onProfile,
                    ) { MessageButton(it, onMessage) }

                    FriendsTab.All -> PeopleList(
                        listing.friends,
                        emptyIcon = FontAwesomeIcons.Solid.Users,
                        emptyHeadline = Res.string.friends_empty_all_headline,
                        emptyBody = Res.string.friends_empty_all_body,
                        onProfile = onProfile,
                    ) { MessageButton(it, onMessage) }

                    FriendsTab.Pending -> Pending(listing, controller, onProfile, onBlock, Modifier.weight(1f))
                    FriendsTab.Blocked -> PeopleList(
                        listing.blocked,
                        emptyIcon = FontAwesomeIcons.Solid.Ban,
                        emptyHeadline = Res.string.friends_empty_blocked_headline,
                        emptyBody = Res.string.friends_empty_blocked_body,
                        onProfile = onProfile,
                    ) {
                        ActionButton(stringResource(Res.string.friends_unblock), enabled = !LocalReadOnly.current) {
                            controller.unblock(it.accountId)
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ColumnScope.PeopleList(
    people: List<AccountView>,
    emptyIcon: ImageVector,
    emptyHeadline: StringResource,
    emptyBody: StringResource,
    onProfile: (AccountId) -> Unit,
    actions: @Composable RowScope.(AccountView) -> Unit,
) {
    if (people.isEmpty()) {
        EmptyState(emptyIcon, stringResource(emptyHeadline), stringResource(emptyBody))
        return
    }
    LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
        items(people, key = { it.accountId.id }) { account ->
            Person(account, null, onProfile) { actions(account) }
        }
    }
}

@Composable
private fun Pending(
    listing: FriendsListing,
    controller: FriendsController,
    onProfile: (AccountId) -> Unit,
    onBlock: (AccountId) -> Unit,
    modifier: Modifier,
) {
    if (listing.pendingCount == 0) {
        EmptyState(
            FontAwesomeIcons.Solid.UserPlus,
            stringResource(Res.string.friends_empty_pending_headline),
            stringResource(Res.string.friends_empty_pending_body),
            modifier,
        )
        return
    }
    val readOnly = LocalReadOnly.current
    LazyColumn(modifier.fillMaxWidth()) {
        if (listing.incoming.isNotEmpty()) {
            item(key = "h-incoming") { SectionTitle(stringResource(Res.string.friends_section_incoming)) }
            items(listing.incoming, key = { "in:" + it.account.accountId.id }) { request ->
                IncomingRow(request, controller, onProfile, onBlock, readOnly)
            }
        }
        if (listing.outgoing.isNotEmpty()) {
            item(key = "h-outgoing") { SectionTitle(stringResource(Res.string.friends_section_outgoing)) }
            items(listing.outgoing, key = { "out:" + it.accountId.id }) { account ->
                Person(account, stringResource(Res.string.friends_request_waiting), onProfile) {
                    ActionButton(stringResource(Res.string.friends_withdraw), enabled = !readOnly) {
                        controller.withdraw(account.accountId)
                    }
                }
            }
        }
        if (listing.rejected.isNotEmpty()) {
            item(key = "h-rejected") { SectionTitle(stringResource(Res.string.friends_section_rejected)) }
            items(listing.rejected, key = { "rej:" + it.account.accountId.id }) { rejected ->
                RejectedRow(rejected, controller, onProfile)
            }
        }
    }
}

@Composable
private fun IncomingRow(
    request: IncomingRequest,
    controller: FriendsController,
    onProfile: (AccountId) -> Unit,
    onBlock: (AccountId) -> Unit,
    readOnly: Boolean,
) {
    val id = request.account.accountId
    Person(request.account, stringResource(Res.string.friends_request_sent_on, dateText(request.sentAt)), onProfile) {
        ActionButton(stringResource(Res.string.friends_accept), enabled = !readOnly) { controller.request(id) }
        ActionButton(stringResource(Res.string.friends_decline), YapButtonVariant.Secondary, enabled = !readOnly) {
            controller.decline(id)
        }
        ActionButton(stringResource(Res.string.friends_block), YapButtonVariant.Danger, enabled = !readOnly) {
            onBlock(id)
        }
    }
}

@Composable
private fun RejectedRow(rejected: RejectedRequest, controller: FriendsController, onProfile: (AccountId) -> Unit) {
    val notice = if (rejected.askAgainAt > remember { Clock.System.now() }) {
        stringResource(Res.string.friends_rejected_notice, dateText(rejected.askAgainAt))
    } else {
        stringResource(Res.string.friends_rejected_notice_again)
    }
    Person(rejected.account, notice, onProfile) {
        ActionButton(stringResource(Res.string.friends_dismiss), YapButtonVariant.Secondary) {
            controller.dismissRejection(rejected)
        }
    }
}

/** Add friend: a search over the accounts of the network, each result with Message and the relation action. */
@Composable
private fun AddFriend(
    accounts: List<AccountView>,
    relations: Relations,
    controller: FriendsController,
    onMessage: (AccountId) -> Unit,
    onProfile: (AccountId) -> Unit,
    modifier: Modifier,
) {
    var query by remember { mutableStateOf("") }
    val results = remember(accounts, query) { searchAccounts(accounts, query) }
    val now = remember { Clock.System.now() }
    YapTextField(query, { query = it }, placeholder = stringResource(Res.string.friends_search_hint))
    if (query.isBlank()) {
        BasicText(
            stringResource(Res.string.friends_add_hint),
            style = yapType.bodySm.copy(color = yapColors.textMuted),
            modifier = Modifier.padding(top = 12.dp),
        )
    } else if (results.isEmpty()) {
        BasicText(
            stringResource(Res.string.friends_search_empty, query.trim()),
            style = yapType.bodySm.copy(color = yapColors.textMuted),
            modifier = Modifier.padding(top = 12.dp),
        )
    }
    LazyColumn(modifier.fillMaxWidth().padding(top = 8.dp)) {
        items(results, key = { it.accountId.id }) { account ->
            Person(account, null, onProfile) {
                MessageButton(account, onMessage)
                RelationButton(account.accountId, relations, now, controller)
            }
        }
    }
}

@Composable
private fun RowScope.RelationButton(account: AccountId, relations: Relations, now: Instant, controller: FriendsController) {
    val readOnly = LocalReadOnly.current
    when (val option = relationOption(relations, account, now)) {
        null -> ActionButton(stringResource(Res.string.friends_unblock), enabled = !readOnly) { controller.unblock(account) }
        RelationOption.AddFriend -> ActionButton(stringResource(Res.string.account_add_friend), enabled = !readOnly) {
            controller.request(account)
        }

        is RelationOption.AddFriendLater -> ActionButton(
            stringResource(Res.string.friends_add_later, dateText(option.at)), enabled = false,
        ) { }

        RelationOption.Accept -> ActionButton(stringResource(Res.string.friends_accept), enabled = !readOnly) {
            controller.request(account)
        }

        RelationOption.Withdraw -> ActionButton(stringResource(Res.string.friends_withdraw), enabled = !readOnly) {
            controller.withdraw(account)
        }

        RelationOption.RemoveFriend -> ActionButton(
            stringResource(Res.string.friends_remove), YapButtonVariant.Secondary, enabled = !readOnly,
        ) { controller.removeFriend(account) }
    }
}

@Composable
private fun RowScope.MessageButton(account: AccountView, onMessage: (AccountId) -> Unit) {
    ActionButton(stringResource(Res.string.friends_message), YapButtonVariant.Secondary) { onMessage(account.accountId) }
}

@Composable
private fun ActionButton(
    text: String,
    variant: YapButtonVariant = YapButtonVariant.Primary,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val touch = touchInput()
    YapButton(
        text,
        onClick,
        modifier = Modifier.padding(start = 6.dp).defaultMinSize(minHeight = if (touch) TOUCH_TARGET else 0.dp),
        variant = variant,
        enabled = enabled,
        compact = !touch,
    )
}

@Composable
private fun Person(
    account: AccountView,
    subtitle: String?,
    onProfile: (AccountId) -> Unit,
    actions: @Composable RowScope.() -> Unit,
) {
    val online = account.availability.label == AvailabilityLabel.ONLINE
    AccountMenuArea(account.accountId) {
        PersonRow(
            account.accountId,
            account.displayName,
            modifier = Modifier.heightIn(min = TOUCH_TARGET).padding(vertical = 4.dp)
                .clickable { onProfile(account.accountId) },
            avatarSize = 36.dp,
            subtitle = subtitle ?: AccountText.availability(account.availability.label),
            trailing = {
                StatusDot(online, Modifier.padding(end = 8.dp))
                actions()
            },
        )
    }
}

@Composable
private fun SectionTitle(text: String) {
    BasicText(
        text.uppercase(),
        style = yapType.headingXs.copy(color = yapColors.textMuted),
        modifier = Modifier.padding(top = 16.dp, bottom = 4.dp),
    )
}
