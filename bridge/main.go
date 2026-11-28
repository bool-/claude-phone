// Bridge: a small HTTP service that sends texts and photos as RCS from your number, through
// Google Messages' web pairing (mautrix-gmessages' libgm). It runs on your server, holds the
// long-lived connection there, and Claude Phone calls it only when you confirm a send.
//
//	bridge pair   reads Google cookies as a JSON object on stdin, pairs, saves the session
//	bridge        serves HTTP on BRIDGE_ADDR (default 127.0.0.1:8088), bearer token BRIDGE_TOKEN
package main

import (
	"context"
	"crypto/subtle"
	"encoding/base64"
	"encoding/json"
	"fmt"
	"io"
	"net/http"
	"os"
	"path/filepath"
	"regexp"
	"sort"
	"sync"
	"strings"
	"time"

	"github.com/rs/zerolog"
	"go.mau.fi/mautrix-gmessages/pkg/libgm"
	"go.mau.fi/mautrix-gmessages/pkg/libgm/events"
	"go.mau.fi/mautrix-gmessages/pkg/libgm/gmproto"
	"go.mau.fi/util/exhttp"
)

const maxBody = 8 << 20 // a photo at phone size is well under this

func env(key, def string) string {
	if v := os.Getenv(key); v != "" {
		return v
	}
	return def
}

func authPath() string { return filepath.Join(env("BRIDGE_DATA", "/data"), "auth.json") }

func logger() zerolog.Logger {
	// Info level only: debug logs include raw message payloads.
	return zerolog.New(os.Stderr).Level(zerolog.InfoLevel).With().Timestamp().Logger()
}

func loadAuth() (*libgm.AuthData, error) {
	raw, err := os.ReadFile(authPath())
	if err != nil {
		return nil, err
	}
	auth := libgm.NewAuthData()
	if err := json.Unmarshal(raw, auth); err != nil {
		return nil, fmt.Errorf("session file unreadable: %w", err)
	}
	return auth, nil
}

func saveAuth(auth *libgm.AuthData) error {
	// No lock here: AuthData.MarshalJSON takes CookiesLock itself, and a nested RLock deadlocks the
	// whole client as soon as a writer (the blank-cookie scrub) is waiting: reads and the long poll froze.
	raw, err := json.Marshal(auth)
	if err != nil {
		return err
	}
	return os.WriteFile(authPath(), raw, 0o600)
}

// pair pairs with Google Messages. The cookies come in on stdin and are only kept in the session
// file, which only this process can read.
func pair() error {
	raw, err := io.ReadAll(os.Stdin)
	if err != nil {
		return err
	}
	cookies := parseCookies(string(raw))
	if len(cookies) == 0 {
		return fmt.Errorf("no cookies found: paste a cURL command, a Cookie header, or a JSON object")
	}
	// Keep exactly the cookies the official mautrix login uses. OSID is scoped to messages.google.com,
	// so a cURL copied from any other Google host lacks it, and that session dies within minutes.
	picked := map[string]string{}
	for _, k := range []string{"OSID", "SID", "HSID", "SSID", "APISID", "SAPISID", "__Secure-1PSIDTS"} {
		if v := cookies[k]; v != "" {
			picked[k] = v
		}
	}
	var missing []string
	for _, k := range []string{"OSID", "SID", "HSID", "SSID", "APISID", "SAPISID"} {
		if picked[k] == "" {
			missing = append(missing, k)
		}
	}
	if len(missing) > 0 {
		var found []string
		for k := range cookies {
			found = append(found, k)
		}
		sort.Strings(found)
		return fmt.Errorf("missing cookies %v (found only these names: %v): copy the cURL of a request to messages.google.com itself (for example the one named config), from a private window", missing, found)
	}
	cookies = picked
	fmt.Fprintf(os.Stderr, "read %d cookies, pairing...\n", len(cookies))
	auth := libgm.NewAuthData()
	auth.SetCookies(cookies)
	client := libgm.NewClient(auth, nil, logger(), exhttp.ClientSettings{})
	ctx, cancel := context.WithTimeout(context.Background(), 3*time.Minute)
	defer cancel()
	err = client.DoGaiaPairing(ctx, func(emoji string) {
		fmt.Println("EMOJI:", emoji)
		fmt.Println("Tap this emoji in Google Messages on your phone.")
	})
	if err != nil {
		return err
	}
	client.Disconnect()
	if err := saveAuth(auth); err != nil {
		return err
	}
	fmt.Println("paired; session saved")
	return nil
}

// parseCookies reads cookies from a copied cURL command, a Cookie header, or a JSON object.
func parseCookies(input string) map[string]string {
	text := strings.TrimSpace(input)
	// Chrome's "Copy as cURL (cmd)" escapes with carets (^"...^", ^%), which would glue the first
	// cookie onto the command text and lose it. Undo the escapes first.
	if strings.Contains(text, `^"`) {
		text = regexp.MustCompile(`(?s)\^(.)`).ReplaceAllString(text, "$1")
	}
	out := map[string]string{}
	if strings.HasPrefix(text, "{") {
		_ = json.Unmarshal([]byte(text), &out)
		return out
	}
	header := text
	// cURL: -H 'cookie: ...' / --header "Cookie: ..." / -b '...' / --cookie '...'
	if m := regexp.MustCompile(`(?i)(?:-H|--header)\s+['"]cookie:\s*([^'"]+)['"]`).FindStringSubmatch(text); m != nil {
		header = m[1]
	} else if m := regexp.MustCompile(`(?:-b|--cookie)\s+['"]([^'"]+)['"]`).FindStringSubmatch(text); m != nil {
		header = m[1]
	}
	for _, part := range strings.Split(header, ";") {
		if k, v, ok := strings.Cut(strings.TrimSpace(part), "="); ok && k != "" {
			out[k] = v
		}
	}
	return out
}

// requireToken wraps a handler so it needs the bearer token.
func requireToken(token string, next http.HandlerFunc) http.HandlerFunc {
	want := "Bearer " + token
	return func(w http.ResponseWriter, r *http.Request) {
		if subtle.ConstantTimeCompare([]byte(r.Header.Get("Authorization")), []byte(want)) != 1 {
			http.Error(w, "unauthorized", http.StatusUnauthorized)
			return
		}
		next(w, r)
	}
}

// conversationFor finds or creates the 1:1 conversation with a phone number.
func conversationFor(ctx context.Context, client *libgm.Client, phone string) (*gmproto.Conversation, error) {
	resp, err := client.GetOrCreateConversation(ctx, &gmproto.GetOrCreateConversationRequest{
		Numbers: []*gmproto.ContactNumber{{MysteriousInt: 2, Number: phone, Number2: phone}},
	})
	if err != nil {
		return nil, fmt.Errorf("get or create conversation: %w", err)
	}
	if resp.GetConversation() == nil {
		return nil, fmt.Errorf("no conversation returned for %s", phone)
	}
	return resp.GetConversation(), nil
}

// simFrom takes our participant ID and SIM from the conversation, as OpenMessage does.
func simFrom(conv *gmproto.Conversation) (string, *gmproto.SIMPayload) {
	var participant string
	var sim *gmproto.SIMPayload
	for _, p := range conv.GetParticipants() {
		if p.GetIsMe() {
			if id := p.GetID(); id != nil {
				participant = id.GetNumber()
			}
			sim = p.GetSimPayload()
			break
		}
	}
	if sim == nil {
		sim = conv.GetSimCard().GetSIMData().GetSIMPayload()
	}
	return participant, sim
}

// sims holds the phone's SIM cards, as the library reports them after connecting.
var sims struct {
	sync.RWMutex
	cards []*gmproto.SIMCard
}

func setSIMs(cards []*gmproto.SIMCard) {
	sims.Lock()
	sims.cards = cards
	sims.Unlock()
}

func allSIMs() []*gmproto.SIMCard {
	sims.RLock()
	defer sims.RUnlock()
	return sims.cards
}

// pickSIM finds the SIM whose phone number (digits) or carrier name matches the request.
func pickSIM(want string) *gmproto.SIMCard {
	want = strings.TrimSpace(want)
	if want == "" {
		return nil
	}
	digits := func(s string) string {
		var b strings.Builder
		for _, r := range s {
			if r >= '0' && r <= '9' {
				b.WriteRune(r)
			}
		}
		return b.String()
	}
	for _, c := range allSIMs() {
		d := c.GetSIMData()
		if d == nil {
			continue
		}
		if w := digits(want); w != "" && (digits(d.GetInternationalPhoneNumber()) == w || digits(d.GetFormattedPhoneNumber()) == w) {
			return c
		}
		if strings.EqualFold(d.GetCarrierName(), want) {
			return c
		}
	}
	return nil
}

func tmpID() string { return fmt.Sprintf("tmp_%d", time.Now().UnixNano()) }

type sendIn struct {
	Sim        string `json:"sim"`
	To         string `json:"to"`
	Text       string `json:"text"`
	JPEGBase64 string `json:"jpeg_base64"`
}

func writeJSON(w http.ResponseWriter, v any) {
	w.Header().Set("Content-Type", "application/json")
	_ = json.NewEncoder(w).Encode(v)
}

// send handles POST /send (text) and POST /send-photo (photo, optional caption in text).
func send(client *libgm.Client, photo bool) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		var in sendIn
		if err := json.NewDecoder(io.LimitReader(r.Body, maxBody)).Decode(&in); err != nil || in.To == "" {
			http.Error(w, "need to (and text, or jpeg_base64 for a photo)", http.StatusBadRequest)
			return
		}
		if photo && in.JPEGBase64 == "" || !photo && in.Text == "" {
			http.Error(w, "missing the message content", http.StatusBadRequest)
			return
		}
		ctx, cancel := context.WithTimeout(r.Context(), 60*time.Second)
		defer cancel()

		conv, err := conversationFor(ctx, client, in.To)
		if err != nil {
			http.Error(w, err.Error(), http.StatusBadGateway)
			return
		}
		participant, sim := simFrom(conv)
		if want := pickSIM(in.Sim); want != nil {
			sim = want.GetSIMData().GetSIMPayload()
			if pid := want.GetSIMParticipant().GetID(); pid != "" {
				participant = pid
			}
		} else if in.Sim != "" {
			http.Error(w, "no SIM matches \""+in.Sim+"\"", http.StatusBadRequest)
			return
		}
		id := tmpID()

		var payload *gmproto.SendMessageRequest
		if photo {
			data, err := base64.StdEncoding.DecodeString(in.JPEGBase64)
			if err != nil {
				http.Error(w, "jpeg_base64 is not valid base64", http.StatusBadRequest)
				return
			}
			media, err := client.UploadMedia(ctx, data, "photo.jpg", "image/jpeg")
			if err != nil {
				http.Error(w, "upload: "+err.Error(), http.StatusBadGateway)
				return
			}
			payload = mediaPayload(conv.GetConversationID(), media, participant, sim, id)
		} else {
			payload = textPayload(conv.GetConversationID(), in.Text, participant, sim, id)
		}
		kind := "text"
		if photo {
			kind = "photo"
		}
		if _, err := client.SendMessage(ctx, payload); err != nil {
			lg := logger()
			lg.Warn().Str("kind", kind).Str("sim_request_tail", tail4(in.Sim)).Str("to_tail", tail4(in.To)).Err(err).Msg("send failed")
			http.Error(w, "send: "+err.Error(), http.StatusBadGateway)
			return
		}
		lg := logger()
		lg.Info().Str("kind", kind).Str("sim_request_tail", tail4(in.Sim)).Bool("sim_matched", pickSIM(in.Sim) != nil).Str("to_tail", tail4(in.To)).Msg("sent via bridge")
		writeJSON(w, map[string]any{"accepted": true, "tmp_id": id})
	}
}

// tail4 keeps the last four digits of a number, for logs.
func tail4(s string) string {
	var b []rune
	for _, r := range s {
		if r >= '0' && r <= '9' {
			b = append(b, r)
		}
	}
	if len(b) > 4 {
		b = b[len(b)-4:]
	}
	return string(b)
}

func textPayload(convID, text, participant string, sim *gmproto.SIMPayload, id string) *gmproto.SendMessageRequest {
	return &gmproto.SendMessageRequest{
		ConversationID: convID,
		MessagePayload: &gmproto.MessagePayload{
			TmpID: id,
			MessageInfo: []*gmproto.MessageInfo{{
				Data: &gmproto.MessageInfo_MessageContent{MessageContent: &gmproto.MessageContent{Content: text}},
			}},
			ConversationID: convID,
			ParticipantID:  participant,
			TmpID2:         id,
		},
		SIMPayload: sim,
		TmpID:      id,
	}
}

func mediaPayload(convID string, media *gmproto.MediaContent, participant string, sim *gmproto.SIMPayload, id string) *gmproto.SendMessageRequest {
	return &gmproto.SendMessageRequest{
		ConversationID: convID,
		MessagePayload: &gmproto.MessagePayload{
			TmpID: id,
			MessageInfo: []*gmproto.MessageInfo{{
				Data: &gmproto.MessageInfo_MediaContent{MediaContent: media},
			}},
			ConversationID: convID,
			ParticipantID:  participant,
			TmpID2:         id,
		},
		SIMPayload: sim,
		TmpID:      id,
	}
}

func serve() error {
	token := os.Getenv("BRIDGE_TOKEN")
	if token == "" {
		return fmt.Errorf("BRIDGE_TOKEN is not set")
	}
	auth, err := loadAuth()
	if err != nil {
		return fmt.Errorf("not paired yet (run: bridge pair): %w", err)
	}
	client := libgm.NewClient(auth, nil, logger(), exhttp.ClientSettings{})
	setInboundClient(client)
	client.SetEventHandler(func(evt any) {
		watchdogEvent(evt)
		switch e := evt.(type) {
		case *gmproto.Conversation:
			noteConversation(e)
		case *libgm.WrappedMessage:
			noteMessage(e)
		case *events.ListenRecovered:
			invalidateConversations()
			go warmConversations()
		}
		if _, ok := evt.(*events.AuthTokenRefreshed); ok {
			go saveAuthLogged(auth, "token refreshed")
		}
		if st, ok := evt.(*gmproto.Settings); ok && st.GetSIMCards() != nil {
			setSIMs(st.GetSIMCards())
		}
	})
	// The connection (and its long-poll) must outlive this call, so it gets a context that never
	// expires. Cancelling it here would drop the link right after connecting.
	err = client.Connect(context.Background())
	if err != nil {
		return fmt.Errorf("connect to Google Messages: %w", err)
	}
	startAuthSaver(auth)
	startWatchdog(client, auth)
	startHealthPings(client)
	go warmConversations()

	mux := http.NewServeMux()
	mux.HandleFunc("GET /health", func(w http.ResponseWriter, r *http.Request) {
		writeJSON(w, healthStatus(client))
	})
	mux.HandleFunc("GET /sims", requireToken(token, func(w http.ResponseWriter, r *http.Request) {
		out := []map[string]any{}
		for _, c := range allSIMs() {
			d := c.GetSIMData()
			out = append(out, map[string]any{
				"carrier": d.GetCarrierName(),
				"number":  d.GetInternationalPhoneNumber(),
			})
		}
		writeJSON(w, out)
	}))
	mux.HandleFunc("GET /inbound", requireToken(token, inboundHandler))
	mux.HandleFunc("GET /media", requireToken(token, mediaHandler))
	oauth = newOAuth(env("BRIDGE_PUBLIC_URL", "https://bridge.example.com"), env("OAUTH_PASSWORD", token))
	oauth.routes(mux, token)
	mux.HandleFunc("/mcp", mcpAuth(token, oauth, mcpHandler(client)))
	mux.HandleFunc("POST /send", requireToken(token, send(client, false)))
	mux.HandleFunc("POST /send-photo", requireToken(token, send(client, true)))

	srv := &http.Server{
		Addr:              env("BRIDGE_ADDR", "127.0.0.1:8088"),
		Handler:           mux,
		ReadHeaderTimeout: 10 * time.Second,
	}
	return srv.ListenAndServe()
}

func main() {
	var err error
	if len(os.Args) > 1 && os.Args[1] == "pair" {
		err = pair()
	} else {
		err = serve()
	}
	if err != nil {
		fmt.Fprintln(os.Stderr, "bridge:", err)
		os.Exit(1)
	}
}
