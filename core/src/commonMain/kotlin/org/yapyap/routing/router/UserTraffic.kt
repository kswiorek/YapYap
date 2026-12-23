package org.yapyap.routing.router

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.time.Clock
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant

/** When traffic a user would miss last came or went ([NodeActivity.lastPacketAt]); whoever carries some calls [mark]. */
internal class UserTraffic(private val clock: Clock) {
    private val last = MutableStateFlow<Instant?>(null)
    val lastAt: StateFlow<Instant?> = last.asStateFlow()

    fun mark() {
        val now = clock.now()
        // A transfer marks every frame; a new value a second is enough. A clock set back counts as new.
        last.update { if (it != null && it <= now && now - it < PRECISION) it else now }
    }

    private companion object {
        val PRECISION = 1.seconds
    }
}
