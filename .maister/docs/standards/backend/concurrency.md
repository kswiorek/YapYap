## Concurrency

How the core's coroutines are shaped so one slow or hung piece of work never stalls its neighbours. This file derives
from docs/history/file/cleanup.md (§2.5.1, §2.6, §2.11.1 and the §7 post-landing review), which settled the rules while
restructuring the file-transfer tree; they apply to any long-lived or per-item work in the core.

### Long-lived per-item work runs as a session over a mux, never on a shared serial loop

Each outgoing transfer is an actor session (`OutgoingTransferSession`; on the large path `LargeFileRequester` /
`LargeFileHolder`) with its own mailbox and coroutine owning its state, and it ends itself. The owning engine is only a
registry, start-time recovery, and a mux that posts inputs into session mailboxes. A session that hangs blocks only
itself. A periodic tick is a fixed cadence — a ticker feeding a `CONFLATED` channel that the loop selects ahead of the
mailbox — never an idle timeout on the mailbox, so a busy mailbox cannot starve expiry.

Source: docs/history/file/cleanup.md §2.5.1, §7.

### Nothing slow on a shared path

Crypto, plaintext file IO and transport sends run in their own guarded coroutine; an outbox enqueue (a DB write plus a
wake) may stay inline. Locks guard planning only: plan under the mutex, execute outside it — the seal registry's
two-phase fanouts, with an in-memory in-flight guard (a per-operation lease) instead of a placeholder row. No per-call
timeouts layered on local work; expiry and sweeps are the backstop.

Source: docs/history/file/cleanup.md §2.6, §2.11.1.

### Structured children, not stored scopes; one catch-and-log shape

A component's coroutines are children of the call or of the `runIn` scope (`coroutineScope`), never a late-init scope
field. Catch-and-log goes through one helper that rethrows `CancellationException`, catches `Exception` (not
`Throwable`) and logs the throwable — `fileGuarded` in routing/file/FileGuard.kt — instead of hand-rolled try/catch
copies.

Source: docs/history/file/cleanup.md §7.

### Native WebRTC objects close only after everything that calls into them has stopped

Before closing or disposing a native WebRTC object (peer connection, track, audio source, the factory/engine), stop and
join (`cancelAndJoin`) every coroutine that may call into it from another thread, such as a statistics poll; cancelling
alone is not enough, since a native call already running on another thread keeps going. Native media calls run in order
on the media queue (`MediaQueue`), and the stack is disposed only after that queue has drained: `DefaultMedia.stop()`
closes the queue, joins it, then closes the local sources and `MediaNative`. Work already running on the queue closes
its
own native objects directly instead of queueing more (e.g. `DefaultMicTest.release()` takes its microphone out of the
books with `takeLocal` and closes it).

Seen: closing media right after a mic test crashed in libwebrtc while queued track closes were still pending, and the
mic test's level poll aborted it when it ran while its connections closed.
