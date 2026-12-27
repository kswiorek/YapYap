package org.yapyap.orchestrator

import kotlinx.coroutines.flow.StateFlow
import org.yapyap.orchestrator.file.FileSource
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.routing.router.DirectLinkStatus
import org.yapyap.routing.router.LocalTransportStatus
import org.yapyap.routing.router.RelayStatus


public interface Orchestrator {
    public val state: StateFlow<OrchestratorState>

    /**
     * Newcomer onboarding lifecycle, in every mode (headless relays have no runtime, so this —
     * plus the log — is their whole onboarding UX; the GUI reads the same flow through the
     * runtime service). IDLE when no onboarding ever ran or after cancel/complete.
     */
    public val onboardingState: StateFlow<OnboardingState>

    /**
     * Coarse boot progress, for progress UX while [state] is `Starting`.
     * Updated as `start()`/`completeSetup()` move through [BootPhase]s; the room
     * sweep additionally reports [BootProgress.roomsDone]/[BootProgress.roomsTotal].
     * Ignore unless [state] is `Starting`.
     */
    public val bootProgress: StateFlow<BootProgress>

    /**
     * Local transport status: network reachability, Tor connection progress
     * (with Tor's reason when it struggles) and whether our own onion is
     * dialable yet. Connecting/WarmingUp after every start until Tor is up and
     * our descriptor is proven; Online then. Headless relays watch this like
     * [onboardingState] — it is node-level, not account-level.
     */
    public val transportStatus: StateFlow<LocalTransportStatus>

    /**
     * Whether this device can hold direct connections on its current network. Device-local like
     * [transportStatus]; [DirectLinkStatus.UNKNOWN] until the first check. Also available to
     * headless relays.
     */
    public val directLinkStatus: StateFlow<DirectLinkStatus>

    /** The messages this device relays for others; null unless [state] is `Running`. Also available to headless relays. */
    public suspend fun relayStatus(): RelayStatus?

    /** Boot recovery → start router → start domain loops. */
    public suspend fun start()

    public suspend fun stop()

    public suspend fun completeSetup(intent: SetupIntent): SetupResult

    /**
     * Terminal offline wipe: deletes local persistence (`vault.db*`, keyring
     * entries, `tor/`, `state.toml`, `userSettings.toml`, `services.toml`, `logs/`) and lands in
     * [OrchestratorState.Stopped]. Callable only from
     * [OrchestratorState.ResetRequired], `Stopped`, `Failed` or `SetupRequired`;
     * refuses in `Running`/`Starting`. Call [start] next: it reopens the
     * database, recreates the schema/directories, and re-diagnoses into
     * `SetupRequired` on the fresh empty directory. [keepOwnerFiles] leaves what the user wrote, `userSettings.toml` and
     * `services.toml`: for a reset nobody asked for.
     */
    public suspend fun resetApp(keepOwnerFiles: Boolean = false)

    /**
     * Hands [save] a file with this device's whole log, oldest line first, and returns what it returns; the file is
     * deleted after that. Works in every state after the first [start], a failed one included. The log names people,
     * devices, onion addresses and rooms. Throws when there is no log (a relay's goes to the console, a reset one is gone) or it
     * cannot be copied.
     */
    public suspend fun exportLog(save: suspend (FileSource) -> Boolean): Boolean

    /**
     * Domain APIs. Prefer throwing/checking state over nullable returns
     * so misuse fails fast in tests.
     */
    public fun runtime(): OrchestratorRuntime
}