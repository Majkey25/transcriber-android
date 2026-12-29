# Changelog

## 0.3.10 - 2026-12-29

### Changed

- Reopening a local folder now checks up to 256 recording receipts at a time.
  The queue rechecks each missing recording before adding work to avoid duplicates.

## 0.3.9 - 2026-12-28

### Changed

- Local transcription now allocates each 25-second audio buffer only when decoded audio arrives. This avoids unused buffers during decoder setup and at the end of a full chunk.

## 0.3.8 - 2026-12-12

### Fixed

- Reject incomplete cloud transcripts and partial folder scans.
- Ask for confirmation again if a recording was renamed before a manual upload.
- Keep saved versions available when a retry fails and explain how to restore lost folder access.
- Match jobs to recordings in one pass so large recording lists refresh faster.

## 0.3.7 - 2026-10-23

### Fixed

- Persist bounded automatic-admission history before enqueueing so metadata changes and pruned jobs cannot trigger repeated processing of the same recording URI/profile.
- Baseline the first legacy folder inventory conservatively, preserve existing transcripts, and require explicit confirmation for manual cloud uploads.
- Show actionable unqueued states and distinct history-capacity or storage errors without silently resetting admission protection.

## 0.3.6 - 2026-10-23

### Fixed

- Isolate local audio acquisition and recognition in a private process with independent deadline, cancellation, and client-death termination.
- Copy provider audio once with declared and actual byte limits, preserve asset offsets, and use the same private snapshot for both recognition passes.
- Transfer bounded results through private staging files and preserve final transcript storage in the worker process.

## 0.3.5 - 2026-10-23

### Fixed

- Bound each local transcription to 24 hours of decoded audio, 4 GiB of decoder input, and six hours of elapsed time across both recognition passes.
- Check limits before consuming audio and after native calls return, without saving partial transcripts when a limit is exceeded.

## 0.3.4 - 2026-10-22

### Fixed

- Bound waiting and running transcription jobs to 10,000 across both queues, including jobs queued by older versions.
- Explain when the queue is full without losing existing jobs, transcripts, or settings.

## 0.3.3 - 2026-10-22

### Fixed

- Bound model downloads, folder inventories, recording metadata, and PCM dimensions before writing or allocating data.
- Cancel cloud network calls when consent is revoked and enforce a 30-minute job deadline, with separate best-effort Gemini cleanup.
- Exclude app data from every supported backup and device-transfer domain.
- Stop local decoding at cancellation checkpoints and coalesce active jobs for the same recording URI and profile.
- Bound transcript output and retained storage without deleting existing history; reject work when capacity is unavailable.

## 0.3.2 - 2026-10-05

### Changed

- Scan saved transcript filenames once per recording-list update instead of once for every row, while retaining profile checks and fresh results after writes or deletions.

## 0.3.0 - 2026-08-24

### Added

- Select a one-off transcript language from a recording's detail menu.

### Changed

- Defaulted fresh installs to Local Smart with automatic language detection.
- Routed detected Czech and French to Omnilingual 300M; other languages keep Whisper Small.

## 0.2.1 - 2026-08-22

### Changed

- Defaulted fresh installs to Local Whisper Small with Czech and no API key.
- Kept every cloud model available as an optional Settings choice.

### Fixed

- Kept the legacy Groq transcript mapping independent from the default profile.

## 0.2.0 - 2026-08-22

### Added

- Select the transcription model and spoken language in **Settings**.
- Use Groq, Gemini, OpenAI, xAI, or the local Whisper Small model.
- Store and compare separate transcripts for each model and language.
- Use OpenAI GPT Transcribe for high-accuracy recorded-audio transcription.

### Changed

- Renamed the app to Transcriber and changed all user interface text to English.
- Kept the Android package name so upgrades retain existing app data.
- Encrypted provider API keys with Android Keystore.
- Processed local and cloud jobs in separate sequential WorkManager queues.

### Fixed

- Stopped model and language changes from queuing intermediate selections.
- Loaded saved cloud credentials before the cold-start recording scan.
- Kept existing transcripts available when another model fails.
- Preserved legacy 0.1.0 transcript files.

## 0.1.0 - 2026-08-20

- Added folder selection, M4A discovery, local Czech transcription, and transcript reading.
