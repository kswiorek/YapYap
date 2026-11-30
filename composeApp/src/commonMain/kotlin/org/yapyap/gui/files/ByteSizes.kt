package org.yapyap.gui.files

private const val KB = 1024L
private const val MB = KB * 1024
private const val GB = MB * 1024

/** A file size for display: whole KB and MB, and gigabytes with one decimal unless it is zero. */
fun formatBytes(bytes: Long): String = when {
    bytes < KB -> "$bytes B"
    bytes < MB -> "${bytes / KB} KB"
    bytes < GB -> "${bytes / MB} MB"
    else -> {
        val tenths = bytes * 10 / GB
        if (tenths % 10 == 0L) "${tenths / 10} GB" else "${tenths / 10}.${tenths % 10} GB"
    }
}
