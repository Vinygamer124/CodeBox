# CodeBox

Pocket workspace for GitHub on Android: clone, edit, commit, push, run shell commands, read build logs.

## What's new in 1.1
- **Termux bridge** - Terminal tab > *Termux*: every line runs in the real Termux bash (python, node, clang, ssh, `pkg` ...). Unknown commands in the built-in shell fall back to Termux automatically. Setup: Terminal > *Termux setup*.
- **Repositories in shared storage** (optional, required for Termux): Home > menu > *Storage location*.
- **Editor**: undo/redo, find & replace, go to line, line numbers, word wrap, font size, `edit <file>` command.
- **Files**: long-press to multi-select; Copy / Move (paste in any folder or repo) / Delete.
- **Repository deletion fix**: folders without `.git` are now listed and deletable; deletion repairs permissions, never follows symlinks and reports failures; terminal `rm` can no longer wipe `.`/`..`; the UI recovers when the open repo is deleted.
- **Nested-repo fix**: terminal `git clone <url>` clones to the top level (`owner__repo`), ZIP extract strips the single top folder, nested repos are flagged and can be moved out.

## Build
GitHub Actions (`.github/workflows/build.yml`) builds `CodeBox-debug.apk`; locally: `gradle assembleDebug` (JDK 17, Android SDK 35).

BusyBox (`libbusybox.so`) is from osm0sis' busybox-ndk.
