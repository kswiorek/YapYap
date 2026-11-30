package org.yapyap.gui.screens.settings

import androidx.compose.runtime.Composable
import org.jetbrains.compose.resources.stringResource
import org.yapyap.protocol.AccountRole
import org.yapyap.protocol.DeviceType
import org.yapyap.protocol.IdentityStatus
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.settings_device_android
import yapyap.composeapp.generated.resources.settings_device_apple
import yapyap.composeapp.generated.resources.settings_device_desktop
import yapyap.composeapp.generated.resources.settings_device_headless
import yapyap.composeapp.generated.resources.settings_role_admin
import yapyap.composeapp.generated.resources.settings_role_member
import yapyap.composeapp.generated.resources.settings_role_owner
import yapyap.composeapp.generated.resources.settings_status_active
import yapyap.composeapp.generated.resources.settings_status_banned

@Composable
fun roleLabel(role: AccountRole): String = stringResource(
    when (role) {
        AccountRole.MEMBER -> Res.string.settings_role_member
        AccountRole.ADMIN -> Res.string.settings_role_admin
        AccountRole.OWNER -> Res.string.settings_role_owner
    },
)

@Composable
fun statusLabel(status: IdentityStatus): String = stringResource(
    when (status) {
        IdentityStatus.ACTIVE -> Res.string.settings_status_active
        IdentityStatus.BANNED -> Res.string.settings_status_banned
    },
)

@Composable
fun deviceTypeLabel(type: DeviceType): String = stringResource(
    when (type) {
        DeviceType.APPLE -> Res.string.settings_device_apple
        DeviceType.ANDROID -> Res.string.settings_device_android
        DeviceType.DESKTOP -> Res.string.settings_device_desktop
        DeviceType.HEADLESS -> Res.string.settings_device_headless
    },
)
