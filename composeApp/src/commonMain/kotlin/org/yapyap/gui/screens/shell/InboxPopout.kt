package org.yapyap.gui.screens.shell

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.At
import compose.icons.fontawesomeicons.solid.Bell
import compose.icons.fontawesomeicons.solid.Check
import compose.icons.fontawesomeicons.solid.Clock
import compose.icons.fontawesomeicons.solid.Envelope
import compose.icons.fontawesomeicons.solid.Times
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.components.BackPressHandler
import org.yapyap.gui.components.EmptyState
import org.yapyap.gui.components.SoonChip
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.components.swallowTaps
import org.yapyap.gui.theme.YapRadius
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.space.SpaceOfferView
import org.yapyap.protocol.AccountId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.inbox_invitations_body
import yapyap.composeapp.generated.resources.inbox_invitations_headline
import yapyap.composeapp.generated.resources.inbox_mentions_body
import yapyap.composeapp.generated.resources.inbox_mentions_headline
import yapyap.composeapp.generated.resources.inbox_scheduled_body
import yapyap.composeapp.generated.resources.inbox_scheduled_headline
import yapyap.composeapp.generated.resources.inbox_tab_invitations
import yapyap.composeapp.generated.resources.inbox_tab_mentions
import yapyap.composeapp.generated.resources.inbox_tab_scheduled
import yapyap.composeapp.generated.resources.inbox_tab_unread
import yapyap.composeapp.generated.resources.inbox_title
import yapyap.composeapp.generated.resources.inbox_unread_body
import yapyap.composeapp.generated.resources.inbox_unread_headline
import yapyap.composeapp.generated.resources.room_unknown_user
import yapyap.composeapp.generated.resources.space_offer_accept
import yapyap.composeapp.generated.resources.space_offer_dismiss
import yapyap.composeapp.generated.resources.space_offer_joining
import yapyap.composeapp.generated.resources.space_offer_text
import yapyap.composeapp.generated.resources.space_offer_unnamed
import yapyap.composeapp.generated.resources.time_am
import yapyap.composeapp.generated.resources.time_pm

private val INBOX_WIDTH = 480.dp
private val INBOX_HEIGHT = 600.dp

private enum class InboxTab(
    val label: StringResource,
    val icon: ImageVector,
    val headline: StringResource,
    val body: StringResource,
) {
    Unread(
        Res.string.inbox_tab_unread,
        FontAwesomeIcons.Solid.Bell,
        Res.string.inbox_unread_headline,
        Res.string.inbox_unread_body
    ),
    Mentions(
        Res.string.inbox_tab_mentions,
        FontAwesomeIcons.Solid.At,
        Res.string.inbox_mentions_headline,
        Res.string.inbox_mentions_body
    ),
    Scheduled(
        Res.string.inbox_tab_scheduled,
        FontAwesomeIcons.Solid.Clock,
        Res.string.inbox_scheduled_headline,
        Res.string.inbox_scheduled_body
    ),
    Invitations(
        Res.string.inbox_tab_invitations,
        FontAwesomeIcons.Solid.Envelope,
        Res.string.inbox_invitations_headline,
        Res.string.inbox_invitations_body
    ),
}

/** The invitations still waiting for an answer: the ones the local account has not accepted yet. */
fun pendingInvitationCount(offers: List<SpaceOfferView>): Int = offers.count { !it.joining }

/**
 * W28: the inbox as a 480 x 600 popout beside the rail bell. A transparent layer behind the card
 * dismisses it on an outside click, Esc or a back event.
 */
@Composable
fun InboxPopout(
    offers: List<SpaceOfferView>,
    /** Display names of the accounts, for the inviter of an offer. */
    inviterNames: Map<AccountId, String>,
    use24h: Boolean,
    /** A space call is running: the answers to the invitations are disabled until it ends. */
    busy: Boolean,
    onAcceptOffer: (SpaceOfferView) -> Unit,
    onDismissOffer: (SpaceOfferView) -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    BackPressHandler(onBack = onDismiss)
    Box(
        modifier.fillMaxSize()
            .clickable(interactionSource = null, indication = null, onClick = onDismiss)
            .onPreviewKeyEvent { event ->
                if (event.key == Key.Escape) {
                    onDismiss()
                    true
                } else false
            },
    ) {
        InboxPage(
            offers, inviterNames, use24h, busy, onAcceptOffer, onDismissOffer,
            Modifier.align(Alignment.TopStart).padding(start = 80.dp, top = 8.dp, end = 8.dp, bottom = 8.dp)
                .width(INBOX_WIDTH).height(INBOX_HEIGHT)
                .clip(RoundedCornerShape(YapRadius.md))
                .background(colors.bgSurface)
                .border(1.dp, colors.borderNormal, RoundedCornerShape(YapRadius.md))
                .swallowTaps(),
        )
    }
}

/** The inbox itself: title, tabs and the selected tab's list; the Invitations tab lists the space offers. */
@Composable
fun InboxPage(
    offers: List<SpaceOfferView>,
    inviterNames: Map<AccountId, String>,
    use24h: Boolean,
    busy: Boolean,
    onAcceptOffer: (SpaceOfferView) -> Unit,
    onDismissOffer: (SpaceOfferView) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = yapColors
    var tab by remember { mutableStateOf(InboxTab.Unread) }
    Column(modifier) {
        Row(
            Modifier.fillMaxWidth().height(49.dp).padding(horizontal = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BasicText(
                stringResource(Res.string.inbox_title),
                style = yapType.headingMd.copy(color = colors.textStrong),
            )
            Spacer(Modifier.width(8.dp))
            SoonChip()
        }
        Row(Modifier.fillMaxWidth().padding(horizontal = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            InboxTab.entries.forEach {
                val badge = if (it == InboxTab.Invitations) pendingInvitationCount(offers) else 0
                InboxTabButton(it, it == tab, badge) { tab = it }
            }
        }
        Box(Modifier.fillMaxWidth().height(1.dp).background(colors.borderNormal))
        if (tab == InboxTab.Invitations && offers.isNotEmpty()) {
            InvitationList(offers, inviterNames, use24h, busy, onAcceptOffer, onDismissOffer)
        } else {
            EmptyState(tab.icon, stringResource(tab.headline), stringResource(tab.body))
        }
    }
}

@Composable
private fun InboxTabButton(tab: InboxTab, selected: Boolean, badge: Int, onClick: () -> Unit) {
    val colors = yapColors
    Column(
        Modifier.clip(RoundedCornerShape(YapRadius.sm))
            .clickable(role = Role.Tab, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(
                tab.icon,
                null,
                Modifier.size(12.dp),
                if (selected) colors.textStrong else colors.textMuted,
            )
            Spacer(Modifier.width(6.dp))
            BasicText(
                stringResource(tab.label),
                style = yapType.bodySmMedium.copy(color = if (selected) colors.textStrong else colors.textMuted),
                modifier = Modifier.padding(vertical = 6.dp),
            )
            if (badge > 0) {
                Spacer(Modifier.width(6.dp))
                Box(
                    Modifier.defaultMinSize(minWidth = 16.dp, minHeight = 16.dp)
                        .clip(CircleShape).background(colors.danger).padding(horizontal = 4.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(badge.toString(), style = yapType.bodyXs.copy(color = colors.textStrong))
                }
            }
        }
        Box(
            Modifier.height(2.dp).width(24.dp)
                .background(if (selected) colors.brand else Color.Transparent),
        )
    }
}

@Composable
private fun InvitationList(
    offers: List<SpaceOfferView>,
    names: Map<AccountId, String>,
    use24h: Boolean,
    busy: Boolean,
    onAccept: (SpaceOfferView) -> Unit,
    onDismiss: (SpaceOfferView) -> Unit,
) {
    LazyColumn(Modifier.fillMaxSize().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        items(offers, key = { "${it.spaceId.roomId.value}:${it.inviter.id}" }) { offer ->
            InvitationRow(offer, names, use24h, busy, { onAccept(offer) }, { onDismiss(offer) })
        }
    }
}

@Composable
private fun InvitationRow(
    offer: SpaceOfferView,
    names: Map<AccountId, String>,
    use24h: Boolean,
    busy: Boolean,
    onAccept: () -> Unit,
    onDismiss: () -> Unit,
) {
    val colors = yapColors
    val inviter = names[offer.inviter] ?: stringResource(Res.string.room_unknown_user)
    val space = offer.nameHint?.takeIf { it.isNotBlank() } ?: stringResource(Res.string.space_offer_unnamed)
    val am = stringResource(Res.string.time_am)
    val pm = stringResource(Res.string.time_pm)
    val received = remember(offer.receivedAt, use24h, am, pm) { formatTime(offer.receivedAt, use24h, am, pm) }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(YapRadius.sm)).background(colors.bgApp)
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f)) {
            BasicText(
                stringResource(Res.string.space_offer_text, inviter, space),
                style = yapType.bodySm.copy(color = colors.textDefault),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            BasicText(received, style = yapType.bodyXs.copy(color = colors.textMuted))
        }
        Spacer(Modifier.width(8.dp))
        if (offer.joining) {
            BasicText(
                stringResource(Res.string.space_offer_joining),
                style = yapType.bodySmMedium.copy(color = colors.textMuted),
            )
        } else {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (!LocalReadOnly.current) {
                    YapIconButton(
                        FontAwesomeIcons.Solid.Check,
                        stringResource(Res.string.space_offer_accept),
                        onAccept,
                        tint = colors.positive,
                        enabled = !busy,
                    )
                }
                YapIconButton(
                    FontAwesomeIcons.Solid.Times,
                    stringResource(Res.string.space_offer_dismiss),
                    onDismiss,
                    enabled = !busy,
                )
            }
        }
    }
}
