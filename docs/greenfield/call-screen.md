# The call screen

**Status: approved 2026-12-26, being built.**

One view of a call for phones and the desktop, instead of the panel above the chat (`CallStrip`) and the video over the
window (`CallFullView`). Everyone is a tile, the call's buttons are at the bottom, and the rest is in a tray pulled up
from there. It changes only the GUI: no wire format, core API or permission.

## What the user sees

### The call view

| Part | Content |
|---|---|
| Top | The room, how many are in the call, the time. On a phone an arrow back to the chat; on the desktop split or full, whole window, and pop out for a large screen share |
| Middle | The tiles, all equal or one large with the others beside or below it |
| Bottom | Mute, camera, output (phone) or deafen (desktop), share, leave. A deafened phone shows it on the mute button |
| Tray | For the large video: its volume, turning it by 90° ([issue 54](https://github.com/kswiorek/YapYap/issues/54)), stop watching. For each person: their volume and mute for me. On a phone, deafen |

Buttons are icons with tooltips. A right-click or long press on a person opens the same volume and mute as today. On a
phone held sideways the large video fills the screen and the controls fade until a tap.

### Tiles

- **One tile per person.** It shows their camera; or their screen, if that is all we watch of them; or their picture.
- **Camera and watched screen together make two tiles**, next to each other.
- **A screen nobody here watches yet** is a LIVE badge and a Watch button on its owner's tile.
- **Our own share** is a tile saying who watches it. Its preview is off until clicked.
- **A screen in a window of its own** leaves a tile with a button to bring it back.
- **A click makes a tile large**, and another click undoes it. The first screen we start to watch becomes large by itself.
- A tile keeps today's marks: speaking ring, muted, deafened, muted for me, connecting or failed.

### Where it shows

| Where the user is | Shown |
|---|---|
| The call's DM or group room | **Split** by default: chat on the left, call on the right |
| The call's voice channel | **Full** by default: the call takes everything right of the room list |
| Any other room, in the space or outside | That room alone. The video goes on in the small picture-in-picture view ([issue 51](https://github.com/kswiorek/YapYap/issues/51)); until that is built, only the call bar remains |
| A live call we are not in | A slim bar above the chat: who is there, and Join. A voice channel shows the full view with Join in place of the buttons |

- **Switching:** a button changes between split and full, remembered per room. The whole-window button hides the room list
  too; Esc undoes it.
- **Split:** the call starts at 2/3 of the width. The border can be dragged between 40% and 80%, and its position is
  remembered for all rooms. The chat keeps at least 300 dp and the call 400 dp.
- **Too narrow for both** (always on a phone): one at a time. The chat then has a slim bar that returns to the call.
- **Member list:** in the split it opens over the chat, never as a third column.

### The call bar

`CallBar`, above the user's name, stays on every screen while in a call: the connection, the room (a click returns to it),
hang up, mute, deafen and camera. It gains one thing: while we share our screen, a button that stops it. Otherwise a share
could only be ended by going back to the call. On a phone it stays above the bottom navigation.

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
| `callPlacement(...)` | pure function | Split, full, one at a time, bar or picture-in-picture, from the open room, the call, the saved choice and the width |
| `CallTileView` | composable | How one tile looks, at any size. Replaces `ParticipantTile`, `VideoTile`, `ScreenTile`, `StreamPanel` and `FocusPanel` |
| `CallControls` | composable | The buttons, given which ones and how large. `MuteControl` and the others stay as they are |
| `CallTray` | composable | The settings of the large video and the people |
| `CallView` | composable | The four parts of the call view together |

| View | Tiles | Arranged by | Controls | Tray |
|---|---|---|---|---|
| Full, split, phone | all | `arrangeTiles` | all | yes |
| Popped-out window | one | – | – | the video's part |
| Picture-in-picture (51) | one | – | mute, leave | – |
| Call bar | – | – | mute, deafen, camera, stop sharing | – |

- **No platform code.** What a platform lacks is a missing capability, as today: `windows` null hides pop out, and
  `outputControl` null shows deafen in the bar instead. iOS gets the view with its calls.
- **State stays in `CallController`:** the large video (`focused`) and the popped-out ones. `fullView` goes, since the whole
  window shows the call view itself. The per-room choice and the border are saved in `UiPreferences`.
- **Watching cameras:** `showCameras` is told by one view today. With several (call view, small view), each says what it
  shows, and the controller watches all of these together, so moving between them does not restart a video.
- **Size of a frame:** `VideoView` reports the shape of what it draws. The turn of issue 54 swaps it there, so the tiles
  need not know of it.

## Order of work

1. `callTiles`, `arrangeTiles` and `callPlacement`, with tests for: few and many people, wide and upright videos, one or two
   columns, scrolling, every row of "Where it shows".
2. `CallTileView`, `CallControls`, `CallTray` and `CallView`, replacing `CallStrip` and `CallFullView`.
3. Split and full in `MainShell`, the slim bar, the saved choices, and the stop sharing button in `CallBar`.
4. Issue 54, then issue 51, on these pieces.

Steps 2 and 3 are released together. Rules 4 and 10 of §12.4 in [`av/design.md`](../modules/av/design.md) are updated
with them, and this text then moves to `docs/modules/gui/`.
