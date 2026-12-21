package org.yapyap

import kotlin.test.Test
import kotlin.test.assertEquals

class PushWakeUrgencyTest {
    @Test
    fun fromMarker_fcmData_callCode_isCall_messageCode_isMessage() {
        assertEquals(PushWakeUrgency.CALL, PushWakeUrgency.fromMarker(mapOf("v" to "1", "u" to "c")))
        assertEquals(PushWakeUrgency.MESSAGE, PushWakeUrgency.fromMarker(mapOf("v" to "1", "u" to "m")))
    }

    @Test
    fun fromMarker_fcmData_withoutOrUnknownCode_isMessage() {
        assertEquals(PushWakeUrgency.MESSAGE, PushWakeUrgency.fromMarker(emptyMap<String, String>()))
        assertEquals(PushWakeUrgency.MESSAGE, PushWakeUrgency.fromMarker(mapOf("v" to "2", "u" to "x")))
    }

    @Test
    fun fromMarker_webPushBody_readsTheJsonMarker() {
        assertEquals(PushWakeUrgency.CALL, PushWakeUrgency.fromMarker("""{"v":"1","u":"c"}""".encodeToByteArray()))
        assertEquals(PushWakeUrgency.MESSAGE, PushWakeUrgency.fromMarker("""{"v":"1","u":"m"}""".encodeToByteArray()))
    }

    @Test
    fun fromMarker_webPushBody_notAMarker_isMessage() {
        assertEquals(PushWakeUrgency.MESSAGE, PushWakeUrgency.fromMarker("not json".encodeToByteArray()))
        assertEquals(PushWakeUrgency.MESSAGE, PushWakeUrgency.fromMarker("""["c"]""".encodeToByteArray()))
        assertEquals(PushWakeUrgency.MESSAGE, PushWakeUrgency.fromMarker("""{"u":1}""".encodeToByteArray()))
        assertEquals(PushWakeUrgency.MESSAGE, PushWakeUrgency.fromMarker(ByteArray(0)))
    }
}
