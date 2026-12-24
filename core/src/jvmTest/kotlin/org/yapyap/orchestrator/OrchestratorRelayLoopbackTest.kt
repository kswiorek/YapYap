package org.yapyap.orchestrator

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemTemporaryDirectory
import org.yapyap.orchestrator.runtime.onboarding.SponsorOutcome
import org.yapyap.routing.router.DirectLinkStatus
import org.yapyap.wiring.LoopbackTransport
import org.yapyap.wiring.OrchestratorFactory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.time.Duration.Companion.seconds
import kotlin.uuid.Uuid

/**
 * A headless relay over loopback Tor (docs/modules/headless/plan.md H4): a client founds the network, the relay sets up as
 * an added device of its account from a key file, the client sponsors the relay's invite, and the relay's onboarding
 * completes without any direct path.
 *
 * Opt-in (`-PintegrationTests=true`): the client boots the real WebRTC backend.
 */
class OrchestratorRelayLoopbackTest {

    @Test
    fun relayNode_sponsoredByItsOwner_completesOnboardingWithoutADirectPath(): Unit = runBlocking {
        val root = Path(SystemTemporaryDirectory, "yapyap-relay-loopback-${Uuid.random().toString().take(8)}")
        val clientDir = Path(root, "client")
        val relayDir = Path(root, "relay")
        for (dir in listOf(clientDir, relayDir)) SystemFileSystem.createDirectories(dir)
        val client = OrchestratorFactory(
            clientDir, NodeMode.FULL_CLIENT, LoopbackTransport.TOR, keyFile = Path(root, "client.keys"),
        ).create()
        val relay = OrchestratorFactory(
            relayDir, NodeMode.HEADLESS_RELAY, LoopbackTransport.TOR, keyFile = Path(root, "relay.keys"),
        ).create()
        try {
            withTimeout(240.seconds) {
                client.start()
                client.state.first { it is OrchestratorState.SetupRequired }
                client.completeSetup(SetupIntent.Genesis("owner"))
                client.state.first { it is OrchestratorState.Running }

                relay.start()
                relay.state.first { it is OrchestratorState.SetupRequired }
                val invite = assertNotNull(relay.completeSetup(SetupIntent.AddDeviceToExistingAccount).inviteBytes)
                relay.state.first { it is OrchestratorState.Running }
                assertEquals(DirectLinkStatus.UNAVAILABLE, relay.directLinkStatus.value)

                assertIs<SponsorOutcome.Sponsored>(client.runtime().onboarding.sponsorNewcomer(invite))
                relay.onboardingState.first { it == OnboardingState.COMPLETE }
                assertEquals(0, relay.relayStatus()?.heldMessages)
                assertEquals(DirectLinkStatus.UNAVAILABLE, relay.directLinkStatus.value)
            }
        } finally {
            runCatching { relay.stop() }
            runCatching { client.stop() }
            runCatching { deleteRecursively(root) }
        }
    }

    private fun deleteRecursively(path: Path) {
        if (SystemFileSystem.metadataOrNull(path)?.isDirectory == true) {
            SystemFileSystem.list(path).forEach { deleteRecursively(it) }
        }
        SystemFileSystem.delete(path, mustExist = false)
    }
}
