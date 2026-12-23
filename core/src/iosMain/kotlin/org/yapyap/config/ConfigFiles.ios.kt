package org.yapyap.config

import kotlinx.io.files.Path

/** An app's files are its own on iOS. */
internal actual fun restrictToOwner(file: Path) = Unit
