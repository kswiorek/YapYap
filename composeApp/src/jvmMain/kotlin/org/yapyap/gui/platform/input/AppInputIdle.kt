package org.yapyap.gui.platform.input

import kotlinx.coroutines.channels.awaitClose
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.callbackFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.transformLatest
import java.awt.AWTEvent
import java.awt.Toolkit
import java.awt.event.AWTEventListener
import kotlin.time.Duration

/** Keys, clicks and pointer moves in this app's own windows: all there is where the system tells nothing, or not enough. */
internal object AppInputIdle : IdleSource {
    override suspend fun available(): Boolean = true

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    override fun idle(after: Duration): Flow<Boolean> = callbackFlow {
        val listener = AWTEventListener { trySend(Unit) }
        val toolkit = Toolkit.getDefaultToolkit()
        toolkit.addAWTEventListener(listener, INPUT_EVENTS)
        send(Unit)
        awaitClose { toolkit.removeAWTEventListener(listener) }
    }.conflate().transformLatest {
        emit(false)
        delay(after)
        emit(true)
    }

    private const val INPUT_EVENTS = AWTEvent.KEY_EVENT_MASK or AWTEvent.MOUSE_EVENT_MASK or
            AWTEvent.MOUSE_MOTION_EVENT_MASK or AWTEvent.MOUSE_WHEEL_EVENT_MASK
}
