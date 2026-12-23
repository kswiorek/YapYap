package org.yapyap.config

import kotlin.time.Duration

// ---------------------------------------------------------------------------
// Value representation (uniform type for the override map).
// ---------------------------------------------------------------------------

public sealed interface ConfigValue {
    public data class Number(val value: Long) : ConfigValue
    public data class Text(val value: String) : ConfigValue
    public data class Toggle(val value: Boolean) : ConfigValue
    public data class Period(val value: Duration) : ConfigValue

    /** One of a fixed set of options, by its id. */
    public data class Choice(val value: String) : ConfigValue
}

// ---------------------------------------------------------------------------
// GUI-facing display model.
// ---------------------------------------------------------------------------

public sealed interface Setting {
    public val id: String
    public val title: String
    public val description: String
    public val group: String

    /** Whether the app lets the user change it; a network setting is shown only. */
    public val editable: Boolean

    /** The network's policy sets this value, and the user's own value (if any) waits underneath. */
    public val setByNetwork: Boolean
}

/** The groups the app shows in a pane of their own; the others are listed together. */
public object SettingGroups {
    /** What a desktop does for the user's phones; a phone has no use for it. */
    public const val MY_PHONE: String = "My phone"

    /** A relay's push gateway. Only a relay reads these from its settings file; the app sets its own up in a form. */
    public const val PUSH_GATEWAY: String = "PushGateway"
}

/** What a [NumberSetting]'s number counts, so the GUI can take and show it in a fitting form. */
public enum class NumberUnit { BYTES, PERCENT }

public data class NumberSetting(
    override val id: String,
    override val title: String,
    override val description: String,
    override val group: String,
    override val editable: Boolean,
    override val setByNetwork: Boolean,
    val value: Long,
    val unit: NumberUnit? = null,
    val min: Long? = null,
    val max: Long? = null,
) : Setting

public data class TextSetting(
    override val id: String,
    override val title: String,
    override val description: String,
    override val group: String,
    override val editable: Boolean,
    override val setByNetwork: Boolean,
    val value: String,
    val isSecret: Boolean = false,
) : Setting

public data class ToggleSetting(
    override val id: String,
    override val title: String,
    override val description: String,
    override val group: String,
    override val editable: Boolean,
    override val setByNetwork: Boolean,
    val value: Boolean,
) : Setting

public data class PeriodSetting(
    override val id: String,
    override val title: String,
    override val description: String,
    override val group: String,
    override val editable: Boolean,
    override val setByNetwork: Boolean,
    val value: Duration,
) : Setting

/** A setting with a fixed set of [options], of which [value] is the id of the chosen one. */
public data class ChoiceSetting(
    override val id: String,
    override val title: String,
    override val description: String,
    override val group: String,
    override val editable: Boolean,
    override val setByNetwork: Boolean,
    val value: String,
    val options: List<ChoiceOption>,
) : Setting

/** An option of a [ChoiceSetting]: [id] is what is stored, [title] what is shown. */
public data class ChoiceOption(val id: String, val title: String)
