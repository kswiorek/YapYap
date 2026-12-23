package org.yapyap.wiring

import net.peanuuutz.tomlkt.TomlLiteral
import net.peanuuutz.tomlkt.toBoolean
import net.peanuuutz.tomlkt.toLong
import org.yapyap.config.ChoiceOption
import org.yapyap.config.ChoiceSetting
import org.yapyap.config.ConfigValue
import org.yapyap.config.NumberSetting
import org.yapyap.config.NumberUnit
import org.yapyap.config.PeriodSetting
import org.yapyap.config.Setting
import org.yapyap.config.TextSetting
import org.yapyap.config.ToggleSetting
import org.yapyap.logging.AppLog
import org.yapyap.logging.LogComponent
import org.yapyap.logging.LogEvent
import kotlin.time.Duration

// ---------------------------------------------------------------------------
// Who sets a field.
// ---------------------------------------------------------------------------

/**
 * [USER]: only this device's user sets it. [NETWORK]: the network's policy sets it when it has the key, and then it
 * overrides the user; while the policy leaves it out a value in the user's settings file applies, but the app shows it
 * read-only (docs/updates.md §1.5).
 * [READ_ONLY]: shown, never set (no field uses it yet).
 */
internal enum class FieldSource { USER, NETWORK, READ_ONLY }

// ---------------------------------------------------------------------------
// Result of applying a value onto a RuntimeConfig.
// ---------------------------------------------------------------------------

internal sealed interface WriteResult {
    data class Ok(val cfg: RuntimeConfig) : WriteResult
    data class Invalid(val reason: String) : WriteResult
}

// ---------------------------------------------------------------------------
// Field registry entry. A field is defined once and drives derivation,
// persistence and the GUI display model.
// ---------------------------------------------------------------------------

internal sealed class Field(
    val id: String,
    val title: String,
    val description: String,
    val group: String,
    val source: FieldSource,
) {
    /** Whether the app lets the user set it. A network field takes a user's value from the settings file only. */
    val editable: Boolean = when (source) {
        FieldSource.USER -> true
        FieldSource.NETWORK, FieldSource.READ_ONLY -> false
    }

    abstract fun read(cfg: RuntimeConfig): ConfigValue
    abstract fun write(cfg: RuntimeConfig, value: ConfigValue): WriteResult
    abstract fun setting(value: ConfigValue, editable: Boolean, setByNetwork: Boolean): Setting

    /** [value] as the plain TOML value stored under [id] in the settings file. */
    abstract fun toToml(value: ConfigValue): Any

    /** The value this field reads from a TOML literal of the settings file. */
    abstract fun fromToml(literal: TomlLiteral): ConfigValue
}

internal class NumberField(
    id: String,
    title: String,
    description: String,
    group: String,
    source: FieldSource,
    val unit: NumberUnit? = null,
    val min: Long? = null,
    val max: Long? = null,
    private val readValue: (RuntimeConfig) -> Long,
    private val writeValue: ((RuntimeConfig, Long) -> RuntimeConfig)? = null,
) : Field(id, title, description, group, source) {

    override fun read(cfg: RuntimeConfig): ConfigValue = ConfigValue.Number(readValue(cfg))

    override fun write(cfg: RuntimeConfig, value: ConfigValue): WriteResult {
        val setter = writeValue ?: return WriteResult.Invalid("$id is read-only")
        val v = (value as? ConfigValue.Number)?.value
            ?: return WriteResult.Invalid("$id expects a number value")
        if (min != null && v < min) return WriteResult.Invalid("$id must be at least $min")
        if (max != null && v > max) return WriteResult.Invalid("$id must be at most $max")
        return try {
            WriteResult.Ok(setter(cfg, v))
        } catch (e: IllegalArgumentException) {
            WriteResult.Invalid(e.message ?: "invalid value for $id")
        }
    }

    override fun setting(value: ConfigValue, editable: Boolean, setByNetwork: Boolean): Setting = NumberSetting(
        id = id, title = title, description = description, group = group,
        editable = editable,
        setByNetwork = setByNetwork,
        value = (value as ConfigValue.Number).value,
        unit = unit, min = min, max = max,
    )

    override fun toToml(value: ConfigValue): Any = (value as ConfigValue.Number).value

    override fun fromToml(literal: TomlLiteral): ConfigValue = ConfigValue.Number(literal.toLong())
}

internal class TextField(
    id: String,
    title: String,
    description: String,
    group: String,
    source: FieldSource,
    val isSecret: Boolean = false,
    private val readValue: (RuntimeConfig) -> String,
    private val writeValue: ((RuntimeConfig, String) -> RuntimeConfig)? = null,
) : Field(id, title, description, group, source) {

    override fun read(cfg: RuntimeConfig): ConfigValue = ConfigValue.Text(readValue(cfg))

    override fun write(cfg: RuntimeConfig, value: ConfigValue): WriteResult {
        val setter = writeValue ?: return WriteResult.Invalid("$id is read-only")
        val v = (value as? ConfigValue.Text)?.value
            ?: return WriteResult.Invalid("$id expects a text value")
        return try {
            WriteResult.Ok(setter(cfg, v))
        } catch (e: IllegalArgumentException) {
            WriteResult.Invalid(e.message ?: "invalid value for $id")
        }
    }

    override fun setting(value: ConfigValue, editable: Boolean, setByNetwork: Boolean): Setting = TextSetting(
        id = id, title = title, description = description, group = group,
        editable = editable,
        setByNetwork = setByNetwork,
        value = (value as ConfigValue.Text).value,
        isSecret = isSecret,
    )

    override fun toToml(value: ConfigValue): Any = (value as ConfigValue.Text).value

    override fun fromToml(literal: TomlLiteral): ConfigValue = ConfigValue.Text(literal.toString())
}

internal class ToggleField(
    id: String,
    title: String,
    description: String,
    group: String,
    source: FieldSource,
    private val readValue: (RuntimeConfig) -> Boolean,
    private val writeValue: ((RuntimeConfig, Boolean) -> RuntimeConfig)? = null,
) : Field(id, title, description, group, source) {

    override fun read(cfg: RuntimeConfig): ConfigValue = ConfigValue.Toggle(readValue(cfg))

    override fun write(cfg: RuntimeConfig, value: ConfigValue): WriteResult {
        val setter = writeValue ?: return WriteResult.Invalid("$id is read-only")
        val v = (value as? ConfigValue.Toggle)?.value
            ?: return WriteResult.Invalid("$id expects a toggle value")
        return try {
            WriteResult.Ok(setter(cfg, v))
        } catch (e: IllegalArgumentException) {
            WriteResult.Invalid(e.message ?: "invalid value for $id")
        }
    }

    override fun setting(value: ConfigValue, editable: Boolean, setByNetwork: Boolean): Setting = ToggleSetting(
        id = id, title = title, description = description, group = group,
        editable = editable,
        setByNetwork = setByNetwork,
        value = (value as ConfigValue.Toggle).value,
    )

    override fun toToml(value: ConfigValue): Any = (value as ConfigValue.Toggle).value

    override fun fromToml(literal: TomlLiteral): ConfigValue = ConfigValue.Toggle(literal.toBoolean())
}

internal class PeriodField(
    id: String,
    title: String,
    description: String,
    group: String,
    source: FieldSource,
    private val readValue: (RuntimeConfig) -> Duration,
    private val writeValue: ((RuntimeConfig, Duration) -> RuntimeConfig)? = null,
) : Field(id, title, description, group, source) {
    override fun read(cfg: RuntimeConfig): ConfigValue = ConfigValue.Period(readValue(cfg))

    override fun write(cfg: RuntimeConfig, value: ConfigValue): WriteResult {
        val setter = writeValue ?: return WriteResult.Invalid("$id is read-only")
        val v = (value as? ConfigValue.Period)?.value
            ?: return WriteResult.Invalid("$id expects a number value")
        return try {
            WriteResult.Ok(setter(cfg, v))
        } catch (e: IllegalArgumentException) {
            WriteResult.Invalid(e.message ?: "invalid value for $id")
        }
    }

    override fun setting(value: ConfigValue, editable: Boolean, setByNetwork: Boolean): Setting = PeriodSetting(
        id = id, title = title, description = description, group = group,
        editable = editable,
        setByNetwork = setByNetwork,
        value = (value as ConfigValue.Period).value,
    )

    override fun toToml(value: ConfigValue): Any = (value as ConfigValue.Period).value.toString()

    override fun fromToml(literal: TomlLiteral): ConfigValue = ConfigValue.Period(Duration.parse(literal.toString()))
}

/** A field over the options of [titles], keyed by the id each is stored under. */
internal class ChoiceField(
    id: String,
    title: String,
    description: String,
    group: String,
    source: FieldSource,
    val titles: Map<String, String>,
    private val readValue: (RuntimeConfig) -> String,
    private val writeValue: ((RuntimeConfig, String) -> RuntimeConfig)? = null,
) : Field(id, title, description, group, source) {
    override fun read(cfg: RuntimeConfig): ConfigValue = ConfigValue.Choice(readValue(cfg))

    override fun write(cfg: RuntimeConfig, value: ConfigValue): WriteResult {
        val setter = writeValue ?: return WriteResult.Invalid("$id is read-only")
        val v = (value as? ConfigValue.Choice)?.value
            ?: return WriteResult.Invalid("$id expects one of its options")
        if (v !in titles) return WriteResult.Invalid("$id must be one of ${titles.keys.joinToString()}")
        return try {
            WriteResult.Ok(setter(cfg, v))
        } catch (e: IllegalArgumentException) {
            WriteResult.Invalid(e.message ?: "invalid value for $id")
        }
    }

    override fun setting(value: ConfigValue, editable: Boolean, setByNetwork: Boolean): Setting = ChoiceSetting(
        id = id, title = title, description = description, group = group,
        editable = editable,
        setByNetwork = setByNetwork,
        value = (value as ConfigValue.Choice).value,
        options = titles.map { (option, shown) -> ChoiceOption(option, shown) },
    )

    override fun toToml(value: ConfigValue): Any = (value as ConfigValue.Choice).value

    override fun fromToml(literal: TomlLiteral): ConfigValue = ConfigValue.Choice(literal.toString())
}

/** What [ConfigStore.applyNetwork] did with a network policy. */
internal sealed interface PolicyApplication {
    data object Applied : PolicyApplication

    /** Nothing changed: [reasons] name each value that could not land. */
    data class Rejected(val reasons: List<String>) : PolicyApplication
}

// ---------------------------------------------------------------------------
// Overrides: absence of a key means "use the default".
// ---------------------------------------------------------------------------

internal typealias Overrides = Map<String, ConfigValue>

// ---------------------------------------------------------------------------
// Generic derivation / projection, driven by the registry.
// ---------------------------------------------------------------------------

/** The config [derive] built, and each override it could not apply, with the reason. */
internal data class Derivation(
    val config: RuntimeConfig,
    val rejected: Map<String, String>,
)

/**
 * Applies [overrides] onto [defaults], keeping the config valid at every step: an override is
 * applied only when its field accepts the value and the result keeps [ConfigInvariants]. Rejected
 * overrides are retried after each pass, so two related overrides land whatever their order in
 * [FIELDS]; whatever still can't land is reported in [Derivation.rejected].
 */
internal fun deriveChecked(overrides: Overrides, defaults: RuntimeConfig, fields: List<Field> = FIELDS): Derivation {
    var config = defaults
    val pending = fields.filter { it.id in overrides }.toMutableList()
    val rejected = mutableMapOf<String, String>()
    do {
        var progressed = false
        rejected.clear()
        for (field in pending.toList()) {
            val reason = when (val result = field.write(config, overrides.getValue(field.id))) {
                is WriteResult.Invalid -> result.reason
                is WriteResult.Ok -> {
                    val violations = ConfigInvariants.violations(result.cfg)
                    if (violations.isEmpty()) {
                        config = result.cfg
                        pending -= field
                        progressed = true
                        null
                    } else {
                        violations.joinToString("; ")
                    }
                }
            }
            if (reason != null) rejected[field.id] = reason
        }
    } while (progressed && pending.isNotEmpty())
    return Derivation(config, rejected.toMap())
}

/**
 * Why changing the overrides from [current] to [next] is refused, or null when it is allowed: the
 * changed setting [id] can't land, or the change stops another override from landing.
 */
internal fun refusalOf(
    id: String,
    current: Overrides,
    next: Overrides,
    defaults: RuntimeConfig,
    fields: List<Field> = FIELDS,
): String? {
    val before = deriveChecked(current, defaults, fields).rejected
    val broken = deriveChecked(next, defaults, fields).rejected.filterKeys { it == id || it !in before }
    return broken.takeIf { it.isNotEmpty() }?.entries?.joinToString("; ") { (key, reason) -> "$key: $reason" }
}

/** The fields whose values are never logged. */
private val SECRET_IDS: Set<String> by lazy { FIELDS.filter { it is TextField && it.isSecret }.map { it.id }.toSet() }

/** [deriveChecked], logging each override it had to drop. */
internal fun derive(overrides: Overrides, defaults: RuntimeConfig): RuntimeConfig {
    val derivation = deriveChecked(overrides, defaults)
    for ((id, reason) in derivation.rejected) {
        AppLog.warn(
            component = LogComponent.CONFIG,
            event = LogEvent.CONFIG_INVALID_OVERRIDE,
            message = "Invalid override for $id: $reason",
            fields = mapOf("override" to if (id in SECRET_IDS) "(secret)" else overrides[id]),
        )
    }
    return derivation.config
}

/** The settings shown for [overrides], marking each [FieldSource.NETWORK] field in [networkSet] as the network's. */
internal fun buildSettings(overrides: Overrides, networkSet: Set<String>, defaults: RuntimeConfig): List<Setting> {
    val effective = deriveChecked(overrides, defaults).config
    return FIELDS.map { field ->
        field.setting(
            field.read(effective),
            editable = field.editable,
            setByNetwork = field.source == FieldSource.NETWORK && field.id in networkSet,
        )
    }
}