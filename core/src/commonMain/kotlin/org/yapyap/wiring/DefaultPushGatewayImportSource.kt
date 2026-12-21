package org.yapyap.wiring

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.IO
import kotlinx.coroutines.withContext
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.readString
import net.peanuuutz.tomlkt.Toml
import net.peanuuutz.tomlkt.TomlLiteral
import net.peanuuutz.tomlkt.TomlTable
import org.yapyap.orchestrator.push.PushGatewayImport
import org.yapyap.orchestrator.push.PushGatewayImportRead
import org.yapyap.orchestrator.push.PushGatewayImportSource
import org.yapyap.protocol.envelopes.FcmClientConfig

/**
 * The push gateway import file, [importFile] in the data directory (docs/mobile/push-notifications.md, P5):
 *
 * ```toml
 * gateway = "fcm"                  # "fcm", "vapid-only" or "off"
 * # For "fcm": the Firebase project's four public identifiers, and its service-account key file, absolute or
 * # relative to the data directory.
 * projectId = "my-network-push"
 * applicationId = "1:1234567890:android:0123456789abcdef"
 * apiKey = "AIza..."
 * gcmSenderId = "1234567890"
 * serviceAccountFile = "my-network-push-firebase-adminsdk.json"
 * ```
 *
 * [remove] deletes both files. Deleting does not scrub the disk blocks, so the key file is best copied in over a
 * channel and onto a disk the operator trusts.
 */
internal class DefaultPushGatewayImportSource(
    private val importFile: Path,
    private val dataDirectory: Path,
) : PushGatewayImportSource {

    /** The key file the last [read] named, which [remove] deletes with the import file. */
    private var serviceAccountFile: Path? = null

    override suspend fun read(): PushGatewayImportRead = withContext(Dispatchers.IO) {
        if (!SystemFileSystem.exists(importFile)) return@withContext PushGatewayImportRead.None
        val table = try {
            Toml.parseToTomlTable(readText(importFile))
        } catch (_: Exception) {
            // The parser's message may quote the offending line, and Invalid never carries a value from the file.
            return@withContext PushGatewayImportRead.Invalid("not readable as TOML")
        }
        when (text(table, GATEWAY)) {
            "fcm" -> fcmImport(table)
            "vapid-only" -> PushGatewayImportRead.Ready(PushGatewayImport.VapidOnly)
            "off" -> PushGatewayImportRead.Ready(PushGatewayImport.Off)
            else -> PushGatewayImportRead.Invalid("$GATEWAY must be \"fcm\", \"vapid-only\" or \"off\"")
        }
    }

    override suspend fun remove() {
        withContext(Dispatchers.IO) {
            serviceAccountFile?.let { SystemFileSystem.delete(it, mustExist = false) }
            SystemFileSystem.delete(importFile, mustExist = false)
        }
    }

    private fun fcmImport(table: TomlTable): PushGatewayImportRead {
        val values = FCM_KEYS.associateWith { key ->
            text(table, key) ?: return PushGatewayImportRead.Invalid("$key is missing or not a string")
        }
        val named = Path(values.getValue(SERVICE_ACCOUNT_FILE))
        val file = if (named.isAbsolute) named else Path(dataDirectory, named.toString())
        if (!SystemFileSystem.exists(file)) {
            return PushGatewayImportRead.Invalid("$SERVICE_ACCOUNT_FILE names no file")
        }
        val config = try {
            FcmClientConfig(
                projectId = values.getValue(PROJECT_ID),
                applicationId = values.getValue(APPLICATION_ID),
                apiKey = values.getValue(API_KEY),
                gcmSenderId = values.getValue(GCM_SENDER_ID),
            )
        } catch (_: IllegalArgumentException) {
            return PushGatewayImportRead.Invalid("one of the Firebase identifiers is empty or too long")
        }
        serviceAccountFile = file
        return PushGatewayImportRead.Ready(
            PushGatewayImport.Fcm(
                config = config,
                serviceAccountJson = readText(file),
            ),
        )
    }

    private fun text(table: TomlTable, key: String): String? =
        (table[key] as? TomlLiteral)?.takeIf { it.type == TomlLiteral.Type.String }?.content

    private fun readText(file: Path): String = SystemFileSystem.source(file).buffered().use { it.readString() }

    private companion object {
        const val GATEWAY = "gateway"
        const val PROJECT_ID = "projectId"
        const val APPLICATION_ID = "applicationId"
        const val API_KEY = "apiKey"
        const val GCM_SENDER_ID = "gcmSenderId"
        const val SERVICE_ACCOUNT_FILE = "serviceAccountFile"
        val FCM_KEYS = listOf(PROJECT_ID, APPLICATION_ID, API_KEY, GCM_SENDER_ID, SERVICE_ACCOUNT_FILE)
    }
}
