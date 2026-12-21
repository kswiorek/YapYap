package org.yapyap

/**
 * The UnifiedPush distributors on this device, through the connector library. A distributor answers a registration
 * later, through [YapUnifiedPushService].
 */
interface UnifiedPushBridge {
    /** The installed distributors' package names. */
    fun distributors(): List<String>

    /** The distributor the user set as the system's default, or the only one installed; null when one must be picked. */
    fun defaultDistributor(): String?

    /** Registers with [distributor], under the VAPID key [vapidPublicKey] of the gateway its wakes go through, if any. */
    fun register(distributor: String, vapidPublicKey: String?)

    /** Withdraws the registration; the distributor no longer delivers to its endpoint. */
    fun unregister()
}
