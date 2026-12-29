package org.yapyap.orchestrator

/**
 * Whether somebody uses this device (docs/greenfield/shown-status.md §2). The app finds it out, differently on each
 * platform, and reports it; what follows from it, each reader in the core decides for itself.
 */
public enum class DeviceUse {
    /** Somebody is at this desktop, whatever window they use, or has the app on a phone's screen. */
    IN_USE,

    /** A desktop nobody is at: no input for a while, or a locked screen. */
    IDLE,

    /** A phone without the app on its screen: a push wake, a sync, or a node that is always on. */
    BACKGROUND,
}
