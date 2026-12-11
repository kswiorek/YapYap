package org.yapyap.gui.platform

import org.freedesktop.dbus.messages.MethodCall
import org.freedesktop.dbus.types.Variant
import kotlin.test.Test
import kotlin.test.assertTrue

class PortalFileFilterJvmTest {
    @Test
    fun filtersOption_marshalsAsPortalSignature() {
        val filter = PortalFileFilter("Images", listOf("*.png", "*.jpg"))
        val options = mapOf("filters" to Variant(listOf(filter), "a(sa(us))"))

        val call = MethodCall(
            "org.freedesktop.portal.Desktop", "/org/freedesktop/portal/desktop",
            "org.freedesktop.portal.FileChooser", "OpenFile", 0.toByte(), "a{sv}", options,
        )

        val decoded = call.parameters.single().toString()
        assertTrue("Images" in decoded && "*.png" in decoded && "*.jpg" in decoded, decoded)
    }
}
