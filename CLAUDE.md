# Big Spender

Private household spending tracker for two people (Ryan and Julie), Android only, sideloaded (not published).
Primary purpose: see how expenses and income change over time by category/subcategory. Budget comparison is secondary.
The thing that killed previous attempts was data entry, so every design choice favours low-effort capture.

## Stack

- Kotlin, Jetpack Compose (Material 3), single Gradle module `app`, package `com.publabs.bigspender`.
- Room is the local source of truth (the app must be fully usable offline and with no Firebase configured).
- Firebase Auth (Google sign-in) + Cloud Firestore for sync between the two phones.
  Firebase is initialised manually from `local.properties` / BuildConfig values (no google-services plugin),
  so the project builds and runs local-only when no Firebase project is configured.
- Claude API over plain HTTPS (OkHttp + kotlinx.serialization). The API key is entered in Settings,
  stored in the household's settings so both phones get it, never committed.
- Manual dependency injection through an `AppContainer` (no Hilt). KSP for Room.
- Money is `Long` cents (CAD). Dates are `java.time.LocalDate`. Expense amounts are positive cents with a
  `direction` (EXPENSE / INCOME) rather than signed values.

## Build (this Windows PC)

- JDK 17: `C:\Users\jam82\AppData\Local\Programs\Eclipse Adoptium\jdk-17.0.20.1+1` (set `JAVA_HOME`; the `java` on PATH is Java 8, do not touch it).
- Android SDK: `C:\Users\jam82\Android\Sdk` (platforms 35, 36; build-tools 35.0.1, 36.1.0). `local.properties` sets `sdk.dir` (git-ignored).
- Run from Git Bash in the repo: `./gradlew :app:assembleDebug`, `./gradlew :app:testDebugUnitTest`.
- The machine is small (4 cores, 14 GB). One Gradle build at a time; keep `org.gradle.jvmargs` at or under 2g.
- Toolchain: Gradle 9.8.1 wrapper, AGP 9.5.3 using its built-in Kotlin (do not apply `org.jetbrains.kotlin.android`;
  the root build declares it `apply false` only to pin Kotlin 2.5.0), KSP 2.3.15, compileSdk/targetSdk 36, minSdk 29.
  Every dependency the planned features need is already in `gradle/libs.versions.toml` and `app/build.gradle.kts`.
- Do not bump Compose BOM, core-ktx, lifecycle, navigation, activity, OkHttp or Coil past the pinned versions: their
  newer releases need compileSdk 37 and only platforms 35/36 are installed (`checkDebugAarMetadata` fails otherwise).
- Unit tests are JVM tests in `app/src/test`. Anything touching Room runs under Robolectric with the in-memory
  database (`RepositoryTest` is the pattern: `AppContainer(context, AppDatabase.inMemory(context))`).

## Package layout (`app/src/main/java/com/publabs/bigspender/`)

| Package | Owns |
|---|---|
| `data/` | Room entities, DAOs, database, repositories, seed data |
| `domain/` | Pure Kotlin logic, no Android imports: categorisation engine, dedupe, reconciliation detectors, exclusion rules, report aggregation. Unit-tested on the JVM |
| `ingest/` | Transaction sources: screenshot/PDF and pasted bank-website text via Claude, bank notification listener, manual entry; the import staging/review pipeline. `TransactionSource` is the plug-in point (open banking would be a future source) |
| `ai/` | Claude client and features: categorisation, document extraction, receipt splitting, ask-your-data chat, reconciliation hints |
| `sync/` | Firebase auth, household membership, Firestore sync engine, per-field merge, secret-gift private collection, `firestore.rules` |
| `ui/` | Compose screens, navigation, theme, view models |

## Core concepts

- **Accounts**: CIBC Visa (Ryan), BMO Mastercard (Julie), TD chequing (shared), Scotiabank chequing (shared). User-editable.
- **Categories**: two-level (category > subcategory), kind EXPENSE or INCOME, optional monthly budget per subcategory. Seeded on first run from `app/src/main/assets/seed/` (a copy of `docs/sheet-seed/`; a test checks they match) with deterministic ids, so two phones that seed separately merge instead of duplicating.
- **Categorisation order**: (1) manual choice on the transaction, (2) learned merchant index (normalised merchant -> subcategory, written whenever a user categorises by hand), (3) keyword/regex rules (seeded from the sheet's autofill keywords), (4) Claude, whose answers are cached in the merchant index marked as AI so they can be reviewed.
- **Imports are staged**: every source produces a batch of candidate transactions that the user reviews before commit. Dedupe runs against existing rows (same account, amount, date within a few days, similar description). A notification-captured transaction is provisional and gets merged with the statement row when that arrives.
- **Data entry paths** (all end in a staged batch): screenshots / PDFs picked or shared (`DocumentImporter.importUris`); text copied from a bank's website transaction list, pasted on Import > Paste text or shared as `text/plain`, which opens that screen pre-filled (`DocumentImporter.importText`; the back-fill path, since banks keep years on the web but not as statements); bank notifications; receipts; manual entry. A failed extraction keeps its files or text in `filesDir/imports/<id>/` for Retry.
- **Pasted text** (`ai/ClaudeTextExtractor`, `ai/PastedText`): lines are numbered, the model returns the line each row starts on, and long pastes go in overlapping parts (160 lines, 40 shared). A part keeps only rows starting in the lines it owns, so repeats are never guessed at; `reconcile` repairs a row two parts place on different sides of a boundary. Code refuses rows whose amount is not printed near their line or whose date is not in the text. Limit: `TextImportLimits`. Stored as `SourceType.PDF`: do not add enum constants to synced fields without a plan for phones on an older build (they skip rows they cannot decode).
- **Exclusions**: a transaction can be excluded from totals (shared, for decluttering) by hand or by an exclusion rule (pattern on description, e.g. monthly account fees). Re-including a rule-excluded row by hand sets `exclusionOverridden`, which every rule run respects (`ExclusionService.setManuallyExcluded` / `followRules`).
- **Secret gifts**: a transaction marked secret is invisible on the partner's phone and absent from their totals until the owner reveals it or a reveal date passes. Enforced by storing it in a per-user private Firestore collection, not just by UI filtering. A daily WorkManager job (`sync/SecretRevealWorker`) processes reveal dates when the app is not opened.
- **Reconciliation**: detectors propose links (internal transfer between own accounts, credit-card payment from chequing to card, reimbursement such as a Manulife deposit against an earlier health expense). High-confidence links are applied automatically and logged; lower-confidence ones become suggestions the user confirms or rejects. Every applied link can be undone from the log. Linked transfer/payment legs are left out of spending and income totals; a reimbursement nets against the expense it repays.
- **Sync conflicts**: every synced row carries a per-field hybrid-logical-clock map. Merging takes the newest value per field, so edits to different fields of the same row on two phones both survive. Deletes are tombstones. When exclusion rules, category rules or merchant mappings arrive from the other phone, `sync/RemoteChangeReactor` re-runs them (debounced, no AI) over local transactions.

## Data layer rules

- Synced entities implement `SyncedEntity` (`id`, `updatedAt`, `deleted`, `fieldClocks`, `dirty`) and are `@Serializable`;
  the same JSON form is used to diff writes, to merge, and as the Firestore document.
- Write synced tables only through the repositories in `data/repo` (`upsert`, `update(id) { it.copy(..) }`, `delete`).
  They stamp changed fields with an HLC and set `updatedAt` and `dirty`. DAOs are for reads and for the repositories.
- No SQL foreign keys (rows arrive from the other phone in any order); tolerate dangling ids.
- The sync engine works through `AppContainer.syncStores` (`SyncStore`: `getDirty`, `markClean`, `applyRemote`).
- Schema changes: bump `AppDatabase.version`, add a migration, commit the new file under `app/schemas/`, and give new
  entity properties a default value so older documents still decode.
- Services that later work replaces (`auth`, `syncEngine`, `ai`) are `var`s on `AppContainer` with local-only defaults.

## Claude API rules (`ai/`)

- Everything goes through `ClaudeClient` (API version `2026-10-21`); features never build HTTP themselves. Models come from
  settings: fast (`claude-haiku-5-5`) for categorisation, smart (`claude-opus-5-5`) for everything else.
- Current models reject `temperature`/`top_p`, thinking budgets and forced `tool_choice`. Single-shot features get JSON via
  `output_config.format` (`Schema` helper); set `effort` explicitly; read content blocks by type (thinking blocks come first).
- The model reads and judges; code does the arithmetic. Amounts cross the API as printed text and are parsed to cents in
  code; ids cross as short codes (S1, M1, R1). Chat figures come only from `SpendingToolbox` results.
- Chat totals are `domain/report` totals: `SpendingToolbox` reads `ReportData` from `container.reports` and only relabels groups.
- Keep prompt prefixes stable (instructions, category list, tool list) and put dates and per-request data after the cache
  marker. Tests use `FakeClaudeApi` (an OkHttp interceptor with Messages API fixtures); no real key in tests.

## Conventions

- No personal financial data in the repo beyond the category/budget seed. Tests use made-up transactions.
- Keep secrets (`local.properties`, API keys, keystores) out of git.
