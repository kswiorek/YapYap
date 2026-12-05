package org.yapyap.gui.prefs

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import org.yapyap.media.AudioOptions
import org.yapyap.media.CaptureQuality

/**
 * Local-only GUI state. Everything here is per-device by design (see
 * 06-yapyap-mapping.md §3): read state, pins, mutes, drafts, embed dismissals.
 * Honest UI: two devices will disagree — that is expected, not a bug.
 */
@Serializable
data class UiPreferences(
    val appearance: AppearancePrefs = AppearancePrefs(),
    val notifications: NotificationPrefs = NotificationPrefs(),
    val chat: ChatPrefs = ChatPrefs(),
    val embeds: EmbedPrefs = EmbedPrefs(),
    val files: FilePrefs = FilePrefs(),
    val voice: VoicePrefs = VoicePrefs(),
    /** roomId-as-string → epoch millis of last read. RoomId has no stable string form in the
     *  API surface, so the GUI keys by [org.yapyap.protocol.RoomId.value] string. */
    val lastReadAt: Map<String, Long> = emptyMap(),
    val pinnedRooms: List<String> = emptyList(),
    val mutedRooms: List<String> = emptyList(),
    val drafts: Map<String, String> = emptyMap(),
    val schemaVersion: Int = CURRENT_SCHEMA,
) {
    companion object {
        const val CURRENT_SCHEMA = 1
        val DEFAULT = UiPreferences()

        val json: Json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            coerceInputValues = true
        }
    }
}

fun UiPreferences.encode(): String =
    UiPreferences.json.encodeToString(UiPreferences.serializer(), this)

/** A file that does not parse, or comes from a newer schema, yields the defaults: nothing here is worth failing startup. */
fun decodeUiPreferences(raw: String): UiPreferences =
    runCatching { UiPreferences.json.decodeFromString(UiPreferences.serializer(), raw) }
        .getOrDefault(UiPreferences.DEFAULT)
        .let { if (it.schemaVersion > UiPreferences.CURRENT_SCHEMA) UiPreferences.DEFAULT else it }

@Serializable
enum class ThemeMode {
    @SerialName("dark")
    DARK,

    @SerialName("light")
    LIGHT,

    /** Follows the OS. */
    @SerialName("system")
    SYSTEM,
}

@Serializable
enum class MessageDisplay {
    @SerialName("cozy")
    COZY,

    @SerialName("compact")
    COMPACT,
}

@Serializable
data class AppearancePrefs(
    val theme: ThemeMode = ThemeMode.DARK,
    val messageDisplay: MessageDisplay = MessageDisplay.COZY,
    val sidebarWidth: Int = 300,
    /** Width in dp of the search, pinned and threads panels; the user drags the gutter beside them to change it. */
    val sidePanelWidth: Int = 340,
    /** Global interface scale in percent (75–200): applied via LocalDensity at the app root. */
    val uiZoom: Int = 100,
)

@Serializable
data class NotificationPrefs(
    val desktopNotifications: Boolean = true,
    val sound: Boolean = true,
    val showMentionBadges: Boolean = true,
    val notifyWhenFocused: Boolean = false,
)

@Serializable
data class ChatPrefs(
    val sendWithEnter: Boolean = true,
    val showCharCount: Boolean = true,
    val timestamps24h: Boolean = true,
)

@Serializable
data class EmbedPrefs(
    /** Global kill-switch for link previews (fetch nothing, render plain links). */
    val previewsEnabled: Boolean = true,
    /** A link to a GIF site such as Tenor shows as the bare animated GIF instead of a page card. */
    val gifPagesAsGifs: Boolean = true,
    /** Max bytes for the GUI-owned embed cache. */
    val cacheMaxBytes: Long = 256L * 1024 * 1024,
    /** Max age (days) for cached embed entries before the startup sweep drops them. */
    val cacheRetentionDays: Int = 30,
    /** Embeds shown under a message before its "+N more previews" button. */
    val maxPerMessage: Int = 5,
    /** Receiver-side dismissals: "messageIdHex:linkIndex" keys, LRU-bounded. */
    val dismissed: List<String> = emptyList(),
) {
    companion object {
        const val DISMISSED_CAP = 512
    }
}

/** Receiver-side embed dismissal (07-implementation-plan.md §7b). Appends [key], LRU-bounded. */
fun EmbedPrefs.withDismissed(key: String): EmbedPrefs {
    val next = (listOf(key) + dismissed.filter { it != key }).take(EmbedPrefs.DISMISSED_CAP)
    return copy(dismissed = next)
}

@Serializable
data class FilePrefs(
    /**
     * Files up to this size are attached with "Keep a copy" on; larger ones are referenced.
     * The GUI's own setting: it matches the core's `autoDownloadMaxBytes` default, never reads it.
     */
    val keepCopyMaxBytes: Long = 250L * 1024 * 1024,
)

/**
 * Call audio settings (docs/av/design.md §12.4.6): saved here, handed to the core at start and on every change.
 * Device ids are `MediaDeviceId.value`; null follows the system default.
 */
@Serializable
data class VoicePrefs(
    val inputDevice: String? = null,
    val outputDevice: String? = null,
    val echoCancellation: Boolean = true,
    val noiseSuppression: Boolean = true,
    val autoGainControl: Boolean = true,
    /** Transmit only while [pushToTalkKey] is held; without a key set, the microphone stays open. */
    val pushToTalk: Boolean = false,
    /** `Key.keyCode` of the push-to-talk key. */
    val pushToTalkKey: Long? = null,
    /** `AccountId.id` of the accounts this user muted for themselves, on every device of theirs. */
    val mutedUsers: List<String> = emptyList(),
    /** `AccountId.id` → this user's playback volume for that account's voice, 0 to 2; missing is 1 (as received). */
    val userVolumes: Map<String, Double> = emptyMap(),
    /** `AccountId.id` → this user's volume for that account's screen share sound, 0 to 2; missing is 1. */
    val streamVolumes: Map<String, Double> = emptyMap(),
    /** `MediaDeviceId.value` of the chosen camera; null (or one no longer connected) takes the first camera. */
    val cameraDevice: String? = null,
    val cameraQuality: CameraQuality = CameraQuality.HD,
    /** The desktop sound a screen share carries: none, everything but YapYap, or the one app picked in the share dialog. */
    val streamAudio: StreamAudio = StreamAudio.ALL_EXCEPT_YAPYAP,
)

/** Which desktop sound goes out with a screen share, saved by name. */
@Serializable
enum class StreamAudio {
    @SerialName("off")
    OFF,

    @SerialName("all_except_yapyap")
    ALL_EXCEPT_YAPYAP,

    @SerialName("one_app")
    ONE_APP,
}

/** The camera's capture format, saved by name; the core's [CaptureQuality] is what opens it. */
@Serializable
enum class CameraQuality(val capture: CaptureQuality) {
    @SerialName("sd")
    SD(CaptureQuality.SD),

    @SerialName("hd")
    HD(CaptureQuality.HD),
}

/** The processing options the core opens the microphone with. */
fun VoicePrefs.audioOptions(): AudioOptions = AudioOptions(echoCancellation, noiseSuppression, autoGainControl)
