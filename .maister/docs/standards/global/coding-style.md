## Coding Style

### Naming Consistency

Follow established naming patterns for variables, functions, classes, and files throughout the project.

### Automatic Formatting

Use automated tools to enforce consistent indentation, spacing, and line breaks.

### Descriptive Names

Choose names that clearly communicate intent; avoid cryptic abbreviations or single-letter identifiers outside tight
loops.

### Focused Functions

Write functions that do one thing well; smaller functions are easier to read, test, and maintain.

### Uniform Indentation

Standardize on spaces or tabs and enforce with editor/linter settings.

### No Dead Code

Remove unused imports, commented-out blocks, and orphaned functions instead of leaving them behind.

### No Backward Compatibility Unless Required

Avoid extra code paths for backward compatibility unless explicitly needed.

### DRY (Don't Repeat Yourself)

Extract repeated logic into reusable functions or modules.

### No star imports in Kotlin

Kotlin files must use fully explicit imports; IntelliJ 'Optimize Imports' must never collapse imports into `.*` star
imports. Star-importing the generated compose-resources accessors hides which resource keys each file actually uses and
churns wildly when keys are added. Enforced by .editorconfig (star-import thresholds maxed out = effectively 'never
star-import').

```kotlin
import yapyap.composeapp.generated.resources.Res.string.app_title  // explicit per-key import
// never: import yapyap.composeapp.generated.resources.Res.*
```

### Extension functions on our own types need a reason

Before writing one, look at the type and its neighbours: the behaviour may already exist, or belong there as a member.
Changing the existing type is the default, even when an extension in the file at hand is quicker. A plain helper function
copied between files makes the same mess.

An extension can be right where a member is impossible: at a layer or platform boundary, or on a collection of our types.
At a boundary, first think through whether translating is the cleanest solution at all: Does the second type give its
layer something, such as hiding detail, sorting raw values, or keeping a lower layer's types from travelling further up?
Or would one shared type do? If the translation is worth having, it lives in one place, in the layer that receives it. If
the reason isn't obvious, say it in the KDoc.

Extensions on types we do not control (the Kotlin stdlib, Compose's `Modifier`, a library's types) are fine.

```kotlin
// no:  internal val DagPayload.markTarget: MessageId? get() = …        (in another file; it is a member of DagPayload)
// no:  private fun MessageDisplayItem.Text.withMarks(…): MessageDisplayItem.Text
// yes: private fun markedText(text: MessageDisplayItem.Text, marks: List<MessageMark>): MessageDisplayItem.Text
// worth translating: Tor's own status into LocalTransportStatus, which keeps the backend's states out of the app
// was not: a CallVideoLimit on the wire beside the media layer's VideoLimit; one shared type replaced both
```

Source: owner decision, 2026-12-11, 2026-12-29.

### Stores are named for their type, live components for their concern

A field holding a store is named for its type (`sealStore`, `transferStore`, `incomingStore`, `pullAttempts`); a live
component keeps its domain noun (`engine`, `forwards`, `relayDoor`, `target`, `pullProcessor`, `largeFiles`), so a
reader can tell data from behaviour at the call site. The same port keeps the same field name everywhere. Names state
the axis they mean (Large/Small, Push/Pull); avoid words that blur them — the file code bans "fetch" in identifiers
(prose may still say a device fetches bytes).

Source: docs/history/file/cleanup.md §2.1, §2.5.3.
