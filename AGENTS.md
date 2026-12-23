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

## Verification & API Rules

- **No Internal or Deprecated APIs:** Before finishing any change, verify there are **0 `@ApiStatus.Internal` usages** and **0 `@Deprecated` usages** via `./gradlew verifyPlugin`.
- **Kotlin JVM Default Mode:** `build.gradle.kts` sets `jvmDefault.set(JvmDefaultMode.NO_COMPATIBILITY)` so implementing platform interfaces does not emit synthetic forwarding methods for unused default methods. Keep this setting intact.
- **Commands:**

  ```bash
  # Run unit and platform tests
  ./gradlew test

  # Build plugin archive and run IntelliJ Plugin Verifier
  ./gradlew buildPlugin verifyPlugin
  ```
