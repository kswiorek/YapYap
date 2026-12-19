package org.yapyap.transport.push

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.yapyap.protocol.envelopes.PushWakeUrgency

/**
 * The Stage 1 wake a push carries (Settled Decision 7): `{"v":"1","u":"m"}` for a message, `"u":"c"` for a call.
 * It tells the woken device only to sync; FCM sends it as the message's `data`, WebPush as the encrypted payload.
 */
internal object PushWakeMarker {
    const val VERSION: String = "1"

    fun data(urgency: PushWakeUrgency): Map<String, String> = mapOf("v" to VERSION, "u" to urgencyCode(urgency))

    fun json(urgency: PushWakeUrgency): JsonObject = JsonObject(data(urgency).mapValues { JsonPrimitive(it.value) })

    private fun urgencyCode(urgency: PushWakeUrgency): String = when (urgency) {
        PushWakeUrgency.MESSAGE -> "m"
        PushWakeUrgency.CALL -> "c"
    }
}
