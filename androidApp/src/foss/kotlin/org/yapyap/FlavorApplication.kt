package org.yapyap

import org.yapyap.gui.session.AppUpdater

/** The foss flavor's application: push wakes by UnifiedPush alone, with no Google services in the app. */
class FlavorApplication : YapYapApplication() {
    override fun createFcmBridge(): FcmBridge? = null
    override val releaseFlavor = "foss"
    override fun createUpdater(): AppUpdater = appUpdater(this)
}
