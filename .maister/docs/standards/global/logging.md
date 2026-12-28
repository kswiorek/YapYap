## Logging

How the core logs. This file derives from the code's own patterns (logging/AppLog.kt, logging/LoggingTypes.kt,
jvmCommonMain/logging/FileAppLogger.kt).

### AppLog facade with typed LogComponent/LogEvent

All core logging goes through the internal `AppLog` object facade with named parameters (`component = LogComponent.X`,
`event = LogEvent.Y`, `message`, optional fields map / throwable). Events and components are closed enums (LogEvent has
130 entries, LogComponent 13), never free-form strings. `AppLog.init(delegate)` installs a platform `AppLogger`
(`FileAppLogger`, shared by the desktop and Android, writes a timestamped file log and hands each line to the
platform's console: standard output on the desktop, logcat on Android; its `LogConfig` sets the level — INFO, DEBUG in
the dev profile — the outputs — a headless relay logs to the console only — and the size rotation, `yapyap.log` plus
two numbered files, 3 MB each; `AppLog.init` closes the logger it replaces); tests use Noop/Printing doubles. No println
and no logging framework anywhere in common code — the only println in the codebase is the desktop's console sink. The GUI does not log; it
surfaces failures as toasts/state.

An exception nobody caught is logged (`UNCAUGHT_EXCEPTION`, `logUncaughtExceptions()`) before the platform's own handler
ends the app; on iOS only Kotlin's own. At each start `PROCESS_ENDED` lines say how earlier runs ended, as Android
recorded it (crash, freeze with the main thread's stack, low memory, stopped by the system or the user). The user can save
the whole log (`Orchestrator.exportLog`), so it holds nothing secret: no keys, no message text.

A failure that is expected to repeat until something else happens (content whose session is not ready yet) is one line
without a stack trace: with one, a single broken session pushes everything else out of the log.

Sources: code · confidence 85.
Evidence:

- 62 of 224 sampled core files call AppLog (297 call sites total); 0 files use println or a logging framework in
  commonMain.
- logging/LoggingTypes.kt defines internal enums LogEvent (130 entries), LogComponent (13), LogLevel.
- Examples: logging/AppLog.kt, logging/LoggingTypes.kt, jvmCommonMain/logging/FileAppLogger.kt, wiring/NodeGraph.kt.

```kotlin
AppLog.info(component = LogComponent.ORCHESTRATOR, event = LogEvent.STARTED, message = "Router started")
```
