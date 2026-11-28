# Third-party notices

Claude Phone is MIT licensed (see `LICENSE`; the bridge in `bridge/` is AGPL-3.0). The Android app
bundles the components below. Their full licence texts ship inside the APK under
`assets/licenses/` and are kept in `app/src/main/assets/licenses/`.

| Component | Used for | Licence | Copyright |
|---|---|---|---|
| Smart Turn v3.2 (`smart-turn-v3.2-cpu.onnx`, from huggingface.co/pipecat-ai/smart-turn-v3) | Deciding when the user has finished talking | BSD-2-Clause | Copyright (c) 2024–2025, Daily |
| Whisper Tiny encoder (the backbone inside Smart Turn) | Same model | MIT | Copyright (c) 2022 OpenAI |
| ONNX Runtime for Android 1.32.0 (`com.microsoft.onnxruntime:onnxruntime-android`) | Running the Smart Turn model | MIT, plus the components in its ThirdPartyNotices | Copyright (c) Microsoft Corporation |

Files in `app/src/main/assets/licenses/`:

- `smart-turn-LICENSE.txt`: BSD-2-Clause text from github.com/pipecat-ai/smart-turn
- `whisper-LICENSE.txt`: MIT text from github.com/openai/whisper
- `onnxruntime-LICENSE.txt` and `onnxruntime-ThirdPartyNotices.txt`: as shipped in the ONNX Runtime
  1.32.0 Python package (the Android package carries no licence files of its own)

ONNX Runtime's Android package sends usage telemetry to Microsoft by default. Claude Phone removes
its telemetry startup provider in `AndroidManifest.xml` and calls `setTelemetry(false)`, so nothing
is sent.
