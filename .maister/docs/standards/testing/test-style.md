## Test Style

How tests are written and named. This file derives from the test code's own patterns (147 core `*Test.kt` files).

### kotlin.test with method_state_expectation names, no backticks

All tests use kotlin.test (`@Test` + `assertTrue`/`assertEquals`/`assertFailsWith`/`fail`) — no JUnit assertions. Test
classes are named `<Subject>Test` and the file name always matches the class exactly. Test functions are plain camelCase
(no backticked sentences): verb_subject_expectation segmented by underscores, e.g.
`encode_decode_roundTrip_emptyPayload`, `start_throwsWhenAlreadyStarted`. Doubles/fixture classes are not suffixed
`Test` and live in the same package structure as the code under test.

Sources: code · confidence 85.
Evidence:

- 147 of 147 core `*Test.kt` files import kotlin.test; 0 file/class-name mismatches.
- 1224 test/helper functions use plain camelCase names vs 3 backticked ones (all in the jvmTest governance tests
  ArchitectureTest/PublicApiSurfaceTest/GuiApiBoundaryTest); 343 use method_state_expectation underscore segmentation.
- Examples: protocol/envelopes/MessageEnvelopeCodecTest.kt, routing/router/DefaultRouterContractTest.kt
  (`start_startsTransports_updatesTorEndpoint_stop_clearsRunning`), crypto/e2ee/X3dhHandshakeTest.kt.

```kotlin
@Test
fun sendMessage_withNoPeers_doesNotSendTor() = runBlocking {
    /* … */
    assertEquals(0, result.devicesQueued)
    assertTrue(tor.sends.isEmpty())
}
```

### Coroutine tests as expression-body runTest/runBlocking functions

Suspending behavior is tested by making the `@Test` function itself expression-body: `fun x() = runTest { … }`
(kotlinx-coroutines-test, virtual time) is the dominant form; `runBlocking { }` is the secondary form. Real-time waits
are avoided; deterministic doubles (`FakeClock`, an `epochSeconds` helper) control time.

Sources: code · confidence 82.
Evidence:

- 774 test functions use `= runTest {` and 170 use `= runBlocking {` across core commonTest/jvmTest; withTimeout/delay
  appear in integration-style tests only.
- Deterministic time via testfixtures `FakeClock` + `epochSeconds` helper used across codec/dag/router tests.
- Examples: routing/router/DefaultRouterContractTest.kt (`= routerTest`, a whole router under `runTest`), persistence/SingleConnectionJdbcDriverTest.kt
  (`= runTest`), orchestrator/dag/DefaultDagEngineTest.kt (FakeClock).

```kotlin
@Test
fun start_startsTransports_updatesTorEndpoint_stop_clearsRunning() = runBlocking {
    router.start()
    assertTrue(router.isRunning())
}
```

### Wait for a signal or virtual time, never a fixed sleep

A test never sleeps for a while and then assumes the work is done: that is slow on a fast machine and fails on a busy
one. Under `runTest`, move virtual time (`advanceTimeBy`, `runCurrent`). Code that works on real threads is waited for
by its signal (a flow's `first { }`, a deferred, a double that reports the call), or, when there is none, by checking the
condition again and again inside `withTimeout`. The timeout is only a safety net, so make it generous. To show that
something does *not* happen, wait for a later event that proves the moment has passed.

Sources: user decision (test cleanup, 2026-12-28).
