package org.yapyap.routing.presence

import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.PeerId
import org.yapyap.protocol.ShownStatus
import org.yapyap.protocol.envelopes.SystemPayload
import org.yapyap.routing.push.DESKTOP_DEVICE
import org.yapyap.routing.push.OWN_DESKTOP_DEVICE
import org.yapyap.routing.push.PHONE_ACCOUNT
import org.yapyap.routing.push.PHONE_DEVICE
import org.yapyap.routing.push.PushTestWorld
import org.yapyap.routing.push.RELAY_DEVICE
import org.yapyap.testfixtures.TestStores
import org.yapyap.testfixtures.epochSeconds
import org.yapyap.testfixtures.virtualClock
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds

/** What accounts show each other (docs/modules/shown-status.md §4, §5). */
class ShownStatusServiceTest {
    private val stores = TestStores()

    @AfterTest
    fun close() = stores.close()

    private class Rig(scope: TestScope, stores: TestStores) {
        val world = PushTestWorld(time = scope.virtualClock(epochSeconds(10_000))).also {
            it.identity.relayDevices += RELAY_DEVICE
        }
        private val kernel = world.kernel(stores)
        val service = ShownStatusService(kernel.ctx, kernel.systemSender).also { it.runIn(scope.backgroundScope) }

        val grace = world.config.statusLinkGrace
        val silence = world.config.statusSilenceWait

        suspend fun hear(from: PeerId, status: ShownStatus, at: Long = 100) =
            service.onShownStatus(from, status, epochSeconds(at))

        /** What the phone's account shows; null when it isn't reported, which is offline. */
        suspend fun shown(account: AccountId = PHONE_ACCOUNT): ShownStatus? = service.accountStatuses.first()[account]

        fun sent(): List<Pair<PeerId, SystemPayload>> =
            world.webRtc.sendEnvelopeCalls.map { it.first to SystemPayload.decode(it.second.routingHeader) }
    }

    private fun TestScope.rig() = Rig(this, stores).also { runCurrent() }

    private fun state(status: ShownStatus) = SystemPayload.ShownStatusState(status)

    @Test
    fun show_goesToEveryLinkedDeviceButRelays() = runTest {
        val r = rig()
        listOf(PHONE_DEVICE, OWN_DESKTOP_DEVICE, RELAY_DEVICE).forEach(r.world::openLink)
        runCurrent()
        r.service.show(ShownStatus.ONLINE)
        runCurrent()
        r.service.show(ShownStatus.AWAY)
        runCurrent()

        assertEquals(
            listOf(PHONE_DEVICE, OWN_DESKTOP_DEVICE)
                .associateWith { listOf<SystemPayload>(state(ShownStatus.ONLINE), state(ShownStatus.AWAY)) },
            r.sent().groupBy({ it.first }, { it.second }),
        )
    }

    @Test
    fun linkUp_isToldTheStatusNow_andNothingBeforeThereIsOne() = runTest {
        val r = rig()
        r.world.openLink(DESKTOP_DEVICE)
        runCurrent()
        assertTrue(r.sent().isEmpty())
        r.service.show(ShownStatus.OFFLINE)
        r.world.openLink(PHONE_DEVICE)
        runCurrent()
        assertEquals(setOf(DESKTOP_DEVICE, PHONE_DEVICE), r.sent().map { it.first }.toSet())
        assertEquals(setOf<SystemPayload>(state(ShownStatus.OFFLINE)), r.sent().map { it.second }.toSet())
    }

    @Test
    fun stopTelling_saysNothingMore() = runTest {
        val r = rig()
        r.world.openLink(PHONE_DEVICE)
        runCurrent()
        r.service.stopTelling()
        r.service.show(ShownStatus.ONLINE)
        runCurrent()
        assertTrue(r.sent().isEmpty())
    }

    @Test
    fun account_showsTheBestOfItsDevices() = runTest {
        val r = rig()
        r.world.openLink(PHONE_DEVICE)
        r.world.openLink(DESKTOP_DEVICE)
        r.hear(PHONE_DEVICE, ShownStatus.OFFLINE)
        assertEquals(ShownStatus.OFFLINE, r.shown())
        r.hear(DESKTOP_DEVICE, ShownStatus.AWAY)
        assertEquals(ShownStatus.AWAY, r.shown())
        r.hear(PHONE_DEVICE, ShownStatus.ONLINE)
        assertEquals(ShownStatus.ONLINE, r.shown())
    }

    @Test
    fun phoneInTheBackground_linkedForLong_staysOffline() = runTest {
        val r = rig()
        r.world.openLink(PHONE_DEVICE)
        r.hear(PHONE_DEVICE, ShownStatus.OFFLINE)
        advanceTimeBy(r.silence * 3)
        assertEquals(ShownStatus.OFFLINE, r.shown())
    }

    @Test
    fun silentDevice_countsAsOnlineOnceTheWaitIsOver() = runTest {
        val r = rig()
        r.world.openLink(PHONE_DEVICE)
        advanceTimeBy(r.silence - 1.milliseconds)
        assertEquals(null, r.shown())
        advanceTimeBy(2.milliseconds)
        assertEquals(ShownStatus.ONLINE, r.shown())

        r.hear(PHONE_DEVICE, ShownStatus.AWAY)
        assertEquals(ShownStatus.AWAY, r.shown(), "what it says itself counts from then on")
    }

    @Test
    fun silentDevice_goneBeforeTheWaitIsOver_doesNotCount() = runTest {
        val r = rig()
        r.world.openLink(PHONE_DEVICE)
        runCurrent()
        r.world.closeLink(PHONE_DEVICE)
        advanceTimeBy(r.silence * 2)
        assertEquals(null, r.shown())
    }

    @Test
    fun silentDevice_backSoonAfterItsLogOff_countsAsOnlineAgain() = runTest {
        val r = rig()
        r.world.openLink(PHONE_DEVICE)
        advanceTimeBy(r.silence + 1.milliseconds)
        r.service.onLogOff(PHONE_DEVICE, epochSeconds(100))
        r.world.closeLink(PHONE_DEVICE)
        advanceTimeBy(1.milliseconds)
        assertEquals(ShownStatus.OFFLINE, r.shown())

        r.world.openLink(PHONE_DEVICE)
        advanceTimeBy(r.silence + 1.milliseconds)
        assertEquals(ShownStatus.ONLINE, r.shown())
    }

    @Test
    fun relayAndSilentOwnDevice_areNotReported() = runTest {
        val r = rig()
        r.world.openLink(RELAY_DEVICE)
        r.world.openLink(OWN_DESKTOP_DEVICE)
        advanceTimeBy(r.silence + 1.milliseconds)
        assertEquals(emptyMap(), r.service.accountStatuses.first())
    }

    @Test
    fun ownDevice_isReportedAsItSays() = runTest {
        val r = rig()
        r.world.openLink(OWN_DESKTOP_DEVICE)
        r.hear(OWN_DESKTOP_DEVICE, ShownStatus.AWAY)
        assertEquals(listOf(ShownStatus.AWAY), r.service.accountStatuses.first().values.toList())
    }

    @Test
    fun linkDown_statusHoldsForTheGraceOnly() = runTest {
        val r = rig()
        r.world.openLink(PHONE_DEVICE)
        r.hear(PHONE_DEVICE, ShownStatus.ONLINE)
        runCurrent()
        r.world.closeLink(PHONE_DEVICE)
        advanceTimeBy(r.grace - 1.milliseconds)
        assertEquals(ShownStatus.ONLINE, r.shown())
        advanceTimeBy(2.milliseconds)
        assertEquals(null, r.shown())
    }

    @Test
    fun logOff_endsTheStatusAtOnce_andAnOvertakenOneDoesNotBringItBack() = runTest {
        val r = rig()
        r.world.openLink(PHONE_DEVICE)
        r.hear(PHONE_DEVICE, ShownStatus.ONLINE, at = 100)
        r.service.onLogOff(PHONE_DEVICE, epochSeconds(102))
        assertEquals(ShownStatus.OFFLINE, r.shown())
        r.hear(PHONE_DEVICE, ShownStatus.ONLINE, at = 101)
        assertEquals(ShownStatus.OFFLINE, r.shown())
    }
}
