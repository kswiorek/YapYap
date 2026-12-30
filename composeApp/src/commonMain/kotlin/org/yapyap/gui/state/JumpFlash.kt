package org.yapyap.gui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.yapyap.protocol.MessageId
import kotlin.time.Duration.Companion.seconds

/** How long what a jump landed on stays highlighted. */
internal val FLASH_DURATION = 3.seconds

/** Marks the message a jump landed on for a few seconds: [onChange] gets its id, then null; a newer mark replaces an older one. */
internal class JumpFlash(private val scope: CoroutineScope, private val onChange: (MessageId?) -> Unit) {
    private var job: Job? = null

    fun show(id: MessageId) {
        job?.cancel()
        onChange(id)
        job = scope.launch {
            delay(FLASH_DURATION)
            onChange(null)
        }
    }
}
