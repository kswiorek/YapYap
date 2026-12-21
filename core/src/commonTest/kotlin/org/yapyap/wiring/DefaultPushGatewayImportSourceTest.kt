package org.yapyap.wiring

import kotlinx.coroutines.test.runTest
import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.files.SystemTemporaryDirectory
import kotlinx.io.writeString
import org.yapyap.orchestrator.push.PushGatewayImport
import org.yapyap.orchestrator.push.PushGatewayImportRead
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue
import kotlin.uuid.Uuid

class DefaultPushGatewayImportSourceTest {

    private val dataDirectory = Path(SystemTemporaryDirectory, "yapyap-push-import-${Uuid.random()}")
    private val importFile = Path(dataDirectory, "push-gateway-import.toml")
    private val keyFile = Path(dataDirectory, "network-push-key.json")
    private val source = DefaultPushGatewayImportSource(importFile, dataDirectory)

    private val keyJson = """{"type":"service_account","project_id":"network-push"}"""

    init {
        SystemFileSystem.createDirectories(dataDirectory)
    }

    @AfterTest
    fun cleanUp() {
        for (name in SystemFileSystem.list(dataDirectory)) SystemFileSystem.delete(name)
        SystemFileSystem.delete(dataDirectory)
    }

    private fun write(file: Path, text: String) {
        SystemFileSystem.sink(file).buffered().use { it.writeString(text) }
    }

    private fun fcmImport(serviceAccountFile: String = "network-push-key.json") = """
        gateway = "fcm"
        projectId = "network-push"
        applicationId = "1:42:android:abc"
        apiKey = "AIza-public"
        gcmSenderId = "42"
        serviceAccountFile = "$serviceAccountFile"
    """.trimIndent()

    @Test
    fun read_noFile_findsNoImport() = runTest {
        assertEquals(PushGatewayImportRead.None, source.read())
    }

    @Test
    fun read_fcmImport_readsTheIdentifiersAndTheKeyFile() = runTest {
        write(importFile, fcmImport())
        write(keyFile, keyJson)

        val import = assertIs<PushGatewayImport.Fcm>(assertIs<PushGatewayImportRead.Ready>(source.read()).import)

        assertEquals("network-push", import.config.projectId)
        assertEquals("1:42:android:abc", import.config.applicationId)
        assertEquals("AIza-public", import.config.apiKey)
        assertEquals("42", import.config.gcmSenderId)
        assertEquals(keyJson, import.serviceAccountJson)
        assertFalse(keyJson in import.toString())
    }

    @Test
    fun read_absoluteKeyFilePath_isUsedAsGiven() = runTest {
        val elsewhere = Path(dataDirectory, "keys")
        SystemFileSystem.createDirectories(elsewhere)
        val absolute = Path(SystemFileSystem.resolve(elsewhere), "key.json")
        write(absolute, keyJson)
        write(importFile, fcmImport(serviceAccountFile = absolute.toString()))

        val read = source.read()
        SystemFileSystem.delete(absolute)

        assertIs<PushGatewayImportRead.Ready>(read)
    }

    @Test
    fun read_vapidOnlyAndOff_needNoOtherSettings() = runTest {
        write(importFile, """gateway = "vapid-only"""")
        assertEquals(PushGatewayImportRead.Ready(PushGatewayImport.VapidOnly), source.read())

        write(importFile, """gateway = "off"""")
        assertEquals(PushGatewayImportRead.Ready(PushGatewayImport.Off), source.read())
    }

    @Test
    fun read_missingIdentifier_isInvalidAndNamesIt() = runTest {
        write(importFile, fcmImport().lines().filterNot { it.startsWith("apiKey") }.joinToString("\n"))
        write(keyFile, keyJson)

        val read = assertIs<PushGatewayImportRead.Invalid>(source.read())

        assertTrue("apiKey" in read.problem)
    }

    @Test
    fun read_unknownGatewayKind_isInvalid() = runTest {
        write(importFile, """gateway = "apns"""")

        assertIs<PushGatewayImportRead.Invalid>(source.read())
    }

    @Test
    fun read_keyFileMissing_isInvalid() = runTest {
        write(importFile, fcmImport())

        val read = assertIs<PushGatewayImportRead.Invalid>(source.read())

        assertTrue("serviceAccountFile" in read.problem)
    }

    @Test
    fun read_notToml_isInvalid() = runTest {
        write(importFile, "gateway = ")

        assertIs<PushGatewayImportRead.Invalid>(source.read())
    }

    @Test
    fun remove_afterAnFcmImport_deletesTheImportAndTheKeyFile() = runTest {
        write(importFile, fcmImport())
        write(keyFile, keyJson)
        source.read()

        source.remove()

        assertFalse(SystemFileSystem.exists(importFile))
        assertFalse(SystemFileSystem.exists(keyFile))
    }
}
