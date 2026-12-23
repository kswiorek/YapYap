package org.yapyap

/** What [BackgroundRunner] asks of Android: the node service, the WorkManager requests and the process itself. */
interface BackgroundPlatform {
    /**
     * Starts [NodeService], or refreshes the running one. False when Android refuses a foreground-service start from
     * the background (`ForegroundServiceStartNotAllowedException`, Android 12+).
     */
    fun startNodeService(): Boolean

    fun stopNodeService()

    /** Schedules the periodic sync runs ([SyncWorker]), each with a network, unless they are scheduled already. */
    fun schedulePeriodicSync()

    fun cancelPeriodicSync()

    /** Asks for a [LingerWorker] run, unless one is queued or running already. */
    fun scheduleLinger()

    fun cancelLinger()

    /** Asks for an expedited [PushWakeWorker] run with a network, in place of one asked for before. */
    fun scheduleWake()

    /**
     * Ends this process so that its next start begins afresh, unless one of its activities is visible; called only
     * while nothing else runs in it.
     */
    fun endProcess()
}
