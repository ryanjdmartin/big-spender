# Big Spender

A private household spending tracker for Android (sideloaded, two phones). Its purpose is to show how
expenses and income change over time by category and subcategory, with budget comparison as a secondary
view. Transactions come in with as little typing as possible: banking-app screenshots and statement PDFs
read by Claude, bank notifications, receipts, and manual entry as a fallback. Everything is stored locally
in Room and works offline; Firebase (Google sign-in + Firestore) is optional and only used to sync the two
phones. `CLAUDE.md` is the architecture brief.

## Build (Windows desk PC)

Requirements already on this machine:

- JDK 17 at `C:\Users\jam82\AppData\Local\Programs\Eclipse Adoptium\jdk-17.0.20.1+1`.
  The `java` on `PATH` is Java 8 and must stay that way, so set `JAVA_HOME` per shell instead.
- Android SDK at `C:\Users\jam82\Android\Sdk` (platform 36, build-tools 36.1.0).
- `local.properties` in the repo root with `sdk.dir` (git-ignored; copy `local.properties.example`).

From Git Bash, in the repo folder:

```bash
export JAVA_HOME='C:\Users\jam82\AppData\Local\Programs\Eclipse Adoptium\jdk-17.0.20.1+1'
./gradlew :app:assembleDebug        # APK: app/build/outputs/apk/debug/app-debug.apk
./gradlew :app:testDebugUnitTest    # JVM unit tests (pure logic + Room via Robolectric)
```

From PowerShell:

```powershell
$env:JAVA_HOME = 'C:\Users\jam82\AppData\Local\Programs\Eclipse Adoptium\jdk-17.0.20.1+1'
.\gradlew.bat :app:assembleDebug
```

Run one Gradle build at a time (the PC has 4 cores and 14 GB; the daemon is capped at 2 GB in
`gradle.properties`). The first build downloads dependencies and takes several minutes.

Toolchain: Gradle 9.8.1 (wrapper), Android Gradle Plugin 9.5.3 with its built-in Kotlin support
(Kotlin 2.5.0), KSP 2.3.15, compileSdk/targetSdk 36, minSdk 29. All versions are in
`gradle/libs.versions.toml`.

Some libraries are deliberately one release behind (Compose BOM 2026.06.01, core-ktx 1.18.0, lifecycle
2.10.0, navigation 2.9.8, activity 1.12.4, OkHttp 5.4.0, Coil 3.5.0): their newer releases require
compileSdk 37, and this PC only has platforms 35 and 36 installed. To move up, install
platform 37 into the SDK, raise `compileSdk`, then bump those versions together.

## Install on a phone

1. On the phone: enable Developer options and USB debugging, plug it in, and tap **Allow** on the
   debugging prompt.
2. From Git Bash in the repo folder:

```bash
ADB='/c/Users/jam82/Android/Sdk/platform-tools/adb.exe'
"$ADB" devices                                              # the phone should be listed as "device"
"$ADB" install -r app/build/outputs/apk/debug/app-debug.apk
```

A phone listed as `unauthorized` has not accepted the prompt yet. Debug builds are signed with this PC's
debug keystore; a phone that already has a build signed elsewhere refuses the update
(`INSTALL_FAILED_UPDATE_INCOMPATIBLE`), and uninstalling to get past that deletes the app's local data.

## Project layout

Single module `app`, package `com.publabs.bigspender`:

| Package | Contents |
|---|---|
| `data/` | Room entities, DAOs, `AppDatabase`, repositories (`data/repo`), first-run seed (`data/seed`) |
| `domain/` | Pure Kotlin: HLC and per-field merge (`domain/sync`), merchant normaliser and categoriser contracts (`domain/categorize`) |
| `ingest/` | `TransactionSource`, `CandidateTransaction`, `ImportPipeline` contracts |
| `ai/` | Contracts for the Claude features |
| `sync/` | `SyncEngine` / `AuthRepository` contracts and the local-only defaults |
| `ui/` | Compose shell: theme, bottom navigation, placeholder screens |

The seed (four accounts, the category tree with budgets, one keyword rule per spreadsheet autofill
keyword) is bundled from `app/src/main/assets/seed/`, a copy of `docs/sheet-seed/`. The Room schema is
exported to `app/schemas/`.

## Firebase setup

TODO (sync work): create the Firebase project, enable Google sign-in and Firestore, register the
Android app (`com.publabs.bigspender`) with this PC's debug SHA-1, deploy `firestore.rules`, and fill in
the `firebase.*` / `google.webClientId` keys described in `local.properties.example`. Until those keys
are present the app builds and runs local-only: `BuildConfig.FIREBASE_*` are empty strings and
`AppContainer` wires the no-op sync engine and auth.
