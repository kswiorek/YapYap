package org.yapyap.gui.state

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.getString
import org.yapyap.gui.copy.RefusalText
import org.yapyap.gui.media.ProfileImageKind
import org.yapyap.gui.platform.LocalFile
import org.yapyap.gui.session.runGuarded
import org.yapyap.orchestrator.runtime.account.AccountService
import org.yapyap.orchestrator.runtime.account.ProfileImageChange
import org.yapyap.orchestrator.runtime.account.ProfileUpdate
import org.yapyap.orchestrator.runtime.account.ProfileUpdateResult
import org.yapyap.orchestrator.runtime.identity.AccountView
import org.yapyap.orchestrator.runtime.identity.IdentityService
import org.yapyap.orchestrator.runtime.message.PickedFile
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.profile_load_failed
import yapyap.composeapp.generated.resources.profile_save_failed
import yapyap.composeapp.generated.resources.refusal_profile_image_unreadable

/** The profile fields the editor shows as text boxes; every other field the profile has is kept untouched. */
internal const val PRONOUNS_FIELD = "pronouns"
internal const val BIO_FIELD = "bio"
internal const val LINKS_FIELD = "links"

/** What the editor holds before it is saved: the texts and what to do with each image. */
data class ProfileDraft(
    val displayName: String,
    val pronouns: String,
    val bio: String,
    val links: String,
    val avatar: ProfileImageChange,
    val background: ProfileImageChange,
)

/** The editor's state: the [draft] against the [baseline] it started from, and what is in flight or went wrong. */
data class ProfileEditorState(
    val draft: ProfileDraft,
    val baseline: ProfileDraft,
    val loaded: Boolean = false,
    /** A picked image is being prepared, or the update is being saved. */
    val busy: Boolean = false,
    val error: String? = null,
) {
    val canSave: Boolean get() = loaded && !busy && draft != baseline && draft.displayName.isNotBlank()
}

/**
 * The profile editor of the local account. It loads the committed profile, edits a [ProfileDraft]
 * locally and publishes it with one [AccountService.updateProfile] on [save]; nothing is sent while
 * typing. Fields the editor has no box for are carried through unchanged. Prepared images that are replaced, removed
 * or left unsaved when the editor is [dispose]d are handed to [discard].
 */
class ProfileEditorController(
    private val scope: CoroutineScope,
    private val local: AccountView,
    private val identity: IdentityService,
    private val account: AccountService,
    private val pick: suspend () -> LocalFile?,
    private val prepare: suspend (LocalFile, ProfileImageKind) -> PickedFile?,
    private val discard: (PickedFile) -> Unit,
) {
    private val empty = ProfileDraft(local.displayName, "", "", "", ProfileImageChange.Keep, ProfileImageChange.Keep)
    private val _state = MutableStateFlow(ProfileEditorState(empty, empty))
    val state: StateFlow<ProfileEditorState> = _state.asStateFlow()
    private var otherFields: Map<String, String> = emptyMap()
    private var saved = false

    /** Reads the committed profile into the editor. */
    fun load() {
        scope.launch {
            val profile = runGuarded { identity.profile(local.accountId) }.getOrElse {
                _state.update { it.copy(error = getString(Res.string.profile_load_failed)) }
                return@launch
            }
            val fields = profile?.fields.orEmpty()
            otherFields = fields - TEXT_FIELDS
            val draft = ProfileDraft(
                displayName = profile?.displayName ?: local.displayName,
                pronouns = fields[PRONOUNS_FIELD].orEmpty(),
                bio = fields[BIO_FIELD].orEmpty(),
                links = fields[LINKS_FIELD].orEmpty(),
                avatar = ProfileImageChange.Keep,
                background = ProfileImageChange.Keep,
            )
            _state.value = ProfileEditorState(draft, draft, loaded = true)
        }
    }

    fun setDisplayName(value: String) = edit { it.copy(displayName = value) }
    fun setPronouns(value: String) = edit { it.copy(pronouns = value) }
    fun setBio(value: String) = edit { it.copy(bio = value) }
    fun setLinks(value: String) = edit { it.copy(links = value) }

    /** Lets the user pick an image and uses it as the new avatar, cropped to a square. */
    fun chooseAvatar() = choose(ProfileImageKind.Avatar) { draft, change -> draft.copy(avatar = change) }

    /** Lets the user pick an image and uses it as the new background. */
    fun chooseBackground() = choose(ProfileImageKind.Background) { draft, change -> draft.copy(background = change) }

    fun setAvatar(change: ProfileImageChange) = replaceImage { it.copy(avatar = change) }
    fun setBackground(change: ProfileImageChange) = replaceImage { it.copy(background = change) }

    /** Releases the prepared images the draft still holds; call once when the editor closes. A saved draft's images are the core's now. */
    fun dispose() {
        if (saved) return
        val draft = _state.value.draft
        release(draft.avatar)
        release(draft.background)
    }

    /** Publishes the draft once; [onSaved] runs when it was committed, a refusal stays in [ProfileEditorState.error]. */
    fun save(onSaved: () -> Unit) {
        val current = _state.value
        if (!current.canSave) return
        _state.update { it.copy(busy = true, error = null) }
        scope.launch {
            val result = runGuarded { account.updateProfile(buildUpdate(current.draft, otherFields)) }
            val error = when (val outcome = result.getOrNull()) {
                ProfileUpdateResult.Published -> null
                is ProfileUpdateResult.Refused -> RefusalText.profile(outcome.reason)
                null -> getString(Res.string.profile_save_failed)
            }
            _state.update { it.copy(busy = false, error = error) }
            if (error == null) {
                saved = true
                onSaved()
            }
        }
    }

    private fun edit(change: (ProfileDraft) -> ProfileDraft) =
        _state.update { it.copy(draft = change(it.draft), error = null) }

    private fun replaceImage(change: (ProfileDraft) -> ProfileDraft) {
        val before = _state.value.draft
        edit(change)
        releaseReplaced(before)
    }

    /** Discards the prepared images [before] held that the draft no longer does. */
    private fun releaseReplaced(before: ProfileDraft) {
        val after = _state.value.draft
        if (before.avatar != after.avatar) release(before.avatar)
        if (before.background != after.background) release(before.background)
    }

    private fun release(change: ProfileImageChange) {
        if (change is ProfileImageChange.Replace) discard(change.file)
    }

    private fun choose(kind: ProfileImageKind, apply: (ProfileDraft, ProfileImageChange) -> ProfileDraft) {
        if (_state.value.busy) return
        _state.update { it.copy(busy = true, error = null) }
        scope.launch {
            val picked = runGuarded { pick() }.getOrNull()
            val prepared = picked?.let { runGuarded { prepare(it, kind) }.getOrNull() }
            val error =
                if (picked != null && prepared == null) getString(Res.string.refusal_profile_image_unreadable) else null
            val before = _state.value.draft
            _state.update {
                val draft = if (prepared != null) apply(it.draft, ProfileImageChange.Replace(prepared)) else it.draft
                it.copy(draft = draft, busy = false, error = error)
            }
            releaseReplaced(before)
        }
    }
}

private val TEXT_FIELDS = setOf(PRONOUNS_FIELD, BIO_FIELD, LINKS_FIELD)

/** The update for [draft]: the three text boxes (left out when blank, so the field is removed) over the [otherFields] carried through. */
internal fun buildUpdate(draft: ProfileDraft, otherFields: Map<String, String>): ProfileUpdate {
    val texts = mapOf(PRONOUNS_FIELD to draft.pronouns, BIO_FIELD to draft.bio, LINKS_FIELD to draft.links)
        .mapValues { it.value.trim() }
        .filterValues { it.isNotEmpty() }
    return ProfileUpdate(draft.displayName.trim(), otherFields + texts, draft.avatar, draft.background)
}
