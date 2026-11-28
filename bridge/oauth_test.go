package main

import (
	"crypto/sha256"
	"encoding/base64"
	"encoding/json"
	"net/http"
	"net/http/httptest"
	"net/url"
	"strings"
	"testing"
	"time"
)

const testToken = "bridge-token-123"
const testRedirect = "https://claude.ai/api/mcp/auth_callback"

func testServer(t *testing.T) (*httptest.Server, *oauthState) {
	t.Setenv("BRIDGE_DATA", t.TempDir())
	s := newOAuth("https://bridge.example", "hunter2-password")
	mux := http.NewServeMux()
	s.routes(mux, testToken)
	mux.HandleFunc("/mcp", mcpAuth(testToken, s, func(w http.ResponseWriter, r *http.Request) { w.Write([]byte("ok")) }))
	srv := httptest.NewServer(mux)
	t.Cleanup(srv.Close)
	s.armed = time.Now().Add(armFor)
	return srv, s
}

var noFollow = &http.Client{CheckRedirect: func(*http.Request, []*http.Request) error { return http.ErrUseLastResponse }}

func register(t *testing.T, srv *httptest.Server, redirect string) (int, string) {
	body := `{"client_name":"Claude","redirect_uris":["` + redirect + `"],"token_endpoint_auth_method":"none"}`
	resp, err := http.Post(srv.URL+"/oauth/register", "application/json", strings.NewReader(body))
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	var out map[string]any
	json.NewDecoder(resp.Body).Decode(&out)
	id, _ := out["client_id"].(string)
	return resp.StatusCode, id
}

func pkce() (verifier, challenge string) {
	verifier = strings.Repeat("v", 50)
	sum := sha256.Sum256([]byte(verifier))
	return verifier, base64.RawURLEncoding.EncodeToString(sum[:])
}

func authorize(t *testing.T, srv *httptest.Server, clientID, challenge, password string) *http.Response {
	form := url.Values{
		"client_id": {clientID}, "redirect_uri": {testRedirect}, "response_type": {"code"},
		"code_challenge": {challenge}, "code_challenge_method": {"S256"}, "state": {"xyz"},
		"resource": {"https://bridge.example/mcp"}, "password": {password},
	}
	resp, err := noFollow.PostForm(srv.URL+"/oauth/authorize", form)
	if err != nil {
		t.Fatal(err)
	}
	return resp
}

func tokenReq(t *testing.T, srv *httptest.Server, form url.Values) (int, map[string]any) {
	resp, err := http.PostForm(srv.URL+"/oauth/token", form)
	if err != nil {
		t.Fatal(err)
	}
	defer resp.Body.Close()
	var out map[string]any
	json.NewDecoder(resp.Body).Decode(&out)
	return resp.StatusCode, out
}

func mcpStatus(t *testing.T, srv *httptest.Server, bearer string) (int, string) {
	req, _ := http.NewRequest("POST", srv.URL+"/mcp", strings.NewReader("{}"))
	if bearer != "" {
		req.Header.Set("Authorization", "Bearer "+bearer)
	}
	resp, err := http.DefaultClient.Do(req)
	if err != nil {
		t.Fatal(err)
	}
	resp.Body.Close()
	return resp.StatusCode, resp.Header.Get("WWW-Authenticate")
}

func TestFullFlow(t *testing.T) {
	srv, _ := testServer(t)

	// No token: 401 with a pointer to the resource metadata.
	code, www := mcpStatus(t, srv, "")
	if code != 401 || !strings.Contains(www, "/.well-known/oauth-protected-resource/mcp") {
		t.Fatalf("challenge: %d %q", code, www)
	}
	// The bridge token still works (the phone).
	if code, _ := mcpStatus(t, srv, testToken); code != 200 {
		t.Fatalf("bridge token: %d", code)
	}

	st, id := register(t, srv, testRedirect)
	if st != 201 || id == "" {
		t.Fatalf("register: %d %q", st, id)
	}
	verifier, challenge := pkce()

	// Consent page renders.
	q := url.Values{"client_id": {id}, "redirect_uri": {testRedirect}, "response_type": {"code"},
		"code_challenge": {challenge}, "code_challenge_method": {"S256"}, "state": {"xyz"}}
	resp, _ := http.Get(srv.URL + "/oauth/authorize?" + q.Encode())
	if resp.StatusCode != 200 || resp.Header.Get("X-Frame-Options") != "DENY" {
		t.Fatalf("consent page: %d", resp.StatusCode)
	}
	resp.Body.Close()

	// Wrong password: no redirect.
	resp = authorize(t, srv, id, challenge, "nope")
	if resp.StatusCode != 401 {
		t.Fatalf("wrong password: %d", resp.StatusCode)
	}
	resp.Body.Close()

	// Right password: redirect with code and state.
	resp = authorize(t, srv, id, challenge, "hunter2-password")
	resp.Body.Close()
	loc, _ := url.Parse(resp.Header.Get("Location"))
	if resp.StatusCode != 302 || !strings.HasPrefix(loc.String(), testRedirect) || loc.Query().Get("state") != "xyz" {
		t.Fatalf("approve: %d %s", resp.StatusCode, loc)
	}
	authCode := loc.Query().Get("code")

	// Bad PKCE fails and burns the code.
	if st, _ := tokenReq(t, srv, url.Values{"grant_type": {"authorization_code"}, "code": {authCode}, "client_id": {id},
		"redirect_uri": {testRedirect}, "code_verifier": {strings.Repeat("w", 50)}}); st != 400 {
		t.Fatalf("bad pkce: %d", st)
	}
	if st, _ := tokenReq(t, srv, url.Values{"grant_type": {"authorization_code"}, "code": {authCode}, "client_id": {id},
		"redirect_uri": {testRedirect}, "code_verifier": {verifier}}); st != 400 {
		t.Fatalf("burned code reused: %d", st)
	}

	// Fresh code, good exchange.
	resp = authorize(t, srv, id, challenge, "hunter2-password")
	resp.Body.Close()
	loc, _ = url.Parse(resp.Header.Get("Location"))
	st, tok := tokenReq(t, srv, url.Values{"grant_type": {"authorization_code"}, "code": {loc.Query().Get("code")}, "client_id": {id},
		"redirect_uri": {testRedirect}, "code_verifier": {verifier}})
	if st != 200 {
		t.Fatalf("exchange: %d %v", st, tok)
	}
	access, refresh := tok["access_token"].(string), tok["refresh_token"].(string)
	if code, _ := mcpStatus(t, srv, access); code != 200 {
		t.Fatalf("access token on /mcp: %d", code)
	}

	// OAuth tokens don't open owner-only routes.
	req, _ := http.NewRequest("GET", srv.URL+"/oauth/grants", nil)
	req.Header.Set("Authorization", "Bearer "+access)
	r2, _ := http.DefaultClient.Do(req)
	if r2.StatusCode != 401 {
		t.Fatalf("access token on admin route: %d", r2.StatusCode)
	}
	r2.Body.Close()

	// Refresh rotates: new pair works, old refresh and old access don't.
	st, tok2 := tokenReq(t, srv, url.Values{"grant_type": {"refresh_token"}, "refresh_token": {refresh}, "client_id": {id}})
	if st != 200 {
		t.Fatalf("refresh: %d", st)
	}
	if st, _ := tokenReq(t, srv, url.Values{"grant_type": {"refresh_token"}, "refresh_token": {refresh}, "client_id": {id}}); st != 400 {
		t.Fatalf("old refresh reused: %d", st)
	}
	if code, _ := mcpStatus(t, srv, access); code != 401 {
		t.Fatalf("old access after refresh: %d", code)
	}
	if code, _ := mcpStatus(t, srv, tok2["access_token"].(string)); code != 200 {
		t.Fatalf("new access: %d", code)
	}

	// Owner revoke-all kills it.
	req, _ = http.NewRequest("POST", srv.URL+"/oauth/revoke-all", nil)
	req.Header.Set("Authorization", "Bearer "+testToken)
	r3, _ := http.DefaultClient.Do(req)
	r3.Body.Close()
	if code, _ := mcpStatus(t, srv, tok2["access_token"].(string)); code != 401 {
		t.Fatalf("after revoke-all: %d", code)
	}
}

func TestRedirectAllowlist(t *testing.T) {
	srv, _ := testServer(t)
	for _, bad := range []string{"https://evil.example/cb", "http://claude.ai/api/mcp/auth_callback", "https://claude.ai.evil.example/cb",
		"https://claude.ai:8443/cb", "https://user@claude.ai/cb", "javascript:alert(1)", "https://claude.ai/attacker/path",
		testRedirect + "?x=1", "https://claude.ai" + strings.Repeat("/a", 200)} {
		if st, _ := register(t, srv, bad); st != 400 {
			t.Errorf("redirect %q accepted", bad)
		}
	}
	for _, good := range []string{testRedirect, "https://claude.com/api/mcp/auth_callback", "http://localhost:33418/callback", "http://127.0.0.1/cb", "https://CLAUDE.AI/api/mcp/auth_callback"} {
		if st, _ := register(t, srv, good); st != 201 {
			t.Errorf("redirect %q refused", good)
		}
	}
}

func TestUnknownClientNotRedirected(t *testing.T) {
	srv, _ := testServer(t)
	_, challenge := pkce()
	resp := authorize(t, srv, "dcr_nope", challenge, "hunter2-password")
	resp.Body.Close()
	if resp.StatusCode != 400 || resp.Header.Get("Location") != "" {
		t.Fatalf("unknown client: %d %q", resp.StatusCode, resp.Header.Get("Location"))
	}
}

func TestPasswordLockout(t *testing.T) {
	srv, _ := testServer(t)
	_, id := register(t, srv, testRedirect)
	_, challenge := pkce()
	for i := 0; i < 5; i++ {
		authorize(t, srv, id, challenge, "wrong").Body.Close()
	}
	resp := authorize(t, srv, id, challenge, "hunter2-password")
	resp.Body.Close()
	if resp.StatusCode != 401 {
		t.Fatalf("right password during lockout: %d", resp.StatusCode)
	}
}

func TestCIMDRefusesPrivateHosts(t *testing.T) {
	_, s := testServer(t)
	for _, id := range []string{"https://127.0.0.1/client.json", "https://10.0.0.1/client.json", "https://localhost/client.json",
		"https://attacker.example/client.json", "http://claude.ai/client.json"} {
		if _, err := s.client(t.Context(), id); err == nil {
			t.Errorf("fetched %s", id)
		}
	}
}

func TestClosedUntilArmed(t *testing.T) {
	srv, s := testServer(t)
	s.mu.Lock()
	s.armed = time.Time{}
	s.mu.Unlock()
	if st, _ := register(t, srv, testRedirect); st != 404 {
		t.Fatalf("register while closed: %d", st)
	}
	resp, _ := http.Get(srv.URL + "/oauth/authorize?client_id=x")
	resp.Body.Close()
	if resp.StatusCode != 404 {
		t.Fatalf("authorize while closed: %d", resp.StatusCode)
	}
	// Arming needs the bridge token, not nothing.
	resp, _ = http.Post(srv.URL+"/oauth/arm", "", nil)
	resp.Body.Close()
	if resp.StatusCode != 401 {
		t.Fatalf("arm without token: %d", resp.StatusCode)
	}
	req, _ := http.NewRequest("POST", srv.URL+"/oauth/arm", nil)
	req.Header.Set("Authorization", "Bearer "+testToken)
	resp, _ = http.DefaultClient.Do(req)
	resp.Body.Close()
	if st, _ := register(t, srv, testRedirect); resp.StatusCode != 200 || st != 201 {
		t.Fatalf("after arm: %d %d", resp.StatusCode, st)
	}
}

func TestClientEviction(t *testing.T) {
	srv, _ := testServer(t)
	for i := 0; i < maxClients+10; i++ {
		if st, _ := register(t, srv, testRedirect); st != 201 {
			t.Fatalf("register %d: %d", i, st)
		}
	}
}

func TestConcurrentRefresh(t *testing.T) {
	srv, _ := testServer(t)
	_, id := register(t, srv, testRedirect)
	verifier, challenge := pkce()
	resp := authorize(t, srv, id, challenge, "hunter2-password")
	resp.Body.Close()
	loc, _ := url.Parse(resp.Header.Get("Location"))
	_, tok := tokenReq(t, srv, url.Values{"grant_type": {"authorization_code"}, "code": {loc.Query().Get("code")}, "client_id": {id},
		"redirect_uri": {testRedirect}, "code_verifier": {verifier}})
	refresh := tok["refresh_token"].(string)
	ok := make(chan int, 8)
	for i := 0; i < 8; i++ {
		go func() {
			st, _ := tokenReq(t, srv, url.Values{"grant_type": {"refresh_token"}, "refresh_token": {refresh}, "client_id": {id}})
			ok <- st
		}()
	}
	wins := 0
	for i := 0; i < 8; i++ {
		if <-ok == 200 {
			wins++
		}
	}
	if wins != 1 {
		t.Fatalf("%d concurrent refreshes succeeded, want 1", wins)
	}
}
