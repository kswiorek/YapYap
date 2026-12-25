package org.yapyap.gui.screens.settings

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class BarkAddressTest {

    @Test
    fun parse_theAddressAsBarkCopiesIt_givesServerAndKey() {
        val expected = BarkAddress("api.day.app", "AbC123")
        val copies = listOf(
            "https://api.day.app/AbC123",
            " https://api.day.app/AbC123/\n",
            "https://api.day.app/AbC123/Push body?group=a",
            "api.day.app/AbC123",
        )
        for (copy in copies) assertEquals(expected, BarkAddress.parse(copy), copy)
        assertEquals(BarkAddress("bark.example:8443", "k"), BarkAddress.parse("https://bark.example:8443/k"))
    }

    @Test
    fun parse_anythingElse_isNull() {
        val others = listOf("", "AbC123", "https://api.day.app", "https://api.day.app/", "http://api.day.app/AbC123", "https://me@host/k", "a b/k")
        for (other in others) assertNull(BarkAddress.parse(other), other)
    }

    @Test
    fun endpoint_carriesTheWholeNotificationInItsQuery() {
        val endpoint = BarkAddress("api.day.app", "AbC123").endpoint("YapYap", "Open to see what's new & ż")

        assertEquals(
            "https://api.day.app/AbC123?title=YapYap&body=Open%20to%20see%20what%27s%20new%20%26%20%C5%BC" +
                "&id=yapyap&group=YapYap&isArchive=0&url=yapyap%3A%2F%2Fopen",
            endpoint,
        )
    }

    @Test
    fun toString_leavesOutTheKey() {
        assertFalse("AbC123" in BarkAddress("api.day.app", "AbC123").toString())
        assertFalse("AbC123" in AlertPushForm("https://api.day.app/AbC123").toString())
    }
}
