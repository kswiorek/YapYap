package org.yapyap

import kotlinx.io.buffered
import kotlinx.io.files.Path
import kotlinx.io.files.SystemFileSystem
import kotlinx.io.writeString
import org.unifiedpush.android.connector.FailedReason
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class PushRegistrationFileTest {
    private val dir = Files.createTempDirectory("push-registration").toFile()
    private val file = PushRegistrationFile(Path(dir.absolutePath))

    @AfterTest
    fun cleanUp() {
        dir.deleteRecursively()
    }

    @Test
    fun write_read_roundTripsEveryField() {
        val registration = PushRegistration(
            fcmConfig = PROJECT_A,
            unifiedPush = UnifiedPushRegistration(
                distributor = NTFY,
                endpoint = endpoint("https://ntfy.sh/upA"),
                failure = FailedReason.NETWORK,
            ),
            declinedDistributor = SUNUP,
        )

        file.write(registration)

        assertEquals(registration, PushRegistrationFile(Path(dir.absolutePath)).read())
        assertFalse(dir.resolve("push-registration.json.tmp").exists())
    }

    @Test
    fun read_noFile_isNoRegistration() {
        assertEquals(PushRegistration(), file.read())
    }

    @Test
    fun read_corruptFile_isNoRegistration() {
        SystemFileSystem.sink(Path(dir.absolutePath, "push-registration.json")).buffered().use {
            it.writeString("{not json")
        }

        assertEquals(PushRegistration(), file.read())
    }

    @Test
    fun read_unknownFailure_keepsTheRest() {
        SystemFileSystem.sink(Path(dir.absolutePath, "push-registration.json")).buffered().use {
            it.writeString("""{"unifiedPush":{"distributor":"$NTFY","failure":"FROM_LATER"},"declinedDistributor":"$SUNUP"}""")
        }

        assertEquals(PushRegistration(unifiedPush = UnifiedPushRegistration(NTFY), declinedDistributor = SUNUP), file.read())
    }
}
