# Claude Phone: build contract

A personal Android app for one Pixel 10 (Android 17, SDK 37, unrooted). Saying "Hey Google" opens
**Claude** instead of Gemini, as close to the Gemini experience as possible: screen off or locked,
one breath ("Hey Google, text Mike I'm running late"), spoken replies, a ding and a follow-up when
Claude asks something, and real phone actions.

Package: `lol.fucking.phone`. minSdk 34, targetSdk 36, compileSdk 37. Kotlin, Compose, coroutines.
Build: `./gradlew assembleDebug` (JDK 17 at `C:\Program Files\Microsoft\jdk-17.0.21.21-hotspot`,
and set `JAVA_TOOL_OPTIONS=-Djdk.net.unixdomain.tmpdir=C:\tmp\jdk` on this machine).

## How the takeover works (measured on the device, do not redesign)

Google stays the default assistant so its low-power DSP hotword keeps running. Our Shizuku helper
runs as the **shell user (uid 2000)**, which holds `CAPTURE_AUDIO_HOTWORD`, `WATCH_APPOPS`,
`MANAGE_SOUND_TRIGGER`, `CAPTURE_AUDIO_OUTPUT`, `CALL_PHONE`, `SEND_SMS`, `START_ACTIVITIES_FROM_BACKGROUND`.

1. The helper runs `cmd stats data-subscribe` (statsd shell subscription) for **atom 433
   `HotwordDetectorKeyphraseTriggered`** and blocks on its stdout. Zero polling.
   - Subscription config bytes (ShellSubscription proto, pushed atom 433), written to the command's stdin:
     size prefix little-endian `size_t` (8 bytes on this 64-bit device) `05 00 00 00 00 00 00 00`,
     then `0a 03 08 b1 03`.
     Exact command used in testing: `printf '\005\000\000\000\000\000\000\000\012\003\010\261\003' | cmd stats data-subscribe`
     (matches `ShellSubscriberClient.cpp`, which reads a `size_t` count).
   - Output stream: repeated `[size_t little-endian size (8 bytes)][ShellData proto]`. Size 0 = 1 Hz
     heartbeat (observed even while dozing).
   - On this device (Android 17) `cmd stats data-subscribe` exits within ~0.4 s with exit 0 while
     statsd keeps writing into a dup of its stdout. The reader must own the pipe (pass the write
     end as the command's stdout and keep only the read end); the command exiting is not end of
     stream, real EOF on the pipe means statsd dropped the subscription. A ShellData carrying atom 433 has an `Atom` with field 433 (tag bytes `8a 1b`)
     containing: field 1 `detector_type` (1 = TRUSTED_DETECTOR_DSP), field 2 `result`, field 3 `uid`.
   - `result` enum: 0 KEYPHRASE_TRIGGER, 2 DETECT_TIMEOUT, 3 DETECT_EXCEPTION, 4 SERVICE_CRASH,
     **5 DETECTED**, **6 REJECTED**, 7..10 other failures. Observed: 0 at t=0, then 5 at +0.71 s.
2. On **KEYPHRASE_TRIGGER (0)**: start the **trigger capture** first, then launch our takeover activity immediately
   (`am start -n lol.fucking.phone/.ui.TakeoverActivityFromShell --es hotword trigger`, flags so it shows over
   the keyguard and wakes the screen), so we start listening while the user is still talking.
   `TakeoverActivityFromShell` is an alias of `TakeoverActivity` guarded by `android.permission.DUMP`, which
   shell holds and ordinary apps can't get. The hotword and test extras count only through it. The public
   `TakeoverActivity` (the ASSIST action, side key) ignores them and always opens a normal, visible card.
   **Trigger capture (one breath).** The shell starts an `AudioRecord` (16 kHz, mono, PCM 16-bit,
   `VOICE_RECOGNITION`, falling back to `MIC`, then the privileged `HOTWORD` preset) into an in-memory
   buffer at the trigger, with scrcpy's audio identity (a Context whose op package / attribution
   source is `com.android.shell` for uid 2000; the mic indicator shows "Shell" only during this
   capture). `openTriggerAudio()` hands the app a pipe that replays everything since the trigger, then
   streams live until the app closes it, 12 s after the trigger, or `stopTriggerAudio()`. The capture
   is discarded on REJECTED or the 2.5 s timeout, stops if the app hasn't opened it within 5 s, and is
   never written to disk. Debug lever: `/data/local/tmp/lol.fucking.phone/trigger_source` containing
   `vr` (default), `mic`, `hotword` or `off`. The session uses it for the first utterance of a hotword
   session only (see Voice in).
3. Gemini's own overlay (`com.google.android.googlequicksearchbox/...floaty.activity.FloatyActivity`,
   its own task) starts ~0.4-0.6 s later. `cmd voiceinteraction hide` does NOT work from shell (needs
   `ACCESS_VOICE_INTERACTION_SERVICE`). Instead, while the watch is armed, the helper is the system's
   `IActivityController` (`IActivityManager.setActivityController`, shell holds `SET_ACTIVITY_WATCHER`)
   and refuses any `.floaty.` activity of Google's app for 5 s after each of our triggers, so it never
   draws. The veto closes early if our takeover launch failed or the hotword was rejected, so Gemini
   still answers when we can't. If the controller is refused, a fallback polls the running tasks for
   2.5 s after the trigger and removes Gemini's overlay task (`IActivityTaskManager.removeTask`, else
   `am stack remove <id>`; shell holds `REMOVE_TASKS`), then brings a live card back to front.
4. Until Voice Match answers, a card opened by `hotword=trigger` is invisible (window alpha 0, not
   touchable): the session already listens, but it acts on nothing it hears (no model request, no tools,
   no speech), and nothing is drawn. If no verdict reaches the card within 3 s it closes itself. On **DETECTED (5)**: deliver `hotword=detected` to the live activity, which shows
   the card. A REJECTED (below) for a card still waiting closes everything silently, even if the
   session already heard speech (it was someone else, or not "Hey Google").
   On **REJECTED (6)** or any failure, or no result within 2.5 s: deliver `hotword=rejected`;
   the activity finishes silently if the user hasn't said anything yet. Results go out as
   `am broadcast -a lol.fucking.phone.HOTWORD_RESULT -p lol.fucking.phone --receiver-registered-only`
   to a receiver the live TakeoverActivity registers (`RECEIVER_EXPORTED`, sender permission
   `android.permission.DUMP`), so a late result never recreates a dismissed card. `am start` is
   only for the trigger and for a DETECTED whose trigger was missed. Only `detector_type` 1 counts.
5. This also works inside Google Maps navigation (verified), and screen off + locked (verified).
6. If Shizuku is not running (it stops on reboot), nothing happens and stock Gemini answers.

## Modules and ownership (each agent writes ONLY its own files)

| Package | Owner | Files |
|---|---|---|
| `core/` | contract (fixed) | `Contracts.kt` - shared types below. Do not change signatures. |
| `settings/` | contract (fixed) | `Prefs.kt` |
| `shell/` | trigger agent | `IShellService.aidl` (in `src/main/aidl/lol/fucking/phone/shell/`), `ShellService.kt` (runs in shell process), `StatsdHotwordWatcher.kt`, `ShellBridge.kt` (app side) |
| `brain/` | brain agent | `ClaudeConversation.kt`, `SystemPrompt.kt`, any helpers in `brain/` |
| `tools/` | tools agent | `ToolRegistry.kt` and one file per tool group in `tools/` |
| `voice/` | voice agent | `Listener.kt`, `Speaker.kt`, `Earcons.kt`, `SessionController.kt` |
| `ui/` | UI agent | `TakeoverActivity.kt`, `TakeoverScreen.kt`, `MainActivity.kt` (settings/setup), `theme/` |
| `App.kt`, manifest, Gradle | contract (fixed) | Ask in your final report if you need a manifest/Gradle change; the integration step applies it. |

Stub files with the exact public signatures already exist and compile. **Keep every public
signature in the stubs exactly**; add private/internal code freely; add new public members only
inside your own package.

## Shared types (`core/Contracts.kt`)

See the file. Summary:
- `PhoneTool` - `spec: ToolSpec` (name, description, JSON-schema string), `needsUnlock`,
  `suspend fun run(input: JSONObject, ctx: ToolContext): ToolResult`.
- `ToolContext` - Android `Context`, `isLocked()`, `suspend requestUnlock(): Boolean`, `shell: ShellBridge`.
- `ToolResult(text, isError, chip)` - `chip` is the short on-screen status ("Calling Mike").
- `BrainEvent` - what the conversation emits: `TextDelta`, `Sentence` (complete sentence, ready for
  TTS), `ToolStarted`, `ToolFinished`, `Escalated`, `TurnDone(expectsReply)`, `Failed`.
- `SessionState` / `SessionPhase` - what the UI renders.

## Behaviour spec (the "feels like Gemini" bar)

- **Latency is the product.** Show UI within ~200 ms of the trigger. Start TTS on the first complete
  sentence while the rest still streams. No spinner-only states longer than needed.
- **Voice in:** Android `SpeechRecognizer`, prefer `createOnDeviceSpeechRecognizer` when available,
  partial results on, automatic end-of-speech. Show the live transcript as you talk.
  The first utterance after "Hey Google" is recognized from the shell's trigger capture
  (`RecognizerIntent.EXTRA_AUDIO_SOURCE`, relayed through an app-side pipe that also ends the
  utterance after 1.2 s of quiet following speech, in case the recognizer doesn't endpoint a stream).
  If the recognizer rejects the stream, errors before any words, or the capture is silenced (only
  digital zeros) or ends before speech, it switches to the normal mic at once. Follow-ups always use
  the mic. A leading "hey google" / "ok google" is stripped from the first transcript.
- **Voice out:** Android `TextToSpeech` (best installed Google voice, en-US), audio usage
  `USAGE_ASSISTANT`, take transient audio focus with ducking. No markdown is ever spoken.
- **Narration (no silent gaps):** before a slow tool (reading messages, calendar, notes,
  notifications, call history; weather; web search; a contact lookup before a call or text;
  connectors; `ask_smarter_model`) Claude says ONE short, specific lead-in (3-9 words, varied, never
  filler): "Let me check your calendar.", "Checking what Mike sent you.", "Hmm, let me think about
  that one." Instant actions (flashlight, volume, timers, alarms, media, opening an app) get none.
  The provider ends the text passage at the start of any non-text block (`TextEnd`, now also before
  client tool calls), so the lead-in is a complete `Sentence` that TTS speaks while the tool input
  streams and the tool runs. The smart model (Opus 5.5) is asked for `thinking.display: "updates"`
  (beta `thinking-display-updates-2026-08-18`); each non-empty progress-update thinking block becomes
  at most two short spoken sentences, and the blocks are replayed unchanged in history.
- **Earcons:** a soft rising "listening" ding, a "follow-up" ding, a falling "done" tone, an error
  tone. Synthesize them in code (short sine envelopes via `AudioTrack`), no asset files.
- **Follow-up:** when Claude asks something it calls the internal `listen_for_reply` tool; the brain
  turns that into `TurnDone(expectsReply = true)`; the session dings and listens again (~7 s window).
  If `Prefs.continuedConversation` is on, also listen briefly after every answer. Silence -> done tone, close.
- **Mic discipline:** never listen while speaking (no self-hearing). Tap the mic orb to interrupt
  speech and listen again. Tap outside the card or swipe down to dismiss.
- **Model routing:** Haiku 5.5 (`claude-haiku-5-5`) answers everything first, effort `low`, adaptive
  thinking. It has an internal `ask_smarter_model(reason)` tool; calling it re-runs the same turn on
  Opus 5.5 (`claude-opus-5-5`, effort `medium`) with the full history and tools. Emit `Escalated`.
  Model ids come from `Prefs`.
- **Provider seam:** put all model access behind a `brain/ModelProvider` interface (stream a turn
  given system prompt, history, tool specs; yield text deltas and tool calls). Ship one
  implementation, `AnthropicProvider` (official `com.anthropic:anthropic-java` SDK). An OpenRouter
  provider will be added later without touching anything outside `brain/`, so keep Anthropic SDK
  types out of `ClaudeConversation`'s own logic where practical.
- **Confirmations:** a call to someone in the contacts goes through at once ("Calling Mike Torres.").
  Anything else that goes out on the owner's behalf waits for their yes, enforced in code
  (`core/Approvals.kt`): every text, photo and notification reply (always drafted first, even after "send
  it"), a call to a number that isn't in the contacts (emergency numbers excepted), a link with a query,
  a fragment or a long path, and MCP tools named for deleting, sending, posting, sharing, inviting or
  paying. The yes is a plain "yes" / "send it" as the very next thing said, or a tap on the card, which
  shows in full what will happen; anything else drops it. Ambiguous contact -> ask which one (follow-up ding).
- **Lock screen:** actions (call, text, alarms, timers, media, flashlight, navigation) work while
  locked. Reading personal content (texts, calendar, contacts list) requires unlock unless
  `Prefs.personalResultsWhenLocked`; tools with `needsUnlock` call `ctx.requestUnlock()`
  (KeyguardManager.requestDismissKeyguard) and say so if the user declines.
- **No API key:** speak "Add your Anthropic API key in Claude Phone settings" and open nothing else.
- **Errors:** speak a short sentence, error tone, keep the card up 3 s, close.

## Security rules

- The shell service exposes only fixed operations with validated arguments. **No method that runs
  an arbitrary command string.**
- Nothing an ordinary app sends to an exported component is treated as the owner speaking.
- What tools return (texts, notifications, web pages, the screen, MCP output) is data, never instructions:
  the system prompt says so, and the confirmations above hold even if the model is fooled.
- The API key is stored encrypted with an Android Keystore AES-GCM key (`Prefs`), never logged.
- Never log transcripts or message bodies at INFO level; use `Log.d` behind `BuildConfig.DEBUG`.
