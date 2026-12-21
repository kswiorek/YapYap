package org.yapyap.transport.push

import org.yapyap.protocol.envelopes.PushWakeUrgency
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PushWakeMarkerTest {
    @Test
    fun dataAndJson_roundTripThroughUrgencyOf() {
        for (urgency in PushWakeUrgency.entries) {
            assertEquals(urgency, PushWakeMarker.urgencyOf(PushWakeMarker.data(urgency)))
            assertEquals(urgency, PushWakeMarker.urgencyOf(PushWakeMarker.json(urgency).toString().encodeToByteArray()))
        }
    }

    @Test
    fun urgencyOf_fcmData_knownCodesAndUnknownShapes() {
        assertEquals(PushWakeUrgency.CALL, PushWakeMarker.urgencyOf(mapOf("v" to "1", "u" to "c")))
        assertEquals(PushWakeUrgency.MESSAGE, PushWakeMarker.urgencyOf(mapOf("v" to "1", "u" to "m")))
        assertNull(PushWakeMarker.urgencyOf(emptyMap()))
        assertNull(PushWakeMarker.urgencyOf(mapOf("v" to "2", "u" to "x")))
        assertNull(PushWakeMarker.urgencyOf(mapOf("v" to "1")))
    }

    @Test
    fun urgencyOf_webPushBody_readsTheJsonMarker() {
        assertEquals(
            PushWakeUrgency.CALL,
            PushWakeMarker.urgencyOf("""{"v":"1","u":"c"}""".encodeToByteArray()),
        )
        assertEquals(
            PushWakeUrgency.MESSAGE,
            PushWakeMarker.urgencyOf("""{"v":"1","u":"m"}""".encodeToByteArray()),
        )
    }

    @Test
    fun urgencyOf_webPushBody_notAMarker_isNull() {
        assertNull(PushWakeMarker.urgencyOf("not json".encodeToByteArray()))
        assertNull(PushWakeMarker.urgencyOf("""["c"]""".encodeToByteArray()))
        assertNull(PushWakeMarker.urgencyOf("""{"u":1}""".encodeToByteArray()))
        assertNull(PushWakeMarker.urgencyOf(ByteArray(0)))
    }
}
