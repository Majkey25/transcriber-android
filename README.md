# Transcriber

A small Android app that turns Samsung Voice Recorder M4A files into readable
transcripts. The UI is English. The speech language and transcription model are
selected independently in Settings.

## How it works

For an offline session, finish the first local model download while connected. Then select **Local Smart** and try one short recording before queuing the rest.

```mermaid
flowchart TD
    File["M4A in selected folder"] --> Queue["Sequential job queue"]
    Queue --> Model{"Selected model"}
    Model -->|Local Smart| Local["On-device recognition"]
    Model -->|Cloud| Remote["Selected provider API"]
    Local --> Version["Transcript for model and language"]
    Remote --> Version
```

A cloud job needs the selected provider’s key and an upload within that provider’s limit. [TranscriptionWorker](app/src/main/java/cz/majkey/prepis/TranscriptionWorker.kt) coordinates jobs. [LocalTranscriptionClient](app/src/main/java/cz/majkey/prepis/LocalTranscriptionClient.kt) handles the on-device path.

1. Choose the recordings folder once with the Android system picker.
2. Select a model and language in Settings.
3. Add the selected provider's API key, unless using the local model.
4. New recordings run sequentially and appear newest first.
5. Open a recording to read, copy, or compare model/language versions.

The default is Local Smart with automatic language detection. The first local job
downloads about 741 MB of verified model files; later jobs work offline without an
API key. Cloud models remain optional in Settings. The app enforces provider-specific
upload limits; API quotas and charges depend on your provider account.

## Models

| Provider | Models | Notes |
| --- | --- | --- |
| Groq | Whisper Large V3, Large V3 Turbo | Quotas and charges depend on your API account |
| Google | Gemini 3.7 Flash, Gemini 3.6 Flash | Multimodal transcription with prompt-based formatting |
| OpenAI | GPT Transcribe, GPT-4o Transcribe, GPT-4o Mini Transcribe, Whisper-1 | Paid API |
| xAI | Speech to Text | Paid API; Czech text formatting is supported |
| Local | Smart routing: Omnilingual 300M for Czech/French, Whisper Small for other languages | Private/offline after about 741 MB |

Supported language settings are auto-detect, Czech, English, Slovak, German,
Polish, Ukrainian, Russian, French, Spanish, Italian, Portuguese, Dutch, and
Hungarian. xAI choices are limited to the language hints documented by xAI.

Provider references:

- [Groq Speech to Text](https://console.groq.com/docs/speech-to-text)
- [Gemini audio understanding](https://ai.google.dev/gemini-api/docs/audio)
- [OpenAI file transcription](https://developers.openai.com/api/docs/guides/speech-to-text)
- [xAI Speech to Text](https://docs.x.ai/developers/model-capabilities/audio/speech-to-text)

## Privacy and storage

[Privacy policy, terms and data deletion](https://majkey25.github.io/transcriber-android/)
are also available from the folder picker screen and Settings.
Version 0.3.1 requires explicit automatic cloud-upload consent, blocks older queued
jobs without consent, and keeps single-recording approval separate.

- Local transcription does not upload recordings. Initial model downloads contact Hugging Face.
- Cloud audio goes only to the model selected by the user.
- API keys are encrypted at rest with Android Keystore and never enter source
  code, logs, WorkManager input, backups, or prompts.
- A native mobile app cannot make a user-supplied provider key impossible to
  extract on a compromised device. Use limited personal keys and rotate them if
  the device is lost.
- Transcripts are private UTF-8 files excluded from backup. Each model/language
  profile has its own result, and legacy 0.1.0 transcripts remain readable.
- The app has no account, analytics, advertising, or custom backend.

## Stack

- Kotlin + Jetpack Compose + Material 3
- Android Storage Access Framework
- WorkManager for durable sequential local and cloud queues
- Android MediaExtractor/MediaCodec for M4A
- [sherpa-onnx 1.13.8](https://github.com/k2-fsa/sherpa-onnx/releases/tag/v1.13.8)
- Pinned, SHA-256-verified Whisper Small multilingual INT8 model

The Android package remains `cz.majkey.prepis` so upgrades keep the selected
folder, encrypted keys, downloaded model, and transcripts.

See the [measured accuracy benchmark](docs/ACCURACY.md) for Czech fixture results
and the 98% target status.

## Build

Requires JDK 17 and Android SDK 37.

```powershell
.\gradlew.bat testDebugUnitTest lintDebug assembleDebug
```

The APK is written to `app/build/outputs/apk/debug/app-debug.apk`.

## Current limits

- Direct `.m4a` files only; subfolders are not scanned.
- Folders are limited to 10,000 direct entries, recording names to 512 characters,
  and document URIs to 2,048 characters. Oversized inventories are rejected before queueing.
- Local PCM input is limited to 192 kHz and 32 channels before allocating audio chunks.
- Local audio acquisition and recognition run in a private process that terminates on
  deadline, cancellation or client death, including blocked provider and native calls.
  A bounded private snapshot is shared across recognition passes; staging is reused only
  after confirmed Binder death. This process shares the app UID and is not an RCE sandbox.
- Only one queued or running job is admitted for each recording URI and model/language
  profile. Automatic admission also saves a permanent receipt for that exact URI/profile
  before enqueueing. Metadata changes, completed or failed jobs, and WorkManager pruning
  do not permit another automatic attempt. Tap an unqueued recording to retry manually;
  manual cloud uploads require confirmation. Transcript files remain specific to the
  original URI, size, modification time, model and language; changed metadata never reuses old text.
- Admission history holds at most 10,000 URI/profile entries, without eviction or automatic
  reset. Existing identities can be retried at capacity; new ones are rejected. Read/write
  failures stop admission with a separate error. Replacing an API key only triggers a normal
  automatic folder refresh, not a retry of previously admitted recordings.
- On upgrade, a saved folder or existing transcript files require a conservative first-scan
  baseline: every visible recording URI is marked as known for all profiles. Existing jobs
  and transcripts stay intact, while missing transcripts need manual action. Recordings
  first appearing after that inventory remain eligible for automatic admission. Old hashed
  transcript filenames cannot recover source URIs; absent recordings and a provider that
  presents the same content under a new URI cannot be linked to that baseline. Clearing app
  data or reinstalling also removes this history; this is not provider identity authentication.
- The local and cloud queues share a limit of 10,000 waiting or running jobs, including
  jobs queued by older versions. A full queue shows a message; retry or reopen the app
  after jobs finish to add the remaining recordings. This is not a lifetime processing or cost limit.
- New transcripts are limited to 1 MiB of UTF-8 text each, with at most 10,000 files
  and 256 MiB of retained transcript text. Local recognition stops with an explicit error
  before accumulated text exceeds its limit; audio duration itself is not capped.
  Jobs require room for a 1 MiB result before starting transcription, and writes recheck
  the shared storage budget. These are operational limits, not a device-memory guarantee.
  Existing transcripts are never removed to make room, including older over-limit data.
- Cloud files above the provider-safe direct-upload limit are rejected instead of
  being split into multiple billable requests.
- A cloud job has a 30-minute network deadline across upload, processing, and response.
  Expiration disconnects the active request and requires a manual retry.
- Revoking cloud consent cancels active network calls. Gemini cleanup gets a separate
  30-second deadline after cancellation or timeout; deletion remains best effort.
- The local model is less accurate than the recommended cloud model.
- No audio player or speaker diarization UI.
- Speech recognition is probabilistic. Verify important transcripts against the
  recording.
- Native builds include `arm64-v8a` and `x86_64`.

Source code is MIT licensed. Provider services, sherpa-onnx, and the model use
their own terms.

## Contributing

Anyone can contribute. See [Contributing](CONTRIBUTING.md) for the fork-and-PR process and how to check your change.
