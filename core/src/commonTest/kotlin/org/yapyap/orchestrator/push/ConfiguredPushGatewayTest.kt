package org.yapyap.orchestrator.push

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.crypto.keys.KeySlot
import org.yapyap.orchestrator.OnboardingState
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.protocol.envelopes.DeviceService
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.time.Duration.Companion.hours
import kotlin.time.Duration.Companion.seconds

class ConfiguredPushGatewayTest {

    private val slot = KeySlot.PushGatewayFcmServiceAccount
    private val gateway = DeviceService.PushGateway(FCM_CONFIG)
    private val configured = OrchestratorConfig(
        fcmProjectId = FCM_CONFIG.projectId,
        fcmApplicationId = FCM_CONFIG.applicationId,
        fcmApiKey = FCM_CONFIG.apiKey,
        fcmSenderId = FCM_CONFIG.gcmSenderId,
        fcmServiceAccount = serviceAccount(),
    )

    private val config = MutableStateFlow(OrchestratorConfig())
    private val settingsRead = MutableStateFlow(true)
    private val onboarding = MutableStateFlow(OnboardingState.IDLE)

    private suspend fun TestScope.started(
        with: OrchestratorConfig,
        prepare: suspend (PushSetupWorld) -> Unit = {},
    ): PushSetupWorld {
        val world = PushSetupWorld()
        world.seed()
        prepare(world)
        config.value = with
        start(world)
        return world
    }

    private fun TestScope.start(world: PushSetupWorld) {
        ConfiguredPushGateway(
            config = config,
            settingsRead = settingsRead,
            setup = world.setup,
            gate = PushGatewayGate(onboarding, world.store, world.localIdentity),
        ).start(backgroundScope)
        runCurrent()
    }

    private fun TestScope.passRetryDelay() {
        advanceTimeBy(config.value.pushGatewaySetupRetryDelay + 1.seconds)
        runCurrent()
    }

    @Test
    fun start_completeSettings_storesTheKeyAndPublishesTheGateway() = runTest {
        val world = started(configured)

        assertEquals(gateway, world.committedGateway())
        assertContentEquals(serviceAccount().encodeToByteArray(), world.key(slot))
    }

    @Test
    fun start_gatewayAlreadyPublished_appendsNothing() = runTest {
        val world = started(configured, prepare = { it.setup.configureFcm(FCM_CONFIG, serviceAccount()) })
        passRetryDelay()

        assertEquals(1, world.projector.publishedServices.size)
    }

    @Test
    fun start_nothingSet_publishesNothing() = runTest {
        val world = started(OrchestratorConfig())

        assertEquals(emptyList(), world.projector.publishedServices)
        assertEquals(0, world.gateway.reloads)
    }

    @Test
    fun start_settingsEmptiedWhileOff_withdrawsTheGatewayAndItsKey() = runTest {
        val world = started(OrchestratorConfig(), prepare = { it.setup.configureFcm(FCM_CONFIG, serviceAccount()) })

        assertNull(world.committedGateway())
        assertNull(world.key(slot))
    }

    @Test
    fun change_toIncompleteSettings_leavesTheGatewayAsItWas() = runTest {
        val world = started(configured)

        config.value = configured.copy(fcmServiceAccount = "")
        runCurrent()

        assertEquals(gateway, world.committedGateway())
        assertContentEquals(serviceAccount().encodeToByteArray(), world.key(slot))
    }

    @Test
    fun change_toAnotherKey_replacesItWithoutAChainEvent() = runTest {
        val world = started(configured)

        config.value = configured.copy(fcmServiceAccount = serviceAccount(key = "key-2"))
        runCurrent()

        assertContentEquals(serviceAccount(key = "key-2").encodeToByteArray(), world.key(slot))
        assertEquals(1, world.projector.publishedServices.size)
    }

    @Test
    fun start_googleDoesNotAnswer_isTriedAgainUntilItDoes() = runTest {
        val world = started(configured, prepare = { it.keys.access = { FcmAccess.UNKNOWN } })
        assertNull(world.committedGateway())

        world.keys.access = { FcmAccess.GRANTED }
        passRetryDelay()

        assertEquals(gateway, world.committedGateway())
    }

    @Test
    fun start_googleDeniesTheKey_isTriedAgainLessAndLessOften() = runTest {
        var asked = 0
        val world = started(configured, prepare = { it.keys.access = { asked++; FcmAccess.DENIED } })
        passRetryDelay()
        assertEquals(2, asked)
        passRetryDelay()
        assertEquals(2, asked)
        passRetryDelay()
        assertEquals(3, asked)
        assertNull(world.committedGateway())
    }

    @Test
    fun start_notAKeyFile_isNotTriedAgain() = runTest {
        var asked = 0
        val world = started(configured.copy(fcmServiceAccount = "{}"), prepare = { it.keys.access = { asked++; FcmAccess.GRANTED } })
        advanceTimeBy(2.hours)

        assertEquals(0, asked)
        assertNull(world.committedGateway())
    }

    @Test
    fun start_publishRefused_isTriedAgain() = runTest {
        val world = started(configured, prepare = { it.projector.refusal = PushSetupWorld.frontierUnavailable() })
        assertNull(world.key(slot))

        world.projector.refusal = null
        passRetryDelay()

        assertEquals(gateway, world.committedGateway())
        assertContentEquals(serviceAccount().encodeToByteArray(), world.key(slot))
    }

    @Test
    fun start_keyringUnavailable_isTriedAgain() = runTest {
        val world = started(configured, prepare = { it.keyStore.unavailable = true })
        assertNull(world.committedGateway())

        world.keyStore.unavailable = false
        passRetryDelay()

        assertEquals(gateway, world.committedGateway())
    }

    @Test
    fun start_unreadableSettings_leavesTheGatewayUntilTheyAreRead() = runTest {
        settingsRead.value = false
        val world = started(OrchestratorConfig(), prepare = { it.setup.configureFcm(FCM_CONFIG, serviceAccount()) })
        passRetryDelay()
        assertEquals(gateway, world.committedGateway())

        settingsRead.value = true
        runCurrent()

        assertNull(world.committedGateway())
    }

    @Test
    fun change_whileTheFirstSetupPublishes_endsWithTheNewSettings() = runTest {
        val world = PushSetupWorld()
        world.seed()
        config.value = configured
        val publishing = CompletableDeferred<Unit>()
        world.projector.beforePublish = { publishing.await() }
        start(world)

        config.value = configured.copy(fcmServiceAccount = serviceAccount(key = "key-2"))
        runCurrent()
        // The first setup is not cut short: its key and its entry both land before the next one starts.
        assertContentEquals(serviceAccount().encodeToByteArray(), world.key(slot))
        publishing.complete(Unit)
        runCurrent()

        assertEquals(gateway, world.committedGateway())
        assertContentEquals(serviceAccount(key = "key-2").encodeToByteArray(), world.key(slot))
        assertEquals(2, world.gateway.reloads)
    }

    @Test
    fun start_duringOnboarding_waitsForItsEnd() = runTest {
        onboarding.value = OnboardingState.AWAITING_INTRO
        val world = started(configured)
        assertNull(world.committedGateway())

        onboarding.value = OnboardingState.IDLE
        passRetryDelay()

        assertEquals(gateway, world.committedGateway())
    }

    @Test
    fun toString_ofTheSettings_leavesOutTheKey() {
        assertFalse("private_key" in configured.pushGateway.toString())
    }
}
