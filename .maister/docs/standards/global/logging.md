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
two numbered files of 10 MB; `AppLog.init` closes the logger it replaces); tests use Noop/Printing doubles. No println
and no logging framework anywhere in common code — the only println in the codebase is the desktop's console sink. The GUI does not log; it
surfaces failures as toasts/state.

Sources: code · confidence 85.
Evidence:

- 62 of 224 sampled core files call AppLog (297 call sites total); 0 files use println or a logging framework in
  commonMain.
- logging/LoggingTypes.kt defines internal enums LogEvent (130 entries), LogComponent (13), LogLevel.
- Examples: logging/AppLog.kt, logging/LoggingTypes.kt, jvmCommonMain/logging/FileAppLogger.kt, wiring/NodeGraph.kt.

```kotlin
AppLog.info(component = LogComponent.ORCHESTRATOR, event = LogEvent.STARTED, message = "Router started")
```
