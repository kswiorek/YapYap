package org.yapyap

/** The foss flavor's application: push wakes by UnifiedPush alone, with no Google services in the app. */
class FlavorApplication : YapYapApplication() {
    override fun createFcmBridge(): FcmBridge? = null
}
