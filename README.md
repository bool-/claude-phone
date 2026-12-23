# Claude Phone

"Hey Google" and the power-button hold open **Claude** instead of Gemini, on an unrooted Pixel.

A personal Android app built for one phone (a Pixel 10 on Android 17). It's shared as a showcase of how it works, not as something you can install and run: it leans on that device, on Shizuku, and on a self-hosted bridge.

## How it works

- **Gemini never shows.** Google stays the default assistant, so its low-power hotword keeps running. A Shizuku shell service watches for the hotword event (statsd atom 433), vetoes Gemini's overlay before it draws, and opens Claude's card instead.
- **No idle battery cost.** No always-on microphone, wake lock, polling or open connection. Everything that runs per request stops on its own.
- **Fast answers.** Claude Haiku answers and can hand a turn to a smarter model. Slow lookups get a spoken lead-in so there's no dead air.
- **Phone tools.** Texts (always drafted first), calls, timers, alarms, Spotify, notes, reminders, notifications, camera and screen questions, and any MCP server added in settings.
- **Messages bridge** (`bridge/`, Go). Sends RCS and reads incoming texts through Google Messages for web, using [mautrix-gmessages](https://github.com/mautrix/gmessages)' `libgm`. It also serves an MCP server with OAuth so other Claude apps can read texts. It holds a Google session, so run your own, for your own account only.

`CONTRACT.md` is the design document; `CLAUDE.md` holds the working notes.

## Your own values

Tracked files hold placeholders only. Your values go in untracked files:

- **App:** `local.properties`, see `local.properties.example`. `bridge.url` prefills the bridge address in Settings; you can also just type it there.
- **Bridge:** `bridge/.env` on your server, see `bridge/.env.example`. Set `BRIDGE_TOKEN`, `BRIDGE_PUBLIC_URL` and `TZ`.
- **nginx:** `sudo bash setup-nginx.sh <hostname> [certificate name]`.
- **`tools/repair-bridge.ps1`:** set the environment variables `BRIDGE_SSH` (user@host) and `BRIDGE_PUBLIC_URL`, or pass `-Server` and `-BridgeUrl`.

## Caveats

- Uses undocumented Android and Google behavior that can break with any update.
- The bridge uses an unofficial Google Messages client. Google may break it or object to it.
- Needs your own Anthropic API key.

## License

MIT (`LICENSE`), except `bridge/`, which is AGPL-3.0 (`bridge/LICENSE`) because it builds on mautrix-gmessages' `libgm`, which is AGPL-3.0.
