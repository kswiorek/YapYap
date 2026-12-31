package org.yapyap

import org.yapyap.gui.session.AppUpdater

/** The play flavor's application: push wakes by FCM, through a network gateway, and by UnifiedPush. */
class FlavorApplication : YapYapApplication() {
    override fun createFcmBridge(): FcmBridge = PlayFcmBridge(this)
    override val releaseFlavor = "play"
    override fun createUpdater(): AppUpdater = appUpdater(this)
}
