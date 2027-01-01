# 02 — Layout & adaptive behaviour

YapYap must ship on desktop, Android and iOS from one Compose codebase. Discord's web layout is a
fixed four-pane desktop canvas; its mobile apps are a completely different single-pane shell. The
plan is to build **one shell that collapses**, not two shells.

Reference numbers below are from the desktop capture at 1703 × 1090 CSS px. They are *starting
values*, not fixed widths.

---

## 1. The regions

```
┌──────────────────────────────────────────────────────────────────────────┐
│ 0  title bar / traffic-light drag region            (desktop only, 32)   │
├──────┬───────────────────┬───────────────────────────────────────────────┤
│      │                   │  3  room header                        (49)   │
│  1   │   2  room list    ├───────────────────────────────────┬───────────┤
│ rail │                   │                                   │           │
│ (72) │       (300)       │        4  message scroller        │  5  right │
│      │                   │                                   │   panel   │
│      │                   │                                   │  (300)    │
│      │                   ├───────────────────────────────────┤           │
│      │                   │  6  composer                (65)  │           │
├──────┴───────────────────┴───────────────────────────────────┴───────────┤
│ 7  user panel (56, bottom-left, spans rail+list)                          │
└──────────────────────────────────────────────────────────────────────────┘
```

| # | Region                                                   | Desktop reference                                   | Resizable | Collapsible                                     |
|---|----------------------------------------------------------|-----------------------------------------------------|-----------|-------------------------------------------------|
| 0 | Title bar                                                | 32 high                                             | —         | desktop only                                    |
| 1 | **Rail** — networks/accounts + primary destinations      | 72 wide; 40 px icons, 8 px gaps, 16 px side padding | no        | becomes a drawer below 600                      |
| 2 | **Room list** — search, sections, rooms, user panel      | 300 wide (measured 302 incl. 1 px divider)          | 240–360, dragged by its right edge and remembered | becomes the *only* pane in Compact |
| 3 | **Room header** — title, topic, actions, search          | 49 high, 8 px padding                               | no        | shrinks actions into an overflow menu below 720 |
| 4 | **Message scroller**                                     | fills                                               | —         | always                                          |
| 5 | **Right panel** — members (group rooms) or profile (1:1) | 264 (members) / 300 (profile)                       | 200–380   | toggleable; overlay below 1200                  |
| 6 | **Composer**                                             | 56 min height, 8 px form padding                    | —         | always                                          |
| 7 | **User panel**                                           | a 56 high card inset 8, avatar 32                   | no        | bottom nav on Compact                           |

Vertical rhythm of a message (cozy layout, the default):

```
highlight        8px around the avatar on the left and above, and below too with one line of text
left gutter      56px (8 + 40 avatar + 8), inside the highlight
right padding    24px
avatar           40px, centred on the name and the first line of text
name line        16px medium + 12px timestamp, centred on each other
body             16px / 20px line-height
row gap between groups  2px between highlights
```

Compact layout (Settings → Appearance → Chat message display): every message is one line of its time (in the 56 px
gutter; the full stamp is its tooltip), the author's name (120 px at most) and the text, without avatars, and groups sit
2 px apart. `MessageFrame` draws both layouts; search results and pins stay cozy.

---

## 2. Window size classes

> **Provenance note:** Discord's *web* client does not reflow — it is a fixed desktop canvas (it only
> has one narrow-mode hack at `max-width: 485px` for the member list). Their native mobile apps use a
> completely separate shell. So the breakpoints and collapse rules below are **authored
> recommendations** for YapYap, not captured values. The desktop reference numbers are measured.

Use these four classes (they map cleanly to Compose's `WindowSizeClass` and to Discord's own
breakpoint tokens 640 / 1024 / 1280):

| Class        | Width            | Shell                                                                                                                                                            |
|--------------|------------------|------------------------------------------------------------------------------------------------------------------------------------------------------------------|
| **Compact**  | `< 600 dp`       | One pane. Rail + room list live in a **drawer**; chat is a screen. Bottom navigation bar with 4 destinations. Member list and profile open as **bottom sheets**. |
| **Medium**   | `600 – 1023 dp`  | Rail + **one** pane. Room list and chat swap in a navigation stack; a back affordance appears in the header. Right panel is an overlay sheet.                    |
| **Expanded** | `1024 – 1149 dp` | Rail + room list + chat. Right panel is an **overlay** over chat, opened from the header button.                                                                 |
| **Wide**     | `≥ 1150 dp`      | Rail + room list + chat + **docked** right panel (default on for 1:1 rooms, opt-in for groups).                                                                  |

**As built** (`components/WidthClass.kt`, mobile plan Phase 5): Wide starts at **1150 dp**, not 1440. That is
where the side panel already docked before the classes existed, so the default 1280 × 800 desktop window keeps its
docked panel; the chat still gets ≥ 400 dp beside a 300 dp panel. The docked panel is on by default for every room,
not only 1:1 rooms. The class is measured after the interface zoom.

Extra rules:

- **Short windows** (`height < 600 dp`): settings become full-screen instead of a centred modal;
  the room header may collapse its topic line.
- **Min window size** (desktop): `360 × 480 dp`. Below that, let the OS clip.
- Never let a pane get narrower than its min: if the space is short, drop a pane, don't squeeze.

### What collapses, in order

1. Right panel docks → overlays, behind a header button (below 1150; authored as 1440 → 1200 → 1024)
2. Chat and room list stop being side-by-side (1024 → 600)
3. Rail becomes a drawer, bottom nav appears, sheets replace panels (< 600)

---

## 3. Compact shell (phones)

```
┌─────────────────────────────┐
│ ≡   Rooms            ⌕  ⋮   │  top app bar (56)
├─────────────────────────────┤
│  search / filter            │
│  ┌───────────────────────┐  │
│  │ avatar  Room name   • │  │  72 dp tall rows (touch)
│  │         preview  12:03│  │
│  └───────────────────────┘  │
│  …                          │
├─────────────────────────────┤
│  Chats   People   Settings  │  bottom nav (80 incl. safe area)
└─────────────────────────────┘
```

- Rows grow from 40 → **64–72 dp**, avatars 40 → 48 dp, hit targets ≥ 48 dp.
- No hover states. Replace the hover toolbar with **long-press → context sheet**.
- The composer sticks above the keyboard; use `imePadding()`. Enter is a new line and a button sends;
  the setting "Send with Enter", off on a phone, makes the keyboard's Enter send.
- Swipe-back pops the chat screen; the drawer edge-swipe opens the rail.
- Safe areas: `WindowInsets.safeDrawing` on the shell, `ime` on the composer.

**As built** (mobile plan Phase 5, `screens/shell/CompactShell.kt`): the top bar holds the menu (the drawer), the
app name and find (the quick switcher). The bottom navigation has four destinations: **Chats** (the room list),
**Friends**, **Inbox** and **You**; You opens a sheet with the account, Edit profile and Settings, the desktop user
panel's content. The drawer holds the rail's entries (Home, Friends, Inbox with its badge, the spaces in rail order
with folders flattened, New room, New space, Sponsor a device); reordering spaces and folders is desktop-only. Members and
profiles are a bottom sheet; search, pinned messages and threads cover the chat. Back (Android's, or Esc on the
desktop) pops the chat. On touch a swipe moves between the three (`ChatSwipe.kt`): to the right from the chat to its list
and from the list to the drawer, to the left back again, into the room last left at Home or in that space. The chat
follows the finger and counts as read only once it stands still. A swipe may start anywhere except the screen's edges,
where Android's gesture navigation takes it as back; what scrolls sideways itself comes first. Where the search, pinned
or thread panel covers the chat nothing swipes.

**Behind the system's bars.** The app ends at the status bar and the navigation buttons, so each screen names the colours
of its edges with `SystemBars` (`components/SystemBarColours.kt`) and `AppRoot` paints the strips behind the bars in them;
a scrim dims them like the rest. The scrims, `YapModal`, `YapBottomSheet` and `NavPanel` do it for what is built on them.

**As built, touch** (mobile plan Phase 6). Sizes follow the width class: on Compact the room rows are 64 dp with
40 dp avatars, the chat header is 56 dp with 48 dp icon targets (back, call, search, members, and a More sheet for
threads, pinned and leaving), and the settings nav rows are 48 dp. In a direct message the header shows the person's
picture with their presence, at every width. Behaviour follows the input (`touchInput()`,
`gui/platform/TouchInput.kt`: Android and iOS):

- A long-press on a message opens its actions as a bottom sheet (`components/YapActionList.kt`, opened through the
  shell's `LocalOpenSheet`), under the author and time: on a link, Open link and Copy link come first; then the
  message's own actions; then "Hide link previews" when it shows any. Messages are not text-selectable on touch
  (Copy text is in the sheet); a code block's copy button is always shown.
- The composer has a send button and 48 dp buttons; the soft keyboard's Enter adds a newline. The emoji picker is a
  sheet on Compact and the popup elsewhere. Mention and room autocomplete sit above the composer, so above the keyboard.
- Insets: the activity is edge-to-edge with `adjustResize`, and `AppRoot` pads by `WindowInsets.safeDrawing`, which
  includes the keyboard, so the whole shell shrinks above it. A message list that showed its newest message keeps
  showing it when the keyboard opens (`EndFollowState.kt`).
- Settings hide Keybinds and push-to-talk. A sheet is at most 640 dp wide and centred on a tablet.

---

## 4. Rail behaviour (desktop)

The rail is the most "Discord" element and the least obvious to map (YapYap has no servers).

- Width 72, background *one step darker* than the list, 8 px top padding.
- Items are 40 × 40 circles (48 on hover is **not** Discord — Discord keeps 40 and only rounds the
  square; the corner radius animates 50 % ↔ 16 px on hover). Keep 40.
- A 4 px white pill on the left edge marks the selected item; a dot marks unread.
- Tooltip on hover with the item name, anchored to the right.
- Scrolls vertically when overflowing; hides the scrollbar.

**YapYap mapping (recommended):**

- top: YapYap/network icon (home) → room list
- then: **Pinned rooms** or **favourites** as round icons
- bottom: add/invite (opens QR invite), settings

See `06-yapyap-mapping.md` §"Rail" for the reasoning.

---

## 5. Panel behaviour

**Room list**

- Header: 49 px, contains a full-width "Find or start a conversation" button (secondary, 32 px).
- Section headers: 12 px semibold, uppercase, muted, 8 px top / 4 px bottom, with a `+` action.
- Rows: 8 px radius, 8 px horizontal inset, min 40 px tall; two lines for DM/groups with a preview
  line, one line for plain rooms.
- Selected row: `mod-strong` fill, text goes to `#fff`, no left border (Discord does **not** use an
  accent bar on rows).
- Unread: name is `#fff` **semibold** + a 8 px white dot on the left; mentions add a red pill
  badge on the right.

**Right panel**

- Member list: groups virtualised by role ("Online", "Offline"); 32 px rows, 32 px avatars,
  8 px radius on hover, name 14 px, status text 12 px dimmed.
- Profile panel (1:1): banner 120 px (blurred/gradient fallback when no image), 80 px avatar
  overlapping the banner, name 20 px semibold, handle 14 px muted, badges row, then sections.

**Composer**

- Rounded 8 px, background `#393a41` (one step lighter than chat).
- Left: 32 px circular `+` (attach). Right: emoji (and nothing else you can't implement).
- Placeholder: `Message @name` for 1:1, `Message #room` for groups, `Message` otherwise.
- Grows from 56 px to 50 % of the panel height, then scrolls internally.

---

## 6. Scrolling

- Each pane owns its scroll state; only the message list auto-sticks to the bottom.
- A message list at its very end stays there whatever makes its content grow or the list shorter: a new message, a
  picture that loads, the soft keyboard. Within half its height of the end, a new message brings it down. Further up
  the reader keeps their place and a floating "Jump to present" pill shows (`EndFollowState.kt`; chat and threads).
- One's own message always brings the list to the present.
- Scrollbars: 8 px wide, thumb `#7d7e87`, track transparent, only visible while scrolling on
  touch, always visible on desktop when hovered.
- Message list uses reverse layout or a sticky-bottom list so prepending history doesn't jump.

---

## 7. Layering (z-order)

| Layer | Content                              |
|-------|--------------------------------------|
| 0     | shell panes                          |
| 10    | sticky headers, jump-to-present pill |
| 20    | tooltips                             |
| 30    | popouts (profile card, emoji, menus) |
| 40    | modals                               |
| 50    | toasts                               |
| 60    | drag-and-drop overlay                |

Scrim only under modals (`#000` @ 72 %) — menus and popouts have no scrim in Discord.
