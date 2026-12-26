# terminal

Standalone Android root terminal app with Material 3 theming and quick container entry.

## Features
- Opens Android host root shell by default; enter containers on demand via `deb` (Debian chroot) or `arch` (DroidSpaces Arch)
- Multi-window Recents cards and launcher shortcuts (New Terminal / New Debian / New Arch)
- 120Hz VSync-synced sub-pixel smooth scrolling and fling inertia on the main scrollback buffer, with native `TerminalView` passthrough for alternate-screen / mouse apps
- Material 3 theming with 9 palettes (including Monet Dynamic Color), Light/Dark/System modes, and AMOLED Pure Black — live switching without interrupting active sessions
- Preserves soft keyboard open/closed state across app switching
- Race-free process tree and mount-namespace cleanup on session/window exit
