package org.yapyap.gui.embeds

import org.yapyap.gui.prefs.EmbedPrefs
import kotlin.test.Test
import kotlin.test.assertEquals

class SelectEmbedsTest {

    private val links = (0..3).map { EmbedCandidate("https://example.org/$it", it) }

    @Test
    fun selectEmbeds_previewsOff_showsNothing() {
        val selection = selectEmbeds(links, "m1", EmbedPrefs(previewsEnabled = false), expanded = false)

        assertEquals(EmbedSelection(emptyList(), 0), selection)
    }

    @Test
    fun selectEmbeds_dismissedKey_isNotShown() {
        val prefs = EmbedPrefs(dismissed = listOf(EmbedPrefs.dismissalKey("m1", 1)))

        val selection = selectEmbeds(links, "m1", prefs, expanded = false)

        assertEquals(listOf(0, 2, 3), selection.shown.map { it.linkIndex })
    }

    @Test
    fun selectEmbeds_dismissalOfOtherMessage_doesNotApply() {
        val prefs = EmbedPrefs(dismissed = listOf(EmbedPrefs.dismissalKey("m2", 0)))

        val selection = selectEmbeds(links, "m1", prefs, expanded = false)

        assertEquals(4, selection.shown.size)
    }

    @Test
    fun selectEmbeds_overCap_holdsBackTheRest() {
        val selection = selectEmbeds(links, "m1", EmbedPrefs(maxPerMessage = 3), expanded = false)

        assertEquals(EmbedSelection(links.take(3), 1), selection)
    }

    @Test
    fun selectEmbeds_expanded_showsAll() {
        val selection = selectEmbeds(links, "m1", EmbedPrefs(maxPerMessage = 1), expanded = true)

        assertEquals(EmbedSelection(links, 0), selection)
    }

    @Test
    fun selectEmbeds_dismissedCountsBeforeCap_soLaterLinkTakesItsPlace() {
        val prefs = EmbedPrefs(maxPerMessage = 3, dismissed = listOf(EmbedPrefs.dismissalKey("m1", 0)))

        val selection = selectEmbeds(links, "m1", prefs, expanded = false)

        assertEquals(EmbedSelection(links.drop(1), 0), selection)
    }

    @Test
    fun selectEmbeds_noLinks_showsNothing() {
        assertEquals(EmbedSelection(emptyList(), 0), selectEmbeds(emptyList(), "m1", EmbedPrefs(), expanded = false))
    }
}
