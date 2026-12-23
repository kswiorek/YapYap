package org.yapyap.orchestrator.runtime.push

import kotlinx.coroutines.flow.StateFlow
import org.yapyap.orchestrator.runtime.Outcome
import org.yapyap.orchestrator.runtime.globalevent.GlobalEventRefusal
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.envelopes.FcmClientConfig

/**
 * Push (docs/mobile/push-notifications.md §2): the push providers the network offers, where this device is woken, and
 * this device as a provider.
 *
 * A phone publishes where it is woken, never by whom: a Firebase project and its token there, or a UnifiedPush
 * endpoint. Any provider that can reach that pushes to it. Being a provider for FCM means holding a service-account key
 * in this device's keyring and publishing the project's public identifiers in this device's services; the key never
 * leaves the keyring. Forwarding UnifiedPush needs no setup, only the `forwardUnifiedPush` setting.
 *
 * Every mutator checks before it writes and returns a refusal as a value; infrastructure failures throw. A call that
 * would publish what the chain already holds publishes nothing and returns `Published`.
 */
public interface PushService {
    /** Every FCM provider an active device offers, by owner and then device. */
    public val gateways: StateFlow<List<PushGatewayView>>

    /** Where this device is woken. */
    public val localTarget: StateFlow<LocalPushTargetView>

    /**
     * The accounts a message of this device waits for whose phones nobody can wake right now: no provider that reaches
     * them is linked, or all that are have declined. They get it when they next sync. One whose phone a provider pushed to
     * without the phone showing up is left out, since the phone may just be off. An account leaves the set by itself, once
     * a provider takes the push or the message no longer waits.
     */
    public val unwakeableAccounts: StateFlow<Set<AccountId>>

    /** This device as an FCM provider. */
    public val localGatewayStatus: StateFlow<LocalPushGatewayStatus>

    /**
     * Wake this device through FCM, with [token] from the Firebase project [projectId]. Refused as
     * `TargetNotEligible` when no device offers that project.
     *
     * @throws IllegalArgumentException when [token] or [projectId] is blank or longer than one can be.
     */
    public suspend fun registerFcmTarget(projectId: String, token: String): Outcome<GlobalEventRefusal>

    /**
     * Wake this device through the UnifiedPush endpoint [endpointUrl], encrypted to [p256dhPublicKey] and
     * [authSecret] (RFC 8291).
     *
     * @throws IllegalArgumentException when the endpoint is not https or too long, or a key has the wrong size.
     */
    public suspend fun registerUnifiedPushTarget(
        endpointUrl: String,
        p256dhPublicKey: ByteArray,
        authSecret: ByteArray,
    ): Outcome<GlobalEventRefusal>

    /** Stop waking this device by push; it still gets its messages by sync. */
    public suspend fun clearPushTarget(): Outcome<GlobalEventRefusal>

    /**
     * Push through FCM for the phones registered under the Firebase project [config] names, with the service-account
     * key file [serviceAccountJson]. Google is asked first whether that key may, without pushing anything. The key
     * goes into the keyring and the identifiers onto the chain; calling it again with the same identifiers and another
     * key replaces the key without a chain event.
     */
    public suspend fun configureFcmGateway(
        config: FcmClientConfig,
        serviceAccountJson: String,
    ): Outcome<PushGatewayConfigRefusal>

    /** Stop pushing through FCM: the entry is withdrawn from this device's services, and its key leaves the keyring. */
    public suspend fun disableGateway(): Outcome<GlobalEventRefusal>

    /**
     * Whether another desktop of the account is linked and says its user is active there, so it takes care of their
     * alerts. False while a desktop has "Notify my phone" set to always.
     */
    public val activeElsewhere: StateFlow<Boolean>

    /**
     * Says whether the user is active on this desktop: somebody uses the computer and it isn't locked. Only a desktop
     * says so. Going away hands the messages passed to [handOver] over to the user's phones, as the setting
     * `notifyMyPhone` wants, and sends the other devices what was read here.
     */
    public fun setActive(active: Boolean)

    /**
     * The unread [messages] of [roomId] deserve an alert, wherever the user is. If the user isn't here to see them, or
     * leaves before reading them, their phones are woken, once for each message.
     */
    public suspend fun handOver(roomId: RoomId, messages: Collection<MessageId>)
}
