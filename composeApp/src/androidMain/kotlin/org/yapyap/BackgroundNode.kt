package org.yapyap

import kotlinx.coroutines.flow.StateFlow
import org.yapyap.orchestrator.Orchestrator

/** The session's node as [BackgroundRunner] runs it off screen: [SessionBackgroundNode] in the app. */
interface BackgroundNode {
    /** The session's node; null until something first asks for one. */
    val orchestrators: StateFlow<Orchestrator?>

    /** Boots the node unless it is up or on its way; a node still stopping boots again once it has stopped. */
    suspend fun startIfStopped()

    /**
     * Stops the node and keeps the session, if [stopStillWanted] says so when the stop would run, after any boot in
     * progress.
     */
    suspend fun stopNode(stopStillWanted: () -> Boolean)
}
