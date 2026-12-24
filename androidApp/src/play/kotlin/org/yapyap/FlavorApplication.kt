package org.yapyap

/** The play flavor's application: push wakes by FCM, through a network gateway, and by UnifiedPush. */
class FlavorApplication : YapYapApplication() {
    override fun createFcmBridge(): FcmBridge = PlayFcmBridge(this)
}
