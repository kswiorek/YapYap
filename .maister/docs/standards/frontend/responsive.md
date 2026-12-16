## Responsive Design

### Mobile-First

Start with mobile layout and progressively enhance for larger screens.

### Standard Breakpoints

Use consistent breakpoints (mobile, tablet, desktop) across the application.

### Fluid Layouts

Use percentage-based widths and flexible containers that adapt to screen size.

### Relative Units

Prefer rem/em over fixed pixels for better scalability.

### Cross-Device Testing

Test across multiple screen sizes to ensure a balanced experience.

### Touch-Friendly

Size tap targets appropriately (minimum 44x44px) for mobile users.

### Mobile Performance

Optimize images and assets for mobile network conditions.

### Readable Typography

Maintain readable font sizes across all breakpoints.

### Content Priority

Show the most important content first on smaller screens.

### Layout follows the window's width class

The shell and its dialogs read the window's class from `LocalWidthClass` (`gui/components/WidthClass.kt`: Compact
< 600 dp, Medium < 1024, Expanded < 1150, Wide), measured once at `AppRoot` after the interface zoom. A composable
never measures the window's width itself or keeps a width breakpoint of its own. Dialogs are built on `YapModal`: a
card on a scrim on wider windows, the whole window on Compact. Use `ScrimOverlay` with `YapDialogCard` directly only
for a short card that must stay a card on a phone: a confirmation or a few choices (the recovery key, the confirm
dialog, a member's actions, leaving a room, an incoming call, the screen picker). A screen that needs more than that
switch reads `LocalWidthClass` too: create room and add members give their list the free height on Compact, the
profile editor drops its height cap. Height stays a local measurement: settings also fill a window under 600 dp high.

Sources: owner decision (2026-12-13, mobile plan Phase 5), docs (docs/gui/02-layout-and-adaptive.md §2), code ·
confidence 90.
Evidence:

- `MainShell`, `YapModal`, `SettingsModal`, `CreateRoomDialog`, `AddMembersDialog` and `ProfileEditorModal` read
  `LocalWidthClass`; it replaced `MainShell`'s `WIDE_BREAKPOINT` and `SettingsModal`'s own `COMPACT_WIDTH`.
- `YapDialogFrame` (under `YapFormDialog`) is built on `YapModal`, so create room, add members, the profile editor,
  sponsor, the invite overlay and the spaces' form dialogs go full screen on Compact, as does the quick switcher;
  `NavPanel` (settings, manage space) fills the window there and pushes its pages;
  `RecoveryKeyModal`, `ConfirmDialog`, `MemberActionDialog`, `LeaveRoomDialog`, `IncomingCallDialog` and
  `ScreenPickerDialog` use `YapDialogCard` directly.
- `WidthClassTest` pins the class boundaries.

```kotlin
YapModal(onDismiss = onClose, maxWidth = DIALOG_MAX_WIDTH) {
    // A card up to DIALOG_MAX_WIDTH on wider windows; the whole window on Compact.
}

val compact = LocalWidthClass.current == WidthClass.Compact
```

### Behaviour follows the input, size the width class

What depends on the input asks `touchInput()` (`gui/platform/TouchInput.kt`, an `expect fun`: true on Android and
iOS, false on the desktop): a long-press for a message's actions, the composer's send button, text selection,
affordances shown on hover (a touch counterpart, or always shown), and settings that only a keyboard or mouse can use
(Keybinds, "Send with Enter", push-to-talk). What depends on the room on screen asks `LocalWidthClass`: row heights,
header and icon sizes, sheet or popup. Never branch an input behaviour on the width class (a tablet is touch at Medium
or Wide, a narrow desktop window is a mouse at Compact) or a size on `touchInput()`. Touch targets are at least 48 dp:
on Compact the layout sizes them; on wider classes Compose's minimum touch target pads a small clickable on touch.

Sources: owner decision (2026-12-13, mobile plan Phase 6), code · confidence 90.
Evidence:

- `touchInput()` gates `MessageRow` (the long-press), `ChatComposer` (the send button, 48 dp buttons), `MessageGroup`
  (no `SelectionContainer` on touch), `MessageMarkdown` (a code block's copy button), `EmojiPicker` (the hover footer),
  `SettingsModal`, `ChatPane` and `VoicePane` (the hidden rows); `MainShell` drops the keyboard before a sheet.
- `LocalWidthClass` sizes the Compact room rows (`RoomList`), the Compact chat header (`ChatHeader`) and the settings
  nav rows; `ChatComposer` picks the emoji sheet on Compact and the popup elsewhere.
- Checked on a phone (Compact, touch), a tablet at 1280 dp (Wide, touch) and the desktop (docs/mobile/plan.md Phase 6
  outcome).

```kotlin
val touch = touchInput()                                     // long-press, send button, hidden rows
val compact = LocalWidthClass.current == WidthClass.Compact  // row heights, sheet or popup
```
