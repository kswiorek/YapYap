package org.yapyap.media

import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class DesktopSourcesTest {

    @Test
    fun isSystemPickerSource_untitledWithThePicker_isThePlaceholder() {
        assertTrue(isSystemPickerSource("", pickerAvailable = true))
        assertTrue(isSystemPickerSource(null, pickerAvailable = true))
    }

    @Test
    fun isSystemPickerSource_titledOrWithoutThePicker_isARealSource() {
        assertFalse(isSystemPickerSource("Screen 1", pickerAvailable = true))
        assertFalse(isSystemPickerSource("", pickerAvailable = false))
    }
}
