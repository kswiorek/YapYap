package org.yapyap.gui.screens.settings

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Check
import compose.icons.fontawesomeicons.solid.Undo
import org.jetbrains.compose.resources.stringResource
import org.yapyap.config.ConfigValue
import org.yapyap.config.NumberSetting
import org.yapyap.config.PeriodSetting
import org.yapyap.config.Setting
import org.yapyap.config.TextSetting
import org.yapyap.config.ToggleSetting
import org.yapyap.gui.components.InlineError
import org.yapyap.gui.components.SettingsRow
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapSwitch
import org.yapyap.gui.components.YapTextField
import org.yapyap.gui.components.onEnterConfirm
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.common_reset
import yapyap.composeapp.generated.resources.common_save
import yapyap.composeapp.generated.resources.settings_empty_value
import yapyap.composeapp.generated.resources.settings_number_error
import yapyap.composeapp.generated.resources.settings_number_max
import yapyap.composeapp.generated.resources.settings_number_min
import yapyap.composeapp.generated.resources.settings_period_error
import yapyap.composeapp.generated.resources.settings_period_hint
import yapyap.composeapp.generated.resources.settings_secret_mask
import kotlin.time.Duration

private const val MAX_NUMBER_DIGITS = 19

/** One backend setting as a row: a switch, an editable field, or (when not [Setting.editable]) its value as text. */
@Composable
fun BackendRow(setting: Setting, onUpdate: (ConfigValue?) -> Unit) {
    when (setting) {
        is ToggleSetting -> SettingsRow(setting.title, setting.description) {
            YapSwitch(
                checked = setting.value,
                onCheckedChange = { onUpdate(ConfigValue.Toggle(it)) },
                enabled = setting.editable,
                label = setting.title,
            )
        }

        is TextSetting -> if (setting.editable) {
            EditableTextRow(
                title = setting.title,
                description = setting.description,
                initial = setting.value,
                isSecret = setting.isSecret,
                onSave = { onUpdate(ConfigValue.Text(it)) },
                onReset = { onUpdate(null) },
            )
        } else {
            val shown = if (setting.isSecret) {
                stringResource(Res.string.settings_secret_mask)
            } else {
                setting.value.ifBlank { stringResource(Res.string.settings_empty_value) }
            }
            ReadOnlyRow(setting.title, setting.description, shown)
        }

        is NumberSetting -> {
            val description = setting.description + (setting.unit?.let { " ($it)" } ?: "")
            if (setting.editable) {
                EditableNumberRow(
                    title = setting.title,
                    description = description,
                    initial = setting.value,
                    min = setting.min,
                    max = setting.max,
                    onSave = { onUpdate(ConfigValue.Number(it)) },
                    onReset = { onUpdate(null) },
                )
            } else {
                ReadOnlyRow(setting.title, description, setting.value.toString())
            }
        }

        is PeriodSetting -> if (setting.editable) {
            EditablePeriodRow(
                title = setting.title,
                description = setting.description,
                initial = setting.value,
                onSave = { onUpdate(ConfigValue.Period(it)) },
                onReset = { onUpdate(null) },
            )
        } else {
            ReadOnlyRow(setting.title, setting.description, setting.value.toString())
        }
    }
}

@Composable
private fun ReadOnlyRow(title: String, description: String, value: String) {
    SettingsRow(title, description) {
        BasicText(value, style = yapType.bodySm.copy(color = yapColors.textMuted))
    }
}

/**
 * The shared shell of an editable setting: title, "reset to default" link and Save button over the
 * description and the [field]. Enter saves while [canSave].
 */
@Composable
private fun EditableRowFrame(
    title: String,
    description: String,
    canSave: Boolean,
    onSave: () -> Unit,
    onReset: () -> Unit,
    field: @Composable () -> Unit,
) {
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp).onEnterConfirm(enabled = canSave, onConfirm = onSave)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            BasicText(
                title,
                style = yapType.bodySmMedium.copy(color = yapColors.textDefault),
                modifier = Modifier.weight(1f),
            )
            Row(
                Modifier.clickable(onClick = onReset).padding(4.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(FontAwesomeIcons.Solid.Undo, null, Modifier.size(10.dp), yapColors.textLink)
                Spacer(Modifier.width(4.dp))
                BasicText(
                    stringResource(Res.string.common_reset),
                    style = yapType.bodyXs.copy(color = yapColors.textLink),
                )
            }
            YapButton(
                stringResource(Res.string.common_save),
                onClick = onSave,
                enabled = canSave,
                variant = YapButtonVariant.Secondary,
                icon = FontAwesomeIcons.Solid.Check,
            )
        }
        BasicText(
            description,
            style = yapType.bodyXs.copy(color = yapColors.textMuted),
            modifier = Modifier.padding(top = 2.dp, bottom = 6.dp),
        )
        field()
    }
}

@Composable
private fun EditableTextRow(
    title: String,
    description: String,
    initial: String,
    isSecret: Boolean,
    onSave: (String) -> Unit,
    onReset: () -> Unit,
) {
    var text by remember(initial) { mutableStateOf(initial) }
    val dirty = text != initial
    EditableRowFrame(title, description, canSave = dirty, onSave = { onSave(text) }, onReset = onReset) {
        YapTextField(
            value = text,
            onValueChange = { text = it },
            placeholder = title,
            visualTransformation = if (isSecret) PasswordVisualTransformation() else VisualTransformation.None,
        )
    }
}

@Composable
private fun EditableNumberRow(
    title: String,
    description: String,
    initial: Long,
    min: Long?,
    max: Long?,
    onSave: (Long) -> Unit,
    onReset: () -> Unit,
) {
    var text by remember(initial) { mutableStateOf(initial.toString()) }
    val parsed = text.toLongOrNull()
    val rangeError = when {
        parsed == null -> stringResource(Res.string.settings_number_error)
        min != null && parsed < min -> stringResource(Res.string.settings_number_min, min)
        max != null && parsed > max -> stringResource(Res.string.settings_number_max, max)
        else -> null
    }
    val saveValue = parsed?.takeIf { it != initial && rangeError == null }
    EditableRowFrame(
        title,
        description,
        canSave = saveValue != null,
        onSave = { saveValue?.let(onSave) },
        onReset = onReset,
    ) {
        YapTextField(
            value = text,
            onValueChange = {
                text = it.filter { c -> c.isDigit() || (c == '-' && it.startsWith('-')) }.take(MAX_NUMBER_DIGITS)
            },
            placeholder = initial.toString(),
            isError = rangeError != null,
        )
        if (rangeError != null) InlineError(rangeError)
    }
}

@Composable
private fun EditablePeriodRow(
    title: String,
    description: String,
    initial: Duration,
    onSave: (Duration) -> Unit,
    onReset: () -> Unit,
) {
    var text by remember(initial) { mutableStateOf(initial.toString()) }
    val parsed = remember(text) { parseDurationLoose(text) }
    val saveValue = parsed?.takeIf { it != initial }
    val invalid = text.isNotBlank() && parsed == null
    EditableRowFrame(
        title,
        stringResource(Res.string.settings_period_hint, description),
        canSave = saveValue != null,
        onSave = { saveValue?.let(onSave) },
        onReset = onReset,
    ) {
        YapTextField(
            value = text,
            onValueChange = { text = it },
            placeholder = initial.toString(),
            isError = invalid,
        )
        if (invalid) InlineError(stringResource(Res.string.settings_period_error))
    }
}

/** Accepts "90s"/"5m"/"2h" via Duration.parse, plus a bare number meaning seconds. */
private fun parseDurationLoose(raw: String): Duration? {
    val t = raw.trim()
    if (t.isEmpty()) return null
    runCatching { Duration.parse(t) }.getOrNull()?.let { return it }
    val seconds = t.toLongOrNull() ?: return null
    if (seconds < 0) return null
    return Duration.parse("${seconds}s")
}
