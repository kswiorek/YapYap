package org.yapyap.gui.media

import coil3.ComponentRegistry
import coil3.gif.AnimatedImageDecoder

actual fun ComponentRegistry.Builder.addPlatformDecoders() {
    add(AnimatedImageDecoder.Factory())
}
