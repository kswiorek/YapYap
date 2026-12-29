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
dialog, leaving a room, an incoming call, the screen picker). A screen that needs more than that
switch reads `LocalWidthClass` too: create room and add members give their list the free height on Compact, the
profile editor drops its height cap. Height stays a local measurement: settings also fill a window under 600 dp high.

```kotlin
YapModal(onDismiss = onClose, maxWidth = DIALOG_MAX_WIDTH) {
    // A card up to DIALOG_MAX_WIDTH on wider windows; the whole window on Compact.
}

val compact = LocalWidthClass.current == WidthClass.Compact
```

Source: owner decision, 2026-12-13; docs/modules/gui/02-layout-and-adaptive.md §2.

### Behaviour follows the input, size the width class

The two rules split cleanly. **Layout follows the width class**: the shell and dialogs read `LocalWidthClass` for how
many panes, a sheet or popup, row heights, header and icon layout, and list spacing. **Input-dependent behaviour
follows `touchInput()`** (`gui/platform/TouchInput.kt`, an `expect fun`: true on Android and iOS, false on the desktop):
a long-press for a message's or space room's actions, the composer's send button, text selection, affordances shown on
hover (a touch counterpart, or always shown), settings that only a keyboard or mouse can use (Keybinds, "Send with
Enter", push-to-talk), and **the size of a tap target**. On touch every clickable is at least 48 dp, given in one
place: the `Yap*` controls apply `Modifier.yapTouchTarget()` (`gui/components/YapTouchTarget.kt`), which pads the
target on touch and leaves it unchanged with a pointer. A touch tablet therefore gets 48 dp targets at Medium or Wide
while a narrow pointer window keeps the desktop sizes; the desktop does not change. Never branch an input behaviour on
the width class (a tablet is touch at Medium or Wide, a narrow desktop window is a mouse at Compact).

```kotlin
val touch = touchInput()                                     // long-press, send button, tap-target size
val compact = LocalWidthClass.current == WidthClass.Compact  // row heights, sheet or popup, layout
```

Source: owner decision, 2026-12-13, 2026-12-16; docs/modules/mobile/plan.md.
