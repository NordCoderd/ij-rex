<!-- Keep a Changelog guide -> https://keepachangelog.com -->

# ij-rex Changelog

## [1.2.0] - 2026-12-31

### Fixed

- Fix an issue that could close Rex terminal tabs after several minutes without keyboard input, even while a command was still running. The plugin now answers server pings while idle.

## [1.1.0] - 2026-12-31

### Fixed

- Prevent duplicate terminal tabs when Rex updates arrive during tab creation or session switching.
- Keep the local shell when the plugin cannot bind a Rex window.
- Show the terminal application title for unnamed Rex windows with a generic shell label.

## [1.0.3] - 2026-12-24

### Added

- Use local Rex Server as the IntelliJ Terminal backend, with a gear-menu toggle and automatic fallback to the regular shell when the server is unavailable.
- Keep project sessions running across IDE restarts and restore their tabs when the project reopens.
- Sync tab creation, closure, names, selection, and order with Rex Server. Use terminal block labels when a window has no custom label.
- Switch, create, rename, and kill sessions from the Terminal `+` dropdown in Rex Server order. Switching leaves the previous session's terminals running.
- Reclaim terminal input when IntelliJ regains focus and mirror output while another Rex client owns the terminal.
- Keep tabs and output visible after commands in `--keep-open` terminals exit.
- Forward explicit shell selections and filtered per-tab environment overrides to Rex.

### Fixed

- Restore the user's Zsh startup configuration when opening a Rex terminal from IntelliJ.
