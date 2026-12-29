## Structure

How core types and files are organized. This file derives from the code's own structure (org.yapyap packages, 224
sampled core files) — there is no prose design doc for it; the patterns below are the only scheme that appears in the
codebase.

### Interface + Default* implementation pairs

Components are declared as an interface `X` in `X.kt` with the canonical implementation as `internal class DefaultX : X`
in `DefaultX.kt`, same package. Interfaces are the dependency type used by collaborators and wiring; `Default*` classes
are never referenced outside wiring/tests except by the composition root.

```kotlin
// DagEngine.kt
internal interface DagEngine {
    suspend fun append(roomId: RoomId, draft: MessageDraft): DagPayload
}

// DefaultDagEngine.kt
internal class DefaultDagEngine(private val messageRepository: MessageRepository /* , … */) : DagEngine
```

### PascalCase file-per-type with <Area>Types.kt vocabulary files

Behaviour — classes and interfaces that do work — keeps file-per-type: the file is PascalCase-named after that type,
and a file holding two behaviour types splits. Data-only types — sealed vocabularies, enums, row/data classes, result
types — go into one `[Concern]Types.kt` per concern (`ProtocolTypes.kt`, `RoutingTypes.kt`,
routing/file/FileTypes.kt, routing/file/port/FilePortTypes.kt, routing/store/FileStoreTypes.kt), not one file each and
not riding along in a behaviour file. A data class with exactly one consumer may live in that consumer's file, but
first suspect it as an unneeded wrapper. Wire-concept files that pair a codec with the vocabulary it owns
(`FileHeader.kt`, `LargeFileFrame.kt`, `FileIds.kt`) and other concept-named files (`NackPolicy.kt`, `Keys.kt`) stay.

Source: docs/history/file/cleanup.md §2.13.
