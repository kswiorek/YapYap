package org.yapyap.routing.router

import org.yapyap.transport.tor.backend.TorBootstrapProblem
import org.yapyap.transport.tor.backend.TorHealth
import org.yapyap.transport.tor.backend.TorPublishState
import org.yapyap.transport.tor.backend.TorRecoveryStep

/**
 * Local transport status: whether this device can talk to the network, and
 * whether our own onion address is dialable by others yet. Device-local (no
 * peer involved), so it is safe to surface on the Orchestrator itself —
 * including to headless relays, which have no runtime services.
 *
 * Messages sent in any state but [Online] are not lost: they wait in the
 * outbox and the peers' pull path, and go out once connected.
 */
public sealed interface LocalTransportStatus {
    /** The device has no usable network connection. */
    public data object NoNetwork : LocalTransportStatus

    /**
     * Tor is connecting to the network ([progress] 0–99 %). [problem] is set
     * while Tor reports trouble reaching relays; it often clears on its own, so
     * it is detail, not a verdict.
     */
    public data class Connecting(
        val progress: Int,
        val problem: TransportProblem?,
    ) : LocalTransportStatus

    /** Tor was connected but lost the network; it reconnects on its own. */
    public data object Reconnecting : LocalTransportStatus

    /**
     * Tor got stuck while the network is fine and is being fixed automatically
     * ([action] is the current step). [progress] is Tor's bootstrap percentage
     * while it reconnects, null once it is up again and only our address is
     * being re-proven.
     */
    public data class Recovering(
        val action: RecoveryAction,
        val progress: Int?,
        val problem: TransportProblem?,
    ) : LocalTransportStatus

    /**
     * Tor is connected, but our address isn't proven dialable yet: a fresh
     * descriptor (after every start or network change) takes a while to
     * propagate. Outbound bootstrap dials ride the slow retry path meanwhile.
     * With [linked], a link to some peer is open, whoever opened it: messages flow both ways over it,
     * and only somebody without a link to us (a newcomer we invited, say) still waits for our address.
     */
    public data class WarmingUp(val linked: Boolean) : LocalTransportStatus

    /** Connected and our address is dialable. */
    public data object Online : LocalTransportStatus

    /**
     * Connected, but our address could not be proven dialable within the
     * budget. Still retrying underneath, so this can resolve to [Online].
     */
    public data object Degraded : LocalTransportStatus

    /** The trouble Tor reports, for the two states that carry one; null otherwise. */
    public fun problemOrNull(): TransportProblem? = when (this) {
        is Connecting -> problem
        is Recovering -> problem
        NoNetwork, Reconnecting, is WarmingUp, Online, Degraded -> null
    }
}

/** Why Tor is having trouble connecting. [detail] is diagnostic text (reason, relay address), not user copy. */
public data class TransportProblem(
    val kind: TransportProblemKind,
    val detail: String,
)

public enum class TransportProblemKind {
    /** Tor can't reach the relays it tries (refused, no route, timeouts): a blocked or broken network. */
    RELAYS_UNREACHABLE,

    /** Anything else Tor reported. */
    OTHER,
}

/** What automatic recovery is doing, cheapest first. None of it changes our address. */
public enum class RecoveryAction {
    /** Dropping and re-making Tor's network connections. */
    RECONNECTING,

    /** Restarting Tor. */
    RESTARTING,

    /** Restarting Tor with a fresh copy of the network directory. */
    REFRESHING_DIRECTORY,

    /** Restarting Tor with newly chosen entry relays (rare; at most once a day). */
    RESETTING_ENTRY_RELAYS,
}

/**
 * Folds Tor daemon health, onion publish state and the current recovery step into one
 * [LocalTransportStatus]. Precedence: no network, then an active recovery (until Tor is up and
 * published again), then Tor's own connection state, and only once Tor is ready the publish state.
 * [linked]: a link to some peer is open.
 */
internal fun localTransportStatus(
    health: TorHealth,
    publish: TorPublishState,
    recovery: TorRecoveryStep? = null,
    linked: Boolean = false,
): LocalTransportStatus {
    if (recovery != null && health != TorHealth.NoNetwork &&
        !(health == TorHealth.Ready && publish == TorPublishState.PUBLISHED)
    ) {
        val bootstrapping = health as? TorHealth.Bootstrapping
        return LocalTransportStatus.Recovering(
            action = recovery.toRecoveryAction(),
            progress = when (health) {
                TorHealth.Ready -> null
                is TorHealth.Bootstrapping -> health.progress
                else -> 0
            },
            problem = bootstrapping?.problem?.toTransportProblem(),
        )
    }
    return when (health) {
        TorHealth.NoNetwork -> LocalTransportStatus.NoNetwork
        TorHealth.Stopped, TorHealth.Starting -> LocalTransportStatus.Connecting(progress = 0, problem = null)
        is TorHealth.Bootstrapping -> LocalTransportStatus.Connecting(
            progress = health.progress,
            problem = health.problem?.toTransportProblem(),
        )

        TorHealth.NetworkDown -> LocalTransportStatus.Reconnecting
        TorHealth.Ready -> when (publish) {
            TorPublishState.PUBLISHING -> LocalTransportStatus.WarmingUp(linked)
            TorPublishState.PUBLISHED -> LocalTransportStatus.Online
            TorPublishState.DEGRADED -> LocalTransportStatus.Degraded
        }
    }
}

private fun TorRecoveryStep.toRecoveryAction(): RecoveryAction = when (this) {
    TorRecoveryStep.CYCLE_NETWORK -> RecoveryAction.RECONNECTING
    TorRecoveryStep.RESTART_DAEMON -> RecoveryAction.RESTARTING
    TorRecoveryStep.PURGE_DIRECTORY_CACHE -> RecoveryAction.REFRESHING_DIRECTORY
    TorRecoveryStep.RESET_GUARD_STATE -> RecoveryAction.RESETTING_ENTRY_RELAYS
}

/** Tor's bootstrap `REASON` codes that mean "can't reach relays". */
private val RELAY_UNREACHABLE_REASONS = setOf("CONNECTREFUSED", "CONNECTRESET", "TIMEOUT", "NOROUTE", "IOERROR", "DONE")

private fun TorBootstrapProblem.toTransportProblem(): TransportProblem = TransportProblem(
    kind = if (reason in RELAY_UNREACHABLE_REASONS) TransportProblemKind.RELAYS_UNREACHABLE else TransportProblemKind.OTHER,
    detail = buildString {
        append(reason)
        hostAddr?.let { append(" to ").append(it) }
        warning?.let { append(" (").append(it).append(')') }
        count?.takeIf { it > 1 }?.let { append(", ").append(it).append(" times") }
    },
)
