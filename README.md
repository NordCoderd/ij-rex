# Terminal Backend for Rex (`ij-rex`)

[![License: MIT](https://img.shields.io/badge/License-MIT-blue.svg)](LICENSE)


<!-- Plugin description -->
**Terminal Backend for Rex** replaces IntelliJ IDEA's built-in terminal backend with [Rex](https://superlogical.com) by Superlogical, keeping your terminal sessions persistent across IDE restarts and live-synced with **Rex.app**.

### Key Features

> Important note: plugin is under active (or not) development, using experimental IDEA API and was tested on macOS only. Bugs are expected, GitHub issues or PRs are welcome.

- **Local terminal backend.** New terminal tabs use Rex Server when it is reachable and fall back to your regular shell when it is unavailable. Shell choices in the Terminal dropdown and eligible per-tab environment overrides are passed to Rex.
- **Persistent project sessions.** Closing a project or restarting the IDE keeps its shells running in Rex. Reopen the project to restore its tabs.
- **Live tab sync.** Tab creation, renaming, selection, reordering, and closure sync between IntelliJ IDEA and Rex. Rex windows created with `--keep-open` keep their tabs and output after the command exits.
- **Session management.** The dropdown next to `+` lists sessions in Rex Server order. You can switch sessions, create one, or rename or kill the current session. Switching keeps the previous session's terminals running.
- **Focus handoff.** IntelliJ IDEA reclaims terminal input on focus and mirrors the output while Rex.app owns the terminal.

### Requirements

- **IntelliJ IDEA 2026.2+** (or another JetBrains IDE 2026.2+ with the bundled Terminal plugin).
- Local **[Rex Server](https://superlogical.com)** running on your machine.
  - **macOS**: Primary target (auto-discovers `~/Library/Application Support/rex/server.sock` and integrates with `Rex.app`).
  - **Linux**: Supported via `REX_SERVER`, `$XDG_RUNTIME_DIR/rex/server.sock`, or `~/.local/state/rex/server.sock`.

*Unofficial community plugin. Not affiliated with or endorsed by Superlogical, Inc.*
<!-- Plugin description end -->

## Usage

Open the **Terminal** tool window after installing the plugin.

- The Terminal tool window displays **Rex** while integration is enabled. Toggle **Use Rex Backend** in its gear menu.
- The default project session is named `ij:<parent-folder>:<project-name>` and saved in the project workspace.
- New tabs use titles such as `Rex`, `Rex #2`, or `Rex: <subdir>`. Synced tabs use the Rex window label, with the terminal block label as a fallback.
- Use **New Rex Session** in the dropdown next to `+` to create a session and switch to it. **Rename Current Session** updates its server label. **Kill Current Session** asks for confirmation before ending all terminals in that session.
- Verify a tab is running inside Rex by checking `env | grep '^REX_'` (`REX_SERVER`, `REX_BLOCK`, etc.).

### Socket Discovery

`ij-rex` checks these locations in order for the local Rex Server socket.

1. Custom socket path configured in `ij-rex.xml` (`customSocketPath`), if set.
2. `REX_SERVER` environment variable (`unix:///path/to/server.sock` or raw path).
3. Default OS path
   - macOS: `~/Library/Application Support/rex/server.sock`
   - Linux: `$XDG_RUNTIME_DIR/rex/server.sock` (falling back to `~/.local/state/rex/server.sock`)

If the socket is not reachable, `ij-rex` leaves the command untouched so IntelliJ IDEA opens your standard shell.

## Installation

- **From GitHub Releases**

  Download the latest `.zip` archive from [GitHub Releases](https://github.com/NordCoderd/ij-rex/releases/latest) and install it via
  <kbd>Settings/Preferences</kbd> &gt; <kbd>Plugins</kbd> &gt; <kbd>⚙️</kbd> &gt; <kbd>Install Plugin from Disk…</kbd>.

- **Build from source**

  ```bash
  ./gradlew buildPlugin
  ```

  The 1.0.0 build produces `build/distributions/ij-rex-1.0.0.zip`.

## Development

```bash
# Run unit, platform, and live smoke tests (live smoke tests skip automatically if Rex Server is not running)
./gradlew test

# Launch a sandboxed IntelliJ IDEA instance with ij-rex installed
./gradlew runIde

# Build the distributable plugin archive
./gradlew buildPlugin

# Run IntelliJ Plugin Verifier checks
./gradlew verifyPlugin
```

## License

This project is licensed under the [MIT License](LICENSE).
