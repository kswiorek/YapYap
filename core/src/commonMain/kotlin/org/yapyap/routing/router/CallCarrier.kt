package org.yapyap.routing.router

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.LocalSourceId
import org.yapyap.protocol.RemoteStreamId
import org.yapyap.protocol.envelopes.SourceKind
import org.yapyap.protocol.envelopes.SystemPayload
import kotlin.time.Duration

/**
 * Call presence between devices (docs/modules/av/design.md §4.2–§4.3). The router fans it out per account and
 * hands it up per sending device, keyed by an opaque [CallHandle]; it carries the room id and never
 * interprets it. Presence is soft state: only open links carry it, nothing is dialed, stored or relayed.
 */
internal interface CallCarrier {
    /** Presence received from other devices, and devices that logged off (which left every call). */
    val inbound: Flow<CallInbound>

    /**
     * Sends [presence] to every device of [targets] that has an open link, the local account's other
     * devices included; never to this device. Devices without a link are skipped: presence that waits
     * would be stale on arrival, and the link-up snapshot ([org.yapyap.routing.call.port.CallPresenceSnapshotProvider]) catches them up.
     *
     * With [ringingFor], the call rings for every account in [targets] that much longer: until then each of their phones
     * is woken by push (docs/modules/mobile/push-notifications.md), so it comes online and gets the snapshot.
     */
    suspend fun sendPresence(
        targets: Collection<AccountId>,
        presence: SystemPayload.CallPresence,
        ringingFor: Duration? = null,
    )

    /**
     * Which local sources to send to whom (docs/modules/av/design.md §7.3): each source goes to the devices behind its
     * handles and to no other device. The latest routes replace the previous ones, and the router keeps them
     * applied as direct sessions come and go (opening one where needed); empty routes send nothing.
     */
    fun setOutgoingMedia(routes: Map<LocalSourceId, Set<CallHandle>>)

    /**
     * The streams other devices send us, by the handle of the sending device (the same handle its presence
     * carries). A stream joins when its track arrives and leaves when it ends: the peer removed it or the
     * session closed. A device may send streams before its presence arrives.
     */
    val inboundStreams: StateFlow<Map<CallHandle, Map<RemoteStreamId, SourceKind>>>

    /**
     * The session state for media of each device we send to or receive from, by handle; a device the router
     * has nothing to do with yet is absent (it is still connecting, as far as the call goes).
     */
    val connections: StateFlow<Map<CallHandle, PeerConnectionState>>

    /**
     * Audio levels of the sessions carrying call media, read from statistics every `callStatsInterval`
     * (docs/modules/av/design.md §12.4.5); [CallAudioLevels.NONE] while none carries media.
     */
    val audioLevels: StateFlow<CallAudioLevels>

    /**
     * Our microphone's level as it is sent, 0..1, read from one session carrying call media every
     * `callInputLevelInterval` while collected: faster than [audioLevels], for the loudness gate. Silent while no
     * session carries media.
     */
    fun inputLevel(): Flow<Double>
}
