# Testing SPI (debug builds)

The test SPI is a broadcast receiver that lets an agent, a script, or CI read and write the app's testable state directly: preferences, the active model, and the imported external-model records. It replaces the 30 to 40 adb UI-driving calls a device-test session otherwise burns on opening the app, navigating to Settings, dumping the UI tree, and tapping toggles (TASK-409). It is not a product feature and never ships to users.

## Security model

Three gates keep this out of the release attack surface:

1. **Debug-only registration.** The receiver is declared exclusively in the build-type overlay `app/src/debug/AndroidManifest.xml`. AGP merges that overlay only into the debug variants of both flavors (`playStoreDebug`, `fdroidDebug`); release merges read `main` plus the flavor source set, so `assemblePlayStoreRelease` and `assembleFdroidRelease` contain neither the receiver nor the `TEST_SPI` intent filter.
2. **Runtime guard.** `TestSpiReceiver` returns immediately unless `BuildConfig.DEBUG`, so even a hypothetical manual registration in a release build does nothing.
3. **No permission.** The broadcast is exported with no permission requirement. On a device running a debug build, any app could read or flip the app's preferences through it. That is acceptable only because debug builds are never distributed; it is exactly the trade you accept when you install a debug APK.

The op engine (`TestSpiOps`, in `app/src/main/java/com/antivocale/app/testing/`) is referenced only by the debug receiver, so R8 strips it from both minified release flavors; only debug builds carry its code.

This SPI is deliberately separate from the production exported receivers (`PROCESS_REQUEST`, `PRELOAD_MODEL`), whose security posture is reviewed in [`docs/research/2026-09-03_tasker-receiver-security-analysis.md`](research/2026-09-03_tasker-receiver-security-analysis.md). That memo also flags the anti-pattern this design avoids: `BenchmarkActivity` is described as "debug-only" but registered in the main manifest, so it ships in release builds with preference-clobbering extras. A debug-only component belongs in the debug source set, not in a comment.

## Action and extras

```text
Action: com.antivocale.app.TEST_SPI   (string extras, one op per broadcast)
Component (-n target): com.antivocale.app.debug/com.antivocale.app.receiver.TestSpiReceiver   (the manifest receiver; the testing.TestSpiReceiver class is the op engine and is NOT a broadcast target; broadcasts aimed at it enqueue silently and never dispatch, TASK-888)
  op     nav | get | set | records | record_delete | identity_cache | import | import_state | import_cancel | import_retry | notify_memory_error | clipboard | notifications | ram_tier | models_state | unload | voice_note_state | model_download | clear_orphaned | bundle_export | bundle_import | model_present | backup_export | backup_import | search | log | log_read | log_delete | voice_note_watermark_reset | voice_note_simulate | notify_text | notify_row | bubble_spike | decode_probe | decode_probe2 | decode_probe2_state | session_state | session_resume | session_pause | session_cancel | transcribe_file | retranscribe | ask_probe | auto_copy_state | retired_model_state | retired_model_choose | embed_file | word_tap | playback_toggle | playback_state | playback_stop | benchmark | benchmark_state | benchmark_cancel | text_links | toast_read | help   (missing or unknown op answers with help; nav, voice_note_grant_open, notify_action, share_open and sheet_open are receiver-side, TASK-486/TASK-826/TASK-912)
  key    one of the set keys below    (op=set)
  value  the new value                (op=set)
  entry  op-dependent second argument (each op's row below is authoritative: catalog id for the set/model/bundle ops, offsets for decode_probe, token index for word_tap, source package for notify_text, reference-time epoch millis for text_links)
```

`notify_memory_error` (TASK-625 trial tool, no extras) posts the production
memory-failure error notification through the same ResultNotificationFactory
builder both error surfaces use, so the Open-setting action can be exercised
on device without engineering a real out-of-memory failure.

`clipboard` (no extras) answers with the primary clip's label and text, so a
device trial verifies a copy exactly instead of pasting into a field as a
proxy. Android 10+ lets only the focused app read the clipboard: the app must
be foreground when the broadcast lands; after a notification-action copy,
`am start` the app first and then read. A read without focus is denied
silently and looks like `text: null` with a `note` naming the two possible
causes; treat that as not verified, not as a failed copy. Long clips are
capped at 64K chars (`textTruncated: true`).

| Op | Extras | Response |
|---|---|---|
| `get` | none | JSON object: `vadEnabled`, `freezeProtectionEnabled` (GH #67 scoped: the opt-in keepalive toggle), `progressiveEnabled`, `punctuationMode`, `punctuationPrompt`, `keepAliveTimeoutMinutes`, `subtitleChoiceTimeoutMinutes`, `threadCount`, `inferenceProvider`, `transcriptionLanguage`, `transcriptionBackend`, `activeModelPath` (saved path of the current backend: the record's `dir` for `external:` ids, the generic preference for `llm`, the keyed sherpa preference for catalog ids), `paths` mapping every catalog id plus `llm` to its saved path (or `null`), plus the remaining user preferences: `summarizeEnabled`, `keywordBiasing` (TASK-858: the whistle terms), `summaryPrompt`, `autoCopyEnabled`, `memoryProtection`, `compactResultActions`, `voiceNoteIdentityEnabled` (TASK-735 identity listener gate), `voiceNoteDetectionEnabled` (TASK-271 detection gate), `voiceNoteIncomingOnly` plus `voiceNoteBusinessIncomingOnly` (TASK-1187: the received-only gate, one per WhatsApp client, default off), `voiceNoteTreeUri` (TASK-271: the SAF tree grant URI on the WhatsApp Voice Notes folder, or `null`), `voiceNoteWatermark` (TASK-778: the persisted catch-up watermark as "zero-padded-folder/YYYYMMDD/zero-padded-counter", or `null`; read-only over the SPI, the detector owns writes) plus `voiceNoteBusinessWatermark` (TASK-891: the Business client's own watermark, per source), `advancedSharingEnabled`, `advancedShareFormats`, `showRetranscribeButton`, `groupLogsByConversation`, `showTechnicalDetails`, `vadAdvisoryDismissed`, `swipeActionMode`, `themePreference`, `themeMode`, `defaultPrompt`, `outputFolderUri` (or `null`), `transcriptExportFormat`, `markdownExportContent` (GH #211: what a Markdown auto-save carries), `autoSaveSourceNames` (GH #223 / TASK-1195: the source-audio-named auto-save gate), `externalCatalogUrl`, `measuredModelMemory` (TASK-575: read-only key=runs join of the measured load footprints), `demotedBackends` (TASK-675: read-only JSON array of backend ids demoted for silent decodes; a manual re-selection clears an entry), `textScalePreference`, `refinementEnabled`, `speakerLabelsEnabled`, `speakerSensitivity` (TASK-1095: the diarization step, a `SpeakerSensitivity` name), `modelFilterLanguage` (TASK-685: the Models-filter favorite, or `null` when untouched), `scheduledFoldersJson` (TASK-741: the folder-watch records + snapshots, raw JSON or `null`; the device trial seeds folders without UI driving) |
| `set` | `key`, `value`, plus `entry` for `sherpa_path` | confirmation JSON echoing `key`/`value` (`entry` too when used), or an error object with `error` and the full `supportedKeys` list. Keys include `scheduled_folders` (TASK-741: replaces the whole folder-watch JSON for scripted seeding; the tree grant still needs one real picker pass) |
| `nav` | `dest` | JSON ack echoing the destination, or an error naming the valid tokens. Starts the app and routes to the destination: `tab:history`, `tab:models`, `tab:settings`, `settings:<section>` (transcription, appearance, advanced, feedback: expands and scrolls), `settings:<subpage>` (icon_picker, prompt, per_app, export, speaker, performance, automation, voice_notes), `models:import` (opens the community-catalog import dialog), `models:gemma` (TASK-365: the Gemma sub-page is gone; the token leaves the curated view if needed and SCROLLS the main Models list to the folded entry), `models:<entry id>` (TASK-1159 slice B: a bundled-catalog entry id, validated against BuiltInBackendIds.ALL so a typo answers this error envelope without starting the app; the receiver ALSO refuses a build-hidden entry, the stub whistle or the runner-less cohere, BEFORE the start, because its card never composes and the reveal would arm forever; the token opens the Models tab, leaves the curated view like models:gemma, and scrolls to the entry's card: the card has no collapsed state, so the reveal IS the expansion the AC names, and the `model_card_<entryId>_<variantName>` tags prove it in the dump; two script-side gates can still leave the reveal pending (the ack stays success either way): a language filter that hides the entry (clear it first, `op=set key=model_filter_language value=` is the explicit clear) and the device-fit chip (`fitFilterOn=true` from `models_state` drops out-of-budget entries, and the chip has NO scripted clear: only the "Tutti i modelli" tap or a fresh process restores it); TASK-1308: the armed reveal keys on the REQUEST identity, so once a gate clears a repeat nav to the same entry re-fires instead of leaving a stuck flag; `external:` ids are deliberately unknown here, their cards live in the collapsed Advanced section), `settings:<row>` (memory_protection: routes to the performance page with the focus flash), `history:<task id>` (TASK-1159: routes through the SAME highlight channel the result notification's body tap rides; the History tab opens, the row scrolls into view and expands, and a repeated nav re-fires because the consumer clears the highlight after use; a task id with no row IN THE LIST'S RECENT WINDOW (the newest 500 rows the list renders) answers the error envelope WITHOUT starting the app, because the highlight path is silent on a row it cannot render; op=search replies carry ROW ids, so resolve the task id through op=log_read's taskId field). TASK-815: `op=nav` accepts an optional `scroll` extra (`top` | `bottom` | signed viewport count like +2 / -1) when the dest owns a scroll target: settings:automation, settings:performance, settings:speaker, settings:prompt, settings:icon_picker, settings:export, and settings:voice_notes (models:gemma's scroll target died with the Gemma sub-page; the token reveals the entry with no scroll extra, TASK-365). Anything else answers the error contract naming the scrollable set. One broadcast replaces the swipe-and-dump slog through Settings (TASK-486). TASK-1308 honesty contract: an ok ack proves the request was FORWARDED, not that the activity started; with the debug app in the background Android blocks the activity start (ActivityTaskManager logs BAL_BLOCK) and nothing appears on screen, so the precondition is the app in the foreground first (`am start -n com.antivocale.app.debug/com.antivocale.app.MainActivity`), the same contract `share_open`'s `launched=true` carries. |
| `import` | `url`, `family` (optional), `model_type` (optional), `entry` (optional), `licence` (optional), `streaming` (optional) | JSON with the imported `record` (same shape as `records` elements, plus the derived `backendId`); runs the same url-classifying import the dialog uses (catalog-entry JSON, schema-1 CDN manifest, or HuggingFace repo url). Added for the TASK-550 device pass so imports need no UI driving. `family` (TASK-618) optionally overrides the import family by ModelFamily name (URL imports are detect-then-tell: the chooser belongs to the dialog UI, the headless equivalent is this extra); unknown names are rejected without importing. `model_type` carries the CTC subtype the dialog's selector owns (`nemo_ctc`/`zipformer_ctc`/`omnilingual_ctc`/`paraformer`; family=CTC cannot succeed without it). The schema-1 index-metadata extras (TASK-912 parity with the dialog's catalog pick): `entry` the display name, `licence` the licence string, and `streaming` a strict `true`/`false` (anything else is an error, not a silent false). A streaming manifest URL (the Fritter-streaming pattern) NEEDS `streaming true` here exactly as its catalog entry authors it; without the extra the import rejects with the catalog-entry instruction. `family`/`model_type` overrides still apply to repo URLs only (entry JSON carries its own). TASK-984 (2026-11-11): receiver-side the op is FIRE-AND-ACK. All validation errors (missing url, unknown family, incoherent model_type, streaming typos, entry-JSON override misuse) answer synchronously in the ack; the download itself dispatches on the application scope and NEVER runs inside the broadcast (a 1.39GB import held the receiver ~300s twice and the system am_killed the process for a slow receiver). The ack is `{"op":"import","dispatched":true,"url":...}`. TWO LANES (TASK-989): when the Models surface is wired and no optional extras are passed the ack adds `surface=viewmodel` and the import rides the ViewModel path (the state renders in the Models tab; observation is op=import_state plus op=records, NO logcat outcome line on that lane); otherwise the headless lane keeps the original contract, the outcome landing on the TestSpi logcat channel as `{"op":"import","result":"imported","backendId":...}` or `{"op":"import","result":"failed","error":...}`, and `op=records` shows the record once landed. One import at a time: a second dispatch while one runs answers `already in flight` (op=import_state reports the wired one). Under the JVM unit fakes the op stays synchronous (they await the record directly) |
| `import_state` | none | JSON `{"op":"import_state","state":"importing file=1/3 name=encoder... bytes=123/456"}` (TASK-989): the external-import affordances' live state as one line; idle / importing (per-file progress) / error / cancelled, with whether retry is armed. Answers the not-wired envelope while the Models tab has never composed in this process (the state lives in a ViewModel). Pair with `import_cancel`/`import_retry`: the scripted twin of watching the import section. |
| `import_cancel` | none | JSON `{"op":"import_cancel","cancelled":true}` (TASK-989): the Cancel button's own call (aborts the in-flight import job; the state lands in cancelled with the retry closure); when the wired surface had nothing in flight it still stops a headless import the SPI itself started, and `cancelled:false` plus a `note` reports when neither lane had anything running. No-UI requirement: no tap, no scroll. |
| `import_retry` | none | JSON `{"op":"import_retry","retry_dispatched":true}` (TASK-989): fires the Error/Cancelled state's retry closure (the Retry button's own call); `retry_dispatched:false` when the current state carries no closure (e.g. a folder-import failure). |
| `records` | none | JSON array of the imported external models; each element is the record's persisted JSON plus the derived `backendId`. All records are listed, including dangling ones whose directory no longer exists, because dangling state is precisely what a debugging session needs to see |
| `record_delete` | `value` (record id; the `external:` prefix is tolerated) | JSON `{"op":"record_delete","id":<id>,"deleted":<bool>,"resetActiveBackend":<bool>,"clearedRefinementPin":<bool>}` (TASK-974): the Models-tab delete without UI, so a scripted trial cleans up its own imports in ONE call: record, files, and the selection resets when the deleted model was the active backend or the refinement pin (the shared `ExternalModelDeleter` semantics; a selection never dangles at a deleted record). `deleted:false` for an unknown id, idempotent, no side effects; share aliases converge at the next startup sync |
| `notify_memory_error` | none | JSON `{"op":"notify_memory_error","posted":<notificationId>}`; posts the production memory-failure notification (TASK-625 trial tool, see the paragraph above) |
| `clipboard` | none | JSON `{"op":"clipboard","label":<string or null>,"text":<string or null>}` reading the primary clip (see the paragraph above) |
| `notifications` | none | JSON `{"op":"notifications","count":N,"items":[{id,channel,actions,title,text,subText,bigText}]}` listing THIS app's active notifications (read content here, reserve the shade for visual checks) |
| `ram_tier` | `value` (`constrained`/`entry`, `standard`/`mid`, `high`, `off`) | JSON `{"op":"ram_tier","forced":"CONSTRAINED","effective":"CONSTRAINED","note":"process-only; re-enter the Models tab to recompose"}` (TASK-1021): forces the device RAM tier for the Models tab's device-fit filter and the tier line, so tier-dependent UI is triable on any device. PROCESS-ONLY (a restart clears it); after setting, re-enter the tab to recompose. |
| `models_state` | (none) | JSON `{"op":"models_state","tier":"CONSTRAINED","budgetMb":750,"fitChips":true,"fitFilterOn":false,"recoveryBanner":false,"recoveryCount":0}` (TASK-1159): the Models tab's surface readback, READ-ONLY (no preference writes; `ram_tier` is the band axis's write side). Every field reads the source the tab consumes: `tier` is the same `DeviceCompatibility.ramTier` derivation the chips gate on (honors `ram_tier`'s process-only override; null under the unit fakes), `fitChips` answers whether THIS band renders the device-fit chips at all (`budgetMb` null on HIGH means no chips), `fitFilterOn` is the chip selection from the same process-singleton holder the tab's ViewModel exposes (false = "Tutti i modelli"; null under the unit fakes), and `recoveryBanner`/`recoveryCount` are the wiped-imports banner's own predicate (the recoverable-names derivation ModelViewModel runs; the `model_recovery_banner` tag proves the card in the dump). The transient axes (the collapsible header, curated mode) are composable-local and stay out of the readback: nav leaves the curated view, but the header axis is UNREAD and UNSETTABLE over the SPI (a collapse persists, `rememberSaveable`, and only the header's own tap or a fresh process restores the expanded default), so `fitChips` answers the band axis while the chips row itself may be behind a collapsed header. |
| `unload` | none | JSON `{"op":"unload","unloaded":true}`; runs the production `TranscriptionBackendManager.unloadAll` (the exact call the UI Unload buttons make), so a mid-generation unload can be fired on device without a UI tap (TASK-791 drain-release proof). Logical unload: as the manager's own KDoc states, native memory frees only when an in-flight call drains, so do not read resident memory right after |
| `model_download` | `entry` (catalog id), `value` (variant name) | JSON `{"op":"model_download","dispatched":"<entry>/<variant>",...}` (TASK-365): dispatches a catalog model download through the same ExtractionService intent the UI confirm dialog builds; progress rides the service notification and the Models-tab state. Error arms: no app context, blank params, unknown entry/variant, and (TASK-1222) a deprecated variant, which answers `variant '<name>' is deprecated; downloads are closed` before any dispatch. |
| `clear_orphaned` | `entry` (catalog id), `value` (variant name) | JSON `{"op":"clear_orphaned","deleted":<bool>,"variant":"<entry>/<variant>"}` (TASK-870's lesson): deletes a variant's model directory directly; the same filesystem effect as the UI's Orphaned/Clear affordance (the Models tab re-derives its state on the next sweep). deleted=true is the dir-gone postcondition (also true when the dir did not exist; false is near-unreachable). Error arms: no app context, blank params, unknown entry/variant. |
| `voice_note_state` | `value` (optional: `whatsapp` default, `whatsapp_business`, or `watched_folder` TASK-966) | JSON `{"op":"voice_note_state","source":"whatsapp","enabled":<bool>,"treeUri":<string or null>,"audioPermissionGranted":<bool or null>,"grantHeld":<bool or null>,"armed":<bool or null>,"willArm":<bool or null>}` (TASK-826): the detection coordinator's conjunction read mechanically. `grantHeld` is the LIVE persisted-grant probe (a saved URI whose grant died reads false, which is what disarms detection), `armed` is the coordinator's subscription state right now, `gateState` is the coordinator's desired-gate state (Inactive/PermissionMissing/GrantMissing/Active; armed=false with gateState=Active means a subscribe failed: a catchable divergence), and `willArm` is the FULL arm conjunction evaluated server-side, platform support included (on Android 10 `willArm` is correctly false even with everything else granted; `audioPermissionGranted` is the permission probe alone); a script asserts `armed == willArm` after a beat. Context-derived fields are `null` under the unit fakes; on device they are always booleans. `value=whatsapp_business` answers the same fields for the WhatsApp Business coordinator (its own preference pair, grant and armed flag) |
| `voice_note_grant_open` | `value` (optional: `whatsapp` default, `whatsapp_business`, or `watched_folder` TASK-966) | JSON `{"op":"voice_note_grant_open","launched":true,...}` (TASK-826): opens the SAME system folder picker the Settings grant card uses (initial URI included) and runs the shared acceptance policy (take, validate, release-old-slot, save) on the picked folder; the outcome lands on the `TestSpi` logcat channel as `{"op":"voice_note_grant_open","result":"saved <uri>"}` (or `canceled` / `take_failed` / `wrong_folder` / `error` for an acceptance or picker failure). The USE-THIS-FOLDER tap in DocumentsUI is the one manual gesture; the persisted grant survives reinstalls, so this is once per device. Receiver-side like `nav` |
| `search` | `value` (the query), `mode` (optional: `literal` default, or `similar`) | JSON `{"op":"search","mode":...,"query":...,"count":N,"rows":[{id,score?,preview}]}` (TASK-911): the History search without UI. `literal` is the DAO's SQL LIKE arm; `similar` scores the same recent window with TranscriptFuzzySearch (diacritics and gemination folded, consonant skeletons, Damerau-Levenshtein, verbatim substring floor) and ranks best-first, with the per-row `score`. At most 20 rows are rendered (`count` is the full match count); `preview` carries the first 80 chars of the result (the RAW stored text, before the UI's speaker-annotation rendering) so a device test verifies a hit without pulling the database |
| `log` | `value` (the result text), `entry` (optional: the row's absolute audio file path) | JSON `{"op":"log","id":"<uuid>"}` (TASK-911): plants a SUCCESS history row with that transcript text and no audio file, so a search or history trial can stage arbitrary text (a deliberately mis-heard word, a repetition loop, a paragraph gap). The row's `modelName` is `spi-planted` and its `taskId` is `spi-log-<now>` so scripted rows stay identifiable beside real ones. TASK-912: `entry` carries the row's audio file path, so a playback trial can plant a PLAYABLE row (stage the file where the app's uid reads it, e.g. `files/shared_audio/`; a path the uid cannot see keeps `playback_toggle` on its loud error arm) |
| `log_read` | `value` (the row id) | JSON with the row by id (TASK-912): every lean-projection column rendered (`result`, `rawTranscript`, `summary`, `prompt`, `filePath`, `processingContext`, `contentHash`, `senderName`, `failureContext`, timestamps, model and save fields); each string capped at 16K so the whole reply stays far under the binder limit. Only the heavy blobs (`segments`, `firstPassTranscript`) are absent by design. Replaces the run-as DB pull + Mac sqlite3 dependency for reading evidence; `search` previews stay capped at 80 chars |
| `log_delete` | `value` (a row id, or `planted`) | JSON `{"op":"log_delete","deleted":N}` (TASK-912): removes one row by id, or `value=planted` sweeps every SPI-planted trial row (the `modelName` marker the `log` op writes) so a scripted trial restores clean state without touching real transcripts |
| `backup_export` | `value` (the archive filename, one path segment) | JSON `{"op":"backup_export","path":"/data/user/0/.../files/spi-backup.zip","bytes":N,"settingsKeys":N,"rows":N,"outcome":"backup_export_done"}` (TASK-1173): the SETTINGS 'Backup and transfer' history-archive export (the SettingsBackupTransfer shared core both SettingsViewModel.exportBackup and this op ride since TASK-1174: portable settings + the codecs over the parts seam) writing to the app's OWN files dir instead of the SAF picker, which is the gesture that made this lane unscriptable. THIS IS THE SETTINGS ARCHIVE LANE, not the model-bundle transfer `bundle_export`/`bundle_import` cover (TASK-931). The archive lands at the reported absolute path: files dir is not adb-pullable directly, fetch it with `adb exec-out run-as com.antivocale.app.debug cat files/spi-backup.zip > local.zip`. An EXISTING filename is refused (the op never truncates a file it did not write; `run-as rm` it first) the archive is built at a sibling `.tmp` and renamed only on success, so the lane filename only ever exists as a complete archive (process death leaves at most a `.tmp`, which the next run clears). `settingsKeys` counts the keys PARSED from the archive (matching the flow's log line), not the subset the portable whitelist applies. `outcome` names the string resource the Settings flow reports (`backup_export_done`/`backup_export_failed`, with the failure reason verbatim beside it); `rows` counts the history lines written at the page seam. Runs synchronously inside the broadcast window like `bundle_export`: a marathon-class history can outrun the ~300s receiver window (the TASK-984 am_kill class), so mind very large devices. A non-segment filename answers the error envelope |
| `backup_import` | `value` (the archive filename, same files dir) | JSON `{"op":"backup_import","outcome":"backup_import_done","settingsKeys":N,"imported":N,"duplicatesDropped":N,"malformedDropped":N,"dropped":N}` (TASK-1173): the SETTINGS history-archive import through the SettingsBackupTransfer shared core (both SettingsViewModel.importBackup and this op ride it since TASK-1174), with the flow's semantics (settings pass first: an unreadable archive applies NOTHING and answers `outcome=backup_import_failed`; a history write failure after the settings applied answers its own `backup_import_history_failed` with the retry idempotent; duplicate taskIds and malformed lines drop and count, REPLACE on id keeps re-imports idempotent). Same lane distinction as `backup_export`. A missing file answers `no archive at <path>`; a blank or non-segment filename answers the error envelope |
| `voice_note_watermark_reset` | `value` (optional: `whatsapp` default, `whatsapp_business`, or `watched_folder` TASK-966) | JSON `{"op":"voice_note_watermark_reset","source":...}` (TASK-912): resets through the production reset path, so a scripted catch-up trial starts from a CLEAN watermark. An arbitrary setter is deliberately absent: the persisted format's counter-tree invariants are subtle and reset is the designed way back to a known state |
| `voice_note_simulate` | `value` (the note's ABSOLUTE path inside a counter subfolder of the granted tree, e.g. `/storage/emulated/0/.../WhatsApp Voice Notes/202439/PTT-20261027-WA9999.opus`; the grant's resolver keys on the parent folder name + file name), `entry` (optional source) | JSON `{"op":"voice_note_simulate","path":...,"source":...,"outcome":"ENQUEUED\|DEDUPED\|UNRESOLVABLE\|FAILED\|SKIPPED_INCOMING"}` (TASK-912): runs the auto-transcriber's enqueue with the LIVE tree URI, exactly what the coordinator does on a real arrival; the outcome tells a replayed note (DEDUPED) or a wrong-path note (UNRESOLVABLE, e.g. a file at the tree root under the WhatsApp layouts; the watched-folder source's notes ARE tree-root files) apart from a real dispatch. TASK-1187: the enqueue also carries the source's CURRENT stored received-only gate (set `voice_note_incoming_only` first), and SKIPPED_INCOMING is that gate's terminal skip (silent by design: no notification, no row). Errors: no tree grant (run `voice_note_grant_open` once), or the transcriber is debug-only |
| `decode_probe` | `value` (the audio file path), `entry` (the offset in 16kHz output samples) | JSON `{"op":"decode_probe","file":...,"offsetSamples":N,"fullSamples":M,"offsetRunSamples":K,"offsetRunSha":"...","slicedFullSha":"...","match":true|false}` (TASK-1037 phase 1): decodes the file twice (full, then from the offset) and reports whether the offset run is byte-identical to the full decode sliced at the offset (both SHA-256s). An offset past the decoded length answers ConversionFailed (the designed EOS arm). Keep the file short: runs synchronously inside the broadcast; long-file stints belong to phase 3 async ops |
| `session_state` | (none) | JSON `{"op":"session_state","sessions":[...],"count":N}` (TASK-1037 phase 3): the transcription-session table (the live set by construction) with each row's frozen identity, progress counters, the contiguous-prefix offset and chunk count. `count:0` mid-run is correct for any run shorter than `AudioDurationPolicy.SESSION_MIN_SECONDS` (30 minutes): a session row engages only for runs that long from an eligible origin, so ordinary short `transcribe_file` probes never appear here. The device-proof read: an am-kill mid-run leaves an ACTIVE row whose prefixEnd matches the last checkpoint; a cold start leaves it PAUSED_SYSTEM |
| `decode_probe2` / `decode_probe2_state` | `value` (file path), `entry` (offset samples) / none | The ASYNC long-file decode probe (TASK-1037 device investigation): dispatches the same offset decode as decode_probe on the async scope (the sync op's broadcast window cannot hold a multi-hour decode; the import lane's am_kill lesson) and answers `{"op":"decode_probe2","dispatched":true,...}` immediately. Poll `decode_probe2_state`: while running `{"running":true,...}`; on completion `{"running":false,"deliveredSamples":N,"expectedSamples":M,"earlyEos":bool[,"error":...]}` (earlyEos = delivered more than 60 s short of the header total: the 3h-truncation instrument). One probe at a time; results also on the TestSpi logcat channel. Fixture: the 3h05 Opus is staged at files/session3h.opus on the RMX3853 |
| `session_resume` | `value` (the session taskId) | JSON `{"op":"session_resume","taskId":...,"outcome":...}` (TASK-1037 phase 3): dispatches a resume through the production enqueue path (the paused notification's Resume shape). The outcome says whether the service start succeeded; the drain's fingerprint/model validation lands on the log row and session_state |
| `session_pause` | `value` (the session taskId) | JSON `{"op":"session_pause","taskId":...,"dispatched":true}` (TASK-1037 phase 4): dispatches the SAME control-service delivery the History row and the notification's Pause button use (`ACTION_PAUSE_TASK`), so a device proof exercises the production path; the orchestrator gate makes a stale or unknown id a logged no-op. `dispatched:false` with an `error` means the start was restricted (nothing pausable is running). The pipeline honors the pause at the NEXT chunk boundary (a native decode cannot be interrupted mid-chunk); verify via session_state (state PAUSED_USER) and the log row (status PAUSED) |
| `session_cancel` | `value` (the session taskId) | JSON `{"op":"session_cancel","taskId":...,"dispatched":true}` (TASK-1060.5): dispatches the History row's per-task cancel (`ACTION_CANCEL_TASK`) through the same control-service delivery as `session_pause`, so a device proof can time how fast a running transcription or post-pass stops. `dispatched:false` with an `error` means the start was restricted. The outcome depends on the task: an in-flight or queued task ends with the log row CANCELLED; a parked (PAUSED) session is closed as partial (row ERROR, isPartial, text kept). An unknown or finished id changes no run (it leaves only an unconsumed dispatch-window marker, harmless because ids are unique per request). Verify via the log row and session_state |
| `auto_copy_state` | `entry` selects the lane: absent = global, a package name = per-app | TASK-1220: JSON ack with the resulting state. Global lane (`entry` absent): `value` absent reads (`explicit` is null = key never written, the never-touched state the GLOBAL-WINS policy keys on), `true`/`false` writes, `clear` removes the key so the never-touched state re-resolves (the restore story; writing `false` would leave the explicit-OFF state, which the three-state semantic distinguishes). Per-app lane (`entry` = package): `value` absent reads, `true`/`false` writes. Both lanes ack with the resulting state |
| `retired_model_state` | (none) | JSON `{"op":"retired_model_state","found":[{name,displayName,directory,sizeBytes}],"decision":<string or null>,"posted":<bool or null>}` (TASK-1223): the retired-model notice's read. `found` lists the on-disk retired artifacts exactly as the startup scan sees them (the frozen RetiredModelDirs sets: directories and flat-layout files under files/models); `decision` is the recorded keep-or-free choice, null = never decided (the state the one-time notice keys on); `posted` reads the live shade for the notice's fixed id 2508, null when the shade cannot be reached. The emulator leg's read instrument |
| `retired_model_choose` | `value` = `keep`, `free`, or `reset` | JSON `{"op":"retired_model_choose","value":...,"decision":...[,"freedBytes":N]}` (TASK-1223): the notice's choice arms without the taps. `keep` records the decision permanently and cancels the notice; `free` re-scans first, refuses when nothing retired is present (a decision must not be recorded for a delete that did not happen), then drives the SAME delete the confirm dialog drives (frees exactly the frozen named artifacts and resets a modelPath that pointed inside a deleted one); the ack's verdict keys on the post-pass disk re-check, the discipline the decision recording itself uses (existence on disk, never the delete return values, TASK-1284): a clean disk answers success acking `freedBytes` with the decision recorded, 0 bytes included (an empty artifact deletes successfully, TASK-1281), while a survivor answers the error envelope whatever the pass freed (the ack counts the bytes that actually left the disk, a partially emptied survivor's failed pass included, measured before vs after, TASK-1277; a pass that freed nothing carries no freedBytes field) and records no decision, so an undecided survivor keeps its notice and retry surface; `reset` REMOVES the decision key so the never-decided state re-resolves (the auto_copy_state clear precedent, the scripted restore story). Invalid values answer the error envelope |
| `embed_file` | `value` (the absolute path of a 16 kHz mono 16-bit PCM wav) | JSON `{"op":"embed_file","samples":N,"dim":192,"vector":[...]}` (2026-12-01 runtime-divergence instrument): reads the WAV samples exactly (no MediaCodec), runs the app's titanet extractor, returns the raw embedding so the desktop twin can compute the same vector through the Python wheel and read the cosine. Numbers only, no transcription, no write |
| `transcribe_file` | `value` (the absolute path of a staged, app-readable file), `entry` (optional speaker-count hint: a number, e.g. `2`; absent/unparseable = auto), `mode` (TASK-1220: optional source package, so the per-app auto-copy arm of the gate is exercised; absent = no source app) | JSON `{"op":"transcribe_file","taskId":"spi-tr-...","outcome":"Started\|FallbackNotificationPosted\|Failed"}`: the scripted enqueue instrument. Dispatches a real transcription request through the production enqueue path with the share origin (the session-eligible shape, TASK-1037), so a device proof starts a run with no activity and no unlock (TASK-1037). The enqueue is NOT BAL-exempt: on ColorOS a receiver-context dispatch (any `am broadcast`, regardless of screen or lock state, TASK-1063 scope update 2026-12-02) can hit the background foreground-service-start restriction and answer `FallbackNotificationPosted` (see the field note at the bottom). The working recipes: `adb shell cmd deviceidle tempwhitelist -d 120000 com.antivocale.app.debug` immediately before the broadcast (verified on the RMX3853, Android 16), or dispatch through the activity path instead (`nav` first, then `share_open` on the staged file). Stage the file inside the app's own storage first (adb push to /data/local/tmp plus a run-as cp into files/); the session fingerprints the given path as-is, with no share-staging copy. The outcome names the enqueue Outcome; track the run with `session_state` and read the row with `log_read` |
| `retranscribe` | `value` (the row id), `entry` (the backend id to re-run with) | JSON `{"op":"retranscribe","rowId":...,"backendId":...,"taskId":"spi-re-...","outcome":"Started\|FallbackNotificationPosted\|Failed"}` (TASK-1159): the History row's retranscribe-with-another-model action, the RetranscribeDialog pick's own dispatch. Guards answer the error envelope BEFORE any effect: unknown row, a row that is not AUDIO or has no file (the button's own gate), a gone audio file (the loud arm where the UI toasts; the probe is the stricter `isFile`, transcribe_file's convention: a path that is not a regular file refuses up front where the pipeline would fail downstream), an unknown backend id, or a backend with no installed model (the dialog lists installed backends only; `op=get`'s `paths` names the saved ones, `external:` ids come from `op=records`). The dispatch is the UI's dispatchTranscription shape verbatim (fresh spi-re- task id, the row's prompt, file, sender and origin stamps, `SOURCE_RETRANSCRIBE`, the chosen backend override) through the ONE enqueue path; the fresh row lands in History beside the original. The active-backend re-run WITHOUT a chosen model is `notify_action value=rerun_suspended`'s arm. DELTA, named: the TASK-432 long-audio advisory is NOT evaluated (a confirm dialog the receiver cannot host; every non-UI origin enqueues without it and the pipeline's own duration valve stays the enforcement), so mind long audio when scripting; and no status gate exists because the production method has none (the context menu offers re-run on in-flight rows too). The outcome names the enqueue Outcome; the fresh row is addressed by the ack's `taskId` (`nav dest=history:<task id>` scrolls to and expands it, and the dump reads its content; the row-id-keyed ops like `log_read` cannot take a task id, the sheet_open id-vs-taskId trap in reverse, so the SPI does not hand back the fresh row's row id). A re-run under the summarize setting attaches the summary pass's `summary`/`summarySkipReason` on that row (the summary has no row action of its own, its production entry IS this enqueue) |
| `ask_probe` | `value` (the question) | JSON `{"op":"ask_probe","question":...,"sourceCount":N,"sources":[{id,preview}],"promptChars":M,"note":"retrieval and prompt only..."}` (TASK-1159): the Ask AI chip's retrieval and grounded prompt, the most advanced arm demonstrable in the JVM. The Gemma gate answers FIRST (`no Gemma model configured`, mirroring the chip's own gemmaAvailable gate; `set key=model_path` configures it), then the SAME term retrieval, reassembly, ranking and verbatim fallback the chip's tap runs (the shared `AskTranscriptsViewModel.retrieve`) and the SAME prompt build. Sources carry the row id plus an 80-char preview (the `search` op's cap precedent); the PROMPT BODY is not returned, only its length. The generation arm (Gemma load plus answer) is deliberately NOT run: it needs the loaded LLM and its answer surface is the chip's dialog, a device-visible surface; `sourceCount=0` is the ViewModel's own honest no-matches arm, not an error |
| `word_tap` | `value` (the row id), `entry` (a token index, or `mid`) | JSON `{op,taskId,tokenIndex,token,startMs,nowPlaying}` (TASK-1079): the History word-tap flow without the click. Derives the row's taps exactly as the History tab does (annotatedWithTaps + TranscriptWordTaps.of), resolves the Nth rendered token's audio start (prefix tokens included; `mid` = the middle token) and drives the SAME `seekTo` the tapped word drives, so an idle row STARTS at that word. `nowPlaying` is read ~1.5s after the seek: playing is true, durationMs is populated, and positionMs reads startMs plus the elapsed play time (about 1.4s at the fixed delay), never exactly startMs |
| `playback_state` | `value` (a taskId, optional) | JSON `{op,nowPlaying}`: the SPI playback controller's NowPlaying (taskId, playing, positionMs, durationMs), null when idle. The read side of a word_tap proof |
| `playback_stop` | (none) | JSON `{op,stopped}`: pauses and releases the SPI playback controller. It is NOT the History tab's own instance, so it never touches a user-started playback |
| `playback_toggle` | `value` (the row id) | JSON `{op,id,taskId,nowPlaying}` (TASK-912): the History play button's exact action. The button calls `playback.toggle(taskId, filePath, cues)` with the row's cues parsed off the parts seam; the op does the same on the SPI's own controller (built like the History tab's; `playback_stop` releases it). It TOGGLES like the button: the second call on the active row pauses, the third resumes. Where the button shows the audio-gone dialog, the op answers the error envelope (a script needs the loud arm). The reply waits ~1.5s like word_tap so durationMs populates |
| `benchmark` | `value` (the entry id: a catalog id or an `external:<id>` backend id), `entry` (variant name, optional; the entry's default variant when absent) | JSON `{"op":"benchmark","dispatched":true,"backendId":...,"target":...}` (TASK-912): the Model tab's benchmark button without the tap, dispatched through the SAME BenchmarkCoordinator the dialog's ViewModel relays, so the op measures exactly what the button measures (prefs + language policy + provider config assembly, the Cohere exec lane with its ENTRY-keyed result id, the shared 10s sample; the 1176 honesty rules). ASYNC like op=import (a slow model outruns the broadcast window): poll `benchmark_state`. An undownloaded variant is the LOUD error (the button is a silent no-op there). Refusal class (TASK-1273): some accepted ids dispatch and then land in `benchmark_state` as the localized `benchmark_unsupported_engine` error instead of a measurement: the bare `llm` id and `whistle` (the harness has no config builder for them, mirroring the Models-tab button that stays hidden for those entries; the Cohere entry id is NOT in this class, it rides the exec lane). One process-wide run at a time: a dispatch while one runs cancels it first, destroying the omni_runner subprocess on the exec lane. Debug-build note: the run's state also renders in an open benchmark dialog (one engine, one state) |
| `benchmark_state` | (none) | JSON `{"op":"benchmark_state","state":"idle\|running\|complete\|error",...}` (TASK-912): the coordinator's live run state plus the target name. `running` carries `progress`; `complete` carries the persisted `result` (BenchmarkResult JSON: inferenceTimeMs, audioDurationSeconds, peakMemoryMb, secondsPerMinute is derivable, rating, provider); `error` carries the localized message |
| `benchmark_cancel` | (none) | JSON `{"op":"benchmark_cancel","cancelled":<bool>}` (TASK-912): the dialog Cancel button's own call. Cancels the in-flight run whatever started it (button or op) and destroys the omni_runner subprocess on the exec lane; `cancelled:false` when nothing was in flight |
| `notify_text` | `value` (the text), `entry` (optional sourcePackage) | JSON `{"op":"notify_text","id":N}` (TASK-912): posts a result notification for arbitrary text through the production factory (build + postIfPermitted + the reserved-band id allocator), so notification-layout trials run without a transcript |
| `notify_row` | `value` (the row id) | JSON `{"op":"notify_row","id":N,"taskId":...}` (TASK-912): re-posts the RESULT notification for a REAL History row through the same production factory path notify_text rides, with the row's own transcript. The body derives through the TASK-598 pair over the TASK-1122 parts seam (speaker-annotated full text, exactly what the History preview renders), and the row's status facts ride along (partial + failed chunks in the title, detected language, save outcome). The signature resolves through the same `effectiveSpec` the completed-run posting uses; run-context facts the row cannot carry (confidence, refinement) stay at their defaults, and the voice-note sender-title arm is not derived. The re-post lands under a FRESH reserved-band id (the 3000+ contract keeps it from displacing another surface's notification). TASK-1159: SUCCESS rows only; a queued, running, paused or failed row answers the error envelope instead, because a result notification for a run that never completed would lie about the run. Scripts visual checks of the result-notification layout for real data, including the Realme 3-action-button expanded cap |
| `bubble_spike` | `value` (optional text) | JSON `{"op":"bubble_spike","id":N,"desiredHeightDp":D}` (TASK-1124): publishes the long-lived conversation shortcut and posts a MessagingStyle notification with BubbleMetadata (expanded activity `BubbleSpikeActivity`, desired height 62% of the screen, autoExpand set), the exact API shape the bubble mode will use; the device verdict on whether ColorOS renders it lands in the task |
| `text_links` | `value` (the text), `entry` (optional reference time in epoch millis) | JSON `{"op":"text_links","classifier":"<class name>","locales":[..],"referenceTime":ISO-or-null,"referenceTimeApplied":bool,"maxTextLength":N,"linkCount":N,"links":[{"start":s,"end":e,"text":"..","entities":[{"type":"date","confidence":0.9},..]},..]}` (TASK-1125 AC1): runs the SYSTEM TextClassifier `generateLinks` on the text (blocking call, already on the receiver's worker lane) with the locale hint the device reports and the entity set pinned to date, datetime, address, phone, email, url, flight (`includeTypesFromTextClassifier(false)`, so every link is a requested type). `referenceTime` feeds relative-date resolution (API 30+; below it the field reports not applied; offset form, parseable by strict ISO parsers). API floor 29 (EntityConfig.Builder), answered as an explicit error below; the input is also capped at 8000 chars beside the classifier's own cap, bounding the reply under the binder limit. `classifier` is the client-side class name: the platform exposes no accessor for the implementing service package. The spike's quality measurement tool; no production surface reads it |
| `toast_read` | (none) | JSON `{"op":"toast_read","message":"...","messageTruncated":bool,"note":"..."}` (TASK-1159 slice E): the last user-visible TOAST's message, read back from the debug-build recording inside ToastCompat, the ONE toast owner (every production toast rides it; the five former raw `makeText` sites, the whole re-run feedback family, were migrated onto it in the same slice, so those toasts now also carry the gesture-bar positioning the helper exists for). The message is app-rendered text, a localized string or template, never transcription (no toast in the app can carry any), capped at 200 chars. The nothing-recorded state answers the ERROR envelope, not ok-with-null: a script verifying that feedback fired must see a missing toast loudly. The recording is process RAM, so read it in the same process that showed the toast (a restart clears it). SPI-reachable toast triggers to pair with: `notify_action value=rerun_suspended` with a gone file (the retranscribe_file_not_found toast) and `notify_action value=copy` (copied_to_clipboard). SNACKBARS are deliberately OUT: they render through three composable-local SnackbarHosts with no shared owner, and instrumenting each emission site is the scattered-readback class this slice rejected; the inventory and the shared-feedback-flow proposal live in the task |
| `notify_action` | `value` (the action name), plus the extras the action needs (`task_id`, `file_path`, `transcription_text`, ...) | JSON `{"op":"notify_action","fired":"<name>"}` (TASK-912): fires a NotificationActionReceiver action (copy, share, share_back, use_subtitles, transcribe_audio, dismiss_choice, rerun_suspended, page_prev, page_next) with the same broadcast a notification button delivers; every other broadcast extra rides verbatim. Receiver-side like `nav`. TASK-1159 slice D: `forget_wiped` and `recover_wiped` fire the wiped-imports notice's two quick actions. `forget_wiped` rides the ONE forget dispatch factory the notification's own Forget PendingIntent rides (forgetIntent; the arm cancels an in-flight repair first, then forgets the dangling records). `recover_wiped` rides the receiver's supported router arm into WipedImportRepairService (the path a staler Recover PendingIntent takes; a current notice's tap addresses the service directly, the same start). The forwarded intent is the notification's own shape: NO extras, because the notification tap carries none (the banner's in-app-origin Forget variant is an in-app button, not a notification action). Stage the state first (delete an imported model's files so the startup scan arms the notice; `models_state`'s `recoveryBanner`/`recoveryCount` read it back), and note a receiver-context FGS start can hit the API 31+ background restriction like transcribe_file's documented class: `fired=true` means the broadcast was delivered, the arms' own no-op-on-nothing-dangling discipline keeps a stale tap harmless |
| `share_open` | `value` (a file uri), `mode` (optional MIME, default `audio/ogg`) | JSON `{"op":"share_open","launched":true,"uri":...}` (TASK-912): starts ShareReceiverActivity on a staged file with the same ACTION_SEND intent shape another app's share sheet delivers. Receiver-side like `nav`; the launched=true ack means the startActivity CALL ran, and like every activity start from a receiver it needs the app foregrounded (or the platform's background-start allowance) for the activity to actually come up: fire `nav` first when in doubt. |
| `sheet_open` | `value` (the history row's task id) | JSON `{"op":"sheet_open","launched":true,"taskId":...}` (TASK-1207 trial loop): starts the reading sheet (TranscriptSheetActivity) with the same EXTRA_TASK_ID the result notification's content intent bakes, so a scripted trial opens the sheet without a notification-shade tap (the activity is not exported, so the shell cannot am-start it). Receiver-side like `nav`; the launched=true honesty contract is share_open's (fire `nav` first when in doubt). A task id with no row reproduces the production missing-row path: the sheet opens the main app and finishes. Keying trap: search and log reply with the ROW id (a UUID); the sheet addresses rows by TASK ID, so take `log_read`'s `taskId` field, not the reply's `id` (a row id here reproduces the missing-row path: main app opens, sheet finishes). |
| `help` | none | the op list, the set keys, the usage line, and the `PROCESS_REQUEST` pointer |

Set keys and value formats:

| Key | Writes | Value |
|---|---|---|
| `vad` | `saveVadEnabled` | `true` or `false` (strict; anything else is an error) |
| `freeze_protection` | `saveFreezeProtectionEnabled` | `true` or `false` (strict); the GH #67 scoped silent-keepalive toggle, DEFAULT `false` |
| `refinement_enabled` | `saveRefinementEnabled` | `true` or `false` (GH #43 two-pass toggle) |
| `word_tap_seek` | `saveWordTapSeek` | `true` or `false`; TASK-939 the word-tap seek read-along gate (default off) |
| `speaker_labels_enabled` | `saveSpeakerLabelsEnabled` | `true` or `false` (GH #83 speaker labeling toggle) |
| `speaker_sensitivity` | `saveSpeakerSensitivity` | `CONSERVATIVE` or `BALANCED` or `AGGRESSIVE` (TASK-1095 diarization sensitivity step; default `BALANCED`; a typo is an error, not a silent default) |
| `speaker_id_enabled` | `saveSpeakerIdEnabled` | `true` or `false` (TASK-670 named speaker labels; default off, the privacy gate) |
| `voice_note_identity_enabled` | `saveVoiceNoteIdentityEnabled` | `true` or `false` (TASK-735 voice-note identity listener gate; default off) |
| `voice_note_detection_enabled` | `saveVoiceNoteDetectionEnabled` | `true` or `false` (TASK-271 voice-note detection gate; default off; the runtime read-media permission is the second gate, so a trial also grants it on device) |
| `voice_note_business_detection_enabled` | `saveVoiceNoteBusinessDetectionEnabled` | `true` or `false` (the same gate for WhatsApp Business, independent of the WhatsApp one; default off) |
| `voice_note_incoming_only` | `saveVoiceNoteIncomingOnly` | `true` or `false` (TASK-1187 received-only gate for WhatsApp; default off; off = zero pipeline change) |
| `voice_note_business_incoming_only` | `saveVoiceNoteBusinessIncomingOnly` | `true` or `false` (the same gate for WhatsApp Business, independent of the WhatsApp one) |
| `refinement_model` | `saveRefinementModelBackendId` | a known backend id or blank (TASK-740; blank = inherit the active backend for the two-pass refine phase) |
| `punctuation` | `savePunctuationMode` | `off`, `auto`, `always`, `conservative` (TASK-666; the dropdown offers off/always/conservative, SPI also accepts the legacy auto; anything else is rejected) |
| `punctuation_prompt` | `savePunctuationPrompt` | free text, 500-char cap; blank = the localized built-in prompt |
| `keep_alive` | `saveKeepAliveTimeout` | positive integer (minutes); 0/negative rejected (would silently fall back to the default) |
| `keyword_biasing` | `saveKeywordBiasing` | free text, newline-separated whistle terms; blank clears (off); capped at PROMPT_CAP (TASK-858) |
| `biasing_score` | `saveBiasingScore` | a number, 1.5 (default) to 5.0; the hotwords biasing strength slider (TASK-994 knob) |
| `subtitle_timeout` | `saveSubtitleChoiceTimeoutMinutes` | positive integer (minutes); TASK-515: the subtitles-or-transcribe choice timeout |
| `progressive` | `saveProgressiveTranscription` | `true` or `false` (strict); gates the interim chunk notifications and the chunk nav (added after the 2026-09-04 session burned six UI taps on this toggle) |
| `early_preview` | `saveEarlyPreviewEnabled` | `true` or `false` (strict); TASK-186 early preview of the first pipeline chunk's head (default off) |
| `interrupted_run_notifications` | `saveInterruptedRunNotifications` | `true` or `false`; TASK-684 the generic-interrupted summary notification (default on; the suspended class always notifies) |
| `threads` | `saveThreadCount` | integer (for example `4`) |
| `whats_new_version` | `saveWhatsNewLastShownVersion` | non-negative integer (versionCode); `0` arms the What's-New popup for the running build (stored differs from running), the running versionCode disarms it (TASK-929 device trial) |
| `provider` | `saveInferenceProvider` | `auto`, `nnapi`, `cpu` (the settings dropdown's exact set; anything else is rejected because the app would silently run it as CPU) |
| `backend` | `saveTranscriptionBackend` | a catalog id (`sherpa-onnx`, `whisper`, `qwen3-asr`, `nemotron-streaming`, `gigaam`), `llm`, or `external:<record id>`; unknown ids are rejected without writing |
| `advanced_sharing` | `saveAdvancedSharingEnabled` | `true` or `false` (strict) |
| `advanced_share_formats` | `saveAdvancedShareFormats` | `true` or `false` (TASK-800: the advanced Share… format-picker button on result rows; default off) |
| `auto_copy` | `saveAutoCopyEnabled` | `true` or `false` (strict) |
| `signature_enabled` | `saveSignatureEnabled` | true/false |
| `signature_text` | `saveSignatureText` | free text (blank = localized default at assembly) |
| `signature_position` | `saveSignaturePosition` | `prepend` or `append` |
| `compact_result_actions` | `saveCompactResultActions` | `true` or `false` (strict) |
| `language_chip` | `saveLanguageChipEnabled` | `true` or `false` (strict); TASK-546: gates the detected-language chip on results |
| `memory_protection` | `saveMemoryProtection` | `true` or `false` (strict) |
| `external_automation` | `saveExternalAutomationEnabled` | `true` or `false` (strict); TASK-274: consent gate for the exported automation receivers (Tasker surface) |
| `open_transcribe` | `saveOpenTranscribeEnabled` | `true` or `false` (strict); TASK-785: Open Transcribe provider gate; the BridgeApplication collector flips the manifest component off any write |
| `remote_enabled` | `saveRemoteOmnivoiceEnabled` | `true` or `false` (strict); TASK-681: LAN-offload consent gate; disabling while it is the selected backend resets the backend to the default |
| `remote_endpoint` | `saveRemoteOmnivoiceEndpoint` | OmniVoice base URL, e.g. `http://192.168.1.10:3900`; TASK-681 |
| `remote_api_key` | `saveRemoteOmnivoiceApiKey` | the server's OMNIVOICE_API_KEY; TASK-681 |
| `remote_model` | `saveRemoteOmnivoiceModel` | pass-through model name the server resolves (default `whisper-1`); TASK-681 |
| `group_logs` | `saveGroupLogsByConversation` | `true` or `false` (strict) |
| `technical_details` | `saveShowTechnicalDetails` | `true` or `false` (strict); TASK-616: gates the technical processing-context line on transcript entries |
| `show_retranscribe` | `saveShowRetranscribeButton` | `true` or `false` (strict) |
| `theme` | `saveThemePreference` | `DEFAULT`, `WHATSAPP`, or `TELEGRAM` (ThemeType names) |
| `theme_mode` | `saveThemeMode` | `SYSTEM`, `DARK`, or `LIGHT` (ThemeMode names) |
| `text_scale` | `saveTextScale` | `SYSTEM`, `SMALL`, `LARGE`, or `XLARGE` (TextScale names) |
| `reading_mode` | `saveReadingMode` | `SHEET`, `BUBBLE`, or `NOTIFICATION` (ReadingMode names); TASK-1200/1201: what a tap on the result notification opens (the sheet over the source app, an Android Bubble, or the main app as before). The tap's two scripted equivalents (TASK-1159 slice D): `sheet_open` drives the SHEET arm's exact builder and `nav dest=history:<task id>` rides the app arm's highlight channel; the BUBBLE arm is the shade's own rendering, out of the SPI |
| `onboarding` | `saveOnboardingCompleted` | `true` or `false` (strict); TASK-491: `false` re-arms the welcome tour |
| `vad_advisory` | `saveVadAdvisoryDismissed` | `true` or `false` (strict); polarity is inverted: `true` = dismissed |
| `transcript_export_format` | `saveTranscriptExportFormat` | `TXT`, `TXT_TIMED`, `SRT`, `SRT_WORD`, `VTT`, or `MD` (GH #92; the settings dropdown's exact set, anything else rejected) |
| `markdown_content` | `saveMarkdownExportContent` | `TRANSCRIPT`, `SUMMARY`, or `BOTH` (GH #211; what a Markdown auto-save carries, read only when the format is `MD`) |
| `auto_save_source_names` | `saveAutoSaveSourceNames` | `true` or `false` (strict); GH #223 (TASK-1195): the source-audio-named auto-save gate (device trials flip it) |
| `language` | `saveTranscriptionLanguage` | BCP-47 tag, `system`, or `auto`; written as given, no validation (the Settings picker normally constrains this to the catalog's languages) |
| `model_filter_language` | `saveModelFilterLanguage` | ISO 639-1 code (the Models-tab filter dropdown's entries), or blank to record an explicit clear; TASK-685: the first-run seed target, and the untouched (`null`) state is reachable only by a fresh DataStore (the seed's own scene) |
| `model_path` | `saveModelPath` | path (llm backend's model file) |
| `sherpa_path` | `saveSherpaModelPath(entry, path)` | path, with `entry=<catalog id>` naming which backend's keyed preference is written |
| `summarize` | `saveSummarizeEnabled` | `true` or `false` (strict); the opt-in summary pass over long transcripts (added after the 2026-09-08 memory-measurement session found the SPI could not reach it) |
| `summary_prompt` | `saveSummaryPrompt` | free text, 500-char cap; blank = the built-in two-to-three-sentence prompt (reads back in the dump as `summaryPrompt`; meaningful for the Custom preset) |
| `summary_preset` | `saveSummaryPreset` | `summary` or `action_items` or `meeting_minutes` or `clean_text` or `custom` (SummaryPreset keys, validated: a typo errors); the key is the single source of truth; the stored prompt stays dormant under a non-custom preset (TASK-993) |
| `swipe_action` | `saveSwipeActionMode` | `REVEAL` or `IMMEDIATE_DELETE` (the Logs settings dropdown's exact set) |
| `default_prompt` | `saveDefaultPrompt` | free text, 500-char cap (like `punctuation_prompt`); the Tasker default prompt |
| `external_catalog_url` | `saveExternalCatalogUrl` | URL of the community-catalog JSON source | (TASK-649: a dropped/empty value CLEARS the key; the shell drops empty --es extras)
| `output_folder` | `saveOutputFolderUri` | SAF tree URI; a blank value clears the preference back to unset (`null`). Only URIs the app was granted through the SAF picker work: the SPI stores the string but cannot take the persistable URI grant, so a never-granted tree fails silently at the next auto-save. Set folders that came out of a real picker session |
| `scheduled_folders` | `saveScheduledFoldersJson` | TASK-741: the folder-watch records + snapshots as one raw JSON (blank clears). Seeding can stage the store, but the tree grant cannot be conferred by the SPI: a seeded uri without a persisted permission is scan-abandoned by design, so the trial still needs one real picker pass |

Paths are written as given and not validated against the filesystem. A test that writes a bogus path and then transcribes will fail at model load; set paths that came out of `op=get` or `op=records`, or a real download directory.

Deliberately NOT reachable through the SPI (kept out on purpose): `partialTranscription*` (transient crash-recovery state) and benchmark results (their own domain, reset from the UI); legacy one-shot markers (`externalMigrationDone`, `customTransducer*`); the TASK-640 crash marker (`pendingBackendLoad`: write-path only, armed around native loads); `externalModelsJson` (read via `op=records`, deleted per-record via `op=record_delete`, otherwise written by the import pipeline).

## Ready-to-paste: navigation

```bash
# straight to the launcher-icon picker (one broadcast, then one dump):
adb shell am broadcast --allow-background-activity-starts \
  -n com.antivocale.app.debug/com.antivocale.app.receiver.TestSpiReceiver \
  -a com.antivocale.app.TEST_SPI --es op nav --es dest settings:icon_picker
# straight to the community-catalog import dialog:
adb shell am broadcast --allow-background-activity-starts \
  -n com.antivocale.app.debug/com.antivocale.app.receiver.TestSpiReceiver \
  -a com.antivocale.app.TEST_SPI --es op nav --es dest models:import
# to a catalog entry's card, scrolled into view (TASK-1159):
adb shell am broadcast --allow-background-activity-starts \
  -n com.antivocale.app.debug/com.antivocale.app.receiver.TestSpiReceiver \
  -a com.antivocale.app.TEST_SPI --es op nav --es dest models:sherpa-onnx
# to the Appearance section (expands + scrolls):
adb shell am broadcast --allow-background-activity-starts \
  -n com.antivocale.app.debug/com.antivocale.app.receiver.TestSpiReceiver \
  -a com.antivocale.app.TEST_SPI --es op nav --es dest settings:appearance
```

One nav at a time: await each broadcast's ack before the next (the handoff is
conflating; a second token before the UI consumed the first is lost). The
`--allow-background-activity-starts` flag matters when the app is not already
foregrounded: without it Android may silently block the activity start while
the ack still says success.

Field notes (2026-10-19, device session): the flag covers `nav` but NOT
`voice_note_grant_open` end to end: the grant flow starts a second activity
(the debug grant activity) which then starts the DocumentsUI picker, and that
second hop falls outside the broadcast's temporary allowlist when the app is
backgrounded. Foreground the app first (`adb shell am start
com.antivocale.app.debug/com.antivocale.app.MainActivity`), then send the op.
The same field session hit two adjacent traps: a stale foregrounded window
from a previous test (the DocumentsUI picker left open) hides the navigated
subpage without any error (force-stop `com.google.android.documentsui` and
re-nav), and a locked screen turns every dump into keyguard noise (raise
`screen_off_timeout` via adb for the session, restore 30000 at the end).

## Dialogs: tags and taps (TASK-1159 slice C)

Every dialog root carries a stable `testTag`, and dialog windows compose
their own semantics roots, so each root carries its own resource-id flag
(debug-gated like the MainActivity root): the tags below appear in
uiautomator dumps as resource ids in DEBUG BUILDS ONLY. There is
deliberately NO op added by this slice that opens, closes, or reads any of
these dialog states: each open/close state lives in an activity-scoped
ViewModel (LogsViewModel for the long-audio warn and the duplicate dialog's
browse arm, ModelViewModel for the delete confirm) or in composable-local
`remember` (the share picker, the voices dialog, the share flow's own
pending-dialog list), none of which the broadcast receiver can reach without
moving state out of the UI (the models_state chip hoist of slice B is
awaiting the maintainer's decision, so this slice hoists nothing). The
TASK-1308 hollow-ok class gains no member here: this slice adds no
dialog-opening op at all, and the pre-existing ops that can put one of
these dialogs on screen (nav, and share_open for the duplicate dialog)
keep the activity-start caveats their own rows already document.

| Dialog | Root tag | Opens how | Closes how | State read |
|---|---|---|---|---|
| Long-audio warn | `dialog_long_audio_warning` | UI path only: any re-run or browse pick on audio long enough for the gate (the backend re-run dialog, the browse FAB pick, the language chip, the voices count pick, the identify-speakers chip all ride the same gate); `op=retranscribe` deliberately BYPASSES this dialog (slice D's named delta, the pipeline's duration valve stays the enforcement) | Continue (proceeds) or Cancel; outside-tap is Cancel | none over the SPI (LogsViewModel-owned) |
| Already-transcribed (duplicate) | `dialog_duplicate_found` | share arm: `op=share_open` on a file whose content hash matches an existing row; browse arm: the History FAB pick of such a file | Open (conservative, also the outside-tap arm) or Reprocess | none over the SPI (LogsViewModel browse state / the share flow's own pending list) |
| Delete confirm (a model) | `dialog_delete_confirm`; the hard-block arm (transcribing on the active model) is `dialog_delete_blocked` | tap the variant's delete control on its card (`op=nav dest=models:<entry id>` reaches the card) | Delete/Cancel, or Understood on the blocked arm | none over the SPI (ModelViewModel-owned) |
| Clear-all confirm (History) | `dialog_clear_history` | the History header's delete-sweep button | Confirm (clears) or Cancel | none over the SPI (composable-local) |
| Advanced format picker | `dialog_share_format` | gate: `op=set key=advanced_share_formats value=true` (read the `advancedShareFormats` key from the `op=get` dump), then the row's ellipsis-share button on an expanded row | pick a format or cancel | none over the SPI (composable-local `shareFormatOpen`) |
| Voices count picker | `dialog_voices`, opened by the `history_voices_chip_<taskId>` anchor on expanded rows whose cues carry speaker labels | tap the chip | a count (1..6, re-runs with it) or Cancel | none over the SPI (composable-local) |
| Sensitivity chips (NOT a dialog; the list's picker) | `speaker_sensitivity_<NAME>` (CONSERVATIVE/BALANCED/AGGRESSIVE) on the `settings:speaker` subpage | `op=nav dest=settings:speaker`, tap a chip | n/a (a chip row) | read the `speakerSensitivity` key from the `op=get` dump; `op=set key=speaker_sensitivity value=<NAME>` writes it (same name vocabulary) |
| Identify speakers (NOT a dialog; the row action) | `history_identify_speakers_<taskId>` on expanded unlabeled audio rows | tap the chip: re-runs the audio with the speaker pass forced (a fresh row lands; the only dialog it can raise is the long-audio warn above) | n/a (an action) | none over the SPI (the ViewModel method is not receiver-reachable; slice D's retranscribe op deliberately omits the labels rider) |

## Onboarding tour: tags and taps (TASK-1159 slice E)

The tour's step state is composable-local in MainScreen (the slice C rule applies verbatim: no hoist, so no op can advance it, and none was built). The scripted surface is the tags on the shared `TourCardScaffold`, which both card types inherit (the four text steps and the reading-mode picker step); the Reveal overlay composes under the MainActivity root, whose debug resource-id flag already covers it, so these are plain testTags in DEBUG BUILDS ONLY. Re-arm the tour with the existing `set key=onboarding value=false` row (read the baseline first from `op=get`'s `onboardingCompleted`) and relaunch the app: the dump then names the active step through `tour_card_<step>` and a tap on `tour_next_<step>` advances one step (the same anchor is the Done button on the picker step; tapping the dimmed overlay outside the card advances too, by construction, and needs no tag). `tour_skip_<step>` exits. The picker's three miniatures carry no tags: they are not advancement controls, and Done with no pick saves the preselected mode back, preference-neutral. Nothing here writes the `onboarding` preference except the tour's own finish (Skip, Done, or the last Next write completed): a leg that re-arms first must restore it afterwards (`set key=onboarding value=true`, or the recorded baseline; a fresh install's baseline is false).

| Step | Card root | Advance | Exit |
|---|---|---|---|
| Welcome | `tour_card_welcome` | `tour_next_welcome` | `tour_skip_welcome` |
| Models tab | `tour_card_models_tab` | `tour_next_models_tab` | `tour_skip_models_tab` |
| History tab | `tour_card_history_tab` | `tour_next_history_tab` | `tour_skip_history_tab` |
| Browse FAB | `tour_card_browse_fab` | `tour_next_browse_fab` | `tour_skip_browse_fab` |
| Reading-mode picker | `tour_card_reading_mode` | `tour_next_reading_mode` (the Done button) | `tour_skip_reading_mode` |

## Reading responses

Every response is a single line of JSON, delivered on two channels:

1. **resultData, the primary channel (device-verified 2026-09-03, Realme RMX3853 / Android 16):** with the explicit-component form below, the JSON comes back INLINE in the `am broadcast` output itself (`Broadcast completed: result=-1, data="{...}"`). One call, no second round-trip.
2. **logcat, the fallback channel.** Every response is also `Log.i("TestSpi", json)`: `adb shell logcat -d -s TestSpi:I`.

## Keeping the evidence of a long run

Logcat is a ring buffer shared with the whole phone. A 15 to 20 minute run on a phone in normal use rotates it, and the lines that decide a device proof (the speaker pass stats, the merge profile, the params line) are gone by the time the run ends. This cost two proofs on 2026-11-30 and 2026-12-01: the stats of the first 0.22 gate run and the params line of the speaker-hint run both had to be inferred from the database. Three rules, in order of weight:

1. **A number a proof needs after the run belongs in the History row, not only in logcat.** The row's `processingContext` already carries the run's technical facts and survives everything; read it with `op=log_read` (or the database pull below). When a device proof depends on a log line, the fix is to carry that value, and the effective parameters that produced it, in `processingContext`, so every run leaves its numbers behind and the diagnosis can be repeated later. Keep such a block bounded (counters plus a capped detail list): the History list reads the column for every row.
2. **Start a persistent capture BEFORE the run and leave it running until the row is final.** Logcat is then a second copy, not the only one. Clear nothing and stop nothing in between; a capture started after the enqueue, or killed to "check something", is how the lines were lost.

```bash
D=$(adb devices | sed -n 's/^\(.*_adb-tls-connect\._tcp\)[[:space:]]*device$/\1/p')
adb -s "$D" logcat -G 16M        # larger ring; not persistent across a reboot, and the vendor may cap it
adb -s "$D" logcat -v threadtime > /tmp/av-run-$(date +%Y%m%d-%H%M%S).log &
# ... enqueue, wait for the row to be final, then read the file; kill the capture only at the end
```

3. **Never infer a missing stat.** If neither the row nor the capture has it, the run is evidence for what the database shows and nothing more; say so in the task note and rerun if the number matters.

Field notes from the same sessions: `transcribe_file` answers `FallbackNotificationPosted` when the screen is locked with a secure lock on a fresh install (ColorOS denies the background foreground-service start; wake plus dismiss-keyguard is not enough, the phone must be unlocked by hand once). Pulling the database with `run-as cp` to `/sdcard` is denied by FUSE; stream it instead with `adb exec-out run-as com.antivocale.app.debug cat databases/<name> > /tmp/<name>`. A wireless capture dies silently when the adb connection drops, so check the capture file is still growing before trusting a long run.

## Always use the explicit component (-n), and launch once after install

Two delivery rules learned on the real device (2026-09-03):

- **Implicit shell broadcasts are NOT delivered on this device.** A bare `am broadcast -a com.antivocale.app.TEST_SPI` completes silently with `result=0` and the receiver never runs; the same broadcast with `-n` is delivered. Verified as device behavior, not SPI behavior: an implicit `PROCESS_REQUEST` (a receiver that has worked for months) was also silently dropped in the same session, while its explicit form ran. Prefix every SPI call with the component:

```bash
adb shell am broadcast -a com.antivocale.app.TEST_SPI \
  -n com.antivocale.app.debug/com.antivocale.app.receiver.TestSpiReceiver --es op get
```

- **After a fresh install the app sits in the stopped state and receives nothing**, even with `-n`. Launch it once (`am start -n com.antivocale.app.debug/com.antivocale.app.MainActivity`) before the first SPI call of a session.

Debug builds install as `com.antivocale.app.debug` (the `applicationIdSuffix`), alongside the user's Play Store app; the `TEST_SPI` action exists only in the debug install.

## Ready-to-paste commands

Read the whole testable state in one call:

```bash
adb shell am broadcast -a com.antivocale.app.TEST_SPI -n com.antivocale.app.debug/com.antivocale.app.receiver.TestSpiReceiver --es op get
```

Toggle VAD and the progressive display (the classic multi-tap time sinks):

```bash
adb shell am broadcast -a com.antivocale.app.TEST_SPI -n com.antivocale.app.debug/com.antivocale.app.receiver.TestSpiReceiver --es op set --es key vad --es value true
adb shell am broadcast -a com.antivocale.app.TEST_SPI -n com.antivocale.app.debug/com.antivocale.app.receiver.TestSpiReceiver --es op set --es key vad --es value false
adb shell am broadcast -a com.antivocale.app.TEST_SPI -n com.antivocale.app.debug/com.antivocale.app.receiver.TestSpiReceiver --es op set --es key progressive --es value true
adb shell am broadcast -a com.antivocale.app.TEST_SPI -n com.antivocale.app.debug/com.antivocale.app.receiver.TestSpiReceiver --es op set --es key progressive --es value false
```

Switch the active backend and language:

```bash
adb shell am broadcast -a com.antivocale.app.TEST_SPI -n com.antivocale.app.debug/com.antivocale.app.receiver.TestSpiReceiver --es op set --es key backend --es value whisper
adb shell am broadcast -a com.antivocale.app.TEST_SPI -n com.antivocale.app.debug/com.antivocale.app.receiver.TestSpiReceiver --es op set --es key language --es value it
```

Threads and inference provider:

```bash
adb shell am broadcast -a com.antivocale.app.TEST_SPI -n com.antivocale.app.debug/com.antivocale.app.receiver.TestSpiReceiver --es op set --es key threads --es value 4
adb shell am broadcast -a com.antivocale.app.TEST_SPI -n com.antivocale.app.debug/com.antivocale.app.receiver.TestSpiReceiver --es op set --es key provider --es value nnapi
```

Saved model paths (llm uses the generic preference; sherpa catalog backends need `entry`). TASK-626 caveat: writing a `sherpa_path` whose directory does not exist while the backend is warm forces a reload at the NEXT transcription, and the loader persists the auto-resolved variant over the written value; a get right after the transcription can read a path the test never wrote. Set valid directories, or read the preference before transcribing.

```bash
adb shell am broadcast -a com.antivocale.app.TEST_SPI -n com.antivocale.app.debug/com.antivocale.app.receiver.TestSpiReceiver --es op set --es key model_path --es value /data/local/tmp/gemma.taskml
adb shell am broadcast -a com.antivocale.app.TEST_SPI -n com.antivocale.app.debug/com.antivocale.app.receiver.TestSpiReceiver --es op set --es key sherpa_path --es entry sherpa-onnx --es value /storage/emulated/0/Android/data/com.antivocale.app.debug/files/models/sherpa-onnx
```

Imported external models, and the help text:

```bash
adb shell am broadcast -a com.antivocale.app.TEST_SPI -n com.antivocale.app.debug/com.antivocale.app.receiver.TestSpiReceiver --es op records
adb shell am broadcast -a com.antivocale.app.TEST_SPI -n com.antivocale.app.debug/com.antivocale.app.receiver.TestSpiReceiver --es op help
```

## Ready-to-paste: the voice-note detection trial (TASK-826)

The whole trial is scriptable end to end except ONE gesture: the DocumentsUI
USE-THIS-FOLDER confirmation (the OS requires it; after it the persisted
grant survives reinstalls, so it is once per device).

```bash
# 1. Arm the gates: detection preference on, runtime audio permission granted
#    (the permission dialog is the app's own runtime ask; grant once via
#    Settings or the trial's UI step), then read the conjunction:
adb shell am broadcast -a com.antivocale.app.TEST_SPI -n com.antivocale.app.debug/com.antivocale.app.receiver.TestSpiReceiver --es op set --es key voice_note_detection_enabled --es value true
adb shell am broadcast -a com.antivocale.app.TEST_SPI -n com.antivocale.app.debug/com.antivocale.app.receiver.TestSpiReceiver --es op voice_note_state
#    -> grantHeld false, armed false, willArm false: the tree grant is missing.

# 2. Open the SAME folder picker the Settings grant card uses (initial URI
#    points at the WhatsApp Voice Notes folder), then tap USE THIS FOLDER:
adb shell am broadcast -a com.antivocale.app.TEST_SPI -n com.antivocale.app.debug/com.antivocale.app.receiver.TestSpiReceiver --es op voice_note_grant_open
adb shell logcat -s TestSpi:I -d | tail -2
#    -> {"op":"voice_note_grant_open","result":"saved <tree uri>"}

# 3. Assert the reconcile outcome mechanically (armed == willArm):
adb shell am broadcast -a com.antivocale.app.TEST_SPI -n com.antivocale.app.debug/com.antivocale.app.receiver.TestSpiReceiver --es op voice_note_state
#    -> grantHeld true, armed true, willArm true
```

The detection TRIGGER (replacing the removed offer probe): the detector
subscribes a FileObserver on the granted tree and fires on CLOSE_WRITE or
MOVED_TO of a file named `PTT-*.opus` under a numeric counter directory.
A synthetic note pushed through the shell lands the same events a real
WhatsApp download does (writes through FUSE arrive as CLOSE_WRITE):

```bash
adb push note.opus "/storage/emulated/0/Android/media/com.whatsapp/WhatsApp Voice Notes/20991231/PTT-20991231-WA0001.opus"
```

If the push is refused on a locked-down device, a real note (any voice
message sent to the installed WhatsApp) is the fallback trigger; the
transcription result then appears in History and `op=notifications`.
Removing the synthetic note re-arms nothing (detection stays subscribed);
`voice_note_state` stays the source of truth.

## Triggering transcription

Transcription is deliberately not an op of this SPI: it already has a production broadcast, `TaskerRequestReceiver` on `com.antivocale.app.PROCESS_REQUEST`:

```bash
adb shell am broadcast -a com.antivocale.app.PROCESS_REQUEST \
  -n com.antivocale.app.debug/com.antivocale.app.receiver.TaskerRequestReceiver \
  --es request_type audio \
  --es file_path /data/local/tmp/test_voice.wav \
  --es task_id spi-test \
  --es backend_id whisper
```

`backend_id` is optional (one-shot override; defaults to the saved preference). The transcript comes back on the `net.dinglisch.android.tasker.ACTION_TASKER_INTENT` reply broadcast and in the result notification. The path must be readable by the app's uid: the app declares no storage permissions (removed with `READ_MEDIA_AUDIO` in commit `b54303d`), so shared-storage paths like WhatsApp's media directory are unreadable and fail in preprocessing. Push audio into the app's own sandbox instead (the recipe the device playbook already uses):

```bash
adb push test_voice.wav /data/local/tmp/test_voice.wav
adb shell run-as com.antivocale.app.debug cp /data/local/tmp/test_voice.wav files/shared_audio/test_voice.wav
adb shell am broadcast -a com.antivocale.app.PROCESS_REQUEST \
  -n com.antivocale.app.debug/com.antivocale.app.receiver.TaskerRequestReceiver \
  --es request_type audio \
  --es file_path /data/user/0/com.antivocale.app.debug/files/shared_audio/test_voice.wav \
  --es task_id spi-test
```

The staged path must live under the app's `files/shared_audio/` (or `cache/`):
the receiver's TASK-274 path allowlist canonicalizes `file_path` and rejects
everything else with `Rejected file_path outside the allowlist` in logcat
(rejected 2026-10-17 on device with a `files/`-root path; the shared_audio
staging above is the working recipe).

The readable-set analysis is in the security memo linked above.
