package org.yapyap.transport.push

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * What a push carries: a version and nothing else, so its service can't tell a call from a message
 * (docs/modules/mobile/push-notifications.md §2.3). FCM sends it as the message's `data`, WebPush as the encrypted payload.
 */
internal object PushWakeMarker {
    val json: JsonObject = JsonObject(mapOf("v" to JsonPrimitive("1")))
}
