## Components

### Single Responsibility

Each component should do one thing well.

### Reusability

Design components to work across different contexts with configurable props.

### Composability

Build complex UIs by combining smaller components rather than creating monoliths.

### Clear Interface

Define explicit, documented props with sensible defaults.

### Encapsulation

Keep implementation details private; expose only what's necessary.

### Consistent Naming

Use descriptive names that indicate purpose and follow team conventions.

### Local State

Keep state as close to where it's used as possible; lift only when needed.

### Minimal Props

If a component needs many props, consider composition or splitting it.

### Documentation

Document usage, props, and examples to help team adoption.

### Yap-prefixed design system with variant enums

Reusable UI widgets and theme tokens carry the brand prefix: components `YapButton`, `YapSwitch`, `YapTextField`,
`YapLogo`; theme `YapTheme`, `YapThemeWrapper`, `YapMotion`, `YapRadius`, accessors `yapColors`/`yapType`. Widgets are
top-level `@Composable` functions taking a `Modifier` and default-styled parameters; variants are small enums
(`YapButtonVariant` Primary/Secondary/Danger/Ghost) rather than boolean flags. Screens and dialogs are grouped under
`gui/screens/<area>/`.

Sources: code · confidence 80.
Evidence:

- 7 of 8 component files and 3 of 3 theme files use the Yap/yap prefix; 49 top-level composable functions across 47 GUI
  files.
- Components take `(text, onClick, modifier = Modifier, variant = YapButtonVariant.Primary, enabled = true, …)` with
  KDoc on non-obvious parameters.
- Examples: gui/components/YapButton.kt, gui/theme/YapTheme.kt, gui/screens/shell/MainShell.kt (imports yapColors,
  yapType, YapRadius).

```kotlin
@Composable
fun YapButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    variant: YapButtonVariant = YapButtonVariant.Primary,
    enabled: Boolean = true,
)
```

### Back goes through BackPressHandler

Every surface a back gesture should close (an overlay, a sheet, a pushed screen or pane) registers `BackPressHandler`
(`gui/components/BackPressHandler.kt`, over navigationevent-compose's `NavigationBackHandler`). One handler takes
Android's system and predictive back and, on the desktop, an Esc that no key handler consumed. `ScrimOverlay`
registers one for every overlay: it dismisses, or swallows back when the overlay has no dismiss. The last handler
composed and enabled wins, so compose an inner level's handler after its container's and enable it only while there is
something to pop: settings register their pane pop after the scrim's handler, the call over the whole window after the
shell's. Never use Compose's deprecated `BackHandler` or the activity's `OnBackPressedDispatcher`. A new surface needs
no Esc key handler of its own. The older surfaces that keep one (`ScrimOverlay`, the lightbox and the inbox popout)
consume Esc before the dispatcher sees it, so the two never both fire. An Esc handler without a back handler leaves
Android's back to whatever is beneath.

Sources: owner decision (2026-12-13, mobile plan Phase 5), code · confidence 90.
Evidence:

- `ScrimOverlay`, `Lightbox`, `InboxPopout`, `SettingsModal` (a pushed pane pops first) and `MainShell` (the stacked
  shell's back path, a call covering its chat or the window) register `BackPressHandler`.
- The dispatcher sends Esc as back only for an unconsumed Esc key-down; back and Esc were checked on a phone, a tablet
  and a narrow desktop window (docs/modules/mobile/plan.md Phase 5 outcome).

```kotlin
// After the scrim's handler, and enabled only while a pane is pushed.
BackPressHandler(enabled = compact && pushed) { pushed = false }
```

### Covering layers swallow taps

A layer drawn over interactive content (a full-screen panel, a sheet, a card on a scrim, a popout) swallows the
pointer events it doesn't use, with `Modifier.clickable(interactionSource = null, indication = null) { }` on its
container: the idiom of `YapDialogCard`, `YapModal` and `YapBottomSheet`. A background colour alone covers the content
beneath but lets its taps through.

Sources: owner decision (2026-12-13, mobile plan Phase 5), code · confidence 90.
Evidence:

- `YapDialogCard`, `YapModal` (on Compact), `YapBottomSheet`, `SettingsModal`, `InboxPopout`, `Lightbox`, `VideoPlayer`
  and `MainShell`'s full-screen side panel use the idiom.
- Found on a phone: the Compact search panel let a tap reach the pinned-messages button of the chat header beneath it
  (fixed in `MainShell`; docs/modules/mobile/plan.md Phase 5 outcome).
- `ScrimOverlay` swallows a tap whether or not it dismisses on it: without a dismiss (the recovery-key modal) it let
  taps through to the screen beneath (fixed in mobile plan Phase 6).

### Action menus: a popup for a pointer, a sheet for touch

A set of actions on one thing (a message, the Compact chat header's overflow) is built once as a
`List<ContextMenuItem?>` (a null is a divider) and shown two ways: a `YapContextMenu` popup at the pointer on the
desktop (right-click, a toolbar button), and on touch a bottom sheet holding a `YapActionList`
(`gui/components/YapActionList.kt`: 48 dp rows, an optional header, the same items) opened through `LocalOpenSheet`.
`MainShell` hosts that one sheet over the whole window, because a `ScrimOverlay` or `YapBottomSheet` fills only its
parent; a row or header opens it with `LocalOpenSheet.current { dismiss -> … }`. Picking an item dismisses the sheet
before running it. Other short-lived pickers that a phone shows as a sheet (the emoji picker on Compact) use the same
host.

Sources: owner decision (2026-12-13, mobile plan Phase 6), code · confidence 90.
Evidence:

- `MessageRow` builds `menuItems(...)` once for its popup and its long-press sheet (the sheet adds the link's and the
  previews' items); `ChatHeader`'s Compact More sheet and `ChatComposer`'s emoji sheet go through `LocalOpenSheet`.
- `MainShell` provides `LocalOpenSheet` next to `LocalOpenLightbox` and draws the `YapBottomSheet`.

```kotlin
val openSheet = LocalOpenSheet.current
openSheet { dismiss -> YapActionList(items, dismiss) { SheetHeader() } }
```

### Highlights go through yapClickable

A clickable row, link or small button that lights up uses `Modifier.yapClickable` (`gui/components/YapClickable.kt`): it
clips, paints the hover, pressed and selected colours and takes the click, so a highlight never has square corners. Rows
use its default shape, text links and small buttons `YapLinkShape`; `resting` is the colour of a button that has one
without the pointer. Don't pair a bare `clickable` with an unclipped element: its default indication paints a square.

A highlight it can't draw (a menu row on the accent, an image under a click, a message row whose toolbar draws a shadow
outside a clip) still has `YapRadius` corners: a `clip` before the `background` and `clickable`, or the shape passed to
`background`. Strips that run from edge to edge of a pane (a banner) stay square.

Sources: owner decision (2026-12-25), code · confidence 95.
Evidence:

- `NavItem`, `YapRadioRow`, `SpacePane`, `ReplyPreview`, `ScreenPicker` and `EmojiPicker` use it; `MessageRow` and
  `YapContextMenu` round their own.

```kotlin
Row(Modifier.fillMaxWidth().yapClickable(selected = open) { onOpen() }.padding(8.dp)) { … }
```
