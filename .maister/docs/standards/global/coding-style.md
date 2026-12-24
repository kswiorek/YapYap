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

Sources: config · confidence 85.
Evidence:

- .editorconfig: `ij_kotlin_name_count_to_use_star_import = 2147483647` for `[*.{kt,kts}]` (threshold maxed out =
  effectively 'never star-import'); same for `_for_members`.
- .editorconfig: comment — star imports of `yapyap.composeapp.generated.resources.*` are forbidden because explicit
  imports stay put when keys are added.

```kotlin
import yapyap.composeapp.generated.resources.Res.string.app_title  // explicit per-key import
// never: import yapyap.composeapp.generated.resources.Res.*
```

### No extension functions on types we control

Do not write extension functions or extension properties whose receiver is a type defined in this project (`DagPayload`,
`MessageDisplayItem`, `MediaSize`, a store row, …). Put the behaviour on the type as a member when
it belongs to the type, or make it a plain (usually private) function taking the value as a parameter when it
belongs to the caller. An extension on our own type scatters the type's behaviour across files and hides
where it lives. Extensions stay fine on types we do not control: the Kotlin stdlib, Compose `Modifier`,
third-party library types.

Sources: owner decision, 2026-12-11; docs/guide.md §9 step 7 (spaces Module B: `MessageMarks.kt` held extensions on
`DagPayload` and
`MessageDisplayItem.Text`).

```kotlin
// no:  internal val DagPayload.markTarget: MessageId? get() = …        (in another file)
// yes: a member of DagPayload
internal sealed interface DagPayload {
    val markTarget: MessageId? get() = when (this) { … }
}
// no:  private fun MessageDisplayItem.Text.withMarks(marks: List<MessageMark>): MessageDisplayItem.Text
// yes: private fun markedText(text: MessageDisplayItem.Text, marks: List<MessageMark>): MessageDisplayItem.Text
// fine: fun Modifier.reserveImageBox(size: MediaSize?): Modifier         (Modifier is Compose's)
```

### Stores are named for their type, live components for their concern

A field holding a store is named for its type (`sealStore`, `transferStore`, `incomingStore`, `pullAttempts`); a live
component keeps its domain noun (`engine`, `forwards`, `relayDoor`, `target`, `pullProcessor`, `largeFiles`), so a
reader can tell data from behaviour at the call site. The same port keeps the same field name everywhere. Names state
the axis they mean (Large/Small, Push/Pull); avoid words that blur them — the file code bans "fetch" in identifiers
(prose may still say a device fetches bytes).

Sources: docs (docs/history/file/cleanup.md §2.1, §2.5.3) · confidence 90.
Evidence:

- cleanup.md §2.1: "stores are always named for their type … live components keep their domain noun"; "The
  `FileRequestSource` port is named consistently (`requests`, not `held` in TargetSide)."
- cleanup.md §2.5.3: "Names state the axis they mean: large-file things carry `Large`; direction words belong to
  direction; 'fetch' disappears"; cleanup.md §7: "no 'fetch' left in routing identifiers" (`largeFiles` fields).
