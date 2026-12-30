package org.yapyap.orchestrator.status

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.orchestrator.DeviceUse
import org.yapyap.orchestrator.OrchestratorConfig
import org.yapyap.protocol.ShownStatus
import org.yapyap.protocol.ShownStatus.AWAY
import org.yapyap.protocol.ShownStatus.OFFLINE
import org.yapyap.protocol.ShownStatus.ONLINE
import org.yapyap.testfixtures.NoopPresence
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** What a device says of its user (docs/modules/shown-status.md §2). */
class OwnStatusTest {
    private class RecordingPresence : NoopPresence() {
        val shown = mutableListOf<ShownStatus>()

        override fun show(status: ShownStatus) {
            shown += status
        }
    }

    private val presence = RecordingPresence()
    private val use = MutableStateFlow<DeviceUse?>(null)
    private val chosen = MutableStateFlow<ShownStatus?>(ONLINE)
    private val inCall = MutableStateFlow(false)
    private val config = OrchestratorConfig()
    private val ownStatus = OwnStatus(presence, use, chosen, inCall, MutableStateFlow(config))

    private fun TestScope.start() {
        ownStatus.start(backgroundScope)
        runCurrent()
    }

    @Test
    fun status_byUseChoiceAndCall() = runTest {
        start()
        // The use, whether in a call, and what is said with Online, Away and Offline chosen.
        val table = listOf(
            Triple(DeviceUse.IN_USE, false, listOf(ONLINE, AWAY, OFFLINE)),
            Triple(DeviceUse.IN_USE, true, listOf(ONLINE, AWAY, OFFLINE)),
            Triple(DeviceUse.IDLE, false, listOf(AWAY, AWAY, OFFLINE)),
            Triple(DeviceUse.IDLE, true, listOf(ONLINE, AWAY, OFFLINE)),
            Triple(DeviceUse.LOCKED, false, listOf(AWAY, AWAY, OFFLINE)),
            Triple(DeviceUse.LOCKED, true, listOf(ONLINE, AWAY, OFFLINE)),
            Triple(DeviceUse.BACKGROUND, false, listOf(OFFLINE, OFFLINE, OFFLINE)),
            Triple(DeviceUse.BACKGROUND, true, listOf(ONLINE, AWAY, OFFLINE)),
        )
        for ((used, calling, expected) in table) {
            use.value = used
            inCall.value = calling
            advanceTimeBy(config.statusLeaveDelay + 1.milliseconds)
            val said = listOf(ONLINE, AWAY, OFFLINE).map {
                chosen.value = it
                runCurrent()
                ownStatus.status.value
            }
            assertEquals(expected, said, "$used, in a call: $calling")
        }
    }

    @Test
    fun choiceNotReadYet_saysNothing() = runTest {
        chosen.value = null
        use.value = DeviceUse.IN_USE
        start()
        assertNull(ownStatus.status.value)
        assertTrue(presence.shown.isEmpty())

        chosen.value = OFFLINE
        runCurrent()
        assertEquals(listOf(OFFLINE), presence.shown, "never online before the choice counted")
    }

    @Test
    fun wokenPhone_isOfflineFromTheStart() = runTest {
        use.value = DeviceUse.BACKGROUND
        start()
        assertEquals(listOf(OFFLINE), presence.shown)
    }

    @Test
    fun useNeverReported_isOffline() = runTest {
        start()
        assertEquals(listOf(OFFLINE), presence.shown)
    }

    @Test
    fun phoneLeavingTheScreen_backWithinTheDelay_saysNothingNew() = runTest {
        use.value = DeviceUse.IN_USE
        start()
        use.value = DeviceUse.BACKGROUND
        advanceTimeBy(config.statusLeaveDelay - 1.milliseconds)
        use.value = DeviceUse.IN_USE
        advanceTimeBy(config.statusLeaveDelay * 2)
        assertEquals(listOf(ONLINE), presence.shown)
    }

    @Test
    fun phoneLeavingTheScreen_isOfflineAfterTheDelay() = runTest {
        use.value = DeviceUse.IN_USE
        start()
        use.value = DeviceUse.BACKGROUND
        advanceTimeBy(config.statusLeaveDelay - 1.milliseconds)
        assertEquals(ONLINE, ownStatus.status.value)
        advanceTimeBy(2.milliseconds)
        assertEquals(OFFLINE, ownStatus.status.value)
    }

    @Test
    fun choosingWhileThePhoneIsLeaving_countsAtOnce() = runTest {
        use.value = DeviceUse.IN_USE
        start()
        use.value = DeviceUse.BACKGROUND
        runCurrent()
        chosen.value = OFFLINE
        runCurrent()
        assertEquals(OFFLINE, ownStatus.status.value)
    }
}
