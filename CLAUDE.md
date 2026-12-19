# Anti-Vocale

Android application written in Kotlin for transcribing voice messages locally on-device.

## Project Info
- **GitHub:** `RisorseArtificiali/anti-vocale` (fork: `paoloantinor/anti-vocale`)
- **Language:** Kotlin
- **Platform:** Android

## Development
- Default branch: `main`
- Git protocol: SSH
- **Commit provenance:** every commit message carries an `Assisted-by: Claude <noreply@anthropic.com>` trailer (maintainer decision 2026-08-29, alongside the AI-assisted disclosure in README/CONTRIBUTING). Append it to every commit this agent creates.
- **Release branches MUST be merged back into main the same day the release ships.** A scoped micro-release cut from a side branch (the v1.11.3 pattern: branch off the previous tag, cherry-pick only the fix) leaves main without the version bump, notes, and changelogs: main sat at 1.11.1 while v1.11.2 and v1.11.3 were tagged on parallel lines (found 2026-09-06). After the release is out, `git merge vX.Y.Z` into main, resolving content conflicts toward main (it carries the superset; the release branch is the deliberately reduced scope); the merge's net diff should be version files only (`app/build.gradle.kts`, `docs/play-store/release-notes.xml`, `fastlane/**/changelogs/`). Then bump main's `versionName` to the NEXT planned version with a `-SNAPSHOT` suffix (e.g. `1.12.0-SNAPSHOT`; maintainer decision 2026-09-06) so unreleased builds self-identify in the About row instead of masquerading as the last release; the versionCode stays at the released base until the release bump decides the next one. Proof before cutting any new release: `git log vX.Y.Z --not main` is empty for every shipped tag, and main's versionName is the next-version SNAPSHOT (never equal to the last tag).
- **adb path:** bird: `~/Android/Sdk/platform-tools/adb`; Mac: `~/Library/Android/sdk/platform-tools/adb` (the RMX3853 is paired with both; the debug keystore is shared so cross-host installs keep app data; on the Mac prefix gradle with `JAVA_HOME=~/.sdkman/candidates/java/21.0.10-tem` and never pass `-PtestTmpDir`). Primary dev host since 2026-09-28: the Mac (herdr agent `av-mac`).
- **Build & install on device:** `./scripts/install.sh` (ALWAYS use this — never `./gradlew installDebug`)
- **Device:** Realme RMX3853 (Android 16, wireless debugging, paired once and persistently connected). It shows up in `adb devices` automatically, with a long mDNS serial like `adb-b51d20e6-XDR829 (2)._adb-tls-connect._tcp`. Do NOT run `adb disconnect` (it breaks the existing connection and `adb connect ip:port` will not re-establish it on a stale/rotated port). To target it, pass the serial to `-s` exactly as `adb devices` prints it; you can capture it with `D=$(adb devices | sed -n 's/^\(.*_adb-tls-connect\._tcp\)[[:space:]]*device$/\1/p')` and then `adb -s "$D" ...` (the serial contains spaces: an awk `$1` capture truncates it and adb reports "device not found"). The IP port (e.g. 192.168.20.174:40079) rotates and is irrelevant for commands. If the device ever drops off entirely, the user re-enables wireless debugging on the phone; otherwise no user input is needed.

@import docs/BUILD.md

## Key Identifiers

- **Package:** `com.antivocale.app`

## Project Structure

- `app/src/main/java/com/antivocale/app/` — Main source
  - `audio/`: Audio input domain; `AudioPreprocessor` (decode/chunking/VAD), `AudioDurationPolicy` (ALL duration ceilings + the long-audio warn decision, TASK-432: streaming 2h valve, whole-file heap-derived), `MemoryReadings` (one owner of platform memory reads), `PreprocessingErrorMessages` (localized error mapping)
  - `transcription/` — Transcription backends + model managers:
    - `SherpaBackend` (ONE sherpa-onnx engine; all built-in models are bundled-catalog entries: Parakeet TDT via OfflineRecognizer, Whisper via OfflineRecognizer, Qwen3-ASR via OfflineRecognizer, Nemotron 3.5 via OnlineRecognizer — the only streaming backend, GigaAM v3 Russian via OfflineRecognizer; per-entry `SherpaModelManager`/`SherpaModelDownloader` handle discovery + download)
    - `ExternalSherpaBackend` (user-imported external models, via OfflineRecognizer; dynamic BackendRegistry descriptors, `external:` prefix routing; ShareExternal family alias with chooser; families: Transducer/Whisper/CTC/SenseVoice/Canary)
    - `ModelFamilySupport` (per-family copy plans, metadata validation, sherpa config shared by external imports)
    - `LlmTranscriptionBackend` (Gemma via LiteRT-LM; VibeVoice `.litertlm` imports route to the TASK-872 multi-turn 3.47s-window loop, filename-gated); whistle via `WhistleNative` (TASK-853)
    - `TranscriptFuzzySearch` (TASK-911): the History search's similar-words scorer; `scoreIfMatches`/`scoreRanked` are its only public surface (the ViewModel and the SPI search op share the ranking so they cannot diverge)
    - `OrphanedModelDirCleaner` reclaims stranded old-version built-in dirs AND orphaned external-import dirs at startup (records-keyed live set, never the community-catalog index; 2h mtime grace for fresh dirs, TASK-657).
  - `service/`: `InferenceService` (foreground engine), `InferenceEnqueue` (the ONE enqueue path), `ResultNotificationFactory`, `OpenTranscribeProviderService`
  - `testing/`: `TestSpiOps` (the debug SPI engine; see the gotcha below)
  - `ui/` — Compose UI screens and view models
  - `receiver/` — Broadcast receivers + share-target aliases (ShareReceiverActivity)
  - `data/` — Preferences, ShareTargetManager, download infrastructure, `BackupArchiveCodec`/`BackupHistoryCodec`/`BackupSettingsKeys` (the Settings "Backup and transfer" archive, TASK-843/844)
  - `util/` — `CrashReporter` (flavor-split), `TranscriptFileSaver` (SAF auto-save), `AppNotificationChannel`, etc.
- `app/src/playStore/` — playStore-flavor source set: `CrashReporter` (Firebase-backed), `AndroidManifest.xml` (Firebase service suppression)
- `app/src/fdroid/` — fdroid-flavor source set: `CrashReporter` (logcat-only no-op). Firebase-free build for F-Droid.
- `app/libs/` — Prebuilt AAR (sherpa-onnx, NOT committed since v1.8.3): run `./scripts/fetch-sherpa-aar.sh` once after cloning, or Gradle fails resolving the runtime classpath
- `.sherpa-version`: marker file at the repo root (tag + srclib commit hash of the pinned sherpa-onnx). When bumping the sherpa version, update ALL SIX sync points: this file, `SHERPA_ONNX_VERSION` in `scripts/fetch-sherpa-aar.sh`, the `SRCLIB PIN` comment in `app/build.gradle.kts`, the pin in `eval/requirements.txt` (the eval venv must match the shipped AAR: `pip install -U sherpa-onnx==<ver>` in `eval/.venv`, verified by import), the inline fallback URL in `.github/workflows/android-release.yml`, and the F-Droid recipe's srclib pin in `metadata/com.antivocale.app.yml` (every recent-era block, not just the newest: TASK-1025 hardened the check). `scripts/check-sherpa-sync.sh` verifies all six plus the LIVE STATE (the venv's imported version and the fetched-AAR stamp: a pin that moved without a re-fetch or pip upgrade FAILS); run it after a bump and before any push.
- `docs/` — Build guides, research notes, scout reports
- `scripts/` — Build/install helpers (`install.sh`)
- `eval/` (desktop eval harness): `run_baseline.py` (WER/CER/loops via sherpa-onnx Python), `postprocess_score.py` (punctuation-pass scoring), `audio_loader.py` (shared ffmpeg+soundfile loader), `smoke_nemotron.py` (model validation). Uses `eval/.venv` with sherpa-onnx Python pinned to match `.sherpa-version` and `eval/requirements.txt`.
- `fastlane/` — Store listing metadata (en-US + it-IT) for F-Droid
- `metadata/` — F-Droid build recipe (`com.antivocale.app.yml`)

## Architecture Gotchas

**Build flavors: playStore vs fdroid.** Two product flavors (`flavorDimensions += "store"`):
- `playStore` — includes Firebase Crashlytics + Analytics (scoped via `"playStoreImplementation"`). Firebase plugins applied conditionally based on `gradle.startParameter.taskNames` containing "Fdroid".
- `fdroid` — Firebase-free. `CrashReporter` is a logcat-only no-op. No `google-services.json` needed.
- Same `applicationId` (`com.antivocale.app`) for both — users can switch stores.
- Build commands: `./gradlew assemblePlayStoreDebug`, `./gradlew assembleFdroidRelease`, etc.
- `./gradlew assembleDebug` is ambiguous (must specify a flavor).

**Unit tests:** `./gradlew :app:testPlayStoreDebugUnitTest` (CI runs the fdroid flavor, `testFdroidDebugUnitTest`: same shared suite, because the playStore debug build carries the `.debug` applicationIdSuffix, which the Firebase google-services.json has no client for). That suffix is a standing trap: the debug package is `com.antivocale.app.debug`, NOT `com.antivocale.app` (the user's real installed app), and the nightly build adds a third id, `com.antivocale.app.nightly` (TASK-838). Whatever touches package ids, shares, or notifications: verify which of the three you are driving. LOCAL suite runs on this workstation add `-PtestTmpDir=/home/pantinor/tmp-gradle` (opt-in hook; without it the test JVMs land on the quota-limited /tmp and whole runs fail on environmental IOExceptions alone, three times on 2026-09-25/26).

**Adding a transcription backend → start from BackendRegistry (TASK-254..324 migrated the dispatch sites).** Add a `BackendDescriptor` in `transcription/BackendRegistry.kt` (backend id, ModelType, share alias, preference accessors, display-name derivation). The registry's KDoc carries the live checklist of what consumes it and what legitimately remains separate. **The registry is NO LONGER stateless**: it takes `ExternalModelStore` + `ExternalModelRecordsProvider` as constructor params; hand-built instances create duplicate collectors and racing read-modify-write domains. Since the migrations:
- `ActiveModelRepository` (active model name/path), `TranscriptionOrchestrator` (backend loading + saved-path lookup), `ShareTargetManager`/`ShareReceiverActivity` (share targets and alias resolution) all dispatch through the registry.
- `SettingsViewModel` collects `ActiveModelRepository` (the old dual-state root smell is gone); `ModelViewModel`'s file-validity check keys on the descriptor's ModelType (the benchmark config build is a straight catalog lookup in `BenchmarkViewModel` since TASK-639 removed its last dispatch arm; the remaining BACKEND_ID constant uses are documented in the registry KDoc).
- Deliberately separate: `ExtractionService.ModelType` stays the persistence/bookkeeping enum (its download dispatch carries no registry data); the manifest `activity-alias` names stay literal strings (pinned by `BackendRegistryTest`); `PreferencesManager` is the data source the descriptors delegate to; `TranscriptionModule`'s `@IntoSet` DI registration is its own concern.
- The GGUF/llama-bro backend was REMOVED entirely (2026-09-23, TASK-639: fork deleted upstream, audio path dead on two fronts, LiteRT-LM is the shipped Gemma path). Re-adding is NOT a git-history restore alone: the fork is deleted (the JitPack coordinate is dead, an equivalent must be published first) and the 17 GGUF string resources removed from values/ plus 12 locales must come back too. Only if llama.cpp audio-Gemma ever lands.
- After adding a backend, still `grep -rE "BACKEND_ID" app/src/main` to confirm the constant uses are coherent.

## External-Models Platform (v2a)

User-imported sherpa-onnx models (Transducer / Whisper / CTC / SenseVoice / Canary / Moonshine / Dolphin families) as first-class backends. Per-family invariants that bite: chunk caps are family-declared (Whisper 30s, Canary 10s) and tightened at request time by `TranscriptionMemoryPolicy` (RAM-derived; floor = min(30, cap); fail-open on unreadable memory); `TranscriptionBackend.requiresVadAlignedChunking` forces VAD-aligned segmentation regardless of the user toggle (Canary, and Gemma since TASK-370); `ModelFamilySupport.featureDim` is per-family mel bands (80 default, 128 Canary: a wrong count fails the native load or decodes garbage, GH #68-adjacent lesson). Key components:
- `ExternalModelStore` (`data/`): JSON-serialized records in one DataStore key; single source of truth
- `ExternalModelRecordsProvider`: StateFlow seam for the registry's synchronous `backends` getter
- `BackendRegistry`: composes static descriptors + dynamic external descriptors (`external:<id>` prefix)
- `ExternalSherpaBackend`: one configurable engine, routed by the `external:` prefix in `TranscriptionBackendManager`
- `ExternalModelImporter` (`data/`): single pipeline for folder/URL/entry-JSON imports with SHA-256 pins
- `ShareExternal` manifest alias: family-level share target opening a chooser (resolved before the subtitle branch)
- `CustomTransducerMigrator`: one-shot migration in `BridgeApplication.onCreate` (runCatching, marker-first)

Reference docs: `docs/external-models.md` (user-facing import formats, schema).

Gotchas:
- `ExternalModelStore` has NO `@Inject` (defaulted lambda params break Dagger; AppModule provider instead)
- The `external:` prefix is intercepted BEFORE the registry lookup in the orchestrator (cold-start race)
- `buildCopyPlan` role matching: encoder/decoder by keyword, joiner also matches "joint" (GigaAM), tokens prefers rnnt-hinted and ctc-free `.txt` files

**Notification ids are a reserved-range contract.** The result allocator owns every id from 3000 up; fixed and banded ids (foreground 1001/1003, download band 2001..2100, Tasker 2201..2300, share-choice 2401..2500, history-error 2501) stay below it. The table lives on `ResultNotificationFactory.RESULT_NOTIFICATION_ID_BASE` and `ReservedNotificationIdContractTest` enforces it. A new notification id outside the contract silently replaces another notification.

**New transcription-request origin → start from `InferenceEnqueue` (`service/`), never call `startForegroundService` directly.** It is the ONE enqueue path (2026-09-13, TASK-500 review): it owns the API 31+ background-start restriction (the Tasker trampoline fallback preserves the request instead of dropping it) and returns a sealed `Outcome`. The previous six hand-built intent sites were consolidated there. A video-with-subtitles origin routes through `receiver/SubtitleChoice.offerIfTracks`, the shared probe+offer both the share receiver and the History browse FAB consume; the choice prompt and its timeout worker are keyed on the file path (re-offers replace, never stack).

**Transcript rendering → the shared cap (`ui/components/CappedTranscript.kt` + `ui/TranscriptRenderCap.kt`).** A repetition-loop transcript rendered at full intrinsic height exceeds Compose's 262142px Constraints limit and kills the History list on every render, bricking the app for that data (Crashlytics 2026-09-11, TASK-506). Every surface rendering transcript text (result block, summary/original, PROCESSING interim, PiP live view) goes through `CappedTranscriptText`; a new surface copying the pattern inline re-opens the crash class.

**A backend whose output carries its OWN speaker attribution must override `TranscriptionBackend.emitsNativeSpeakerLabels`** (TASK-872): the orchestrator suppresses the GH #83 speaker pass when the producer emits native labels (VibeVoice's literal "Speaker N:" text); a new such backend without the flag gets the app's labels ON TOP of its own (double labeling on every cue). The gate keys on the text's PRODUCER (first-pass delivery never skips), not the active backend.

**A new user-facing model size or language count goes through the placeholder pipeline, never a baked number** (TASK-942/946/947): catalog displays carry `sizePlaceholder`/`countPlaceholder` flags; the parser normalizes them into one ordered `PlaceholderSlot` list (order enforced at the type), `CatalogVariantUi` derives `titleFormatArgs`/`descriptionFormatArgs`, and render sites go through `variantTitle()`/`titleRes()` (`ui/components/PlaceholderStrings.kt`; the Context twin serves registry/orchestrator/notification sites). Locale strings hold only the claim sentence with `%1$d`/`%2$d` slots. `scripts/check-model-sizes.sh` (nightly + release CI) enforces the format contract, catalog-size parity across README/BUILD/user guides/listings, the claim-pins (`docs/quality-matrix.md`'s generated comment), and the count-window rule (ru/pl/uk plural-unsafe bands fail the build, TASK-948); run it after ANY catalog or model-string edit. The quality-matrix winners table regenerates with `python3 eval/results/matrix_report.py --docs-page docs/quality-matrix.md`; never hand-edit the generated block.

**Strings-edit battery (2026-11-19/20 lessons, four red CI runs):** after ANY edit to `values*/strings.xml` or the release-notes XML, the local battery is BOTH lints PLUS `./scripts/check-translation-package.sh` PLUS `./scripts/check-model-sizes.sh`, AND the commit must include `docs/i18v/` (the check reads the working tree but CI reads the commit: the 11-19 CSV miss). The release-notes byte-copy: `ReleaseNotesTest` pins `app/src/main/assets/release-notes.xml` byte-identical to `docs/play-store/release-notes.xml`; every docs edit requires `cp docs/play-store/release-notes.xml app/src/main/assets/release-notes.xml`. Every locale with both a release-notes.xml section AND a fastlane `changelogs/<code>.txt` (all 18 as of TASK-1214: ar, fi, nl-NL and ja-JP gained full XML sections) must stay in lockstep: the changelog carries the SAME bullet set as the XML's latest-version section minus heading, under F-Droid's 500-char cap (not the 490 Play cap). `scripts/tests/test_release_notes_parity.py` enforces this mechanically. The pre-push invariant gate (`.claude/hooks/pre-push-invariant-gate.py`, fires on `git push` from this checkout) enforces all of the above in seconds; the `#invariant-gate-escape` marker bypasses with justification.

**Transcript text on diarized rows → the SubtitleFormatter entry pair (`annotatedOrStored`/`nullableAnnotated`, TASK-598).** Every surface that shows transcript text (History rows and preview, TXT export arms, result notification body/copy/share, auto-copy) derives the SPEAKER-annotated form through the pair; a new surface reading raw `result` re-opens the inconsistency class the task closed. The polish/cue reconciliation (`alignPolishedText`) is strictly per-cue validated; never loosen it to total word count alone (a compensating merge+split silently shifts words between speakers, review F1).

**A new LogEntity column must reach the backup codec too.** `BackupHistoryCodec` claims column-completeness by construction; TASK-913 caught `switchedToSibling` shipped without its codec row, so backups silently dropped the flag. When Room gains a column, four places move together: `LogEntity` + the DAO projections (getAll AND searchAllRaw list every column explicitly) + `BackupHistoryCodec.rowToJson`/`rowFromJson` + the full-fidelity round-trip test (which pins the new column non-default). Explicit exception: the two storage-shape flags, `resultInParts` and `segmentsInParts` (TASK-1122), are the columns the codec must NOT carry; they describe the device's local storage shape, which the import re-derives from the payload lengths, so exporting them would either break older imports or lie about where the text lives.

**Process-lifetime coroutines use the injected `@ApplicationScope`** (`di/ApplicationScope.kt`, no dispatcher on the scope: launch sites pass their own). Never hand-build a scope for process-lifetime work; the four hand-built ones drifted (one lost the CrashReporter handler) and were consolidated in TASK-438.

**Language wiring is catalog data with a named owner:** `TranscriptionLanguagePolicy` maps the preference to what the recognizer consumes, dispatched on the catalog flags (`languageOption` streams per-stream, `passLanguage` offline, everything else gets ""). Since TASK-457 there is NO app-locale pin: the untouched default ("system" or "auto", both mean the same) keeps model-side detection, and only an explicitly pinned language reaches the model (Whisper forced decoding; single-language variants stay forced via `SherpaBackend.forcedLanguage`). The Settings picker derives its offered set from the same flags via `offeredLanguages` (installed variant's catalog languages, or the entry's own for streaming), and the benchmark site resolves through the same policy: change the mapping there, never at a call site.

**Debug-build test SPI:** the `TEST_SPI` broadcast reads/writes app state for device-driven tests (`docs/testing-spi.md` is the single op table: 20+ ops across preferences, models, history search/rows, notifications, clipboard, voice-note pipeline, navigation). Always invoke with `-n` pointing at the MANIFEST component `com.antivocale.app.debug/com.antivocale.app.receiver.TestSpiReceiver` (NOT the `testing.` package: that class is the op engine, and broadcasts to it enqueue silently and never dispatch) and launch the app once after a fresh install. Multi-word `--es` values need inner quotes (`--es value "'a b c'"`; adb re-parses on device and drops the tail). Release builds contain no receiver.

## Advanced integrations (WhatsApp, Open Transcribe)

Two integration pipelines live in the app; both are opt-in and privacy-contract-documented in their Settings copy.

**WhatsApp voice notes (TASK-271/272/821/835, merged 2026-10-14; both-client support TASK-875 / PR #164).** The pipeline: `data/VoiceNoteDetector` (FileObserver tree watchers; file notes fire on CLOSE_WRITE/MOVED_TO only, real WhatsApp downloads arrive as MOVED_TO temp+rename) → `data/VoiceNoteTreeGrant.resolve` (persisted SAF tree grant, child docId extends the TREE docId) → `data/VoiceNoteAutoTranscriber` → `InferenceEnqueue`. Sender labels: `receiver/VoiceNoteIdentityListener` (RAM-only cache, RAM TTL 6h) → `VoiceNoteSenderResolution.matchForDetection` (candidates bounded to notifications within 60s of the emission-stamped `VoiceNoteEntry.detectedAtMs`; one bounded 2s race-window re-check; a wrong name is worse than no name, so widening the window is NOT a fix, see TASK-833). Both WhatsApp clients ride this one pipeline: `data/VoiceNoteSource` (WHATSAPP / WHATSAPP_BUSINESS: package, media path, folder name, id namespace) parameterizes the detector, the grant (pick-time rejects a tree in the OTHER client's storage), the auto-transcriber (sourcePackage + sender match by exact package) and one `VoiceNoteDetectionCoordinator` per source, owned by `VoiceNoteDetectionCoordinators` (AppModule). The WhatsApp entry's id namespace is empty on purpose (pre-Business task ids and sandbox names unchanged); Business uses `voicenote_w4b_<PTT name>`. Settings live in the dedicated subpage (`VoiceNoteSettingsScreen`, one detection section per source; hub row in the main tree; the detectionAvailable gate stays inside the page so sender recognition remains reachable on Android 10). Device-proven reliability classes on ColorOS, all in the backlog: freezer kills (TASK-829), silent watch death after storage churn (TASK-830: remedy is a blind periodic re-subscribe, optionally a catch-up sweep), listener unbinding after a process kill (system rebinds only some listeners). The privacy contract: detection reads only the folder listing; a note is read only to transcribe it, on device; off = nothing read.

**Received-only gate (TASK-1187, GH #222 smartwatch workflow).** Opt-in per-client `voiceNoteIncomingOnly(source)`: skip the notes the user sends themselves. The gate runs in `VoiceNoteAutoTranscriber.enqueue` AFTER the SAF copy and AFTER the untouched label pass (a non-null senderName already answers Incoming); only on a label miss does `receiver/VoiceNoteIncomingGate` run the wide READ-ONLY pass over `cache.unconsumedForPackage` (one-sided window: back 10 min, forward only the race window; never marks consumed) and only when SIGHTED (cache accepting, listener connected longer than the lookback ago, not catchup) can a no-match skip. A skip is TERMINAL: `data/VoiceNoteSkipLedger` (bounded FIFO of task ids in DataStore; the catch-up watermark already advances on the detector's emission, skipped or not) short-circuits redeliveries, the sandbox copy is deleted, and the trace is one log line plus the per-source Settings counter. OFF = the branch is unreachable and the ledger is not consulted; cache seeding from getActiveNotifications stays OUT (its own task).

**Open Transcribe provider (TASK-785, experimental).** `service/OpenTranscribeProviderService` + `OpenTranscribeCallbackBridge` + `OpenTranscribeComponentSync`: vendor-neutral AIDL transcription contract (github.com/23rd/Scrib CONTRACT.md); clients like Forkgram list Anti-Vocale as their offline transcriber. Off by default; every write of the preference re-flips the manifest component through the BridgeApplication collector. openStream exists since TASK-930 (2026-12-02) in buffered form: live PCM writes spool to a disk-backed WAV (downmix + 16kHz/mono defaults, a 4h SESSION_MAX_SECONDS byte bound) and endOfStream rides the same orchestrator pipeline as the files arm, so capabilities.streaming is true; real-time interim decoding on streaming-capable models is a tracked follow-up, and contractVersion stays 3 (v4 maxSegmentDurationMs ignored, v5 file ranges unimplemented).

**Settings UI convention (maintainer rule 2026-10-14): a feature with N>=2 entries gets a dedicated subpage**, one `SettingsHubCard` row in the main tree that opens a `SubPageScrollScaffold` screen (flag + `closeSubPages` + BackHandler + an `AppNavigation.SUBPAGE_KEY_*` literal branch; the literal form is pinned by `AppNavigationTest`). The hub's search vocabulary is the static union of its children's strings (registry + pin test).

## NNAPI crash recovery (issue #26)

NNAPI is available on ALL devices including MediaTek. If a native crash occurs while NNAPI is the selected provider, `MainActivity` auto-resets the preference to CPU on the next launch (leveraging `NativeCrashDetector`). Users see one crash, then the app falls back safely.

## Models tab UX surfaces (1.17.0)

**Device-fit suggestions (TASK-1021):** a filter chip row ("Tutti i modelli" / "Suggeriti per il tuo telefono") on CONSTRAINED and STANDARD RAM bands; default OFF (the TASK-631 visibility principle). Ordering inside the budget: user-language coverage, then measured quality (model-accuracy.json), then size. The core is `ui/DeviceFitSuggestion.kt` (pure, JVM-testable). The header stack (language filter, tier line, chips) is collapsible; derivations live OUTSIDE the collapse guard.

**Wiped-imports recovery (TASK-963/971/973/1023):** when a system cleaner deletes imported model files (records intact, dirs gone), the startup scan posts a notification with Recover + Forget quick actions, and the Models tab shows a recovery banner at the TOP of the body with the same two closures. The Forget action removes the dangling records through `ExternalImportRepairer.forgetWipedImports()` (single-flight under the repair mutex, loadability re-checked per delete). In-app Forget retires the notice quietly; the notification's own Forget posts a neutral outcome. Both entry points ride ONE broadcast pipeline (`WipedImportRepairReceiver.forgetIntent`).

## Skills

- **`/model-scout [scope]`** -- Scout HuggingFace, GitHub releases, and the ASR landscape for new models, framework updates, and techniques that could improve on-device transcription in any language (global scope; Italian is the reference bench), with community-catalog importability as a first-class axis. Scopes: `full`, `asr`, `llm`, `frameworks`, `parakeet`, `whisper`, `qwen`, `languages:a,b,c` (per-language sweep). Reports saved to `docs/scout-reports/`.

## Backlog label taxonomy

Task labels use a closed slash-namespaced vocabulary (migrated 2026-08-23 by `scripts/migrate-labels.py`); do not invent new labels:
- `kind/` (exactly ONE per task): feature, enhancement, bug, refactor, test, performance, chore, research, docs, breaking
- `area/` (one or two): ui, transcription, downloads, release, i18n, platform, settings, notifications, build, reliability, data, receiver, ci
- `model/` (optional, only for model-specific tasks): parakeet, whisper, gemma, qwen, nemotron, gigaam, sherpa, external
Never encode priority, milestone, or issue links in labels (dedicated fields exist for those).

## GitHub issue triage

External issue reports get answered on GitHub; anything we commit to goes into a tracking issue first, then a Backlog task. FAQ.md at the root mirrors the public answers; keep it in sync when these land. (Handled through #161, 2026-10-28: answers about import paths get verified against the SHIPPED tag's UI before posting, and correct any earlier comment that named a label that does not exist.)

## Release Checklist: New Models / Native Libraries / Architectures

Whenever integrating a new model, native library, JNI bridge, or supporting a new CPU architecture, **always** verify ProGuard/R8 rules before shipping a release build:

0. **Pin the catalog files.** Every file in `models_catalog.json` carries a sha256 (34/34 pinned, TASK-661); compute it LOCALLY from the downloaded artifact, never trust a pasted hash. An unpinned file falls back to structural-only checks, and mid-file rot then reaches the native loader: the 1.13.1 Play-crash class (typed verdict + dir heal + re-download handle it once pinned; TASK-660).
1. **Check `app/proguard-rules.pro`** (JNI reflection, `@Keep` annotations, dynamically-loaded classes R8 could strip)
2. **Add keep rules** for any new native-facing classes:
   ```proguard
   -keep class com.antivocale.app.<new_package>.** { *; }
   ```
3. **Build a release APK** (`./gradlew assemblePlayStoreRelease` or `assembleFdroidRelease`) and test on a real device — debug builds don't apply R8, so JNI crashes only surface in release.
4. **Key symptom**: model or native component works in debug but crashes immediately in release → almost always an R8 stripping issue.

**Context**: The distil-large-v3 Whisper model crashed on the v1.1.1 Play Store release because R8 stripped Kotlin metadata and transcription backend classes needed for JNI reflection. The fix was adding keep rules for `*Annotation*/InnerClasses/Signature`, `com.antivocale.app.transcription.**`, and `@androidx.annotation.Keep`.

### Pre-Release R8 Audit Procedure

Before every release, run this audit to catch R8 stripping issues:

1. **Find all JNI/native dependencies** — scan `app/build.gradle.kts` for native library dependencies (AARs with `.so` files, JNI bridges)
2. **Cross-reference with proguard-rules.pro** — every native library package MUST have a `-keep class` entry
3. **Check for stale rules** (if a library was replaced or removed, the llama-bro row was dropped when its backend was, TASK-639): update or delete the keep rule to match
4. **Verify dynamically-registered classes** — classes registered via Hilt multibinding, map lookups, or string-based instantiation need keep rules. The existing `com.antivocale.app.transcription.**` rule covers backend classes
5. **Audit command**: `grep -E 'import (com\.|de\.|org\.)' app/src/main/java/ -rh | sed 's/.*import //' | sed 's/\..*//' | sort -u` — compare output against keep rule packages

**Known native libraries and their keep rule packages**:
| Library | Keep Package | Notes |
|---------|-------------|-------|
| sherpa-onnx | `com.k2fsa.sherpa.onnx.**` | ONNX inference via JNI |
| LiteRT-LM | `com.google.ai.edge.litertlm.**` | Gemma inference via JNI |
| whistle (Cactus Needle) | own `whistle_jni` via CMake (TASK-853) | prebuilt `libneedle.a` fetched by `scripts/fetch-whistle-engine.sh` (arm ABIs only; x86_64 + the fdroid flavor under `-PwhistleEngineDisabled` build the stub form). Kotlin side is `WhistleNative` in `transcription/` (covered by the existing `com.antivocale.app.transcription.**` keep rule); the JNI symbol contract is pinned by `WhistleJniSymbolSetTest`, not proguard |

<CRITICAL_INSTRUCTION>

## BACKLOG WORKFLOW INSTRUCTIONS

This project uses Backlog.md MCP for all task and project management activities.

**CRITICAL RESOURCE**: Read `backlog://workflow/overview` to understand when and how to use Backlog for this project.

- **First time working here?** Read the overview resource IMMEDIATELY to learn the workflow
- **Already familiar?** You should have the overview cached ("## Backlog.md Overview (MCP)")
- **When to read it**: BEFORE creating tasks, or when you're unsure whether to track work

The overview resource contains:
- Decision framework for when to create tasks
- Search-first workflow to avoid duplicates
- Links to detailed guides for task creation, execution, and completion
- MCP tools reference

You MUST read the overview resource to understand the complete workflow. The information is NOT summarized here.

</CRITICAL_INSTRUCTION>
