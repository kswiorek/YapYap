package org.yapyap

import org.yapyap.gui.session.AppUpdater
import org.yapyap.gui.session.ReleasePageUpdater

/** This build does not install its own updates (androidApp/build.gradle.kts). */
internal fun appUpdater(@Suppress("UNUSED_PARAMETER") app: YapYapApplication): AppUpdater = ReleasePageUpdater
