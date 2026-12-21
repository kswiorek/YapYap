package org.yapyap.transport.push

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.yapyap.protocol.envelopes.PushWakeUrgency

/**
 * The Stage 1 wake a push carries (Settled Decision 7): `{"v":"1","u":"m"}` for a message, `"u":"c"` for a call.
 * It tells the woken device only to sync; FCM sends it as the message's `data`, WebPush as the encrypted payload.
 * The same parse is used by the senders' tests and the Android wake services, so the marker has one definition.
 */
public object PushWakeMarker {
    internal const val VERSION: String = "1"

    internal fun data(urgency: PushWakeUrgency): Map<String, String> =
        mapOf("v" to VERSION, "u" to urgencyCode(urgency))

    internal fun json(urgency: PushWakeUrgency): JsonObject =
        JsonObject(data(urgency).mapValues { JsonPrimitive(it.value) })

    /** The urgency [data] names, or null when it has no known urgency code. */
    public fun urgencyOf(data: Map<String, String>): PushWakeUrgency? = when (data["u"]) {
        MESSAGE_CODE -> PushWakeUrgency.MESSAGE
        CALL_CODE -> PushWakeUrgency.CALL
        else -> null
    }

    /** [urgencyOf] for a WebPush body, the marker as JSON; null when [body] is not one. */
    public fun urgencyOf(body: ByteArray): PushWakeUrgency? {
        val root = runCatching { Json.parseToJsonElement(body.decodeToString()).jsonObject }.getOrNull() ?: return null
        val data = root.mapNotNull { (key, value) ->
            (value as? JsonPrimitive)?.takeIf { it.isString }?.let { key to it.content }
        }.toMap()
        return urgencyOf(data)
    }

    private fun urgencyCode(urgency: PushWakeUrgency): String = when (urgency) {
        PushWakeUrgency.MESSAGE -> MESSAGE_CODE
        PushWakeUrgency.CALL -> CALL_CODE
    }

    private const val MESSAGE_CODE = "m"
    private const val CALL_CODE = "c"
}
