package org.yapyap.orchestrator.metadata

/**
 * The raster image types a profile image may have: the only ones the honest client publishes and the
 * hot-media pull fetches (and so decodes) without user action.
 */
internal val PROFILE_IMAGE_MIME_TYPES: Set<String> = setOf("image/png", "image/jpeg", "image/gif", "image/webp")
