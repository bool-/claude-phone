package main

import (
	"context"
	"net/http"
	"os"
	"strings"
	"sync"
	"time"

	"go.mau.fi/mautrix-gmessages/pkg/libgm"
	"go.mau.fi/mautrix-gmessages/pkg/libgm/events"
)

// The watchdog keeps the bridge connected without a human when it can:
//   - every minute it drops blank cookies (Google "deletes" a cookie by setting it empty, the
//     library stores the blank value, and sending it gets a 401);
//   - when the connection is down it reconnects, backing off from 1 to 15 minutes;
//   - when Google keeps rejecting the session (401), it reports needs_repair on /health, since
//     only a new pairing fixes that.

var wd struct {
	sync.Mutex
	lastErr     string
	downSince   time.Time
	attempts    int
	needsRepair bool
}

// watchdogEvent records what the library reports about the connection.
func watchdogEvent(evt any) {
	wd.Lock()
	defer wd.Unlock()
	switch e := evt.(type) {
	case *events.ListenFatalError:
		wd.lastErr = errText(e.Error)
	case *events.ListenTemporaryError:
		wd.lastErr = errText(e.Error)
	case *events.GaiaLoggedOut:
		wd.lastErr = "Google signed the bridge out"
		wd.needsRepair = true
	case *events.ListenRecovered, *events.AuthTokenRefreshed:
		wd.lastErr, wd.attempts, wd.needsRepair, wd.downSince = "", 0, false, time.Time{}
	}
}

func errText(err error) string {
	if err == nil {
		return ""
	}
	s := err.Error()
	if len(s) > 160 {
		s = s[:160]
	}
	return s
}

func rejected(s string) bool {
	return strings.Contains(s, "401") || strings.Contains(s, "SESSION_COOKIE_INVALID") || strings.Contains(s, "invalid authentication")
}

// scrubBlankCookies removes cookies Google has cleared, so they aren't sent back blank.
func scrubBlankCookies(auth *libgm.AuthData) []string {
	auth.CookiesLock.Lock()
	defer auth.CookiesLock.Unlock()
	var removed []string
	for k, v := range auth.Cookies {
		if v == "" {
			delete(auth.Cookies, k)
			removed = append(removed, k)
		}
	}
	return removed
}

func startWatchdog(client *libgm.Client, auth *libgm.AuthData) {
	go func() {
		backoff := time.Minute
		var lastTry time.Time
		for range time.Tick(time.Minute) {
			lg := logger()
			if removed := scrubBlankCookies(auth); len(removed) > 0 {
				lg.Warn().Strs("cookies", removed).Msg("removed blank cookies")
				saveAuthLogged(auth, "blank cookies removed")
			}
			if client.IsConnected() {
				wd.Lock()
				if !wd.downSince.IsZero() {
					lg.Info().Dur("was_down", time.Since(wd.downSince)).Msg("connection back")
				}
				wd.downSince, wd.attempts, wd.needsRepair = time.Time{}, 0, false
				wd.Unlock()
				backoff = time.Minute
				continue
			}
			wd.Lock()
			if wd.downSince.IsZero() {
				wd.downSince = time.Now()
			}
			wd.Unlock()
			if time.Since(lastTry) < backoff {
				continue
			}
			lastTry = time.Now()
			// The long poll must outlive this call, like the first Connect.
			err := client.Reconnect(context.Background())
			wd.Lock()
			wd.attempts++
			if err != nil {
				wd.lastErr = errText(err)
			}
			if wd.attempts >= 3 && rejected(wd.lastErr) {
				wd.needsRepair = true
			}
			attempts, needs := wd.attempts, wd.needsRepair
			wd.Unlock()
			lg.Info().Int("attempt", attempts).Bool("needs_repair", needs).AnErr("error", err).Msg("reconnect tried")
			if backoff < 15*time.Minute {
				backoff *= 2
			}
		}
	}()
}

// startHealthPings tells a healthchecks check how the bridge is doing, every 5 minutes: a plain
// ping while connected, /fail when Google has rejected the session (needs a re-pair), and nothing
// while it is reconnecting on its own, so a long outage also alerts when pings stop. Off when
// HEALTHCHECK_URL is unset.
func startHealthPings(client *libgm.Client) {
	url := strings.TrimRight(os.Getenv("HEALTHCHECK_URL"), "/")
	if url == "" {
		return
	}
	hc := &http.Client{Timeout: 10 * time.Second}
	go func() {
		for ; ; time.Sleep(5 * time.Minute) {
			wd.Lock()
			needs := wd.needsRepair
			wd.Unlock()
			target := ""
			switch {
			case client.IsConnected():
				target = url
			case needs:
				target = url + "/fail"
			default:
				continue
			}
			if resp, err := hc.Get(target); err == nil {
				resp.Body.Close()
			}
		}
	}()
}

// healthStatus is what GET /health returns. No secrets: connection state and a short error.
func healthStatus(client *libgm.Client) map[string]any {
	wd.Lock()
	defer wd.Unlock()
	out := map[string]any{"connected": client.IsConnected(), "needs_repair": wd.needsRepair}
	if !wd.downSince.IsZero() {
		out["down_since"] = wd.downSince.UTC().Format(time.RFC3339)
	}
	if wd.lastErr != "" && !client.IsConnected() {
		out["last_error"] = wd.lastErr
	}
	return out
}
