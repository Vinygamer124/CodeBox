# CodeBox

Pocket GitHub workspace for Android (Kotlin · Jetpack Compose · Material 3).
Clone, edit, commit, pull/push, run shell commands and read CI build errors — no Codespaces needed.

* Sign in with a GitHub Personal Access Token (scopes: `repo`, `workflow`). Stored encrypted with the Android Keystore.
* Git runs on JGit (pure Java) – no external binaries.
* Terminal is a built-in bash-like shell (pipes, `&&`, `;`, `>`/`>>`, globs, `$VARS`) with native `ls cat grep find sed zip unzip cp mv rm mkdir touch head tail wc echo git …`; anything else falls back to the device's `/system/bin` tools.
* Build tab reads GitHub Actions runs for the active repo and extracts Kotlin/Gradle errors.

## Build
* Android Studio: open this folder (it uses Gradle 8.9 via `gradle/wrapper/gradle-wrapper.properties`).
* CI: push to GitHub; `.github/workflows/build.yml` builds `CodeBox-debug.apk` and publishes it to the `debug-latest` release.
