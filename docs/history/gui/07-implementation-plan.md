# YapYap GUI — Early-Alpha Implementation Plan (Compose Multiplatform)

Status: final, agreed with the product owner (plan-mode discussion, Oct 2026).
Purpose: handoff for an implementation agent. The authoritative specs are the design pack in
`docs/modules/gui/` — this plan records **what to build, in what order, and every decision made on top
of the pack**. Where this plan and the pack disagree, this plan wins (owner-approved deltas).

Primary inputs:

- `docs/modules/gui/README.md` — reading order, fidelity contract, legal constraints
- `docs/modules/gui/01…10` — visual language, layout/adaptive, UX patterns, screens, settings, mapping,
  readiness, component states, window inventory
- `docs/modules/gui/reference/YapTheme.kt` — copy into the project verbatim
- `docs/modules/gui-api.md` — the runtime boundary (three orchestrator types + seven services +
  vocabulary); `composeApp/src/jvmTest/kotlin/org/yapyap/GuiApiBoundaryTest.kt` enforces it

## 0. Ground rules

- **`:core` is untouchable.** Zero edits to core sources or build. All GUI code lives in
  `:composeApp` (packages `org.yapyap.gui.*` — outside the boundary test's core-package list).
  A missing runtime API is **raised to the owner**, never worked around.
- Root-level changes allowed: `gradle/libs.versions.toml`, root `build.gradle.kts` plugin
  registration, `composeApp/build.gradle.kts`, `composeApp` sources, `.run` configs,
  Android `AndroidManifest.xml` (Application class), packaging config.
- Fidelity contract per `docs/modules/gui/README.md` (must-match list) and
  `09-component-states.md` (state matrix) are non-negotiable.
- Stubs follow `03-ux-patterns.md` §8: real chrome, placeholder content, `Soon` chip/action,
  never fake data, never dead-looking controls.

## 1. Locked decisions (owner-approved)

| Decision                | Choice                                                                                                                                                                                                                                                                                                                                                                                                                                                      |
|-------------------------|-------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| Scope                   | Full pack **except** W25/W25b (Server view & Server settings). "Add a server" rail item shows the `Soon` toast instead.                                                                                                                                                                                                                                                                                                                                     |
| Desktop chrome          | OS-native frame, blended: AWT background `#2c2d32` + `_GTK_THEME_VARIANT=dark` hint (best-effort, Linux) so bar and border match the app. Custom 32 dp bar is the default (`--native-titlebar` for the OS frame); on the JetBrains Runtime it is merged into the OS frame on Windows and hands its drag to the window manager on Linux (10-windows.md §0). Min 360×480, default 1280×800 restored from prefs.                                               |
| Invites (W5/S3)         | Both forms side by side: rendered **QR** (qrose, byte-payload mode) + selectable **base64 text** with `Copy invite`. Sponsor side onboards via paste of the same base64, pasted into a masked one-line field and checked at once (no preview step): a valid code shows the newcomer, the admin toggle for new accounts, and enables Sponsor. Camera scanning deferred to the mobile milestone.                                                              |
| Connection banner (W18) | **Dropped entirely.** Store-and-forward makes it near-meaningless; revisit in the A/V era when session state exists.                                                                                                                                                                                                                                                                                                                                        |
| Distribution            | Portable-first: `createDistributable` output (bundled jlink JRE) + zip step = "installer where the user picks the directory". Keep Dmg/Msi/Deb native installers. No `.jar` runs for users.                                                                                                                                                                                                                                                                 |
| Data directory          | Resolution order (first match): 1) `YAPYAP_DATA` env / `-Dyapyap.dataDir` (multi-instance dev); 2) packaged app (detected by jpackage's `jpackage.app-version`) → `~/Library/Application Support/YapYap` on macOS (the `.app` bundle stays read-only), `<compose.application.compose.dir>/data` on Linux/Windows when the runtime supplies it; 3) fallback → `~/.yapyap` (dev `gradlew run` included). Effective path always shown in Settings → Advanced. Android: `filesDir/yapyap`; iOS: app-support dir. |
| Navigation              | **Voyager** (`cafe.adriel.voyager:voyager-navigator` + transitions). Fallback if incompatible with CMP 1.10.3/Kotlin 2.3.20: JetBrains `org.jetbrains.androidx.navigation:navigation-compose`. Decide in the M1 spike.                                                                                                                                                                                                                                      |
| Markdown                | **Library-powered**: `com.mikepenz:multiplatform-markdown-renderer` (core module, no Material dep) parsing via `org.jetbrains:markdown`, + a thin **Discord dialect layer** (§5). Full Discord formatting set. Syntax highlighting = optional M4 stretch (lib integration, extra dep).                                                                                                                                                                      |
| Device names            | Deterministic human-readable names from `PeerId` (§6). **Always** show the full `PeerId` next to the name in `bodyXs` muted, copyable.                                                                                                                                                                                                                                                                                                                      |
| Mentions                | **Real GUI feature, id-based** (§7). Backend carries plain text only; detection, rendering, highlighting, notification are GUI concerns. Mobile push deferred (needs backend to fetch/decrypt the real message).                                                                                                                                                                                                                                            |
| Inline embeds           | **Real GUI feature (M5), not a stub** (§7b): the GUI fetches public web content directly (Coil 3 + Ktor) — displaying public data is a display concern; core stays out. URL-hash file cache under `dataDirectory/gui-cache/embeds/`; sender suppression `<url>`; receiver per-embed X / "Hide preview"; fetch-on-view; global opt-out toggle. Attachments (files-as-messages) are designed with them in [`11-files-and-embeds.md`](../../modules/gui/11-files-and-embeds.md). |
| Setup wizard            | Forms match the API exactly: Genesis / NewAccountFirstDevice → display name (2–32 chars); AddDeviceToExistingAccount → no fields (straight to its QR); ImportAccountRecoveryKey → recovery key + bootstrap endpoint (device id, onion address, port). The pack's "device name" field is **dropped** (no API).                                                                                                                                               |
| Theme                   | Copy `docs/modules/gui/reference/YapTheme.kt` into `org.yapyap.gui.theme` verbatim + `YapTheme {}` wrapper. Inter (OFL) bundled via composeResources with system-sans fallback. Icons: Lucide (ISC) path data in code, 2 dp stroke, one `YapIcons` object + NOTICE file.                                                                                                                                                                                            |
| Emoji picker (W19)      | Unicode-only, shared `:shortcode → emoji` table with the markdown transformer.                                                                                                                                                                                                                                                                                                                                                                              |

## 2. Architecture

### Platform glue

Process-level **`YapSession`** — takes the `OrchestratorFactory` its platform entry point builds and calls
`create()` on its first start; owns the app `CoroutineScope`, `UiPreferencesController`, `NotificationSink`,
notification sound player. `start()`, `awaitStop()` (the desktop's shutdown) and Android's `startIfStopped()` and
`stopNode()` map to the orchestrator lifecycle, one at a time under one lock:

- Desktop: created in `main()`'s `application {}`; `onCloseRequest` → graceful stop + exit.
- Android: `YapYapApplication` (the `Application` subclass) builds it, so no activity recreates it; `MainActivity`
  only renders it. In the always-on background mode `NodeService` (a foreground service) keeps the process alive
  while the node is Running; the periodic mode has no service, and WorkManager boots the node for its sync runs.
  The `MessageNotifier` lives in the session, so notifications need no window.
- iOS: top-level `remember` in `MainViewController`.

`expect/actual` surface kept minimal: data-dir resolution, clipboard, open-folder,
desktop notification sink (D-Bus on Linux, the AWT tray on Windows and macOS), save-file (recovery-key `.txt`), taskbar badge.

### Package layout (all `:composeApp`, commonMain unless noted)

```
org.yapyap.gui
  theme/        YapTheme.kt (copied) + wrapper + motion tokens + focus ring
  components/   Avatar (deterministic gradient+initials), StatusDot, SoonChip, YapButton,
                YapTextField, YapSwitch, YapSlider, Tooltip, ToastHost, ConfirmDialog,
                ModalHost, PopoverHost, ContextMenu, YapScrollbar, StubPage, StubEmpty
  navigation/   WindowSizeClass helper (Compact<600 / Medium600-1023 / Expanded1024-1439 / Wide≥1440)
                + Voyager screens
  session/      YapSession, orchestrator-state mapping
  state/        RoomsController, ChatController, SetupController, SettingsController,
                UiPreferences (alerted positions / pins / mutes / drafts)
  prefs/        UiPreferences @Serializable + UiPreferencesController
                (debounced 250 ms JSON in dataDirectory/ui-prefs.json, unknown-key survival,
                schemaVersion + migration hook)
  capabilities/ Capabilities + LocalCapabilities (real/stub gate per 08-feature-readiness §1)
  copy/         RefusalText (single refusal→copy mapper per 06-yapyap-mapping §7),
                stub toasts, empty-state copy
  markdown/     Discord dialect layer over mikepenz renderer (§5)
  mentions/     MentionMatcher + mention token grammar (§7)
  identity/     DeviceNames (§6), avatar/banner generation
  emoji/        Unicode emoji picker + shared name table
  icons/        YapIcons (Lucide path data)
  screens/
    boot/ setup/ reset/          S0, S1–S3, S4
    shell/                       S5: rail, room list, chat header, messages, composer,
                                 right panel, user panel
    createroom/ settings/        S7, S8/S9 (+ generic Setting renderer + Keybinds table)
    stubs/                       Friends W24, Inbox W28, Pinned W26, Threads W27,
                                 Search W20, Voice room W29, Profile editor W30
    quickswitcher/               W6
```

### State & Compose practices

- Service `StateFlow`s collected with `collectAsStateWithLifecycle()`; screens stateless,
  one-way data flow; `@Immutable` GUI models (`RoomListItem`, grouped `MessageRow`).
- `ChatController` (screen-scoped): `openRoom`/`close` tied to screen lifecycle;
  `displayItems` → grouped rows; optimistic pending rows keyed by local UUID, **deduped and
  replaced by `messageId`** when the real item lands; sticky-bottom via `derivedStateOf`
  (40 px threshold); anchor-preserving `loadOlder` (keyed `LazyColumn`, restore first-visible
  key + offset after prepend).
- Room list ordering per `03-ux-patterns.md` §2.1: local pins → `roomPreview.timestamp`
  desc → name; re-pull on every `incomingMessageEvents` and on room open.
- Read state is the core's (`MessagingService.unread`, `markRead`), shared by the account's devices.
- Every destructive/admin flow uses `ConfirmDialog` (type-to-confirm where docs demand:
  remove account, remove last device, reset); refusal values → `RefusalText`; infra throws →
  toast + preserved input.
- Adaptive: ONE collapsing shell per `02-layout-and-adaptive.md` (Compact drawer + bottom
  nav + bottom sheets + long-press menus; Medium swap-stack + back affordance; Expanded
  overlay right panel; Wide docked panel). `safeDrawing`/`ime` insets, ≥48 dp touch targets,
  hover-only affordances gated on pointer input.
- Message content rendering is one exhaustive `when` over `MessageDisplayItem` (seam per
  `06-yapyap-mapping.md` §5).

## 3. Dependencies & build changes

Add to `gradle/libs.versions.toml` + `:composeApp`:

- `kotlinx-io-core` (the `Path` in `OrchestratorFactory`'s signature)
- `kotlinx-serialization-json` + serialization plugin (UiPreferences; version-aligned with core)
- `io.github.alexzhirkevich:qrose` (QR generation, byte payloads)
- `cafe.adriel.voyager:voyager-navigator` (+ `voyager-transitions`) — or JB navigation-compose fallback
- `com.mikepenz:multiplatform-markdown-renderer` (core only; feed it YapColors/YapType — no `-m2/-m3`)
- `kotlinx-datetime` (timezone/DST-correct `<t:>` formatting; aligns with `kotlin.time.Instant`)
- M5 (embeds): Coil 3 (`coil-compose` + `coil-network-ktor`; `coil-gif` where supported) — fetch,
  decode, memory cache, and the size-capped disk-cache GC in one ready-made package.

Toolchain caveat (M1 spike): the newest markdown-renderer builds target CMP 1.11 /
Kotlin 2.4 metadata; we are on CMP 1.10.3 / Kotlin 2.3.20 (+1 forward metadata compat should
hold). If resolution fails: either bump CMP in the catalog (GUI-side decision — core has no
Compose dependency) or pin an older renderer release aligned to 1.10. Voyager likewise.

## 4. Distribution & dev workflow

- Packaging: `nativeDistributions` kept (Dmg/Msi/Deb, packageName "YapYap", vendor/description
  filled in) + portable zip task over `createDistributable`.
- `.run` configs: "Desktop app", "Desktop app (instance B)" using `-Dyapyap.dataDir`
  overrides so two nodes (genesis + join) can chat on one desktop.
- Data-dir resolution per §1; always render the effective path in Settings → Advanced.

## 5. Markdown — Discord dialect on a ready-made parser

Parser/renderer: `multiplatform-markdown-renderer` 0.40.0 (the newest built against Kotlin 2.3; GFM flavour over
`org.jetbrains:markdown`), parsed in composition (`immediate = true`: a message is short, and an async parse would
draw the row empty first and make it grow). Emphasis, strikethrough, lists, autolinks, masked links, inline code,
escapes, fenced code, headers and quotes are library behaviour, styled to `YapColors`/`YapType`
(`screens/shell/MessageMarkdown.kt`).

Our layer in `org.yapyap.gui.markdown`:

1. **`DiscordMarkdownTransformer`** (a string pass before the parser, **code-aware**: code is masked first, so
   nothing below touches it, and restored last):
    - Code blocks follow Discord's rule: three backticks anywhere, on one line or many, with an optional language
      word on the first line. They become canonical fences on their own lines, so ```` ```code``` ```` on one line
      shows its code.
    - CommonMark-only syntax is escaped so it shows as typed: `![images]`, raw HTML, setext headings and `---`
      rules, `####`+ headings, four-space indented code (the indent stays, as no-break spaces), GFM tables,
      reference definitions, `+` and `1)` lists, and `>` without a space.
    - Discord-only syntax becomes private-use sentinels the parser reads as text: `__underline__`, `||spoilers||`,
      and tokens for `@<AccountId>`, `@everyone`, `#<RoomId>` and `<t:unix:style>`. `>>>` quotes to the end,
      `-# subtext` becomes `######` (drawn as subtext). Private-use characters in the input are dropped first, so
      nobody can forge a sentinel.
2. **`withDiscordSpans`** runs on each text block the library built: it drops the sentinels and applies underline,
   the spoiler (hidden until clicked, per message) and the token runs (mention pills, a clickable room reference by
   name, timestamps in every style `t T d D f F R`). The library's own spans keep their places.
3. **Rendering:** custom components for paragraphs and headings (our span pass), code blocks (the code background
   with a border, sideways scroll, the language label, a copy button on hover) and a source-text fallback for any
   escaped block that gets through. Links open on click only for `http`, `https` and `mailto`; right-click on a link
   offers Open link / Copy link. Each message group is one `SelectionContainer`, so text can be selected and copied.
4. Room-list previews and notification snippets render **stripped plain text**. `Copy text` copies the raw source (ids
   included), matching Discord.

Supported grammar (from the live support article + Discord timestamp syntax):

| Category          | Syntax                                                                                                                                    |
|-------------------|-------------------------------------------------------------------------------------------------------------------------------------------|
| Emphasis          | `**bold**`, `*italic*` / `_italic_`, `***bold italic***`, `__underline__`, `~~strikethrough~~`, all `__**…**__` combinations, `\` escapes |
| Structure         | `# ## ###` headers, `-#` subtext, `-`/`*`/`1.` lists + 2-space indent, `>` / `>>>` block quotes                                           |
| Code              | `` `inline` `` + ``` ``` ``` blocks (one line or many) with language label and copy; syntax highlighting optional M4 stretch              |
| Links             | bare-URL autolinks, `[masked links](url)`                                                                                                 |
| Extras            | `\|\|spoilers\|\|`, `<t:unix:style>` dates, `:shortcodes:`                                                                                |
| Mentions/channels | `@<AccountId>` / `@everyone` / `#<RoomId>` — §7                                                                                           |

## 6. Device names

`DeviceNames.from(peerId)` → `"Amber Falcon"` style: curated versioned adjective × noun
word lists (~500k combinations; collisions irrelevant at network scale), deterministic via
SHA-256 of `PeerId.id` → two stable list indices. Golden tests pin output so names never
silently change between releases. **Every device row always shows the full `PeerId`**
(`bodyXs`, muted, copyable) beside the prominent name — no collision-detection logic.
Same deterministic-hash utility powers generated avatars/banners. Display-only sugar;
identity stays `DeviceView` (type icon + last seen alongside).

## 7. Mentions — id-based, fully GUI-side

Wire format in plain message text (backend never interprets it):

| Token                                                                                                        | Resolves to                                     | Renders                                                                                                              |
|--------------------------------------------------------------------------------------------------------------|-------------------------------------------------|----------------------------------------------------------------------------------------------------------------------|
| `@` + 64-hex (`AccountId.id` = SHA-256 hex of account signing key — rigid token, names can contain anything) | `identity.account(id)` live at composition time | mention pill (`#5865f2` @ 24 %, `#cdd7ff` text) with the account's display name; unknown → muted "Unknown user" pill |
| `@everyone` + boundary                                                                                       | keyword                                         | `@everyone` pill (group ping; `@here`/roles out — no role model)                                                     |
| `#` + UUID (`RoomId.value`)                                                                                  | room list / `rooms.room()`                      | clickable room ref; opens the room; unknown → muted plain text                                                       |

- **Composer**: `@` opens member autocomplete, `#` opens room picker; both insert the id
  token + trailing space. Users never type hex. Freeform `@alice` renders as plain text.
- **Ids are never shown.** The stored text keeps the ids; everything a person sees shows names (`ReferenceNames`,
  provided shell-wide as `LocalReferenceNames`): the composer field shows each
  token as its name (`ReferenceTransformation`) and edits it as one unit (`keepReferencesWhole`:
  Backspace removes the whole token, the cursor steps over it, a word typed straight after it gets
  a space so it never runs into the id); room-list previews, reply quotes, thread titles and chips,
  suggested thread names, outgoing-send previews, notifications and Copy text resolve names too.
- **Mention-of-me** = id equality with `localAccount` (+ `@everyone`), minus self-authored
  messages — deterministic, no name-collision ambiguity.
- **Consumers**: message-row highlight (`#f8a300` @ 8 % fill + 2 px left bar per
  `03-ux-patterns.md` §1.2); red mention pill on room rows (`#da3e44`, white count) cleared
  on open/mark-read; desktop notification **only when window unfocused** (respects the
  "Notify when the window is focused" toggle); bundled notification sound (respecting its
  toggle) — real on desktop; taskbar/dock badge where supported (best-effort); NEW-messages
  divider (red bar + label) + jump-to-present integration.
- **Counting mechanics** (honest): incremental from `incomingMessageEvents` while running;
  recomputed from the core's unread state on room open; after cold start, for
  never-opened rooms the preview exposes only the latest message → render a **dot (count
  unknown)** when that message mentions me. Never fabricate numbers.
- **Mobile push**: deferred — a real pipeline needs the backend to let a woken app fetch and
  decrypt the actual message (E2EE payloads can't ride a push). The `NotificationSink` seam
  is where it plugs in.
- **Settings impact**: mention rows in Notifications move from `Soon`-chipped to real;
  sound real on desktop; push stays the stub row.
- A protocol-level mention annotation (badges/notifications server-side semantics) remains a
  possible future backend feature; `MentionMatcher` is the seam where it lands.

## 7b. Embeds & linked media — real GUI feature (M5)

Owner's goal: linked images/GIFs render inline (GIFs play); linked pages render OG preview
cards — Discord behavior. **Owner-approved deviation from the pack** (`08-feature-readiness.md`
marks embeds STUB behind a runtime gap; the concern boundary was re-cut):

- **Core delivers messages, files, metadata — decentralized transport is its whole job.
  Displaying publicly available web data is a display concern, so fetching it is the GUI's.**
  The GUI fetches public web content directly over the normal internet (exactly like a
  browser click); no Tor/core routing. `.onion` links are not expected — if one appears,
  the fetch fails and the card degrades to a plain link.
- Privacy stance (owner): links are public resources the user would expose their IP to by
  clicking anyway; anyone bothered uses the opt-out toggle (previews off → plain links,
  nothing fetched). Fetch-on-view adds intent-matching for free (offscreen links are
  never fetched).
- **Attachments (files-as-messages) are a separate source** — embeds cover only *linked* web
  media; attachments are read from this device ([`11-files-and-embeds.md`](../../modules/gui/11-files-and-embeds.md)),
  and the two share the image pipeline.

**Fetch pipeline (ready-made):** Coil 3 + `coil-network-ktor` in `:composeApp` — memory
cache, request dedupe, sizing, GIF decode (Android solid; desktop/iOS Skia path is an M5
spike — **static first frame is the floor**, never fake animation). Fetch hygiene (the one
place simple must not mean naive — web servers are wild): scheme allowlist (`http`/`https`
only), content-type allowlist (images, GIF, HTML-for-OG), hard byte caps, timeouts,
redirect limit, and OG extraction as a strict `<meta property="og:…">` scan — never a full
DOM, never executed content.

**Caching (owner's design + agreed refinements):**

- **Key = `sha256(url)`** (not messageId): one fetch serves every message that links the
  same URL — reshare dedupe, exactly what Discord's CDN does; dissolves multi-link
  naming (`messageId_N` unnecessary); GC stays age + size only, no message-liveness
  bookkeeping.
- Location: `dataDirectory/gui-cache/embeds/` (not raw cwd): the blessed GUI-owned-file
  pattern (`ui-prefs.json`), deterministic across packaged/launcher runs, wiped by
  `resetApp()` — a fresh identity leaves no old thumbnails behind.
- Images: Coil's disk cache pointed at that folder, `maxSizeBytes` from the user setting —
  a size-capped LRU plain-file store, already written (the "garbage collector").
- OG metadata: small JSON sidecar store (same folder, same caps) + a startup retention-age
  sweep — the only GC code we write (~80 lines).
- The cache is plaintext and hints at message content — accepted for alpha (owner), with
  honest settings copy ("cached unencrypted locally"). Real encryption later means a
  core-owned encrypted store or platform encrypted storage — parked; breaking the cache
  is harmless (refetch).
- Settings rows: preview toggle, cache size limit, retention time, `Clear cached previews`.

**Sender-side suppression — Discord's exact convention:** wrap the URL in angle brackets,
`<https://example.com>` — renders as a clickable link, no preview generated. Mechanism:
angle-wrapped URLs are distinct autolink nodes in the parser AST (vs. bare-URL autolinks
and masked links) so the embed extractor distinguishes by node type; fallback if the AST
doesn't separate them cleanly: mark via the sentinel pre-transform. Links inside code
never embed.

**Receiver-side suppression — X on the card (hover-revealed on desktop) and `Hide link
previews` in the message's long-press sheet (touch; it hides all of the message's previews);
the same dismissal, persisted as local per-device display state in `UiPreferences`
(`embeds.dismissed`):**

- Key: `(messageId, linkIndex)` — per-embed, multi-link safe.
- Bounded LRU set (~512 entries) — embeds render only for visible messages, so this is
  effectively lossless in practice and cannot grow forever.
- Semantics: collapse to a plain link **and never fetch this link again for this
  message**; already-cached bytes from other occurrences are left to the normal GC (`Clear cached previews` covers the
  nuclear case).
- Survives restarts; per-device honest (settings copy says "hidden previews" — the
  sender's `<>` is the only universal suppression); cleared by `resetApp()` with the rest.

**Embed decision table (spec source for tests):**

| Link form                   | Renders as                          | Embed?                                    |
|-----------------------------|-------------------------------------|-------------------------------------------|
| bare `https://…`            | link                                | yes — fetched on view, cached by URL hash |
| `[label](url)`              | masked link                         | yes (Discord embeds masked links)         |
| `<https://…>`               | link                                | no — sender suppressed                    |
| link inside code            | code text                           | no                                        |
| receiver X / "Hide preview" | link only, never refetched          | no                                        |
| previews off in settings    | links only                          | no                                        |
| fetch failed / offline      | card with honest "not loaded" state | n/a                                       |

Capability flags `Capabilities.embeds`/`inlinePreviews` stay so the whole subsystem can be
force-disabled; honest loading/failed/offline states; no fake thumbnails or animation.

## 8. Milestones

Status (13 December 2026):

| Milestone | State                                                                                                                                                                                                                                                                                                                                             |
|-----------|---------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| M1        | Done.                                                                                                                                                                                                                                                                                                                                             |
| M2        | Done.                                                                                                                                                                                                                                                                                                                                             |
| M3        | Done except the Voice room stub (W29, left for the A/V work). Beyond the plan: replies and threads are real (§10.12), search is real over the whole history.                                                                                                                                                                                      |
| M4        | Done except the optional syntax highlighting and the two-orchestrator integration test (§9). Desktop notification sound and taskbar badge; packaging targets; Android/iOS compile; the Compact and Medium shell (mobile plan Phase 5); touch: long-press sheets, 48 dp targets, soft keyboard (Phase 6).                                          |
| M5        | Done, plus attachments ([`11-files-and-embeds.md`](../../modules/gui/11-files-and-embeds.md)).                                                                                                                                                                                                                                                                      |

**M1 — Bring-up.**
Theme in place; `YapSession` + platform entry points (desktop/Android/iOS); custom title bar

+ hand-rolled edge-resize + window prefs; dependency spike (markdown renderer + Voyager
  compat); `AppRoot` switching on `OrchestratorState` (S0 splash + progress lines); S1 setup
  wizard (4 intents, real forms per §1); S2 recovery-key modal (copy + download + ack-gate);
  S3 QR + base64 invite modal + paste-sponsor flow; S4 reset/failure screens. *Exit:* two desktop instances run
  genesis + join via invite, land in the shell.

**M2 — The messaging loop.**
S5 shell (rail per `06-yapyap-mapping.md` §2-A, room list with all row states + previews +
unread dots, chat header, grouped message list with date/gap dividers + unknown-author
rendering, composer with typing signal + byte budget + disabled states + Shift+Enter/IME,
right panel members/profile, user panel); S7 create-room modal; markdown wired with basic
library styling (emphasis, inline code, links, line breaks); send/receive/dedupe/retry. *Exit:* a real conversation
between two instances — send, receive, dedupe, retry-failed, typing.

**M3 — Discord behaviours & stubs.**
Full markdown dialect layer (§5: spoilers, quotes, lists, headers, subtext, code blocks,
masked links, timestamps); mentions complete (§7: pills, autocomplete, highlight, badges,
notifications); hover toolbar; context menus (message/room/member with `Soon` actions);
profile popout; quick switcher (W6); settings modal (Account, Devices, Appearance, Chat,
Notifications, Keybinds read-only, Network → Members/Devices/Advanced with the generic
`Setting` renderer, Advanced incl. data-dir + reset); confirm dialogs; toasts; stubs:
Friends W24, Inbox W28, Pinned W26, Threads W27, Search W20, Voice room W29, Profile editor
W30; Unicode emoji picker W19; keyboard shortcuts (`Ctrl/Cmd+K/N/F`, `Esc`, `Alt+↑/↓`,
`Ctrl/Cmd+,`, `Shift+Esc`). *Exit:* full pack minus server chrome; must-match fidelity list verified against
`09-component-states.md`.

**M4 — Mobile & polish.**
Compact/Medium passes (drawer, bottom nav, sheets, long-press, IME handling); desktop
notification sink + sound + taskbar badge; optional syntax highlighting; window geometry
prefs; packaging (portable zip + installers); test suite complete; docs/guide handoff note. *Exit:* Android/iOS targets
compile and the adaptive shell renders; desktop packaging works.

**M5 — Embeds & linked media (§7b).**
Coil 3 + `coil-network-ktor` wired into the markdown renderer's inline-image integration;
`EmbedCard` for images/GIFs (Discord-measured geometry) + OG page cards; URL-hash cache
under `dataDirectory/gui-cache/embeds/` with Coil-as-GC + the metadata sidecar sweep;
sender `<>` suppression in the dialect layer; receiver X / "Hide preview" with bounded
persistence; settings rows (toggle, cache size, retention, clear); GIF playback spike (desktop/iOS; static-first-frame
floor); honest not-loaded/offline states. *Exit:* linked image/GIF renders inline (playing where supported), pages show
OG cards,
the cache respects size/age caps, both suppressions persist, previews-off degrades
everything to plain links.

## 9. Tests

- `GuiApiBoundaryTest` stays green (imports discipline; `:core` untouched).
- Common unit tests: message grouping (author/time/gap/system boundaries); room-list
  ordering; refusal→copy mapper coverage; `UiPreferences` round-trip + unknown-key survival;
  `DiscordMarkdownTransformer` golden files (incl. code-negation, PUA forging, `>>>`,
  underline vs bold conflict, timestamps); mention token grammar + "mentions me" logic;
  `DeviceNames` stability; data-dir resolution matrix (JVM).
- JVM integration-style test: two orchestrators in temp dirs (genesis + sponsor path) with
  send/dedupe assertions through the GUI controllers — validates the "actually send
  messages" loop.
- Embeds (M5): URL-hash cache keying + reshare dedupe; dismissal set persistence + LRU
  bound; the §7b embed decision table as table-driven tests (every row); OG extraction
  golden files with hostile input (non-http schemes, wrong content types, oversized
  bodies, redirect loops, malformed HTML); GC sweep logic (age + size caps); `<>`
  sender suppression and dismissed-key receiver suppression.

## 10. Deviations from the pack & flagged gaps (all owner-approved)

1. **W18 connection banner** — dropped (A/V-era feature).
2. **W25/W25b Server chrome** — deferred; "Add a server" rail item = `Soon` toast.
3. **Setup wizard "device name" field** — dropped (no API).
4. **Markdown parser** — supersedes `03-ux-patterns.md` §1.4 "keep the parser small": full
   Discord markdown, library-powered + dialect layer (§5).
5. **Mentions** — upgraded from STUB (per `08-feature-readiness.md` §2) to a real GUI-side
   feature with id-based tokens (§7); notification/badge behavior is local, mobile push deferred.
6. **Device names** — new display-only feature not in the pack (§6).
7. **File send/download** is real on the desktop ([`11-files-and-embeds.md`](../../modules/gui/11-files-and-embeds.md)). **Message
   search** is real over the whole history (`MessagingService.search`, paged). **Room rename** stays a stub (runtime gap in `06-yapyap-mapping.md` §4).
8. **Inline embeds (linked images/GIFs, page previews)** — **upgraded from STUB to a real
   GUI feature**: the owner re-cut the concern boundary (core delivers messages/files/
   metadata; displaying public web data is the GUI's, fetched directly over the normal
   internet; `.onion` degrades to a plain link; privacy handled by the opt-out toggle +
   fetch-on-view). GUI-owned URL-hash file cache (never `vault.db`); full design in §7b,
   delivered in M5. Attachments (files-as-messages) are read from this device, never fetched;
   [`11-files-and-embeds.md`](../../modules/gui/11-files-and-embeds.md) builds both on one image pipeline.
9. **`FanoutReport`** — advisory only, no user-visible warning, per `03-ux-patterns.md` §1.6.
10. **`RoomType.UNKNOWN`** — filtered per `RoomService.rooms` docs.
11. **Avatars/banners** — deterministic generated (pack-approved temporary pixel source);
    geometry final per `08-feature-readiness.md` §2.
12. **Replies and threads** — upgraded from STUB to real: both are fields in the text message's extension block
    (`docs/modules/file/design.md` §3.1), so they need no new event types. Threads live in the room's own history and
    encryption; the core indexes them (`openThread`, `threads`) and leaves them out of the main chat window.

## 11. Handoff notes

- Start at M1; first tasks: copy `YapTheme.kt`, dependency spike, platform glue, title bar.
- Reading order for the implementer: `docs/modules/gui/README.md` → `01` → `10` → `02` → `04` →
  `03` → `09` → `05` → `06`/`08`, then this plan.
- Move/copy this plan into `docs/modules/gui/` as the implementation addendum (owner to do, or the
  implementation agent's first commit) — suggested name: `docs/history/gui/07-implementation-plan.md`.
- Dev loop: two `.run` configs with `-Dyapyap.dataDir` overrides; hot-reload plugin already applied.
