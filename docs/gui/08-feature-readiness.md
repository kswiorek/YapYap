# 08 — Feature readiness: ready, stub, out

YapYap is **early alpha** for a product whose target is "Discord, self-hosted". Almost every Discord
feature is going to exist eventually. So the GUI is not allowed to simply omit them — an app that
keeps changing shape as features land is worse than one that always had the shelf.

Three states, applied consistently:

| State     | Meaning                                                                                                   | What the GUI does                                                                                       |
|-----------|-----------------------------------------------------------------------------------------------------------|---------------------------------------------------------------------------------------------------------|
| **READY** | The runtime backs it today.                                                                               | Render it for real.                                                                                     |
| **STUB**  | UX is designed and planned; the backend isn't there yet.                                                  | Render the **final chrome** with placeholder content and a `Soon` badge. Reachable, not broken-looking. |
| **OUT**   | No plan: contradicts the product model (centralised commerce/discovery) or is replaced by something else. | Don't build it, don't stub it.                                                                          |

Rules for a stub:

1. **Same layout as the finished feature.** If the real page will have tabs, the stub has tabs.
2. **No fake data.** No invented friends, channels, unread counts or "online" users. Placeholder
   text only.
3. **No dead controls.** Buttons that can't work are either absent or carry the `Soon` chip and
   explain themselves when activated (`03-ux-patterns.md` §8).
4. **One flag per feature.** Everything is gated on `Capabilities` (§4), so flipping it to `true`
   should reveal the real implementation rather than require a rewrite.

---

## 1. Capability model

```kotlin
@Immutable
data class Capabilities(
    // READY today
    val roomChat: Boolean = true,
    val typing: Boolean = true,
    val attachmentCards: Boolean = true,
    val mentions: Boolean = true,
    val attachments: Boolean = true,
    val embeds: Boolean = true,
    val inlinePreviews: Boolean = true,
    val replies: Boolean = true,
    val threads: Boolean = true,
    val search: Boolean = true,
    val reactions: Boolean = true,
    val pins: Boolean = true,
    // STUB today
    val gifs: Boolean = false,
    val stickers: Boolean = false,
    val customEmoji: Boolean = false,
    val messageEditing: Boolean = false,
    val messageDeletion: Boolean = false,
    val friends: Boolean = false,
    val guilds: Boolean = false,
    val categories: Boolean = false,
    val voice: Boolean = false,
    val video: Boolean = false,
    val screenShare: Boolean = false,
    val richPresence: Boolean = false,
    val statusMessage: Boolean = false,
    val multipleAccounts: Boolean = false,
    val lightTheme: Boolean = false,
    val customKeybinds: Boolean = false,
    val pushNotifications: Boolean = false,
    val localisation: Boolean = false,
)
```

Defaults reflect **today**; screens read the flag and choose `RealThing()` vs `StubPage()`. The app takes them from
`platformCapabilities()`: the desktop's are the defaults; Android and iOS turn `video` and `screenShare` off, and
`voiceDetection` (their WebRTC libraries have no voice detector, so the voice settings offer none).

---

## 2. Readiness matrix

### Identity & presentation

| Feature                                        | State     | Alpha behaviour                                                            | Stub content                                              | Seam                                            |
|------------------------------------------------|-----------|----------------------------------------------------------------------------|-----------------------------------------------------------|-------------------------------------------------|
| Avatars (view)                                 | **STUB**  | Deterministic gradient + initials, correct circle/ring/status-dot geometry | — (already looks final)                                   | `AvatarSource`: `Generated(id)` → `Remote(url)` |
| Avatar upload / crop                           | **STUB**  | —                                                                          | "Change avatar" row in profile edit, `Soon` chip          | `ProfileEditor`                                 |
| Banners                                        | **STUB**  | Deterministic gradient, 105 dp, same crop                                  | —                                                         | `BannerSource`                                  |
| Display name / handle                          | **READY** | Read-only from chain                                                       | —                                                         | `AccountView`                                   |
| Profile editing (bio, pronouns, links, badges) | **STUB**  | Profile popout shows the sections with placeholder lines                   | "Edit profile" opens a page with disabled fields + `Soon` | Section list, not fixed layout                  |
| Badges                                         | **STUB**  | One "Alpha" chip only                                                      | Empty badge row                                           | `badges: List<Badge>`                           |
| Multiple accounts                              | **STUB**  | Rail top slot exists, single account                                       | "Add another account" item with `Soon`                    | Rail slot                                       |

### Messages

| Feature                       | State               | Alpha behaviour                                                                                                                                                                                                 | Stub content                    | Seam                                                |
|-------------------------------|---------------------|-----------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|---------------------------------|-----------------------------------------------------|
| Text                          | **READY**           | Links + inline code; parser is minimal                                                                                                                                                                          | —                               | `MessageBody`                                       |
| Attachment card               | **READY**           | Name, size, icon, state; download, open, save a copy                                                                                                                                                            | —                               | `AttachmentView`                                    |
| Attachment send/download      | **READY** (desktop, Android) | Picker, drop and paste send; Android: the system picker and other apps' share sheets; cards download and open        | —                                      | `FileTransferService`           |
| Inline previews (image/video) | **READY** (desktop, Android) | Images and GIFs inline (GIFs animate), videos with a light player; lightbox; on touch a long-press opens and saves   | —                                      | `AttachmentView`, `Lightbox`    |
| Reactions                     | **READY**           | Chips under a message (emoji, count, who in the tooltip; yours highlighted); a click toggles yours; the toolbar and menu (on touch the long-press sheet) open the emoji picker (a sheet on Compact); changes are debounced ~3 s and only the net change is published | —                               | `ReactionChips`, `MarkController`                   |
| Replies                       | **READY**                   | Reply from the toolbar or menu (on touch the long-press sheet); quoted preview above the message                     | —                                      | `Message.replyTo`               |
| Threads                       | **READY**           | Thread chip under the root; W27 panel lists and opens threads                                                                                                                                                   | —                               | `openThread`, `threads`                             |
| Edits / deletes               | **STUB**            | `Edit`/`Delete` menu items with `Soon`                                                                                                                                                                          | —                               | sealed `MessageDisplayItem`                         |
| Pins                          | **READY**           | Admins and owners pin and unpin from the message menu (debounced like reactions); the header thumbtack opens the W26 panel, which lists the pinned messages and jumps to one                                    | —                               | `MarkController`, `PinnedController`, `PinnedPanel` |
| Search                        | **READY**           | Header search field opens the W20 panel; pages the whole history of this room or all rooms, newest first, full messages with matches highlighted; a hit opens around the message in its room or thread          | —                               | `search`, `SearchController`, `SearchPanel`         |
| Mentions                      | **READY**           | Id-based pills; `@`/`#` autocomplete in the composer; highlight and dot                                                                                                                                         | —                               | `MentionMatcher`                                    |
| GIFs / stickers               | **STUB**            | Composer buttons hidden until the popout stubs exist                                                                                                                                                            | Stub popouts W19 sibling tabs   | Picker tabs                                         |
| Custom emoji                  | **STUB**            | Unicode emoji picker and `:shortcode:` completion; no server emoji                                                                                                                                              | Second tab "Server" with `Soon` | Picker tabs                                         |
| Embeds / link previews        | **READY** (desktop)         | Linked images and OG cards under the message; per-embed hide (on touch the message's, from its sheet)                | —                                      | `EmbedRenderer`                 |

### Presence & social

| Feature                               | State               | Alpha behaviour                                                   | Stub content                         | Seam                            |
|---------------------------------------|---------------------|-------------------------------------------------------------------|--------------------------------------|---------------------------------|
| Presence (online/offline/unknown)     | **READY**           | Real                                                              | —                                    | `AvailabilityLabel`             |
| Idle / DND / custom status / activity | **STUB**            | Dot renders only the three real states; status line says "Online" | Status picker lists them with `Soon` | Enum mapping in one place       |
| Typing                                | **READY**           | Real                                                              | —                                    | —                               |
| Unread / read state                   | **STUB** (local)    | Local `lastReadAt`, dot only                                      | —                                    | `ReadStateStore` → remote later |
| Mention badges                        | **STUB**            | Badge slot exists, always 0                                       | —                                    | `RoomRow(mentionCount)`         |
| Friends                               | **STUB**            | Rail/menu entry opens W24                                         | Stub page with the real 4 tabs       | `FriendsService`                |
| Add friend / requests                 | **STUB**            | Tab exists inside W24                                             | Empty state + `Soon` input           | `FriendsService`                |
| Blocking                              | **STUB**            | Member menu item with `Soon`                                      | —                                    | `ModerationService`             |
| Notifications (desktop)               | **READY**           | Local desktop notifications                                       | —                                    | `NotificationSink`              |
| Notifications (Android)               | **READY**           | One per room on the Messages channel (a burst alerts once, later messages update silently); a tap opens the room | — | `AndroidNotificationSink`, `MessageNotifier` |
| Calls (Android)                       | **READY**           | Voice: the output picked beside the call controls (phone, speaker, headset, Bluetooth); a long-press on a participant gives mute and volume; a ringing call notification (Answer, Decline) while the app is off screen and a self-managed Telecom account for system surfaces/cellular hold; the call goes on with the screen off | — | `AndroidCallSink`, `AndroidTelecom`, `AudioOutputControl` |
| Invite QR code / scanning (Android)   | **READY**           | Invite overlay shows the base64 invite as a 280 dp QR code (error correction M); Android's Scan button decodes an invite with the camera (paste still works when no camera/permission) | — | `InviteQr`, `QrScanner` |
| Background mode (Android)             | **READY**           | Push (a wake runs an expedited job), periodic (WorkManager sync every 15 to 45 min) or always on (node service) | Notifications → "In the background" | `BackgroundRunner`, `backgroundModeChoice()` |
| Notifications (push)                  | **READY**           | Android: the push background mode and its rows (method, Firebase project, UnifiedPush app); desktop: Settings → Push gateway | — | `runtime.push`, `AndroidPushManager` |
| Notification sounds                   | **READY**           | Desktop: bundled chime (libnotify replaces per room and suppress-sound); Android: the channel's sound, silenced by the switch | — | `NotificationSound`, `silent` |

### Structure

| Feature                            | State              | Alpha behaviour                                                                                                   | Stub content                                     | Seam                                      |
|------------------------------------|--------------------|-------------------------------------------------------------------------------------------------------------------|--------------------------------------------------|-------------------------------------------|
| Rooms (flat list)                  | **READY**          | Real                                                                                                              | —                                                | `RoomListModel`                           |
| Servers / guilds                   | **STUB**           | Rail shows one network icon; no server switching                                                                  | "Add a server" item with `Soon`; W25 page exists | `Grouping` function                       |
| Categories                         | **STUB**           | One implicit group "Rooms" + "Pinned"                                                                             | Collapsible header renders, only one exists      | `Grouping` function                       |
| Channel topics                     | **STUB**           | Header shows the last-message preview instead                                                                     | Topic slot, editable later                       | Header subtitle                           |
| Voice channels                     | **STUB**           | Behind `voice` (on): opening shows the chat with the call strip (who sits there, Join/Leave); joining carries audio, on Android too | Call strip (`CallStrip.kt`)                      | `RoomType.VOICE_CHANNEL`, `runtime.calls` |
| Stage channels                     | **STUB**           | Same as voice with a stage icon                                                                                   | W29 stage variant                                | `RoomType`                                |
| Forum / announcement channels      | **STUB**           | Render with their icon in the list; opening behaves like a text room + `Soon`                                     | Placeholder layout inside the room               | `RoomType`                                |
| Video / screen share               | **READY** (desktop) | Camera tiles and screen share with desktop sound on the desktop, behind `video`/`screenShare` (on); off on Android and iOS, which show no camera, share or video settings and watch no camera | —                                                | `Media.showVideo`                         |
| Roles & permissions                | **READY** (coarse) | Owner / admin / member                                                                                            | Granular ACLs listed with `Soon`                 | `PermissionGate`                          |
| Server settings                    | **STUB**           | —                                                                                                                 | W25b with the real sections, all stubbed         | `GuildSettings`                           |
| Server events                      | **STUB**           | —                                                                                                                 | Events pane inside W25b                          | `EventService`                            |
| Server onboarding / welcome screen | **STUB**           | —                                                                                                                 | Welcome editor page from the server header menu  | `OnboardingConfig`                        |

### Appearance & platform

| Feature                               | State     | Alpha behaviour                                                  | Stub content                   | Seam                        |
|---------------------------------------|-----------|------------------------------------------------------------------|--------------------------------|-----------------------------|
| Dark theme                            | **READY** | Real                                                             | —                              | `YapColors`                 |
| Light theme / system                  | **STUB**  | Toggle exists; selecting Light shows `Soon` toast and stays dark | Theme swatches render          | second `YapColors` instance |
| Custom themes / accent                | **STUB**  | Accent swatches work; "Custom" swatch with `Soon`                | —                              | palette generation          |
| Density / message display / text size | **READY** | Real                                                             | —                              | prefs                       |
| Localisation                          | **STUB**  | English only                                                     | Language row with `Soon`       | string resources            |
| Custom keybinds                       | **STUB**  | Read-only table; hidden on touch                                 | "Customise" button with `Soon` | keymap store                |

---

## 3. OUT — do not build, do not stub

These are not "not yet". They contradict the product (centralised commerce or discovery) or are
replaced by YapYap's own flow. No placeholders: a stub here would advertise something that will
never exist.

| Surface                                                                   | Why                                              |
|---------------------------------------------------------------------------|--------------------------------------------------|
| Login / register / QR login / passkey                                     | Replaced by the setup wizard (S1)                |
| Nitro, Shop, Quests, Server Boost, Subscriptions, Gift Inventory, Billing | Commerce does not exist in a self-hosted network |
| Server Discovery / Explore servers                                        | No central directory, by design                  |
| App Directory, Connected Apps, OAuth authorisations                       | No third-party platform                          |
| Family Centre, teen safety settings                                       | No accounts-for-minors model                     |
| Streamer mode, app icon picker, game overlay                              | Desktop-client-specific, no backend              |
| Legacy username / discriminator (`name#1234`)                             | Identity is key-based                            |
| Game store / library integration                                          | Not in scope                                     |

If someone asks for one of these later, it's a product decision — not a GUI gap.

---

## 4. Where the flags live

- One `Capabilities` instance at the composition root, exposed via `LocalCapabilities`.
- Defaults are the constants above; later, read from the runtime where a service exists (e.g. `runtime.files != null`).
- **Never** branch on build type, and never scatter booleans through screens — a screen receives
  `capabilities` and picks `Real()` vs `Stub()` **once**, at the top.
- When a backend lands: flip the flag, delete the stub content for that feature, keep the page.
  The upgrade checklist is §6 of this file.

---

## 5. Stub screen inventory

Every stub page is listed with its final chrome in [`10-windows.md`](10-windows.md) §17. Summary:

| Page                      | Reached from                   | Chrome shown today                                                                             |
|---------------------------|--------------------------------|------------------------------------------------------------------------------------------------|
| Friends (W24)             | rail destination / menu        | Tabs: Online · All · Pending · Blocked · Add Friend                                            |
| Server / guild view (W25) | rail "Add a server"            | Channel list with categories, server header, member list                                       |
| Server settings (W25b)    | server header menu             | Overview · Roles · Emoji · Stickers · Events · Moderation · Audit Log · Integrations · Invites |
| Pinned messages (W26)     | room header overflow           | Search field + empty list                                                                      |
| Threads (W27)             | message menu / room header     | Thread side panel with header                                                                  |
| Search results (W20)      | room header search             | Query field + filter chips + empty results                                                     |
| Inbox / mentions (W28)    | rail bell                      | Tabs: Unread · Mentions · Scheduled                                                            |
| Voice room (W29)          | opening a `VOICE_CHANNEL` room | Participant grid placeholders + connect bar                                                    |
| Profile editor (W30)      | profile popout → Edit          | Avatar/banner slots, bio/pronouns/links fields                                                 |
| Server onboarding (W25c)  | server header menu             | Welcome-screen editor layout                                                                   |

Sub-pages of W25b are not separate windows — they are stub panes inside the same modal, exactly like
the real settings sub-pages in W8.

---

## 6. Upgrade checklist (when a backend feature lands)

1. Flip the capability flag; run the app; list every screen that changed.
2. Replace the *source* (generator → real data) — not the layout.
3. Keep the generated fallback wherever real data can still be missing (offline, unknown author).
4. Add new states to the existing component API (`RoomRow(mentionCount = 0)`), never fork it.
5. Delete the stub content for that page but keep the page; update §2 and `05-settings.md`.
