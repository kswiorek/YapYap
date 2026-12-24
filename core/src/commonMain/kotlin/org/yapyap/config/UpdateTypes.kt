package org.yapyap.config

/** A release newer than the running build (docs/modules/updates.md §4.1), with this platform's file in it. */
public data class AvailableUpdate(
    val version: String,
    /** The release's page, for the user to read or download from. */
    val releaseUrl: String,
    val asset: ReleaseAsset,
)

/** One downloadable file of a release; [sha256] is its lowercase hex digest. */
public data class ReleaseAsset(val url: String, val sha256: String)
