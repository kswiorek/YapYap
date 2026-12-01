package org.yapyap.gui.media

import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.ContentScale
import org.yapyap.orchestrator.file.FileSource

/**
 * A GIF that plays on its own, looping, with no controls. [onError] fires when the file cannot be
 * decoded, so the caller can fall back to a file card. Stops when it leaves composition.
 */
@Composable
expect fun AnimatedImage(
    source: FileSource,
    contentDescription: String,
    contentScale: ContentScale,
    onError: () -> Unit,
    modifier: Modifier = Modifier,
)
