## Background Work

How the Android shell runs the node while the app is off screen: the WorkManager workers and the node service in
`composeApp/src/androidMain`. This file derives from the push spike's measurements (docs/modules/mobile/push-notifications.md,
Spike Findings) and the shell's existing workers.

### Background-started work that needs the network declares a network constraint

A WorkManager request for work started from the background that reaches the network sets
`Constraints.setRequiredNetworkType(NetworkType.CONNECTED)`. Expedited one-time requests count too: a periodic sync
run, a push wake's run. Why: while such a job runs in Doze, Android lifts the app's network block only for
a job that declared a network constraint. Without one the uid stays blocked by Doze, so the job starts and the node
boots but its connections stall. Tor bootstraps inside the distributor's brief raise-to-foreground window, then never
publishes its onion. Scope: every worker that boots or holds the node from the background, later ones too. The linger
that starts as the app leaves the screen is not started from the background.

### A push wake's run has a foreground service beside its job

A phone maker's battery manager may freeze an app that has only a job running, seconds after the push. So
`BackgroundRunner.onPushWake` starts `NodeService` itself, in the push's callback, where Android still allows a start from
the background. The job stays the one that boots and holds the node, since the start may be refused. The service
ends as soon as the messages are in, so that its notification is short.

Sources: docs/modules/mobile/push-notifications.md (Spike Findings, UnifiedPush; D14) · code.
Evidence:

- Push spike, emulator in deep Doze. An expedited worker without the constraint never published the onion in an 18 s
  or a 45 s hold (`dumpsys netpolicy`: `blocked=DOZE|APP_BACKGROUND, effective=DOZE`). With `NetworkType.CONNECTED`
  the uid showed `effective=NONE` and the node was online in under 7 s.
- `composeApp/src/androidMain/kotlin/org/yapyap/AndroidBackgroundPlatform.kt`: the `SyncWorker` and `PushWakeWorker`
  requests set `NetworkType.CONNECTED`.

```kotlin
val sync = PeriodicWorkRequestBuilder<SyncWorker>(every, TimeUnit.MILLISECONDS)
    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
    .build()
```
