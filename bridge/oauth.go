package main

// OAuth 2.1 for the MCP endpoint, so a claude.ai custom connector (which can't hold a static bearer
// token in its sign-in flow) can connect with a token of its own that the owner can revoke.
//
// One owner, one password: the consent page asks for OAUTH_PASSWORD (falls back to BRIDGE_TOKEN).
// Clients come either as a Client ID Metadata Document (client_id is an https URL we fetch) or by
// dynamic registration. Redirects are only allowed to Claude's callback hosts and loopback, so a
// stranger's client can't get a code sent to their own site even if the owner is tricked into
// approving. PKCE S256 is required. Tokens are opaque; only their SHA-256 is stored, in
// /data/oauth.json. OAuth tokens open /mcp only, never /send, /inbound or the admin routes.
//
//	GET  /.well-known/oauth-protected-resource[/mcp]   RFC 9728
//	GET  /.well-known/oauth-authorization-server        RFC 8414
//	POST /oauth/register                                RFC 7591
//	GET  /oauth/authorize, POST /oauth/authorize        consent page
//	POST /oauth/token                                   authorization_code, refresh_token
//	POST /oauth/revoke                                  RFC 7009
//	GET  /oauth/grants, POST /oauth/revoke-all          owner only (BRIDGE_TOKEN)
//	POST /oauth/arm                                     owner only: opens sign-in for 10 minutes
//
// Sign-in is closed by default: /oauth/register and /oauth/authorize answer 404 until the owner arms
// them with the bridge token. That keeps strangers from phishing the consent page, filling the client
// list or making the bridge fetch metadata. Refreshing an existing grant works at any time.

import (
	"context"
	"crypto/rand"
	"crypto/sha256"
	"crypto/subtle"
	"encoding/base64"
	"encoding/hex"
	"encoding/json"
	"errors"
	"fmt"
	"html/template"
	"io"
	"net"
	"net/http"
	"net/url"
	"os"
	"path/filepath"
	"strings"
	"sync"
	"syscall"
	"time"
)

const (
	codeTTL    = 5 * time.Minute
	accessTTL  = time.Hour
	refreshTTL = 60 * 24 * time.Hour
)

// Redirect hosts a client may use besides loopback. OAUTH_REDIRECT_HOSTS (comma separated) replaces it.
var defaultRedirectHosts = []string{"claude.ai", "claude.com"}

type oauthClient struct {
	ID           string    `json:"client_id"`
	Name         string    `json:"client_name"`
	RedirectURIs []string  `json:"redirect_uris"`
	Registered   time.Time `json:"registered"`
}

type oauthGrant struct {
	ID          string    `json:"id"`
	ClientID    string    `json:"client_id"`
	ClientName  string    `json:"client_name"`
	Created     time.Time `json:"created"`
	AccessHash  string    `json:"access_hash"`
	AccessExp   time.Time `json:"access_exp"`
	RefreshHash string    `json:"refresh_hash"`
	RefreshExp  time.Time `json:"refresh_exp"`
	LastUsed    time.Time `json:"last_used"`
}

type oauthCode struct {
	ClientID      string
	ClientName    string
	RedirectURI   string
	Challenge     string
	Exp           time.Time
}

type oauthState struct {
	mu      sync.Mutex
	path    string
	base    string // public origin, e.g. https://bridge.example.com
	pass    string
	hosts   []string
	Clients map[string]*oauthClient `json:"clients"`
	Grants  map[string]*oauthGrant  `json:"grants"`
	codes   map[string]*oauthCode   // by code hash, memory only
	cimd    map[string]cimdEntry    // fetched metadata documents, memory only
	fails   []time.Time             // recent wrong passwords
	armed   time.Time               // sign-in open until then
}

const (
	armFor       = 10 * time.Minute
	maxClients   = 50
	maxCIMD      = 20
	maxURILen    = 300
	callbackPath = "/api/mcp/auth_callback"
)

func (s *oauthState) isArmed() bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	return time.Now().Before(s.armed)
}

func (s *oauthState) arm(w http.ResponseWriter, r *http.Request) {
	s.mu.Lock()
	s.armed = time.Now().Add(armFor)
	until := s.armed.UTC()
	s.mu.Unlock()
	lg := logger()
	lg.Info().Msg("oauth: sign-in armed for 10 minutes")
	writeJSON(w, map[string]any{"armed_until": until})
}

// whenArmed answers 404 unless the owner armed sign-in recently.
func (s *oauthState) whenArmed(next http.HandlerFunc) http.HandlerFunc {
	return func(w http.ResponseWriter, r *http.Request) {
		if !s.isArmed() {
			http.NotFound(w, r)
			return
		}
		next(w, r)
	}
}

type cimdEntry struct {
	client  *oauthClient
	fetched time.Time
}

var oauth *oauthState

func newOAuth(base, pass string) *oauthState {
	s := &oauthState{
		path:    filepath.Join(env("BRIDGE_DATA", "/data"), "oauth.json"),
		base:    strings.TrimRight(base, "/"),
		pass:    pass,
		hosts:   defaultRedirectHosts,
		Clients: map[string]*oauthClient{},
		Grants:  map[string]*oauthGrant{},
		codes:   map[string]*oauthCode{},
		cimd:    map[string]cimdEntry{},
	}
	if h := strings.TrimSpace(os.Getenv("OAUTH_REDIRECT_HOSTS")); h != "" {
		s.hosts = nil
		for _, x := range strings.Split(h, ",") {
			if x = strings.ToLower(strings.TrimSpace(x)); x != "" {
				s.hosts = append(s.hosts, x)
			}
		}
	}
	if raw, err := os.ReadFile(s.path); err == nil {
		if err := json.Unmarshal(raw, s); err != nil {
			lg := logger()
			lg.Error().Err(err).Msg("oauth: oauth.json unreadable, starting with no grants")
		}
		if s.Clients == nil {
			s.Clients = map[string]*oauthClient{}
		}
		if s.Grants == nil {
			s.Grants = map[string]*oauthGrant{}
		}
	}
	return s
}

// save writes clients and grants. Caller holds mu.
func (s *oauthState) save() {
	now := time.Now()
	for id, g := range s.Grants {
		if now.After(g.RefreshExp) {
			delete(s.Grants, id)
		}
	}
	raw, err := json.MarshalIndent(s, "", "  ")
	if err == nil {
		tmp := s.path + ".tmp"
		if err = os.WriteFile(tmp, raw, 0o600); err == nil {
			err = os.Rename(tmp, s.path)
		}
	}
	if err != nil {
		lg := logger()
		lg.Error().Err(err).Msg("oauth: couldn't save oauth.json")
	}
}

func randToken(n int) string {
	b := make([]byte, n)
	if _, err := rand.Read(b); err != nil {
		panic(err)
	}
	return base64.RawURLEncoding.EncodeToString(b)
}

func hashToken(t string) string {
	h := sha256.Sum256([]byte(t))
	return hex.EncodeToString(h[:])
}

func (s *oauthState) resourceURL() string { return s.base + "/mcp" }

// ---- metadata ----

func (s *oauthState) protectedResource(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, map[string]any{
		"resource":                 s.resourceURL(),
		"authorization_servers":    []string{s.base},
		"bearer_methods_supported": []string{"header"},
		"resource_name":            "Google Messages bridge",
	})
}

func (s *oauthState) serverMetadata(w http.ResponseWriter, r *http.Request) {
	writeJSON(w, map[string]any{
		"issuer":                                s.base,
		"authorization_endpoint":                s.base + "/oauth/authorize",
		"token_endpoint":                        s.base + "/oauth/token",
		"registration_endpoint":                 s.base + "/oauth/register",
		"revocation_endpoint":                   s.base + "/oauth/revoke",
		"response_types_supported":              []string{"code"},
		"grant_types_supported":                 []string{"authorization_code", "refresh_token"},
		"code_challenge_methods_supported":      []string{"S256"},
		"token_endpoint_auth_methods_supported": []string{"none"},
		"client_id_metadata_document_supported": true,
	})
}

// challenge is the 401 for /mcp that points a client at the metadata.
func (s *oauthState) challenge(w http.ResponseWriter) {
	w.Header().Set("WWW-Authenticate", fmt.Sprintf(`Bearer resource_metadata="%s/.well-known/oauth-protected-resource/mcp"`, s.base))
	http.Error(w, "unauthorized", http.StatusUnauthorized)
}

// ---- redirect and client checks ----

func (s *oauthState) redirectAllowed(raw string) bool {
	u, err := url.Parse(raw)
	if err != nil || u.Fragment != "" || u.User != nil || u.Host == "" {
		return false
	}
	host := strings.ToLower(u.Hostname())
	if u.Scheme == "http" && (host == "localhost" || host == "127.0.0.1" || host == "::1") {
		return true
	}
	if u.Scheme != "https" || u.Port() != "" || u.Path != callbackPath || u.RawQuery != "" {
		return false
	}
	return s.trustedHost(host)
}

func (s *oauthState) trustedHost(host string) bool {
	for _, h := range s.hosts {
		if strings.EqualFold(host, h) {
			return true
		}
	}
	return false
}

// redirectMatches compares a requested redirect to a registered one. Loopback may differ in port (RFC 8252).
func redirectMatches(registered, requested string) bool {
	if registered == requested {
		return true
	}
	a, err1 := url.Parse(registered)
	b, err2 := url.Parse(requested)
	if err1 != nil || err2 != nil {
		return false
	}
	loop := func(h string) bool { return h == "localhost" || h == "127.0.0.1" || h == "::1" }
	return a.Scheme == "http" && b.Scheme == "http" && loop(a.Hostname()) && a.Hostname() == b.Hostname() &&
		a.Path == b.Path && a.RawQuery == b.RawQuery
}

var errUnknownClient = errors.New("unknown client")

// client finds a registered client, or fetches a metadata document when client_id is an https URL.
func (s *oauthState) client(ctx context.Context, id string) (*oauthClient, error) {
	s.mu.Lock()
	if c, ok := s.Clients[id]; ok {
		s.mu.Unlock()
		return c, nil
	}
	if e, ok := s.cimd[id]; ok && time.Since(e.fetched) < time.Hour {
		s.mu.Unlock()
		return e.client, nil
	}
	s.mu.Unlock()
	// Metadata documents only from Claude's own hosts: no fetching wherever a stranger points us.
	u, err := url.Parse(id)
	if err != nil || u.Scheme != "https" || !s.trustedHost(u.Hostname()) {
		return nil, errUnknownClient
	}
	c, err := fetchClientMetadata(ctx, id)
	if err != nil {
		return nil, err
	}
	s.mu.Lock()
	if len(s.cimd) >= maxCIMD {
		s.cimd = map[string]cimdEntry{}
	}
	s.cimd[id] = cimdEntry{client: c, fetched: time.Now()}
	s.mu.Unlock()
	return c, nil
}

// publicDialer refuses private, loopback and link-local addresses, so a client_id URL can't make the
// bridge call into the server's own network.
var publicDialer = &net.Dialer{
	Timeout: 5 * time.Second,
	Control: func(network, address string, _ syscall.RawConn) error {
		host, _, err := net.SplitHostPort(address)
		if err != nil {
			return err
		}
		ip := net.ParseIP(host)
		if ip == nil || ip.IsLoopback() || ip.IsPrivate() || ip.IsLinkLocalUnicast() || ip.IsLinkLocalMulticast() ||
			ip.IsUnspecified() || ip.IsMulticast() || ip.IsInterfaceLocalMulticast() {
			return fmt.Errorf("refusing to fetch client metadata from %s", host)
		}
		return nil
	},
}

var cimdHTTP = &http.Client{
	Timeout: 8 * time.Second,
	Transport: &http.Transport{
		DialContext:         publicDialer.DialContext,
		TLSHandshakeTimeout: 5 * time.Second,
		DisableKeepAlives:   true,
	},
	CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse },
}

func fetchClientMetadata(ctx context.Context, id string) (*oauthClient, error) {
	u, err := url.Parse(id)
	if err != nil || u.Scheme != "https" || u.Host == "" || u.Fragment != "" || u.User != nil || u.Path == "" || u.Path == "/" {
		return nil, errUnknownClient
	}
	req, err := http.NewRequestWithContext(ctx, http.MethodGet, id, nil)
	if err != nil {
		return nil, err
	}
	req.Header.Set("Accept", "application/json")
	resp, err := cimdHTTP.Do(req)
	if err != nil {
		return nil, fmt.Errorf("client metadata: %w", err)
	}
	defer resp.Body.Close()
	if resp.StatusCode != http.StatusOK {
		return nil, fmt.Errorf("client metadata: HTTP %d", resp.StatusCode)
	}
	var doc struct {
		ClientID     string   `json:"client_id"`
		ClientName   string   `json:"client_name"`
		RedirectURIs []string `json:"redirect_uris"`
	}
	if err := json.NewDecoder(io.LimitReader(resp.Body, 64<<10)).Decode(&doc); err != nil {
		return nil, fmt.Errorf("client metadata: %w", err)
	}
	if doc.ClientID != id || len(doc.RedirectURIs) == 0 {
		return nil, fmt.Errorf("client metadata: client_id doesn't match its URL, or no redirect_uris")
	}
	if len(doc.ClientName) > 100 {
		doc.ClientName = doc.ClientName[:100]
	}
	return &oauthClient{ID: id, Name: doc.ClientName, RedirectURIs: doc.RedirectURIs}, nil
}

// ---- registration ----

func (s *oauthState) register(w http.ResponseWriter, r *http.Request) {
	var in struct {
		ClientName   string   `json:"client_name"`
		RedirectURIs []string `json:"redirect_uris"`
		AuthMethod   string   `json:"token_endpoint_auth_method"`
	}
	if err := json.NewDecoder(io.LimitReader(r.Body, 64<<10)).Decode(&in); err != nil {
		oauthError(w, http.StatusBadRequest, "invalid_client_metadata", "body is not JSON")
		return
	}
	if len(in.RedirectURIs) == 0 || len(in.RedirectURIs) > 10 {
		oauthError(w, http.StatusBadRequest, "invalid_redirect_uri", "need 1 to 10 redirect_uris")
		return
	}
	for _, u := range in.RedirectURIs {
		if len(u) > maxURILen || !s.redirectAllowed(u) {
			oauthError(w, http.StatusBadRequest, "invalid_redirect_uri", "redirect not allowed: "+u)
			return
		}
	}
	if len(in.ClientName) > 100 {
		in.ClientName = in.ClientName[:100]
	}
	c := &oauthClient{ID: "dcr_" + randToken(18), Name: in.ClientName, RedirectURIs: in.RedirectURIs, Registered: time.Now().UTC()}
	s.mu.Lock()
	if len(s.Clients) >= maxClients {
		s.evictClient()
	}
	s.Clients[c.ID] = c
	s.save()
	s.mu.Unlock()
	w.Header().Set("Content-Type", "application/json")
	w.WriteHeader(http.StatusCreated)
	_ = json.NewEncoder(w).Encode(map[string]any{
		"client_id":                  c.ID,
		"client_name":                c.Name,
		"redirect_uris":              c.RedirectURIs,
		"grant_types":                []string{"authorization_code", "refresh_token"},
		"response_types":             []string{"code"},
		"token_endpoint_auth_method": "none",
		"client_id_issued_at":        c.Registered.Unix(),
	})
}

// evictClient drops the oldest registered client that has no grant. Caller holds mu.
func (s *oauthState) evictClient() {
	inUse := map[string]bool{}
	for _, g := range s.Grants {
		inUse[g.ClientID] = true
	}
	var oldest *oauthClient
	for _, c := range s.Clients {
		if !inUse[c.ID] && (oldest == nil || c.Registered.Before(oldest.Registered)) {
			oldest = c
		}
	}
	if oldest != nil {
		delete(s.Clients, oldest.ID)
	}
}

// ---- authorize ----

var consentPage = template.Must(template.New("consent").Parse(`<!doctype html>
<html lang="en"><head><meta charset="utf-8"><meta name="viewport" content="width=device-width,initial-scale=1">
<title>Allow access to your texts?</title>
<style>
body{font-family:system-ui,sans-serif;background:#111;color:#eee;display:flex;justify-content:center;padding:48px 16px;margin:0}
main{max-width:420px;width:100%}h1{font-size:22px;margin:0 0 12px}p{color:#bbb;line-height:1.45}
.who{background:#1c1c1c;border:1px solid #333;border-radius:8px;padding:10px 12px;margin:16px 0}
.who b{color:#fff}.who small{color:#888;display:block;margin-top:4px;word-break:break-all}
input{width:100%;box-sizing:border-box;padding:10px;border-radius:6px;border:1px solid #444;background:#000;color:#fff;font-size:16px}
button{margin-top:12px;width:100%;padding:11px;border:0;border-radius:6px;background:#2f6fde;color:#fff;font-size:16px;cursor:pointer}
.err{color:#ff7b72}
</style></head><body><main>
<h1>Allow access to your texts?</h1>
<div class="who"><b>{{.Name}}</b><small>sends you back to {{.RedirectHost}}</small></div>
<p>It will be able to read all your texts and texted photos, and send texts from your number. Claude is told to ask you before sending, but that's Claude's rule, not the bridge's.</p>
{{if .Error}}<p class="err">{{.Error}}</p>{{end}}
<form method="post" action="/oauth/authorize" autocomplete="off">
{{range $k, $v := .Params}}<input type="hidden" name="{{$k}}" value="{{$v}}">{{end}}
<input type="password" name="password" placeholder="Bridge password" autofocus required>
<button type="submit">Allow</button>
</form>
<p><small>Didn't start this? Close the page.</small></p>
</main></body></html>`))

type authRequest struct {
	ClientID, RedirectURI, State, Challenge, Resource, Scope string
}

var errBadAuthRequest = errors.New("bad request")

// parseAuthRequest checks an authorize request. Until the redirect is known to be good, errors are
// shown on our page instead of being sent anywhere.
func (s *oauthState) parseAuthRequest(r *http.Request) (*authRequest, *oauthClient, string, error) {
	q := r.Form
	ar := &authRequest{
		ClientID:    q.Get("client_id"),
		RedirectURI: q.Get("redirect_uri"),
		State:       q.Get("state"),
		Challenge:   q.Get("code_challenge"),
		Resource:    q.Get("resource"),
		Scope:       q.Get("scope"),
	}
	c, err := s.client(r.Context(), ar.ClientID)
	if err != nil {
		return nil, nil, "", fmt.Errorf("%w: unknown client", errBadAuthRequest)
	}
	if ar.RedirectURI == "" && len(c.RedirectURIs) == 1 {
		ar.RedirectURI = c.RedirectURIs[0]
	}
	ok := false
	for _, u := range c.RedirectURIs {
		if redirectMatches(u, ar.RedirectURI) {
			ok = true
		}
	}
	if !ok || !s.redirectAllowed(ar.RedirectURI) {
		return nil, nil, "", fmt.Errorf("%w: redirect_uri not allowed", errBadAuthRequest)
	}
	// From here on, problems go back to the client.
	if q.Get("response_type") != "code" {
		return ar, c, "unsupported_response_type", nil
	}
	if q.Get("code_challenge_method") != "S256" || len(ar.Challenge) < 43 || len(ar.Challenge) > 128 {
		return ar, c, "invalid_request", nil
	}
	if ar.Resource != "" && strings.TrimRight(ar.Resource, "/") != s.resourceURL() && strings.TrimRight(ar.Resource, "/") != s.base {
		return ar, c, "invalid_target", nil
	}
	return ar, c, "", nil
}

func redirectWith(w http.ResponseWriter, r *http.Request, redirectURI string, vals url.Values) {
	u, _ := url.Parse(redirectURI)
	q := u.Query()
	for k, v := range vals {
		q[k] = v
	}
	u.RawQuery = q.Encode()
	http.Redirect(w, r, u.String(), http.StatusFound)
}

func noFrame(w http.ResponseWriter) {
	w.Header().Set("X-Frame-Options", "DENY")
	w.Header().Set("Content-Security-Policy", "default-src 'none'; style-src 'unsafe-inline'; frame-ancestors 'none'")
	w.Header().Set("Referrer-Policy", "no-referrer")
	w.Header().Set("Cache-Control", "no-store")
}

func (s *oauthState) authorize(w http.ResponseWriter, r *http.Request) {
	noFrame(w)
	r.Body = http.MaxBytesReader(w, r.Body, 16<<10)
	if err := r.ParseForm(); err != nil {
		http.Error(w, "bad request", http.StatusBadRequest)
		return
	}
	ar, c, oerr, err := s.parseAuthRequest(r)
	if err != nil {
		http.Error(w, err.Error(), http.StatusBadRequest)
		return
	}
	if oerr != "" {
		v := url.Values{"error": {oerr}}
		if ar.State != "" {
			v.Set("state", ar.State)
		}
		v.Set("iss", s.base)
		redirectWith(w, r, ar.RedirectURI, v)
		return
	}
	name := c.Name
	if name == "" {
		name = c.ID
	}
	ru, _ := url.Parse(ar.RedirectURI)
	params := map[string]string{
		"client_id": ar.ClientID, "redirect_uri": ar.RedirectURI, "state": ar.State,
		"code_challenge": ar.Challenge, "code_challenge_method": "S256", "response_type": "code",
		"resource": ar.Resource, "scope": ar.Scope,
	}
	page := map[string]any{"Name": name, "RedirectHost": ru.Host, "Params": params}

	if r.Method == http.MethodGet {
		_ = consentPage.Execute(w, page)
		return
	}
	if r.Method != http.MethodPost {
		http.Error(w, "method not allowed", http.StatusMethodNotAllowed)
		return
	}
	if !s.checkPassword(r.PostForm.Get("password")) {
		w.WriteHeader(http.StatusUnauthorized)
		page["Error"] = "Wrong password, or too many tries. Wait a few minutes."
		_ = consentPage.Execute(w, page)
		return
	}
	code := randToken(32)
	s.mu.Lock()
	now := time.Now()
	for k, v := range s.codes {
		if now.After(v.Exp) {
			delete(s.codes, k)
		}
	}
	s.codes[hashToken(code)] = &oauthCode{ClientID: c.ID, ClientName: name, RedirectURI: ar.RedirectURI, Challenge: ar.Challenge, Exp: now.Add(codeTTL)}
	s.mu.Unlock()
	lg := logger()
	lg.Info().Str("client", name).Msg("oauth: owner approved a client")
	v := url.Values{"code": {code}, "iss": {s.base}}
	if ar.State != "" {
		v.Set("state", ar.State)
	}
	redirectWith(w, r, ar.RedirectURI, v)
}

// checkPassword allows 5 wrong tries per 15 minutes, then refuses everything until they age out.
func (s *oauthState) checkPassword(p string) bool {
	s.mu.Lock()
	defer s.mu.Unlock()
	cut := time.Now().Add(-15 * time.Minute)
	kept := s.fails[:0]
	for _, t := range s.fails {
		if t.After(cut) {
			kept = append(kept, t)
		}
	}
	s.fails = kept
	if len(s.fails) >= 5 {
		return false
	}
	if p != "" && subtle.ConstantTimeCompare([]byte(p), []byte(s.pass)) == 1 {
		return true
	}
	s.fails = append(s.fails, time.Now())
	lg := logger()
	lg.Warn().Int("recent_failures", len(s.fails)).Msg("oauth: wrong password on the consent page")
	return false
}

// ---- token ----

func oauthError(w http.ResponseWriter, status int, code, desc string) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	w.WriteHeader(status)
	_ = json.NewEncoder(w).Encode(map[string]string{"error": code, "error_description": desc})
}

func pkceOK(verifier, challenge string) bool {
	if len(verifier) < 43 || len(verifier) > 128 {
		return false
	}
	sum := sha256.Sum256([]byte(verifier))
	return subtle.ConstantTimeCompare([]byte(base64.RawURLEncoding.EncodeToString(sum[:])), []byte(challenge)) == 1
}

func (s *oauthState) token(w http.ResponseWriter, r *http.Request) {
	r.Body = http.MaxBytesReader(w, r.Body, 16<<10)
	if err := r.ParseForm(); err != nil {
		oauthError(w, http.StatusBadRequest, "invalid_request", "form body expected")
		return
	}
	f := r.PostForm
	clientID := f.Get("client_id")
	if clientID == "" {
		if u, _, ok := r.BasicAuth(); ok {
			clientID, _ = url.QueryUnescape(u)
		}
	}
	switch f.Get("grant_type") {
	case "authorization_code":
		s.mu.Lock()
		key := hashToken(f.Get("code"))
		c := s.codes[key]
		delete(s.codes, key) // single use, even when the rest fails
		s.mu.Unlock()
		if c == nil || time.Now().After(c.Exp) || c.ClientID != clientID {
			oauthError(w, http.StatusBadRequest, "invalid_grant", "code is unknown, used, expired, or for another client")
			return
		}
		if ru := f.Get("redirect_uri"); ru != "" && ru != c.RedirectURI {
			oauthError(w, http.StatusBadRequest, "invalid_grant", "redirect_uri doesn't match")
			return
		}
		if !pkceOK(f.Get("code_verifier"), c.Challenge) {
			oauthError(w, http.StatusBadRequest, "invalid_grant", "PKCE check failed")
			return
		}
		g := &oauthGrant{ID: randToken(9), ClientID: c.ClientID, ClientName: c.ClientName, Created: time.Now().UTC()}
		s.mu.Lock()
		reply := s.rotate(g)
		s.mu.Unlock()
		writeTokens(w, reply)
	case "refresh_token":
		h := hashToken(f.Get("refresh_token"))
		s.mu.Lock()
		var g *oauthGrant
		for _, x := range s.Grants {
			if subtle.ConstantTimeCompare([]byte(x.RefreshHash), []byte(h)) == 1 {
				g = x
			}
		}
		if g == nil || time.Now().After(g.RefreshExp) || g.ClientID != clientID {
			s.mu.Unlock()
			oauthError(w, http.StatusBadRequest, "invalid_grant", "refresh token is unknown, expired, or for another client")
			return
		}
		// Check and rotate under one lock, so a racing revoke or second refresh can't revive or fork it.
		reply := s.rotate(g)
		s.mu.Unlock()
		writeTokens(w, reply)
	default:
		oauthError(w, http.StatusBadRequest, "unsupported_grant_type", "use authorization_code or refresh_token")
	}
}

// rotate gives a grant new access and refresh tokens (the refresh token rotates). Caller holds mu.
func (s *oauthState) rotate(g *oauthGrant) map[string]any {
	access, refresh := randToken(32), randToken(32)
	now := time.Now().UTC()
	g.AccessHash, g.AccessExp = hashToken(access), now.Add(accessTTL)
	g.RefreshHash, g.RefreshExp = hashToken(refresh), now.Add(refreshTTL)
	s.Grants[g.ID] = g
	s.save()
	return map[string]any{"access_token": access, "refresh_token": refresh}
}

func writeTokens(w http.ResponseWriter, t map[string]any) {
	w.Header().Set("Content-Type", "application/json")
	w.Header().Set("Cache-Control", "no-store")
	_ = json.NewEncoder(w).Encode(map[string]any{
		"access_token":  t["access_token"],
		"token_type":    "Bearer",
		"expires_in":    int(accessTTL.Seconds()),
		"refresh_token": t["refresh_token"],
	})
}

func (s *oauthState) revoke(w http.ResponseWriter, r *http.Request) {
	r.Body = http.MaxBytesReader(w, r.Body, 16<<10)
	_ = r.ParseForm()
	h := hashToken(r.PostForm.Get("token"))
	s.mu.Lock()
	for id, g := range s.Grants {
		if subtle.ConstantTimeCompare([]byte(g.AccessHash), []byte(h)) == 1 || subtle.ConstantTimeCompare([]byte(g.RefreshHash), []byte(h)) == 1 {
			delete(s.Grants, id)
			s.save()
		}
	}
	s.mu.Unlock()
	w.WriteHeader(http.StatusOK) // RFC 7009: unknown tokens are not an error
}

// accessValid reports whether a bearer value is a live OAuth access token.
func (s *oauthState) accessValid(bearer string) bool {
	if bearer == "" {
		return false
	}
	h := hashToken(bearer)
	s.mu.Lock()
	defer s.mu.Unlock()
	now := time.Now()
	for _, g := range s.Grants {
		if subtle.ConstantTimeCompare([]byte(g.AccessHash), []byte(h)) == 1 && now.Before(g.AccessExp) {
			if now.Sub(g.LastUsed) > 10*time.Minute {
				g.LastUsed = now.UTC()
				s.save()
			}
			return true
		}
	}
	return false
}

// ---- owner admin ----

func (s *oauthState) listGrants(w http.ResponseWriter, r *http.Request) {
	s.mu.Lock()
	out := []map[string]any{}
	for _, g := range s.Grants {
		out = append(out, map[string]any{
			"id": g.ID, "client": g.ClientName, "client_id": g.ClientID,
			"created": g.Created, "last_used": g.LastUsed, "refresh_expires": g.RefreshExp,
		})
	}
	s.mu.Unlock()
	writeJSON(w, out)
}

func (s *oauthState) revokeAll(w http.ResponseWriter, r *http.Request) {
	s.mu.Lock()
	n := len(s.Grants)
	s.Grants = map[string]*oauthGrant{}
	s.codes = map[string]*oauthCode{}
	s.save()
	s.mu.Unlock()
	writeJSON(w, map[string]int{"revoked": n})
}

// mcpAuth lets /mcp in with the bridge token or an OAuth access token, and otherwise answers with the
// challenge that starts the OAuth flow.
func mcpAuth(token string, s *oauthState, next http.HandlerFunc) http.HandlerFunc {
	want := []byte("Bearer " + token)
	return func(w http.ResponseWriter, r *http.Request) {
		h := r.Header.Get("Authorization")
		if subtle.ConstantTimeCompare([]byte(h), want) == 1 {
			next(w, r)
			return
		}
		if b, ok := strings.CutPrefix(h, "Bearer "); ok && s.accessValid(b) {
			next(w, r)
			return
		}
		s.challenge(w)
	}
}

func (s *oauthState) routes(mux *http.ServeMux, token string) {
	mux.HandleFunc("GET /.well-known/oauth-protected-resource", s.protectedResource)
	mux.HandleFunc("GET /.well-known/oauth-protected-resource/mcp", s.protectedResource)
	mux.HandleFunc("GET /.well-known/oauth-authorization-server", s.serverMetadata)
	mux.HandleFunc("POST /oauth/register", s.whenArmed(s.register))
	mux.HandleFunc("GET /oauth/authorize", s.whenArmed(s.authorize))
	mux.HandleFunc("POST /oauth/authorize", s.whenArmed(s.authorize))
	mux.HandleFunc("POST /oauth/arm", requireToken(token, s.arm))
	mux.HandleFunc("POST /oauth/token", s.token)
	mux.HandleFunc("POST /oauth/revoke", s.revoke)
	mux.HandleFunc("GET /oauth/grants", requireToken(token, s.listGrants))
	mux.HandleFunc("POST /oauth/revoke-all", requireToken(token, s.revokeAll))
}
