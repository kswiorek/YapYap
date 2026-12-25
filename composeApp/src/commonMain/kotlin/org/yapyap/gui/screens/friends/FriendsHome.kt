package org.yapyap.gui.screens.friends

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsHoveredAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Ban
import compose.icons.fontawesomeicons.solid.Circle
import compose.icons.fontawesomeicons.solid.Times
import compose.icons.fontawesomeicons.solid.UserClock
import compose.icons.fontawesomeicons.solid.UserPlus
import compose.icons.fontawesomeicons.solid.Users
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.BackPressHandler
import org.yapyap.gui.components.ContextMenuItem
import org.yapyap.gui.components.EmptyState
import org.yapyap.gui.components.LocalWidthClass
import org.yapyap.gui.components.PAGE_CONTENT_WIDTH
import org.yapyap.gui.components.PersonRow
import org.yapyap.gui.components.WidthClass
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.components.YapTab
import org.yapyap.gui.components.YapTextField
import org.yapyap.gui.components.YapTooltip
import org.yapyap.gui.copy.AccountText
import org.yapyap.gui.platform.touchInput
import org.yapyap.gui.screens.shell.AccountActions
import org.yapyap.gui.screens.shell.AccountMenuArea
import org.yapyap.gui.screens.shell.LocalReadOnly
import org.yapyap.gui.screens.shell.blockItem
import org.yapyap.gui.screens.shell.dateText
import org.yapyap.gui.screens.shell.messageItem
import org.yapyap.gui.screens.shell.relationItem
import org.yapyap.gui.state.FriendsListing
import org.yapyap.gui.state.IncomingRequest
import org.yapyap.gui.state.RejectedRequest
import org.yapyap.gui.state.searchAccounts
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.identity.AvailabilityLabel
import org.yapyap.protocol.AccountId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.account_add_friend
import yapyap.composeapp.generated.resources.desc_close
import yapyap.composeapp.generated.resources.friends_add_hint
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
import yapyap.composeapp.generated.resources.friends_rejected_notice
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

private enum class FriendsTab(val label: StringResource, val icon: ImageVector) {
    Online(Res.string.friends_tab_online, FontAwesomeIcons.Solid.Circle),
    All(Res.string.friends_tab_all, FontAwesomeIcons.Solid.Users),
    Pending(Res.string.friends_tab_pending, FontAwesomeIcons.Solid.UserClock),
    Blocked(Res.string.friends_tab_blocked, FontAwesomeIcons.Solid.Ban),
}

private val TOUCH_TARGET = 48.dp

/**
 * The friends home (docs/modules/friends/friends.md §7.2): tabs Online, All, Pending and Blocked, and Add friend, a search over
 * the `ACTIVE` accounts of the network. Opening Pending marks the incoming requests it shows as seen.
 */
@Composable
fun FriendsHome(
    listing: FriendsListing,
    accounts: List<AccountView>,
    actions: AccountActions,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    val controller = actions.friends
    val onProfile = actions.onProfile
    var tab by remember { mutableStateOf(FriendsTab.Online) }
    var adding by remember { mutableStateOf(false) }
    LaunchedEffect(tab, listing.incoming) { if (tab == FriendsTab.Pending) controller.markPendingSeen() }
    BackPressHandler(enabled = adding) { adding = false }
    val compact = LocalWidthClass.current == WidthClass.Compact
    Column(modifier.fillMaxSize().background(colors.bgChat), horizontalAlignment = Alignment.CenterHorizontally) {
        Column(Modifier.widthIn(max = PAGE_CONTENT_WIDTH * 1.5f).fillMaxSize().padding(horizontal = 16.dp)) {
            Row(
                Modifier.fillMaxWidth().padding(top = if (compact) 8.dp else 16.dp, bottom = 4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(
                    stringResource(Res.string.friends_title),
                    style = yapType.headingLg.copy(color = colors.textStrong),
                    modifier = Modifier.weight(1f),
                )
                // While the search is open the button closes it, as Back and Esc do. On a phone the action is
                // an icon-only round button beside the title, leaving room for the title at every zoom level.
                if (compact) {
                    FriendsHeaderAction(adding = adding) { adding = !adding }
                } else {
                    YapButton(
                        stringResource(if (adding) Res.string.desc_close else Res.string.account_add_friend),
                        onClick = { adding = !adding },
                        variant = if (adding) YapButtonVariant.Secondary else YapButtonVariant.Primary,
                        icon = if (adding) FontAwesomeIcons.Solid.Times else FontAwesomeIcons.Solid.UserPlus,
                        modifier = Modifier.defaultMinSize(minHeight = if (touchInput()) TOUCH_TARGET else 0.dp),
                    )
                }
            }
            if (adding) {
                AddFriend(accounts, actions, Modifier.weight(1f))
            } else {
                Row(
                    Modifier.fillMaxWidth().padding(bottom = 4.dp).horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    FriendsTab.entries.forEach { entry ->
                        YapTab(
                            label = stringResource(entry.label),
                            selected = tab == entry,
                            onClick = { tab = entry },
                            icon = entry.icon,
                            iconTint = if (entry == FriendsTab.Online) colors.statusOnline else null,
                            badge = if (entry == FriendsTab.Pending) listing.incoming.size else 0,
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
                    ) { RowItem(messageItem(it.accountId, actions)) }

                    FriendsTab.All -> PeopleList(
                        listing.friends,
                        emptyIcon = FontAwesomeIcons.Solid.Users,
                        emptyHeadline = Res.string.friends_empty_all_headline,
                        emptyBody = Res.string.friends_empty_all_body,
                        onProfile = onProfile,
                    ) { RowItem(messageItem(it.accountId, actions)) }

                    FriendsTab.Pending -> Pending(listing, actions, Modifier.weight(1f))
                    FriendsTab.Blocked -> PeopleList(
                        listing.blocked,
                        emptyIcon = FontAwesomeIcons.Solid.Ban,
                        emptyHeadline = Res.string.friends_empty_blocked_headline,
                        emptyBody = Res.string.friends_empty_blocked_body,
                        onProfile = onProfile,
                    ) {
                        RowItem(blockItem(it.accountId, actions))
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
private fun Pending(listing: FriendsListing, actions: AccountActions, modifier: Modifier) {
    if (listing.pendingCount == 0) {
        EmptyState(
            FontAwesomeIcons.Solid.UserPlus,
            stringResource(Res.string.friends_empty_pending_headline),
            stringResource(Res.string.friends_empty_pending_body),
            modifier,
        )
        return
    }
    LazyColumn(modifier.fillMaxWidth()) {
        if (listing.incoming.isNotEmpty()) {
            item(key = "h-incoming") { SectionTitle(stringResource(Res.string.friends_section_incoming)) }
            items(listing.incoming, key = { "in:" + it.account.accountId.id }) { request ->
                IncomingRow(request, actions)
            }
        }
        if (listing.outgoing.isNotEmpty()) {
            item(key = "h-outgoing") { SectionTitle(stringResource(Res.string.friends_section_outgoing)) }
            items(listing.outgoing, key = { "out:" + it.accountId.id }) { account ->
                Person(account, stringResource(Res.string.friends_request_waiting), actions.onProfile) {
                    relationItem(account.accountId, actions)?.let { RowItem(it) }
                }
            }
        }
        if (listing.rejected.isNotEmpty()) {
            item(key = "h-rejected") { SectionTitle(stringResource(Res.string.friends_section_rejected)) }
            items(listing.rejected, key = { "rej:" + it.account.accountId.id }) { rejected ->
                RejectedRow(rejected, actions)
            }
        }
    }
}

@Composable
private fun IncomingRow(request: IncomingRequest, actions: AccountActions) {
    val id = request.account.accountId
    val readOnly = LocalReadOnly.current
    Person(request.account, stringResource(Res.string.friends_request_sent_on, dateText(request.sentAt)), actions.onProfile) {
        relationItem(id, actions)?.let { RowItem(it, hoverTint = yapColors.positive) }
        PersonAction(
            FontAwesomeIcons.Solid.Times,
            stringResource(Res.string.friends_decline),
            hoverTint = yapColors.danger,
            enabled = !readOnly,
        ) { actions.friends.decline(id) }
        RowItem(blockItem(id, actions))
    }
}

@Composable
private fun RejectedRow(rejected: RejectedRequest, actions: AccountActions) {
    val notice = stringResource(Res.string.friends_rejected_notice, dateText(rejected.declinedAt))
    Person(rejected.account, notice, actions.onProfile) {
        PersonAction(FontAwesomeIcons.Solid.Times, stringResource(Res.string.friends_dismiss)) {
            actions.friends.withdraw(rejected.account.accountId)
        }
    }
}

/** The phone-sized Add friend / Close action: a round icon button with its label as tooltip and description. */
@Composable
private fun FriendsHeaderAction(adding: Boolean, onClick: () -> Unit) {
    val colors = yapColors
    val description = stringResource(if (adding) Res.string.desc_close else Res.string.account_add_friend)
    Box(
        Modifier.size(TOUCH_TARGET).clip(CircleShape)
            .background(if (adding) colors.modSubtle else colors.brand),
        contentAlignment = Alignment.Center,
    ) {
        YapIconButton(
            icon = if (adding) FontAwesomeIcons.Solid.Times else FontAwesomeIcons.Solid.UserPlus,
            contentDescription = description,
            onClick = onClick,
            size = 18.dp,
            padding = 15.dp,
            tint = if (adding) colors.textStrong else colors.onBrand,
        )
    }
}

/** Add friend: a search over the accounts of the network, each result with Message and the relation action. */
@Composable
private fun AddFriend(accounts: List<AccountView>, actions: AccountActions, modifier: Modifier) {
    var query by remember { mutableStateOf("") }
    val results = remember(accounts, query) { searchAccounts(accounts, query) }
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
            Person(account, null, actions.onProfile) {
                RowItem(messageItem(account.accountId, actions))
                RowItem(relationItem(account.accountId, actions) ?: blockItem(account.accountId, actions))
            }
        }
    }
}

/** [item] as a round icon button in a person's row, named by its tooltip; a danger item turns red on hover. */
@Composable
private fun RowItem(item: ContextMenuItem, hoverTint: Color = yapColors.iconHover) {
    PersonAction(
        item.icon,
        item.label,
        hoverTint = if (item.danger) yapColors.danger else hoverTint,
        enabled = item.enabled,
        onClick = item.onClick,
    )
}

/** A round icon button in a person's row, like Discord's friends list: the icon only, [label] its tooltip. */
@Composable
private fun PersonAction(
    icon: ImageVector,
    label: String,
    hoverTint: Color = yapColors.iconHover,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val colors = yapColors
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    val tint = when {
        !enabled -> colors.textMuted
        hovered -> hoverTint
        else -> colors.iconDefault
    }
    YapTooltip(label, Modifier.padding(start = 8.dp)) {
        Box(
            Modifier.size(if (touchInput()) TOUCH_TARGET else PERSON_ACTION_SIZE)
                .clip(CircleShape)
                .background(if (hovered && enabled) colors.bgSurfaceHighest else colors.bgSurface)
                .clickable(
                    interactionSource = interaction,
                    indication = null,
                    enabled = enabled,
                    role = Role.Button,
                    onClickLabel = label,
                    onClick = onClick,
                ),
            contentAlignment = Alignment.Center,
        ) {
            Icon(icon, label, Modifier.size(PERSON_ACTION_ICON), tint)
        }
    }
}

private val PERSON_ACTION_SIZE = 36.dp
private val PERSON_ACTION_ICON = 16.dp

@Composable
private fun Person(
    account: AccountView,
    subtitle: String?,
    onProfile: (AccountId) -> Unit,
    actions: @Composable RowScope.() -> Unit,
) {
    val online = account.availability.label == AvailabilityLabel.ONLINE
    val interaction = remember { MutableInteractionSource() }
    val hovered by interaction.collectIsHoveredAsState()
    AccountMenuArea(account.accountId) {
        // The hover highlight is a rounded card around the row's content, like the room list's rows.
        PersonRow(
            account.accountId,
            account.displayName,
            modifier = Modifier.heightIn(min = TOUCH_TARGET)
                .clip(RoundedCornerShape(YapRadius.md))
                .background(if (hovered) yapColors.modHover else Color.Transparent)
                .clickable(interactionSource = interaction, indication = null) { onProfile(account.accountId) }
                .padding(horizontal = 10.dp, vertical = 6.dp),
            avatarSize = 36.dp,
            subtitle = subtitle ?: AccountText.availability(account.availability.label),
            avatarStatus = online,
            trailing = { actions() },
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
