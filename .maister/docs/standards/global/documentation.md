## Documentation

How the project's own docs are maintained and trusted. This file derives from docs/guide.md (intro, §8, §9) and
CLAUDE.md — the conventions that keep the docs the source of truth for the code.

### guide.md is the rules-of-the-code; code/doc disagreement is a bug

docs/guide.md describes the design the code must follow, not the current state of any one class. When the code and the
guide disagree, treat that as a bug in one of them and raise it — do not silently follow the code.

Sources: docs (guide.md intro) · confidence 92.
Evidence:

- guide.md (intro): "It describes the design, not the current state of any one class: when the code and this guide
  disagree, treat that as a bug in one of them and raise it, don't silently follow the code."

### Keep the docs honest (same-change rule)

A change that moves a rule in guide.md updates the guide in the same change; mechanism details go in the layer's own doc
(transport.md, router.md, e2ee.md, envelope-redesign.md, global events.md, room events.md, gui-api.md).

Sources: docs (guide.md §9) · confidence 92.
Evidence:

- guide.md §9 step 8: "**Keep the docs honest.** A change that moves a rule in this guide updates the guide in the same
  change; mechanism details go in the layer's own doc."

### envelope-redesign.md and file/design.md are the designs of record for envelopes and files

docs/modules/envelope-redesign.md covers the envelope layering and the seal/hop model, docs/modules/file/design.md the whole of file
transfer. They agree; where they do not, that is a bug in one of them.

Sources: docs (file/design.md intro) · confidence 92.

### Where docs live

docs/README.md is the map. Module docs (docs/modules/) describe what is built: the design, how it was built, known issues. A feature that
needs a new rule other devices must follow, or a new way for the app to run, is greenfield: it gets no
code before the owner approves its design in docs/greenfield/. Finished plans and reviews move to
docs/history/, which never describes the current code and is not updated.

Unfinished work is listed once, as a GitHub issue labelled `greenfield`, `brownfield`, `bug` or `check`. An idea that is not
planned is an issue labelled `parked`, closed as not planned with the reason. A commit that finishes an issue says
`Fixes #<number>` in its body.

Sources: owner decision (2026-12-24, 2026-12-25) · confidence 95.

### Check feature status before assuming a surface exists

guide.md §8 carries an explicit working/not-done list; consult it before building on a documented surface.
The GitHub issues list what is still to build.

Sources: docs (guide.md §8) · confidence 92.

### AI assistants ground in .maister docs and run maister workflows via the skill tool

Before writing or changing any code — even quick requests — read .maister/docs/INDEX.md, then the specific files it
points to that are relevant to the task (standards AND project/domain docs; the index alone is not enough). Follow the
standards; if one conflicts with the task, ask the user. Suggest adding a standard when a recurring
pattern/fix/convention isn't yet captured (then `/maister:standards-update` (Claude Code) or `/maister/standards-update` (OpenCode) on approval). When any `/maister:*` (Claude Code) or `/maister/*` (OpenCode) command
is invoked, execute it via the skill tool immediately — never skip workflows for "straightforward" tasks.

Sources: docs (CLAUDE.md) · confidence 89.
Evidence:

- CLAUDE.md: "Before writing or changing any code … ground yourself in the project's documentation: 1. Read
  @.maister/docs/INDEX.md … 2. Then open and read the specific files it points to … The index alone is not enough."
- CLAUDE.md (Standards Evolution): "When you notice recurring patterns, fixes, or conventions during implementation that
  aren't yet captured in standards — suggest adding them … If approved, invoke `/maister:standards-update` (Claude Code) or `/maister/standards-update` (OpenCode) with the
  identified pattern."
- CLAUDE.md (Maister Workflows): "When any `/maister:*` (Claude Code) or `/maister/*` (OpenCode) command is invoked, execute it via the skill tool immediately —
  do not skip workflows for 'straightforward' tasks."
