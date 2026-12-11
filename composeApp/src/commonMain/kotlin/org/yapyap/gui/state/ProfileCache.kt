package org.yapyap.gui.state

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.staticCompositionLocalOf
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.getAndUpdate
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.runtime.file.FileState
import org.yapyap.orchestrator.runtime.file.FileTransferService
import org.yapyap.orchestrator.runtime.identity.AccountProfile
import org.yapyap.orchestrator.runtime.identity.IdentityService
import org.yapyap.orchestrator.runtime.identity.ProfileImage
import org.yapyap.protocol.AccountId

/** One account's committed [profile] with where each image's bytes are on this device (null while it is not held). */
data class ProfileView(
    val profile: AccountProfile,
    val avatar: FileSource?,
    val background: FileSource?,
)

/**
 * The profiles the shell shows, read once per account and kept current: avatars, member lists and
 * profile panels share it instead of each asking the core. An account is read when a view first
 * [request]s it, again when its profile changes, and again when the file of one of its images
 * changes (the image appears once the file is held).
 */
class ProfileCache(
    private val scope: CoroutineScope,
    private val identity: IdentityService,
    private val files: FileTransferService,
) {
    private val _profiles = MutableStateFlow<Map<AccountId, ProfileView>>(emptyMap())

    /** The profiles read so far; an account that is unknown, or not yet read, has no entry. */
    val profiles: StateFlow<Map<AccountId, ProfileView>> = _profiles.asStateFlow()
    private val requested = MutableStateFlow<Set<AccountId>>(emptySet())

    /** Starts following profile and file changes. */
    fun start() {
        scope.launch {
            identity.profileChanges.collect { id -> if (id in requested.value) load(id) }
        }
        scope.launch {
            files.fileChanges.collect { fileId ->
                _profiles.value.values
                    .filter { view -> view.profile.avatar?.fileId == fileId || view.profile.background?.fileId == fileId }
                    .forEach { load(it.profile.accountId) }
            }
        }
    }

    /** Reads the profile of [id] once; later changes arrive through [start]'s collectors. */
    fun request(id: AccountId) {
        if (id in requested.getAndUpdate { it + id }) return
        scope.launch { load(id) }
    }

    private suspend fun load(id: AccountId) {
        val profile = runGuarded { identity.profile(id) }.getOrNull() ?: return
        val view = ProfileView(profile, sourceOf(profile.avatar), sourceOf(profile.background))
        _profiles.update { it + (id to view) }
    }

    private suspend fun sourceOf(image: ProfileImage?): FileSource? {
        if (image == null) return null
        return (runGuarded { files.fileState(image.fileId) }.getOrNull() as? FileState.Available)?.source
    }
}

/** The shell's profile cache; null where there is no running core (setup), so avatars show initials. */
val LocalProfileImages = staticCompositionLocalOf<ProfileCache?> { null }

/** The cached profile of [accountId], requested on first use; null until it is read, or without a cache. */
@Composable
fun rememberProfileView(accountId: AccountId): ProfileView? {
    val cache = LocalProfileImages.current ?: return null
    LaunchedEffect(cache, accountId) { cache.request(accountId) }
    val all: State<Map<AccountId, ProfileView>> = cache.profiles.collectAsState()
    val view by remember(cache, accountId) { derivedStateOf { all.value[accountId] } }
    return view
}
