package org.yapyap.gui.screens.settings

import android.annotation.SuppressLint
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.jetbrains.compose.resources.getString
import org.jetbrains.compose.resources.stringResource
import org.yapyap.AndroidPushStatus
import org.yapyap.PushUnavailable
import org.yapyap.UnifiedPushFailure
import org.yapyap.YapYapApplication
import org.yapyap.gui.components.PersonRow
import org.yapyap.gui.components.SettingsRow
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapChipChoice
import org.yapyap.gui.components.YapRadioRow
import org.yapyap.gui.copy.RefusalText
import org.yapyap.gui.identity.DeviceNames
import org.yapyap.gui.prefs.PushPrefs
import org.yapyap.gui.prefs.PushProviderChoice
import org.yapyap.gui.session.ToastKind
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.session.runGuarded
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import org.yapyap.orchestrator.runtime.push.LocalPushTargetView
import org.yapyap.orchestrator.runtime.push.PushGatewayView
import org.yapyap.protocol.PeerId
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.push_wake_app_at
import yapyap.composeapp.generated.resources.push_wake_automatic
import yapyap.composeapp.generated.resources.push_wake_battery
import yapyap.composeapp.generated.resources.push_wake_battery_allow
import yapyap.composeapp.generated.resources.push_wake_battery_desc
import yapyap.composeapp.generated.resources.push_wake_battery_failed
import yapyap.composeapp.generated.resources.push_wake_distributor
import yapyap.composeapp.generated.resources.push_wake_distributor_auto_desc
import yapyap.composeapp.generated.resources.push_wake_distributor_desc
import yapyap.composeapp.generated.resources.push_wake_distributor_none
import yapyap.composeapp.generated.resources.push_wake_failed
import yapyap.composeapp.generated.resources.push_wake_fcm
import yapyap.composeapp.generated.resources.push_wake_gateway
import yapyap.composeapp.generated.resources.push_wake_gateway_auto_desc
import yapyap.composeapp.generated.resources.push_wake_gateway_desc_fcm
import yapyap.composeapp.generated.resources.push_wake_gateway_desc_unified
import yapyap.composeapp.generated.resources.push_wake_gateway_none
import yapyap.composeapp.generated.resources.push_wake_gateway_offers_both
import yapyap.composeapp.generated.resources.push_wake_gateway_offers_fcm
import yapyap.composeapp.generated.resources.push_wake_gateway_offers_vapid
import yapyap.composeapp.generated.resources.push_wake_gateway_subtitle
import yapyap.composeapp.generated.resources.push_wake_in_use
import yapyap.composeapp.generated.resources.push_wake_in_use_subtitle
import yapyap.composeapp.generated.resources.push_wake_method
import yapyap.composeapp.generated.resources.push_wake_method_auto
import yapyap.composeapp.generated.resources.push_wake_method_desc
import yapyap.composeapp.generated.resources.push_wake_method_fcm
import yapyap.composeapp.generated.resources.push_wake_method_off
import yapyap.composeapp.generated.resources.push_wake_method_unified
import yapyap.composeapp.generated.resources.push_wake_no_distributor_installed
import yapyap.composeapp.generated.resources.push_wake_no_fcm_gateway
import yapyap.composeapp.generated.resources.push_wake_no_play_services
import yapyap.composeapp.generated.resources.push_wake_not_running
import yapyap.composeapp.generated.resources.push_wake_off
import yapyap.composeapp.generated.resources.push_wake_pick_distributor
import yapyap.composeapp.generated.resources.push_wake_publish_refused
import yapyap.composeapp.generated.resources.push_wake_refused_action
import yapyap.composeapp.generated.resources.push_wake_refused_internal
import yapyap.composeapp.generated.resources.push_wake_refused_network
import yapyap.composeapp.generated.resources.push_wake_refused_vapid
import yapyap.composeapp.generated.resources.push_wake_restart
import yapyap.composeapp.generated.resources.push_wake_status
import yapyap.composeapp.generated.resources.push_wake_unified
import yapyap.composeapp.generated.resources.push_wake_unified_gateway
import yapyap.composeapp.generated.resources.push_wake_waiting

/**
 * The push rows on Android: where the wakes stand, the method (play build only), the gateway and the UnifiedPush app,
 * and the battery exemption a UnifiedPush wake starts best with. Picks go to [org.yapyap.gui.prefs.PushPrefs], which
 * the [org.yapyap.AndroidPushManager] follows. The distributors and the exemption are read again whenever the app
 * comes back to the screen, since the user may have installed one or granted the other meanwhile.
 */
@Composable
actual fun PushWakeRows(session: YapSession, runtime: OrchestratorRuntime) {
    val context = LocalContext.current
    val manager = (context.applicationContext as YapYapApplication).push
    val prefs by session.prefsController.prefs.collectAsState()
    val status by manager.status.collectAsState()
    val gateways by runtime.push.gateways.collectAsState()
    val target by runtime.push.localTarget.collectAsState()
    val focused by session.windowFocused.collectAsState()
    var installed by remember { mutableStateOf(emptyList<UnifiedPushApp>()) }
    var exempt by remember { mutableStateOf(true) }
    LaunchedEffect(focused) {
        if (!focused) return@LaunchedEffect
        installed = withContext(Dispatchers.IO) {
            manager.distributors().map { UnifiedPushApp(it, appLabel(context, it)) }
        }
        exempt = batteryExempt(context)
        manager.recheck()
    }
    val settings = PushWakeSettings.of(prefs.push, status, gateways, installed, manager.hasFcm, exempt)
    val colors = yapColors
    fun updatePush(change: (PushPrefs) -> PushPrefs) {
        session.prefsController.update { it.copy(push = change(it.push)) }
    }

    val endpointHost = (target as? LocalPushTargetView.UnifiedPush)?.endpointHost
    SettingsRow(
        stringResource(Res.string.push_wake_status),
        statusText(settings.status, gateways, installed, endpointHost),
    ) {}
    if (settings.methods.isNotEmpty()) {
        SettingsRow(stringResource(Res.string.push_wake_method), stringResource(Res.string.push_wake_method_desc)) {
            YapChipChoice(
                options = settings.methods.map { methodLabel(it) to it },
                selected = settings.method,
                onSelect = { method -> updatePush { it.copy(provider = method) } },
            )
        }
    }
    settings.gateways?.let { choices ->
        val unifiedPush = settings.distributors != null
        SectionHeading(
            stringResource(Res.string.push_wake_gateway),
            stringResource(
                if (unifiedPush) Res.string.push_wake_gateway_desc_unified else Res.string.push_wake_gateway_desc_fcm,
            ),
        )
        if (choices.isEmpty()) {
            BasicText(
                stringResource(Res.string.push_wake_gateway_none),
                style = yapType.bodySm.copy(color = colors.textMuted),
                modifier = Modifier.padding(vertical = 8.dp),
            )
        } else {
            Column {
                YapRadioRow(settings.automaticGateway, { updatePush { it.copy(preferredGatewayId = null) } }) {
                    ChoiceText(
                        stringResource(Res.string.push_wake_automatic),
                        stringResource(Res.string.push_wake_gateway_auto_desc),
                        Modifier.weight(1f),
                    )
                }
                choices.forEach { choice ->
                    val gateway = choice.gateway
                    YapRadioRow(choice.picked, { updatePush { it.copy(preferredGatewayId = gateway.deviceId.id) } }) {
                        val subtitle = stringResource(
                            Res.string.push_wake_gateway_subtitle,
                            DeviceNames.from(gateway.deviceId),
                            gatewayOffers(gateway),
                        )
                        PersonRow(
                            gateway.ownerAccountId,
                            gateway.ownerDisplayName,
                            Modifier.weight(1f),
                            avatarSize = 32.dp,
                            nameStyle = yapType.bodySmMedium,
                            subtitle = if (choice.inUse) {
                                stringResource(Res.string.push_wake_in_use_subtitle, subtitle)
                            } else {
                                subtitle
                            },
                        )
                    }
                }
            }
        }
    }
    settings.distributors?.let { choices ->
        SectionHeading(
            stringResource(Res.string.push_wake_distributor),
            stringResource(Res.string.push_wake_distributor_desc),
        )
        if (choices.isEmpty()) {
            BasicText(
                stringResource(Res.string.push_wake_distributor_none),
                style = yapType.bodySm.copy(color = colors.textMuted),
                modifier = Modifier.padding(vertical = 8.dp),
            )
        } else {
            Column {
                YapRadioRow(settings.automaticDistributor, { updatePush { it.copy(unifiedPushDistributor = null) } }) {
                    ChoiceText(
                        stringResource(Res.string.push_wake_automatic),
                        stringResource(Res.string.push_wake_distributor_auto_desc),
                        Modifier.weight(1f),
                    )
                }
                choices.forEach { choice ->
                    val app = choice.app
                    YapRadioRow(
                        choice.picked,
                        {
                            manager.onDistributorPicked(app.packageName)
                            updatePush { it.copy(unifiedPushDistributor = app.packageName) }
                        },
                    ) {
                        ChoiceText(
                            app.label,
                            if (choice.inUse) stringResource(Res.string.push_wake_in_use) else app.packageName,
                            Modifier.weight(1f),
                        )
                    }
                }
            }
        }
    }
    if (settings.batteryAdvised) {
        SettingsRow(stringResource(Res.string.push_wake_battery), stringResource(Res.string.push_wake_battery_desc)) {
            YapButton(
                stringResource(Res.string.push_wake_battery_allow),
                onClick = { askBatteryExemption(context, session) },
                compact = true,
            )
        }
    }
}

@Composable
private fun SectionHeading(title: String, description: String) {
    Column(Modifier.padding(top = 12.dp, bottom = 4.dp)) {
        BasicText(title, style = yapType.bodySmMedium.copy(color = yapColors.textDefault))
        BasicText(
            description,
            style = yapType.bodyXs.copy(color = yapColors.textMuted),
            modifier = Modifier.padding(top = 2.dp),
        )
    }
}

@Composable
private fun ChoiceText(title: String, subtitle: String, modifier: Modifier = Modifier) {
    Column(modifier.padding(end = 10.dp)) {
        BasicText(title, style = yapType.bodySmMedium.copy(color = yapColors.textDefault))
        BasicText(subtitle, style = yapType.bodyXs.copy(color = yapColors.textMuted))
    }
}

@Composable
private fun methodLabel(method: PushProviderChoice): String = stringResource(
    when (method) {
        PushProviderChoice.AUTO -> Res.string.push_wake_method_auto
        PushProviderChoice.FCM -> Res.string.push_wake_method_fcm
        PushProviderChoice.UNIFIED_PUSH -> Res.string.push_wake_method_unified
        PushProviderChoice.OFF -> Res.string.push_wake_method_off
    },
)

@Composable
private fun gatewayOffers(gateway: PushGatewayView): String = stringResource(
    when {
        gateway.fcm != null && gateway.vapidPublicKey != null -> Res.string.push_wake_gateway_offers_both
        gateway.fcm != null -> Res.string.push_wake_gateway_offers_fcm
        else -> Res.string.push_wake_gateway_offers_vapid
    },
)

@Composable
private fun statusText(
    status: AndroidPushStatus,
    gateways: List<PushGatewayView>,
    installed: List<UnifiedPushApp>,
    endpointHost: String?,
): String {
    fun owner(device: PeerId): String =
        gateways.firstOrNull { it.deviceId == device }?.ownerDisplayName ?: DeviceNames.from(device)

    fun app(distributor: String): String = installed.firstOrNull { it.packageName == distributor }?.label ?: distributor
    return when (status) {
        AndroidPushStatus.NotRunning -> stringResource(Res.string.push_wake_not_running)
        AndroidPushStatus.Off -> stringResource(Res.string.push_wake_off)
        is AndroidPushStatus.Fcm -> stringResource(Res.string.push_wake_fcm, owner(status.gatewayDeviceId))
        is AndroidPushStatus.UnifiedPush -> {
            // The distributor's server, from the published endpoint, once the chain holds it.
            val server = endpointHost?.let { stringResource(Res.string.push_wake_app_at, app(status.distributor), it) }
                ?: app(status.distributor)
            when (val gateway = status.gatewayDeviceId) {
                null -> stringResource(Res.string.push_wake_unified, server)
                else -> stringResource(Res.string.push_wake_unified_gateway, server, owner(gateway))
            }
        }

        is AndroidPushStatus.WaitingForDistributor ->
            stringResource(Res.string.push_wake_waiting, app(status.distributor))

        is AndroidPushStatus.RestartRequired ->
            stringResource(Res.string.push_wake_restart, owner(status.gatewayDeviceId))

        is AndroidPushStatus.Unavailable -> stringResource(
            when (status.reason) {
                PushUnavailable.NO_PLAY_SERVICES -> Res.string.push_wake_no_play_services
                PushUnavailable.NO_FCM_GATEWAY -> Res.string.push_wake_no_fcm_gateway
                PushUnavailable.NO_DISTRIBUTOR -> if (installed.isEmpty()) {
                    Res.string.push_wake_no_distributor_installed
                } else {
                    Res.string.push_wake_pick_distributor
                }
            },
        )

        is AndroidPushStatus.DistributorRefused -> stringResource(
            when (status.failure) {
                UnifiedPushFailure.VAPID_REQUIRED -> Res.string.push_wake_refused_vapid
                UnifiedPushFailure.ACTION_REQUIRED -> Res.string.push_wake_refused_action
                UnifiedPushFailure.NETWORK -> Res.string.push_wake_refused_network
                UnifiedPushFailure.INTERNAL_ERROR -> Res.string.push_wake_refused_internal
            },
            app(status.distributor),
        )

        is AndroidPushStatus.PublishRefused ->
            stringResource(Res.string.push_wake_publish_refused, RefusalText.globalText(status.reason))

        AndroidPushStatus.Failed -> stringResource(Res.string.push_wake_failed)
    }
}

/** The name the launcher shows for [packageName], or the package name when the phone won't say. */
private fun appLabel(context: Context, packageName: String): String {
    val packages = context.packageManager
    return runGuarded {
        val info = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            packages.getApplicationInfo(packageName, PackageManager.ApplicationInfoFlags.of(0))
        } else {
            packages.getApplicationInfo(packageName, 0)
        }
        packages.getApplicationLabel(info).toString()
    }.getOrDefault(packageName)
}

private fun batteryExempt(context: Context): Boolean =
    context.getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(context.packageName)

/**
 * Asks for the exemption from battery optimization, as `MainActivity` does in the always-on mode; the system's list
 * where a phone has no such request. Fine outside Google Play, where this app is not distributed.
 */
@SuppressLint("BatteryLife")
private fun askBatteryExemption(context: Context, session: YapSession) {
    val app = Uri.parse("package:${context.packageName}")
    runGuarded { context.startActivity(Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS, app)) }
        .recoverCatching { context.startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
        .onFailure {
            session.scope.launch { session.showToast(getString(Res.string.push_wake_battery_failed), ToastKind.Error) }
        }
}
