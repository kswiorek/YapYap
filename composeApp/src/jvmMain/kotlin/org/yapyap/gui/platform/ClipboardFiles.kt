package org.yapyap.gui.platform

import androidx.compose.ui.graphics.toAwtImage
import androidx.compose.ui.graphics.toComposeImageBitmap
import org.jetbrains.skia.ColorAlphaType
import org.yapyap.gui.media.MAX_SOURCE_PIXELS
import org.yapyap.gui.session.runGuarded
import java.awt.Image
import java.awt.datatransfer.Clipboard
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.awt.image.BufferedImage
import java.io.File
import java.io.IOException
import java.nio.file.Files
import javax.imageio.ImageIO
import javax.swing.ImageIcon
import org.jetbrains.skia.Image as SkiaImage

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
    return listOf(savePicture(readPicture(clipboard)))
}

/**
 * [copyImageToClipboard] of the picture in [file]. Without transparency it goes without an alpha channel, which Java
 * can't write in some of the formats other programs ask for.
 */
internal fun copyPicture(file: File, clipboard: Clipboard) {
    val picture = SkiaImage.makeFromEncoded(file.readBytes()).use { encoded ->
        if (encoded.width.toLong() * encoded.height > MAX_SOURCE_PIXELS) throw IOException("The picture is too large to copy")
        val pixels = encoded.toComposeImageBitmap().toAwtImage()
        val opaque = encoded.imageInfo.colorInfo.alphaType == ColorAlphaType.OPAQUE
        if (opaque) pixels.drawnAs(BufferedImage.TYPE_INT_RGB) else pixels
    }
    clipboard.setContents(CopiedPicture(picture), null)
}

private class CopiedPicture(private val picture: BufferedImage) : Transferable {
    override fun getTransferDataFlavors(): Array<DataFlavor> = arrayOf(DataFlavor.imageFlavor)

    override fun isDataFlavorSupported(flavor: DataFlavor): Boolean = flavor == DataFlavor.imageFlavor

    override fun getTransferData(flavor: DataFlavor): Any =
        if (isDataFlavorSupported(flavor)) picture else throw UnsupportedFlavorException(flavor)
}

/** AWT's Wayland clipboard gives up on a program that is still encoding a large picture, so that one is asked again. */
private fun readPicture(clipboard: Clipboard): Image = try {
    clipboard.getData(DataFlavor.imageFlavor) as Image
} catch (e: IOException) {
    readSlowWaylandPicture(clipboard) ?: throw e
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
    return loaded.image.drawnAs(BufferedImage.TYPE_INT_ARGB)
}

/** This loaded picture drawn into a new one of [type], a [BufferedImage] type. */
private fun Image.drawnAs(type: Int): BufferedImage =
    BufferedImage(getWidth(null), getHeight(null), type).also { target ->
        val graphics = target.createGraphics()
        graphics.drawImage(this, 0, 0, null)
        graphics.dispose()
    }
