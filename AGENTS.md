# AGENTS.md

Guidelines and local reference locations for agents working on `ij-rex`.

## IntelliJ Platform Sources (Local Reference)

Always consult the actual IntelliJ Platform Kotlin/Java sources (rather than guessing or decompiling) when checking APIs, `@ApiStatus.Internal` / `@Deprecated` annotations, extension points, or terminal internals.

### Local Location

The full IntelliJ IDEA Ultimate + Platform + bundled plugins sources (not only Terminal) are extracted under the gitignored `.intellijPlatform/` directory:

- **Unpacked source tree:** `.intellijPlatform/sources/<build>/src/`
  - Current build (`2026.2.5`): `.intellijPlatform/sources/262.12573.28/src/`
  - Core IntelliJ Platform: `.intellijPlatform/sources/262.12573.28/src/com/intellij/...`
  - Terminal frontend/backend: `.intellijPlatform/sources/262.12573.28/src/com/intellij/terminal/...`
  - Terminal plugin & other JetBrains plugins: `.intellijPlatform/sources/262.12573.28/src/org/jetbrains/plugins/...`
- **Source archive:** `.intellijPlatform/sources/262.12573.28/ideaIU-262.12573.28-sources.jar`

`.intellijPlatform` is in `.gitignore`; never commit downloaded sources or archives.

### How to Download or Refresh Sources

1. Find the exact IntelliJ build number matching `intellijIdea("<version>")` in `build.gradle.kts` (for example from the bundled `terminal.jar`'s `META-INF/plugin.xml` `<version>` tag or `build.txt` inside the Gradle cache transform):

   ```bash
   # Example: print the build number of the resolved IntelliJ SDK in Gradle caches
   find ~/.gradle/caches -path "*/transformed/extracted/build.txt" -exec head -n 1 {} +
   ```

2. Download the matching full sources JAR from JetBrains' official IntelliJ Maven repository and unpack it into `.intellijPlatform/sources/<BUILD>/src/`:

   ```bash
   BUILD=262.12573.28
   mkdir -p ".intellijPlatform/sources/$BUILD/src"
   curl -fSL \
     "https://www.jetbrains.com/intellij-repository/releases/com/jetbrains/intellij/idea/ideaIU/$BUILD/ideaIU-$BUILD-sources.jar" \
     -o ".intellijPlatform/sources/$BUILD/ideaIU-$BUILD-sources.jar"
   unzip -qo ".intellijPlatform/sources/$BUILD/ideaIU-$BUILD-sources.jar" \
     -d ".intellijPlatform/sources/$BUILD/src"
   ```

   Notes:
   - Use `ideaIU` (or `ideaIC` for Community-only) from `https://www.jetbrains.com/intellij-repository/releases/com/jetbrains/intellij/idea/` (or `snapshots` for EAP builds).
   - As an alternative for open-source platform/plugins, JetBrains also tags exact builds in `https://github.com/JetBrains/intellij-community` under `refs/tags/idea/<BUILD>` (e.g. `idea/262.12573.28`).

## Rex debugging

- Inspect live sessions read-only. Use explicit session and pane IDs and check the installed subcommand's `--help` for target syntax. Use disposable sessions for tests that rename or close windows.
- For title mismatches, compare the window label and `windows[].layers[].blocks[].label` from `rex session inspect SESSION --json` with the application title from `rex block call -s SESSION -b BLOCK title`. Use synthetic IDs, names and titles in fixtures. Preserve relationships such as a generated window label matching the ID suffix.
- For tab lifecycle bugs, trace the sync engine through IntelliJ tab creation, delayed registration and disposal. Test one tab per Rex window ID, including distinct windows with identical titles. Verify that disposing a duplicate or stale tab sends no remote close and closing the active tab sends exactly one.
- Reproduce the reported behavior with a failing assertion before fixing it. State which layer the test exercised and any live UI steps still unverified.

## Releases

- Update `gradle.properties`, the default `clientVersion` in `RexControlClient.connect`, and `CHANGELOG.md` together. Keep released entries newest first under `## [x.y.z] - YYYY-MM-DD`. Preserve previous releases and omit the `Unreleased` heading.
- Check the release draft with `./gradlew getChangelog --project-version=VERSION --no-header --quiet --console=plain`, substituting the actual version. Confirm the output contains the intended notes. The release workflow skips patching an existing entry.

## Verification & API Rules

- For plugin code, resources, dependencies or build changes, run `./gradlew test buildPlugin verifyPlugin` on the final changes. Check each IDE report for **0 `@ApiStatus.Internal` usages** and **0 `@Deprecated` usages**. This includes the plugin description extracted from `README.md`.
- During development, run focused tests. For test-only changes, run `./gradlew test`. For documentation-only changes outside the plugin artifact, use `git diff --check` and inspect the edited section. For changelog edits, also check the release draft as above.
- Preserve the Gradle exit status when capturing logs. If sandbox permissions block the Gradle cache lock or Rex socket, request access for the specific command. A setup failure does not establish a failing regression test.
- **Kotlin JVM Default Mode:** `build.gradle.kts` sets `jvmDefault.set(JvmDefaultMode.NO_COMPATIBILITY)` so implementing platform interfaces does not emit synthetic forwarding methods for unused default methods. Keep this setting intact.
