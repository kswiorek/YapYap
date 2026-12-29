package org.yapyap.gui.platform

import android.content.Context
import android.database.Cursor
import android.database.MatrixCursor
import android.net.Uri
import android.provider.OpenableColumns
import androidx.core.content.FileProvider
import java.io.File

/**
 * Lends a stored file to the app that views it, for as long as that app holds the grant the view intent carries, or to
 * the one that pastes it, while the clipboard holds it ([copyImageToClipboard]). The
 * store names a file by its id, so the URI also carries the file's own name and type, which [query] and [getType]
 * report in place of the stored file's. The app's manifest declares it, under the authority `<package>.files` and
 * over the file store only (`res/xml/file_paths.xml`).
 */
class StoredFileProvider : FileProvider() {
    override fun getType(uri: Uri): String? = uri.getQueryParameter(TYPE) ?: super.getType(uri)

    override fun query(
        uri: Uri,
        projection: Array<out String>?,
        selection: String?,
        selectionArgs: Array<out String>?,
        sortOrder: String?,
    ): Cursor {
        val stored = super.query(uri, projection, selection, selectionArgs, sortOrder)
        val name = uri.getQueryParameter(NAME) ?: return stored
        return stored.use { row ->
            val named = MatrixCursor(row.columnNames, 1)
            if (row.moveToFirst()) {
                named.addRow(
                    row.columnNames.mapIndexed { i, column ->
                        if (column == OpenableColumns.DISPLAY_NAME) name else row.valueAt(i)
                    },
                )
            }
            named
        }
    }

    companion object {
        private const val NAME = "name"
        private const val TYPE = "type"

        /** A URI that opens [file], named [name] and typed [mimeType]. Throws when [file] is outside the store. */
        fun uriFor(context: Context, file: File, name: String, mimeType: String): Uri =
            getUriForFile(context, "${context.packageName}.files", file).buildUpon()
                .appendQueryParameter(NAME, name)
                .appendQueryParameter(TYPE, mimeType)
                .build()
    }
}

private fun Cursor.valueAt(column: Int): Any? = when (getType(column)) {
    Cursor.FIELD_TYPE_INTEGER -> getLong(column)
    Cursor.FIELD_TYPE_STRING -> getString(column)
    else -> null
}
