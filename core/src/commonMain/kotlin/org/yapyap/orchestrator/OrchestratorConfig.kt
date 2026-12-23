package org.yapyap.orchestrator

import org.yapyap.orchestrator.push.PushGatewaySettings
import org.yapyap.protocol.envelopes.DeviceService
import org.yapyap.protocol.envelopes.FcmClientConfig
import kotlin.time.Duration
import kotlin.time.Duration.Companion.days
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.milliseconds
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds

internal data class OrchestratorConfig(
    val maintenanceInterval: Duration = 1.hours,
    /** Send cadence for typing indicators while the user is composing; receivers idle-timeout at ~2x this. */
    val typingIndicatorInterval: Duration = 3.seconds,
    /** Delay before a freshly created pending sync is first attempted (lets in-flight messages land). */
    val syncGracePeriod: Duration = 60.seconds,
    /**
     * How often the file pull coordinator sweeps pending pulls and stalled receives. This is
     * the trigger-state sweep; routing runs its own file sweeps on `RouterConfig.fileSweepInterval`.
     */
    val fileSweepInterval: Duration = 30.seconds,
    /**
     * Receiver gap trigger (design §8): an IN_FLIGHT receive whose contiguous prefix does not
     * advance for this long goes STALLED and the request path re-opens.
     */
    val fileStallTimeout: Duration = 10.minutes,
    /** Staging bound (design §8): chunks beyond the prefix that cannot extend it are deferred past this. */
    val maxStagedBytes: Long = 32L * 1024L * 1024L,
    /** Files imported in parallel by one send; two keeps an HDD or phone storage from thrashing. */
    val maxConcurrentImports: Int = 2,
    /** Block mismatches before a receive fails (design §8). */
    val fileHashRetryLimit: Int = 3,
    /**
     * Every file at or below this is fetched automatically, small included; above it only a user
     * click does (design §8). It is about the user's attention and disk, orthogonal to the router's
     * small/large boundary.
     */
    val autoDownloadMaxBytes: Long = 250L * 1024L * 1024L,
    /** Checkpoint cadence (design §8): one append, fsync and prefix commit per this many bytes, */
    val fileCheckpointBytes: Long = 8L * 1024L * 1024L,
    /** or per this long, whichever comes first. */
    val fileCheckpointInterval: Duration = 2.seconds,
    /** Roster re-read cadence for the identity service (silent lastSeen aging emits nothing). */
    val identityRefreshInterval: Duration = 60.seconds,
    /** Max messages returned per sync response (responder-side page size). */
    val syncMaxMessages: Int = 20,
    /**
     * Max requester frontier IDs honored per sync response (responder-side bound).
     * Policy: truncate, never refuse (docs/room events.md §6) — the bound is a
     * DoS guard against forged requests, not a paging mechanism (appends
     * reference the whole frontier, so the covering antichain stays tiny).
     * Truncation is merely wasteful, never incorrect: see DefaultSyncPayloadProvider.
     */
    val syncMaxKnownIds: Int = 64,
    /**
     * Backoff between removal-node re-pushes to the same account and room
     * (ping-contradiction recovery, docs/room events.md §6): the ping is the
     * proof, the backoff is the rate governor.
     */
    val removalRePushBackoff: Duration = 1.hours,
    /**
     * Newcomer onboarding session budget (AWAITING_INTRO + SYNCING wall-clock):
     * how long the newcomer waits for the sponsor intro and the follow-up
     * global-room sync before burning the secret (TIMED_OUT). Must be longer than
     * the router's bootstrap envelope TTL (checked in `wiring/ConfigInvariants`).
     */
    val onboardingSessionLifetime: Duration = 40.minutes,
    /**
     * Refresh cadence of this device's call presence while in a call; receivers expire it at
     * [callPresenceExpiryFactor] times this.
     */
    val callPresenceInterval: Duration = 15.seconds,
    /**
     * A participant's call presence expires this many of its refresh intervals after it was last heard: above 2, so one
     * lost refresh does not drop anyone.
     */
    val callPresenceExpiryFactor: Double = 2.5,
    /** A call rings while every participant joined less than this long ago (docs/av/design.md §5). */
    val callRingWindow: Duration = 45.seconds,
    /** Expiry and ringing tick of the call service: silent participants age out and ringing windows end. */
    val callExpiryTick: Duration = 1.seconds,
    /**
     * Single device per call (docs/av/design.md §7.2): this device leaves a call when another device of
     * its account joins it later. On by default, since two devices in one physical room feed back.
     */
    val singleDevicePerCall: Boolean = true,
    /**
     * Text budget of one account metadata node (decision A2/I3): the UTF-8 bytes of keys and values the
     * projector commits for the free-text fields; the display name never counts. Network-uniform, so every device trims the same entries.
     */
    val metadataBudgetBytes: Int = 2048,
    /**
     * How long the space reconciler waits before correcting a room after a control-room change another
     * account authored (docs/spaces/spaces.md §C.5): the acting admin's device finishes its own action first.
     * A local mechanic, not a network setting.
     */
    val reconcileGrace: Duration = 30.seconds,
    /**
     * How long the space reconciler holds a correction back because the control node its room row cites is not held
     * locally (docs/spaces/spaces.md §C.5), counted from when this device first saw the node missing. A local mechanic.
     */
    val staleCauseWait: Duration = 5.minutes,
    /** How long a received space offer stays in the inbox (decision I12). Network-uniform: every member expires offers alike. */
    val spaceOfferLifetime: Duration = 48.hours,
    /** Offers kept per inviter, newest first, so one inviter cannot fill the inbox. A device-local bound, not a network setting. */
    val maxSpaceOffersPerInviter: Int = 8,
    /** Offers kept over all inviters, newest first. A device-local bound, not a network setting. */
    val maxSpaceOffersTotal: Int = 64,
    /**
     * Nodes a device pushes to an account that just became a member of a room (docs/room events.md §6), the newest of
     * its history, oldest first; anything older is pulled. A local mechanic bounding one membership's burst of sends.
     */
    val historyPushMax: Int = 500,
    /** Delivery tracking: newest undelivered messages checked per ping and room; older ones wait for later pings. */
    val deliveryMaxPendingChecked: Int = 200,
    /** Delivery tracking: messages visited per ping and room when walking down from the peer's tips. */
    val deliveryMaxWalk: Int = 5_000,
    /** Delivery tracking and read state: a walk goes this much further back than the oldest message it is about, for clock skew. */
    val deliveryClockSkewSlack: Duration = 10.minutes,
    /** Read state: messages visited when working out what is unread in a room; what it had left counts as unread. */
    val unreadMaxWalk: Int = 5_000,
    /** Read state: how long changes to rooms gather before their unread messages are counted, so a sync counts rarely. */
    val unreadRecountDelay: Duration = 250.milliseconds,
    /** Read state: how long after reading, or after an own device links, it is sent; what changes meanwhile goes along. */
    val readStateSendDelay: Duration = 2.seconds,
    /**
     * How long a stopping node waits for the read state it just sent to leave; the shutdown has other work to fit in.
     * Half of it is for the devices to confirm it, the rest to hand what they did not to relays.
     */
    val stopSendWait: Duration = 3.seconds,
    /** When this desktop gets the user's phones woken for messages it received (docs/mobile/push-notifications.md §5.3). */
    val notifyMyPhone: NotifyMyPhone = NotifyMyPhone.WHEN_AWAY,
    /** Whether quitting this desktop hands the messages still unread over to the user's phones. */
    val handOverOnQuit: Boolean = false,
    /**
     * The STUN/TURN server this device offers the network (docs/headless/plan.md §9.2): its urls (empty offers
     * none), and the username and credential a TURN server needs (empty for none). Published on the global chain.
     */
    val iceServerUrls: List<String> = emptyList(),
    val iceServerUsername: String = "",
    val iceServerCredential: String = "",
    /**
     * A relay's own Firebase project, which it pushes to phones for (docs/mobile/push-notifications.md §2.4): the four
     * public identifiers and the service account's key file, JSON, which is a secret. All empty for none. Only a
     * relay reads them; the app has a form.
     */
    val fcmProjectId: String = "",
    val fcmApplicationId: String = "",
    val fcmApiKey: String = "",
    val fcmSenderId: String = "",
    val fcmServiceAccount: String = "",
    /** Wait before a relay's push gateway settings that couldn't be applied are tried again, doubling per attempt. */
    val pushGatewaySetupRetryDelay: Duration = 1.minutes,
    /** Cap on [pushGatewaySetupRetryDelay]'s doubling. */
    val pushGatewaySetupMaxRetryDelay: Duration = 1.hours,
) {
    /**
     * The services this device offers the network, built from the fields above: the ICE server when it has urls.
     * Built with the config, so a server the wire would refuse makes the config itself invalid. A TURN server without
     * its username and credential is not offered yet: the three are set one at a time.
     */
    val offeredServices: List<DeviceService> =
        if (iceServerUrls.isEmpty()) {
            emptyList()
        } else {
            listOf(
                DeviceService.IceServer(
                    urls = iceServerUrls,
                    username = iceServerUsername.ifEmpty { null },
                    credential = iceServerCredential.ifEmpty { null },
                ),
            ).filter { it.usable }
        }

    /** The fields above as a whole. Built with the config, so an identifier the wire would refuse makes it invalid. */
    val pushGateway: PushGatewaySettings = run {
        val values = listOf(fcmProjectId, fcmApplicationId, fcmApiKey, fcmSenderId, fcmServiceAccount)
        when {
            values.all { it.isEmpty() } -> PushGatewaySettings.None
            values.any { it.isEmpty() } -> PushGatewaySettings.Incomplete
            else -> PushGatewaySettings.Fcm(
                FcmClientConfig(fcmProjectId, fcmApplicationId, fcmApiKey, fcmSenderId),
                fcmServiceAccount,
            )
        }
    }

    init {
        iceServerUrls.forEach { url ->
            require(DeviceService.IceServer.isValidUrl(url)) { "'$url' is not a stun:, turn: or turns: url" }
        }
        require(pushGatewaySetupRetryDelay > Duration.ZERO) { "pushGatewaySetupRetryDelay must be > 0" }
        require(pushGatewaySetupMaxRetryDelay >= pushGatewaySetupRetryDelay) {
            "pushGatewaySetupMaxRetryDelay must be >= pushGatewaySetupRetryDelay"
        }
        require(maintenanceInterval > Duration.ZERO) { "maintenanceIntervalSeconds must be > 0" }
        require(typingIndicatorInterval > Duration.ZERO) { "typingIndicatorInterval must be > 0" }
        require(syncGracePeriod >= Duration.ZERO) { "syncGracePeriodSeconds must be >= 0" }
        require(fileSweepInterval > Duration.ZERO) { "fileSweepInterval must be > 0" }
        require(fileStallTimeout > Duration.ZERO) { "fileStallTimeout must be > 0" }
        require(maxStagedBytes > 0) { "maxStagedBytes must be > 0" }
        require(maxConcurrentImports > 0) { "maxConcurrentImports must be > 0" }
        require(fileHashRetryLimit > 0) { "fileHashRetryLimit must be > 0" }
        require(autoDownloadMaxBytes >= 0) { "autoDownloadMaxBytes must be >= 0" }
        require(fileCheckpointBytes > 0) { "fileCheckpointBytes must be > 0" }
        require(fileCheckpointInterval > Duration.ZERO) { "fileCheckpointInterval must be > 0" }
        require(maxStagedBytes >= fileCheckpointBytes) { "maxStagedBytes must hold a checkpoint's worth" }
        require(identityRefreshInterval > Duration.ZERO) { "identityRefreshInterval must be > 0" }
        require(syncMaxMessages > 0) { "syncMaxMessages must be > 0" }
        require(syncMaxKnownIds > 0) { "syncMaxKnownIds must be > 0" }
        require(removalRePushBackoff > Duration.ZERO) { "removalRePushBackoff must be > 0" }
        require(onboardingSessionLifetime > Duration.ZERO) { "onboardingSessionLifetime must be > 0" }
        require(callPresenceInterval > Duration.ZERO) { "callPresenceInterval must be > 0" }
        require(callPresenceExpiryFactor > 2.0) { "callPresenceExpiryFactor must be > 2" }
        require(callRingWindow > Duration.ZERO) { "callRingWindow must be > 0" }
        require(metadataBudgetBytes > 0) { "metadataBudgetBytes must be > 0" }
        require(reconcileGrace >= Duration.ZERO) { "reconcileGrace must be >= 0" }
        require(staleCauseWait > Duration.ZERO) { "staleCauseWait must be > 0" }
        require(spaceOfferLifetime > Duration.ZERO) { "spaceOfferLifetime must be > 0" }
        require(maxSpaceOffersPerInviter > 0) { "maxSpaceOffersPerInviter must be > 0" }
        require(historyPushMax > 0) { "historyPushMax must be > 0" }
        require(deliveryMaxPendingChecked > 0) { "deliveryMaxPendingChecked must be > 0" }
        require(deliveryMaxWalk > 0) { "deliveryMaxWalk must be > 0" }
        require(deliveryClockSkewSlack >= Duration.ZERO) { "deliveryClockSkewSlack must be >= 0" }
        require(unreadMaxWalk > 0) { "unreadMaxWalk must be > 0" }
        require(unreadRecountDelay >= Duration.ZERO) { "unreadRecountDelay must be >= 0" }
        require(readStateSendDelay >= Duration.ZERO) { "readStateSendDelay must be >= 0" }
        require(stopSendWait >= Duration.ZERO) { "stopSendWait must be >= 0" }
        require(maxSpaceOffersTotal >= maxSpaceOffersPerInviter) { "maxSpaceOffersTotal must be >= maxSpaceOffersPerInviter" }
    }

    /** The wait after [attempts] earlier tries to apply a relay's push gateway settings. */
    fun pushGatewaySetupRetryDelayAfter(attempts: Int): Duration =
        (pushGatewaySetupRetryDelay * (1 shl attempts.coerceIn(0, 30))).coerceAtMost(pushGatewaySetupMaxRetryDelay)

    /** Leaves the values out: [iceServerCredential] and [fcmServiceAccount] are secrets. */
    override fun toString(): String = "OrchestratorConfig"
}

/** When a desktop hands the messages it received over to the user's phones. */
internal enum class NotifyMyPhone {
    /** Once the user is away from this desktop and not active on another one. */
    WHEN_AWAY,

    /** At once, active or not. */
    ALWAYS,

    /** Never: while this desktop runs it is the one that alerts. Senders wake the phones when it is off. */
    WHEN_OFF,
}
