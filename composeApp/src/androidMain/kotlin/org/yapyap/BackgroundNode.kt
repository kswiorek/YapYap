package org.yapyap

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import org.yapyap.orchestrator.Orchestrator
import org.yapyap.routing.router.NodeActivity

/** The session's node as [BackgroundRunner] runs it off screen: [SessionBackgroundNode] in the app. */
interface BackgroundNode {
    /** The session's node; null until something first asks for one. */
    val orchestrators: StateFlow<Orchestrator?>

    /** What the running node is busy with; nothing while none runs. */
    val activity: Flow<NodeActivity>

    /**
     * A push woke this device: what the run finds is news, whatever would keep it quiet otherwise. False once that run
     * is over.
     */
    fun setWokenByPush(woken: Boolean)

    /**
     * Boots the node unless it is up or on its way; a node still stopping boots again once it has stopped.
     * [wokenByPush] is [setWokenByPush] for the run this begins or finds, and has been said when this returns; without
     * it this waits for nothing.
     */
    suspend fun startIfStopped(wokenByPush: Boolean = false)

    /**
     * Stops the node and keeps the session, if [stopStillWanted] says so when the stop would run, after any boot in
     * progress.
     */
    suspend fun stopNode(stopStillWanted: () -> Boolean)
}
