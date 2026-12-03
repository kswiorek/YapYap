package org.yapyap.media

import kotlinx.coroutines.flow.StateFlow

/**
 * The devices and, with the media work that follows, the local sources and remote streams of calls
 * (docs/av/design.md §8.1, §12.3). Ids cross the layers; native objects stay here and in the GUI's renderers.
 */
public interface Media {
    /** This device's microphones, speakers and cameras; empty until first collected, kept current while collected. */
    public val devices: StateFlow<List<MediaDevice>>
}
