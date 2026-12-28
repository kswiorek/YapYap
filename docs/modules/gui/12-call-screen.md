# The call screen

One view of a call for phones and the desktop. Everyone is a tile, the call's buttons are at the bottom, and the rest is
in a tray pulled up from there. It is the GUI's alone, on `runtime.calls` and `media.showVideo`
([`av/design.md`](../av/design.md) §12.4). **Not built yet:** the system's small window on iOS
([issue 52](https://github.com/kswiorek/YapYap/issues/52)).

## What the user sees

### The call view

| Part | Content |
|---|---|
| Top | The room, how many are in the call, the time. An arrow to the chat where only one of the two fits, or to a room list the call covers. On the desktop split or full, and whole window |
| Middle | The tiles, all equal or one large with the others beside or below it |
| Bottom | Mute, camera, output (phone) or deafen (desktop), share, leave. A deafened phone shows it on the mute button |
| Tray | On touch, for the large video: its volume and stop watching. For each person: their volume and mute for me. On a phone, deafen |

Buttons are icons with tooltips. A right-click or long press on a person opens the same volumes and mute.

### The whole screen

- **On a phone** the large video has a fullscreen button. The video then has the screen to itself: no system bars, the
  controls fade until a tap, and the screen stays on. A wide video turns the app on its side, however the phone is held
  and with its rotation locked. Back returns to the call. It ends with the video.
- **A phone held sideways** shows the large video the same way without the button.
- **Zoom:** a pinch or a double tap, then a drag, to read a shared screen. Up to 8 times.
- **On the desktop** it is a window of its own, so the app stays usable on another screen:
  - **In:** the fullscreen button on a large screen share, or in a popped-out window its button, F11 or a double-click. A
    camera has no window, so no fullscreen.
  - **What shows:** the video alone. The control bar and the pointer come with a move of the mouse and go 3 s after the last.
  - **Out:** the button, F11, a double-click or Esc, back to where it was entered: the call or the window.
  - **Which screen:** the app's. With several screens a button moves it to the next, where it opens from then on. macOS
    has no such button: its own fullscreen fills the screen the window is on.
  - The screen does not turn off or lock meanwhile. The scroll wheel zooms.

### Controls on a watched screen

- **With a pointer** a large screen share has a bar over its lower edge while the pointer moves over it: LIVE and whose it
  is, its volume with a mute button, turn left and right, stop watching, pop out, fullscreen. A window of its own has the
  same bar, with the microphone in place of pop out. A large camera has the turn buttons.
- **With touch** the turn and fullscreen buttons stay on the large video, and the turn buttons are at the top of the whole
  screen. The volume is in the tray.
- **Turning** goes by 90 degrees, for this viewer only, and holds wherever the video shows, until it ends or is no longer
  watched.

### Tiles

- **One tile per person.** It shows their camera; or their screen, if that is all we watch of them; or their picture.
- **Camera and watched screen together make two tiles**, next to each other.
- **A screen nobody here watches yet** is a LIVE badge and a Watch button on its owner's tile.
- **Our own share** is a tile saying who watches it. Its preview is off until its button is clicked.
- **A screen in a window of its own** has no tile. A strip above the tiles stands for it, with its volume, a button to
  bring it back and one to stop watching.
- **A click makes a tile large**, and another click undoes it. The first screen we start to watch becomes large by itself.
- A tile carries the marks: speaking ring, muted, deafened, muted for me, connecting or failed.

### Where it shows

| Where the user is | Shown |
|---|---|
| The call's DM or group room | **Split** by default: chat on the left, call on the right |
| The call's voice channel | **Full** by default: the call takes everything right of the room list |
| Any other room, in the space or outside | That room, with the call's video in the small window |
| Another app (Android) | The call's video in the system's picture-in-picture window |
| A live call we are not in | A slim bar above the chat: who is there, and Join. A voice channel shows the full view with Join in place of the buttons |

- **Switching:** a button changes between split and full, remembered per room. The whole-window button hides the room list
  too; Esc undoes it.
- **Split:** the call starts at 2/3 of the width. The border can be dragged between 40% and 80%, and its position is
  remembered for all rooms. The chat keeps at least 300 dp and the call 400 dp.
- **Too narrow for both** (always on a phone): one at a time. The chat then has a slim bar that returns to the call.
- **Member list:** in the split it opens over the chat, never as a third column.

### The small window

One video of the call goes on over the rest of the app while the call's own view does not show.

- **Which video:** the large one, else a watched screen, else the camera of whoever talks, else anybody's, and our own
  last. A new talker has to speak for 1.5 s first. A popped-out screen stays in its window. Without a video there is
  no small window.
- **Moving it:** it can be dragged anywhere inside the app, and its place is remembered as a part of the way across, so it
  fits any window size. It takes the shape of its video and always the same area.
- **Its buttons:** back to the call, close, mute and leave. They show under a pointer, or for a while after a tap. A
  click on the video goes back to the call; with touch the button does.
- **Closed**, it stays away until the call's view has been open again. The screens we watch stop then, with their sound,
  unless they have a window of their own.

**On Android, leaving the app** with a video in the call turns it into the system's picture-in-picture window. The system
draws its own close and expand buttons there, and mute and leave are ours. Expanding goes back to the call. Closing
leaves the call running with sound only, and Android then takes our camera away. If the video goes away and none
follows within 5 s, or the call ends, the window closes.

### The call bar

`CallBar`, above the user's name, stays on every screen while in a call: the connection, the room (a click returns to
it), hang up, mute, deafen and camera, and while we share our screen a button that stops it. On a phone it stays above
the bottom navigation.

## Arranging the tiles

**With a large video**

1. It keeps its own shape and is as large as the space allows.
2. The people go beside it or below it, whichever leaves it larger. Beside wins unless below gives over 15% more area.
3. Width the video cannot use goes to the people: a second column once two normal tiles fit, never a third.
4. Tiles with a video come first, always 16:9 and never under the normal size (208 dp wide, 104 dp on Compact).
5. The others shrink if needed: beside the video down to a 64 dp high row with picture and name, below it to a square.
6. If they still do not fit, they scroll.

**Without one:** a grid of equal 16:9 tiles with the number of columns that makes them largest. Once they would be under
the normal size, they stay at it and scroll.

- **Order:** videos first, then by when people joined. Speaking never reorders. Someone speaking out of view is named at the
  edge of the list.
- **Shape of a video:** taken from its frames; 16:9 until the first arrives. A phone turned during a call rearranges the
  tiles.

## Reusable pieces

Each question is answered once. The views below differ only in which pieces they put together.

| Piece | Kind | Answers |
|---|---|---|
| `callTiles(...)` | pure function | Who and what is shown: the call, what we watch and what is popped out become a list of `CallTile` |
| `arrangeTiles(...)` | pure function | Where: tiles, space and the large video's shape become rectangles and a scroll direction. Plain numbers, no Compose layout |
| `callPlacement(...)` | pure function | Split, full, the bar or nothing, from the open room, the call, the saved choice and the width |
| `CallTileView` | composable | How one tile looks, at any size |
| `CallControls` | composable | The buttons in a row. `CallBar` uses the same single ones (`MuteControl` and the others) |
| `CallTray` | composable | The settings of the large video and the people |
| `BareVideo` | composable | A video whole on black: the small windows |
| `ZoomableVideo` | composable | A `BareVideo` that zooms, on the lightbox's `ZoomState`: the popped-out window, and the whole screen |
| `FullScreen` | platform interface | On a phone: hides the system's bars and turns the app on its side |
| `StreamWindows` | platform interface | On the desktop: a stream's own window, and its fullscreen |
| `StreamBar`, `PointerControls` | composable | The controls of a watched screen, and when a pointer shows them |
| `Turn`, `Modifier.turned` | value, modifier | A picture turned by 90 degrees, still in its shape; the lightbox uses it too |
| `ControlsOverVideo`, `rememberFadingControls` | composable | Controls over a video, and when touch shows them |
| `smallVideo(...)` | pure function | The one video the small windows show, picked from the `CallTile`s |
| `SmallCallSpot`, `smallCallSize` | plain numbers | Where the small window is, and how large |
| `SmallCallWindow` | composable | The small window inside the app |
| `PictureInPicture` | platform interface | The system's small window: it is offered a picture and says when it shows |
| `CallView` | composable | The four parts of the call view together |

| View | Tiles | Arranged by | Controls | Tray |
|---|---|---|---|---|
| Full, split, phone | all | `arrangeTiles` | all | yes |
| Popped-out window | `ZoomableVideo` | – | `StreamBar` | – |
| Small window | `BareVideo` | dragged | mute, leave, back to the call, close | – |
| System's small window | `BareVideo` | the system | mute, leave | – |
| Call bar | – | – | mute, deafen, camera, stop sharing | – |

- **No platform code** but the system's small window and the whole screen. What a platform lacks is a missing
  capability: `windows` null hides pop out, `outputControl` null shows deafen in the bar instead,
  `LocalPictureInPicture` null leaves only the small window inside the app, and without `LocalFullScreen` and
  `LocalStreamWindows` there is no fullscreen button. iOS gets the view and both of those with its calls.
- **Fullscreen on the desktop** (`WindowFullScreen`) goes the system's way. Linux takes Java's own, and gives the
  window a new native one on the way out: Java leaves the old without its title bar, or with its content out of place. On Windows that one
  minimises the window as soon as another is used, so the window loses its frame and covers the screen instead. On macOS
  it takes the display from every other app, so the system's own fullscreen serves (`com.apple.eawt`).
- **The system's window** shows the app itself on Android (`ActivityPictureInPicture`), so while it is `active` the shell
  covers everything with the video. iOS draws frames into a window of the system's instead: `active` stays false there,
  and its implementation has to get the video, and keep it watched, off screen.
- **State stays in `CallController`:** the large video (`focused`), the popped-out ones, the turned ones and the `talker`. The per-room
  choice, the border, the small window's place and the screen a stream was moved to are saved in `UiPreferences`; whether the chat shows in place of the
  call, the whole window or screen, and that the small window was closed, are not.
- **In the code:** `ShellCalls` holds what every part of the shell shows of the calls; `CallPane` draws the open room's, and
  `SmallCall` the small window's.
- **Watching cameras:** the shell tells `showCameras` from the placement (`WatchShownCameras`), not the view itself, so going between split,
  full and the whole window does not restart a video. Off screen nothing is composed, so the app's lifecycle
  (`setOnScreen`) stops them there.
- **Size of a frame:** `VideoView` reports the shape of what it draws.
