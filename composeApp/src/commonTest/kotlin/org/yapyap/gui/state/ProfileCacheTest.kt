package org.yapyap.gui.state

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.io.files.Path
import org.yapyap.gui.files.FakeFileTransferService
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.runtime.file.FileState
import org.yapyap.orchestrator.runtime.identity.AccountProfile
import org.yapyap.orchestrator.runtime.identity.ProfileImage
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.FileId

@OptIn(ExperimentalCoroutinesApi::class)
class ProfileCacheTest {
    private val alice = AccountId("alice")
    private val avatarFile = FileId("a".repeat(64))
    private val identity = FakeIdentityService()
    private val files = FakeFileTransferService()
    private val source = FileSource.LocalPath(Path("/tmp/avatar.jpg"))

    private fun profile(name: String, avatar: FileId? = null) = AccountProfile(
        alice, name, emptyMap(), avatar?.let { ProfileImage(it, "image/jpeg", 1L, null) }, null,
    )

    private fun TestScope.cache() = ProfileCache(backgroundScope, identity, files).also {
        it.start()
        runCurrent()
    }

    @Test
    fun request_readsTheProfileOnce() = runTest {
        identity.profiles[alice] = profile("Alice")
        val cache = cache()

        cache.request(alice)
        cache.request(alice)
        runCurrent()

        assertEquals("Alice", cache.profiles.value[alice]?.profile?.displayName)
        assertEquals(1, identity.reads[alice])
    }

    @Test
    fun request_imageNotHeld_hasNoSource() = runTest {
        identity.profiles[alice] = profile("Alice", avatarFile)
        val cache = cache()

        cache.request(alice)
        runCurrent()

        val view = assertNotNull(cache.profiles.value[alice])
        assertEquals("Alice", view.profile.displayName)
        assertNull(view.avatar)
    }

    @Test
    fun profileChange_rereadsARequestedAccount() = runTest {
        identity.profiles[alice] = profile("Alice")
        val cache = cache()
        cache.request(alice)
        runCurrent()

        identity.change(alice, profile("Alicia"))
        runCurrent()

        assertEquals("Alicia", cache.profiles.value[alice]?.profile?.displayName)
    }

    @Test
    fun profileChange_ofAnUnrequestedAccount_isNotRead() = runTest {
        val cache = cache()

        identity.change(alice, profile("Alicia"))
        runCurrent()

        assertTrue(cache.profiles.value.isEmpty())
        assertNull(identity.reads[alice])
    }

    @Test
    fun fileChange_onceTheImageIsHeld_givesTheSource() = runTest {
        identity.profiles[alice] = profile("Alice", avatarFile)
        val cache = cache()
        cache.request(alice)
        runCurrent()

        files.change(avatarFile, FileState.Available(source))
        runCurrent()

        assertEquals(source, cache.profiles.value[alice]?.avatar)
    }
}
