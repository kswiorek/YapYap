package org.yapyap.gui.screens.settings

import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import compose.icons.FontAwesomeIcons
import compose.icons.fontawesomeicons.Solid
import compose.icons.fontawesomeicons.solid.Check
import compose.icons.fontawesomeicons.solid.Undo
import kotlin.time.Duration
import kotlinx.coroutines.launch
import org.jetbrains.compose.resources.StringResource
import org.jetbrains.compose.resources.stringResource
import org.yapyap.config.ChoiceSetting
import org.yapyap.config.ConfigValue
import org.yapyap.config.NumberSetting
import org.yapyap.config.NumberUnit
import org.yapyap.config.PeriodSetting
import org.yapyap.config.Setting
import org.yapyap.config.TextSetting
import org.yapyap.config.ToggleSetting
import org.yapyap.config.UpdateResult
import org.yapyap.gui.components.InlineError
import org.yapyap.gui.components.SearchableRow
import org.yapyap.gui.components.SettingsRow
import org.yapyap.gui.components.YapButton
import org.yapyap.gui.components.YapButtonVariant
import org.yapyap.gui.components.YapChipChoice
import org.yapyap.gui.components.YapIconButton
import org.yapyap.gui.components.YapSwitch
import org.yapyap.gui.components.YapTextField
import org.yapyap.gui.components.onEnterConfirm
import org.yapyap.gui.session.ToastKind
import org.yapyap.gui.session.YapSession
import org.yapyap.gui.session.runGuarded
import org.yapyap.gui.theme.yapColors
import org.yapyap.gui.theme.yapType
import org.yapyap.orchestrator.runtime.OrchestratorRuntime
import yapyap.composeapp.generated.resources.Res
import yapyap.composeapp.generated.resources.common_reset
import yapyap.composeapp.generated.resources.common_save
import yapyap.composeapp.generated.resources.settings_empty_value
import yapyap.composeapp.generated.resources.settings_number_error
import yapyap.composeapp.generated.resources.settings_number_max
import yapyap.composeapp.generated.resources.settings_number_min
import yapyap.composeapp.generated.resources.settings_quantity_max
import yapyap.composeapp.generated.resources.settings_quantity_min
import yapyap.composeapp.generated.resources.settings_quantity_too_large
import yapyap.composeapp.generated.resources.settings_secret_mask
import yapyap.composeapp.generated.resources.settings_set_by_network
import yapyap.composeapp.generated.resources.settings_unit_days
import yapyap.composeapp.generated.resources.settings_unit_hours
import yapyap.composeapp.generated.resources.settings_unit_milliseconds
import yapyap.composeapp.generated.resources.settings_unit_minutes
import yapyap.composeapp.generated.resources.settings_unit_seconds
import yapyap.composeapp.generated.resources.toast_op_failed

private const val MAX_NUMBER_DIGITS = 19

/** [setting] as a row that writes a change to the core's config; a refusal shows as a toast. */
@Composable
fun BackendRow(session: YapSession, runtime: OrchestratorRuntime, setting: Setting) {
    val scope = rememberCoroutineScope()
    val opFailed = stringResource(Res.string.toast_op_failed)
    BackendRow(setting) { value ->
        scope.launch {
            // update() returns refusals as values, never exceptions.
            runGuarded { runtime.config.update(setting.id, value) }
                .onSuccess { if (it is UpdateResult.Failure) session.showToast(it.reason, ToastKind.Error) }
                .onFailure { session.showToast(it.message ?: opFailed, ToastKind.Error) }
        }
    }
}

/**
 * One backend setting as a row: a switch, chips, an editable field, or (when not [Setting.editable]) its value as text. A
 * value the network sets says so under its description.
 */
@Composable
fun BackendRow(setting: Setting, onUpdate: (ConfigValue?) -> Unit) {
    val description = if (setting.setByNetwork) {
        stringResource(Res.string.settings_set_by_network, setting.description)
    } else {
        setting.description
    }
    when (setting) {
        is ToggleSetting -> SettingsRow(setting.title, description) {
            YapSwitch(
                checked = setting.value,
                onCheckedChange = { onUpdate(ConfigValue.Toggle(it)) },
                enabled = setting.editable,
                label = setting.title,
            )
        }

        is ChoiceSetting -> if (setting.editable) {
            SettingsRow(setting.title, description, stackOnCompact = true) {
                YapChipChoice(
                    options = setting.options.map { it.title to it.id },
                    selected = setting.value,
                    onSelect = { onUpdate(ConfigValue.Choice(it)) },
                )
            }
        } else {
            ReadOnlyRow(setting.title, description, setting.options.first { it.id == setting.value }.title)
        }

        is TextSetting -> if (setting.editable) {
            EditableTextRow(
                title = setting.title,
                description = description,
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
            ReadOnlyRow(setting.title, description, shown)
        }

        is NumberSetting -> when (setting.unit) {
            NumberUnit.BYTES -> if (setting.editable) {
                EditableSizeRow(
                    title = setting.title,
                    description = description,
                    initial = setting.value,
                    min = setting.min,
                    max = setting.max,
                    onSave = { onUpdate(ConfigValue.Number(it)) },
                    onReset = { onUpdate(null) },
                )
            } else {
                ReadOnlyRow(setting.title, description, sizeText(setting.value))
            }

            NumberUnit.PERCENT, null -> {
                val withUnit = if (setting.unit == NumberUnit.PERCENT) "$description (%)" else description
                if (setting.editable) {
                    EditableNumberRow(
                        title = setting.title,
                        description = withUnit,
                        initial = setting.value,
                        min = setting.min,
                        max = setting.max,
                        onSave = { onUpdate(ConfigValue.Number(it)) },
                        onReset = { onUpdate(null) },
                    )
                } else {
                    ReadOnlyRow(setting.title, withUnit, setting.value.toString())
                }
            }
        }

        is PeriodSetting -> if (setting.editable) {
            EditablePeriodRow(
                title = setting.title,
                description = description,
                initial = setting.value,
                onSave = { onUpdate(ConfigValue.Period(it)) },
                onReset = { onUpdate(null) },
            )
        } else {
            ReadOnlyRow(setting.title, description, setting.value.toString())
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
 * The shared shell of an editable setting: title and Save button over the description and the [field], which
 * carries the reset-to-default icon inside its trailing edge (tooltip on hover/focus). Enter saves while [canSave].
 */
@Composable
private fun EditableRowFrame(
    title: String,
    description: String,
    canSave: Boolean,
    onSave: () -> Unit,
    field: @Composable () -> Unit,
) = SearchableRow(title, description = description) { texts ->
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp).onEnterConfirm(enabled = canSave, onConfirm = onSave)) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            BasicText(
                title,
                style = yapType.bodySmMedium.copy(color = yapColors.textDefault),
                modifier = Modifier.weight(1f).then(texts),
            )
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
            modifier = Modifier.padding(top = 2.dp, bottom = 6.dp).then(texts),
        )
        field()
    }
}

/** The reset-to-default action inside an editable setting's field; the label is its hover/focus tooltip. */
@Composable
private fun ResetFieldAction(onReset: () -> Unit) {
    YapIconButton(
        icon = FontAwesomeIcons.Solid.Undo,
        contentDescription = stringResource(Res.string.common_reset),
        onClick = onReset,
        size = 14.dp,
        padding = 8.dp,
        tint = yapColors.textLink,
    )
}

@Composable
fun EditableTextRow(
    title: String,
    description: String,
    initial: String,
    isSecret: Boolean,
    onSave: (String) -> Unit,
    onReset: () -> Unit,
) {
    var text by remember(initial) { mutableStateOf(initial) }
    val dirty = text != initial
    EditableRowFrame(title, description, canSave = dirty, onSave = { onSave(text) }) {
        YapTextField(
            value = text,
            onValueChange = { text = it },
            placeholder = title,
            visualTransformation = if (isSecret) PasswordVisualTransformation() else VisualTransformation.None,
            trailing = { ResetFieldAction(onReset) },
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
    ) {
        YapTextField(
            value = text,
            onValueChange = {
                text = it.filter { c -> c.isDigit() || (c == '-' && it.startsWith('-')) }.take(MAX_NUMBER_DIGITS)
            },
            placeholder = initial.toString(),
            isError = rangeError != null,
            trailing = { ResetFieldAction(onReset) },
        )
        if (rangeError != null) InlineError(rangeError)
    }
}

@Composable
private fun EditableSizeRow(
    title: String,
    description: String,
    initial: Long,
    min: Long?,
    max: Long?,
    onSave: (Long) -> Unit,
    onReset: () -> Unit,
) {
    val start = SizeUnit.fitting(initial)
    EditableQuantityRow(
        title = title,
        description = description,
        initial = initial,
        initialAmount = (initial / start.bytes).toString(),
        initialUnit = start,
        units = SizeUnit.entries.map { it.name to it },
        valueOf = { amount, unit -> unit.toBytes(amount) },
        problemOf = { bytes ->
            when {
                min != null && bytes < min -> stringResource(Res.string.settings_quantity_min, sizeText(min))
                max != null && bytes > max -> stringResource(Res.string.settings_quantity_max, sizeText(max))
                else -> null
            }
        },
        onSave = onSave,
        onReset = onReset,
    )
}

/** [bytes] in the largest unit that does not round it. */
private fun sizeText(bytes: Long): String = SizeUnit.fitting(bytes).let { "${bytes / it.bytes} ${it.name}" }

@Composable
private fun EditablePeriodRow(
    title: String,
    description: String,
    initial: Duration,
    onSave: (Duration) -> Unit,
    onReset: () -> Unit,
) {
    val start = PeriodUnit.fitting(initial)
    EditableQuantityRow(
        title = title,
        description = description,
        initial = initial,
        // An endless duration has no number: the field starts empty over the word.
        initialAmount = if (initial.isInfinite()) "" else start.amountOf(initial).toString(),
        initialUnit = start,
        units = PeriodUnit.entries.map { stringResource(labelOf(it)) to it },
        valueOf = { amount, unit -> unit.toDuration(amount) },
        problemOf = { null },
        onSave = onSave,
        onReset = onReset,
    )
}

private fun labelOf(unit: PeriodUnit): StringResource = when (unit) {
    PeriodUnit.MILLISECONDS -> Res.string.settings_unit_milliseconds
    PeriodUnit.SECONDS -> Res.string.settings_unit_seconds
    PeriodUnit.MINUTES -> Res.string.settings_unit_minutes
    PeriodUnit.HOURS -> Res.string.settings_unit_hours
    PeriodUnit.DAYS -> Res.string.settings_unit_days
}

/**
 * A setting typed as a whole number and a unit picked under it. Picking a unit keeps the number: 5 MB becomes 5 GB.
 * [valueOf] is null for a number too large to hold, and [problemOf] says what is wrong with a value, if anything.
 */
@Composable
private fun <T, U> EditableQuantityRow(
    title: String,
    description: String,
    initial: T,
    initialAmount: String,
    initialUnit: U,
    units: List<Pair<String, U>>,
    valueOf: (Long, U) -> T?,
    problemOf: @Composable (T) -> String?,
    onSave: (T) -> Unit,
    onReset: () -> Unit,
) {
    var text by remember(initial) { mutableStateOf(initialAmount) }
    var unit by remember(initial) { mutableStateOf(initialUnit) }
    val untouched = text == initialAmount && unit == initialUnit
    val amount = text.toLongOrNull()
    val value = amount?.let { valueOf(it, unit) }
    val problem = when {
        untouched -> null
        amount == null -> stringResource(Res.string.settings_number_error)
        value == null -> stringResource(Res.string.settings_quantity_too_large)
        else -> problemOf(value)
    }
    val saveValue = value?.takeIf { !untouched && it != initial && problem == null }
    EditableRowFrame(
        title,
        description,
        canSave = saveValue != null,
        onSave = { saveValue?.let(onSave) },
    ) {
        YapTextField(
            value = text,
            onValueChange = { text = it.filter(Char::isDigit).take(MAX_NUMBER_DIGITS) },
            placeholder = initial.toString(),
            isError = problem != null,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            trailing = { ResetFieldAction(onReset) },
        )
        YapChipChoice(units, unit, { unit = it }, Modifier.padding(top = 6.dp))
        if (problem != null) InlineError(problem)
    }
}
