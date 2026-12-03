package org.yapyap.media

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.stateIn

/**
 * [Media] over the platform's [MediaNative]. Devices are listed only while someone watches them (a headless
 * relay never touches its audio system).
 */
internal class DefaultMedia(native: MediaNative, scope: CoroutineScope) : Media {
    override val devices: StateFlow<List<MediaDevice>> =
        native.devices().stateIn(scope, SharingStarted.WhileSubscribed(), emptyList())
}
