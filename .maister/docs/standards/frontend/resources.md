## Resources

Compose Multiplatform string resources. This file merges the Gradle lint task (composeApp/build.gradle.kts) with the
.editorconfig rule that keeps formatters from undoing it, and the rules for percent signs and apostrophes.

### Single-line Compose string resource values

`<string>`/`<item>` values in `composeApp/src/commonMain/composeResources/values/strings.xml` must stay on a single line
with no leading/trailing whitespace: Compose Multiplatform (unlike Android res) renders embedded newlines as blank lines
in the UI. Enforced by the custom `checkComposeStringValues` Gradle task wired into `check`, which fails the build
naming the offending keys; `.editorconfig` disables hard-wrapping for XML (`max_line_length = off`) so formatters cannot
reintroduce the problem.

Sources: config, CI config · confidence 85.
Evidence:

- composeApp/build.gradle.kts: task `checkComposeStringValues` throws a `GradleException` listing keys whose `<string>`/
  `<item>` value contains a newline or is untrimmed; `tasks.named("check") { dependsOn(checkComposeStringValues) }`.
- .editorconfig: `[*.xml] max_line_length = off` — "values/strings.xml must keep every value on a single line — enforced
  by :composeApp:checkComposeStringValues".

```xml
<string name="app_title">YapYap</string>  <!-- value on one line, no wrapping or padding newlines -->
```

### A percent sign is a single `%`

Write a literal percent sign as `%`, never Android's escaped `%%`: Compose Multiplatform's `stringResource` substitutes
only the `%1$s`/`%1$d` placeholders and shows `%%` as is. `checkComposeStringValues` also fails the build naming any
value that contains `%%`.

Sources: code, CI config · confidence 90.
Evidence:

- "Connecting to Tor… 67%%" showed on the phone and the desktop; `transport_connecting`,
  `transport_recovering_progress`, `files_state_downloading` and `call_volume_percent` were fixed in mobile plan
  Phase 6 (the roadmap's debt item).
- composeApp/build.gradle.kts: `checkComposeStringValues` throws a `GradleException` listing keys whose value contains
  `%%`; checked by putting one back.

```xml
<string name="call_volume_percent">%1$d %</string>  <!-- not %1$d %% -->
```

### An apostrophe is a plain `'`

Write an apostrophe in a Compose string resource value as a plain `'`, never Android's escaped `\'`: Compose
Multiplatform's resources do not unescape it and show the backslash ("Couldn\'t …"), as they show `%%`. This holds for
every file under `composeResources/values`. `checkComposeStringValues` refuses `\'` as it refuses `%%`, naming the
offending keys.

Sources: code, CI config · confidence 90.
Evidence:

- The `call_no_microphone` toast read "you\'re" on the phone in mobile plan Phase 8; written with a plain apostrophe it
  reads "you're".
- composeApp/build.gradle.kts: `checkComposeStringValues` fails on `\'` and `%%`; checked by putting one back.
- 50 older values across `strings.xml`, `strings_chat.xml`, `strings_copy.xml`, `strings_shell.xml` and
  `strings_spaces.xml` were converted (mobile plan Android finish Phase C).

```xml
<string name="call_no_microphone">… so you're in the call listening only …</string>  <!-- not you\'re -->
```

### A double quote is a plain `"`

Write a double quote in a Compose string resource value as a plain `"`, never Android's escaped `\"`: like `\'`,
Compose Multiplatform shows the backslash. `checkComposeStringValues` refuses `\"` too, and checks `<item>` values
inside `<plurals>` as well as `<string>` and named `<item>` values.

```xml
<string name="search_none_body">No message contains "%1$s".</string>  <!-- not \"%1$s\" -->
```
