package org.yapyap.protocol.envelopes

import org.yapyap.protocol.FileId
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MetadataEntriesTest {
    private val ref = MediaRef(FileId("c".repeat(64)), "image/png", 1L, null)

    @Test
    fun hasEntryShapeProblems_cleanList_passes() {
        val entries = listOf(MetadataEntry("name", "Ada"), MetadataEntry("bio.long-key_1", "text"))

        assertFalse(entries.hasEntryShapeProblems(allowNullValues = false))
    }

    @Test
    fun hasEntryShapeProblems_duplicateKey_isProblem() {
        val entries = listOf(MetadataEntry("bio", "one"), MetadataEntry("bio", "two"))

        assertTrue(entries.hasEntryShapeProblems(allowNullValues = false))
    }

    @Test
    fun hasEntryShapeProblems_keyOutsideCharset_isProblem() {
        assertTrue(listOf(MetadataEntry("Bio", "x")).hasEntryShapeProblems(allowNullValues = false))
        assertTrue(listOf(MetadataEntry("a b", "x")).hasEntryShapeProblems(allowNullValues = false))
        assertTrue(listOf(MetadataEntry("", "x")).hasEntryShapeProblems(allowNullValues = false))
        assertTrue(listOf(MetadataEntry("k".repeat(65), "x")).hasEntryShapeProblems(allowNullValues = false))
    }

    @Test
    fun hasEntryShapeProblems_blankName_isProblem() {
        assertTrue(listOf(MetadataEntry("name", "")).hasEntryShapeProblems(allowNullValues = false))
        assertTrue(listOf(MetadataEntry("name", "   ")).hasEntryShapeProblems(allowNullValues = false))
    }

    @Test
    fun hasEntryShapeProblems_nameOverCharBound_isProblem() {
        val name = "a".repeat(MetadataBounds.MAX_NAME_CHARS + 1)

        assertTrue(listOf(MetadataEntry("name", name)).hasEntryShapeProblems(allowNullValues = false))
    }

    @Test
    fun hasEntryShapeProblems_maxLengthMultibyteName_passes() {
        // 64 three-byte characters: 192 bytes, inside both bounds.
        val name = "\u20AC".repeat(MetadataBounds.MAX_NAME_CHARS)

        assertFalse(listOf(MetadataEntry("name", name)).hasEntryShapeProblems(allowNullValues = false))
    }

    @Test
    fun hasEntryShapeProblems_nullValueInWholeReplace_isProblem() {
        val entries = listOf(MetadataEntry("bio", null))

        assertTrue(entries.hasEntryShapeProblems(allowNullValues = false))
    }

    @Test
    fun hasEntryShapeProblems_nullValueInDiff_passes() {
        val entries = listOf(MetadataEntry("bio", null))

        assertFalse(entries.hasEntryShapeProblems(allowNullValues = true))
    }

    @Test
    fun hasMediaShapeProblems_cleanList_passes() {
        val media = listOf(MediaEntry("avatar", ref), MediaEntry("bg", ref))

        assertFalse(media.hasMediaShapeProblems(allowNullRefs = false))
    }

    @Test
    fun hasMediaShapeProblems_duplicateOrBadKey_isProblem() {
        assertTrue(listOf(MediaEntry("avatar", ref), MediaEntry("avatar", ref)).hasMediaShapeProblems(false))
        assertTrue(listOf(MediaEntry("Avatar", ref)).hasMediaShapeProblems(false))
    }

    @Test
    fun hasMediaShapeProblems_nullRef_dependsOnDiff() {
        val media = listOf(MediaEntry("avatar", null))

        assertTrue(media.hasMediaShapeProblems(allowNullRefs = false))
        assertFalse(media.hasMediaShapeProblems(allowNullRefs = true))
    }
}
