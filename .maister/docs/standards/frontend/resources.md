## Resources

Compose Multiplatform string resources. This file merges the Gradle lint task (composeApp/build.gradle.kts) with the
.editorconfig rule that keeps formatters from undoing it, and the rules for percent signs and apostrophes.

### Single-line Compose string resource values

`<string>`/`<item>` values in `composeApp/src/commonMain/composeResources/values/strings.xml` must stay on a single line
with no leading/trailing whitespace: Compose Multiplatform (unlike Android res) renders embedded newlines as blank lines
in the UI. Enforced by the custom `checkComposeStringValues` Gradle task wired into `check`, which fails the build
naming the offending keys; `.editorconfig` disables hard-wrapping for XML (`max_line_length = off`) so formatters cannot
reintroduce the problem.

```xml
<string name="app_title">YapYap</string>  <!-- value on one line, no wrapping or padding newlines -->
```

### A percent sign is a single `%`

Write a literal percent sign as `%`, never Android's escaped `%%`: Compose Multiplatform's `stringResource` substitutes
only the `%1$s`/`%1$d` placeholders and shows `%%` as is. `checkComposeStringValues` also fails the build naming any
value that contains `%%`.

Seen: "Connecting to Tor… 67%%" on the phone and the desktop.

```xml
<string name="call_volume_percent">%1$d %</string>  <!-- not %1$d %% -->
```

### An apostrophe is a plain `'`

Write an apostrophe in a Compose string resource value as a plain `'`, never Android's escaped `\'`: Compose
Multiplatform's resources do not unescape it and show the backslash ("Couldn\'t …"), as they show `%%`. This holds for
every file under `composeResources/values`. `checkComposeStringValues` refuses `\'` as it refuses `%%`, naming the
offending keys.

Seen: "you\'re" in a toast on the phone.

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
