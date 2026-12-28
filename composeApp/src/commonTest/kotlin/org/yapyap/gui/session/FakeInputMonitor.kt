package org.yapyap.gui.session

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.map
import kotlin.time.Duration

/** A desktop's input: the user has not touched it for [idleFor], and its screen is [locked]. */
class FakeInputMonitor : InputMonitor {
    val idleFor = MutableStateFlow(Duration.ZERO)
    override val locked = MutableStateFlow(false)
    override fun idle(after: Duration): Flow<Boolean> = idleFor.map { it >= after }
}
