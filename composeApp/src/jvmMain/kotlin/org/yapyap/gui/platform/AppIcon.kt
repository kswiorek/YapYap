package org.yapyap.gui.platform

import org.yapyap.gui.session.runGuarded
import java.awt.image.BufferedImage
import javax.imageio.ImageIO

/** The bundled raster brand icon (the vector originals live in `composeApp/icons`), or null if it cannot be loaded. */
fun loadAppIcon(): BufferedImage? = runGuarded {
    Thread.currentThread().contextClassLoader.getResourceAsStream("app-icon.png")?.use(ImageIO::read)
}.getOrNull()
