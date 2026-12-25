package org.yapyap.routing.router

import kotlinx.coroutines.flow.StateFlow
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId

/** Waking phones by push, as the orchestrator uses it (docs/modules/mobile/push-notifications.md §1, §2). */
internal interface Push {
    /**
     * Gets the account's phones woken for [messages], which this device received and its user is not here to see.
     * Phones that are awake are left out: they hear that nobody is active, and alert by themselves.
     */
    fun wakePhones(messages: Collection<MessageId>)

    /**
     * The accounts a message waits for whose phones nobody could wake for a minute: no push provider that reaches them is
     * linked, or all that are have declined. The message still arrives when they next sync. An account whose phone a
     * provider pushed to without the phone showing up is left out, since the phone may just be off. An account leaves the
     * set once a provider takes the push, or the message no longer waits.
     */
    val unwakeableAccounts: StateFlow<Set<AccountId>>

    /** What this device's own push gateway has forwarded since the node started. */
    val gatewayStats: StateFlow<PushGatewayStats>
}
