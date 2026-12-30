package org.yapyap.gui.platform

import org.yapyap.orchestrator.file.FileSource
import java.awt.Color
import java.awt.datatransfer.Clipboard
import java.awt.datatransfer.DataFlavor
import java.awt.datatransfer.StringSelection
import java.awt.datatransfer.Transferable
import java.awt.datatransfer.UnsupportedFlavorException
import java.awt.image.BufferedImage
import java.io.File
import java.nio.file.Files
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** What a paste into the chat takes off a clipboard. */
class ClipboardFilesTest {
    private val clipboard = Clipboard("test")
    private val picture = BufferedImage(3, 2, BufferedImage.TYPE_INT_ARGB).apply { setRGB(1, 1, Color.RED.rgb) }

    private fun copy(vararg content: Pair<DataFlavor, Any>) {
        val data = content.toMap()
        clipboard.setContents(object : Transferable {
            override fun getTransferDataFlavors() = data.keys.toTypedArray()
            override fun isDataFlavorSupported(flavor: DataFlavor) = flavor in data
            override fun getTransferData(flavor: DataFlavor) = data[flavor] ?: throw UnsupportedFlavorException(flavor)
        }, null)
    }

    @Test
    fun picture_becomesACopyOnlyPngWithTheSamePixels() {
        copy(DataFlavor.imageFlavor to picture)

        assertTrue(hasFiles(clipboard))
        val file = readFiles(clipboard).single()
        assertEquals("image.png" to "image/png", file.name to file.mimeType)
        assertTrue(file.copyOnly)
        val saved = ImageIO.read(File((file.source as FileSource.LocalPath).path.toString()))
        assertEquals(listOf(3, 2, Color.RED.rgb), listOf(saved.width, saved.height, saved.getRGB(1, 1)))
    }

    @Test
    fun copiedPicture_pastesWithTheSamePixels() {
        val file = File.createTempFile("yapyap-copied", ".png")
        try {
            ImageIO.write(picture, "png", file)

            copyPicture(file, clipboard)

            val pasted = ImageIO.read(File((readFiles(clipboard).single().source as FileSource.LocalPath).path.toString()))
            assertEquals(listOf(3, 2), listOf(pasted.width, pasted.height))
            assertEquals(listOf(Color.RED.rgb, 0), listOf(pasted.getRGB(1, 1), pasted.getRGB(0, 0)))
        } finally {
            file.delete()
        }
    }

    @Test
    fun copiedPictureWithoutTransparency_hasNoAlphaChannel() {
        val file = File.createTempFile("yapyap-copied", ".jpg")
        try {
            ImageIO.write(BufferedImage(3, 2, BufferedImage.TYPE_INT_RGB), "jpg", file)

            copyPicture(file, clipboard)

            assertFalse((clipboard.getData(DataFlavor.imageFlavor) as BufferedImage).colorModel.hasAlpha())
        } finally {
            file.delete()
        }
    }

    @Test
    fun copiedPhotoStoredSideways_isUpright() {
        val file = File.createTempFile("yapyap-copied", ".jpg")
        try {
            ImageIO.write(BufferedImage(30, 20, BufferedImage.TYPE_INT_RGB), "jpg", file)
            val jpeg = file.readBytes()
            file.writeBytes(jpeg.copyOf(2) + TURN_RIGHT_EXIF + jpeg.drop(2))

            copyPicture(file, clipboard)

            val copied = clipboard.getData(DataFlavor.imageFlavor) as BufferedImage
            assertEquals(20 to 30, copied.width to copied.height)
        } finally {
            file.delete()
        }
    }

    @Test
    fun textWithOrWithoutAPicture_isLeftToTheInput() {
        clipboard.setContents(StringSelection("text"), null)
        assertFalse(hasFiles(clipboard))

        copy(DataFlavor.stringFlavor to "a table", DataFlavor.imageFlavor to picture)
        assertFalse(hasFiles(clipboard))
    }

    @Test
    fun pictureCopiedInABrowser_isTakenDespiteItsHtmlOrAddress() {
        val texts = listOf(
            "<meta charset='utf-8'><img src=\"https://a.example/cat.png\" alt=\"A cat\">",
            "https://a.example/cat.png",
        )
        for (text in texts) {
            copy(DataFlavor.stringFlavor to text, DataFlavor.imageFlavor to picture)
            assertTrue(hasFiles(clipboard), text)
        }
    }

    @Test
    fun copiedFiles_areAttachedFromWhereTheyAre_withoutFolders() {
        val folder = Files.createTempDirectory("yapyap-clipboard").toFile()
        val copied = File(folder, "notes.txt").apply { writeText("notes") }
        try {
            copy(DataFlavor.javaFileListFlavor to listOf(copied, folder), DataFlavor.stringFlavor to copied.path)

            assertTrue(hasFiles(clipboard))
            val file = readFiles(clipboard).single()
            assertEquals(copied.path, (file.source as FileSource.LocalPath).path.toString())
            assertFalse(file.copyOnly)
        } finally {
            folder.deleteRecursively()
        }
    }

    private companion object {
        /** A JPEG's EXIF segment that says only: turn the picture 90 degrees to the right to show it (orientation 6). */
        val TURN_RIGHT_EXIF = byteArrayOf(0xFF.toByte(), 0xE1.toByte(), 0, 34) + "Exif".encodeToByteArray() +
                byteArrayOf(0, 0) + "MM".encodeToByteArray() +
                byteArrayOf(0, 42, 0, 0, 0, 8, 0, 1, 1, 18, 0, 3, 0, 0, 0, 1, 0, 6, 0, 0, 0, 0, 0, 0)
    }
}
