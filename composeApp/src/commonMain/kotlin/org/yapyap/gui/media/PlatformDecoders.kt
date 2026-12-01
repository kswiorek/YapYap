package org.yapyap.gui.media

import coil3.ComponentRegistry

/** Decoders only one platform's Coil has: Android's animated GIF decoder. */
expect fun ComponentRegistry.Builder.addPlatformDecoders()
