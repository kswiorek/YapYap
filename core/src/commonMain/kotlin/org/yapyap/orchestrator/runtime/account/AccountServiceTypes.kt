package org.yapyap.orchestrator.runtime.account

import org.yapyap.orchestrator.runtime.message.PickedFile

/**
 * The local account's whole profile as the user wants it after the update: [displayName], the complete
 * free-text [fields] set (a whole replace, so a field left out is removed) and what to do with each image.
 */
public data class ProfileUpdate(
    val displayName: String,
    /** Every free-text field of the profile, keyed by field name; the key `name` is the display name and not allowed here. */
    val fields: Map<String, String>,
    val avatar: ProfileImageChange,
    val background: ProfileImageChange,
)

/** What an update does with one image: a profile image, or a space's picture ([org.yapyap.orchestrator.runtime.space.SpaceService.setSpaceMedia]). */
public sealed interface ProfileImageChange {
    /** Leave the committed image as it is. */
    public data object Keep : ProfileImageChange

    /** Remove the committed image. */
    public data object Remove : ProfileImageChange

    /** Use [file] as the new image. It must be an image file within the network's small-file limit. */
    public data class Replace(val file: PickedFile) : ProfileImageChange
}

/** Why [AccountService.updateProfile] wrote nothing. */
public sealed interface ProfileUpdateRefusal {
    /** The display name is blank or longer than the network allows. */
    public data object InvalidName : ProfileUpdateRefusal

    /** A field key is empty, too long, uses characters outside `a-z 0-9 . _ -`, or is `name`. */
    public data object InvalidFieldKey : ProfileUpdateRefusal

    /** The fields would not all fit the network's text budget, so some would be dropped on commit. */
    public data object FieldsOverBudget : ProfileUpdateRefusal

    /** An image was not imported. */
    public data class Image(val reason: ImageRefusal) : ProfileUpdateRefusal

    /** Onboarding is still running, or the global history is not yet complete enough to append to; try again later. */
    public data object NotReady : ProfileUpdateRefusal
}

/** Why a picture was not imported, for a profile image or a space's picture alike. */
public sealed interface ImageRefusal {
    /** The picture is over the small-file limit; the GUI resizes it first. */
    public data object TooLarge : ImageRefusal

    /** The picture cannot be read, or is not an image file. */
    public data object Unreadable : ImageRefusal

    /** There is not enough space to import the picture. */
    public data object NoSpace : ImageRefusal
}
