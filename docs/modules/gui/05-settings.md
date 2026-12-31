# 05 — Settings

There are **two independent settings systems**. Keep them apart; do not pour one into the other.

|               | GUI settings                                        | Backend / network settings    |
|---------------|-----------------------------------------------------|-------------------------------|
| Owner         | `composeApp`                                        | `core` (`ConfigService`)      |
| Content       | appearance, notifications, chat behaviour, keybinds | router/sync tuning, retention |
| Storage       | local UI prefs file                                 | `userSettings.toml` (the user's values) + `state.toml` (the network's, cached) |
| Audience      | every user                                          | operators / advanced          |
| Changes       | instant, no restart                                 | validated, may be rejected    |
| Section in UI | most of the settings modal                          | **Network → Advanced**        |

The GUI **must not** hard-code values that core already exposes (e.g. max message size comes from
`messaging.maxTextMessageBytes`, not a constant).

---

## 1. UI preference store

Define one immutable model and one writer:

```kotlin
@Serializable
data class UiPreferences(
    val appearance: AppearancePrefs = AppearancePrefs(),
    val notifications: NotificationPrefs = NotificationPrefs(),
    val chat: ChatPrefs = ChatPrefs(),
    val layout: LayoutPrefs = LayoutPrefs(),
    val schemaVersion: Int = 1,
)
```

- Persist as JSON in the platform data dir (`dataDirectory/ui-prefs.json`).
- Write debounced (250 ms) on change; read once at startup before first frame.
- Unknown keys survive a round-trip (use `ignoreUnknownKeys` + keep raw map) so downgrades don't
  wipe settings.
- `schemaVersion` gates migrations. v1 is the only version; add a migration function now so the
  shape exists.

Expose it as `StateFlow<UiPreferences>` from a `UiPreferencesController` in the composition root.
Components read individual fields; only the settings screens write.

---

## 2. Discord's catalogue → what we adopt

| Discord section                                                | State                                               | What we ship                                                                                               |
|----------------------------------------------------------------|-----------------------------------------------------|------------------------------------------------------------------------------------------------------------|
| My Account                                                     | **ready**                                           | Read-only identity: name, account ID (copyable), role, recovery-key status, devices.                       |
| Profiles                                                       | **stub**                                            | Profile editor page (W30) with avatar/banner slots and disabled fields + `Soon`.                           |
| Privacy & Safety                                               | **stub**                                            | Blocked list + "who can message me" rows, all `Soon`.                                                      |
| Authorized Apps / Connections                                  | **out**                                             | No OAuth / third-party platform.                                                                           |
| Devices                                                        | **ready**                                           | Real: `identity` + `account`.                                                                              |
| Family Centre / Nitro / Boost / Subscriptions / Gift / Billing | **out**                                             | Commerce does not exist. Do not stub.                                                                      |
| Voice & Video                                                  | **ready (audio)**                                   | Voice & Video (§3.4a): devices, processing, push-to-talk, mic test, camera and its preview.    |
| Notifications                                                  | **ready + stub**                                    | Local notifications are real (per room; a burst alerts once and later messages update silently), and so are the phone's push settings (§3.2); sounds settings are stubs. |
| Keybinds                                                       | **ready (read-only)** + **stub** for customisation. |
| Windows / Linux Settings                                       | **ready** (desktop)                                 | This computer (§3.2a): keep running in the tray, start with the computer.                                  |
| Language & Time                                                | **partial**                                         | Time format is real; language row is a stub.                                                               |
| Appearance                                                     | **mostly ready**                                    | Theme, custom palettes, density, message display, text size, motion are real.   |
| Accessibility                                                  | **merged into Appearance**                          | Reduce motion, high contrast, saturation, link underline are real.                                         |
| Text & Images                                                  | **ready** (desktop)                                 | Embed toggle, cache size and retention, previews per message, keep-a-copy size, clear cache.               |
| Advanced                                                       | **ready**                                           | Updates (check now, beta versions; on Fedora, updating with the system: `../updates.md` §4), data dir, save the log, log level, icon credit, reset. The start-up failure and reset screens offer the log too. |

---

## 3. The sections we ship

### 3.1 Account

| Row          | Control                             | Source                              |
|--------------|-------------------------------------|-------------------------------------|
| Display name | text (disabled)                     | `identity.localAccount.displayName` |
| Account ID   | mono text + copy button             | `AccountView.accountId`             |
| Network role | chip (`Owner` / `Admin` / `Member`) | `AccountView.role`                  |
| Recovery key | status + `Show instructions`        | local flag from setup               |
| This device  | type + last seen                    | `DeviceView`                        |

No editable fields — changing identity is a network event, not a setting.

### 3.2 Notifications

| Row                               | Control | Default                                             |
|-----------------------------------|---------|-----------------------------------------------------|
| Do not disturb                    | switch  | off                                                 |
| Desktop notifications             | switch  | on                                                  |
| Notification sound                | switch  | on                                                  |
| Show unread badges                | switch  | on                                                  |
| Show mention badges               | switch  | on; counts unread mentions on rooms, spaces, inbox  |
| Notify when the window is focused | switch  | off                                                 |
| Taskbar / dock badge              | switch  | on (desktop only)                                   |
| In the background                 | chips   | Push (Android only; Periodic, Always on the others) |
| Ring here for calls               | chips   | Always (or: unless I'm active on another PC)        |
| Notify my phone                   | chips   | When I'm away (desktop; a core setting)             |
| Send unread messages when I quit  | switch  | off (desktop; a core setting)                       |
| Away after                        | chips   | 2 min (desktop; 1, 5, 10)                           |
| Locking the screen counts as away | switch  | on (desktop)                                        |
| Quiet while I'm active on a PC    | switch  | on (phone)                                          |
| Alert me for                      | chips   | All messages (phone; DMs and mentions)              |
| Show message text                 | chips   | Always (phone; Not on the lock screen, Never)       |

**Taskbar / dock badge** is text on the Dock icon on macOS and a picture on the window's taskbar button on Windows
(`JvmTaskbarBadge`); Linux desktops offer none.

**Do not disturb** stops every notification of this device and the ringing of calls until it is switched off; the other
settings keep their values. Unread counts and badges go on, and a call can still be joined from its room. What came
meanwhile is not notified of afterwards. No other device learns of it, so a desktop still wakes the user's phones.

**Notification sound** also covers a call ringing in the app; Android's call notification sounds as its channel is set. The
dialing tone a caller hears is part of the call and always plays ([`../av/design.md`](../av/design.md) §5).

**Desktop notifications** raises a system notification for a new message while nobody watches the window: it is
minimized, hidden, behind another window or on another workspace (`WindowFocus`), or the user is away. A message that
comes while the window is watched counts as seen, unless *Notify when the window is focused* is on. Off, nothing is
raised and no sound plays. Each room has one notification: a burst updates it silently, and a later message closes it and
raises a new one, since a desktop shows no popup for a replaced one. A click on it opens the window on the room (Linux; on
Windows a balloon opens the window as it was). On Wayland the window comes forward only with the token the click brings,
which `WaylandActivation` hands to the desktop. Linux gets them over D-Bus (`org.freedesktop.Notifications`), Windows and
macOS as a tray balloon. The balloon is raised past AWT (`SilentBalloon.kt`), whose own always comes with the system's
sound, on top of the bundled one. macOS shows them only
once the user allows them; the tray icon is added at the start, so that it asks then and not with the first message.

On Android the pane starts with a notice while the system blocks the app's notifications (`BlockedNotificationsRow`), and a
button that opens Android's screen for them: Android stops showing its permission dialog after two refusals.

The desktop rows show where the session has an `InputMonitor`, the phone rows where `Capabilities.pushNotifications` is
set. What they do is in [`../mobile/push-notifications.md`](../mobile/push-notifications.md) §3.3 and §5. *Not on the lock
screen* replaces the text of a message that comes while the phone is locked or its screen is off; one shown before the lock keeps its text
unless Android hides sensitive content.

**In the background** (`NotificationPrefs.background`, shown where `backgroundModeChoice()` is true: Android) is
how the node runs while the app is off screen. *Always on* keeps it in a foreground service; *Periodic* stops it a
while after the app leaves the screen, once it is idle, and boots it every 15 to 45 minutes until it is idle (WorkManager and
JobScheduler's batching; less often in Doze). See [`../mobile/plan.md`](../mobile/plan.md) Phase 4. *Push* is
Periodic plus a push wake when a message or a call comes ([`../mobile/push-notifications.md`](../mobile/push-notifications.md)).

While it is *Push*, the pane adds the push rows (`PushWakeRows`, where `Capabilities.pushNotifications` is set:
Android):

| Row                 | Control                                   | Source                                                          |
|---------------------|-------------------------------------------|-----------------------------------------------------------------|
| Push wakes          | status text                               | `AndroidPushManager.status`, the endpoint's host                |
| Push method         | chips: Automatic / FCM / UnifiedPush      | `PushPrefs.provider`; play build only                           |
| Firebase project    | radio list: Automatic + each project      | `PushPrefs.preferredProjectId`, `push.gateways`; FCM only       |
| UnifiedPush app     | radio list: Automatic + each distributor  | `PushPrefs.unifiedPushDistributor`, the installed distributors  |
| Start at once…      | `Allow` (battery exemption request)       | shown while UnifiedPush may be used and the app isn't exempt    |

### 3.2a This computer

How the app runs outside its window; shown where there is a `DesktopIntegration` (the desktop, not with `--standalone`).

| Row                      | Control | Default |
|--------------------------|---------|---------|
| Keep running in the tray | switch  | on      |
| Start with the computer  | switch  | off     |

*Start with the computer* is no preference of ours: the switch shows and changes the system's own list (`Autostart`,
`SystemAutostart`), so a change in the system's settings shows here. It starts the installed app with `--hidden`; it is
left out where there is nothing to start again (`gradlew run`, a start with `--data-dir`, a macOS app still on its disk
image).

| System  | The entry                                                                                              |
|---------|--------------------------------------------------------------------------------------------------------|
| Linux   | `~/.config/autostart/yapyap-YapYap.desktop`; `Hidden` or GNOME's own key in it switches it off           |
| Windows | `YapYap` in the user's `Run` key; Task Manager's Startup page switches it off under `StartupApproved`    |
| macOS   | the launch agent `~/Library/LaunchAgents/org.yapyap.YapYap.plist`, which opens the app through Launch Services. macOS tells no app when the user switches it off under Login Items, so the switch stays on then. |

Where the desktop shows no tray icons *Keep running in the tray* is off and disabled, and its text says that closing quits
([`10-windows.md`](10-windows.md) §0.1).

### 3.3 Chat

| Row                  | Control                       | Default    |
|----------------------|-------------------------------|------------|
| Send with Enter      | switch (off = Ctrl/Cmd+Enter; on a phone a new line) | on; phone off |
| Show character count | switch                        | on         |
| Font size            | slider 14–20 → `body` scale   | 16         |
| UI zoom              | slider 80–150 %               | 100        |
| Timestamps           | dropdown: 12h / 24h           | 24h        |
| Reduce motion        | switch                        | follows OS |

### 3.4 Appearance

| Row                                              | Control                                                | Default       | Alpha?                                    |
|--------------------------------------------------|--------------------------------------------------------|---------------|-------------------------------------------|
| Theme                                            | swatches: Dark / Light / Custom dark / Custom light    | Dark          | yes                                       |
| Follow the system                                | switch: between the dark and light of the chosen kind  | off           | yes                                       |
| Custom palette (shown for a custom theme)        | 7 colours in a picker, from the shipped palette        | none changed  | yes; the rest derives (`CustomPalette.kt`) |
| Density                                          | segmented: Default / Compact                           | Default       | yes                                       |
| Chat message display                             | segmented: Cozy / Compact                              | Cozy          | yes                                       |
| Space between message groups                     | slider 0–24                                            | 16            | yes                                       |
| Text size in chat                                | slider 12–20                                           | 16            | yes                                       |
| Always underline links                           | switch                                                 | off           | yes                                       |
| Show on/off indicators (status dots)             | switch                                                 | on            | yes                                       |
| Enable reduced motion                            | switch                                                 | follows OS    | yes                                       |
| Enable high contrast                             | switch                                                 | off           | yes                                       |
| Saturation                                       | slider 0–100 %                                         | 100           | yes                                       |
| Show member list by default                      | switch (≥ 1024 dp only)                                | on for groups | yes                                       |
| Sidebar width                                    | no row: drag the room list's right edge, 240–360       | 300           | yes                                       |
| Show user avatars                                | switch                                                 | on            | **gated** — avatars are generated for now |
| Show emoji reactions                             | switch                                                 | on            | gated (no reactions yet)                  |
| Show embeds and link previews                    | switch                                                 | on            | gated                                     |
| Show spoiler content                             | switch                                                 | off           | gated                                     |
| Open threads in split view                       | switch                                                 | off           | gated                                     |
| Preview (the composer's own checkbox)            | checkbox, only while the text has formatting           | off           | yes; remembered, no settings row          |
| Convert emoticons to emoji                       | switch                                                 | on            | gated                                     |

Rows marked **stub** render with the `Soon` chip (`03-ux-patterns.md` §8.1) and answer with the
"coming in a later build" toast. They are visible on purpose: the settings page should look stable
as features land, not grow a new row every sprint.

### 3.4a Voice & Video

Shown only with the `voice` capability. Saved in `UiPreferences.voice` (`VoicePrefs`); `CallController` hands
every value to the core at start and on each change (docs/modules/av/design.md §12.4.6), so the pane only writes
preferences.

| Row                    | Control                                                   | Default         |
|------------------------|-----------------------------------------------------------|-----------------|
| Input device           | picker: System default + the connected microphones        | System default  |
| Input gain             | slider: 0 to 500 %, 100 % in the middle; applies at once  | 100 %           |
| Output device          | picker: System default + the connected speakers           | System default  |
| Maximum volume         | slider: 200 to 1000 %, for people and streams alike       | 200 %           |
| Voice data             | chips: 12 / 15 / 32 MB/h (8 / 16 / 32 kbps)               | 32 MB/h         |
| Echo cancellation      | switch                                                    | on              |
| Noise suppression      | switch                                                    | on              |
| Automatic gain control | chips: Off / Normal / Strong (no Strong on phones)        | Normal          |
| Input mode             | chips: Voice activity / Push to talk                      | Voice activity  |
| Detect speech by       | chips: Voice / Loudness / Both (voice activity)           | Voice           |
| Loudness threshold     | slider on a dB scale over the live level (Loudness, Both) | middle (−30 dB) |
| Push-to-talk key       | press-a-key capture (Esc or a second click cancels)       | none            |
| Desktop shortcut       | the key the desktop bound, Change… (Wayland only)         | —               |
| Mic test               | Let's check / Stop: level meter, play back my voice       | off             |
| Camera                 | picker: the connected cameras                             | first camera    |
| Camera quality         | chips: 360p / 720p                                        | 720p            |
| Test video             | Test video / Stop: a mirrored preview                     | off             |
| Resolution             | chips: 360p / 480p / 720p / 1080p / 1440p / Source        | 1080p           |
| Frame rate             | chips: 1 / 5 / 10 / 15 / 30 / 60 / Source fps             | 30 fps          |
| Data                   | chips: 50 to 8000 MB/h (0.1 to 16 Mbps) / No limit        | No limit        |
| Screen share priority  | chips: Detail / Motion                                    | Detail          |
| Camera / Screen codec  | chips: Automatic / VP8 / VP9 / H.264 / AV1 (advanced)     | Automatic       |

Resolution, frame rate and data are the section "Video quality and data": the user's own limits for every camera and screen
in both directions. Between two people the lower one counts ([`av/design.md`](../av/design.md) §9.4; what each costs is in the
[measurements](../../history/av/measurements.md)), so nobody sets anything for somebody else. Data is per direction, for all
video together. The choices for one share are in the share dialog, which starts at these.

Voice data is the same kind of setting for voices: the user's own limit for each voice they send and hear, the lower of two
people's counting. It is above the camera's settings, so a platform without video has it too.

A saved device that is not connected shows as "Not connected" and stays saved; the core plays and records on the
system default meanwhile. Push-to-talk needs a key and, in a call, hears it wherever focus is: on Wayland through
the portal's global shortcuts, where the desktop holds the key (ours is its suggestion, confirmed in the desktop's
dialog on the first call, and Change… opens its settings); elsewhere through a global keyboard hook (JNativeHook;
macOS asks for the Accessibility permission). The hook is in only while in a call with push-to-talk on. Where neither
works it hears the key in this window only (the key is not consumed; leaving the window releases it). Per-user mute
lives on a person's tile (right-click) and in the call's tray, saved
as `VoicePrefs.mutedUsers`. The camera button in a call opens the saved camera (or the first connected one) at
the saved quality and publishes it; the call view watches the cameras it shows
([`12-call-screen.md`](12-call-screen.md)), and our own camera shows mirrored.

### 3.5 Keybinds

Read-only table (action, binding), with a note "Custom keybinds are coming". Sorted by action.
Derived from the shortcut table in `03` §3.1.

### 3.6 Advanced

| Row              | Control                                                          |
|------------------|------------------------------------------------------------------|
| Data directory   | path (selectable) + `Open folder`                                |
| Log level        | dropdown (Info / Debug / Warn / Error)                           |
| Copy diagnostics | button → toast                                                   |
| Reset app        | danger button (type-to-confirm, calls `resetApp()` when allowed) |

`Reset app` is only enabled in `ResetRequired`, `Stopped`, `Failed`, or `SetupRequired` —
see `docs/modules/gui-api.md`.

### 3.7 Network (backend settings)

Split into three sub-pages:

1. **Members** — admin roster (see `04` S9).
2. **Devices** — self-service devices/account.
3. **Services** — desktop only (`Capabilities.hostsServices`): what this device hosts for its network, kept in
   `services.toml` in the data directory (`runtime.hosting`). While that file can't be read the pane says so, shows what it last
   said and offers no change.
   - *Push gateway:* whether this device wakes the network's phones through Firebase, what it forwarded and its last
     failure; set up through a form (the four public identifiers, filled in by hand or from `google-services.json`, and
     the service-account key, pasted or picked), which Google checks on saving. Forwarding UnifiedPush is the "Wake
     UnifiedPush phones" switch in Advanced ([`../mobile/push-notifications.md`](../mobile/push-notifications.md) §2).
   - *TURN server:* its addresses, username and password ([`../headless/plan.md`](../headless/plan.md) §9.2). What the
     network's devices offer is listed in Advanced.
   - Removing either confirms first.
4. **Advanced** — the generic renderer below.

---

## 4. Backend settings renderer

`config.settings: StateFlow<List<Setting>>` is already a display model. Render it directly —
no bespoke UI per field.

```kotlin
when (setting) {
    is ToggleSetting -> SwitchRow(setting.title, setting.description, setting.value) {
        scope.launch { config.update(setting.id, ConfigValue.Toggle(it)) }
    }
    is NumberSetting -> StepperRow(..., min = setting.min, max = setting.max, unit = setting.unit)
    is PeriodSetting -> DurationRow(...)   // humanised: "30s", "5m", "2h"
    is TextSetting   -> TextRow(..., isSecret = setting.isSecret)
}
```

Rules:

- Group rows by `setting.group`; render the group name as a `heading/xs` section label.
- `setByNetwork == true` → the network's policy sets the value: add the note "Set by your network". Every network
  field is read-only here (`editable` is false), set by the policy or not (docs/modules/updates.md §1.5).
- Validation is the backend's job: show `UpdateResult` failures as an inline error under the row,
  keep the previous value.
- Period values accept `30s`, `5m`, `2h`, `7d`; show a small format hint.
- Never cache settings in GUI state — always render the flow.

Because core only exposes a handful of fields today, this page will be short. That is fine: the
renderer is the deliverable, not the number of rows.

---

## 5. Settings UI mechanics

- **Live apply.** No Save/Cancel. Each change writes immediately and optimistically; on failure,
  revert and toast.
- **Search.** The nav starts with a text field that looks like a section. Typing shows every row with all the words in
  its title or description, *Advanced* included, under the name of its section, and the sections whose own name matches
  (Devices, Files and Members only that way). The results take the pane's place, on a Compact window the nav list's.
  They are the panes' own rows (`SearchableRow`, which `SettingsRow` and the others are built on), so their controls
  work in place. A click on a row's text opens its section with the row at the same height in the window, as near as the
  pane's ends allow, and highlights it for 3 seconds. The query stays: a click on the field, or back on a Compact window,
  shows the results again. A row that opens the microphone or the camera (`needsItsPage`) only says that it works on its
  own page. Whatever else a pane draws goes in `OutsideSearch`, or it would show among the results.
- **Deep links.** `openSettings(section, subPage)` so other screens can jump to, e.g., Network →
  Devices.
- **Unsaved state.** None. The close `×` never warns.
- **Keyboard.** `Esc` closes the whole modal (not just the sub-page); `←/→` switch sub-pages.
- **Responsive.** Compact: nav becomes a full-width list, tapping a section pushes the content pane
  with a back arrow; there is no split view.

---

## 6. Captured reference: every row Discord ships

Exported from the live client into [`data/discord-settings-panes.json`](data/discord-settings-panes.json)
(labels + descriptions) and [`data/discord-settings-nav.json`](data/discord-settings-nav.json) (nav
structure). Use it as the checklist for "as configurable as Discord", not as a spec — most rows are
about features YapYap doesn't have.

**Nav (account settings):** Account · Data & Privacy · Messaging Permissions · Notifications / **Billing** (Nitro,
Server Boost, Subscriptions, Gift Inventory, Billing) / **Experience**
(Voice & Video, Appearance, Accessibility, System, Language & Time) / **Games & Apps**
(Activity Privacy, Connected Apps) / Developer · Log Out.

`Appearance` has sub-pages: Theme, App Icon, Messages, Chat Box, Search, Streamer Mode.

Rows worth knowing about (verbatim labels):

- *Appearance → Messages*: "Show embeds and link previews", "Show emoji reactions",
  "Show spoiler content", "Open threads in split view", "Show user avatars",
  "Preview emojis, mentions and markdown syntax as you type",
  "Automatically convert emoticons in your messages to emojis".
- *Accessibility*: "Text size in chat", "UI Density", "Chat Message Display",
  "Space Between Message Groups", "Saturation", "Enable High Contrast Mode", "Role Colours",
  "Enable Reduced Motion", "Always underline links" — with a live **message preview** above the
  controls so the effect is visible without leaving settings.
- *Notifications*: "Enable Desktop Notifications", per-event switches, "Enable Unread Message
  Badge", sound pack + per-sound toggles, "Disable All Notification Sounds", email rows.
- *Voice & Video*: device pickers, input/output volume, input profile, input sensitivity, noise
  suppression, echo cancellation, push-to-talk, automatic gain control, stream previews.

Two UX details worth copying regardless of feature set:

1. **Live preview.** Accessibility renders a real message row that updates as you drag sliders.
   Do this for density, text size and theme.
2. **"Related Settings" links** at the bottom of a pane, jumping to the neighbouring section.
   Cheap to build, and it removes dead ends.
