package org.yapyap

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Redo
import compose.icons.fontawesomeicons.solid.TrashAlt
import kotlinx.coroutines.delay
import org.jetbrains.compose.resources.stringResource
import org.yapyap.gui.capabilities.LocalCapabilities
import org.yapyap.gui.capabilities.platformCapabilities
import org.yapyap.gui.components.LocalSystemBarColours
import org.yapyap.gui.components.LocalWidthClass
import org.yapyap.gui.components.MeasuredWindow
import org.yapyap.gui.components.SystemBarColours
import org.yapyap.gui.components.ToastHost
import org.yapyap.gui.components.WidthClass
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapLogo
import org.yapyap.gui.components.systemBarStrips
import org.yapyap.gui.components.tapOutsideClearsFocus
import org.yapyap.gui.prefs.UiPreferences
import org.yapyap.gui.screens.reset.FailureScreen
import org.yapyap.gui.screens.reset.ResetScreen
import org.yapyap.gui.screens.setup.RecoveryKeyModal
import org.yapyap.gui.screens.setup.SetupScreen
import org.yapyap.gui.screens.shell.MainShell
import org.yapyap.gui.session.ToastKind
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.theme.YapTheme
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.BootPhase
import org.yapyap.orchestrator.BootProgress
import org.yapyap.orchestrator.Orchestrator
import org.yapyap.orchestrator.OrchestratorState
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.app_name
import yapyap.composeapp.generated.resources.boot_database
import yapyap.composeapp.generated.resources.boot_folding
import yapyap.composeapp.generated.resources.boot_folding_plain
import yapyap.composeapp.generated.resources.boot_ready
import yapyap.composeapp.generated.resources.boot_router
import yapyap.composeapp.generated.resources.boot_tagline
import yapyap.composeapp.generated.resources.boot_transports
import yapyap.composeapp.generated.resources.reset_button
import yapyap.composeapp.generated.resources.splash_starting
import yapyap.composeapp.generated.resources.splash_stopping
import yapyap.composeapp.generated.resources.stopped_restart
import yapyap.composeapp.generated.resources.stopped_title
import yapyap.composeapp.generated.resources.toast_key_copied
import kotlin.time.Duration.Companion.seconds

private val TOAST_HOLD = 4.seconds
private const val MIN_UI_ZOOM = 0.5f
private const val MAX_UI_ZOOM = 2.5f

@Composable
fun App(session: YapSession?) {
    if (session == null) {
        YapTheme { SplashScreen() }
        return
    }
    val prefs by session.prefsController.prefs.collectAsState()
    YapTheme(prefs.appearance) {
        MeasuredWindow {
            CompositionLocalProvider(
                LocalCapabilities provides platformCapabilities(),
            ) {
                WithUiZoom(prefs) {
                    val orchState by session.orchestratorFlow.collectAsState()
                    val orch = orchState
                    if (orch == null) {
                        // Something else may have started it since (Android's node service): start() twice would boot twice.
                        LaunchedEffect(session) { if (session.orchestrator == null) session.start() }
                        SplashScreen(stringResource(Res.string.splash_starting))
                    } else {
                        val run by currentRun(orch)
                        AppRoot(session, orch, run)
                    }
                }
            }
        }
    }
}

/**
 * Universal UI scale (Settings → Appearance → Interface zoom): overriding
 * LocalDensity scales every dp AND sp below this point, so a whole subtree
 * zooms with no per-element plumbing. Raw px (borders drawn in pixels, AWT
 * drag/resize math) intentionally do not scale. The window itself keeps its
 * size — zoomed content scrolls. Shared by App content (all platforms) and the
 * desktop title bar / resize overlay in main.kt (siblings, so no double zoom).
 *
 * Only the density is multiplied: sp already go through density × fontScale, so
 * keeping fontScale unchanged makes text scale by the same factor as dp rather
 * than by its square (150 % text was 225 %, overflowing phone rows).
 */
@Composable
fun WithUiZoom(prefs: UiPreferences, content: @Composable () -> Unit) {
    val base = LocalDensity.current
    val zoom = (prefs.appearance.uiZoom / 100f).coerceIn(MIN_UI_ZOOM, MAX_UI_ZOOM)
    CompositionLocalProvider(
        LocalDensity provides Density(base.density * zoom, base.fontScale),
    ) {
        content()
    }
}

@Composable
private fun AppRoot(session: YapSession, orch: Orchestrator, run: NodeRun) {
    // Global overlay: reset/start failures must be visible in every state,
    // not just Running (MainShell is not composed elsewhere).
    // The app draws edge to edge on Android: the padding keeps it clear of the status and navigation bars, a display
    // cutout and the soft keyboard (none of them on the desktop). The keyboard shrinks the whole app, so the composer,
    // a dialog's field and a sheet sit above it; the manifest's adjustResize hands its inset to Compose.
    val bars = remember { SystemBarColours() }
    BoxWithConstraints(
        Modifier.fillMaxSize()
            .background(yapColors.bgApp)
            .systemBarStrips(bars, WindowInsets.safeDrawing)
            .windowInsetsPadding(WindowInsets.safeDrawing)
            .tapOutsideClearsFocus(),
    ) {
        CompositionLocalProvider(
            LocalWidthClass provides WidthClass.of(maxWidth),
            LocalSystemBarColours provides bars,
        ) {
            when (val state = run.state) {
                OrchestratorState.Created -> SplashScreen()
                OrchestratorState.Starting -> {
                    val progress by orch.bootProgress.collectAsState()
                    BootSplash(progress)
                }

                OrchestratorState.SetupRequired -> SetupScreen(session)
                OrchestratorState.Running -> {
                    val transportStatus by orch.transportStatus.collectAsState()
                    val directLinkStatus by orch.directLinkStatus.collectAsState()
                    run.runtime?.fold(
                        // Everything the shell holds works on one runtime, so another one gets a shell of its own.
                        onSuccess = { key(it) { MainShell(session, it, transportStatus, directLinkStatus) } },
                        onFailure = { FailureScreen(session, it) },
                    )
                }

                is OrchestratorState.ResetRequired -> ResetScreen(session, state.reason, state.details)
                is OrchestratorState.Failed -> FailureScreen(session, state.cause)
                OrchestratorState.Stopping -> SplashScreen(stringResource(Res.string.splash_stopping))
                OrchestratorState.Stopped -> StoppedScreen(session)
            }
            val toast by session.toast.collectAsState()
            // Toasts dismiss themselves after a few seconds; clicking dismisses sooner.
            LaunchedEffect(toast?.atMillis) {
                val shown = toast ?: return@LaunchedEffect
                delay(TOAST_HOLD)
                if (session.toast.value?.atMillis == shown.atMillis) session.clearToast()
            }
            // The recovery key is staged by SetupController and survives the setup → shell
            // navigation. Above content, below toasts.
            val pendingKey by session.pendingRecoveryKey.collectAsState()
            val keyCopiedMsg = stringResource(Res.string.toast_key_copied)
            pendingKey?.let { key ->
                RecoveryKeyModal(
                    recoveryKey = key,
                    onAcknowledge = { session.acknowledgeRecoveryKey() },
                    onCopied = { session.showToast(keyCopiedMsg, ToastKind.Success) },
                )
            }
            ToastHost(
                toast,
                onDismiss = { session.clearToast() },
                modifier = Modifier.align(Alignment.BottomCenter).fillMaxWidth(),
            )
        }
    }
}

/** Centred logo, brand name and an optional status [line]; [content] stacks below it. */
@Composable
fun SplashScreen(line: String? = null, content: @Composable ColumnScope.() -> Unit = {}) {
    val colors = yapColors
    Box(
        Modifier.fillMaxSize().background(colors.bgApp).padding(32.dp),
        contentAlignment = Alignment.Center,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            YapLogo()
            Spacer(Modifier.height(12.dp))
            BasicText(
                stringResource(Res.string.app_name),
                style = yapType.headingXxl.copy(color = colors.textStrong),
            )
            if (line != null) {
                Spacer(Modifier.height(8.dp))
                BasicText(line, style = yapType.bodySm.copy(color = colors.textMuted))
            }
            content()
        }
    }
}

@Composable
private fun BootSplash(progress: BootProgress) {
    val colors = yapColors
    val detail = when (progress.phase) {
        BootPhase.STARTING -> stringResource(Res.string.splash_starting)
        BootPhase.TRANSPORTS -> stringResource(Res.string.boot_transports)
        BootPhase.DATABASE -> stringResource(Res.string.boot_database)
        BootPhase.ROUTER -> stringResource(Res.string.boot_router)
        BootPhase.FOLDS ->
            if (progress.roomsTotal > 0) {
                stringResource(Res.string.boot_folding, progress.roomsDone, progress.roomsTotal)
            } else {
                stringResource(Res.string.boot_folding_plain)
            }

        BootPhase.READY -> stringResource(Res.string.boot_ready)
    }
    SplashScreen(stringResource(Res.string.boot_tagline)) {
        Spacer(Modifier.height(4.dp))
        BasicText(detail, style = yapType.bodySm.copy(color = colors.textMuted))
        if (progress.roomsTotal > 0) {
            Spacer(Modifier.height(12.dp))
            Box(
                Modifier.widthIn(max = 280.dp).fillMaxWidth().height(4.dp)
                    .background(colors.bgSurfaceHigh),
            ) {
                val fraction = progress.roomsDone.toFloat() / progress.roomsTotal.toFloat()
                Box(
                    Modifier.fillMaxHeight().fillMaxWidth(fraction.coerceIn(0f, 1f))
                        .background(colors.brand),
                )
            }
        }
    }
}

@Composable
private fun StoppedScreen(session: YapSession) {
    SplashScreen(stringResource(Res.string.stopped_title)) {
        Spacer(Modifier.height(12.dp))
        YapButton(
            stringResource(Res.string.stopped_restart),
            onClick = { session.start() },
            icon = FontAwesomeIcons.Solid.Redo,
        )
        Spacer(Modifier.height(8.dp))
        YapButton(
            stringResource(Res.string.reset_button),
            onClick = { session.resetAndReboot() },
            variant = YapButtonVariant.Danger,
            icon = FontAwesomeIcons.Solid.TrashAlt,
        )
    }
}
