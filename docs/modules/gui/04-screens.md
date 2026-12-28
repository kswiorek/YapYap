# 04 — Screens

Every screen below lists: what it is for, its structure, its states, and the runtime calls behind
it. Wireframes are ASCII; the real reference shots are in [`assets/screens/`](assets/screens).

Floating surfaces (menus, tooltips, toasts, popouts, quick switcher) are catalogued separately in
[`10-windows.md`](10-windows.md); this file covers the full-page screens. Screens that are not
backed by the backend yet are **stubs** — they exist, with real chrome and placeholder content (`10-windows.md` §17,
`03-ux-patterns.md` §8).

Screen IDs are stable — use them in commit messages and tests.

---

## S0 — Boot & lifecycle

`orchestrator.state: StateFlow<OrchestratorState>` drives everything. Build one `AppRoot` that
switches on it; never let a screen assume `Running`.

| State                   | Screen                                                            |
|-------------------------|-------------------------------------------------------------------|
| `Created`               | Splash (logo, 1 line) → immediately transitions                   |
| `SetupRequired`         | **S1 Setup**                                                      |
| `Starting`              | Splash + progress line (`Starting network…`, `Recovering state…`) |
| `Running`               | **S5 Main shell**                                                 |
| `Stopping` / `Stopped`  | Splash with `Stopped` + `Restart` / `Reset`                       |
| `ResetRequired(reason)` | **S4 Reset**                                                      |
| `Failed(cause)`         | **S4 Failure**                                                    |

Splash: `#2c2d32` background, 64 px mark, app name `heading/xxl`, subtitle `body/sm` muted,
indeterminate 2 px brand bar under the logo. No spinner rings.

---

## S1 — Setup (first run)

Full-screen, no rail, no list. Centred card max 480 dp, background `#2c2d32`, no card chrome —
Discord's login is a floating form on the app background.

**Step 0 — choose path** (4 large choice rows, each 72 dp, icon + title + one-line description):

| Choice                        | `SetupIntent`                | When                                     |
|-------------------------------|------------------------------|------------------------------------------|
| Create a new network          | `Genesis`                    | first user, becomes OWNER                |
| Join with a new account       | `NewAccountFirstDevice`      | newcomer sponsored by an existing member |
| Add this device to my account | `AddDeviceToExistingAccount` | second device for an existing account    |
| Restore from recovery key     | `ImportAccountRecoveryKey`   | disaster recovery                        |

**Step 1 — details**: display name (required, 2–32 chars), device name (defaults to platform).

**Step 2 — progress**: a vertical stepper, 4 rows, each `○ pending / ● done / ✕ failed`:
`Creating keys → Contacting network → Publishing identity → Syncing`. Cancel is available only
before the publish step (calls `onboarding.newcomerCancelOnboarding()`).

**Step 3 — result**:

- If the current node is a *newcomer*, show the **QR invite** (S3) so a sponsor can scan it, with
  `Waiting for a sponsor…` and a cancel link.
- If `SetupResult.recoveryKey != null`, show **S2 Recovery key**.
- Else → S5.

Errors are inline above the primary button, never a dialog. Button stays enabled so the user can
retry.

---

## S2 — Recovery key (show once)

Modal (medium 602) over the setup background.

```
┌──────────────────────────────────────────────┐
│  Save your recovery key                   ×  │
├──────────────────────────────────────────────┤
│  This is the only way to recover your        │
│  account if you lose every device.           │
│                                              │
│  ┌────────────────────────────────────────┐  │
│  │  ABCD-EFGH-IJKL-MNOP-QRST-UVWX        │  │  ← 14 mono, selectable
│  └────────────────────────────────────────┘  │
│  [ Copy ]  [ Download .txt ]                 │
│                                              │
│  ☐ I have stored my recovery key safely      │
│                                              │
│                          [ Continue ]        │
└──────────────────────────────────────────────┘
```

- The key is **never** shown again; if the user closes the app, show a warning in Settings that it
  was not acknowledged.
- Continue is disabled until the checkbox is ticked.
- `Copy` shows a success toast; `Download` writes `yapyap-recovery-<date>.txt`.

---

## S3 — QR invite

Two modes share one component.

**Show mode** (sponsor generates / newcomer shows identity): white 280 × 280 QR on a `#fff` rounded (12) card (the invite base64 text; QR at error correction M), room name
above, `heading/sm` caption below, `Copy invite` secondary button.
The rest of the screen is dimmed. The QR encodes `SetupResult.inviteBytes` or the sponsor's payload;
the GUI never parses it.

**Scan mode** (sponsor scans a newcomer): camera preview in a 1:1 letterbox with a 280 dp rounded
cut-out and corner brackets; manual "paste invite text" fallback underneath. On success:
`onboarding.sponsorNewcomer(bytes, admin = false)` and a checkbox `Grant admin to this account`.

Result mapping:

- `Sponsored(...)` → success toast + close
- `MalformedInvite` → inline error "That code isn't valid — ask for a fresh one"
- `NotAdmin` → inline error + hide the admin checkbox

---

## S4 — Reset / Failure

**ResetRequired (reason)** — full screen, warning icon 48 in `#fcb529`, `heading/xl` "This device
has been removed from the network" (or the ban wording), one paragraph of what happened, then
`Reset app` (danger) with a type-to-confirm. `resetApp()` wipes local data.

**Failed (cause)** — error icon, `heading/xl` "Something went wrong", collapsible technical details (`body/xs` mono,
selectable, copy button), `Retry` primary and `Reset` secondary.

---

## S5 — Main shell

See [`02-layout-and-adaptive.md`](02-layout-and-adaptive.md) for regions and collapse.

### S5.1 — No room selected

```
┌──────┬───────────────┬──────────────────────────────────────────┐
│ rail │  room list    │                                          │
│      │               │            ✦  (brand-tinted mark)        │
│  ◉   │  …            │        Pick up where you left off        │
│  ◯   │               │   ┌────────────┐ ┌────────────┐          │
│  ◯   │               │   │ Alice      │ │ Dev room   │          │
│      │               │   │ 2h ago     │ │ yesterday  │          │
│      │               │   └────────────┘ └────────────┘          │
└──────┴───────────────┴──────────────────────────────────────────┘
```

Background is chat colour with a very faint brand radial tint (5 % opacity) behind the mark.
Show up to 4 recent rooms as 240 × 88 cards (`mod-subtle`, 12 radius, hover → `mod-hover`).

**Rail destinations:** Home (this view) · Friends *(stub, W24)* · Inbox *(stub, W28)* · pins ·
invite · settings. See `06-yapyap-mapping.md` §2.

**Data:** `rooms.rooms` (space rooms included; Home lists the ones with no `spaceId`), `messaging.roomPreview` per room,
local `lastOpenedAt`.

**States:** empty → no cards, single primary "Start a conversation"; loading → skeleton cards.

### S5.2 — Room chat

Already specified in `02` (layout) and `03` §1 (behaviour). Additions:

- **Header**: room avatar 24, name 16 medium, divider dot, topic/preview 14 muted (single line,
  ellipsis). Right side: member-list toggle (24), search (24), overflow (24). On `Expanded` and
  below, search collapses into an icon.
- **Group rooms** show a stacked avatar; 1:1 shows a single avatar with status ring.
- **Announcement bar** slot under the header (uses `#8ebefa` @ 8 % fill) for sync warnings.

---

## S6 — Right panel

### S6.1 — Members (group rooms)

```
Members — 5
── Online ─ 3 ──────────────
 ● Alice        Owner
 ● Bob          Admin
 ● Carol
── Offline ─ 2 ─────────────
 ○ Dave         last seen 2h
 ○ Eve
```

- Group header 12 px semibold uppercase muted, 16 px top padding.
- Rows 40 px, avatar 32 with status dot, name 14 medium, role chip 12 (`Owner` brand, `Admin`
  `mod-subtle`).
- Hover → `mod-subtle`, click → profile popout.
- Owners/admins get a context menu with the admin actions they're allowed to perform.

**Data:** `rooms.room(roomId).members` joined with `identity.accounts`; live via `rooms.rooms`.

### S6.2 — Profile (1:1)

Banner 120 (deterministic gradient), avatar 80 overlapping by 40, name 20 semibold, handle 14
muted, presence line, then sections separated by 1 px `mod-subtle`:

- `Member since` (from `AccountView` if available; otherwise omit the section entirely)
- `Devices` — list of `DeviceView` with type icon + last seen (self only)
- Actions: `Remove friend` and `Block` render as **stub actions** with the `Soon` chip (`03-ux-patterns.md` §8.3) — the
  relationship model is planned, so the shelf exists now.

---

## S7 — Create room

Modal (medium 602) / full-screen sheet on Compact.

```
┌───────────────────────────────────────────────┐
│  Create a room                            ×   │
├───────────────────────────────────────────────┤
│  To:  [ Alice × ] [ Bob × ]  [ + Add ]        │
│                                               │
│  Room name (optional)                         │
│  ┌─────────────────────────────────────────┐  │
│  │                                         │  │
│  └─────────────────────────────────────────┘  │
│                                               │
│                          [ Create ]           │
└───────────────────────────────────────────────┘
```

- Member picker: search + multi-select list of `identity.accounts` (exclude self, show role chip).
- Create disabled while the member set is empty.
- `CreateResult.Refused(UNKNOWN_MEMBER)` → inline "That account isn't synced yet."
- After `Created`, close and navigate to the room.

---

## S7b — Spaces (sidebar, create space, create space room)

Source: `SpacesController` over `OrchestratorRuntime.spaces` (docs/modules/spaces/spaces.md, plan C1.14). The rooms come from
the one room list: `RoomsController.items` holds a `RoomListItem` for every room the core lists, space rooms included
(`details.spaceId`, effective `details.archived`, `hidden` from the local prefs); `MainShell`, `MessageNotifier`,
`TaskbarBadgeController`, `ShellSelection` and `SpacePane` read it and no other room source, and
`SpacesController.spaces`
only groups its rows under each `SpaceDetails` in the space's room order (no reads, so an incoming message re-reads
previews in `RoomsController` alone). A room the core does not list (control room, broken link) is in no surface and
never notifies.

- **Rail.** Home, Friends and Inbox stay fixed on top, then a short divider, then the spaces in a region of their own
  that scrolls (wheel and drag, no visible scrollbar), then the add-space and sponsor buttons fixed at the bottom.
  A space is a 48 dp icon (its icon picture once that file is held on this device, else its initials on a gradient): a
  circle that turns into a rounded square on hover and
  while selected, a left pill (tall selected, medium hovered, a dot when an unmuted, unhidden room is unread), a red
  badge counting the rooms with a mention, the name as tooltip, dimmed when archived. A folder is a tinted rounded
  square showing up to four mini icons (the spaces' pictures where they have them; click opens it); open, it is a
  tinted column with a folder glyph (click closes it) above its spaces. Right-clicking a folder (`FolderMenuHost`)
  offers a colour from the role palette (`SpaceRoles.PALETTE`) and Rename, plus the default colour once one is set:
  the colour tints the folder, the name replaces the member list in a closed folder's tooltip and is written beside the
  glyph of an open one (ellipsised in its ~36 dp, the full name is the tooltip of that text on hover); a blank name
  clears it. Both are `SpaceRailEntry.Folder.name` / `colour` in the account's
  settings (`SpaceRail.styleFolder`, `SpacesController.styleFolder`). A closed folder aggregates the pill and badge
  of its spaces. Order and folders are
  the same on all devices of the account ([`self-room.md`](../self-room.md) §3; `SpaceRail`, reconciled with the spaces
  that exist); which folders are open is device-local (`UiPreferences.openFolders`).
- **Rail drag and drop.** Press and drag an icon or a folder: it follows the pointer; between icons an insertion line
  shows where it lands, over the middle half of a space the target is ringed (stack: a new folder, or into the
  target's folder; over a closed folder: into it). Folders move between top-level entries only. A click without a
  drag selects. The target is resolved by the plain function `resolveRailDrop` over the icons' extents.
- **Room list.** The rooms outside spaces, pinned ones first, are listed under one `RoomListView`: the main list, whose
  entries open Message requests and Blocked. The archived rooms are a section at the main list's end, folded each time a
  window opens; its header counts the unread ones while folded. A right click or long press on a room opens its menu
  (`roomMenuOptions`): Pin, Mute, Archive, Leave. Notes to self is always in the main list. What archiving means is in
  [`self-room.md`](../self-room.md) §5.
- **Space pane.** Opening a space replaces the Home room list with `SpacePane` (same width, call bar and user panel
  below): a 48 dp header with the space name (opens the space profile), an invite button for whoever may invite, and
  "+" creating a room for owner/admin of a space not archived (new rooms would be born archived), and a "..." menu
  with "Leave space" (see Leave space below), then the **room
  tree** (`SpaceRoomTree`, state layer, from the control room's room metadata): the uncategorised rooms first, then a
  collapsible section per category, then a collapsed "Archived" section. Room metadata is `category` (a name; blank or
  missing = uncategorised) and `order` (one `FractionalOrder` key across the whole space). Rooms sort by a valid key;
  rooms without one follow the keyed ones in the core's space order, which also breaks key ties. Categories appear in
  the order of their first room; there is no category list. Archived rooms (the room's effective `archived`) leave
  the tree for the Archived section, except in an archived space, where every room is archived and the tree stays. A
  row is `#` or a speaker icon, the live-call icon on voice rooms only, and a menu. Hidden rooms sit behind a `Show N
  hidden` toggle (a category left with only hidden rooms has no header). Folded sections and revealed hidden rooms
  are per window, never saved. Broken links are not listed (core filters them).
  Admins (owner/admin) edit the tree through `SpacesController`: dragging a room (`ReorderDrag`, the same drag as the
  role list's) moves it in a draft of the rows, passing a category header changes its category, and the drop writes
  `order` through `setRoomMetadata` only to the rooms that must change (`FractionalOrder.reorder`, like the roles)
  plus `category` when the section changed, one call per room, stopping at the first refusal; a drop where it started
  writes nothing. The room menu gains "Move to category…" (`MoveToCategoryDialog`: a chip per category, "No
  category", or a typed new name; the room goes to the end of it) and Archive/Unarchive (`setRoomArchived`; not in
  an archived space, where the room's own flag is not known); a category header's menu has "Rename category"
  (`RenameCategoryDialog`; rewrites `category` on each room of it, archived ones too; a blank name removes it).
- **Selection.** The shell remembers the last room per destination (Home and each space) for the window. Opening a space
  shows its remembered room if it is still there, else its first visible text room, else the empty state with the
  space name. A room selected from anywhere (search, quick switcher, mention, call bar, incoming call) switches to the
  pane that lists it (`destinationOf`). Keyboard room navigation walks the visible rooms of the current pane.
- **Home.** The standalone rooms only. Space invitations live in the Inbox popout (below).
- **Inbox.** The bell opens a popout on the Invitations tab, followed by Unread, Mentions and Scheduled. Unread and
  Mentions list, as sidebar rows that open the room, the rooms that would notify (Main list, not muted or hidden)
  with an unread message or whose latest message mentions you; each tab counts them. Scheduled stays empty under a
  Soon chip. The Invitations tab lists the pending offers (`"<inviter> invited you to <space>"`, the time received, Join
  and
  Dismiss; the core enforces the TTL). Once the local account has accepted (`SpaceOfferView.joining`) the row shows
  `Joining…` instead of the buttons, and `SpacesController.acceptOffer` ignores such an offer. The tab label counts
  the offers not yet joining; the rail's bell counts those plus the Mentions rooms (`inboxBadgeCount`).
- **Members in a space room.** The Members button shows `SpaceMembersPanel`: the space's `ACTIVE` members grouped by
  role only (`spaceMemberGroups`): one group per hoisted custom role in role order (header = role name and count),
  each member under their highest hoisted role, everyone else in a final "Members" group. The owner carries a crown
  and admins a shield beside the name, in whichever group they land. A name takes the colour of the member's
  highest-ordered custom role that has one (also on message authors in a space room, `MessageContext.nameColours`;
  the thread and search panels keep the default colour). Each row opens the profile, which shows the member's custom
  roles as colour-dotted chips in role order (`ShellDialog.UserProfile.spaceId` says which space). Membership follows
  the space, so there is no add or manage here.
- **Space profile.** Clicking the space name opens `SpaceProfileModal`, a modal like a user's profile: the banner
  picture (a gradient when there is none), the icon (picture or initials), name, member and room counts, the description
  (the `description` text entry; "No description"
  when absent), an archived notice, then "Invite people" for whoever may invite and, for owner/admin (also in an
  archived
  space: structural management stays live, spaces.md §C.6), "Manage space" opening `ManageSpaceDialog`, which has the
  size and shape of the settings window (both sit on
  the shared
  `NavPanel`: header with close, 253 dp nav column, pane, optional footer; below 600 dp wide the nav comes first and a
  selection pushes the pane with a back button). The nav has a "Space" group with Overview (the icon and banner, name
  and description; a blank
  description removes the entry; clicking the icon or the banner picks an image, prepared like a profile's avatar (512
  px square) or background (1600 px), with remove and undo buttons on each, held in `SpaceDraft.media` and
  discarded with the draft when replaced, reset or dismissed) and a "Roles" group: the default role ("Everyone" unless
  it has a `name`), the custom
  roles highest first, each with its colour dot, and a "New role" item that adds one at the top (temporary local id)
  and selects it. A custom role is reordered by dragging it in the nav (it moves in the draft each time it passes a
  neighbour's middle, `ReorderDrag`); the selected one also shows up/down buttons. The pane of a role has the
  sections
  Display (name, a 10-colour palette or none, "Show members separately" hoist for custom roles), Permissions
  (`RoleAccessMatrix`), Members (custom roles: the holders with a remove button and a `MemberPicker`) and a "Delete
  role" row (custom roles; a confirm dialog, then the role leaves the draft and the selection falls back to Overview).
  The default role is renamed and given access, never moved, hoisted, assigned or deleted.
  Overview also has the join policy switch "Open — any member can share an invite" (`SpaceDraft.joinPolicy`, a draft
  edit: it is a setting like the name, so Reset takes it back; the diff carries `joinPolicy` only when it differs from
  the snapshot, written by `setJoinPolicy` right after the space metadata) and, for the owner only, an "Archive space"
  (or "Unarchive space" while archived) row. Archiving asks first and acts at once through
  `SpacesController.setSpaceArchived`, outside the draft: it is a lifecycle change, not an edit the Save bar could
  reset, and it reads the live `SpaceDetails`.
  A "Membership" nav group holds **Members** (`MembersPane`, reading the live `SpaceDetails`, not the draft): the
  `ACTIVE` members by name with an Owner/Admin badge, their custom-role chips and, where the local account may act, a
  "..." menu with Make admin / Remove admin, Kick and Ban; then "Invited — N" with Resend offer and Withdraw, then
  "Banned — N" with Unban. Membership actions act at once through `SpacesController.manageMember` (not the draft: a
  kick or ban reaches the account the moment it is written and Reset could not take it back); Kick and Ban ask first
  (`MemberAction.needsConfirmation`), the busy flag disables the rows meanwhile, a refusal is toasted via
  `RefusalText`. Resend offer is an admin's `invite` again, which for an account already invited only sends the offer
  (nothing is written to the space), and toasts "Offer sent again". The rules are the plain
  `SpaceMemberRules.permissions`, mirroring the core: only the
  owner and admins moderate; nobody on themselves or on the owner (irrevocable); an admin may act on members and on
  other admins alike (as the core allows); Make admin applies to members, Remove admin to admins. An unsaved role
  assignment of an account kicked or banned meanwhile is refused when saved.
  Everything edits one local draft (`SpaceDraft`, a snapshot of `SpaceDetails` taken when the dialog opens); nothing is
  written until Save. While the draft differs from the snapshot an "Unsaved changes" bar under the panel offers Reset
  (back to the snapshot) and Save, enabled only while the draft is valid. The close button, Esc and the scrim discard
  the draft, asking first when it is dirty. Saving calls
  `SpacesController.saveSpace`, which diffs the draft against its snapshot (so only the user's own changes are written)
  and publishes in this order, stopping at the first refusal (toasted via `RefusalText`, dialog stays open): the space
  metadata once; the join policy when changed (`setJoinPolicy`); the pictures once (`setSpaceMedia`); per new role one
  `createRole` with all its metadata, whose returned id is used for its access and
  holders; per changed role one `setRoleMetadata` with only the changed keys (null removes); `setRoleAccess` for the
  changed (room, role) pairs; assignments and removals; `deleteRole` (a deleted role's other changes are dropped).
  A save that stops part-way hands the dialog its draft rebased on what went through (`SpaceDraft.rebased`): the
  snapshot takes the written changes and created roles take their real ids (a selected new role follows,
  `ManageSelection.rebased`), so Save again writes only the rest and never creates a role twice. A replaced picture is
  not in the snapshot until
  the space is read again, so the draft keeps its prepared file in `SpaceDraft.writtenMedia` (display only: not in
  `diff()`, so not dirty and not written again); the overview shows it, the file is not discarded while shown, and Reset
  (`SpaceDraft.reset`) keeps it. Picture refusals toast space-picture text (`RefusalText.space`: too large / not a valid
  image for a space picture; `ImageRefusal.NoSpace` stays the generic "not enough space to store that image").
  While it runs `SpacesController.busy` is true: Save shows a spinner and the dialog's inputs are disabled; the other
  controller-driven actions (create space/room, invite, accept/dismiss invitation in the inbox) are disabled on it too.
  Member picker: a search field that, while focused, opens a dropdown (at most 240 dp tall, scrolling, under the field)
  of all `ACTIVE` members not holding the role whose name contains the text (`roleMemberCandidates`), avatar and name
  per row; Up/Down move the highlight, Enter or a click adds the member and keeps the field focused. The bits are a grid
  with always-visible column headers: See, Write, React, Pin for
  text rooms and Listen, Speak for voice rooms, each group under its own header (the switches keep their tooltips).
  See rule (bits are a union of the default role's
  and the held roles'): turning See off in the default role clears and disables its Write/React/Pin for that room
  (turning it on re-enables them, still off); a custom role's Write/React/Pin stay usable while it or the default role
  sees the room, otherwise they are cleared and disabled, so turning the default role's See off also clears them in
  custom roles that do not see the room themselves. The rule lives once in `AccessToggles` (`enabled`, `toggled`,
  `settled`), used by the draft and by the create-room dialog.
  Role metadata keys are GUI-owned (`SpaceMetadataKeys`): `name`, `colour` (`#RRGGBB`), `order`, `hoist` (`"true"`, key
  removed to unset). Order is a fractional index (`FractionalOrder`, also the key of room `order`): base-62 digit
  strings compared lexicographically,
  ties and missing keys by role id. A save calls `FractionalOrder.reorder(currentKeys, targetOrder)`: the existing roles
  on a
  longest run whose keys are valid and strictly increasing in the target order keep their keys, the others (and every
  new role) get fresh keys strictly between their kept neighbours', so a single move writes one key.
- **Inviting.** The header's invite button (or the profile's) opens `SpaceInviteDialog`: an `AccountMultiPicker` (search
  field plus checklist, shared with `CreateRoomDialog` and `AddMembersDialog`; the checklist itself is
  `AccountPickList`, which the room leave dialog's single-select successor picker also uses) of
  the known accounts that are not the local account, a member or banned. An owner/admin invites (`SpaceService.invite`:
  the invite events, then the offer; an account already invited is listed as such and gets
  its offer again); in an open space any member shares an offer instead (`shareOffer`; invited accounts are not
  listed). One toast counts the invitations sent; each refusal gets its own.
- **Handover in progress.** While the owner's handover of a space has not reached another account (every handover
  node, control and rooms, needs a push ACK from at least one other account; `SpaceService.handovers`), the shell shows
  `HandoverBanner` under the transport banner: "keep YapYap open". The space has left the list by then, so the banner is
  independent of it. The state is memory only: after a restart the core resends and the banner stays off.
- **Leave space.** The space pane header's "..." menu has "Leave space", opening `LeaveSpaceDialog`. A member confirms
  (`leave(spaceId)`). The owner must first pick the `ACTIVE` member who takes over (`SpaceMemberRules.successors`, a
  `MemberPicker`; the chosen one shows with a clear button) and confirm only then (`leave(spaceId, successor)`); an
  owner with no other `ACTIVE` member is told to invite someone first and cannot confirm (the core would refuse with
  `InvalidSuccessor`). After the owner's leave the handover banner above follows. Plain person lists (the members pane's
  banned rows, a role's holders, the chosen successor, the settings members list, the picker rows and `AccountPickRow`)
  share `PersonRow`: avatar, name (with an optional subtitle) and a trailing action slot.
  Dialogs are built on `YapDialogFrame` (scrim, card, title row with close button; a null `onDismiss` is a dialog
  closed only by its own buttons, like the join invite; `maxHeight` caps the card so a weighted child scrolls) and
  `YapFormDialog` (the frame plus a cancel / confirm footer; a confirm variant and a `dismissEnabled` switch for work
  that must finish first). Enter and the confirm button are both disabled while `confirmEnabled` is false, so a dialog
  states only its condition and its action. The profile editor is a `YapFormDialog` (width 602 dp, height 640 dp).
  Content widths are tokens next to them: `FORM_DIALOG_WIDTH` (420 dp, the default), `WIDE_DIALOG_WIDTH` (480 dp, pick
  lists, invitations and the owner's leave dialog) and `PROFILE_DIALOG_WIDTH` (440 dp, profile cards). The user and
  space profile modals have no title row (a banner opens them), so they share `ProfileModalFrame` instead: scrim, card
  and a scrolling column whose banner reaches the card's edges, with the close button floating over it. A user's card
  shows the avatar with an availability dot, the name, pronouns and availability on one line, one row of actions
  (Message, the friend action as an icon but a labelled Accept for a waiting request, and a "..." menu ending in Block),
  then about me, links and space roles, each only when filled in; the device count is in Settings → Members only. A
  click on a member of a group room opens the same card, and for the room's admins its menu also holds Make room admin /
  Remove room admin and Remove from room (`roomMemberItems`, also in the member's right-click menu); there is no
  separate member dialog. Pages use `PAGE_CONTENT_WIDTH` (480 dp,
  next to `CenterColumn`) for setup, reset, the voice preview and stub pages. Clickable list rows of the side and right
  panels (pinned messages, threads, members) share `PanelRow`: a leading slot (avatar or fallback icon), a content
  column and a trailing slot; `PanelRowDensity` picks the compact member spacing or the comfortable message spacing.
- **Space rooms are never left (R9).** The header shows no leave button; the row menu (right click, or the
  `...` button on hover) offers mute and hide. Both hold on all devices of the account ([`self-room.md`](../self-room.md)); a
  hidden room disappears from the space pane, with a `Show N hidden` toggle and the quick switcher still
  reaching it.
- **Access.** The chat follows the room's effective bits: no `WRITE` replaces the composer (and thread composer, file
  drop, reply, thread creation, edit, delete) with a read-only notice; no `REACT` removes the add-reaction
  affordances and makes the chips inert; no `PIN` removes pin/unpin. An archived room is read-only
  whatever its bits; `RoomDetails.archived` is the core's effective value (the room's own archive or its space's)
  and `RoomListItem.access` (`roomAccess`) masks the bits by it once, for standalone and space rooms alike. An archived
  space still shows Invite and Manage.
- **Create space.** Dialog with a name; refusals and failures end in a toast (`RefusalText.space`).
- **Create room in a space.** Dialog with name, type (text/voice) and the default access every member holds as
  switches: sees the room (`READ`), can write/speak, can react, can pin (the last two for text rooms only). The switches
  are the role editor's columns (`TEXT_COLUMNS` / `VOICE_COLUMNS`); turning See off clears Write, React and Pin
  (`AccessBit.GRANTABLE`) and greys their switches while See is off.

## S8 — Settings

Full-window modal on desktop (`min(1400 dp, 100 % − 80) × min(945 dp, 100 % − 80)`, radius 12,
centred), full-screen on Compact. Two columns: nav 253 dp, content fluid with a **max 740 dp**
column, left-aligned with 24 px gutters.

```
┌──────────────────────────────────────────────────────────────┐
│ Alice  Edit profile            Appearance                 ×  │
│ [ search settings ]                                          │
│                                                              │
│ ACCOUNT                       Theme                          │
│  Account                      Same as device theme      (o)  │
│  Devices                      Default themes                 │
│  Privacy                      ┌──┐┌──┐┌──┐                   │
│                                                              │
│ APP                           Message Display                │
│  Appearance                   Cozy      (•)                  │
│  Notifications                Compact   ( )                  │
│  Keybinds                     Font size  ──────●──  16px     │
│                                                              │
│ NETWORK                       ───────────────────────────    │
│  Members                                                     │
│  Advanced                                                    │
└──────────────────────────────────────────────────────────────┘
```

Rules:

- Nav rows 32 px, 8 px radius, icon 20 + label 16 medium; selected = `mod-strong` + white text,
  plus a 2 px brand bar on the left edge of the content pane (not the row).
- Section labels in the nav: 12 px semibold uppercase muted, 24 px top margin.
- Content rows: label 16 medium + description 14 muted on the left, control right-aligned;
  min 48 px tall; rows separated by 24 px, not by lines.
- Sub-sections use a 1 px `mod-subtle` rule with a 16 px title above.
- The whole content area scrolls; the nav does not.
- `Esc` closes; unsaved changes apply instantly (no Save button) — Discord's model.
- The window frame (header, nav column, pane, compact push) is `components/NavPanel.kt`, shared with the manage-space
  dialog, which adds a footer bar for its Save/Reset.

Full catalogue in [`05-settings.md`](05-settings.md).

---

## S9 — Network & admin (inside settings)

**Members** — table-like list of `AccountView`: avatar, name, role chip, status chip, device count.
Row menu: `Grant admin`, `Revoke admin`, `Ban account` (all gated on `localIsAdmin` and on the
target's role; owner rows are read-only).

**Devices** — two sections: `This device` (type, last seen, `Remove this device`), `My devices`
(each with `Remove`), then `Remove my account` in a danger zone. Last-device removal asks for the
recovery key.

**Advanced** — the backend settings from `config.settings`, rendered generically (see
`05-settings.md` §Backend settings).

---

## S10 — Confirmations & toasts

Covered in `03` §4.5–4.6. Copy rules:

- Title = the consequence (`Remove Bob from the network`), not `Are you sure?`.
- Body = what will happen, including cascade (`This also removes Bob's 3 devices.`).
- Confirm button = the verb (`Remove`), danger-styled.
- Cancel = secondary, left of confirm.

---

## Screen → runtime summary

| Screen | Reads                                                                                | Writes                                                   |
|--------|--------------------------------------------------------------------------------------|----------------------------------------------------------|
| S0     | `orchestrator.state`                                                                 | `resetApp()`                                             |
| S1     | `onboardingState`, setup result                                                      | `completeSetup(intent)`                                  |
| S3     | —                                                                                    | `onboarding.sponsorNewcomer`, `newcomerCancelOnboarding` |
| S5     | `rooms.rooms`, `messaging.roomPreview`, `identity.accounts`, `messaging.typingState` | —                                                        |
| S5.2   | `openRoom()` window, `getMessage`                                                    | `sendMessage`, `setTyping`                               |
| S6     | `rooms.room()`, `identity.account()`                                                 | `rooms.add/remove/grant/revoke`, `leaveRoom`             |
| S7     | `identity.accounts`                                                                  | `rooms.createRoom`                                       |
| S8     | `config.settings` (advanced)                                                         | `config.update`, local UI prefs                          |
| S9     | `identity.accounts`, `admin.localIsAdmin`                                            | `admin.*`, `account.*`                                   |
