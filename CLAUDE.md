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
- Which screen follows which is tested on the whole app: `testutil/AppDriver` opens it and taps, `TabNavigationTest` is the pattern.

## Releases and updates

- `.github/workflows/build.yml` builds the debug APK on every push to `main` and replaces the release tagged `latest`
  (title "Big Spender build #N"). It signs with this PC's debug keystore (secret `DEBUG_KEYSTORE_BASE64`) and gets the
  Firebase values from the secret `FIREBASE_PROPERTIES`, so its builds install over local ones. `versionCode` never changes;
  `BuildConfig.BUILD_NUMBER` is the run number (0 for a local build).
- `update/AppUpdater` checks that release with a read-only GitHub token from `HouseholdSettings.extras.githubToken`
  (the repo is private), downloads the APK and opens the system installer. It prompts at start only on GitHub builds.

## Package layout (`app/src/main/java/com/publabs/bigspender/`)

| Package | Owns |
|---|---|
| `data/` | Room entities, DAOs, database, repositories, seed data |
| `domain/` | Pure Kotlin logic, no Android imports: categorisation engine, dedupe, CSV reading and layout inference (`domain/csv`), reconciliation detectors, exclusion rules, report aggregation. Unit-tested on the JVM |
| `ingest/` | Transaction sources: screenshot/PDF via Claude, bank CSV exports read by code (`CsvImporter`), bank notification listener, manual entry; the import staging/review pipeline. `TransactionSource` is the plug-in point (open banking would be a future source) |
| `ai/` | Claude client and features: categorisation, document extraction, receipt splitting, ask-your-data chat, reconciliation hints |
| `sync/` | Firebase auth, household membership, Firestore sync engine, per-field merge, secret-gift private collection, `firestore.rules` |
| `ui/` | Compose screens, navigation, theme, view models |

Navigation: four bottom tabs (Overview, Transactions, Import, Categories). `TabActions` puts the assistant, the Inbox and a
three-dot menu (rules, merchants, exclusions, links log, accounts, settings) at the top right of each tab screen. Those open
over the current tab and a tab tap closes them. The Inbox holds only things needing a decision;
links applied automatically are listed under the menu's Transfers & payments. Whatever leads to a tab, the bottom bar or a
button on a screen, goes through `switchTab` (`ui/nav/TabNavigation.kt`), which closes everything and restores nothing. Popping
back to a tab is no substitute: a screen opened from the Inbox may have another tab below it.

## Core concepts

- **Accounts**: CIBC Visa (Ryan), BMO Mastercard (Julie), TD chequing (shared), Scotiabank chequing (shared). User-editable.
- **Categories**: two-level (category > subcategory), kind EXPENSE or INCOME, optional monthly budget per subcategory. Seeded on first run from `app/src/main/assets/seed/` (a copy of `docs/sheet-seed/`; a test checks they match) with deterministic ids, so two phones that seed separately merge instead of duplicating.
- **Editing the tree** (`domain/categorize/CategoryEditor`, from the Categories tab): a subcategory can be moved under another category of its kind (edit it and pick the category; ids do not change, so everything filed under it follows). Deleting a subcategory, or a category with its subcategories, either refiles its transactions, split parts, merchants, rules and staged suggestions under a chosen subcategory, or leaves the transactions uncategorised and deletes the merchants and rules that filed there. Archiving is the reversible alternative.
- **Categorisation order**: (1) manual choice on the transaction, (2) learned merchant index (normalised merchant -> subcategory, written whenever a user categorises by hand), (3) keyword/regex rules (seeded from the sheet's autofill keywords), (4) Claude, whose answers are cached in the merchant index marked as AI so they can be reviewed.
- **A batch is hidden until it is ready**: `ImportRepository.whilePreparing` keeps a staged batch out of `observeBatches` while its AI suggestions are still being written, so it cannot be reviewed, added or discarded before its import job finishes.
- **Imports are staged**: every source produces a batch of candidate transactions that the user reviews before commit. Dedupe runs against existing rows (same account, amount, date within a few days, similar description). A notification-captured transaction is provisional and gets merged with the statement row when that arrives. Its id is made from what the alert says, the digits of the card included (`NotificationIngestor.idsFor`), so an alert of a shared account that both phones capture is one transaction, and a copy added late undoes no edits (`SyncedRepository.insertOnce`). The date is part of the id: an alert that reaches a phone a day late joins the first row only if that has synced by then. Phones whose builds make these ids differently would each add a row, so do not change the recipe lightly.
- **Adding is done when the rows are in**: `DefaultImportPipeline.commit(batchId, onStored)` hands the review screen its result at that point; the follow-ups (other waiting imports checked again, links looked for, which can ask Claude) go on in the app scope. The batch is COMMITTED before them, so the screen must not take that for an old import. A review with nothing left to review closes itself (`ReviewUiState.over`).
- **Undoing an import** (`DefaultImportPipeline.undo`, from Recent imports on the Import tab): deletes the rows the batch created, with their splits and links, and marks it UNDONE. Rows it only merged into (known from the staged rows, which stay after a commit) are kept and become provisional again. Batches are local, so only the phone that imported can undo.
- **Data entry paths** (all end in a staged batch): screenshots / PDFs picked or shared, read by Claude; bank CSV exports picked, shared or opened with the app, read by code; bank notifications; receipts; manual entry. All files enter through `DocumentImporter.importUris`, which routes by content (`ContentSniffer`: PDF / image magic bytes, otherwise text means CSV), never by the declared MIME type. A failed extraction, and a CSV whose columns need choosing, keeps its files in `filesDir/imports/<id>/` for Retry.
- **CSV import** (`domain/csv` + `ingest/CsvImporter`): rows are parsed deterministically (`CsvReader`, `CsvDateFormat`, `CsvMoney`, `CsvRows`); Claude never sees or produces a row.
  - The layout (`CsvMapping`) comes from, in order: the user's choice for this import; a mapping remembered for the file's signature; `CsvAnalyzer` (header names checked against content, else column profiling); the fast model shown only the preamble and first 8 rows (`ClaudeCsvLayoutAdvisor`, an answer that does not fit the file is discarded); else the manual columns screen, with the import parked as a failed batch (`ImportOutcome.needsColumns`).
  - Bank profiles (`CsvProfiles`) are data and never say where columns are: they only add an account guess and, for a single amount column, which sign is spending. They are from memory and third-party descriptions, not verified against real exports, so inference must keep working without them.
  - Sign rule (`CsvRows`, `CsvSigns`): CR/DR suffix, then a debit/credit type column, then which column of a pair, then the sign (negative is money out); `CsvMapping.flipped` inverts the result for a whole file. When header names do not settle it: a running-balance column decides exactly, else the account type and a majority check (a file that would be mostly income is flipped with a warning). The review screen states the rule per file and offers "Flip in/out for all rows".
  - A file with both a `Category` and a `Subcategory` column (an old household spreadsheet, or this app's own export) brings its
    categories along, matched by name. They are staged as `CategorySource.FILE`, win over the index and rules, and are stored as MANUAL
    without teaching the merchant. Names the household lacks are listed in a warning. A lone category column (a bank's wording) is ignored.
  - One file is one document of the batch. CSV rows are duplicates of other CSV rows only on the same date (`DedupeItem.exactDates`), so a daily purchase is not swallowed by yesterday's; against screenshot / alert / manual rows the usual date window applies. Identical rows inside one file are kept.
  - `csv.json` beside the saved files holds each file's name, mapping, account and signature. On commit (`CsvImporter.commitRemembering`) the mapping is remembered per account and signature (header names, or delimiter + column shape when there is no header) in `HouseholdSettings.extras` under `csvMappings`, so it syncs to the other phone.
- **Clearing history**: Accounts > an account > "Delete transactions in a date range" (`TransactionRepository.deleteRange`), for when
  another source covers those dates better.
- **Teaching vs one-off**: a hand-made category teaches the merchant by default. Teaching also refiles the merchant's other rows that are uncategorised or were filed automatically (index, rule, Claude), whether or not the row taught from already had a category; rows filed by hand keep theirs. "Just this one" (`setManualCategory(teach = false)`) files only that row, and takes back a lesson for the same merchant and category. A row whose manual category differs from the merchant index is shown as a one-off (`isOneOff`).
- **Processor codes**: "PAYPAL * TFSAR8UJ" keeps the code ("PayPal TFSAR8UJ"), since it is PayPal's name for one merchant; "PAYPAL *SHOPNAME" becomes the shop.
- **E-transfer names** (`domain/etransfer`): a statement shows an e-transfer only as a code. Screenshots of the bank's e-Transfer history are read by Claude (`ClaudeEtransferReader`) into person / date / amount entries; `EtransferMatcher` joins them to bank rows on direction, exact amount and date in code, the user confirms, and `EtransferLabeler` renames the row "E-transfer to <person>" (the merchant key, so teaching works per person).
- **Fee rebates**: `FeeRebateDetector` links a bank fee with its rebate on the same account (TD's monthly fee and "ACCT BAL REBATE") as a reimbursement, so the pair nets to nothing.
- **Exclusions**: a transaction can be excluded from totals (shared, for decluttering) by hand or by an exclusion rule (pattern on description, e.g. monthly account fees). Re-including a rule-excluded row by hand sets `exclusionOverridden`, which every rule run respects (`ExclusionService.setManuallyExcluded` / `followRules`).
- **Secret gifts** (called "Hidden" on screen; "secret" in code and sync documents): a transaction marked secret is invisible on the partner's phone and absent from their totals until the owner reveals it or a reveal date passes. On the owner's phone it is also left out of report totals and charts until then (`ReportOptions.includeSecret`), so both phones show the same numbers. Until then it also stays out of what needs a category, the Inbox and links log, receipt and e-transfer matching and the assistant's searches. It is reachable only through the transactions list's Hidden filter; the CSV export still includes it, flagged. Enforced by storing it in a per-user private Firestore collection, not just by UI filtering. Its merchant lesson and links are kept there too, and ones that were shared before are taken back: a stub takes their place, on which the partner's phone deletes its copy. While the user hides anything, a new merchant that no row in the open is from waits as well, as a statement often names the gift's shop differently than the alert did (`SyncDocs.Telltale`). A daily WorkManager job (`sync/SecretRevealWorker`) processes reveal dates when the app is not opened.
- **Reconciliation**: detectors propose links (internal transfer between own accounts, credit-card payment from chequing to card, reimbursement such as a Manulife deposit against an earlier health expense). A card payment is recognised from one side alone (a single-leg link, joined when the other side is imported): a bank row naming the card, or a card credit worded as a payment or named only after the paying bank (CIBC shows "TD CANADA TRUST TORONTO"). Rows show what the link makes them ("Card payment", `linkLabel`), not "Linked". High-confidence links are applied automatically and logged; lower-confidence ones become suggestions the user confirms or rejects. Every applied link can be undone from the log. A link that code found has an id made from its type and members (`ReconciliationLink.idFor`), so both phones finding it store one link. Linked transfer/payment legs are left out of spending and income totals and of what still needs a category, and the link stands in place of a category (`takesNoCategory`: no picker, skipped by bulk categorising). The transactions list leaves a link out by default ("Cancelled out", `cancelledOutLinkIds`) only when it reconciles, i.e. all its sides are there, so a single-leg payment stays listed; a reimbursement nets against the expense it repays.
- **Sync conflicts**: every synced row carries a per-field hybrid-logical-clock map. Merging takes the newest value per field, so edits to different fields of the same row on two phones both survive. Deletes are tombstones. `HouseholdSettings.extras` merges key by key (`KEYED_FIELDS` in `FieldMerge.kt`), and the first save of the settings on a phone claims only what it sets, so a phone that saves something before it joins does not wipe the household's keys (`SettingsRepository.beforeJoining` puts right what builds up to 13 saved). When exclusion rules, category rules or merchant mappings arrive from the other phone, `sync/RemoteChangeReactor` re-runs them (debounced, no AI) over local transactions.

## Data layer rules

- Synced entities implement `SyncedEntity` (`id`, `updatedAt`, `deleted`, `fieldClocks`, `dirty`) and are `@Serializable`;
  the same JSON form is used to diff writes, to merge, and as the Firestore document.
- Write synced tables only through the repositories in `data/repo` (`upsert`, `update(id) { it.copy(..) }`, `delete`).
  They stamp changed fields with an HLC and set `updatedAt` and `dirty`. DAOs are for reads and for the repositories.
- No SQL foreign keys (rows arrive from the other phone in any order); tolerate dangling ids.
- The sync engine works through `AppContainer.syncStores` (`SyncStore`: `getDirty`, `markClean`, `applyRemote`).
- Schema changes: bump `AppDatabase.version`, add a migration, commit the new file under `app/schemas/`, and give new
  entity properties a default value so older documents still decode.
- New enum constants: `SyncCodec.decode` replaces a constant this build does not know with the property's default (so an
  older app keeps receiving rows a newer one wrote), which is one more reason every synced enum property needs a default.
- Services that later work replaces (`auth`, `syncEngine`, `ai`) are `var`s on `AppContainer` with local-only defaults.

## Claude API rules (`ai/`)

- Everything goes through `ClaudeClient` (API version `2026-10-21`); features never build HTTP themselves. Models come from
  settings: fast (`claude-haiku-5-5`) for categorisation, smart (`claude-opus-5-5`) for everything else.
- Current models reject `temperature`/`top_p`, thinking budgets and forced `tool_choice`. Single-shot features get JSON via
  `output_config.format` (`Schema` helper); set `effort` explicitly; read content blocks by type (thinking blocks come first).
  The CSV layout question also uses the fast model, at low effort.
- The model reads and judges; code does the arithmetic. Amounts cross the API as printed text and are parsed to cents in
  code; ids cross as short codes (S1, M1, R1). Chat figures come only from `SpendingToolbox` results.
- The assistant chat never writes. Its `propose_*` tools (categorise, exclude, link, add rule) only record a
  `ProposedAction`, built by code from rows a search returned in the same question (ids cross as T1, T2). The chat screen
  shows each as a card; `ui/chat/AssistantActions` applies it through the normal services only when the user confirms,
  and the decision is stored on the message and retold to the model in later questions.
- Chat totals are `domain/report` totals: `SpendingToolbox` reads `ReportData` from `container.reports` and only relabels groups.
- Keep prompt prefixes stable (instructions, category list, tool list) and put dates and per-request data after the cache
  marker. Tests use `FakeClaudeApi` (an OkHttp interceptor with Messages API fixtures); no real key in tests.

## Conventions

- No personal financial data in the repo beyond the category/budget seed. Tests use made-up transactions.
- Keep secrets (`local.properties`, API keys, keystores) out of git.
