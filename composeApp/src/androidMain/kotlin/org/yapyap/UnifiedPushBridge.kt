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

    /** Registers with [distributor], without a VAPID key: an endpoint bound to one would take one provider's wakes only. */
    fun register(distributor: String)

    /** Withdraws the registration; the distributor no longer delivers to its endpoint. */
    fun unregister()
}
