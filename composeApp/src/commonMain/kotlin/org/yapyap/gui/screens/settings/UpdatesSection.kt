package org.yapyap.gui.screens.settings

import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.stringResource
import org.yapyap.config.ConfigValue
import org.yapyap.config.Setting
import org.yapyap.config.SettingGroups
import org.yapyap.config.ToggleSetting
import org.yapyap.config.UpdateResult
import org.yapyap.gui.components.OutsideSearch
import org.yapyap.gui.components.PaneGroupTitle
import org.yapyap.gui.components.SettingsRow
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapSwitch
import org.yapyap.gui.screens.shell.UpdateBanner
import org.yapyap.gui.session.ToastKind
import org.yapyap.gui.session.UpdateMethod
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.session.runGuarded
import org.yapyap.gui.state.CheckProgress
import org.yapyap.gui.state.UpdateController
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.settings_updates
import yapyap.composeapp.generated.resources.settings_updates_check
import yapyap.composeapp.generated.resources.settings_updates_check_button
import yapyap.composeapp.generated.resources.settings_updates_check_desc
import yapyap.composeapp.generated.resources.settings_updates_check_failed
import yapyap.composeapp.generated.resources.settings_updates_check_newest
import yapyap.composeapp.generated.resources.settings_updates_checking
import yapyap.composeapp.generated.resources.settings_updates_failed
import yapyap.composeapp.generated.resources.settings_updates_setup
import yapyap.composeapp.generated.resources.settings_updates_setup_button
import yapyap.composeapp.generated.resources.settings_updates_setup_desc
import yapyap.composeapp.generated.resources.settings_version

/** The switch for beta versions; null in a build that a store updates. */
fun betaVersionsSetting(settings: List<Setting>): ToggleSetting? =
    settings.filterIsInstance<ToggleSetting>().firstOrNull { it.group == SettingGroups.UPDATES }

/**
 * The running version, which is all that shows where a store updates the app. A look for a new version now, with the notice of one that is out. Which versions this install gets and, where the app can ask the system's package manager, whether the system updates
 * it. The switch changes the system's repository first, once that is set up: without the password neither changes.
 */
@Composable
fun UpdatesSection(session: YapSession, runtime: OrchestratorRuntime, settings: List<Setting>, updates: UpdateController) {
    val beta = betaVersionsSetting(settings)
    if (beta == null || session.updater.method == UpdateMethod.NONE) {
        VersionRow(runtime)
        return
    }
    val packages = session.updater.packages
    val failed = stringResource(Res.string.settings_updates_failed)
    // Null until the system answered.
    var setUp by remember(packages) { mutableStateOf<Boolean?>(null) }
    var busy by remember { mutableStateOf(false) }
    LaunchedEffect(packages) { setUp = packages?.let { runGuarded { it.isSetUp() }.getOrDefault(false) } }

    // In the session's scope: the password dialog outlives this page, and what it allowed must reach the setting.
    fun change(wanted: Boolean, toSystem: Boolean) {
        busy = true
        session.scope.launch {
            runGuarded {
                val changed = packages == null || !toSystem || packages.setUp(wanted)
                if (changed && wanted != beta.value) {
                    val result = runtime.config.update(beta.id, ConfigValue.Toggle(wanted))
                    if (result is UpdateResult.Failure) session.showToast(result.reason, ToastKind.Error)
                }
                setUp = packages?.isSetUp()
            }.onFailure { session.showToast(failed, ToastKind.Error) }
            busy = false
        }
    }

    PaneGroupTitle(stringResource(Res.string.settings_updates))
    VersionRow(runtime)
    CheckRow(updates)
    SettingsRow(beta.title, beta.description) {
        YapSwitch(
            checked = beta.value,
            onCheckedChange = { change(it, toSystem = setUp == true) },
            enabled = !busy && (packages == null || setUp != null),
            label = beta.title,
        )
    }
    if (setUp == false) SettingsRow(
        stringResource(Res.string.settings_updates_setup),
        stringResource(Res.string.settings_updates_setup_desc),
    ) {
        YapButton(
            stringResource(Res.string.settings_updates_setup_button),
            onClick = { change(beta.value, toSystem = true) },
            enabled = !busy,
            compact = true,
        )
    }
}

@Composable
private fun VersionRow(runtime: OrchestratorRuntime) =
    LabelValueRow(stringResource(Res.string.settings_version), runtime.version, selectable = true)

@Composable
private fun CheckRow(updates: UpdateController) {
    val checking by updates.checking.collectAsState()
    val notice by updates.notice.collectAsState()
    val status = when (checking) {
        // A version that is out says so itself, below.
        CheckProgress.NOT_ASKED, CheckProgress.NEWER_RELEASE -> Res.string.settings_updates_check_desc
        CheckProgress.CHECKING -> Res.string.settings_updates_checking
        CheckProgress.UP_TO_DATE -> if (notice == null) Res.string.settings_updates_check_newest else Res.string.settings_updates_check_desc
        CheckProgress.FAILED -> Res.string.settings_updates_check_failed
    }
    SettingsRow(stringResource(Res.string.settings_updates_check), stringResource(status)) {
        YapButton(
            stringResource(Res.string.settings_updates_check_button),
            onClick = updates::check,
            enabled = checking != CheckProgress.CHECKING,
            compact = true,
        )
    }
    OutsideSearch {
        notice?.let { UpdateBanner(it, updates::install, updates::restart, updates::dismiss) }
    }
}
