package main

import (
	"time"

	"go.mau.fi/mautrix-gmessages/pkg/libgm"
)

// The library refreshes its token and updates cookies from Google's responses while it runs,
// but only in memory. Saving them keeps a restart from loading stale credentials (HTTP 401).

func saveAuthLogged(auth *libgm.AuthData, why string) {
	lg := logger()
	if err := saveAuth(auth); err != nil {
		lg.Warn().Err(err).Str("why", why).Msg("session save failed")
		return
	}
	lg.Info().Str("why", why).Msg("session saved")
}

// startAuthSaver saves the session every 10 minutes, picking up cookie updates that fire no event.
func startAuthSaver(auth *libgm.AuthData) {
	go func() {
		for range time.Tick(10 * time.Minute) {
			saveAuthLogged(auth, "periodic")
		}
	}()
}
