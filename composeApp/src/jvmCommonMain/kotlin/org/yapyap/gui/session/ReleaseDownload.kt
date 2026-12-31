package org.yapyap.gui.session

import org.yapyap.config.ReleaseAsset
import java.io.IOException
import java.io.OutputStream
import java.net.HttpURLConnection
import java.net.URI
import java.security.MessageDigest

private const val DOWNLOAD_TIMEOUT_MILLIS = 30_000

/**
 * Writes [asset] to [output], with whole percents to [onProgress]. Throws when the download fails or its digest is not the
 * release's; what was written until then is worthless.
 */
fun downloadRelease(asset: ReleaseAsset, output: OutputStream, onProgress: (Int) -> Unit) {
    val digest = MessageDigest.getInstance("SHA-256")
    val connection = URI(asset.url).toURL().openConnection()
    connection.connectTimeout = DOWNLOAD_TIMEOUT_MILLIS
    connection.readTimeout = DOWNLOAD_TIMEOUT_MILLIS
    if (connection is HttpURLConnection && connection.responseCode != HttpURLConnection.HTTP_OK) {
        throw IOException("HTTP ${connection.responseCode}")
    }
    val size = connection.contentLengthLong
    connection.getInputStream().use { input ->
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val read = input.read(buffer)
            if (read < 0) break
            output.write(buffer, 0, read)
            digest.update(buffer, 0, read)
            total += read
            if (size > 0) onProgress((total * 100 / size).toInt())
        }
    }
    if (digest.digest().toHexString() != asset.sha256) throw IOException("The download is not the file the release names")
}
