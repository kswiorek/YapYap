package org.yapyap.routing.router

import org.yapyap.transport.tor.backend.TorBootstrapProblem
import org.yapyap.transport.tor.backend.TorHealth
import org.yapyap.transport.tor.backend.TorPublishState
import org.yapyap.transport.tor.backend.TorRecoveryStep
import kotlin.test.Test
import kotlin.test.assertEquals

class LocalTransportStatusTest {

    private val noRoute = TorBootstrapProblem(
        reason = "NOROUTE",
        warning = "No route to host",
        count = 3,
        hostAddr = "95.216.23.120:9001",
    )

    @Test
    fun noNetwork_winsOverEverything() {
        TorPublishState.entries.forEach { publish ->
            assertEquals(LocalTransportStatus.NoNetwork, localTransportStatus(TorHealth.NoNetwork, publish))
        }
    }

    @Test
    fun beforeReady_publishStateIsIgnored() {
        assertEquals(
            LocalTransportStatus.Connecting(0, null),
            localTransportStatus(TorHealth.Starting, TorPublishState.PUBLISHED),
        )
        assertEquals(
            LocalTransportStatus.Connecting(45, null),
            localTransportStatus(TorHealth.Bootstrapping(45, null), TorPublishState.PUBLISHED),
        )
        assertEquals(
            LocalTransportStatus.Reconnecting,
            localTransportStatus(TorHealth.NetworkDown, TorPublishState.PUBLISHED),
        )
    }

    @Test
    fun ready_followsPublishState() {
        assertEquals(
            LocalTransportStatus.WarmingUp(linked = false),
            localTransportStatus(TorHealth.Ready, TorPublishState.PUBLISHING),
        )
        assertEquals(LocalTransportStatus.Online, localTransportStatus(TorHealth.Ready, TorPublishState.PUBLISHED))
        assertEquals(LocalTransportStatus.Degraded, localTransportStatus(TorHealth.Ready, TorPublishState.DEGRADED))
    }

    @Test
    fun link_showsOnlyWhileTheAddressIsNotProven() {
        assertEquals(
            LocalTransportStatus.WarmingUp(linked = true),
            localTransportStatus(TorHealth.Ready, TorPublishState.PUBLISHING, linked = true),
        )
        assertEquals(
            LocalTransportStatus.Degraded,
            localTransportStatus(TorHealth.Ready, TorPublishState.DEGRADED, linked = true),
        )
        assertEquals(
            LocalTransportStatus.Reconnecting,
            localTransportStatus(TorHealth.NetworkDown, TorPublishState.PUBLISHING, linked = true),
        )
    }

    @Test
    fun bootstrapProblem_becomesTransportProblem() {
        assertEquals(
            LocalTransportStatus.Connecting(
                progress = 5,
                problem = TransportProblem(
                    kind = TransportProblemKind.RELAYS_UNREACHABLE,
                    detail = "NOROUTE to 95.216.23.120:9001 (No route to host), 3 times",
                ),
            ),
            localTransportStatus(TorHealth.Bootstrapping(5, noRoute), TorPublishState.PUBLISHING),
        )
    }

    @Test
    fun unknownReason_isOther_andSparseFieldsAreOmitted() {
        val identity = TorBootstrapProblem(reason = "IDENTITY", warning = null, count = 1, hostAddr = null)
        assertEquals(
            LocalTransportStatus.Connecting(5, TransportProblem(TransportProblemKind.OTHER, "IDENTITY")),
            localTransportStatus(TorHealth.Bootstrapping(5, identity), TorPublishState.PUBLISHING),
        )
    }

    @Test
    fun recovery_showsWhileStuck_withProgressAndProblem() {
        assertEquals(
            LocalTransportStatus.Recovering(
                action = RecoveryAction.RESTARTING,
                progress = 5,
                problem = TransportProblem(
                    kind = TransportProblemKind.RELAYS_UNREACHABLE,
                    detail = "NOROUTE to 95.216.23.120:9001 (No route to host), 3 times",
                ),
            ),
            localTransportStatus(
                TorHealth.Bootstrapping(5, noRoute),
                TorPublishState.PUBLISHING,
                TorRecoveryStep.RESTART_DAEMON,
            ),
        )
        assertEquals(
            LocalTransportStatus.Recovering(RecoveryAction.RECONNECTING, progress = null, problem = null),
            localTransportStatus(TorHealth.Ready, TorPublishState.DEGRADED, TorRecoveryStep.CYCLE_NETWORK),
        )
    }

    @Test
    fun recovery_neverHidesNoNetwork_orAFinishedRecovery() {
        assertEquals(
            LocalTransportStatus.NoNetwork,
            localTransportStatus(TorHealth.NoNetwork, TorPublishState.PUBLISHING, TorRecoveryStep.RESTART_DAEMON),
        )
        assertEquals(
            LocalTransportStatus.Online,
            localTransportStatus(TorHealth.Ready, TorPublishState.PUBLISHED, TorRecoveryStep.RESTART_DAEMON),
        )
    }
}
