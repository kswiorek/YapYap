package org.yapyap.gui.state

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.yapyap.gui.prefs.NotificationPrefs
import org.yapyap.protocol.RoomId
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.time.Duration.Companion.milliseconds
import kotlin.uuid.Uuid

/** What a phone keeps quiet about (docs/modules/mobile/push-notifications.md §3.3, walkthroughs 3, 5 and 6). */
@OptIn(ExperimentalCoroutinesApi::class)
class PhoneQuietTest {
    private val room = RoomId(Uuid.random())
    private val prefs = MutableStateFlow(NotificationPrefs())
    private val activeElsewhere = MutableStateFlow(false)
    private val woken = MutableStateFlow(false)
    private val missing = MutableStateFlow<Set<RoomId>>(emptySet())
    private var held = HeldBack.NOTHING

    private fun TestScope.start() {
        backgroundScope.launch {
            phoneHoldsBack(prefs, activeElsewhere, woken, missing) { testScheduler.currentTime.milliseconds }
                .collect { held = it }
        }
        runCurrent()
    }

    @Test
    fun activeOnAPc_holdsEverythingUntilThePcIsLeft() = runTest {
        activeElsewhere.value = true
        start()
        assertTrue(held.holds(room))
        activeElsewhere.value = false
        runCurrent()
        assertFalse(held.holds(room))
    }

    @Test
    fun activeOnAPc_alertAnyway_holdsNothing() = runTest {
        prefs.value = NotificationPrefs(quietWhileActiveOnPc = false)
        activeElsewhere.value = true
        start()
        assertEquals(HeldBack.NOTHING, held)
    }

    @Test
    fun pushWake_releasesWhatWasHeld() = runTest {
        activeElsewhere.value = true
        missing.value = setOf(room)
        start()
        assertTrue(held.holds(room))
        woken.value = true
        runCurrent()
        assertEquals(HeldBack.NOTHING, held)
    }

    @Test
    fun newestMissing_holdsThatRoomForTheCatchUpWaitOnly() = runTest {
        missing.value = setOf(room)
        start()
        assertTrue(held.holds(room))
        assertFalse(held.holds(RoomId(Uuid.random())))
        advanceTimeBy(prefs.value.readCatchUpWait + 1.milliseconds)
        assertFalse(held.holds(room))
    }
}
