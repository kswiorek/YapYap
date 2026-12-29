## Test Doubles

How test doubles are written for the core. This file derives from the test code's own patterns (core commonTest/jvmTest
fixtures).

### Hand-written Fake*/Noop*/Recording* doubles; no mock framework

Test doubles are hand-written classes implementing the interface under test, named by behavior: `Fake*` (stateful
in-memory stand-ins), `Noop*` (accept-and-ignore), `Recording*` (capture calls for assertion), `Tracking*`, `Printing*`,
Map/Memory-backed stores. No mockito/mockk anywhere. Shared doubles live in the `org.yapyap.testfixtures` package
(`FakeClock`, `NoopRouter`, `Repositories`, `KeyStoreTestDoubles`); area-specific fixtures sit next to the collaborators
they fake (`RecordingTransportFakes` in transport.tor and transport.webrtc, `RouterHarness`, `SyncTestFixtures`).

```kotlin
/** A deterministic [Clock] for tests: time advances only when the test says so. */
class FakeClock(start: Instant = /* … */) : Clock {
    fun advanceBy(duration: Duration)
}

/** In-memory [PeerAvailabilityStore] for tests: no dispatcher, records writes into maps. */
internal class FakePeerAvailabilityStore : PeerAvailabilityStore
```

### One shared double per port, no private copies

Before writing a double or a harness, look in `org.yapyap.testfixtures` and next to the code under test. When the shared
one lacks something, extend it, or wrap it to count, record or break a single call (`by` delegation); don't copy it with
one function changed. A double used by one test class may be private to it; the second user moves it to a shared file.
The setup of a whole area is one harness (`RouterHarness`, `FileMesh`, `FileDevice`), not one per test class.

```kotlin
/** The real store, except that deleting fails. */
private class FailingDelete(private val real: FileSealStore) : FileSealStore by real {
    override suspend fun delete(sealId: ContentId): Unit = error("disk full")
}
```

Source: owner decision, 2026-12-28.
