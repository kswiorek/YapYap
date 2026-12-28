package org.yapyap.testfixtures

import kotlinx.coroutines.flow.MutableSharedFlow
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.SyncId
import org.yapyap.protocol.envelopes.DagPayload
import org.yapyap.protocol.envelopes.ReadStatePayload
import org.yapyap.protocol.envelopes.SpaceOfferPayload
import org.yapyap.routing.router.AccountPushReport
import org.yapyap.routing.router.Audience
import org.yapyap.routing.router.MessageAck
import org.yapyap.routing.router.PingFrontiers
import org.yapyap.routing.router.TypingIndicatorEvent
import kotlin.time.Duration
import kotlin.time.Instant

/**
 * [NoopMessageCarrier] that keeps what was sent, in order, and lets a test play the network: emit into the `Mutable*`
 * flows, answer sends through [report], or act at the moment of a send through [onSend] (throwing there fails it).
 */
internal open class RecordingMessageCarrier : NoopMessageCarrier() {
    data class Sent(val target: AccountId, val payload: DagPayload, val audience: Audience, val wakePhones: Boolean)

    val sent = mutableListOf<Sent>()
    val offers = mutableListOf<Pair<AccountId, SpaceOfferPayload.Offer>>()
    val readStates = mutableListOf<Pair<ReadStatePayload, Boolean>>()
    val typing = mutableListOf<Pair<Set<AccountId>, RoomId>>()
    val startedSyncs = mutableListOf<Pair<SyncId, Instant>>()
    val endedSyncs = mutableListOf<SyncId>()
    val hurriedSyncs = mutableListOf<SyncId>()

    /** The syncs a device has been asked for: [endSync] says so. */
    val askedSyncs = mutableSetOf<SyncId>()
    val reopenedSyncs = mutableListOf<Pair<SyncId, AccountId>>()

    var report = AccountPushReport(devicesTotal = 1, devicesQueued = 1, devicesDeferred = 0, devicesFailed = 0)
    var onSend: suspend (Sent) -> Unit = {}
    var onSendOffer: suspend (AccountId, SpaceOfferPayload.Offer) -> Unit = { _, _ -> }

    override val incomingMessages = MutableSharedFlow<DagPayload>(extraBufferCapacity = 64)
    override val deliveries = MutableSharedFlow<MessageAck>(extraBufferCapacity = 64)
    override val typingIndicators = MutableSharedFlow<TypingIndicatorEvent>(extraBufferCapacity = 64)
    override val frontiers = MutableSharedFlow<PingFrontiers>(extraBufferCapacity = 64)
    override val ownDeviceLinks = MutableSharedFlow<Unit>(extraBufferCapacity = 64)

    override suspend fun sendMessage(
        target: AccountId,
        payload: DagPayload,
        audience: Audience,
        wakePhones: Boolean,
    ): AccountPushReport {
        val message = Sent(target, payload, audience, wakePhones)
        onSend(message)
        sent += message
        return report
    }

    override suspend fun sendSpaceOffer(target: AccountId, offer: SpaceOfferPayload.Offer): AccountPushReport {
        onSendOffer(target, offer)
        offers += target to offer
        return report
    }

    override suspend fun sendReadState(state: ReadStatePayload, linkedOnly: Boolean): Boolean {
        readStates += state to linkedOnly
        return true
    }

    override suspend fun sendTypingIndicator(targets: Collection<AccountId>, roomId: RoomId, interval: Duration) {
        typing += targets.toSet() to roomId
    }

    override suspend fun startSync(syncId: SyncId, firstAttemptAt: Instant) {
        startedSyncs += syncId to firstAttemptAt
    }

    override suspend fun endSync(syncId: SyncId): Boolean {
        endedSyncs += syncId
        return syncId in askedSyncs
    }

    override suspend fun hurrySyncs(syncIds: Collection<SyncId>) {
        hurriedSyncs += syncIds
    }

    override suspend fun reopenSync(syncId: SyncId, account: AccountId) {
        reopenedSyncs += syncId to account
    }
}
