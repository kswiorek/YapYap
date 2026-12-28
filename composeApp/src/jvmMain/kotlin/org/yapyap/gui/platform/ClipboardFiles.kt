package org.yapyap.gui.platform

import org.yapyap.gui.session.runGuarded
import java.awt.Image
import java.awt.datatransfer.Clipboard
import java.awt.datatransfer.DataFlavor
import java.awt.image.BufferedImage
import java.io.File
import java.io.IOException
import java.nio.file.Files
import javax.imageio.ImageIO
import javax.swing.ImageIcon

/** [clipboardHasFiles] of [clipboard]; one that another program holds open just now has none. */
internal fun hasFiles(clipboard: Clipboard): Boolean =
    runGuarded { clipboard.isDataFlavorAvailable(DataFlavor.javaFileListFlavor) || holdsPicture(clipboard) }
        .getOrDefault(false)

/** [readClipboardFiles] of [clipboard]. Folders are left out, as in a drop. */
internal fun readFiles(clipboard: Clipboard): List<LocalFile> {
    if (clipboard.isDataFlavorAvailable(DataFlavor.javaFileListFlavor)) {
        val copied = clipboard.getData(DataFlavor.javaFileListFlavor) as List<*>
        return copied.filterIsInstance<File>().filter { it.isFile }.map { it.toLocalFile() }
    }
    if (!holdsPicture(clipboard)) return emptyList()
    return listOf(savePicture(clipboard.getData(DataFlavor.imageFlavor) as Image))
}

private fun holdsPicture(clipboard: Clipboard): Boolean {
    if (!clipboard.isDataFlavorAvailable(DataFlavor.imageFlavor)) return false
    if (!clipboard.isDataFlavorAvailable(DataFlavor.stringFlavor)) return true
    return onlyNamesAPicture(clipboard.getData(DataFlavor.stringFlavor) as String)
}

/** A browser puts a picture's HTML or its address beside it, and AWT hands out HTML as text when there is no other. */
private fun onlyNamesAPicture(text: String): Boolean =
    ADDRESS.matches(text.trim()) || HTML_TAG.replace(text, "").isBlank()

private val ADDRESS = Regex("""(https?|file)://\S+|data:image/\S+""")
private val HTML_TAG = Regex("<[^<>]*>")

/** Writes [picture] to a directory of its own that only this user can read, for as long as the app runs. */
private fun savePicture(picture: Image): LocalFile {
    val directory = Files.createTempDirectory("yapyap-pasted").toFile()
    // In this order: what was registered last is deleted first.
    directory.deleteOnExit()
    val file = File(directory, "image.png")
    file.deleteOnExit()
    if (!ImageIO.write(picture.toBuffered(), "png", file)) throw IOException("The picture can't be written as PNG")
    return file.toLocalFile().copy(mimeType = "image/png", copyOnly = true)
}

private fun Image.toBuffered(): BufferedImage {
    if (this is BufferedImage) return this
    // An icon waits until the picture is loaded.
    val loaded = ImageIcon(this)
    if (loaded.iconWidth <= 0 || loaded.iconHeight <= 0) throw IOException("The picture can't be read")
    return BufferedImage(loaded.iconWidth, loaded.iconHeight, BufferedImage.TYPE_INT_ARGB).also { target ->
        val graphics = target.createGraphics()
        graphics.drawImage(loaded.image, 0, 0, null)
        graphics.dispose()
    }
}
