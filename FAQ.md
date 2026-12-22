# FAQ

Questions that come up frequently, mostly collected from real [issue reports](https://github.com/RisorseArtificiali/anti-vocale/issues).

## Can it transcribe calls or meetings?

Yes, if you have the recording: share the audio file with the app (your recorder's share button, or History > pick a file). Recordings longer than a model's own limit are split and stitched automatically; the streaming path has no length limit, and runs of 30 minutes or more are batch sessions you can pause from the notification or History and resume later (a crashed or killed app resumes the same way, keeping everything already transcribed). If a long run fails partway, the transcript produced so far is kept and shown on the entry. The result exports as subtitles (SRT, VTT) or timestamped text, with sentence-level timing on streaming models. The app does not record calls itself.

## Models and their limits

### What is "Suggested for your phone" in the Models tab?

On phones with 4 GB of RAM or less (and, with a higher bar, on 4-8 GB phones) the Models tab carries a suggestion filter. Off by default, it never hides anything until you ask: with the filter off you see the whole catalog, and models that are demanding for your device carry a small "Heavy" tag. One tap on the "Suggested for your phone" chip narrows the list to the models your phone sustains comfortably, ordered for you: the ones covering your language first (the system language, or the one you picked with the language filter), then by measured accuracy, then by size. The bar sits under "Filters and device fit", a row you can collapse to get the model list right away; it starts expanded and remembers your choice for the session. The tags and the filter are advice only: any model can still be downloaded and run on any phone, exactly as before.

### How long can an audio file be?

The streaming path has no length limit: long recordings become pausable sessions you can resume, with battery, free space for the checkpoints and patience as the only practical bounds. A memory-dependent ceiling applies when the whole file is decoded in one pass (VAD on, or a model that cannot stream). Within that, each model has its own **per-segment** limit, and the app transparently splits longer audio into chunks and concatenates the transcripts:

| Model | Per-segment limit | Long audio |
|---|---|---|
| Whisper | 30 s | chunked by the app, any length when streamed |
| Qwen3-ASR | 30 s | chunked by the app, any length when streamed |
| Parakeet TDT | 1:00 app-side chunking (the model's own hard cap is 6:40) | chunked by the app ([#50](https://github.com/RisorseArtificiali/anti-vocale/issues/50)), chunk length sized to free RAM ([#44](https://github.com/RisorseArtificiali/anti-vocale/issues/44)) |
| Gemma (LLM) | 30 s | chunked by the app, but its VAD-aligned segmentation is forced, so every run decodes whole-file: device-memory ceiling (typically 10-25 min; the error message states your exact limit) |
| Nemotron 3.5 (streaming) | no known limit (streams) | whole-file decode: device-memory ceiling (typically 10-25 min; the error message states your exact limit) |
| Whistle | no known limit | whole-file decode: device-memory ceiling (typically 10-25 min; the error message states your exact limit) |
| GigaAM v3 | 0:30 app-side chunking (the model's own crash cap is 3:20, but quality degrades well before that) | chunked by the app, any length when streamed |

The Parakeet limit is not arbitrary: the model's attention has a hard 5000-frame cap baked into NVIDIA's checkpoint, and 5000 frames at 12.5 frames/s is exactly 400 seconds. Inputs beyond it fail natively; the app-side chunking that removes this limitation landed in [#50](https://github.com/RisorseArtificiali/anti-vocale/issues/50). Since [#44](https://github.com/RisorseArtificiali/anti-vocale/issues/44) the app chunks Parakeet at 1 minute rather than just under the native cap: attention memory grows with the square of the chunk length, and a single 6-minute pass peaks at over 5GB of RAM, enough to starve an 8GB phone. The chunk length also tightens automatically on devices with little free memory.

Every "any length" in the table above means *the app does the splitting for you in software*: no model itself handles arbitrary length in one pass. The "no known limit" rows are models with no measured cap and no app-side splitting: both Nemotron and Whistle decode the whole file in memory (Nemotron still shows text as it recognizes it), so their practical ceiling is the device-memory one below (typically 10 to 25 minutes).

The absolute bounds ([#73](https://github.com/RisorseArtificiali/anti-vocale/issues/73)): the streaming decode path refuses no duration ([#190](https://github.com/RisorseArtificiali/anti-vocale/issues/190)); battery, free space for the session checkpoints and patience are the practical bounds. Video files of any size are accepted when they carry duration metadata (a long 4K recording is fine; only its audio track is read); containers without duration metadata are refused above 2GB because their length cannot be checked before decoding. When the whole file is decoded in one pass (VAD enabled, or a model that cannot stream) the maximum length depends on your device's memory (typically 10 to 25 minutes); the error message tells you the exact limit on your device. Turn VAD off for long recordings with models whose segmentation is not forced, or use a model the app chunks automatically (Gemma is the forced-alignment exception above).

### Why does the app say "longer than the 11 minute limit this device can process in a single pass"?

The number is your phone's, not a fixed app limit. The message appears on the **Strip Silence (VAD)** path: with VAD enabled the whole recording is decoded into memory at once, so the maximum length is derived from how much memory your device has (typically 10 to 25 minutes, and the message always states your exact limit). For models the app chunks, this switch now happens automatically: a recording longer than the VAD limit is streamed instead, and the result notification notes "Without silence stripping" when it happened. The message still appears for models that need the VAD: Gemma's own audio path forces VAD-aligned segmentation, so it always decodes the whole file in memory and the toggle cannot lift that ceiling (the Models tab labels it accordingly). For every other chunked model, a recording longer than the VAD limit streams automatically, at any length; if you want to force that path yourself, turn off **Settings → Strip Silence (VAD)**. If you remember an old fixed "10 minute limit", that limit no longer exists; this message is its honest, per-device replacement.

### Why did my transcription stop while the app was in the background?

Some Android phones (notably several OEM skins) kill apps in the background even when they are legitimately running a foreground service; the transcription is interrupted and only closes when you reopen the app. Anti-Vocale detects this and, after it happens, offers a one-tap fix in Settings > Advanced: adding the app to the battery-optimization exemption list. On some devices you may additionally need to allow background execution in the manufacturer's own battery settings.

### Can I control where the chunk boundaries fall?

Yes, via **Settings → Strip Silence (VAD)**. With VAD on, boundaries fall on detected silence gaps (segments are merged up to ~28 s, WhisperX-style, no overlap so no repeated words). With VAD off, the app makes blind fixed-duration cuts.

### Why keep models with tight limits like Gemma's 30 seconds?

Because no model is universally better: different models win on different languages, accents, and recording conditions. We keep the choice with the user, and the [performance stats](#where-do-i-see-which-model-was-used-and-how-long-it-took) give you the data to compare on your own device.

Also, Gemma is not just another transcriber: it is a full LLM, the only model in the app capable of generative post-processing (summarization, restructuring, formatting). The 30-second cap limits the audio input, not that capability. The prompt driving it is customizable in **Settings → Transcription → Default Transcription Prompt**, with ready-made examples.

### Whisper Small answered in the wrong language, or repeated the same phrase forever. What happened?

That is a documented Whisper failure class (a repetition-loop hallucination under greedy decoding, made likelier when the language token is guessed wrong), and Small is the model most prone to it: its language auto-detection is the least reliable in the catalog. Pinning a concrete language in **Settings → Transcription → Transcription Language** removes the guess entirely and is the strongest fix; for Italian, Distil Italian or Parakeet are the better models anyway. Since 1.14 the app also flags it itself: when a single-model transcript looks like a repetition loop, the result notification and the History card carry a "possible repetition loop" warning so you know to check the text before trusting it.

With **Auto-detect**, Whisper detects the language of the audio itself, and that is the right default. Setting a language explicitly forces it: audio in a different language can then come out degraded, or even translated into the language you set. Leave Auto-detect unless the detection misfires.

### My transcriptions used to come out in my language, and after updating they come out in English. What changed?

Before version 1.12 the app silently applied the phone's language when the model supported forcing one. Many people speak a language different from their phone's, and for them that silent forcing produced the wrong output, so since 1.12 the default is Auto-detect for everyone: the model listens to the audio and decides. When that guess misfires, the transcript comes out in the wrong language. Every result shows the language it was transcribed in as a small chip on its History card (a star marks a detected language, no star means you pinned it); tapping the chip explains what happened and leads to the setting. If you transcribe mostly in one language, set it explicitly in **Settings → Transcription → Transcription Language**; an explicit choice applies to the models that accept it (the Whisper family and the streaming model), while Parakeet keeps detecting on its own.

### Why does Parakeet transcribe my audio in the wrong language, and why is there no way to lock one?

Parakeet TDT decides the language itself, segment by segment, from the acoustics of your audio. On heavily accented speech, or speech whose pronunciation drifts toward another language, that per-segment detection can latch onto the wrong one ([#146](https://github.com/RisorseArtificiali/anti-vocale/issues/146)). The Retry button only repeats the same deterministic pass: the model offers no language forcing, which is a property of the model, not a missing option in the app (the open upstream request is [nvidia/parakeet-tdt-0.6b-v3 #49](https://huggingface.co/nvidia/parakeet-tdt-0.6b-v3/discussions/49)).

To actually lock a language, switch to a model that supports it:

- **Whisper** (Small or larger, including the distilled variants): pick the language under **Settings, Transcription language**. Audio in another language can then come out degraded or translated, so prefer it when you know what your audio is.
- **The streaming model (Nemotron)**: same setting, applied per stream.
- **A single-language model from the community catalog** (for example a French-only Canary): it is that language by design, no pin needed.

This conclusion is measured, not assumed. The model's vocabulary does contain language control tokens, the exact mechanism other models use for forcing, so we ran the experiments before giving up ([what we tried](docs/research/parakeet-language-forcing.md)): priming the decoder with the control tokens in seven shapes, feeding it French text prompts, and prepending spoken French markers from a single "Bonjour." up to nine seconds of speech. None of it changes the language of what follows; only the acoustics of each segment do. Degrading clean French speech with growing noise, telephone-band filtering and echo never flips the language either: the model keeps transcribing French and only loses content words. If your audio still comes out wrong with a pinned model, sharing the file on the issue lets us test it against this setup directly.

### Can I point the app at my own model catalog?

Yes. The community catalog picker reads its index from a JSON URL, and the "change" action next to the catalog source points the app at any index you or your community host; restoring the official catalog is always one tap away. The index is a small file:

```json
{
  "entries": [
    { "name": "Arabic Whisper", "languages": ["ar"], "family": "WHISPER",
      "entryUrl": "https://example.com/arabic-whisper.json" }
  ]
}
```

Each `entryUrl` serves a single-model manifest with integrity pins: name, family, languages, options, and a files list where every file carries its url, sha256 and size. The full schemas with worked examples live in [docs/external-models.md](docs/external-models.md) (the import formats and the entry JSON, hostable anywhere from a gist to a personal site) and in [docs/model-integration.md](docs/model-integration.md) (the index wrapper, section 2, and the single-model JSON, section 3).

### Can I add my model to the in-app catalog?

Yes, and the license is not a barrier: the catalog carries model metadata and download links, not the model binaries, so non-commercial licenses are fine (several catalog entries already carry them). What we do check is quality: the model must run on device via sherpa-onnx, transcribe its language measurably better than the multilingual alternatives already in the catalog (or fill a language gap), and carry pinned sha256 hashes so what the user downloads is what was tested. If you have a fine-tune that meets that bar, open an issue with a link to the model and its benchmark numbers; we will test it on a real device and, if it holds up, add the catalog entry and the pinned mirror. The full integration path is documented in [docs/model-integration.md](docs/model-integration.md).

## Queue and concurrent requests

### What happens if I share a second audio while one is transcribing?

Nothing is lost. Requests are processed strictly in order: the second item is queued and starts automatically when the first finishes. Duplicate shares of the same item are deduplicated.

You get feedback from several places:

- a toast saying **"Added to queue"** when you share during an active transcription
- the foreground notification shows the queue position (**"Processing 2 of 3…"**) with the queued count
- each completed item gets its own result notification
- the **Logs** tab shows one entry per transcription with its state

### Where is the queue list?

The Logs tab *is* the list: every transcription appears there with a status (pending/done/error), timestamp, and processing time. The pending state currently lumps together "queued" and "actively processing"; splitting those into distinct labels is tracked in [#51](https://github.com/RisorseArtificiali/anti-vocale/issues/51).

## Does the app read my notifications?

Only if you turn on "Voice note sender recognition" in Settings (off by default), and only messaging notifications from WhatsApp and WhatsApp Business. It reads the sender name and the voice note length from the notification, keeps them in memory, and writes the name on the History row when both the package and the length match, whether the note was transcribed automatically or shared into the app. Limits worth knowing: WhatsApp and WhatsApp Business only (Telegram and other apps are not recognized yet), and a notification from one of the two only ever labels a note from that same app; the name appears only if the note's notification arrived while the setting was on (a note you download manually later gets no name); no name is written when the length cannot be matched (no guesses); the name stays on that row like the transcript itself, also after turning the setting off. Turning the setting off stops all reading and clears the in-memory list.

## WhatsApp voice notes

### Transcripts land on my clipboard even though auto-copy is off. Why?

Auto-copy happens when the global toggle OR the per-app switch is on, and WhatsApp's per-app auto-copy used to default to on, so shared WhatsApp voice notes were copied regardless of the global setting. The current release fixes it: WhatsApp auto-copy now defaults to off, and stored copies of the old default are cleared once at update. If you still see copies after updating, the per-app switch is on: Settings, per-app settings, WhatsApp, "Copy the message text to the clipboard". Automatic background voice-note transcriptions never touch the clipboard; only notes you share into the app ever do.

### Can the app transcribe voice notes automatically as they arrive?

Yes, for WhatsApp and WhatsApp Business. In **Settings > Voice notes**, turn on **Voice note transcription** in the section of the app you use (or both), grant audio access, and pick that app's voice-notes folder once through the guided picker (`WhatsApp Voice Notes` or `WhatsApp Business Voice Notes`): new notes are transcribed as they land, with the result in the history and as a notification. If Android blocks a background start (for example with the screen off), a one-tap notification starts the transcription. While detection is on it reads only the folder listing; a note's audio is read only to transcribe it, on this device; while the feature is off, nothing is read at all.

### An automatic voice note never got transcribed. Why?

Two usual causes. Phones with aggressive battery managers can suspend the app: notes arriving while it is suspended are missed until it wakes, and excluding Anti-Vocale from battery optimization makes the automatic mode reliable. And if WhatsApp's folder was deleted and recreated (a reinstall, a cleanup tool), the stored folder permission can die: open Settings > Voice notes and pick the folder again from the card of that app (WhatsApp and WhatsApp Business each keep their own).

### Can it skip the voice notes I send myself?

Yes. If you read the transcripts on a watch (where playing the audio is impractical), turn on "Only received voice notes" in Settings > Voice notes, in the section of the app you use: notes you record and send yourself are then skipped, and only notes received from other people are transcribed. A received note is recognized by its notification, which is why the setting needs sender recognition and notification access, and why a received note can occasionally be skipped by mistake: with media auto-download off the notification can long precede the file, and WhatsApp posts no notification for a chat that is open on screen or muted. It works best with WhatsApp media auto-download on. A skipped note is read only to measure its length and is then discarded, and the Settings page keeps a running count of the skipped notes. One exception: a note longer than this device can transcribe in a single pass still reports the usual length-limit notice instead of being skipped silently.

## Automation

### Can another app use Anti-Vocale as its transcriber?
Yes, if the app supports the open Open Transcribe contract (Forkgram and Forkgram Classic do today): enable Settings, Automation, Open Transcribe API (experimental, off by default), then pick Anti-Vocale as the offline transcriber in that app's settings. The voice message is transcribed in place with Anti-Vocale's models, the audio never leaves the device, and disabling the toggle removes the app from those pickers again. The feature request and discussion live in [issue #144](https://github.com/RisorseArtificiali/anti-vocale/issues/144).

### Can the app transcribe files automatically as they appear in a folder?
Yes: the scheduled folder watch. You pick the folders (Settings, Scheduled folder watch), and periodic scans transcribe every new audio file with the currently selected model; on Android 11+ the picker can open shared-storage locations such as a messaging app's media folder. Scans run when the system allows them, so aggressive battery savers can delay them; the manual Scan now always works. Every run lands in the History tab like a normal transcription.

When a file name comes from a call recorder and carries the caller's number or name (for example Cube ACR's "Call from ..." names or the BCR recorder's templates), the transcribed entry gets that caller as its label, the same way WhatsApp voice notes get the sender's name. This is best effort and stays conservative: only file names matching known recorder formats get a label, anything unrecognized is transcribed with no attribution, and nothing is ever parsed out of the audio itself.

### What is Remote offload, and where does my audio go?
Remote offload (experimental, off by default) delegates long or heavy transcriptions to a server YOU configure: any OpenAI-compatible endpoint speaking the /v1/audio/transcriptions API (OmniVoice, the whisper.cpp server, and others). When enabled, the audio of the transcriptions you delegate is sent only to the server address you entered, wherever that server is (home network or internet); everything else stays on-device, and you can turn the feature off at any time.

## The personal dictionary

### Can I make the app transcribe names and technical terms correctly?

Often, yes. Settings, "Personal dictionary": list the names or terms you care about, separated by commas, and the models that support biasing steer their decoding toward them. Parakeet, GigaAM and the streaming Nemotron re-rank their search with your terms; Qwen3 receives them as part of its prompt. Whisper-family models have no biasing hook and ignore the list. The strength slider's default is the safe end: it fixes clearly mis-heard spellings without touching the rest of the transcript. Pushing it higher can also flip words that merely sound similar.

### The dictionary fixes a name, but now some word endings come out wrong. Why?

Two things can cause it. The strength slider set high makes corrections aggressive everywhere, not only on your terms; lowering it back toward the default stops that. And in heavily inflected languages like Russian the dictionary itself can cause it: a list of base forms only pulls inflected endings toward the base, so a spoken inflected surname can come out in its nominative form. List the forms you actually hear spoken, not just the base form; with the spoken forms listed, even aggressive settings kept every ending intact in our tests on GigaAM v3.

### Does the dictionary work with every model?

No, and the dictionary page says so per model family: Parakeet, GigaAM, the streaming Nemotron and Qwen3 support it, Whisper-family models ignore it. On the Farsi streaming model the dictionary works after the vocabulary file it needs lands on your phone: the app downloads it once, about 20KB, the first time it starts with a dictionary set, and retries on later starts if the download cannot get through.

## Ask your transcripts

### Can I ask questions about my saved transcripts?

With a Gemma model installed, yes. In History, tap "Ask AI", type a question, and the app retrieves the transcripts whose content matches the question's terms and answers using them as context, all on your device: the question, the matching transcripts, and the answer never leave the phone. The answer states how many transcripts it is based on, and when nothing matches the question's terms it says so instead of inventing an answer.

## Results and metadata

### Where do I see which model was used and how long it took?

In the **Logs** tab: expand an entry and the metadata row under the transcript shows the timestamp, the processing time, and the model name that produced it ([#45](https://github.com/RisorseArtificiali/anti-vocale/issues/45); the optional task-id line that toggle used to reveal was removed, since the task id now travels in the feedback email when you report an entry).

### How do I delete or manage log entries?

Swipe an entry to delete it. A standard long-press context menu is being added alongside the gesture ([#52](https://github.com/RisorseArtificiali/anti-vocale/issues/52)), with options like delete, re-transcribe, and copy.

### Can I see who sent a voice message, or what my messaging apps put in their notifications?

Anti-Vocale only knows the app a voice message came from (WhatsApp, Telegram, Signal): the Android share system carries no contact or sender information. If your workflow needs that level of detail, a notification logger shows you what your messaging apps actually put in their notifications, including sender and conversation names: [NotificationLog](https://f-droid.org/en/packages/de.jl.notificationlog/) is a privacy-first, open-source option that stores your full notification history locally.

### Can I play the original audio of a transcription?

Yes: expand the history entry and the playback controls sit under the transcript. Play and pause, change the speed, scrub with the position bar, and for recordings with long pauses toggle skip-silences to jump the gaps ([#157](https://github.com/RisorseArtificiali/anti-vocale/issues/157)).

### Can "Save to folder" also write the AI summary, for example as Markdown for Obsidian?

Not yet. "Save to folder" writes the transcript only, as plain text or subtitles (SRT/WebVTT); the AI-generated summary stays inside the app. Markdown export carrying the transcript, the summary, or both is tracked in [#211](https://github.com/RisorseArtificiali/anti-vocale/issues/211).

### What happens if I share the same audio twice?

Nothing runs twice without asking: if the file's content was already transcribed successfully with the same model, a dialog offers to open the existing result or transcribe it again. Re-running is always one tap away, and anything that changed (a different model, a failed past run) just transcribes.

### Why does a hint appear under some transcripts about language?

Some models detect the language from the audio on every run. When a transcript's language clearly differs from your phone's language, the hint tells you how to lock the language in Settings for the models that honor the setting, like Whisper. The hint never changes anything by itself ([#146](https://github.com/RisorseArtificiali/anti-vocale/issues/146)).

### How do I move my history and settings to a new phone?

Settings, "Backup and transfer": export a zip archive of your settings and full transcription history to a folder you choose, move that file to the other phone, and import it there; rows merge, and importing the same archive twice changes nothing. The archive holds every transcript, sender name, and speaker label in plaintext: anyone with the file can read them, which the export confirms before writing. This is a manual archive, not a sync ([#158](https://github.com/RisorseArtificiali/anti-vocale/issues/158)).

## Troubleshooting

### I shared audio from another app and nothing happened

On some phones (Realme, OnePlus, Vivo and other OEMs with aggressive battery managers) the system freezes the app a few seconds after you leave it, even while it is legitimately working on your audio in the background. The share succeeds, the transcription starts, and then everything pauses silently: no result notification arrives until you open the app again, at which point the pending result finishes and appears.

This is the manufacturer's background restriction, not a bug in the transcription. Three things help:

1. Open the app once after sharing: the frozen work resumes and the result arrives within seconds.
2. Make the app exempt from battery optimization (Settings, or the card the app shows on affected devices). On the most aggressive builds this is not always enough.
3. Turn on Settings, "Background transcription protection" ([#67](https://github.com/RisorseArtificiali/anti-vocale/pull/67)): the app plays an inaudible stream while a transcription runs, which these systems treat as active playback and stop freezing mid-work. It is off by default because it keeps the audio path awake for the duration of each transcription.

### A long recording comes back as one block without speaker labels. Why?

Speaker identification on multi-hour recordings used to have a duration ceiling: above it the pass was skipped silently, with no error, and the transcript came out as a single block. Current snapshots process long recordings in windows with one global speaker identity across the whole file, so a one- or two-hour recording is attributed end to end on ordinary devices. The two diarization models are downloaded at first use, so the first labeled run needs connectivity; after that everything stays on the device. Make sure "Identify speakers" is on, import the file directly, and if a long recording still comes back as one block on the latest snapshot, that is a bug worth reporting ([#190](https://github.com/RisorseArtificiali/anti-vocale/issues/190)).

### My downloaded model disappeared and the app asks me to download it again. Why?

The app never deletes a downloaded model on its own, on a timer, or while it is idle. Every deletion path in the code is one of: you tapped delete, the app found the files corrupt or missing at load time and re-downloads them (the built-in default model recovers automatically this way), or an app update replaced the model directory with a newer version.

If the model is simply gone (the card offers a fresh download, nothing else changed), the cause is almost always the phone's own storage cleaner. Several manufacturer skins run one in the background, and some of them delete files from apps' private storage, which Android otherwise guarantees to be untouchable except by the app itself. This was reproduced on a Realme (ColorOS) device: multi-gigabyte model files vanished overnight with no app update, no uninstall, and no deletion path ever executed by the app. Samsung's Device care "Storage Booster" is reported to do the same class of thing on some builds.

### How do I stop my phone's cleaner from deleting the models?

On ColorOS (Realme, OnePlus, OPPO), the storage cleaner has a per-app exemption list: open the system **Phone Manager**, go to storage cleanup, then **App cleanup**, and add Anti-Vocale to the apps exempt from cleanup. That list exists for exactly this purpose and needs no special tools. On the same phones, users who want the cleaner gone entirely have also removed the system storage manager (`com.oplus.athena`) via ADB or with an app like Canta plus Shizuku; that is a system-level modification and entirely your choice.

On Samsung, the equivalent ("Storage Booster" under Battery and device care) has no user-visible off switch on the affected builds: keep an eye on the Device care storage settings after a One UI update, and re-download the model from the Models tab when it happens. An upcoming app update will detect the wipe and restore the download automatically.

In all cases the fix for a wiped model is the same: open the Models tab and download it again. Nothing else in the app is affected; transcripts and settings are stored elsewhere and survive.

### A model download finishes and then fails, with the file discarded. Why?

Between 14 December and v1.19.2 this happened with both Gemma 4 models: the provider replaced the model files under the same download path, so the integrity check built into the app no longer matched the new files and the completed download was discarded instead of installed. The check worked as designed: it exists so that what you install is what was tested. v1.19.2 updates the download pins to the current files ([#227](https://github.com/RisorseArtificiali/anti-vocale/issues/227)), so updating the app makes the download complete again. The same class of failure can appear with any catalog entry whose upstream file changes; the app refuses to install an unverified file, and the fix is always a catalog update.

### The folder picker shows the WhatsApp Voice Notes folder as empty. Why?

On some Samsung and One UI devices the system folder picker opens the messaging app's media folder but shows it as empty, or refuses it with "This folder can't be used", even when the voice notes are there. This is a One UI quirk: the folder picker's permission propagation sometimes needs a restart to reach app-private media directories. Restarting the phone fixes it; the picker then lists the voice notes normally. The same restart is needed if you granted access and the folder still looks empty.

## Nightly builds

### What is the nightly build, and can I install it over my store copy?

Every build from `main` is published as a rolling pre-release on the [nightly tag](https://github.com/RisorseArtificiali/anti-vocale/releases/tag/nightly): the newest code, compiled but otherwise untested, meant for testers. It is signed with the project's own release key, so it installs as a plain update over another nightly (or over a sideloaded release APK signed with the same key). It is NOT signed like a store copy: Google re-signs Play deliveries and F-Droid signs its own builds, so moving to a nightly from the Play Store or from F-Droid requires uninstalling the app first, and uninstalling erases every downloaded transcription model. The release notes tell you two more things before you jump: the exact commit you would be running, and whether that build requires re-downloading models compared to the last stable release.

## The project

### Is this app built with AI?

Yes, and openly. A coding agent executes most of the day-to-day development; the maintainer designs, reviews, and owns every change, and signs every release. The reason is practical: the app's quality surface is a matrix of phones, inference backends, models, and languages, far too vast to validate the way a narrower product could, and published accuracy numbers rarely match real phones because they are measured on desktop machines with full-precision models, before quantization. Heavy AI assistance plus feedback from people on real devices is the only sustainable way to cover that matrix. What protects you is the bar every change must pass: the automated test suite, and verification on a real device before release for anything that changes behavior; the measurements behind the fixes are public in the issues.

### Will this app become obsolete once Android ships its own on-device transcription?

Most likely, eventually, yes. If the operating system transcribed every voice message natively, in every language, inside every app, a third-party tool for the same job would lose its reason to exist, and that would be a good outcome. Until then there is plenty of gap left to fill: built-in transcription is still language-limited (WhatsApp's, for example, supports a fixed shortlist, four languages on Android, and a longer list on iPhone that depends on the iOS version), OS features do not let you pick a model or load a community fine-tune for your language, and several messengers ship nothing at all.
