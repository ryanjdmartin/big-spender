# Big Spender

A private household spending tracker for Android (sideloaded, two phones). Its purpose is to show how
expenses and income change over time by category and subcategory, with budget comparison as a secondary
view. Transactions come in with as little typing as possible: banking-app screenshots and statement PDFs
read by Claude, CSV exports from the banks' websites read by the app itself (no key needed; good for a year
or two at once), bank notifications, receipts, and manual entry as a fallback. Everything is stored locally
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
| `domain/` | Pure Kotlin: HLC and per-field merge (`domain/sync`), merchant normaliser and categoriser contracts (`domain/categorize`), CSV reading and layout inference (`domain/csv`) |
| `ingest/` | `TransactionSource`, `CandidateTransaction`, `ImportPipeline` contracts; screenshot / PDF and CSV importers |
| `ai/` | Contracts for the Claude features |
| `sync/` | `SyncEngine` / `AuthRepository` contracts and the local-only defaults |
| `ui/` | Compose shell: theme, bottom navigation, placeholder screens |

The seed (four accounts, the category tree with budgets, one keyword rule per spreadsheet autofill
keyword) is bundled from `app/src/main/assets/seed/`, a copy of `docs/sheet-seed/`. The Room schema is
exported to `app/schemas/`.

## Importing a CSV export

Download the transactions of an account as CSV from the bank's website, then either open the file with
Big Spender (from the browser's download notification or a files app), share it to Big Spender, or pick
it under Import > CSV file. Several files can be picked at once. Nothing is sent anywhere: the rows are
read on the phone and wait on the review screen like any other import.

- The app works out the columns itself (dates, description, one signed amount or a debit / credit pair)
  and says on the review screen how it told money in from money out, with **Flip in/out for all rows**
  if that is wrong.
- Rows a file shares with an earlier import, or with another file picked at the same time, are flagged
  as duplicates and left unticked. Identical rows inside one file are kept.
- If a layout cannot be worked out and a Claude key is set, the first few lines of the file (never the
  whole file) are sent to Claude to ask which column is which. Without a key, or if that fails, the
  import waits under "Waiting for you" with a **Choose columns** button.
- Once an import is added, its layout is remembered for that account, so the next file from the same
  bank needs no questions.

## Firebase setup

Sync is optional. Without the keys below the app builds and runs local-only (`BuildConfig.FIREBASE_*`
are empty, `AppContainer` keeps the no-op sync engine, and Firebase is never initialised). To let the
two phones sync, do this once, signed in to <https://console.firebase.google.com> with a Google account
(either person's; the project is free on the Spark plan, no billing needed).

### 1. Create the project

1. Click **Create a Firebase project** (or **Add project**). Name it, e.g. `big-spender`.
2. Turn **Google Analytics off** when asked (not used), then **Create project** > **Continue**.

### 2. Turn on Google sign-in

1. Left menu: **Build > Authentication** > **Get started**.
2. Tab **Sign-in method** > **Google** > flip **Enable**.
3. Pick a **support email** (your own address) > **Save**.

### 3. Create the database

1. Left menu: **Build > Firestore Database** > **Create database**.
2. Edition **Standard**, database ID left as `(default)`.
3. Location: **`northamerica-northeast2` (Toronto)**, or `northamerica-northeast1` (Montréal). This
   cannot be changed later.
4. Choose **Start in production mode** > **Create**. (Production mode denies everything until the
   rules from step 6 are published; that is what we want.)

### 4. Register the Android app

Both phones install the same debug-signed APK built on this PC, so one fingerprint, this PC's debug
key, covers both. Print it from Git Bash (the debug keystore exists once any debug build has run):

```bash
"/c/Users/jam82/AppData/Local/Programs/Eclipse Adoptium/jdk-17.0.20.1+1/bin/keytool.exe" \
  -list -v -alias androiddebugkey -storepass android -keypass android \
  -keystore "$USERPROFILE/.android/debug.keystore" | grep SHA1
```

or from PowerShell:

```powershell
& 'C:\Users\jam82\AppData\Local\Programs\Eclipse Adoptium\jdk-17.0.20.1+1\bin\keytool.exe' -list -v `
  -alias androiddebugkey -storepass android -keypass android `
  -keystore "$env:USERPROFILE\.android\debug.keystore" | Select-String SHA1
```

Copy the value after `SHA1:` (twenty pairs like `AB:CD:...`). Then in the console:

1. Gear icon (top left) > **Project settings** > tab **General** > section **Your apps** > the
   **Android** icon.
2. **Android package name**: `com.publabs.bigspender` (exactly).
3. **Debug signing certificate SHA-1**: paste the fingerprint. > **Register app**.
4. The console offers `google-services.json`. The build does not use it (and git ignores it), but it
   is a handy place to read the values for the next step; otherwise click **Next** until **Continue
   to console**.

If the APK is ever built on another computer, add that computer's debug SHA-1 too (**Project
settings > Your apps > Add fingerprint**), otherwise Google sign-in fails with a "developer error" /
"no credentials available" message.

### 5. Put the four values in `local.properties`

`local.properties` (repo root, git-ignored) gets four lines; `local.properties.example` shows them.

| Key | Where to find it |
|---|---|
| `firebase.projectId` | **Project settings > General > Project ID** (`project_info.project_id` in `google-services.json`) |
| `firebase.appId` | **Project settings > General > Your apps > App ID**, looks like `1:1234567890:android:abc123...` (`client[0].client_info.mobilesdk_app_id`) |
| `firebase.apiKey` | **Project settings > General > Web API Key**, starts with `AIza` (`client[0].api_key[0].current_key`) |
| `google.webClientId` | **Authentication > Sign-in method > Google > Web SDK configuration > Web client ID**, ends in `.apps.googleusercontent.com` (in the JSON: the `oauth_client` entry with `"client_type": 3`). It must be the *web* client, not the Android one |

```properties
firebase.projectId=big-spender-12345
firebase.appId=1:1234567890:android:0123456789abcdef
firebase.apiKey=AIza...
google.webClientId=1234567890-abc...apps.googleusercontent.com
```

These identify the project; they are not passwords (access is decided by sign-in plus the rules in
step 6), but they stay out of git anyway. Rebuild and reinstall the APK on both phones afterwards.

### 6. Publish the security rules

Node and the Firebase CLI are not installed on this PC, so paste the rules in:

1. Open `firestore.rules` (repo root) in a text editor, select all, copy.
2. Console: **Build > Firestore Database** > tab **Rules**.
3. Replace everything in the editor with the copied text > **Publish**.

Repeat whenever `firestore.rules` changes. (With the CLI installed instead: copy
`.firebaserc.example` to `.firebaserc`, put the project id in it, and run
`firebase deploy --only firestore:rules`.) No indexes need to be created.

### 7. Connect the two phones

1. Phone 1: sign in with Google in the app, then **Create household**. It shows an 8-character
   invite code (valid for 7 days).
2. Phone 2: sign in with its own Google account, then **Join with code** and type the code.

A household holds two people (`MAX_HOUSEHOLD_MEMBERS` in `sync/HouseholdRepository.kt` and
`maxMembers()` in `firestore.rules`). From then on each phone pushes its changes and listens for the
other's; everything keeps working offline and catches up later. Signing out or leaving the household
stops sync and leaves the data on the phone.

### How sync stores things

- `households/{hid}/{table}/{rowId}`: one document per row, the same JSON the app keeps locally plus
  `_serverTime` and `_node`. Conflicts merge per field by hybrid logical clock; deletes are tombstones.
- `households/{hid}/private/{uid}/transactions|transaction_splits/{rowId}`: secret gifts. Only that
  user can read them (enforced by the rules, not by the app). If the partner already had the
  transaction, the shared document is replaced by a stub without details and the partner's phone
  deletes its copy. The learned merchant and any links that would give it away are held back, or
  taken back, in the same way. Revealing (by hand, or when the reveal date arrives and the owner's
  phone next runs the app) moves it back to the shared collection.
- `users/{uid}` points at the household; `invites/{code}` lets a partner find it.
