package org.yapyap.routing.router

import kotlinx.coroutines.flow.StateFlow
import org.yapyap.crypto.identity.LocalIdentity
import org.yapyap.protection.service.EnvelopeProtections
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.IdentityStatus
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.PacketType
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.RoomId
import org.yapyap.protocol.TorEndpoint
import org.yapyap.protocol.envelopes.BinaryEnvelope
import org.yapyap.protocol.envelopes.BootstrapPayload
import org.yapyap.protocol.envelopes.PacketNackReason
import org.yapyap.protocol.envelopes.PushTarget
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.protocol.envelopes.UnsignedEnvelope
import org.yapyap.routing.link.PeerLinks
import org.yapyap.routing.link.TorPeerSessions
import org.yapyap.routing.store.OutboxTag
import org.yapyap.transport.tor.transport.TorTransport
import org.yapyap.transport.webrtc.transport.WebRtcTransport
import kotlin.time.Clock
import kotlin.time.Duration
import kotlin.time.Instant
import kotlin.uuid.Uuid

internal enum class RouterTransport {
    TOR,
    WEBRTC
}

/**
 * Per-account push report: how the fan-out to every device of one target account went.
 *
 * Mechanics only — no GUI vocabulary; display categorization is the caller's job.
 * Push is a latency path: the DAG pull path delivers regardless of these counts,
 * so no count here is a delivery verdict. Relay deposits are a router-internal
 * delivery mechanism, not destinations, and never appear in these counts.
 */
internal data class AccountPushReport(
    /** Peer devices found for the account (excluding the originating device). */
    val devicesTotal: Int,
    /** Envelopes accepted by the outbox (direct or relay-supplemented). */
    val devicesQueued: Int,
    /** Protection deferred (session/identity prerequisites) — payloads leave on
     * their own once the crypto session is ready; render as pending, not failed. */
    val devicesDeferred: Int,
    /** Permanent protection/size failures. */
    val devicesFailed: Int,
)

/** What the router knows about reaching one account, for display only; see [Presence.accountReach]. */
internal data class AccountReach(
    /** When any of the account's devices was last heard from; null when none ever was. */
    val lastSeen: Instant?,
)

/**
 * A received typing indicator, already resolved from a source [PeerId] to the author's
 * [senderAccountId]. Emitted per-account (multiple devices of the same account collapse here);
 * room state management and idle-timeout handling are an orchestrator concern.
 */
internal data class TypingIndicatorEvent(
    val senderAccountId: AccountId,
    val roomId: RoomId,
    val interval: Duration,
    val receivedAt: Instant,
)

/**
 * An opaque key for one device sending call presence, minted by this router (docs/modules/av/design.md §4.3).
 * The orchestrator keys participants by `(account, handle)` and never learns the device's address; the
 * router maps a handle back to its device when media needs it. Lives as long as the router.
 */
internal data class CallHandle(val value: Uuid)

/** What [CallCarrier.inbound] hands up, per sending device. */
internal sealed interface CallInbound {
    val account: AccountId
    val handle: CallHandle

    /**
     * [presence] from one device of [account]. [device] is the device's identity id, for display and
     * per-device settings only; [handle] is the key. [receivedAt] turns the relative `joinedAgoMillis`
     * into a local time.
     */
    data class Presence(
        override val account: AccountId,
        override val handle: CallHandle,
        val device: PeerId,
        val presence: SystemPayload.CallPresence,
        val receivedAt: Instant,
    ) : CallInbound

    /** The device confirmed that it knows of our call in [roomId], which rings for its account. */
    data class RingReceived(
        override val account: AccountId,
        override val handle: CallHandle,
        val roomId: RoomId,
    ) : CallInbound

    /** The device logged off (`LOG_OFF`): it left every call it was in. */
    data class LoggedOff(
        override val account: AccountId,
        override val handle: CallHandle,
    ) : CallInbound
}

/** The direct connection that carries a peer's media. Never a reason the call itself fails (§12.4.8). */
public enum class PeerConnectionState {
    /** Not connected yet (no session, or one being set up); the core keeps trying. */
    CONNECTING,
    CONNECTED,

    /** Connecting timed out; the core keeps trying, and a connect clears it. The GUI may show its network warning. */
    FAILED,
}

/**
 * Audio levels, 0.0 (silence) to 1.0 (full scale): [self] is our microphone as captured, [byHandle] what each
 * sending device's audio arrives at. Devices with no audio reading are absent.
 */
internal data class CallAudioLevels(val self: Double, val byHandle: Map<CallHandle, Double>) {
    companion object {
        val NONE = CallAudioLevels(0.0, emptyMap())
    }
}

/**
 * One inbound ping, resolved to the sender's account.
 *
 * The sender account is the authenticated pinger's account
 * (`getAccountIdForDevice`), or null when the device is unknown. Null senders
 * still drive frontier sync for known rooms (membership candidates suffice);
 * only the unknown-room candidate path needs the sender (docs/modules/room events.md
 * §6), so a null sender there skips row creation and a later ping re-triggers
 * once identity lands.
 *
 * The probing device id itself never leaves the routing layer: the only
 * device-granular pending-sync op (re-opening an attempted device on a ping
 * about the room) runs in `PingProvider` against the repository directly.
 * Everything crossing into the orchestrator is account-level.
 */
internal data class PingFrontiers(
    val senderAccount: AccountId?,
    val roomFrontiers: List<Pair<RoomId, List<MessageId>>>,
)

/**
 * An authenticated bootstrap-family packet received over the wire. The envelope has already passed
 * its kind-specific authentication ([org.yapyap.protection.envelope.BootstrapProtection] —
 * the AEAD intro gate or the account-sig recovery request check); the payload kind selects the
 * handling role: INTRO → the newcomer-side onboarding provider, RECOVERY_REQUEST → the recovery
 * responder (INVITE never travels on the wire — it is an out-of-band QR/CLI artifact).
 */
internal data class BootstrapPacketEvent(
    val payload: BootstrapPayload,
    val receivedAt: Instant,
)

internal sealed interface InboundSideEffect {
    /**
     * Direct reply to the source (FILE ACK/CANCEL/COMPLETE): ordinary routable packet, enqueued
     * untagged with no relay backup — control packets are politeness, bounded by the TTL.
     */
    data class EnqueueDirect(val envelope: BinaryEnvelope) : InboundSideEffect

    /** The target answered our outbox packet: ACK when [nackReason] is null, else a terminal NACK. */
    data class OutboxDisposition(val packetId: Uuid, val nackReason: PacketNackReason? = null) : InboundSideEffect

    data class PeerHeartbeat(val peerId: PeerId, val ping: SystemPayload.Ping) : InboundSideEffect
    data class PeerOffline(val peerId: PeerId) : InboundSideEffect
}

internal sealed interface InboundHandleResult {
    val sideEffects: List<InboundSideEffect>

    /**
     * Handled: ACKed when the sender asked for a disposition. [userTraffic] is false for a message that is no progress
     * of the user's conversations, so it doesn't keep a node running.
     */
    data class Success(
        override val sideEffects: List<InboundSideEffect> = emptyList(),
        val userTraffic: Boolean = true,
    ) : InboundHandleResult

    data class Deferred(override val sideEffects: List<InboundSideEffect> = emptyList()) : InboundHandleResult
    data class Rejected(
        val reason: PacketNackReason,
        override val sideEffects: List<InboundSideEffect> = emptyList(),
    ) : InboundHandleResult

    /**
     * What the sender is answered depends on work that takes a while: [answer] runs off the inbound path, and what it
     * returns is answered then. A duplicate that comes meanwhile gets no answer.
     */
    class Later(val answer: suspend () -> InboundHandleResult) : InboundHandleResult {
        override val sideEffects: List<InboundSideEffect> get() = emptyList()
    }
}

/** How a tagged outbox entry left the outbox ([org.yapyap.routing.outbound.OutboxProcessor.outcomes]). */
internal sealed interface OutboxOutcome {
    val tag: OutboxTag
    val target: PeerId

    /** The outbox row that left (chunk rows share their transfer tag; this tells them apart). */
    val packetId: Uuid

    data class Acked(
        override val tag: OutboxTag,
        override val target: PeerId,
        override val packetId: Uuid,
    ) : OutboxOutcome

    data class Nacked(
        override val tag: OutboxTag,
        override val target: PeerId,
        override val packetId: Uuid,
        val reason: PacketNackReason,
    ) : OutboxOutcome

    data class Expired(
        override val tag: OutboxTag,
        override val target: PeerId,
        override val packetId: Uuid,
    ) : OutboxOutcome
}

internal sealed interface PeerSendOutcome {
    /** Direct delivery queued; [relaysDeposited] is how many extra relay copies were enqueued. */
    data class Queued(val relaysDeposited: Int = 0) : PeerSendOutcome

    /**
     * Protection deferred (session/identity prerequisites) — the payload is staged in
     * pending_sends and leaves automatically once the crypto session is ready.
     * Surfaces as [AccountPushReport.devicesDeferred]; the caller maps it to a
     * pending display state, never a failure.
     */
    data object Deferred : PeerSendOutcome

    data object PermanentFailure : PeerSendOutcome
}

/**
 * What a device is for, as far as routing cares: a [USER] device has a person behind it; a [RELAY] (a headless relay,
 * docs/modules/headless/plan.md §5) only stores and forwards and serves the global chain.
 */
internal enum class DeviceRole {
    USER,
    RELAY,
}

/**
 * Which devices of an account a send reaches. The orchestrator picks it per payload ([EVERYONE] for the global
 * chain); the router only filters devices by [DeviceRole]. Typing, call presence, file seals, space offers and direct
 * links are always [USERS].
 */
internal enum class Audience {
    USERS,
    EVERYONE,
}

/**
 * What the router may know about accounts and devices: which devices an account has and whether
 * they are active. Read-only; the identity tables are written by the orchestrator's folds.
 */
internal interface DeviceDirectory {
    /** Owning account of a device, or null when the device is unknown ("unknown device", not an error). */
    suspend fun getAccountIdForDevice(deviceId: PeerId): AccountId?

    /** The account's non-banned devices that [audience] includes. */
    suspend fun getAllPeerDevicesForAccount(accountId: AccountId, audience: Audience): List<PeerId>

    suspend fun getAllPeerDevicesForAccounts(accountIds: Collection<AccountId>, audience: Audience): List<PeerId>

    /** Every non-banned device that [audience] includes, local included — the candidate list for ping/relay/link fan-out. */
    suspend fun getAllActiveDeviceIds(audience: Audience): List<PeerId>

    /** The device's role (device type `HEADLESS` is [DeviceRole.RELAY]); an unknown device is [DeviceRole.USER]. */
    suspend fun getDeviceRole(deviceId: PeerId): DeviceRole

    /** Device ban state, or null when the device has no row (absence asserts nothing). */
    suspend fun getDeviceStatus(deviceId: PeerId): IdentityStatus?

    /** Account status, or null when absent (absence asserts nothing — never read it as "removed"). */
    suspend fun getAccountStatus(accountId: AccountId): IdentityStatus?

    /** The endpoint the device declared (chain AddDevice or intro), or null when the device is unknown. */
    suspend fun getDeclaredTorEndpoint(deviceId: PeerId): TorEndpoint?

    /** The device's type, or null when the device is unknown. */
    suspend fun getDeviceType(deviceId: PeerId): DeviceType?

    /** The device's push target from the chain, or null when it has none this version can use. */
    suspend fun getPushTarget(deviceId: PeerId): PushTarget?

    /**
     * The devices that may be able to push to [target], this one included: for FCM those that offer its Firebase
     * project, for UnifiedPush every non-banned desktop and headless device, since forwarding is not announced.
     */
    suspend fun getPushProviders(target: PushTarget): List<PeerId>

    /**
     * Relay admission (docs/modules/envelope-redesign.md §3.2): a device we know, whose own status and whose
     * account's status are both not BANNED. A relay stores only what such an origin sent it, for such
     * a final target.
     */
    suspend fun isKnownNonBanned(device: PeerId): Boolean {
        val deviceStatus = getDeviceStatus(device) ?: return false
        if (deviceStatus == IdentityStatus.BANNED) return false
        val account = getAccountIdForDevice(device) ?: return true
        return getAccountStatus(account) != IdentityStatus.BANNED
    }

    /** A device with an account, itself ACTIVE (not removed or revoked), whose account is not BANNED. */
    suspend fun isActive(device: PeerId): Boolean {
        val account = getAccountIdForDevice(device) ?: return false
        if (getDeviceStatus(device) != IdentityStatus.ACTIVE) return false
        return getAccountStatus(account) != IdentityStatus.BANNED
    }
}

/** Where devices can be reached: the router's own state about peers (it is the only writer). */
internal interface DeviceRouteStore {
    /** The endpoint the router last proved for the device, else the one it declared; null when unknown. */
    suspend fun resolveTorEndpointForDevice(deviceId: PeerId): TorEndpoint?

    /** Records an endpoint proven by an authenticated inbound stream, or our own after Tor starts. */
    suspend fun upsertPeerTorEndpoint(deviceId: PeerId, torEndpoint: TorEndpoint)
}

/**
 * The ambient world of a routing component: who we are ([localIdentity], [localDeviceId]), the
 * device world as the orchestrator reports it ([devices]), how we reach peers ([torTransport],
 * [webRtcTransport], [torPeers] and the open [peerLinks]), how we sign envelopes and seal content
 * ([envelopeProtections]), the sizes the transports leave us ([transportLimits], [fileLimits]),
 * time and rules ([clock], [routerConfig]).
 *
 * No stores, engines, or policies: routing-owned state (`routes`, the packet deduplicator, the
 * outbox) and everything routing builds are explicit constructor dependencies of their owners.
 */
internal class RoutingContext(
    val localIdentity: LocalIdentity,
    val localDeviceId: PeerId,
    val devices: DeviceDirectory,
    val torTransport: TorTransport,
    val webRtcTransport: WebRtcTransport,
    /** Tor's sessions keyed by device id, and where each device's onion is. */
    val torPeers: TorPeerSessions,
    val transportLimits: TransportLimits,
    val fileLimits: FileLimits,
    val envelopeProtections: EnvelopeProtections,
    val clock: Clock,
    val routerConfig: StateFlow<RouterConfig>,
) {
    /** Live links to peers over every transport. */
    val peerLinks: PeerLinks = PeerLinks(
        mapOf(RouterTransport.WEBRTC to webRtcTransport, RouterTransport.TOR to torPeers),
    )

    val userTraffic: UserTraffic = UserTraffic(clock)

    /**
     * A new envelope from this device to [target], signed as its hop (every envelope we send,
     * relay forwards included, is signed by us). [expiresAt] is the content's: a forward copies
     * the one it received and never extends it. [packetId] is what a confirmation names, for a sender that waits for one.
     */
    suspend fun envelope(
        packetType: PacketType,
        target: PeerId,
        routingHeader: ByteArray,
        content: ByteArray = NO_CONTENT,
        expiresAt: Instant,
        dispositionRequested: Boolean,
        packetId: Uuid = Uuid.random(),
    ): BinaryEnvelope = envelopeProtections.hop.sign(
        UnsignedEnvelope(
            packetId = packetId,
            packetType = packetType,
            dispositionRequested = dispositionRequested,
            createdAt = minOf(clock.now(), expiresAt),
            expiresAt = expiresAt,
            source = localDeviceId,
            target = target,
            routingHeader = routingHeader,
            content = content,
        ),
    )

    private companion object {
        val NO_CONTENT = ByteArray(0)
    }
}