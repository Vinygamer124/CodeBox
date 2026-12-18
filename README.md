# CodeBox

Pocket workspace for GitHub on Android: clone, edit, commit, push, run shell commands, read build logs.

## What's new in 1.4
- **Files over 100 MB are skipped by Commit / Sync** (GitHub refuses them); the Commit result lists which ones were left out.
- **Download the whole project as a ZIP** from the repository menu (top right), with or without the `.git` folder.
- **Run workflow now asks first**: the ▶ button on the Build tab opens a form with the branch and every `workflow_dispatch` input of the workflow (text, number, true/false switch, choice list, required fields) before anything starts. Workflows without `workflow_dispatch` are reported instead of failing with a 422.

## What's new in 1.2
- **Downloads tab**: download release files and GitHub Actions artifacts to any folder you pick, with a live progress card (percent, speed, time left), automatic resume after network errors and a Cancel button. Releases and artifacts can also be deleted from here.
- **Repository settings** (⋮ menu in a repository, or on a repository row): rename (the local folder and `origin` follow), switch private ⇄ public, edit the description, archive, open on GitHub.
- **Build tab**: live progress of a running build (current step, step counter, elapsed time, auto-refresh), re-run / re-run failed jobs / cancel / delete a run, and start a workflow by hand (▶).
- **Files tab**: files and folders with uncommitted changes are highlighted in yellow; opening a repository and folders are animated.
- Delete dialog has *Paste* / *Fill name* buttons for the confirmation text.
- Fixed the Files tab sometimes listing the repositories folder (a repo "inside" another) right after launch.
- **New repository**: Home > menu > *New repository* - creates the folder, README + first commit on `main`, and (optional) the GitHub repo + first push.
- **Delete repository**: trash icon on Home or in the GitHub tab; optionally also deletes on GitHub (type `owner/repo` to confirm; token needs the `delete_repo` scope).
- **Build tab**: *Download* (save errors / full log as .txt) and *Copy all*.
- **Fixed crash** when reopening the app after swiping it out of recents (init order in the view model).
- **Fixed crash** when dragging a text selection while scrolling long logs / terminal output.
- **Fixed signing key** (`app/codebox.jks`): every build has the same signature, so new APKs update over the old one. APKs built before 1.2 used a random key - uninstall once.

## What's new in 1.1
- **Termux bridge** - Terminal tab > *Termux*: every line runs in the real Termux bash (python, node, clang, ssh, `pkg` ...). Unknown commands in the built-in shell fall back to Termux automatically. Setup: Terminal > *Termux setup*.
- **Repositories in shared storage** (optional, required for Termux): Home > menu > *Storage location*.
- **Editor**: undo/redo, find & replace, go to line, line numbers, word wrap, font size, `edit <file>` command.
- **Files**: long-press to multi-select; Copy / Move (paste in any folder or repo) / Delete.
- **Repository deletion fix**: folders without `.git` are now listed and deletable; deletion repairs permissions, never follows symlinks and reports failures; terminal `rm` can no longer wipe `.`/`..`; the UI recovers when the open repo is deleted.
- **Nested-repo fix**: terminal `git clone <url>` clones to the top level (`owner__repo`), ZIP extract strips the single top folder, nested repos are flagged and can be moved out.

## Build
GitHub Actions (`.github/workflows/build.yml`) builds a signed `CodeBox-<version>.apk` and publishes it to the `latest` release on every push (tag `v*` = permanent release); locally: `gradle assembleDebug` (JDK 17, Android SDK 35).

BusyBox (`libbusybox.so`) is from osm0sis' busybox-ndk.
