package org.yapyap.gui.prefs

import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlin.time.Duration
import kotlin.time.Duration.Companion.minutes
import kotlin.time.Duration.Companion.seconds
import kotlin.time.Instant
import kotlin.uuid.Uuid
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import org.yapyap.gui.state.CallLayout
import org.yapyap.gui.state.DEFAULT_REQUEST_COOLDOWN_DAYS
import org.yapyap.gui.state.SmallCallSpot
import org.yapyap.gui.state.roomOfKey
import org.yapyap.media.AudioOptions
import org.yapyap.media.AutoGain
import org.yapyap.media.VideoCodec
import org.yapyap.media.VideoContent
import org.yapyap.media.VideoFormat
import org.yapyap.media.VideoSettings
import org.yapyap.media.VoiceGate
import org.yapyap.orchestrator.runtime.message.ReadPosition
import org.yapyap.orchestrator.runtime.settings.AccountSettings
import org.yapyap.protocol.AccountId
import org.yapyap.protocol.MessageId
import org.yapyap.protocol.envelopes.Bitrate
import org.yapyap.protocol.envelopes.MediaSize
import org.yapyap.protocol.envelopes.VideoLimit

/**
 * Local-only GUI state. Everything here is per-device by design (see
 * 06-yapyap-mapping.md §3): alerts, drafts, embed dismissals.
 * Honest UI: two devices will disagree — that is expected, not a bug.
 * What the user sets for the whole account (mutes, pins, archived rooms, the order of the spaces) is in the core's
 * `AccountSettings`; the fields of the same names here are only what older versions left ([oldAccountSettings]).
 */
@Serializable
data class UiPreferences(
    val appearance: AppearancePrefs = AppearancePrefs(),
    val notifications: NotificationPrefs = NotificationPrefs(),
    val away: AwayPrefs = AwayPrefs(),
    val push: PushPrefs = PushPrefs(),
    val chat: ChatPrefs = ChatPrefs(),
    val embeds: EmbedPrefs = EmbedPrefs(),
    val files: FilePrefs = FilePrefs(),
    val voice: VoicePrefs = VoicePrefs(),
    val desktop: DesktopPrefs = DesktopPrefs(),
    /**
     * How far this device has alerted in each room with unread messages, so a notification the user dismissed does not
     * come back at the next start. Keyed by the room's id string, as every per-room preference is.
     */
    val alerted: Map<String, AlertedPosition> = emptyMap(),
    /**
     * Rooms whose newest messages were missing when a run in the background ended, which this phone told of, so that it
     * does so once until they are there.
     */
    val toldOfMissing: List<String> = emptyList(),
    val pinnedRooms: List<String> = emptyList(),
    val mutedRooms: List<String> = emptyList(),
    val hiddenRooms: List<String> = emptyList(),
    val spaceRail: OldSpaceRail = OldSpaceRail(),
    /** The folders of the rail that are open on this device, by their ids. */
    val openFolders: List<String> = emptyList(),
    val drafts: Map<String, String> = emptyMap(),
    /** The rooms whose call the user shows another way than is usual for their kind. */
    val callLayouts: Map<String, CallLayout> = emptyMap(),
    val seenFriendRequests: Map<String, Long> = emptyMap(),
    val friendRequestCooldownDays: Int = DEFAULT_REQUEST_COOLDOWN_DAYS,
    val schemaVersion: Int = CURRENT_SCHEMA,
) {
    /**
     * The account settings an older version kept on this device alone, for the core to take over; null once
     * [withoutOldAccountSettings] cleared them, or when there never were any.
     */
    fun oldAccountSettings(): AccountSettings? = AccountSettings(
        hiddenRooms = hiddenRooms.mapNotNull(::roomOfKey).toSet(),
        mutedRooms = mutedRooms.mapNotNull(::roomOfKey).toSet(),
        pinnedRooms = pinnedRooms.mapNotNull(::roomOfKey).toSet(),
        spaceRail = spaceRail.toEntries(),
        // The default was written into the file as well, so it says nothing of the user's choice.
        friendRequestCooldownDays = friendRequestCooldownDays.takeIf { it != DEFAULT_REQUEST_COOLDOWN_DAYS }
            ?.coerceIn(OLD_COOLDOWN_DAYS),
        seenFriendRequests = seenFriendRequests.entries
            .associate { (account, sentAt) -> AccountId(account) to Instant.fromEpochMilliseconds(sentAt) },
    ).takeIf { it != AccountSettings() }

    /** These preferences once the core has [oldAccountSettings]; which folders are open stays with the device. */
    fun withoutOldAccountSettings(): UiPreferences = copy(
        pinnedRooms = emptyList(),
        mutedRooms = emptyList(),
        hiddenRooms = emptyList(),
        spaceRail = OldSpaceRail(),
        openFolders = openFolders + spaceRail.openFolders,
        seenFriendRequests = emptyMap(),
        friendRequestCooldownDays = DEFAULT_REQUEST_COOLDOWN_DAYS,
    )

    fun encode(): String = json.encodeToString(serializer(), this)

    /**
     * How this device registers for push: as [push] says in the push background mode, and not at all in the others,
     * whose node either keeps running or wakes by its own sync alone.
     */
    fun activePush(): PushPrefs =
        if (notifications.background == BackgroundMode.PUSH) push else push.copy(provider = PushProviderChoice.OFF)

    companion object {
        const val CURRENT_SCHEMA = 1

        /** What the old cooldown is cut to, since it could only be set by editing the file. */
        private val OLD_COOLDOWN_DAYS = 0..365

        val DEFAULT = UiPreferences()

        val json: Json = Json {
            ignoreUnknownKeys = true
            encodeDefaults = true
            coerceInputValues = true
        }

        /** A file that does not parse, or comes from a newer schema, yields the defaults: nothing here is worth failing startup. */
        fun decode(raw: String): UiPreferences =
            runCatching { json.decodeFromJsonElement(serializer(), withAway(json.parseToJsonElement(raw).jsonObject)) }
                .getOrDefault(DEFAULT)
                .let { if (it.schemaVersion > CURRENT_SCHEMA) DEFAULT else it }

        /** [saved] with its [away] group, which older versions kept among the notification settings. */
        private fun withAway(saved: JsonObject): JsonObject {
            val old = saved["notifications"]
            return if ("away" in saved || old == null) saved else JsonObject(saved + ("away" to old))
        }
    }
}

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
    /** Whether [customDark] and [customLight] are used in place of the palettes the app ships; [theme] picks the half. */
    val customColours: Boolean = false,
    /** The colours changed from the shipped dark palette, `#RRGGBB` by `PaletteColour.key`. */
    val customDark: Map<String, String> = emptyMap(),
    /** As [customDark], for the light palette. */
    val customLight: Map<String, String> = emptyMap(),
    val messageDisplay: MessageDisplay = MessageDisplay.COZY,
    /** Width in dp of the room list; the user drags its edge to change it. */
    val sidebarWidth: Int = 300,
    /** Width in dp of the search, pinned and threads panels; the user drags the gutter beside them to change it. */
    val sidePanelWidth: Int = 340,
    /** What part of the pane the call takes beside its chat; the user drags the border between them to change it. */
    val callShare: Float = 2f / 3,
    /** Where the user dragged the small window of a call to. */
    val smallCallSpot: SmallCallSpot = SmallCallSpot(),
    /** Global interface scale in percent (75–200): applied via LocalDensity at the app root. */
    val uiZoom: Int = 100,
)

@Serializable
data class NotificationPrefs(
    /** Nothing notifies or rings on this device until the user switches it off. */
    val doNotDisturb: Boolean = false,
    val desktopNotifications: Boolean = true,
    val sound: Boolean = true,
    val showMentionBadges: Boolean = true,
    val notifyWhenFocused: Boolean = false,
    /**
     * How the node runs while the app is not on screen; only Android offers the choice
     * ([org.yapyap.gui.session.backgroundModeChoice]). A new install takes push; a file saved before push came keeps
     * its mode, since every saved file holds one.
     */
    val background: BackgroundMode = BackgroundMode.PUSH,
    /** Whether this phone stays quiet while the user is active on one of their desktops. Phone. */
    val quietWhileActiveOnPc: Boolean = true,
    /** Which messages alert on this phone. Phone. */
    val alertFor: AlertFor = AlertFor.ALL,
    /** Where a notification shows what a message says. Phone. */
    val messageText: MessageTextShown = MessageTextShown.ALWAYS,
    /**
     * Where a call rings when the user is active on another of their desktops. One set to "notify my phone: always"
     * never counts as active, since the phones are to alert whatever happens there.
     */
    val ringHere: RingHere = RingHere.ALWAYS,
    /**
     * Seconds a room's notification waits on a phone while the room's newest messages are still coming, since those may
     * turn out to be read already. No setting shows it. Phone.
     */
    val readCatchUpSeconds: Int = 10,
) {
    /** [readCatchUpSeconds] as a duration. */
    val readCatchUpWait: Duration get() = readCatchUpSeconds.coerceAtLeast(0).seconds
}

/**
 * When the user counts as away from this computer. Others see it, and messages then go to the user's phones. The fields
 * have the names they had in [NotificationPrefs] ([UiPreferences.decode]). Desktop.
 */
@Serializable
data class AwayPrefs(
    /** Minutes without input after which the user counts as away. */
    val awayAfterMinutes: Int = 2,
    /** Whether a locked screen counts as away at once. */
    val lockCountsAsAway: Boolean = true,
) {
    /** [awayAfterMinutes] as a duration; at least a minute, whatever the file says. */
    val awayAfter: Duration get() = awayAfterMinutes.coerceAtLeast(1).minutes
}

/** How the desktop app runs outside its window. */
@Serializable
data class DesktopPrefs(
    /** Whether closing the window hides it and leaves the app in the tray; where there is no tray it always quits. */
    val keepInTray: Boolean = true,
    /** Whether the user has been told, the first time they closed the window, that the app goes on in the tray. */
    val trayNoticeShown: Boolean = false,
    /** The screen a stream was last moved to, where its fullscreen opens; null for the app's own. */
    val streamScreen: String? = null,
)

@Serializable
enum class AlertFor {
    @SerialName("all")
    ALL,

    /** Only DMs and messages that mention the user. */
    @SerialName("direct_and_mentions")
    DIRECT_AND_MENTIONS,
}

@Serializable
enum class MessageTextShown {
    @SerialName("always")
    ALWAYS,

    @SerialName("not_on_lock_screen")
    NOT_ON_LOCK_SCREEN,

    @SerialName("never")
    NEVER,
}

@Serializable
enum class RingHere {
    @SerialName("always")
    ALWAYS,

    /** Unless the user is active on another of their desktops and not on this device. */
    @SerialName("unless_active_elsewhere")
    UNLESS_ACTIVE_ELSEWHERE,
}

@Serializable
enum class BackgroundMode {
    /**
     * As [PERIODIC], and a push from the network wakes the node to sync when a message or a call waits for it
     * (docs/modules/mobile/push-notifications.md). Until a push gateway or a UnifiedPush distributor is there to register
     * with, only the periodic sync wakes it.
     */
    @SerialName("push")
    PUSH,

    /** The node stops soon after the app leaves the screen and wakes every 15 to 45 minutes to sync. */
    @SerialName("periodic")
    PERIODIC,

    /** The node keeps running in a foreground service: messages arrive at once, at a battery cost. */
    @SerialName("always_on")
    ALWAYS_ON,
}

/**
 * How this device asks to be woken by push (docs/modules/mobile/push-notifications.md); only Android registers for push.
 *
 * @property preferredProjectId the Firebase project the user picked, used for FCM while any device offers it; null
 *   lets the app choose.
 * @property unifiedPushDistributor the package of the UnifiedPush distributor the user picked; null takes the
 *   system's default distributor, or the only one installed.
 */
@Serializable
data class PushPrefs(
    val provider: PushProviderChoice = PushProviderChoice.AUTO,
    val preferredProjectId: String? = null,
    val unifiedPushDistributor: String? = null,
)

@Serializable
enum class PushProviderChoice {
    /** FCM through a gateway of the network when this build and device have it and a gateway offers it, else UnifiedPush. */
    @SerialName("auto")
    AUTO,

    @SerialName("fcm")
    FCM,

    @SerialName("unified_push")
    UNIFIED_PUSH,

    /** No push: this device is woken by its own sync only. */
    @SerialName("off")
    OFF,
}

@Serializable
data class ChatPrefs(
    /** Whether Enter sends on the desktop. A phone has [touchSendWithEnter]: older versions saved this one there too, as true. */
    val sendWithEnter: Boolean = true,
    val touchSendWithEnter: Boolean = false,
    val showCharCount: Boolean = true,
    val timestamps24h: Boolean = true,
    /** Whether the composer shows formatted text as the chat will; its checkbox shows only while there is formatting. */
    val previewFormatting: Boolean = false,
    /** Minutes a chat says that it is still fetching its newest messages; the fetching goes on. No setting shows it. */
    val catchUpHintMinutes: Int = 2,
) {
    /** Whether Enter sends on this device, whose input is [touch] or not. */
    fun enterSends(touch: Boolean): Boolean = if (touch) touchSendWithEnter else sendWithEnter

    fun withEnterSends(touch: Boolean, sends: Boolean): ChatPrefs =
        if (touch) copy(touchSendWithEnter = sends) else copy(sendWithEnter = sends)

    /** [catchUpHintMinutes] as a duration. */
    val catchUpHintWindow: Duration get() = catchUpHintMinutes.coerceAtLeast(0).minutes
}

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
    fun isDismissed(messageKey: String, linkIndex: Int): Boolean = dismissalKey(messageKey, linkIndex) in dismissed

    /** Receiver-side embed dismissal (07-implementation-plan.md §7b). Appends the link's key, LRU-bounded. */
    fun withDismissed(messageKey: String, linkIndex: Int): EmbedPrefs {
        val key = dismissalKey(messageKey, linkIndex)
        val next = (listOf(key) + dismissed.filter { it != key }).take(DISMISSED_CAP)
        return copy(dismissed = next)
    }

    companion object {
        const val DISMISSED_CAP = 512

        /** The key a dismissed embed is stored under in [dismissed]. */
        fun dismissalKey(messageKey: String, linkIndex: Int): String = "$messageKey:$linkIndex"
    }
}

@Serializable
data class FilePrefs(
    /**
     * Files up to this size are attached with "Keep a copy" on; larger ones are referenced.
     * The GUI's own setting: it matches the core's `autoDownloadMaxBytes` default, never reads it.
     */
    val keepCopyMaxBytes: Long = 250L * 1024 * 1024,
)

/** What voice activity listens for (`VoiceGate.VoiceActivity`'s two checks). */
@Serializable
enum class VoiceDetection {
    @SerialName("voice")
    VOICE,

    @SerialName("loudness")
    LOUDNESS,

    @SerialName("both")
    BOTH,
}

/** When the microphone sends: when the voice is heard, or only while the push-to-talk key is held. */
@Serializable
enum class InputMode {
    @SerialName("voice_activity")
    VOICE_ACTIVITY,

    @SerialName("push_to_talk")
    PUSH_TO_TALK,
}

/**
 * Call audio settings (docs/modules/av/design.md §12.4.6): saved here, handed to the core at start and on every change.
 * Device ids are `MediaDeviceId.value`; null follows the system default.
 */
@Serializable
data class VoicePrefs(
    val inputDevice: String? = null,
    val outputDevice: String? = null,
    val echoCancellation: Boolean = true,
    val noiseSuppression: Boolean = true,
    val autoGainControl: Boolean = true,
    /** With [autoGainControl], brings a noisy, quiet microphone further up, and its noise with it. */
    val strongAutoGain: Boolean = false,
    /** What the microphone is amplified by on top of the automatic gain, 0 to [MAX_INPUT_GAIN]; 1 is as it is. */
    val inputGain: Double = 1.0,
    /** The most [userVolumes] and [streamVolumes] can be set to, in [VOLUME_LIMITS]. */
    val maxVolume: Double = VOLUME_LIMITS.start,
    /** Voice activity (the default) or push to talk; push to talk without [pushToTalkKey] set keeps the microphone open. */
    val inputMode: InputMode = InputMode.VOICE_ACTIVITY,
    /** `Key.keyCode` of the push-to-talk key. */
    val pushToTalkKey: Long? = null,
    /** What voice activity listens for: a voice, loudness past [loudnessThreshold], or both. */
    val voiceDetection: VoiceDetection = VoiceDetection.VOICE,
    /**
     * The loudness threshold as the slider's position, 0 to 1 on [loudnessLevel]'s decibel scale; 0 sends always.
     * Used when [voiceDetection] checks loudness.
     */
    val loudnessThreshold: Double = 0.5,
    /** `AccountId.id` of the accounts this user muted for themselves, on every device of theirs. */
    val mutedUsers: List<String> = emptyList(),
    /** `AccountId.id` → this user's playback volume for that account's voice, 0 to [maxVolume]; missing is 1 (as received). */
    val userVolumes: Map<String, Double> = emptyMap(),
    /** `AccountId.id` → this user's volume for that account's screen share sound, 0 to [maxVolume]; missing is 1. */
    val streamVolumes: Map<String, Double> = emptyMap(),
    /** `MediaDeviceId.value` of the chosen camera; null (or one no longer connected) takes the first camera. */
    val cameraDevice: String? = null,
    val cameraQuality: CameraQuality = CameraQuality.HD,
    /** The desktop sound a screen share carries: none, everything but YapYap, or the one app picked in the share dialog. */
    val streamAudio: StreamAudio = StreamAudio.ALL_EXCEPT_YAPYAP,
    /**
     * The largest video this device sends and receives, screens and cameras; the share dialog may pick another for one
     * share. Between two people the lower of their settings counts, here as for the frame rate and the data
     * (docs/modules/av/design.md §9.4).
     */
    val streamResolution: StreamResolution = StreamResolution.P1080,
    /** The highest frame rate of the video this device sends and receives, as [streamResolution] is its size. */
    val streamFrameRate: StreamFrameRate = StreamFrameRate.FPS_30,
    /** What a screen share keeps when it can't have both, used unless the share dialog picks the other. */
    val streamPriority: StreamPriority = StreamPriority.DETAIL,
    /** The codec preferred for camera video; AUTO is the GPU's (docs/modules/av/design.md §12.4.11). */
    val cameraCodec: CodecChoice = CodecChoice.AUTO,
    /** The codec preferred for screen shares; AUTO is the GPU's. */
    val screenCodec: CodecChoice = CodecChoice.AUTO,
    /**
     * The most video this device sends, and the most it receives, in megabits a second, one of [DATA_LIMITS]; null is no
     * limit. Saved under the name of the upload limit it grew out of, so that a limit set back then still holds.
     */
    @SerialName("uploadBudgetMbps")
    val dataLimitMbps: Double? = null,
    /** What each voice may use, this device's and the ones it hears; between two people the lower one counts. */
    val voiceData: VoiceData = VoiceData.FULL,
) {
    /** The screen share quality the share dialog starts at. */
    fun streamQuality(): StreamQuality = StreamQuality(streamResolution, streamFrameRate, streamPriority)

    /** The most video the core asks others for. */
    fun receiveLimit(): VideoLimit = VideoLimit(streamResolution.size, streamFrameRate.fps, dataLimit())

    /** What the camera is opened at: [cameraQuality], within [streamResolution] and [streamFrameRate]. */
    fun cameraFormat(): VideoFormat = cameraQuality.format.within(receiveLimit())

    private fun dataLimit(): Bitrate? = dataLimitMbps?.let { Bitrate((it * BITS_PER_MEGABIT).roundToLong().coerceAtLeast(1)) }

    /** The video the core is handed: the preferred codecs and the most it sends. */
    fun videoSettings(): VideoSettings = VideoSettings(
        cameraCodec = cameraCodec.codec,
        screenCodec = screenCodec.codec,
        uploadBudget = dataLimit(),
    )

    /**
     * When the microphone sends. Push to talk needs a key; without one it falls back to plain voice activity so the
     * microphone still works.
     */
    fun voiceGate(): VoiceGate = when {
        inputMode == InputMode.PUSH_TO_TALK && pushToTalkKey != null -> VoiceGate.PushToTalk
        inputMode == InputMode.PUSH_TO_TALK -> VoiceGate.VoiceActivity()
        else -> when (voiceDetection) {
            VoiceDetection.VOICE -> VoiceGate.VoiceActivity()
            VoiceDetection.LOUDNESS -> VoiceGate.VoiceActivity(
                voice = false,
                loudness = loudnessLevel(loudnessThreshold)
            )

            VoiceDetection.BOTH -> VoiceGate.VoiceActivity(voice = true, loudness = loudnessLevel(loudnessThreshold))
        }
    }

    /** Whether voice activity checks loudness, so its threshold (and a live level beside it) matters. */
    fun checksLoudness(): Boolean = inputMode == InputMode.VOICE_ACTIVITY && voiceDetection != VoiceDetection.VOICE

    fun autoGain(): AutoGain = when {
        !autoGainControl -> AutoGain.OFF
        strongAutoGain -> AutoGain.STRONG
        else -> AutoGain.NORMAL
    }

    fun withAutoGain(gain: AutoGain): VoicePrefs =
        copy(autoGainControl = gain != AutoGain.OFF, strongAutoGain = gain == AutoGain.STRONG)

    /** These settings with [max] as [maxVolume]; what was set louder comes down to it. */
    fun withMaxVolume(max: Double): VoicePrefs = copy(
        maxVolume = max,
        userVolumes = userVolumes.mapValues { (_, volume) -> volume.coerceAtMost(max) },
        streamVolumes = streamVolumes.mapValues { (_, volume) -> volume.coerceAtMost(max) },
    )

    /** The processing options the core opens the microphone with. */
    fun audioOptions(): AudioOptions = AudioOptions(echoCancellation, noiseSuppression, autoGain())
}

/** The largest frames of the video sent and received, saved by name; [SOURCE] keeps a screen's own size. */
@Serializable
enum class StreamResolution(val size: MediaSize?) {
    @SerialName("360p")
    P360(MediaSize(640, 360)),

    @SerialName("480p")
    P480(MediaSize(854, 480)),

    @SerialName("720p")
    P720(MediaSize(1280, 720)),

    @SerialName("1080p")
    P1080(MediaSize(1920, 1080)),

    @SerialName("1440p")
    P1440(MediaSize(2560, 1440)),

    @SerialName("source")
    SOURCE(null),
}

/** The highest frame rate of the video sent and received, saved by name; [SOURCE] is as often as a screen draws. */
@Serializable
enum class StreamFrameRate(val fps: Int?) {
    @SerialName("1")
    FPS_1(1),

    @SerialName("5")
    FPS_5(5),

    @SerialName("10")
    FPS_10(10),

    @SerialName("15")
    FPS_15(15),

    @SerialName("30")
    FPS_30(30),

    @SerialName("60")
    FPS_60(60),

    @SerialName("source")
    SOURCE(null),
}

/**
 * The data limits to choose from, in megabits a second. The lowest is about what libwebrtc pads a shared screen to, so
 * less would save nothing (docs/modules/av/design.md §9.4).
 */
val DATA_LIMITS = listOf(0.1, 0.2, 0.4, 0.8, 2.0, 4.0, 8.0, 16.0)

/** What a [mbps] limit comes to in megabytes an hour on the line at the most, rounded, as measured (docs/history/av/measurements.md). */
fun megabytesPerHour(mbps: Double): Int = (mbps * 500).roundToInt()

/**
 * What one voice may use while it speaks, saved by name: Opus at [kbps], and the [megabytesPerHour] that comes to on the
 * line, as measured (docs/history/av/measurements.md). Every one of them is easy to understand.
 */
@Serializable
enum class VoiceData(val kbps: Int, val megabytesPerHour: Int) {
    @SerialName("least")
    LEAST(kbps = 8, megabytesPerHour = 12),

    @SerialName("less")
    LESS(kbps = 16, megabytesPerHour = 15),

    @SerialName("full")
    FULL(kbps = 32, megabytesPerHour = 32);

    /** What each voice is held to; null for [FULL], which Opus takes by itself. */
    val limit: Bitrate? get() = if (this == FULL) null else Bitrate(kbps * 1_000L)
}

/** What a screen share keeps when the connection or the computer can't carry both, saved by name. */
@Serializable
enum class StreamPriority(val content: VideoContent) {
    /** A sharp picture, at fewer frames: text, a visual novel. */
    @SerialName("detail")
    DETAIL(VideoContent.DETAIL),

    /** Smooth movement, less sharp: a film, a fast game. */
    @SerialName("motion")
    MOTION(VideoContent.MOTION),
}

/** A screen share's size, frame rate and priority, as the share dialog picks them. */
data class StreamQuality(
    val resolution: StreamResolution,
    val frameRate: StreamFrameRate,
    val priority: StreamPriority,
) {
    /** The capture format the core opens the screen at. */
    fun format(): VideoFormat = VideoFormat(resolution.size, frameRate.fps ?: VideoFormat.MAX_FRAME_RATE)
}

/** A codec the settings prefer, saved by name; [AUTO] leaves the choice to the GPU (null). */
@Serializable
enum class CodecChoice(val codec: VideoCodec?) {
    @SerialName("auto")
    AUTO(null),

    @SerialName("vp8")
    VP8(VideoCodec.VP8),

    @SerialName("vp9")
    VP9(VideoCodec.VP9),

    @SerialName("h264")
    H264(VideoCodec.H264),

    @SerialName("av1")
    AV1(VideoCodec.AV1),
}

/**
 * The microphone level (0..1, linear as the core reports it) at slider [position] 0..1: [LOUDNESS_FLOOR_DB] to 0 dB,
 * so the quiet end, where speech and noise differ, gets most of the slider; 0 is no threshold at all.
 */
fun loudnessLevel(position: Double): Double =
    if (position <= 0.0) 0.0 else 10.0.pow(LOUDNESS_FLOOR_DB * (1.0 - position.coerceAtMost(1.0)) / 20.0)

/** The slider position 0..1 of microphone [level], [loudnessLevel]'s inverse; silence is 0. */
fun loudnessPosition(level: Double): Double =
    if (level <= 0.0) 0.0 else (1.0 - 20.0 * log10(level) / LOUDNESS_FLOOR_DB).coerceIn(0.0, 1.0)

/** The quietest level the loudness slider reaches, in dB below full scale. */
const val LOUDNESS_FLOOR_DB = -60.0

/** The most [VoicePrefs.inputGain] amplifies by. */
const val MAX_INPUT_GAIN = 5.0

/** What [VoicePrefs.maxVolume] can be: up to the loudest libwebrtc's mixer plays. */
val VOLUME_LIMITS: ClosedFloatingPointRange<Double> = 2.0..10.0

private const val BITS_PER_MEGABIT = 1_000_000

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

/** The camera's capture format, saved by name; the core opens the camera at [format]. */
@Serializable
enum class CameraQuality(val format: VideoFormat) {
    @SerialName("sd")
    SD(VideoFormat.CAMERA_360P),

    @SerialName("hd")
    HD(VideoFormat.CAMERA_720P),
}

/** A [ReadPosition] in the preferences file, its message ids as strings. */
@Serializable
data class AlertedPosition(
    val tips: List<String> = emptyList(),
    val partial: List<String> = emptyList(),
    val holes: List<String> = emptyList(),
) {
    fun toPosition(): ReadPosition = ReadPosition(ids(tips), ids(partial), ids(holes))

    private fun ids(texts: List<String>): Set<MessageId> = texts.map { MessageId(Uuid.parse(it)) }.toSet()

    companion object {
        fun of(position: ReadPosition): AlertedPosition =
            AlertedPosition(texts(position.tips), texts(position.partial), texts(position.holes))

        private fun texts(ids: Set<MessageId>): List<String> = ids.map { it.value.toString() }
    }
}
