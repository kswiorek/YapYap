package org.yapyap.transport.tor

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.advanceTimeBy
import org.yapyap.transport.tor.backend.TorBackendConfig
import org.yapyap.transport.tor.backend.refreshUntilWorking
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Duration.Companion.seconds

/** A refresh made before the network carries anything is wasted, so it is repeated until Tor works. */
@OptIn(ExperimentalCoroutinesApi::class)
class NetworkRefreshRetryTest {

    private val config = TorBackendConfig(networkRefreshRetryDelay = 20.seconds, networkRefreshRetries = 3)

    private fun TestScope.refreshSeconds(works: MutableStateFlow<Boolean>): List<Long> {
        val at = mutableListOf<Long>()
        backgroundScope.launch { refreshUntilWorking(works, config) { at += currentTime / 1_000 } }
        return at
    }

    @Test
    fun torWorksInTime_noFurtherRefresh() = runTest {
        val works = MutableStateFlow(false)
        val refreshes = refreshSeconds(works)
        advanceTimeBy(10.seconds)
        works.value = true
        advanceTimeBy(600.seconds)
        assertEquals(emptyList(), refreshes)
    }

    @Test
    fun torDoesNotWork_refreshesWithGrowingWaits_thenLeavesItToTor() = runTest {
        val refreshes = refreshSeconds(MutableStateFlow(false))
        advanceTimeBy(1_000.seconds)
        assertEquals(listOf(20L, 60L, 140L), refreshes)
    }

    @Test
    fun torWorksAfterARefresh_stops() = runTest {
        val works = MutableStateFlow(false)
        val refreshes = refreshSeconds(works)
        advanceTimeBy(21.seconds)
        works.value = true
        runCurrent()
        advanceTimeBy(600.seconds)
        assertEquals(listOf(20L), refreshes)
    }
}
