package org.yapyap.gui.embeds

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.capabilities.LocalCapabilities
import org.yapyap.gui.prefs.EmbedPrefs
import org.yapyap.gui.prefs.LocalUiPreferences
import org.yapyap.gui.prefs.withDismissed
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.protocol.MessageId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.embed_more

/** The embeds to draw for one message and how many were held back by the per-message cap. */
data class EmbedSelection(val shown: List<EmbedCandidate>, val hiddenCount: Int)

/** The key a dismissed embed is stored under in [EmbedPrefs.dismissed]. */
fun dismissalKey(messageKey: String, linkIndex: Int): String = "$messageKey:$linkIndex"

/**
 * Picks the embeds to load for a message (docs/gui/07-implementation-plan.md §7b): none when
 * previews are off, dismissed ones dropped, then the first [EmbedPrefs.maxPerMessage] unless [expanded].
 */
fun selectEmbeds(
    candidates: List<EmbedCandidate>,
    messageKey: String,
    prefs: EmbedPrefs,
    expanded: Boolean,
): EmbedSelection {
    if (!prefs.previewsEnabled) return EmbedSelection(emptyList(), 0)
    val remaining = candidates.filter { dismissalKey(messageKey, it.linkIndex) !in prefs.dismissed }
    if (expanded) return EmbedSelection(remaining, 0)
    return EmbedSelection(remaining.take(prefs.maxPerMessage), (remaining.size - prefs.maxPerMessage).coerceAtLeast(0))
}

/** The previews of the links in a message's [text], under the text. */
@Composable
fun MessageEmbeds(messageId: MessageId, text: String, modifier: Modifier = Modifier) {
    if (!LocalCapabilities.current.embeds) return
    val preferences = LocalUiPreferences.current
    val prefs by preferences.prefs.collectAsState()
    val candidates = remember(text) { EmbedExtractor.extract(text) }
    val messageKey = remember(messageId) { messageId.value.toHexString() }
    var expanded by remember(messageId) { mutableStateOf(false) }
    val selection = selectEmbeds(candidates, messageKey, prefs.embeds, expanded)
    if (selection.shown.isEmpty()) return
    Column(modifier, verticalArrangement = Arrangement.spacedBy(4.dp)) {
        selection.shown.forEach { candidate ->
            key(candidate.linkIndex) {
                EmbedCard(candidate.url, gifPagesAsGifs = prefs.embeds.gifPagesAsGifs, onDismiss = {
                    preferences.update {
                        it.copy(embeds = it.embeds.withDismissed(dismissalKey(messageKey, candidate.linkIndex)))
                    }
                })
            }
        }
        if (selection.hiddenCount > 0) {
            BasicText(
                stringResource(Res.string.embed_more, selection.hiddenCount),
                style = yapType.bodySmMedium.copy(color = yapColors.textBrand),
                modifier = Modifier.clickable { expanded = true }.padding(vertical = 4.dp),
            )
        }
    }
}
